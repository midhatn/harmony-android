// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.agent

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import com.harmony.qwen4.mcp.McpToolBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Normalized `[0..1000]` screen-independent coordinate point (`NORM1000`) for WebView CUA
 * visual grounding and Teach / Guide Mode highlight targeting.
 */
data class Norm1000Point(
    val x: Int,
    val y: Int,
) {
    val clampedX: Int get() = x.coerceIn(0, Norm1000CoordinateMapper.AXIS_MAX)
    val clampedY: Int get() = y.coerceIn(0, Norm1000CoordinateMapper.AXIS_MAX)
}

/**
 * Normalized `[0..1000]` axis-aligned bounding box (`[x0, y0, x1, y1]`).
 */
data class Norm1000Box(
    val x0: Int,
    val y0: Int,
    val x1: Int,
    val y1: Int,
) {
    val normalized: Norm1000Box
        get() {
            val ax0 = x0.coerceIn(0, Norm1000CoordinateMapper.AXIS_MAX)
            val ay0 = y0.coerceIn(0, Norm1000CoordinateMapper.AXIS_MAX)
            val ax1 = x1.coerceIn(0, Norm1000CoordinateMapper.AXIS_MAX)
            val ay1 = y1.coerceIn(0, Norm1000CoordinateMapper.AXIS_MAX)
            return Norm1000Box(
                x0 = minOf(ax0, ax1),
                y0 = minOf(ay0, ay1),
                x1 = maxOf(ax0, ax1),
                y1 = maxOf(ay0, ay1),
            )
        }

    fun formatCompact(): String {
        val n = normalized
        return "[${n.x0},${n.y0}..${n.x1},${n.y1}]"
    }
}

/**
 * Pure JVM-testable `NORM1000` `[0..1000]` normalized coordinate mapper for Play-safe
 * WebView CUA touch targeting and Teach / Guide Mode highlight overlays.
 * Fails closed (`null`) on invalid/zero viewport dimensions or non-finite pixel coordinates.
 */
object Norm1000CoordinateMapper {

    const val AXIS_MAX: Int = 1000

    fun clampAxis(value: Int): Int = value.coerceIn(0, AXIS_MAX)

    fun toPixel(
        point: Norm1000Point,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
    ): Pair<Int, Int>? {
        if (viewportWidthPx <= 0 || viewportHeightPx <= 0) return null
        val maxX = (viewportWidthPx - 1).coerceAtLeast(0)
        val maxY = (viewportHeightPx - 1).coerceAtLeast(0)
        val px = ((point.clampedX.toDouble() / AXIS_MAX.toDouble()) * maxX.toDouble())
            .roundToInt()
            .coerceIn(0, maxX)
        val py = ((point.clampedY.toDouble() / AXIS_MAX.toDouble()) * maxY.toDouble())
            .roundToInt()
            .coerceIn(0, maxY)
        return px to py
    }

    fun fromPixel(
        pixelX: Float,
        pixelY: Float,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
    ): Norm1000Point? {
        if (viewportWidthPx <= 0 || viewportHeightPx <= 0) return null
        if (!pixelX.isFinite() || !pixelY.isFinite()) return null
        val nx = ((pixelX.toDouble() / viewportWidthPx.toDouble()) * AXIS_MAX.toDouble())
            .roundToInt()
            .coerceIn(0, AXIS_MAX)
        val ny = ((pixelY.toDouble() / viewportHeightPx.toDouble()) * AXIS_MAX.toDouble())
            .roundToInt()
            .coerceIn(0, AXIS_MAX)
        return Norm1000Point(nx, ny)
    }

    fun boxFromPixelRect(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
    ): Norm1000Box? {
        val p0 = fromPixel(left, top, viewportWidthPx, viewportHeightPx) ?: return null
        val p1 = fromPixel(right, bottom, viewportWidthPx, viewportHeightPx) ?: return null
        return Norm1000Box(p0.x, p0.y, p1.x, p1.y).normalized
    }

    fun boxCenter(box: Norm1000Box): Norm1000Point {
        val n = box.normalized
        return Norm1000Point(
            x = ((n.x0 + n.x1) / 2).coerceIn(0, AXIS_MAX),
            y = ((n.y0 + n.y1) / 2).coerceIn(0, AXIS_MAX),
        )
    }

    fun describeRegionEn(point: Norm1000Point): String {
        val v = when {
            point.clampedY < 333 -> "top"
            point.clampedY > 666 -> "bottom"
            else -> "middle"
        }
        val h = when {
            point.clampedX < 333 -> "left"
            point.clampedX > 666 -> "right"
            else -> "center"
        }
        return if (v == "middle" && h == "center") "center of the screen" else "$v-$h area"
    }

    fun describeRegionAr(point: Norm1000Point): String {
        val v = when {
            point.clampedY < 333 -> "أعلى"
            point.clampedY > 666 -> "أسفل"
            else -> "وسط"
        }
        val h = when {
            point.clampedX < 333 -> "اليسار"
            point.clampedX > 666 -> "اليمين"
            else -> "الشاشة"
        }
        return if (v == "وسط" && h == "الشاشة") "منتصف الشاشة" else "$v $h"
    }

    /**
     * Generates a strictly non-interactive highlight overlay snippet for Teach / Guide Mode
     * ("point without controlling" — never dispatches clicks, focus, or form submits).
     */
    fun buildTeachHighlightJs(box: Norm1000Box, caption: String): String {
        val n = box.normalized
        val quotedCaption = JSONObject.quote(caption.take(80))
        return """
            (function() {
              var id = '__harmony_teach_guide_ring__';
              var prev = document.getElementById(id);
              if (prev) prev.remove();
              var vw = Math.max(window.innerWidth || 1, 1);
              var vh = Math.max(window.innerHeight || 1, 1);
              var el = document.createElement('div');
              el.id = id;
              el.style.position = 'fixed';
              el.style.pointerEvents = 'none';
              el.style.zIndex = '2147483647';
              el.style.left = Math.round((${n.x0} / 1000) * vw) + 'px';
              el.style.top = Math.round((${n.y0} / 1000) * vh) + 'px';
              el.style.width = Math.max(24, Math.round(((${n.x1} - ${n.x0}) / 1000) * vw)) + 'px';
              el.style.height = Math.max(24, Math.round(((${n.y1} - ${n.y0}) / 1000) * vh)) + 'px';
              el.style.border = '3px solid #2563EB';
              el.style.borderRadius = '10px';
              el.style.boxShadow = '0 0 0 4px rgba(37,99,235,0.22)';
              el.setAttribute('aria-label', $quotedCaption);
              document.documentElement.appendChild(el);
            })();
        """.trimIndent()
    }
}

/**
 * Snapshot of [CuaRefusalLoopBreaker] state for a single agent task.
 */
data class CuaLoopBreakState(
    val taskId: String,
    val consecutiveRefusals: Int,
    val maxConsecutiveRefusals: Int,
    val isTripped: Boolean,
    val lastReason: String = "",
    val explanationEn: String = "",
    val explanationAr: String = "",
)

/**
 * Deterministic 3-turn all-refused agent loop breaker (`freefall@2a563a4d` pattern).
 *
 * Tracks consecutive refused, user-denied, or policy-blocked CUA action turns per task.
 * Resets to `0` on any successful action; aborts cleanly on the 3rd consecutive refusal
 * instead of burning tokens in an infinite refusal loop.
 */
class CuaRefusalLoopBreaker(
    val maxConsecutiveRefusals: Int = DEFAULT_MAX_CONSECUTIVE_REFUSALS,
) {
    private val safeLimit = maxConsecutiveRefusals.coerceAtLeast(1)
    private val counts = ConcurrentHashMap<String, Int>()
    private val lastReasons = ConcurrentHashMap<String, String>()

    fun check(taskId: String): CuaLoopBreakState {
        val count = counts[taskId] ?: 0
        val reason = lastReasons[taskId].orEmpty()
        return buildState(taskId, count, reason)
    }

    fun recordTurnOutcome(
        taskId: String,
        succeeded: Boolean,
        reason: String = "",
    ): CuaLoopBreakState {
        if (succeeded) {
            counts.remove(taskId)
            lastReasons.remove(taskId)
            return buildState(taskId, 0, "")
        }
        val next = counts.compute(taskId) { _, cur -> (cur ?: 0) + 1 } ?: 1
        val cleanReason = reason.trim().ifBlank { "action_refused" }
        lastReasons[taskId] = cleanReason
        return buildState(taskId, next, cleanReason)
    }

    fun reset(taskId: String) {
        counts.remove(taskId)
        lastReasons.remove(taskId)
    }

    fun clearAll() {
        counts.clear()
        lastReasons.clear()
    }

    private fun buildState(taskId: String, count: Int, reason: String): CuaLoopBreakState {
        val tripped = count >= safeLimit
        return CuaLoopBreakState(
            taskId = taskId,
            consecutiveRefusals = count,
            maxConsecutiveRefusals = safeLimit,
            isTripped = tripped,
            lastReason = reason,
            explanationEn = if (tripped) {
                "Stopped automatically after $count consecutive refused or blocked web actions (last: $reason). " +
                    "Review permissions or switch to Teach / Guide Mode."
            } else {
                ""
            },
            explanationAr = if (tripped) {
                "تم الإيقاف تلقائياً بعد $count محاولات ويب مرفوضة أو محظورة متتالية (آخر سبب: $reason). " +
                    "راجع الأذونات أو بدّل إلى وضع الإرشاد والتوجيه."
            } else {
                ""
            },
        )
    }

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_REFUSALS: Int = 3
        const val BLOCKED_REASON_CODE: String = "cua_loop_breaker_3_consecutive_refusals"
    }
}

enum class WebCuaActionKind(val wire: String, val isStateChanging: Boolean) {
    NAVIGATE_READ("navigate_read", false),
    EXTRACT_SOM("extract_som", false),
    CLICK_ACTION("click_action", true),
    TYPE_TEXT("type_text", true),
    FORM_SUBMIT("form_submit", true),
}

enum class WebCuaPolicyDecision(val wire: String) {
    AUTO_ALLOW("auto_allow"),
    REQUIRE_USER_APPROVAL("require_user_approval"),
    HARD_BLOCK("hard_block"),
}

data class WebCuaElement(
    val markId: Int,
    val tag: String,
    val label: String,
    val inputType: String = "",
    val nameAttr: String = "",
    val autocomplete: String = "",
    val href: String = "",
    val isSubmit: Boolean = false,
    val isSensitiveBlocked: Boolean = false,
    val normBox: Norm1000Box? = null,
) {
    fun formatCompactLine(): String {
        val safeLabel = if (isSensitiveBlocked) "[BLOCKED_SENSITIVE_FIELD]" else label.ifBlank { tag }
        val tagDesc = if (inputType.isNotBlank()) "$tag:$inputType" else tag
        val boxSuffix = normBox?.let { " @${it.formatCompact()}" }.orEmpty()
        return "[$markId] <$tagDesc> $safeLabel$boxSuffix"
    }
}

data class WebCuaPageSnapshot(
    val tabId: String,
    val url: String,
    val title: String,
    val elements: List<WebCuaElement>,
    val fencedDomOutput: String,
    val nonce: String,
)

data class WebCuaActionResult(
    val tabId: String,
    val url: String,
    val allowed: Boolean,
    val blockedReason: String = "",
    val snapshot: WebCuaPageSnapshot? = null,
    val loopBreakerTripped: Boolean = false,
    val consecutiveRefusals: Int = 0,
    val userExplanationEn: String = "",
    val userExplanationAr: String = "",
    val teachGuideStep: CuaTeachGuideStep? = null,
)

/**
 * Pure JVM-testable security & Set-of-Mark DOM normalization engine for Lane 4 Multi-Tab WebView CUA.
 *
 * 100% Google Play compliant, ZERO Developer Options, ZERO Accessibility/VirtualDisplay/Shizuku:
 * - Enforces [TaskCapabilityEnvelope.isDomainAllowed] on every navigation & redirect.
 * - Hard-blocks `javascript:`, `file:`, `content:`, `data:`, `intent:` URLs.
 * - Hard-blocks password, OTP, credit-card/CVV, and banking fields (EN + Arabic).
 * - Normalizes Arabic + English interactive labels (`[1]..[N]` Set-of-Mark).
 * - Wraps extracted DOM in randomized-nonce `<untrusted_web_output nonce="...">` prompt-injection fences.
 */
object WebViewCuaSecurity {

    const val MAX_PARALLEL_TABS: Int = 3
    const val MAX_SOM_ELEMENTS: Int = 64

    private val nonceRng = SecureRandom()

    private val SENSITIVE_FIELD_RE = Regex(
        "(password|passwd|passcode|pwd|cvv|cvc|card.?num|credit.?card|debit.?card|" +
            "expir|iban|routing.?num|account.?num|bank.?acc|swift|ssn|tax.?id|otp|one[-_ ]?time|" +
            "2fa|mfa|pin.?code|security.?code|secret|token|" +
            "كلمة\\s*المرور|الرقم\\s*السري|رمز\\s*التحقق|بطاقة|الائتمان|حساب\\s*بنكي|آيبان)",
        RegexOption.IGNORE_CASE,
    )

    private val SENSITIVE_AUTOCOMPLETE_RE = Regex(
        "(current-password|new-password|one-time-code|cc-number|cc-csc|cc-exp|cc-name)",
        RegexOption.IGNORE_CASE,
    )

    private val BANKING_OR_PAYMENT_PATH_RE = Regex(
        "(/checkout|/payment|/pay/|/billing|/wire-transfer|/bank-login|/signin|/login|/oauth/authorize)",
        RegexOption.IGNORE_CASE,
    )

    private val ARABIC_DIACRITICS_RE = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u06D6-\\u06ED]")

    fun isSafeWebUrl(rawUrl: String, envelope: TaskCapabilityEnvelope): Boolean {
        val u = rawUrl.trim()
        if (u.isEmpty()) return false
        val lo = u.lowercase(Locale.ROOT)
        // Strictly enforce HTTPS for sandboxed WebView CUA (blocks cleartext HTTP MITM downgrade).
        if (!lo.startsWith("https://")) return false
        return envelope.isDomainAllowed(u)
    }

    /**
     * Enforces BOTH [isSafeWebUrl] AND [BANKING_OR_PAYMENT_PATH_RE] upfront inside WebView
     * `shouldOverrideUrlLoading` and `shouldInterceptRequest` so redirects to `/login`, `/signin`,
     * `/checkout`, `/payment`, or `/oauth/authorize` NEVER load or execute before snapshot checks (#202 item 5).
     */
    fun isAllowedCuaNavigationUrl(rawUrl: String, envelope: TaskCapabilityEnvelope): Boolean =
        isSafeWebUrl(rawUrl, envelope) && !BANKING_OR_PAYMENT_PATH_RE.containsMatchIn(rawUrl)

    /**
     * Purges first-party WebView cookies and WebStorage synchronously/safely across CUA teardown,
     * Incognito exit, and 1-Tap Clear All Local Data (#202 item 6).
     */
    fun clearProcessWebViewStorage() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(false)
            cm.removeAllCookies(null)
            cm.flush()
        }
        runCatching {
            WebStorage.getInstance().deleteAllData()
        }
    }

    fun isSensitiveInputOrField(
        tag: String,
        inputType: String = "",
        nameAttr: String = "",
        autocomplete: String = "",
        label: String = "",
    ): Boolean {
        val t = inputType.trim().lowercase(Locale.ROOT)
        if (t == "password") return true
        if (SENSITIVE_AUTOCOMPLETE_RE.containsMatchIn(autocomplete)) return true
        val normalized = normalizeBilingualLabel("$nameAttr $label", maxLen = 256)
        if (SENSITIVE_FIELD_RE.containsMatchIn(normalized)) return true
        if (tag.equals("input", ignoreCase = true) && t == "tel" && SENSITIVE_FIELD_RE.containsMatchIn(normalized)) return true
        return false
    }

    fun evaluateActionPolicy(
        actionKind: WebCuaActionKind,
        url: String,
        envelope: TaskCapabilityEnvelope,
        targetElement: WebCuaElement? = null,
    ): Pair<WebCuaPolicyDecision, String> {
        if (!isSafeWebUrl(url, envelope)) {
            return WebCuaPolicyDecision.HARD_BLOCK to "url_outside_capability_envelope_or_unsafe_scheme"
        }
        if (targetElement != null) {
            if (
                targetElement.isSensitiveBlocked ||
                isSensitiveInputOrField(
                    tag = targetElement.tag,
                    inputType = targetElement.inputType,
                    nameAttr = targetElement.nameAttr,
                    autocomplete = targetElement.autocomplete,
                    label = targetElement.label,
                )
            ) {
                return WebCuaPolicyDecision.HARD_BLOCK to "sensitive_password_payment_banking_field_blocked"
            }
            if (targetElement.href.trim().lowercase(Locale.ROOT).startsWith("javascript:")) {
                return WebCuaPolicyDecision.HARD_BLOCK to "javascript_href_blocked"
            }
        }
        if (BANKING_OR_PAYMENT_PATH_RE.containsMatchIn(url)) {
            return WebCuaPolicyDecision.HARD_BLOCK to "sensitive_payment_or_auth_page_blocked"
        }
        if (!actionKind.isStateChanging) {
            return WebCuaPolicyDecision.AUTO_ALLOW to "readonly_envelope_allowed"
        }
        if (!envelope.isRiskPermitted(TaskRiskTier.DRAFT)) {
            return WebCuaPolicyDecision.HARD_BLOCK to "readonly_task_blocks_state_changing_web_action"
        }
        // Mandatory explicit user confirmation before ANY form submit, text entry, or state-changing click!
        return WebCuaPolicyDecision.REQUIRE_USER_APPROVAL to "state_changing_web_action_requires_user_approval"
    }

    /**
     * Normalizes English & Arabic UI labels (collapsing whitespace, stripping Arabic tatweel &
     * optional harakat diacritics for compact deterministic Set-of-Mark labels).
     */
    fun normalizeBilingualLabel(raw: String, maxLen: Int = 80): String {
        val noTatweel = raw.replace("\u0640", "")
        val noDiacritics = ARABIC_DIACRITICS_RE.replace(noTatweel, "")
        val collapsed = noDiacritics.replace(Regex("\\s+"), " ").trim()
        return if (collapsed.length <= maxLen) collapsed else collapsed.take(maxLen - 1) + "…"
    }

    fun parseExtractedElementsJson(rawJson: String): List<WebCuaElement> {
        val arr = runCatching { JSONArray(rawJson.trim()) }.getOrNull() ?: return emptyList()
        val out = ArrayList<WebCuaElement>(minOf(arr.length(), MAX_SOM_ELEMENTS))
        var nextMark = 1
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_SOM_ELEMENTS) break
            val obj = arr.optJSONObject(i) ?: continue
            val tag = obj.optString("tag", "").trim().lowercase(Locale.ROOT)
            if (tag.isEmpty()) continue
            val inputType = obj.optString("type", "").trim().lowercase(Locale.ROOT)
            val nameAttr = obj.optString("name", "").trim()
            val auto = obj.optString("autocomplete", "").trim()
            val href = obj.optString("href", "").trim()
            val rawLabel = obj.optString("label", "")
            val sensitive = isSensitiveInputOrField(tag, inputType, nameAttr, auto, rawLabel) ||
                href.lowercase(Locale.ROOT).startsWith("javascript:")
            val cleanLabel = if (sensitive) "[BLOCKED_SENSITIVE]" else normalizeBilingualLabel(rawLabel)
            val isSubmit = obj.optBoolean("isSubmit", false) ||
                (tag == "button" && inputType != "button") ||
                (tag == "input" && inputType == "submit")
            val normBox = if (obj.has("nx0") && obj.has("ny0") && obj.has("nx1") && obj.has("ny1")) {
                Norm1000Box(
                    x0 = obj.optInt("nx0", 0),
                    y0 = obj.optInt("ny0", 0),
                    x1 = obj.optInt("nx1", 0),
                    y1 = obj.optInt("ny1", 0),
                ).normalized
            } else {
                null
            }
            out += WebCuaElement(
                markId = nextMark++,
                tag = tag,
                label = cleanLabel,
                inputType = inputType,
                nameAttr = if (sensitive) "[REDACTED]" else nameAttr,
                autocomplete = auto,
                href = if (href.lowercase(Locale.ROOT).startsWith("javascript:")) "" else href.take(160),
                isSubmit = isSubmit,
                isSensitiveBlocked = sensitive,
                normBox = normBox,
            )
        }
        return out
    }

    fun generateFenceNonce(): String {
        val bytes = ByteArray(12)
        nonceRng.nextBytes(bytes)
        return bytes.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
    }

    /**
     * Wraps compact Set-of-Mark DOM text inside randomized-nonce `<untrusted_web_output nonce="...">`
     * boundaries, defusing Qwen4 ChatML control tokens, XML tool-call breakout tags, invisible
     * Unicode `Cf`/`Cc` poisoning chars, and attribute-quote breakout (#202 item 11).
     */
    fun wrapUntrustedWebDom(
        tabId: String,
        url: String,
        title: String,
        elements: List<WebCuaElement>,
        bodyExcerpt: String = "",
        nonceOverride: String? = null,
    ): Pair<String, String> {
        val nonce = McpToolBridge.sanitizeBoundaryAttr(
            nonceOverride?.takeIf { it.isNotBlank() } ?: generateFenceNonce(),
        ).ifBlank { generateFenceNonce() }
        val safeTabId = McpToolBridge.sanitizeBoundaryAttr(tabId)
        val safeUrl = McpToolBridge.sanitizeBoundaryAttr(url.take(200))
        val rawInner = buildString {
            appendLine("Title: ${normalizeBilingualLabel(title, 120)}")
            appendLine("Interactive elements (${elements.size}):")
            for (el in elements) {
                appendLine(el.formatCompactLine())
            }
            val cleanExcerpt = normalizeBilingualLabel(bodyExcerpt, 600)
            if (cleanExcerpt.isNotEmpty()) {
                appendLine("Text: $cleanExcerpt")
            }
        }
        val defusedWebTag = rawInner.replace(
            Regex("</?untrusted_web_output[^>]*>", RegexOption.IGNORE_CASE),
            "[filtered_tag]",
        )
        val sanitized = McpToolBridge.capAndSanitizeOutput(
            defusedWebTag,
            maxChars = AgentBoundedLedger.EVIDENCE_MAX_CHARS,
        )
        val bounded = AgentBoundedLedger.compactEvidence(sanitized)
        val wrapped = "<untrusted_web_output nonce=\"$nonce\" tab=\"$safeTabId\" url=\"$safeUrl\">\n" +
            bounded + "\n</untrusted_web_output>"
        return wrapped to nonce
    }

    /**
     * Compact Set-of-Mark `[1]..[N]` JavaScript extractor injected strictly into sandboxed
     * allowlisted pages (excludes hidden inputs and NEVER reads `<input>`/`<textarea>` values).
     */
    val SET_OF_MARK_EXTRACT_JS: String = """
        (function() {
          var sel = 'button, a[href], input:not([type="hidden"]), select, textarea, [role="button"], [role="link"]';
          var nodes = document.querySelectorAll(sel);
          var out = [];
          for (var i = 0; i < nodes.length && out.length < $MAX_SOM_ELEMENTS; i++) {
            var el = nodes[i];
            var tag = (el.tagName || '').toLowerCase();
            var t = (el.getAttribute('type') || '').toLowerCase();
            var nm = el.getAttribute('name') || el.id || '';
            var ac = el.getAttribute('autocomplete') || '';
            var isBtnInput = (tag === 'input') && (t === 'submit' || t === 'button' || t === 'reset');
            var lbl = el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.innerText || (isBtnInput ? (el.value || '') : '');
            if (t === 'password') { lbl = ''; }
            var href = tag === 'a' ? (el.getAttribute('href') || '') : '';
            var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
            var vw = Math.max(window.innerWidth || 1, 1);
            var vh = Math.max(window.innerHeight || 1, 1);
            var item = {
              tag: tag,
              type: t,
              name: nm,
              autocomplete: ac,
              href: href,
              label: String(lbl).slice(0, 120),
              isSubmit: (t === 'submit') || (tag === 'button' && t !== 'button')
            };
            if (rect && rect.width > 0 && rect.height > 0) {
              item.nx0 = Math.max(0, Math.min(1000, Math.round((rect.left / vw) * 1000)));
              item.ny0 = Math.max(0, Math.min(1000, Math.round((rect.top / vh) * 1000)));
              item.nx1 = Math.max(0, Math.min(1000, Math.round((rect.right / vw) * 1000)));
              item.ny1 = Math.max(0, Math.min(1000, Math.round((rect.bottom / vh) * 1000)));
            }
            out.push(item);
          }
          return JSON.stringify({
            url: String(window.location && window.location.href || ''),
            title: String(document.title || '').slice(0, 160),
            excerpt: String((document.body && document.body.innerText) || '').slice(0, 800),
            elements: out
          });
        })();
    """.trimIndent()

    /**
     * Builds a sandboxed JS snippet executing an explicitly user-approved DOM action (`CLICK_ACTION`,
     * `TYPE_TEXT`, or `FORM_SUBMIT`) on Set-of-Mark element `[element.markId]`, failing closed with
     * `element_mismatch` if DOM shifted after reload (TOCTOU defense), blocking sensitive
     * `autocomplete`/`name`/label OTP/card/banking/password inputs, and blocking `javascript:`/`data:`
     * `href` targets (#202 item 5).
     */
    fun buildActionDispatchJs(
        actionKind: WebCuaActionKind,
        element: WebCuaElement,
        textValue: String,
    ): String {
        val zeroBasedIdx = (element.markId - 1).coerceAtLeast(0)
        val quotedText = JSONObject.quote(textValue.take(2048))
        val kindWire = JSONObject.quote(actionKind.wire)
        val expectedTag = JSONObject.quote(element.tag.trim().lowercase(Locale.ROOT))
        val expectedName = JSONObject.quote(element.nameAttr.trim())
        val expectedHref = JSONObject.quote(element.href.trim())
        val expectedLabel = JSONObject.quote(normalizeBilingualLabel(element.label, 120))
        return """
            (function() {
              var sel = 'button, a[href], input:not([type="hidden"]), select, textarea, [role="button"], [role="link"]';
              var nodes = document.querySelectorAll(sel);
              var el = nodes[$zeroBasedIdx];
              if (!el) return JSON.stringify({ok:false, reason:'element_not_found'});
              var tag = (el.tagName || '').toLowerCase();
              var t = (el.getAttribute('type') || '').toLowerCase();
              var nm = (el.getAttribute('name') || el.id || '').trim();
              var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
              var isBtnInput = (tag === 'input') && (t === 'submit' || t === 'button' || t === 'reset');
              var rawLbl = el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.innerText || (isBtnInput ? (el.value || '') : '');
              var normLbl = String(rawLbl).replace(/[\u0640\u0610-\u061A\u064B-\u065F\u0670\u06D6-\u06ED]/g, '').replace(/\s+/g, ' ').trim().slice(0, 120);
              var href = (el.getAttribute('href') || '').trim();
              var hrefLo = href.toLowerCase();
              if (hrefLo.indexOf('javascript:') === 0 || hrefLo.indexOf('data:') === 0 || hrefLo.indexOf('vbscript:') === 0) {
                return JSON.stringify({ok:false, reason:'javascript_href_blocked'});
              }
              var expTag = $expectedTag;
              var expName = $expectedName;
              var expHref = $expectedHref;
              var expLabel = $expectedLabel;
              if (expTag && tag !== expTag) return JSON.stringify({ok:false, reason:'element_mismatch'});
              if (expName && nm !== expName) return JSON.stringify({ok:false, reason:'element_mismatch'});
              if (expHref && href !== expHref) return JSON.stringify({ok:false, reason:'element_mismatch'});
              if (expLabel && normLbl && normLbl.indexOf(expLabel.replace(/…$/, '')) !== 0 && expLabel.indexOf(normLbl.replace(/…$/, '')) !== 0) {
                return JSON.stringify({ok:false, reason:'element_mismatch'});
              }
              var sensAc = /(current-password|new-password|one-time-code|cc-number|cc-csc|cc-exp|cc-name)/i;
              var sensField = /(password|passwd|passcode|pwd|cvv|cvc|card.?num|credit.?card|debit.?card|expir|iban|routing.?num|account.?num|bank.?acc|swift|ssn|tax.?id|otp|one[-_ ]?time|2fa|mfa|pin.?code|security.?code|secret|token|كلمة\s*المرور|الرقم\s*السري|رمز\s*التحقق|بطاقة|الائتمان|حساب\s*بنكي|آيبان)/i;
              if (t === 'password' || t === 'hidden' || sensAc.test(ac) || sensField.test(nm + ' ' + normLbl)) {
                return JSON.stringify({ok:false, reason:'sensitive_blocked'});
              }
              var kind = $kindWire;
              if (kind === 'type_text') {
                el.focus();
                el.value = $quotedText;
                el.dispatchEvent(new Event('input', {bubbles:true}));
                el.dispatchEvent(new Event('change', {bubbles:true}));
                return JSON.stringify({ok:true, action:kind});
              }
              if (kind === 'form_submit') {
                if (el.form && typeof el.form.requestSubmit === 'function') {
                  el.form.requestSubmit(el);
                } else if (el.form && typeof el.form.submit === 'function') {
                  el.form.submit();
                } else {
                  el.click();
                }
                return JSON.stringify({ok:true, action:kind});
              }
              el.click();
              return JSON.stringify({ok:true, action:kind});
            })();
        """.trimIndent()
    }
}

data class RawWebTabExtract(
    val finalUrl: String,
    val title: String,
    val elementsJson: String,
    val bodyExcerpt: String = "",
)

/**
 * Abstract sandboxed multi-tab WebView driver (Android [AndroidSandboxedWebViewDriver] in production,
 * deterministic in-memory fake in JVM unit tests).
 */
interface WebViewTabDriver {
    suspend fun loadAndExtract(
        tabId: String,
        url: String,
        envelope: TaskCapabilityEnvelope,
    ): RawWebTabExtract

    suspend fun performAction(
        tabId: String,
        url: String,
        actionKind: WebCuaActionKind,
        element: WebCuaElement,
        textValue: String = "",
        envelope: TaskCapabilityEnvelope,
    ): RawWebTabExtract

    fun cancelTab(tabId: String)
    fun cancelAllTabs()
}

/**
 * Production Android sandboxed WebView driver (100% Play compliant, zero Accessibility / VirtualDisplay / Shizuku).
 */
class AndroidSandboxedWebViewDriver(
    private val appContext: Context,
) : WebViewTabDriver {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tabStateLock = Any()
    private val activeTabs = ConcurrentHashMap<String, WebView>()

    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun loadAndExtract(
        tabId: String,
        url: String,
        envelope: TaskCapabilityEnvelope,
    ): RawWebTabExtract {
        require(WebViewCuaSecurity.isAllowedCuaNavigationUrl(url, envelope)) {
            "Blocked navigation outside TaskCapabilityEnvelope or sensitive auth/payment path: $url"
        }
        val deferred = CompletableDeferred<RawWebTabExtract>()
        val cancelledBeforeInit = AtomicBoolean(false)
        mainHandler.post {
            if (cancelledBeforeInit.get() || deferred.isCompleted) return@post
            try {
                val wv = createHardenedWebView(
                    tabId = tabId,
                    envelope = envelope,
                    onPageReady = { loadedUrl, webView ->
                        if (cancelledBeforeInit.get() || deferred.isCompleted) return@createHardenedWebView
                        webView.evaluateJavascript(WebViewCuaSecurity.SET_OF_MARK_EXTRACT_JS) { raw ->
                            val parsed = parseJsResult(raw, loadedUrl)
                            deferred.complete(parsed)
                        }
                    },
                    onPageError = { err ->
                        deferred.completeExceptionally(err)
                    },
                )
                // Atomically check cancellation and publish into activeTabs under tabStateLock
                // to prevent permanent WebView leak on concurrent timeout/cancel TOCTOU (#242.6).
                var shouldDestroyNew = false
                var replacedOld: WebView? = null
                synchronized(tabStateLock) {
                    if (cancelledBeforeInit.get() || deferred.isCompleted) {
                        shouldDestroyNew = true
                    } else {
                        replacedOld = activeTabs.put(tabId, wv)
                    }
                }
                if (shouldDestroyNew) {
                    destroyWebViewOnMain(wv)
                    return@post
                }
                replacedOld?.let { destroyWebViewOnMain(it) }
                wv.loadUrl(url)
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            }
        }
        return try {
            withTimeout(TAB_LOAD_TIMEOUT_MS) { deferred.await() }
        } finally {
            val removed = synchronized(tabStateLock) {
                cancelledBeforeInit.set(true)
                activeTabs.remove(tabId)
            }
            if (removed != null) {
                mainHandler.post { destroyWebViewOnMain(removed) }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun performAction(
        tabId: String,
        url: String,
        actionKind: WebCuaActionKind,
        element: WebCuaElement,
        textValue: String,
        envelope: TaskCapabilityEnvelope,
    ): RawWebTabExtract {
        require(WebViewCuaSecurity.isAllowedCuaNavigationUrl(url, envelope)) {
            "Blocked action outside TaskCapabilityEnvelope or sensitive auth/payment path: $url"
        }
        val deferred = CompletableDeferred<RawWebTabExtract>()
        val cancelledBeforeInit = AtomicBoolean(false)
        val actionJs = WebViewCuaSecurity.buildActionDispatchJs(actionKind, element, textValue)
        mainHandler.post {
            if (cancelledBeforeInit.get() || deferred.isCompleted) return@post
            try {
                val wv = createHardenedWebView(
                    tabId = tabId,
                    envelope = envelope,
                    onPageReady = { loadedUrl, webView ->
                        if (cancelledBeforeInit.get() || deferred.isCompleted) return@createHardenedWebView
                        webView.evaluateJavascript(actionJs) { actionRaw ->
                            val failureReason = parseActionFailureReason(actionRaw)
                            if (failureReason != null) {
                                deferred.completeExceptionally(
                                    IllegalStateException("WebView action failed: $failureReason"),
                                )
                                return@evaluateJavascript
                            }
                            mainHandler.postDelayed(
                                {
                                    if (!cancelledBeforeInit.get() && !deferred.isCompleted && activeTabs[tabId] === webView) {
                                        val currentUrl = webView.url?.takeIf { it.isNotBlank() } ?: loadedUrl
                                        if (!WebViewCuaSecurity.isSafeWebUrl(currentUrl, envelope)) {
                                            deferred.complete(
                                                RawWebTabExtract(
                                                    finalUrl = currentUrl,
                                                    title = "",
                                                    elementsJson = "[]",
                                                ),
                                            )
                                        } else {
                                            webView.evaluateJavascript(WebViewCuaSecurity.SET_OF_MARK_EXTRACT_JS) { raw ->
                                                deferred.complete(parseJsResult(raw, currentUrl))
                                            }
                                        }
                                    }
                                },
                                POST_ACTION_SETTLE_MS,
                            )
                        }
                    },
                    onPageError = { err ->
                        deferred.completeExceptionally(err)
                    },
                )
                // Atomically check cancellation and publish into activeTabs under tabStateLock (#242.6).
                var shouldDestroyNew = false
                var replacedOld: WebView? = null
                synchronized(tabStateLock) {
                    if (cancelledBeforeInit.get() || deferred.isCompleted) {
                        shouldDestroyNew = true
                    } else {
                        replacedOld = activeTabs.put(tabId, wv)
                    }
                }
                if (shouldDestroyNew) {
                    destroyWebViewOnMain(wv)
                    return@post
                }
                replacedOld?.let { destroyWebViewOnMain(it) }
                wv.loadUrl(url)
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            }
        }
        return try {
            withTimeout(TAB_LOAD_TIMEOUT_MS) { deferred.await() }
        } finally {
            val removed = synchronized(tabStateLock) {
                cancelledBeforeInit.set(true)
                activeTabs.remove(tabId)
            }
            if (removed != null) {
                mainHandler.post { destroyWebViewOnMain(removed) }
            }
        }
    }

    override fun cancelTab(tabId: String) {
        val wv = synchronized(tabStateLock) { activeTabs.remove(tabId) } ?: return
        mainHandler.post { destroyWebViewOnMain(wv) }
    }

    override fun cancelAllTabs() {
        // Drain safely under tabStateLock instead of ConcurrentHashMap.keys.toList(), which can
        // throw NoSuchElementException on concurrent removal of the sole entry (#242.6).
        val toDestroy = synchronized(tabStateLock) {
            val drained = ArrayList<WebView>(activeTabs.size)
            val it = activeTabs.values.iterator()
            while (it.hasNext()) {
                drained.add(it.next())
            }
            activeTabs.clear()
            drained
        }
        if (toDestroy.isNotEmpty()) {
            mainHandler.post {
                for (wv in toDestroy) {
                    destroyWebViewOnMain(wv)
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createHardenedWebView(
        tabId: String,
        envelope: TaskCapabilityEnvelope,
        onPageReady: (String, WebView) -> Unit,
        onPageError: (Throwable) -> Unit,
    ): WebView {
        val settled = AtomicBoolean(false)
        return WebView(appContext).apply {
            // Disable BOTH first-party and third-party cookies so Lane 4 CUA tabs never persist
            // session cookies on disk or leak auth across unrelated tabs/Incognito (#202 item 6).
            runCatching {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(false)
                cm.setAcceptThirdPartyCookies(this, false)
            }
            runCatching {
                val swc = ServiceWorkerController.getInstance()
                swc.serviceWorkerWebSettings.apply {
                    allowFileAccess = false
                    allowContentAccess = false
                }
                swc.setServiceWorkerClient(createServiceWorkerClient(envelope))
            }
            settings.apply {
                javaScriptEnabled = true // Strictly sandboxed inside envelope-allowlisted read/SoM tab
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
                cacheMode = WebSettings.LOAD_NO_CACHE
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                @Suppress("DEPRECATION")
                setGeolocationEnabled(false)
                safeBrowsingEnabled = true
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString().orEmpty()
                    val blocked = !WebViewCuaSecurity.isAllowedCuaNavigationUrl(target, envelope)
                    if (blocked && request?.isForMainFrame == true && settled.compareAndSet(false, true)) {
                        onPageError(SecurityException("Blocked redirect outside TaskCapabilityEnvelope or to auth/payment path: $target"))
                    }
                    return blocked
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val target = request?.url?.toString().orEmpty()
                    if (WebViewCuaSecurity.isAllowedCuaNavigationUrl(target, envelope)) {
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

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true && settled.compareAndSet(false, true)) {
                        onPageError(IllegalStateException("WebView load error (${error?.errorCode}): ${error?.description}"))
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?,
                ) {
                    val code = errorResponse?.statusCode ?: 0
                    if (request?.isForMainFrame == true && code >= 400 && settled.compareAndSet(false, true)) {
                        onPageError(IllegalStateException("WebView HTTP error $code"))
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?,
                ) {
                    handler?.cancel()
                    if (settled.compareAndSet(false, true)) {
                        onPageError(SecurityException("TLS/SSL error in sandboxed WebView: ${error?.primaryError}"))
                    }
                }

                override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                    val v = view ?: return
                    val u = finishedUrl.orEmpty()
                    if (!settled.compareAndSet(false, true)) return
                    if (WebViewCuaSecurity.isAllowedCuaNavigationUrl(u, envelope)) {
                        onPageReady(u, v)
                    } else {
                        onPageError(SecurityException("Final URL outside TaskCapabilityEnvelope or auth/payment path: $u"))
                    }
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    activeTabs.remove(tabId)
                    view?.let { destroyWebViewOnMain(it) }
                    if (settled.compareAndSet(false, true)) {
                        onPageError(IllegalStateException("WebView render process exited"))
                    }
                    return true
                }
            }
        }
    }

    private fun destroyWebViewOnMain(wv: WebView) {
        runCatching {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearHistory()
            wv.clearCache(true)
            wv.destroy()
        }
        WebViewCuaSecurity.clearProcessWebViewStorage()
    }

    private fun parseJsResult(rawEvaluated: String?, fallbackUrl: String): RawWebTabExtract {
        val unquoted = runCatching {
            val s = rawEvaluated?.trim().orEmpty()
            if (s.startsWith("\"") && s.endsWith("\"")) {
                JSONObject("{\"v\":$s}").getString("v")
            } else {
                s
            }
        }.getOrDefault("")
        val obj = runCatching { JSONObject(unquoted) }.getOrNull()
        val resolvedUrl = obj?.optString("url", "").orEmpty().ifBlank { fallbackUrl }
        return RawWebTabExtract(
            finalUrl = resolvedUrl,
            title = obj?.optString("title", "").orEmpty(),
            elementsJson = obj?.optJSONArray("elements")?.toString() ?: "[]",
            bodyExcerpt = obj?.optString("excerpt", "").orEmpty(),
        )
    }

    companion object {
        private const val TAB_LOAD_TIMEOUT_MS = 15_000L
        private const val POST_ACTION_SETTLE_MS = 350L

        /**
         * Static factory (never captures `this@AndroidSandboxedWebViewDriver` or `WebView`) for the
         * process-wide [ServiceWorkerController] singleton.
         */
        internal fun createServiceWorkerClient(envelope: TaskCapabilityEnvelope): ServiceWorkerClient {
            val env = envelope
            return object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? {
                    val target = request?.url?.toString().orEmpty()
                    if (WebViewCuaSecurity.isAllowedCuaNavigationUrl(target, env)) {
                        return null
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
            }
        }

        internal fun parseActionFailureReason(rawEvaluated: String?): String? {
            val s = rawEvaluated?.trim().orEmpty()
            if (s.isEmpty() || s == "null") return null
            val unquoted = runCatching {
                if (s.startsWith("\"") && s.endsWith("\"")) {
                    JSONObject("{\"v\":$s}").getString("v")
                } else {
                    s
                }
            }.getOrDefault("")
            val obj = runCatching { JSONObject(unquoted) }.getOrNull() ?: return null
            if (!obj.has("ok")) return null
            return if (obj.optBoolean("ok", true)) {
                null
            } else {
                val reason = if (obj.isNull("reason")) "" else obj.optString("reason", "").trim()
                reason.ifBlank { "action_rejected" }
            }
        }
    }
}

/**
 * Lane 4 Parallel Multi-Tab Sandboxed WebView CUA Worker (up to [WebViewCuaSecurity.MAX_PARALLEL_TABS] = 3
 * concurrent background tabs).
 */
class WebViewCuaWorker(
    private val driver: WebViewTabDriver,
    maxParallelTabs: Int = WebViewCuaSecurity.MAX_PARALLEL_TABS,
    val loopBreaker: CuaRefusalLoopBreaker = CuaRefusalLoopBreaker(),
) {
    private val tabSemaphore = Semaphore(maxParallelTabs.coerceIn(1, WebViewCuaSecurity.MAX_PARALLEL_TABS))

    suspend fun browseAndExtractSetOfMark(
        tabId: String,
        url: String,
        envelope: TaskCapabilityEnvelope,
    ): WebCuaActionResult {
        val (decision, reason) = WebViewCuaSecurity.evaluateActionPolicy(
            actionKind = WebCuaActionKind.NAVIGATE_READ,
            url = url,
            envelope = envelope,
        )
        if (decision == WebCuaPolicyDecision.HARD_BLOCK) {
            return WebCuaActionResult(tabId = tabId, url = url, allowed = false, blockedReason = reason)
        }
        return tabSemaphore.withPermit {
            val raw = withContext(Dispatchers.IO) {
                driver.loadAndExtract(tabId, url, envelope)
            }
            // Re-verify final redirected URL against full action policy (blocks envelope escapes AND /login /checkout redirects!)
            val (postDecision, postReason) = WebViewCuaSecurity.evaluateActionPolicy(
                actionKind = WebCuaActionKind.NAVIGATE_READ,
                url = raw.finalUrl,
                envelope = envelope,
            )
            if (postDecision == WebCuaPolicyDecision.HARD_BLOCK) {
                val blockedCode = if (postReason == "url_outside_capability_envelope_or_unsafe_scheme") {
                    "redirect_outside_capability_envelope"
                } else {
                    postReason
                }
                return@withPermit WebCuaActionResult(
                    tabId = tabId,
                    url = raw.finalUrl,
                    allowed = false,
                    blockedReason = blockedCode,
                )
            }
            val elements = WebViewCuaSecurity.parseExtractedElementsJson(raw.elementsJson)
            val (fenced, nonce) = WebViewCuaSecurity.wrapUntrustedWebDom(
                tabId = tabId,
                url = raw.finalUrl,
                title = raw.title,
                elements = elements,
                bodyExcerpt = raw.bodyExcerpt,
            )
            WebCuaActionResult(
                tabId = tabId,
                url = raw.finalUrl,
                allowed = true,
                snapshot = WebCuaPageSnapshot(
                    tabId = tabId,
                    url = raw.finalUrl,
                    title = raw.title,
                    elements = elements,
                    fencedDomOutput = fenced,
                    nonce = nonce,
                ),
            )
        }
    }

    /**
     * Play-safe Teach / Guide Mode ("point without controlling"): validates the action against
     * [WebViewCuaSecurity.evaluateActionPolicy] and produces a highlighted, human-readable EN + AR
     * step instruction for the user to tap themselves WITHOUT invoking `driver.performAction(...)`.
     */
    fun buildTeachGuideStep(
        taskId: String,
        tabId: String,
        url: String,
        actionKind: WebCuaActionKind,
        element: WebCuaElement,
        envelope: TaskCapabilityEnvelope,
        stepNumber: Int = 1,
        textHint: String = "",
    ): WebCuaActionResult {
        val (decision, reason) = WebViewCuaSecurity.evaluateActionPolicy(
            actionKind = actionKind,
            url = url,
            envelope = envelope,
            targetElement = element,
        )
        if (decision == WebCuaPolicyDecision.HARD_BLOCK) {
            val state = loopBreaker.recordTurnOutcome(taskId, succeeded = false, reason = reason)
            return WebCuaActionResult(
                tabId = tabId,
                url = url,
                allowed = false,
                blockedReason = if (state.isTripped) CuaRefusalLoopBreaker.BLOCKED_REASON_CODE else reason,
                loopBreakerTripped = state.isTripped,
                consecutiveRefusals = state.consecutiveRefusals,
                userExplanationEn = state.explanationEn,
                userExplanationAr = state.explanationAr,
            )
        }
        val cleanLabel = element.label.ifBlank { element.tag }
        val center = element.normBox?.let { Norm1000CoordinateMapper.boxCenter(it) }
        val whereEn = center?.let { " near the ${Norm1000CoordinateMapper.describeRegionEn(it)}" }.orEmpty()
        val whereAr = center?.let { " في ${Norm1000CoordinateMapper.describeRegionAr(it)}" }.orEmpty()
        val safeHint = textHint.trim().take(48)
        val (instrEn, instrAr) = when (actionKind) {
            WebCuaActionKind.TYPE_TEXT -> {
                val en = if (safeHint.isNotBlank()) {
                    "Step $stepNumber: Tap [${element.markId}] '$cleanLabel'$whereEn and enter your text."
                } else {
                    "Step $stepNumber: Tap [${element.markId}] '$cleanLabel'$whereEn and type into the field."
                }
                val ar = "الخطوة $stepNumber: اضغط على [${element.markId}] «$cleanLabel»$whereAr ثم اكتب النص المطلوب."
                en to ar
            }
            WebCuaActionKind.FORM_SUBMIT -> {
                val en = "Step $stepNumber: Review your entries, then tap [${element.markId}] '$cleanLabel'$whereEn to submit."
                val ar = "الخطوة $stepNumber: راجع البيانات المدخلة ثم اضغط على [${element.markId}] «$cleanLabel»$whereAr للإرسال."
                en to ar
            }
            else -> {
                val en = "Step $stepNumber: Tap [${element.markId}] '$cleanLabel'$whereEn."
                val ar = "الخطوة $stepNumber: اضغط على [${element.markId}] «$cleanLabel»$whereAr."
                en to ar
            }
        }
        val highlightJs = element.normBox?.let {
            Norm1000CoordinateMapper.buildTeachHighlightJs(it, "[${element.markId}] $cleanLabel")
        }.orEmpty()
        val guideStep = CuaTeachGuideStep(
            taskId = taskId,
            tabId = tabId,
            url = url,
            stepNumber = stepNumber.coerceAtLeast(1),
            elementMarkId = element.markId,
            targetLabel = element.formatCompactLine(),
            normBoxSummary = element.normBox?.formatCompact().orEmpty(),
            instructionEn = instrEn,
            instructionAr = instrAr,
            highlightJs = highlightJs,
        )
        loopBreaker.recordTurnOutcome(taskId, succeeded = true)
        return WebCuaActionResult(
            tabId = tabId,
            url = url,
            allowed = true,
            userExplanationEn = instrEn,
            userExplanationAr = instrAr,
            teachGuideStep = guideStep,
        )
    }

    suspend fun executeInteractiveAction(
        taskId: String,
        tabId: String,
        url: String,
        actionKind: WebCuaActionKind,
        element: WebCuaElement,
        textValue: String = "",
        envelope: TaskCapabilityEnvelope,
        onRequestUserApproval: suspend (PendingWebActionApproval) -> Boolean,
    ): WebCuaActionResult {
        val preBreaker = loopBreaker.check(taskId)
        if (preBreaker.isTripped) {
            return WebCuaActionResult(
                tabId = tabId,
                url = url,
                allowed = false,
                blockedReason = CuaRefusalLoopBreaker.BLOCKED_REASON_CODE,
                loopBreakerTripped = true,
                consecutiveRefusals = preBreaker.consecutiveRefusals,
                userExplanationEn = preBreaker.explanationEn,
                userExplanationAr = preBreaker.explanationAr,
            )
        }
        val (decision, reason) = WebViewCuaSecurity.evaluateActionPolicy(
            actionKind = actionKind,
            url = url,
            envelope = envelope,
            targetElement = element,
        )
        if (decision == WebCuaPolicyDecision.HARD_BLOCK) {
            val state = loopBreaker.recordTurnOutcome(taskId, succeeded = false, reason = reason)
            return WebCuaActionResult(
                tabId = tabId,
                url = url,
                allowed = false,
                blockedReason = if (state.isTripped) CuaRefusalLoopBreaker.BLOCKED_REASON_CODE else reason,
                loopBreakerTripped = state.isTripped,
                consecutiveRefusals = state.consecutiveRefusals,
                userExplanationEn = state.explanationEn,
                userExplanationAr = state.explanationAr,
            )
        }
        if (decision == WebCuaPolicyDecision.REQUIRE_USER_APPROVAL) {
            val approval = PendingWebActionApproval(
                approvalId = "$taskId:$tabId:${element.markId}",
                taskId = taskId,
                tabId = tabId,
                url = url,
                actionKind = actionKind.wire,
                targetLabel = element.formatCompactLine(),
                detail = if (textValue.isNotBlank()) "Input length: ${textValue.length} chars" else "Interactive web action",
                normBoxLabel = element.normBox?.formatCompact().orEmpty(),
            )
            val approved = onRequestUserApproval(approval)
            if (!approved) {
                val state = loopBreaker.recordTurnOutcome(taskId, succeeded = false, reason = "user_denied_web_action")
                return WebCuaActionResult(
                    tabId = tabId,
                    url = url,
                    allowed = false,
                    blockedReason = if (state.isTripped) {
                        CuaRefusalLoopBreaker.BLOCKED_REASON_CODE
                    } else {
                        "user_denied_web_action"
                    },
                    loopBreakerTripped = state.isTripped,
                    consecutiveRefusals = state.consecutiveRefusals,
                    userExplanationEn = state.explanationEn,
                    userExplanationAr = state.explanationAr,
                )
            }
        }
        return tabSemaphore.withPermit {
            val raw = withContext(Dispatchers.IO) {
                driver.performAction(tabId, url, actionKind, element, textValue, envelope)
            }
            // Re-verify post-action final URL against full action policy (blocks redirect escape & /login /checkout!)
            val (postDecision, postReason) = WebViewCuaSecurity.evaluateActionPolicy(
                actionKind = WebCuaActionKind.NAVIGATE_READ,
                url = raw.finalUrl,
                envelope = envelope,
            )
            if (postDecision == WebCuaPolicyDecision.HARD_BLOCK) {
                val blockedCode = if (postReason == "url_outside_capability_envelope_or_unsafe_scheme") {
                    "redirect_outside_capability_envelope"
                } else {
                    postReason
                }
                val state = loopBreaker.recordTurnOutcome(taskId, succeeded = false, reason = blockedCode)
                return@withPermit WebCuaActionResult(
                    tabId = tabId,
                    url = raw.finalUrl,
                    allowed = false,
                    blockedReason = if (state.isTripped) CuaRefusalLoopBreaker.BLOCKED_REASON_CODE else blockedCode,
                    loopBreakerTripped = state.isTripped,
                    consecutiveRefusals = state.consecutiveRefusals,
                    userExplanationEn = state.explanationEn,
                    userExplanationAr = state.explanationAr,
                )
            }
            val elements = WebViewCuaSecurity.parseExtractedElementsJson(raw.elementsJson)
            val (fenced, nonce) = WebViewCuaSecurity.wrapUntrustedWebDom(
                tabId = tabId,
                url = raw.finalUrl,
                title = raw.title,
                elements = elements,
                bodyExcerpt = raw.bodyExcerpt,
            )
            loopBreaker.recordTurnOutcome(taskId, succeeded = true)
            WebCuaActionResult(
                tabId = tabId,
                url = raw.finalUrl,
                allowed = true,
                snapshot = WebCuaPageSnapshot(
                    tabId = tabId,
                    url = raw.finalUrl,
                    title = raw.title,
                    elements = elements,
                    fencedDomOutput = fenced,
                    nonce = nonce,
                ),
            )
        }
    }

    fun cancelTab(tabId: String) = driver.cancelTab(tabId)

    fun cancelAll() = driver.cancelAllTabs()
}
