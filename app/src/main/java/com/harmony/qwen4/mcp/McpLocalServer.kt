// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.LocalApiRequestGuard
import com.harmony.qwen4.quran.QuranMetadataCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Capability host backing Harmony's local Streamable-HTTP `/mcp` server tools:
 * - Core AI tools: `harmony_chat`, `harmony_ocr_arabic`, `harmony_generate_image`, `harmony_status`
 * - `@me` Play-safe explicit-confirmation local phone-control tools (`AND-05`, ZERO extra permissions):
 *   `phone_device_status`, `phone_clipboard_action`, `phone_set_timer_alarm`,
 *   `phone_create_note_calendar`, `phone_open_app_or_url`, `phone_share_content`,
 *   `phone_ocr_searchable_pdf`.
 */
interface HarmonyMcpToolHost {
    suspend fun harmonyChat(
        prompt: String,
        systemPrompt: String?,
        reasoningEffort: String?,
        maxTokens: Int?,
    ): McpToolCallResult

    suspend fun harmonyOcrArabic(
        imageBase64: String,
        autoOrient: Boolean,
    ): McpToolCallResult

    suspend fun harmonyGenerateImage(
        prompt: String,
        aspectRatio: String?,
        qualityMode: String?,
    ): McpToolCallResult

    suspend fun harmonyGenerateImage(
        prompt: String,
        aspectRatio: String?,
        qualityMode: String?,
        transparentRgbaOverride: Boolean?,
    ): McpToolCallResult = harmonyGenerateImage(prompt, aspectRatio, qualityMode)

    suspend fun harmonyStatus(): McpToolCallResult

    suspend fun phoneDeviceStatus(): McpToolCallResult = harmonyStatus()

    suspend fun phoneClipboardAction(
        action: String,
        text: String?,
    ): McpToolCallResult = McpToolCallResult(
        content = listOf(McpContentBlock.Text("Clipboard action '$action' not bound on host.")),
        isError = true,
    )

    suspend fun phoneSetTimerAlarm(
        kind: String,
        seconds: Int?,
        hour: Int?,
        minute: Int?,
        label: String?,
    ): McpToolCallResult = McpToolCallResult(
        content = listOf(McpContentBlock.Text("Timer/alarm action '$kind' not bound on host.")),
        isError = true,
    )

    suspend fun phoneCreateNoteCalendar(
        kind: String,
        title: String,
        body: String?,
        startEpochMs: Long?,
        endEpochMs: Long?,
    ): McpToolCallResult = McpToolCallResult(
        content = listOf(McpContentBlock.Text("Note/calendar action '$kind' not bound on host.")),
        isError = true,
    )

    suspend fun phoneOpenAppOrUrl(
        url: String?,
        packageName: String?,
    ): McpToolCallResult = McpToolCallResult(
        content = listOf(McpContentBlock.Text("Open app/URL action not bound on host.")),
        isError = true,
    )

    suspend fun phoneShareContent(
        text: String,
        subject: String?,
        mimeType: String?,
    ): McpToolCallResult = McpToolCallResult(
        content = listOf(McpContentBlock.Text("Share content action not bound on host.")),
        isError = true,
    )

    suspend fun phoneOcrSearchablePdf(
        imageBase64: String,
        filename: String?,
    ): McpToolCallResult = McpToolCallResult(
        content = listOf(McpContentBlock.Text("Searchable Arabic PDF export not bound on host.")),
        isError = true,
    )

    suspend fun quranVerifyQuote(
        text: String,
        expectedRef: String?,
    ): McpToolCallResult = McpToolCallResult(
        content = listOf(
            McpContentBlock.Text(
                "Offline Quran verifier is unavailable (local engine stopped or verifier host unbound). Do NOT quote Quran from memory.",
            ),
        ),
        isError = true,
        structuredContentJson = JSONObject()
            .put("ok", false)
            .put("status", "unavailable")
            .put("fail_closed", true)
            .put("error", "Offline Quran verifier host not bound")
            .toString(),
    )

    suspend fun quranLookupAyah(
        ref: String?,
        surah: Int?,
        ayah: Int?,
        ayahEnd: Int?,
        query: String?,
    ): McpToolCallResult = McpToolCallResult(
        content = listOf(
            McpContentBlock.Text(
                "Offline Quran canonical lookup is unavailable (local engine stopped or lookup host unbound). Do NOT quote Quran from memory.",
            ),
        ),
        isError = true,
        structuredContentJson = JSONObject()
            .put("ok", false)
            .put("status", "unavailable")
            .put("fail_closed", true)
            .put("error", "Offline Quran lookup host not bound")
            .toString(),
    )
}

data class McpHttpResponse(
    val statusCode: Int,
    val statusReason: String,
    val contentType: String = "application/json; charset=utf-8",
    val bodyBytes: ByteArray = ByteArray(0),
    val extraHeaders: Map<String, String> = emptyMap(),
)

/**
 * Transport-agnostic JSON-RPC 2.0 Streamable-HTTP MCP Server handler for Harmony's `/mcp` endpoint.
 * Advertises `harmony_chat`, `harmony_ocr_arabic`, `harmony_generate_image`, and `harmony_status`
 * with accurate MCP tool annotations, `Mcp-Session-Id` management, optional SSE framing, and
 * constant-time Bearer token enforcement.
 */
class McpLocalServerHandler(
    private val host: HarmonyMcpToolHost,
    private val bearerTokenProvider: () -> String = { "" },
    private val requireAuthProvider: () -> Boolean = { false },
    private val lanExposureProvider: () -> Boolean = { false },
    private val allowedOriginsProvider: () -> Set<String> = { emptySet() },
    private val serverVersion: String = McpProtocolConstants.DEFAULT_CLIENT_VERSION,
    private val maxActiveSessions: Int = MAX_ACTIVE_SESSIONS,
    private val sessionTtlMs: Long = DEFAULT_SESSION_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val localControlConfirmCallback: (suspend (toolName: String, summary: String) -> Boolean)? = null,
    private val onTaskCancel: ((taskId: String) -> Unit)? = null,
    private val defaultModelIdProvider: () -> String = { ApiHubConfig.DEFAULT_MODEL_ID },
) {
    private data class SessionRecord(
        val lastSeenMs: Long,
        val protocolVersion: String,
    )

    private val sessionLock = Any()
    // Bounded access-order LRU map (sessionId -> SessionRecord) preventing unbounded growth
    private val activeSessions = object : LinkedHashMap<String, SessionRecord>(maxActiveSessions.coerceAtLeast(4), 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SessionRecord>?): Boolean =
            size > maxActiveSessions.coerceAtLeast(1)
    }
    private val taskLock = Any()
    private val taskStates = object : LinkedHashMap<String, McpTaskStatus>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, McpTaskStatus>?): Boolean {
            if (size > MAX_TRACKED_TASKS) {
                eldest?.key?.let { taskCancelActions.remove(it) }
                return true
            }
            return false
        }
    }
    private val taskCancelActions = HashMap<String, () -> Unit>()
    private val groundingNonceLock = Any()
    private val issuedGroundingNonces = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MAX_ISSUED_GROUNDING_NONCES
    }
    private val secureRandom = SecureRandom()

    fun registerTaskStatus(task: McpTaskStatus) {
        if (task.taskId.isNotBlank()) {
            synchronized(taskLock) {
                taskStates[task.taskId] = task
            }
        }
    }

    fun registerTaskCancelAction(taskId: String, cancelAction: () -> Unit) {
        if (taskId.isNotBlank()) {
            synchronized(taskLock) {
                taskCancelActions[taskId] = cancelAction
            }
        }
    }

    fun advertisedResources(): List<McpResourceDescriptor> = listOf(
        McpResourceDescriptor(
            uri = RESOURCE_HARMONY_STATUS,
            name = "Harmony Engine Status",
            description = "Live JSON telemetry snapshot of Harmony's on-device engine, memory, and capabilities.",
            mimeType = "application/json",
        ),
    )

    fun advertisedPrompts(): List<McpPromptDescriptor> = listOf(
        McpPromptDescriptor(
            name = PROMPT_HARMONY_ARABIC_OCR_SUMMARY,
            description = "Summarize an Arabic or bilingual document extracted offline via Waraqa OCR.",
            arguments = listOf(
                McpPromptArgument(
                    name = "text",
                    description = "OCR-extracted text to summarize.",
                    required = true,
                ),
            ),
        ),
    )

    fun activeSessionCount(): Int = synchronized(sessionLock) {
        pruneExpiredSessionsLocked(clockMs())
        activeSessions.size
    }

    fun isSessionActive(sessionId: String): Boolean = synchronized(sessionLock) {
        pruneExpiredSessionsLocked(clockMs())
        activeSessions.containsKey(sessionId)
    }

    private fun registerSession(
        sessionId: String,
        protocolVersion: String = McpProtocolConstants.PROTOCOL_VERSION_LATEST,
    ) = synchronized(sessionLock) {
        val now = clockMs()
        pruneExpiredSessionsLocked(now)
        activeSessions[sessionId] = SessionRecord(lastSeenMs = now, protocolVersion = protocolVersion)
    }

    private fun touchActiveSession(sessionId: String): SessionRecord? = synchronized(sessionLock) {
        val now = clockMs()
        pruneExpiredSessionsLocked(now)
        val existing = activeSessions[sessionId] ?: return@synchronized null
        val updated = existing.copy(lastSeenMs = now)
        activeSessions[sessionId] = updated
        updated
    }

    private fun removeSession(sessionId: String): Boolean = synchronized(sessionLock) {
        pruneExpiredSessionsLocked(clockMs())
        activeSessions.remove(sessionId) != null
    }

    private fun pruneExpiredSessionsLocked(nowMs: Long) {
        val ttl = sessionTtlMs.coerceAtLeast(1L)
        val it = activeSessions.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowMs - entry.value.lastSeenMs >= ttl) {
                it.remove()
            }
        }
    }

    fun advertisedTools(): List<McpToolDescriptor> = listOf(
        McpToolDescriptor(
            name = TOOL_HARMONY_CHAT,
            description = "Run on-device Qwen4 chat completion on Harmony's local Hexagon/ARM64 engine.",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("prompt", JSONObject().put("type", "string").put("description", "User prompt text."))
                        .put("system_prompt", JSONObject().put("type", "string").put("description", "Optional system instruction."))
                        .put(
                            "reasoning_effort",
                            JSONObject()
                                .put("type", "string")
                                .put("enum", JSONArray().put("low").put("medium").put("high"))
                                .put("description", "Thinking depth preset."),
                        )
                        .put("max_tokens", JSONObject().put("type", "integer").put("description", "Maximum output tokens (1..4096).")),
                )
                .put("required", JSONArray().put("prompt"))
                .toString(),
            annotations = McpToolAnnotations(
                title = "Harmony On-Device Chat",
                readOnlyHint = true,
                destructiveHint = false,
                idempotentHint = false,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_HARMONY_OCR_ARABIC,
            description = "Run offline Arabic & bilingual OCR on a base64-encoded PNG/JPEG image using Harmony's bundled Waraqa v1 engine.",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("image_base64", JSONObject().put("type", "string").put("description", "Base64-encoded PNG or JPEG image (or data: URI)."))
                        .put("auto_orient", JSONObject().put("type", "boolean").put("description", "Automatically detect rotated pages (default true).")),
                )
                .put("required", JSONArray().put("image_base64"))
                .toString(),
            annotations = McpToolAnnotations(
                title = "Harmony Waraqa Offline Arabic OCR",
                readOnlyHint = true,
                destructiveHint = false,
                idempotentHint = true,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_HARMONY_GENERATE_IMAGE,
            description = "Generate an image locally on-device using Harmony Image Studio (FLUX.2-klein-4B, Apache-2.0).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("prompt", JSONObject().put("type", "string").put("description", "Text description of the image to generate."))
                        .put("aspect_ratio", JSONObject().put("type", "string").put("description", "Aspect ratio such as 1:1, 16:9, or 9:16."))
                        .put("quality_mode", JSONObject().put("type", "string").put("enum", JSONArray().put("fast").put("studio_max"))),
                )
                .put("required", JSONArray().put("prompt"))
                .toString(),
            annotations = McpToolAnnotations(
                title = "Harmony Local Image Generator",
                readOnlyHint = false,
                destructiveHint = false,
                idempotentHint = false,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_HARMONY_STATUS,
            description = "Query live Harmony on-device engine telemetry, active model, thermal state, and memory availability.",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject())
                .toString(),
            annotations = McpToolAnnotations(
                title = "Harmony Engine Status",
                readOnlyHint = true,
                destructiveHint = false,
                idempotentHint = true,
                openWorldHint = false,
            ),
        ),
        // ---- @me Play-Safe Explicit-Confirmation Local Phone-Control Tools (AND-05, 0 extra perms) ----
        McpToolDescriptor(
            name = TOOL_PHONE_DEVICE_STATUS,
            description = "@me read-only local phone status (battery, thermal headroom, free RAM, storage, engine state; secrets redacted).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject())
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Phone Device Status",
                readOnlyHint = true,
                destructiveHint = false,
                idempotentHint = true,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_PHONE_CLIPBOARD_ACTION,
            description = "@me explicit-confirmation clipboard read or write (secret-redacted output, requires confirmed=true or user approval).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("action", JSONObject().put("type", "string").put("enum", JSONArray().put("read").put("write")))
                        .put("text", JSONObject().put("type", "string").put("description", "Clipboard text when action=write."))
                        .put("confirmed", JSONObject().put("type", "boolean").put("description", "Explicit user confirmation flag.")),
                )
                .put("required", JSONArray().put("action"))
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Clipboard Action",
                readOnlyHint = false,
                destructiveHint = false,
                idempotentHint = false,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_PHONE_SET_TIMER_ALARM,
            description = "@me explicit-confirmation timer or alarm via Android AlarmClock intent (0 extra permissions).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("kind", JSONObject().put("type", "string").put("enum", JSONArray().put("timer").put("alarm")))
                        .put("seconds", JSONObject().put("type", "integer").put("description", "Timer duration in seconds (1..86400)."))
                        .put("hour", JSONObject().put("type", "integer").put("description", "Alarm hour (0..23)."))
                        .put("minute", JSONObject().put("type", "integer").put("description", "Alarm minute (0..59)."))
                        .put("label", JSONObject().put("type", "string").put("description", "Optional timer/alarm label."))
                        .put("confirmed", JSONObject().put("type", "boolean")),
                )
                .put("required", JSONArray().put("kind"))
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Set Timer or Alarm",
                readOnlyHint = false,
                destructiveHint = false,
                idempotentHint = false,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_PHONE_CREATE_NOTE_CALENDAR,
            description = "@me explicit-confirmation local note draft or Android Calendar event intent (0 extra permissions).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("kind", JSONObject().put("type", "string").put("enum", JSONArray().put("note").put("calendar")))
                        .put("title", JSONObject().put("type", "string"))
                        .put("body", JSONObject().put("type", "string"))
                        .put("start_epoch_ms", JSONObject().put("type", "integer"))
                        .put("end_epoch_ms", JSONObject().put("type", "integer"))
                        .put("confirmed", JSONObject().put("type", "boolean")),
                )
                .put("required", JSONArray().put("kind").put("title"))
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Create Note or Calendar Event",
                readOnlyHint = false,
                destructiveHint = false,
                idempotentHint = false,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_PHONE_OPEN_APP_OR_URL,
            description = "@me explicit-confirmation launch of a safe HTTPS/mailto/tel URL or installed package (rejects file:// and javascript:).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("url", JSONObject().put("type", "string").put("description", "Safe https://, mailto:, or tel: URL."))
                        .put("package_name", JSONObject().put("type", "string").put("description", "Optional Android package name to launch."))
                        .put("confirmed", JSONObject().put("type", "boolean")),
                )
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Open App or Safe URL",
                readOnlyHint = false,
                destructiveHint = false,
                idempotentHint = false,
                openWorldHint = true,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_PHONE_SHARE_CONTENT,
            description = "@me explicit-confirmation Android ShareSheet text dispatch (0 extra permissions, secret-redacted).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("text", JSONObject().put("type", "string"))
                        .put("subject", JSONObject().put("type", "string"))
                        .put("mime_type", JSONObject().put("type", "string"))
                        .put("confirmed", JSONObject().put("type", "boolean")),
                )
                .put("required", JSONArray().put("text"))
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Share Content",
                readOnlyHint = false,
                destructiveHint = false,
                idempotentHint = false,
                openWorldHint = true,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_PHONE_OCR_SEARCHABLE_PDF,
            description = "@me explicit-confirmation offline Arabic OCR export to a searchable stacked-diacritic PDF 1.4 file (waraqa#26).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("image_base64", JSONObject().put("type", "string"))
                        .put("filename", JSONObject().put("type", "string"))
                        .put("confirmed", JSONObject().put("type", "boolean")),
                )
                .put("required", JSONArray().put("image_base64"))
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Export Searchable Arabic PDF",
                readOnlyHint = false,
                destructiveHint = false,
                idempotentHint = false,
                openWorldHint = false,
            ),
        ),
        // ---- @me 100%-Offline Zero-Corruption Quran Verification & Metadata Tools (0 extra perms) ----
        McpToolDescriptor(
            name = TOOL_QURAN_GROUNDING_RULES,
            description = "@me offline Quran grounding rules and session nonce (hgnd-*) for 100.00% verbatim Hafs Uthmani accuracy and fail-closed citation discipline.",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject())
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Quran Grounding Rules",
                readOnlyHint = true,
                destructiveHint = false,
                idempotentHint = false,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_QURAN_VERIFY_QUOTE,
            description = "@me offline canonical Hafs Uthmani verifier (proxies local /v1/harmony/quran/verify; returns exact verdict, verbatim Uthmani text, and per-word diffs; fails closed when unavailable or non-Quran).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("text", JSONObject().put("type", "string").put("description", "Arabic Quran verse or quote to verify verbatim against canonical Hafs Uthmani."))
                        .put("expected_ref", JSONObject().put("type", "string").put("description", "Optional expected reference such as '2:255' or '67:1-2'.")),
                )
                .put("required", JSONArray().put("text"))
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Verify Quran Quote",
                readOnlyHint = true,
                destructiveHint = false,
                idempotentHint = true,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_QURAN_LOOKUP_AYAH,
            description = "@me offline canonical Hafs Uthmani ayah lookup (proxies local /v1/harmony/quran/lookup by S:V ref, surah+ayah, or Arabic query; fails closed if DB/engine unavailable).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("ref", JSONObject().put("type", "string").put("description", "Canonical verse reference such as '2:255' or '67:1-2'."))
                        .put("surah", JSONObject().put("type", "integer").put("description", "Surah number (1..114)."))
                        .put("ayah", JSONObject().put("type", "integer").put("description", "Start ayah number within Surah."))
                        .put("ayah_end", JSONObject().put("type", "integer").put("description", "Optional inclusive end ayah number within Surah."))
                        .put("query", JSONObject().put("type", "string").put("description", "Optional Arabic search query."))
                        .put("grounding_nonce", JSONObject().put("type", "string").put("description", "Session grounding nonce returned by quran_grounding_rules.")),
                )
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Lookup Quran Ayah",
                readOnlyHint = true,
                destructiveHint = false,
                idempotentHint = true,
                openWorldHint = false,
            ),
        ),
        McpToolDescriptor(
            name = TOOL_QURAN_METADATA,
            description = "@me 100%-offline built-in Quran structural metadata (all 114 Surahs, 6,236 Ayahs, 30 Juz, 604 Madani pages, and all 15 Sajdahs including 22:77).",
            inputSchemaJson = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("ref", JSONObject().put("type", "string").put("description", "Optional verse reference such as '2:255' or '22:77'."))
                        .put("surah", JSONObject().put("type", "integer").put("description", "Optional Surah number (1..114)."))
                        .put("ayah", JSONObject().put("type", "integer").put("description", "Optional Ayah number within Surah."))
                        .put("juz", JSONObject().put("type", "integer").put("description", "Optional Juz number (1..30)."))
                        .put("page", JSONObject().put("type", "integer").put("description", "Optional Madani Mushaf page (1..604)."))
                        .put("include_sajdahs", JSONObject().put("type", "boolean").put("description", "Return all 15 Sajdah positions including 22:77."))
                        .put("include_surahs", JSONObject().put("type", "boolean").put("description", "Include full 114-Surah table in summary response.")),
                )
                .toString(),
            annotations = McpToolAnnotations(
                title = "@me Quran Metadata",
                readOnlyHint = true,
                destructiveHint = false,
                idempotentHint = true,
                openWorldHint = false,
            ),
        ),
    )

    /**
     * Validates HTTP framing headers, DNS-rebinding `Host`/`Origin` headers, endpoint path,
     * HTTP method, Bearer authentication, and `Mcp-Session-Id` syntax **before** any request
     * body is read from the socket (eliminating pre-auth OOM/allocation DoS).
     *
     * Returns `null` when the request is cleared to proceed, or an immediate error [McpHttpResponse].
     */
    fun validateRequestPreBody(
        method: String,
        path: String,
        headers: Map<String, String>,
    ): McpHttpResponse? {
        val cleanPath = path.substringBefore('?').trimEnd('/').ifBlank { "/" }
        val normalizedHeaders = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            val lowerK = k.lowercase(Locale.ROOT)
            if (lowerK in SINGLE_VALUE_SECURITY_HEADERS && normalizedHeaders.containsKey(lowerK)) {
                return McpHttpResponse(
                    statusCode = 400,
                    statusReason = "Bad Request",
                    bodyBytes = JSONObject()
                        .put("error", "Bad Request: duplicate '$k' header rejected")
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                )
            }
            normalizedHeaders[lowerK] = v
        }
        if (normalizedHeaders.containsKey("content-length") && normalizedHeaders.containsKey("transfer-encoding")) {
            return McpHttpResponse(
                statusCode = 400,
                statusReason = "Bad Request",
                bodyBytes = JSONObject()
                    .put("error", "Bad Request: conflicting Content-Length and Transfer-Encoding headers rejected")
                    .toString()
                    .toByteArray(Charsets.UTF_8),
            )
        }

        val isOllamaApiPath = cleanPath == OLLAMA_PATH_TAGS ||
            cleanPath == OLLAMA_PATH_CHAT ||
            cleanPath == OLLAMA_PATH_VERSION ||
            cleanPath == OLLAMA_PATH_SHOW ||
            cleanPath == OLLAMA_PATH_PS ||
            cleanPath.startsWith("/api/")

        // DNS-Rebinding Protection (MCP 2025-11-25 & 2026-07-28 + [B3] Local API Guard) enforced on ALL endpoints:
        // 1. Require non-empty Host header and validate against loopback (or private LAN IP/Tailnet when LAN mode is enabled).
        val hostHeader = normalizedHeaders["host"].orEmpty().trim()
        val lanAllowed = lanExposureProvider()
        val allowedOrigins = allowedOriginsProvider()
        if (hostHeader.isEmpty() || !isAllowedHostHeader(hostHeader, lanAllowed)) {
            return McpHttpResponse(
                statusCode = 403,
                statusReason = "Forbidden",
                bodyBytes = JSONObject()
                    .put("error", "Forbidden: rejected missing or unrecognized Host header '$hostHeader' (DNS-rebinding protection)")
                    .toString()
                    .toByteArray(Charsets.UTF_8),
            )
        }
        // 2. Validate Origin header strictly whenever present (unconditionally reject Origin: null & non-loopback/wildcard .local Origins with 403).
        val originHeader = normalizedHeaders["origin"].orEmpty().trim()
        val expectedToken = bearerTokenProvider().trim()
        val mustAuth = requireAuthProvider() || expectedToken.isNotEmpty()
        val hasValidCredential = mustAuth && LocalApiRequestGuard.verifyApiCredential(
            authorizationHeader = normalizedHeaders["authorization"],
            xApiKeyHeader = normalizedHeaders["x-api-key"],
            expectedToken = expectedToken,
        )
        if (isOllamaApiPath) {
            // Strict unauthenticated browser-Origin block + Origin: null & non-loopback Host guard on /api/*
            LocalApiRequestGuard.evaluatePreBodyBrowserGuard(
                hostHeader = hostHeader,
                originHeader = originHeader,
                isAuthenticated = hasValidCredential,
                allowPrivateLan = lanAllowed,
                explicitAllowedOrigins = allowedOrigins,
                lanHostValidator = { h -> isAllowedHostHeader(h, allowPrivateLan = true) },
            )?.let { rej ->
                return ollamaErrorHttp(rej.statusCode, rej.statusReason, rej.errorMessage)
            }
        }
        if (originHeader.isNotEmpty() && !isAllowedOriginHeader(originHeader, lanAllowed, allowedOrigins)) {
            return McpHttpResponse(
                statusCode = 403,
                statusReason = "Forbidden",
                bodyBytes = JSONObject()
                    .put("error", "Forbidden: rejected unrecognized Origin '$originHeader' (DNS-rebinding protection)")
                    .toString()
                    .toByteArray(Charsets.UTF_8),
            )
        }

        if (method.equals("GET", ignoreCase = true) && cleanPath == "/health") {
            return null
        }

        val isKnownRoute = cleanPath == "/mcp" ||
            cleanPath == OLLAMA_PATH_TAGS ||
            cleanPath == OLLAMA_PATH_CHAT ||
            cleanPath == OLLAMA_PATH_VERSION ||
            cleanPath == OLLAMA_PATH_SHOW ||
            cleanPath == OLLAMA_PATH_PS
        if (!isKnownRoute) {
            val safePath = sanitizePathForLog(cleanPath)
            return if (isOllamaApiPath) {
                ollamaErrorHttp(
                    404,
                    "Not Found",
                    "Unknown Ollama API endpoint '$safePath'; supported: GET /api/version, GET /api/tags, GET /api/ps, POST /api/show, POST /api/chat",
                )
            } else {
                jsonErrorHttp(
                    404,
                    "Not Found",
                    -32004,
                    "Unknown endpoint '$safePath'; use POST /mcp, GET /api/version, GET /api/tags, GET /api/ps, POST /api/show, or POST /api/chat",
                )
            }
        }

        // Enforce constant-time Bearer / X-Api-Key authentication BEFORE reading request body or taking worker permits
        if (mustAuth && !hasValidCredential) {
            return McpHttpResponse(
                statusCode = 401,
                statusReason = "Unauthorized",
                bodyBytes = JSONObject()
                    .put("error", "Unauthorized: valid Bearer token or X-Api-Key required")
                    .toString()
                    .toByteArray(Charsets.UTF_8),
                extraHeaders = mapOf("WWW-Authenticate" to "Bearer realm=\"Harmony Local API\""),
            )
        }

        if (cleanPath == OLLAMA_PATH_TAGS) {
            if (!method.equals("GET", ignoreCase = true)) {
                return McpHttpResponse(
                    statusCode = 405,
                    statusReason = "Method Not Allowed",
                    bodyBytes = JSONObject().put("error", "Method $method not allowed; use GET /api/tags").toString().toByteArray(Charsets.UTF_8),
                    extraHeaders = mapOf("Allow" to "GET"),
                )
            }
            return null
        }

        if (cleanPath == OLLAMA_PATH_VERSION) {
            if (!method.equals("GET", ignoreCase = true)) {
                return McpHttpResponse(
                    statusCode = 405,
                    statusReason = "Method Not Allowed",
                    bodyBytes = JSONObject().put("error", "Method $method not allowed; use GET /api/version").toString().toByteArray(Charsets.UTF_8),
                    extraHeaders = mapOf("Allow" to "GET"),
                )
            }
            return null
        }

        if (cleanPath == OLLAMA_PATH_PS) {
            if (!method.equals("GET", ignoreCase = true)) {
                return McpHttpResponse(
                    statusCode = 405,
                    statusReason = "Method Not Allowed",
                    bodyBytes = JSONObject().put("error", "Method $method not allowed; use GET /api/ps").toString().toByteArray(Charsets.UTF_8),
                    extraHeaders = mapOf("Allow" to "GET"),
                )
            }
            return null
        }

        if (cleanPath == OLLAMA_PATH_SHOW) {
            if (!method.equals("POST", ignoreCase = true)) {
                return McpHttpResponse(
                    statusCode = 405,
                    statusReason = "Method Not Allowed",
                    bodyBytes = JSONObject().put("error", "Method $method not allowed; use POST /api/show").toString().toByteArray(Charsets.UTF_8),
                    extraHeaders = mapOf("Allow" to "POST"),
                )
            }
            validateJsonContentTypePreBody(normalizedHeaders["content-type"], isOllamaApi = true)?.let { return it }
            return null
        }

        if (cleanPath == OLLAMA_PATH_CHAT) {
            if (!method.equals("POST", ignoreCase = true)) {
                return McpHttpResponse(
                    statusCode = 405,
                    statusReason = "Method Not Allowed",
                    bodyBytes = JSONObject().put("error", "Method $method not allowed; use POST /api/chat").toString().toByteArray(Charsets.UTF_8),
                    extraHeaders = mapOf("Allow" to "POST"),
                )
            }
            validateJsonContentTypePreBody(normalizedHeaders["content-type"], isOllamaApi = true)?.let { return it }
            return null
        }

        if (!method.equals("POST", ignoreCase = true) && !method.equals("DELETE", ignoreCase = true)) {
            return McpHttpResponse(
                statusCode = 405,
                statusReason = "Method Not Allowed",
                bodyBytes = JSONObject().put("error", "Method $method not allowed; use POST /mcp").toString().toByteArray(Charsets.UTF_8),
                extraHeaders = mapOf("Allow" to "POST, DELETE"),
            )
        }
        if (method.equals("POST", ignoreCase = true)) {
            validateJsonContentTypePreBody(normalizedHeaders["content-type"], isOllamaApi = false)?.let { return it }
        }

        val sessionKey = McpProtocolConstants.HEADER_SESSION_ID.lowercase(Locale.ROOT)
        if (normalizedHeaders.containsKey(sessionKey)) {
            val rawSid = normalizedHeaders[sessionKey].orEmpty().trim()
            if (!isValidSessionIdFormat(rawSid)) {
                return McpHttpResponse(
                    statusCode = 400,
                    statusReason = "Bad Request",
                    bodyBytes = JSONObject()
                        .put("error", "Bad Request: invalid Mcp-Session-Id header syntax")
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                )
            }
        }
        return null
    }

    suspend fun handleHttpRequest(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: String,
    ): McpHttpResponse {
        validateRequestPreBody(method, path, headers)?.let { return it }

        val cleanPath = path.substringBefore('?').trimEnd('/').ifBlank { "/" }
        val normalizedHeaders = headers.entries.associate { (k, v) -> k.lowercase(Locale.ROOT) to v }

        if (method.equals("GET", ignoreCase = true) && cleanPath == "/health") {
            val health = JSONObject()
                .put("status", "ok")
                .put("service", "harmony-mcp")
                .put("protocol_version", McpProtocolConstants.PROTOCOL_VERSION_LATEST)
                .put("tools", advertisedTools().size)
                .put("ollama_compat", true)
            return McpHttpResponse(200, "OK", bodyBytes = health.toString().toByteArray(Charsets.UTF_8))
        }

        if (method.equals("GET", ignoreCase = true) && cleanPath == OLLAMA_PATH_VERSION) {
            return handleOllamaVersion()
        }

        if (method.equals("GET", ignoreCase = true) && cleanPath == OLLAMA_PATH_TAGS) {
            return handleOllamaTags()
        }

        if (method.equals("GET", ignoreCase = true) && cleanPath == OLLAMA_PATH_PS) {
            return handleOllamaPs()
        }

        if (method.equals("POST", ignoreCase = true) && cleanPath == OLLAMA_PATH_SHOW) {
            return handleOllamaShow(body)
        }

        if (method.equals("POST", ignoreCase = true) && cleanPath == OLLAMA_PATH_CHAT) {
            return handleOllamaChat(body)
        }

        val sessionKey = McpProtocolConstants.HEADER_SESSION_ID.lowercase(Locale.ROOT)
        val hasSessionHeader = normalizedHeaders.containsKey(sessionKey)
        val incomingSessionId = normalizedHeaders[sessionKey]?.trim()

        if (method.equals("DELETE", ignoreCase = true)) {
            if (!hasSessionHeader || incomingSessionId.isNullOrEmpty()) {
                return McpHttpResponse(
                    statusCode = 400,
                    statusReason = "Bad Request",
                    bodyBytes = JSONObject().put("error", "Missing Mcp-Session-Id header for DELETE /mcp").toString().toByteArray(Charsets.UTF_8),
                )
            }
            val existed = removeSession(incomingSessionId)
            return if (existed) {
                McpHttpResponse(204, "No Content")
            } else {
                jsonErrorHttp(404, "Not Found", -32001, "Unknown, expired, or already revoked MCP session")
            }
        }

        if (exceedsJsonNestingDepth(body, MAX_JSON_NESTING_DEPTH)) {
            return jsonRpcResponse(
                id = JSONObject.NULL,
                result = null,
                errorCode = -32700,
                errorMessage = "Parse error: JSON nesting depth exceeds $MAX_JSON_NESTING_DEPTH limit",
                preferSse = false,
                sessionId = null,
            )
        }

        val reqObj = runCatching { JSONObject(body) }.getOrElse {
            return jsonRpcResponse(
                id = JSONObject.NULL,
                result = null,
                errorCode = -32700,
                errorMessage = "Parse error: invalid JSON body",
                preferSse = false,
                sessionId = null,
            )
        }

        val rpcMethod = reqObj.optString("method", "").trim()
        val hasId = reqObj.has("id") && !reqObj.isNull("id")
        val rpcId = if (hasId) reqObj.opt("id") else null
        val params = reqObj.optJSONObject("params") ?: JSONObject()
        val accept = normalizedHeaders["accept"].orEmpty().lowercase(Locale.ROOT)
        val preferSse = accept.contains(McpProtocolConstants.CONTENT_TYPE_SSE) &&
            !accept.contains(McpProtocolConstants.CONTENT_TYPE_JSON)

        // Enforce strict MCP session lifecycle: any non-initialize, non-discover request carrying
        // Mcp-Session-Id MUST reference an active, non-expired, non-revoked session (otherwise HTTP 404).
        // Also honor MCP 2026-07-28 (SEP-2575) stateless `_meta["io.modelcontextprotocol/protocolVersion"]`.
        var negotiatedProtocolVersion = McpProtocolConstants.PROTOCOL_VERSION_LATEST
        val reqMeta = params.optJSONObject("_meta")
        val statelessMetaVersion = reqMeta?.let { optNonNullString(it, META_KEY_PROTOCOL_VERSION).trim() }.orEmpty()
        if (statelessMetaVersion.isNotEmpty()) {
            if (statelessMetaVersion !in SUPPORTED_PROTOCOL_VERSIONS) {
                return jsonRpcResponse(
                    id = rpcId,
                    result = null,
                    errorCode = McpProtocolConstants.RPC_ERR_INVALID_PARAMS,
                    errorMessage = "Unsupported protocol version '$statelessMetaVersion'; supported: $SUPPORTED_PROTOCOL_VERSIONS",
                    preferSse = preferSse,
                    sessionId = null,
                    protocolVersion = McpProtocolConstants.PROTOCOL_VERSION_2026,
                )
            }
            negotiatedProtocolVersion = statelessMetaVersion
        }
        if (rpcMethod != "initialize" && rpcMethod != "server/discover" && hasSessionHeader) {
            val sid = incomingSessionId.orEmpty()
            val activeRecord = touchActiveSession(sid)
                ?: return jsonErrorHttp(
                    404,
                    "Not Found",
                    -32001,
                    "MCP session not found, expired, or revoked; call initialize to start a new session",
                )
            negotiatedProtocolVersion = activeRecord.protocolVersion
        }

        // JSON-RPC notifications (no id)
        if (!hasId) {
            return McpHttpResponse(
                statusCode = 202,
                statusReason = "Accepted",
                extraHeaders = buildSessionHeaders(incomingSessionId, negotiatedProtocolVersion),
            )
        }

        return when (rpcMethod) {
            "server/discover" -> {
                val supportedArr = JSONArray()
                for (v in SUPPORTED_PROTOCOL_VERSIONS) supportedArr.put(v)
                val discoverResult = JSONObject().apply {
                    put("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_2026)
                    put("supportedProtocolVersions", supportedArr)
                    put("endpoint", "/mcp")
                    put("capabilities", buildServerCapabilitiesJson())
                    put("serverInfo", buildServerInfoJson())
                }
                jsonRpcResponse(
                    id = rpcId,
                    result = discoverResult,
                    preferSse = preferSse,
                    sessionId = null,
                    protocolVersion = McpProtocolConstants.PROTOCOL_VERSION_2026,
                )
            }

            "initialize" -> {
                val sid = generateSessionId()
                val clientProto = params.optString("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_LATEST)
                val negotiated = when (clientProto) {
                    McpProtocolConstants.PROTOCOL_VERSION_2026 -> McpProtocolConstants.PROTOCOL_VERSION_2026
                    McpProtocolConstants.PROTOCOL_VERSION_2025_11 -> McpProtocolConstants.PROTOCOL_VERSION_2025_11
                    McpProtocolConstants.PROTOCOL_VERSION_COMPAT -> McpProtocolConstants.PROTOCOL_VERSION_COMPAT
                    else -> McpProtocolConstants.PROTOCOL_VERSION_LATEST
                }
                registerSession(sid, negotiated)
                val result = JSONObject().apply {
                    put("protocolVersion", negotiated)
                    put("capabilities", buildServerCapabilitiesJson())
                    put("serverInfo", buildServerInfoJson())
                }
                jsonRpcResponse(
                    id = rpcId,
                    result = result,
                    preferSse = preferSse,
                    sessionId = sid,
                    protocolVersion = negotiated,
                )
            }

            "ping" -> jsonRpcResponse(
                id = rpcId,
                result = JSONObject(),
                preferSse = preferSse,
                sessionId = incomingSessionId,
                protocolVersion = negotiatedProtocolVersion,
            )

            "tools/list" -> {
                val arr = JSONArray()
                for (t in advertisedTools()) arr.put(t.toJson())
                jsonRpcResponse(
                    id = rpcId,
                    result = JSONObject().put("tools", arr),
                    preferSse = preferSse,
                    sessionId = incomingSessionId,
                    protocolVersion = negotiatedProtocolVersion,
                )
            }

            "tools/call" -> {
                val toolName = params.optString("name", "").trim()
                if (toolName !in ALL_TOOL_NAMES) {
                    // MCP 2026-07-28 / kotlin-sdk 0.17.0 (#1120): unknown tools return protocol-level INVALID_PARAMS (-32602).
                    jsonRpcResponse(
                        id = rpcId,
                        result = null,
                        errorCode = McpProtocolConstants.RPC_ERR_INVALID_PARAMS,
                        errorMessage = "Unknown tool '$toolName'",
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                } else {
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    val toolResult = executeTool(toolName, args)
                    jsonRpcResponse(
                        id = rpcId,
                        result = toolResult.toJson(),
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                }
            }

            "resources/list" -> {
                val arr = JSONArray()
                for (r in advertisedResources()) arr.put(r.toJson())
                jsonRpcResponse(
                    id = rpcId,
                    result = JSONObject().put("resources", arr),
                    preferSse = preferSse,
                    sessionId = incomingSessionId,
                    protocolVersion = negotiatedProtocolVersion,
                )
            }

            "resources/read" -> {
                val uri = params.optString("uri", "").trim()
                if (uri == RESOURCE_HARMONY_STATUS) {
                    val statusResult = host.harmonyStatus()
                    val item = JSONObject()
                        .put("uri", uri)
                        .put("mimeType", "application/json")
                        .put("text", statusResult.combinedText)
                    jsonRpcResponse(
                        id = rpcId,
                        result = JSONObject().put("contents", JSONArray().put(item)),
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                } else {
                    // MCP SEP-2164 / kotlin-sdk 0.17.0 (#1172): unknown resource URI returns INVALID_PARAMS (-32602) with uri data.
                    jsonRpcResponse(
                        id = rpcId,
                        result = null,
                        errorCode = McpProtocolConstants.RPC_ERR_INVALID_PARAMS,
                        errorMessage = "Resource not found: $uri",
                        errorData = JSONObject().put("uri", uri),
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                }
            }

            "prompts/list" -> {
                val arr = JSONArray()
                for (p in advertisedPrompts()) arr.put(p.toJson())
                jsonRpcResponse(
                    id = rpcId,
                    result = JSONObject().put("prompts", arr),
                    preferSse = preferSse,
                    sessionId = incomingSessionId,
                    protocolVersion = negotiatedProtocolVersion,
                )
            }

            "prompts/get" -> {
                val pName = params.optString("name", "").trim()
                val pArgs = params.optJSONObject("arguments") ?: JSONObject()
                if (pName == PROMPT_HARMONY_ARABIC_OCR_SUMMARY) {
                    val text = McpContentSanitizer.sanitize(pArgs.optString("text", "")).sanitizedText.trim()
                    val promptMsg = McpPromptMessage(
                        role = "user",
                        content = McpContentBlock.Text(
                            if (text.isBlank()) {
                                "Summarize the OCR-extracted document concisely with key action items."
                            } else {
                                "Summarize the following OCR-extracted text concisely:\n\n$text"
                            },
                        ),
                    )
                    jsonRpcResponse(
                        id = rpcId,
                        result = JSONObject()
                            .put("description", "Summarize OCR-extracted Arabic/bilingual document")
                            .put("messages", JSONArray().put(promptMsg.toJson())),
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                } else {
                    jsonRpcResponse(
                        id = rpcId,
                        result = null,
                        errorCode = -32602,
                        errorMessage = "Unknown prompt: $pName",
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                }
            }

            "tasks/get" -> {
                val taskId = params.optString("taskId", "").trim()
                val task = synchronized(taskLock) { taskStates[taskId] }
                if (task != null) {
                    jsonRpcResponse(
                        id = rpcId,
                        result = task.toJson(),
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                } else {
                    jsonRpcResponse(
                        id = rpcId,
                        result = null,
                        errorCode = -32004,
                        errorMessage = "Task not found: $taskId",
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                }
            }

            "tasks/cancel" -> {
                val taskId = params.optString("taskId", "").trim()
                var cancelAction: (() -> Unit)? = null
                val cancelled = synchronized(taskLock) {
                    val existing = taskStates[taskId] ?: return@synchronized null
                    cancelAction = taskCancelActions.remove(taskId)
                    val updated = existing.copy(status = "cancelled", statusMessage = "Cancelled by MCP client")
                    taskStates[taskId] = updated
                    updated
                }
                if (cancelled != null) {
                    runCatching { cancelAction?.invoke() }
                    runCatching { onTaskCancel?.invoke(taskId) }
                    jsonRpcResponse(
                        id = rpcId,
                        result = cancelled.toJson(),
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                } else {
                    jsonRpcResponse(
                        id = rpcId,
                        result = null,
                        errorCode = -32004,
                        errorMessage = "Task not found: $taskId",
                        preferSse = preferSse,
                        sessionId = incomingSessionId,
                        protocolVersion = negotiatedProtocolVersion,
                    )
                }
            }

            else -> jsonRpcResponse(
                id = rpcId,
                result = null,
                errorCode = -32601,
                errorMessage = "Method not found: $rpcMethod",
                preferSse = preferSse,
                sessionId = incomingSessionId,
                protocolVersion = negotiatedProtocolVersion,
            )
        }
    }

    private suspend fun executeTool(toolName: String, args: JSONObject): McpToolCallResult {
        return try {
            when (toolName) {
                TOOL_HARMONY_CHAT -> {
                    val prompt = neutralizeControlTokens(args.optString("prompt", "")).trim()
                    if (prompt.isEmpty()) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Missing required parameter 'prompt'.")), isError = true)
                    } else {
                        host.harmonyChat(
                            prompt = prompt,
                            systemPrompt = args.optString("system_prompt", "").takeIf { it.isNotBlank() }?.let { neutralizeControlTokens(it) },
                            reasoningEffort = args.optString("reasoning_effort", "").takeIf { it.isNotBlank() },
                            maxTokens = if (args.has("max_tokens") && !args.isNull("max_tokens")) {
                                args.optInt("max_tokens", 1024).coerceIn(1, 4096)
                            } else {
                                null
                            },
                        )
                    }
                }
                TOOL_HARMONY_OCR_ARABIC -> {
                    val b64 = args.optString("image_base64", "").trim()
                    if (b64.isEmpty()) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Missing required parameter 'image_base64'.")), isError = true)
                    } else {
                        host.harmonyOcrArabic(
                            imageBase64 = b64,
                            autoOrient = args.optBoolean("auto_orient", true),
                        )
                    }
                }
                TOOL_HARMONY_GENERATE_IMAGE -> {
                    val prompt = args.optString("prompt", "").trim()
                    if (prompt.isEmpty()) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Missing required parameter 'prompt'.")), isError = true)
                    } else {
                        host.harmonyGenerateImage(
                            prompt = prompt,
                            aspectRatio = args.optString("aspect_ratio", "").takeIf { it.isNotBlank() },
                            qualityMode = args.optString("quality_mode", "").takeIf { it.isNotBlank() },
                        )
                    }
                }
                TOOL_HARMONY_STATUS -> host.harmonyStatus()
                TOOL_PHONE_DEVICE_STATUS -> redactToolResult(host.phoneDeviceStatus())
                TOOL_PHONE_CLIPBOARD_ACTION -> {
                    val act = args.optString("action", "").trim().lowercase(Locale.ROOT)
                    if (act != "read" && act != "write") {
                        McpToolCallResult(listOf(McpContentBlock.Text("Parameter 'action' must be 'read' or 'write'.")), isError = true)
                    } else {
                        val txt = args.optString("text", "").takeIf { it.isNotEmpty() }
                        if (act == "write" && txt.isNullOrBlank()) {
                            McpToolCallResult(listOf(McpContentBlock.Text("Missing required 'text' for clipboard write.")), isError = true)
                        } else {
                            requireLocalControlConfirmation(toolName, args, "clipboard:$act") {
                                redactToolResult(host.phoneClipboardAction(act, txt))
                            }
                        }
                    }
                }
                TOOL_PHONE_SET_TIMER_ALARM -> {
                    val kind = args.optString("kind", "").trim().lowercase(Locale.ROOT)
                    if (kind != "timer" && kind != "alarm") {
                        McpToolCallResult(listOf(McpContentBlock.Text("Parameter 'kind' must be 'timer' or 'alarm'.")), isError = true)
                    } else {
                        val sec = if (args.has("seconds") && !args.isNull("seconds")) args.optInt("seconds", -1) else null
                        val hr = if (args.has("hour") && !args.isNull("hour")) args.optInt("hour", -1) else null
                        val min = if (args.has("minute") && !args.isNull("minute")) args.optInt("minute", -1) else null
                        val lbl = McpContentSanitizer.sanitize(args.optString("label", "")).sanitizedText.trim().take(120).ifBlank { null }
                        if (kind == "timer" && (sec == null || sec !in 1..86_400)) {
                            McpToolCallResult(listOf(McpContentBlock.Text("Timer requires 'seconds' in 1..86400.")), isError = true)
                        } else if (kind == "alarm" && (hr == null || hr !in 0..23 || min == null || min !in 0..59)) {
                            McpToolCallResult(listOf(McpContentBlock.Text("Alarm requires 'hour' (0..23) and 'minute' (0..59).")), isError = true)
                        } else {
                            requireLocalControlConfirmation(toolName, args, "$kind:${lbl ?: "untitled"}") {
                                redactToolResult(host.phoneSetTimerAlarm(kind, sec, hr, min, lbl))
                            }
                        }
                    }
                }
                TOOL_PHONE_CREATE_NOTE_CALENDAR -> {
                    val kind = args.optString("kind", "").trim().lowercase(Locale.ROOT)
                    val title = McpContentSanitizer.sanitize(args.optString("title", "")).sanitizedText.trim().take(240)
                    val body = McpContentSanitizer.sanitize(args.optString("body", "")).sanitizedText.trim().take(8192).ifBlank { null }
                    val startMs = if (args.has("start_epoch_ms") && !args.isNull("start_epoch_ms")) args.optLong("start_epoch_ms", 0L).takeIf { it > 0L } else null
                    val endMs = if (args.has("end_epoch_ms") && !args.isNull("end_epoch_ms")) args.optLong("end_epoch_ms", 0L).takeIf { it > 0L } else null
                    if (kind != "note" && kind != "calendar") {
                        McpToolCallResult(listOf(McpContentBlock.Text("Parameter 'kind' must be 'note' or 'calendar'.")), isError = true)
                    } else if (title.isEmpty()) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Missing required parameter 'title'.")), isError = true)
                    } else {
                        requireLocalControlConfirmation(toolName, args, "$kind:$title") {
                            redactToolResult(host.phoneCreateNoteCalendar(kind, title, body, startMs, endMs))
                        }
                    }
                }
                TOOL_PHONE_OPEN_APP_OR_URL -> {
                    val rawUrl = args.optString("url", "").trim().ifBlank { null }
                    val rawPkg = args.optString("package_name", "").trim().ifBlank { null }
                    if (rawUrl == null && rawPkg == null) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Provide either 'url' or 'package_name'.")), isError = true)
                    } else if (rawUrl != null && !isSafePhoneLaunchUrl(rawUrl)) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Rejected unsafe URL scheme (only https://, mailto:, tel: permitted).")), isError = true)
                    } else if (rawPkg != null && !SAFE_PACKAGE_NAME_RE.matches(rawPkg)) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Rejected invalid Android package name '$rawPkg'.")), isError = true)
                    } else {
                        requireLocalControlConfirmation(toolName, args, rawUrl ?: rawPkg.orEmpty()) {
                            redactToolResult(host.phoneOpenAppOrUrl(rawUrl, rawPkg))
                        }
                    }
                }
                TOOL_PHONE_SHARE_CONTENT -> {
                    val txt = McpContentSanitizer.sanitize(args.optString("text", "")).sanitizedText.trim()
                    val subj = McpContentSanitizer.sanitize(args.optString("subject", "")).sanitizedText.trim().take(200).ifBlank { null }
                    val mime = args.optString("mime_type", "text/plain").trim().ifBlank { "text/plain" }
                    if (txt.isEmpty()) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Missing required parameter 'text'.")), isError = true)
                    } else {
                        val safeText = redactSecrets(txt)
                        requireLocalControlConfirmation(toolName, args, "share:${subj ?: safeText.take(48)}") {
                            redactToolResult(host.phoneShareContent(safeText, subj, mime))
                        }
                    }
                }
                TOOL_PHONE_OCR_SEARCHABLE_PDF -> {
                    val b64 = args.optString("image_base64", "").trim()
                    val fname = args.optString("filename", "").trim().ifBlank { null }
                    if (b64.isEmpty()) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Missing required parameter 'image_base64'.")), isError = true)
                    } else {
                        requireLocalControlConfirmation(toolName, args, "ocr_pdf:${fname ?: "waraqa_export.pdf"}") {
                            redactToolResult(host.phoneOcrSearchablePdf(b64, fname))
                        }
                    }
                }
                TOOL_QURAN_GROUNDING_RULES -> executeQuranGroundingRules()
                TOOL_QURAN_VERIFY_QUOTE -> executeQuranVerifyQuote(args)
                TOOL_QURAN_LOOKUP_AYAH -> executeQuranLookupAyah(args)
                TOOL_QURAN_METADATA -> executeQuranMetadata(args)
                else -> McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Unknown tool '$toolName'. Available: $ALL_TOOL_NAMES")),
                    isError = true,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            McpToolCallResult(
                content = listOf(McpContentBlock.Text("Tool '$toolName' execution failed: ${redactSecrets(t.message ?: t.javaClass.simpleName)}")),
                isError = true,
            )
        }
    }

    private fun executeQuranGroundingRules(): McpToolCallResult {
        val nonce = mintGroundingNonce()
        val rulesText = buildString {
            appendLine("# Harmony Offline Quran Grounding Protocol (100.00% Verbatim Hafs Uthmani)")
            appendLine("1. VERBATIM CITATION ONLY (naql): NEVER quote Arabic Quranic text from parametric memory when offline tools are available. Fetch verbatim via `quran_lookup_ayah` or verify via `quran_verify_quote`.")
            appendLine("2. ZERO-CORRUPTION INTEGRITY: Preserve every consonant, Harakah, Shadda, Sukun, Dagger Alif (U+0670), Alif Wasla (U+0671), Waqf mark (U+06D6..U+06DC), End-of-Ayah medallion ۝ (U+06DD), and Sajdah mark ۩ (U+06E9) verbatim. NEVER paraphrase Arabic verses.")
            appendLine("3. FAIL CLOSED ON UNAVAILABILITY: If the local verifier or canonical Hafs DB is unavailable, explicitly inform the user that offline verification is unavailable and do NOT fabricate or recite verses from memory without explicit user opt-in.")
            appendLine("4. TRANSPARENT EPISTEMIC SEPARATION: Clearly distinguish verbatim Quranic text (naql), attributed classical tafsir (riwaya), and personal/analytical reflection (tadabbur).")
            appendLine("5. COMPLETE STRUCTURAL GROUNDING: Use `quran_metadata` for exact 114-Surah, 6,236-Ayah, 30-Juz, 604-Madani-page, and 15-Sajdah (including 22:77) facts.")
            appendLine("GROUNDING_NONCE: $nonce")
            append("<grounding_nonce>$nonce</grounding_nonce>")
        }
        val structured = JSONObject()
            .put("ok", true)
            .put("grounding_nonce", nonce)
            .put("riwayah", "Hafs 'an 'Asim")
            .put("fail_closed", true)
            .put("preserve_u06dd", true)
            .put("rules", rulesText)
        return McpToolCallResult(
            content = listOf(McpContentBlock.Text(rulesText)),
            isError = false,
            structuredContentJson = structured.toString(),
        )
    }

    private suspend fun executeQuranVerifyQuote(args: JSONObject): McpToolCallResult {
        // Sanitize while explicitly preserving U+06DD (۝) via McpContentSanitizer carve-out!
        // Use null-safe JSON string reads so Android AOSP org.json never returns literal "null".
        val text = McpContentSanitizer.sanitize(optNonNullString(args, "text")).sanitizedText.trim()
        val expectedRef = optNonNullString(args, "expected_ref").trim().ifBlank { null }
        if (text.isEmpty()) {
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text("Missing required parameter 'text' for quran_verify_quote.")),
                isError = true,
            )
        }
        if (expectedRef != null && QuranMetadataCatalog.parseVerseRef(expectedRef) == null) {
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text("Invalid or out-of-range expected_ref '$expectedRef'.")),
                isError = true,
            )
        }
        return redactToolResult(host.quranVerifyQuote(text = text, expectedRef = expectedRef))
    }

    private suspend fun executeQuranLookupAyah(args: JSONObject): McpToolCallResult {
        val rawRef = optNonNullString(args, "ref").trim().ifBlank { null }
        val surah = if (args.has("surah") && !args.isNull("surah")) args.optInt("surah", -1) else null
        val ayah = if (args.has("ayah") && !args.isNull("ayah")) args.optInt("ayah", -1) else null
        val ayahEnd = if (args.has("ayah_end") && !args.isNull("ayah_end")) args.optInt("ayah_end", -1) else null
        val query = McpContentSanitizer.sanitize(optNonNullString(args, "query")).sanitizedText.trim().ifBlank { null }
        val rawNonce = sanitizeGroundingNonce(optNonNullString(args, "grounding_nonce"))

        var normRef = rawRef
        var normSurah = surah
        var normAyah = ayah
        var normAyahEnd = ayahEnd

        if (rawRef != null) {
            val parsed = QuranMetadataCatalog.parseVerseRef(rawRef)
                ?: return McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Invalid or out-of-range Quran reference '$rawRef' (valid: 1..114 and exact Surah ayah bounds).")),
                    isError = true,
                )
            if (parsed.ayahEnd - parsed.ayahStart + 1 > MAX_QURAN_LOOKUP_AYAH_RANGE) {
                return McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Quran ayah range '$rawRef' exceeds max $MAX_QURAN_LOOKUP_AYAH_RANGE ayahs per lookup.")),
                    isError = true,
                )
            }
            normRef = parsed.verseKey
            normSurah = parsed.surah
            normAyah = parsed.ayahStart
            normAyahEnd = parsed.ayahEnd
        } else if (surah != null) {
            val sm = QuranMetadataCatalog.surahOrNull(surah)
                ?: return McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Surah $surah is out of range (valid: 1..${QuranMetadataCatalog.TOTAL_SURAHS}).")),
                    isError = true,
                )
            if (ayah == null) {
                if (query == null) {
                    return McpToolCallResult(
                        content = listOf(McpContentBlock.Text("Provide 'ayah' alongside 'surah' (e.g., surah=$surah, ayah=1) or pass 'ref' / Arabic 'query'.")),
                        isError = true,
                    )
                }
            } else {
                val endA = ayahEnd ?: ayah
                if (ayah !in 1..sm.ayahCount || endA !in ayah..sm.ayahCount) {
                    return McpToolCallResult(
                        content = listOf(McpContentBlock.Text("Ayah range $surah:$ayah-$endA is out of range for Surah ${sm.nameEnglish} (${sm.ayahCount} ayahs).")),
                        isError = true,
                    )
                }
                if (endA - ayah + 1 > MAX_QURAN_LOOKUP_AYAH_RANGE) {
                    return McpToolCallResult(
                        content = listOf(McpContentBlock.Text("Quran ayah range $surah:$ayah-$endA exceeds max $MAX_QURAN_LOOKUP_AYAH_RANGE ayahs per lookup.")),
                        isError = true,
                    )
                }
                normRef = if (endA > ayah) "$surah:$ayah-$endA" else "$surah:$ayah"
                normAyahEnd = endA
            }
        } else if (query == null) {
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text("Provide 'ref' (e.g. '2:255'), 'surah'+'ayah', or Arabic 'query'.")),
                isError = true,
            )
        }

        val baseRes = redactToolResult(
            host.quranLookupAyah(
                ref = normRef,
                surah = normSurah,
                ayah = normAyah,
                ayahEnd = normAyahEnd,
                query = query,
            ),
        )
        if (baseRes.isError || isRecognizedGroundingNonce(rawNonce)) {
            return baseRes
        }
        // Clean-room grounding nudge when caller has not yet acknowledged quran_grounding_rules
        val warningText = "[Grounding notice: Call quran_grounding_rules and pass grounding_nonce; quote canonical Hafs Uthmani text verbatim without modifying diacritics or U+06DD.]"
        val updatedStructured = baseRes.structuredContentJson?.let { raw ->
            runCatching {
                JSONObject(raw).put("grounding_warning", warningText).toString()
            }.getOrDefault(raw)
        }
        return baseRes.copy(
            content = baseRes.content + McpContentBlock.Text(warningText),
            structuredContentJson = updatedStructured,
        )
    }

    private fun executeQuranMetadata(args: JSONObject): McpToolCallResult {
        val resultObj = QuranMetadataCatalog.queryMetadataJson(args)
        val ok = resultObj.optBoolean("ok", false)
        return McpToolCallResult(
            content = listOf(McpContentBlock.Text(resultObj.toString())),
            isError = !ok,
            structuredContentJson = resultObj.toString(),
        )
    }

    private fun mintGroundingNonce(): String {
        val bytes = ByteArray(8)
        secureRandom.nextBytes(bytes)
        val nonce = "hgnd-" + bytes.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
        synchronized(groundingNonceLock) {
            issuedGroundingNonces[nonce] = clockMs()
        }
        return nonce
    }

    private fun isRecognizedGroundingNonce(nonce: String): Boolean {
        if (nonce.isBlank()) return false
        return synchronized(groundingNonceLock) {
            issuedGroundingNonces.containsKey(nonce)
        }
    }

    private fun sanitizeGroundingNonce(raw: String): String =
        raw.trim()
            .removePrefix("<grounding_nonce>")
            .removeSuffix("</grounding_nonce>")
            .removePrefix("GROUNDING_NONCE:")
            .trim()

    private fun optNonNullString(obj: JSONObject, key: String): String =
        if (!obj.has(key) || obj.isNull(key)) "" else obj.optString(key, "")

    private suspend fun requireLocalControlConfirmation(
        toolName: String,
        @Suppress("UNUSED_PARAMETER") args: JSONObject,
        summary: String,
        block: suspend () -> McpToolCallResult,
    ): McpToolCallResult {
        // Fail closed whenever no interactive on-device confirmation callback is bound:
        // NEVER trust caller-supplied JSON flags such as args["confirmed"]!
        val confirmCb = localControlConfirmCallback
        val approved = if (confirmCb != null) {
            runCatching { confirmCb.invoke(toolName, redactSecrets(summary)) }.getOrDefault(false)
        } else {
            false
        }
        if (!approved) {
            val payload = JSONObject()
                .put("error_code", "confirmation_required")
                .put("tool", toolName)
                .put("summary", redactSecrets(summary))
                .toString()
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text("Explicit user confirmation required before executing '$toolName'.")),
                isError = true,
                structuredContentJson = payload,
            )
        }
        return block()
    }

    private fun redactToolResult(res: McpToolCallResult): McpToolCallResult = res.copy(
        content = res.content.map { blk ->
            when (blk) {
                is McpContentBlock.Text -> McpContentBlock.Text(redactSecrets(blk.text))
                else -> blk
            }
        },
        structuredContentJson = res.structuredContentJson?.let { redactSecrets(it) },
    )

    private fun buildServerCapabilitiesJson(): JSONObject = JSONObject()
        .put("tools", JSONObject().put("listChanged", false))
        .put("resources", JSONObject().put("listChanged", false))
        .put("prompts", JSONObject().put("listChanged", false))
        .put("tasks", JSONObject())

    private fun buildServerInfoJson(): JSONObject = JSONObject()
        .put("name", "Harmony")
        .put("handle", McpServerStore.LOCAL_PHONE_HANDLE)
        .put("version", serverVersion)

    private fun validateJsonContentTypePreBody(
        contentTypeHeader: String?,
        isOllamaApi: Boolean,
    ): McpHttpResponse? {
        val raw = contentTypeHeader?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (hasCommaJoinedContentType(raw)) {
            val msg = "Bad Request: comma-joined Content-Type header rejected"
            return if (isOllamaApi) {
                ollamaErrorHttp(400, "Bad Request", msg)
            } else {
                jsonErrorHttp(400, "Bad Request", -32700, msg)
            }
        }
        if (!isValidJsonContentTypeHeader(raw)) {
            val safeCt = sanitizePathForLog(raw, maxLen = 96)
            val msg = "Unsupported Media Type '$safeCt'; expected application/json"
            return if (isOllamaApi) {
                ollamaErrorHttp(415, "Unsupported Media Type", msg)
            } else {
                jsonErrorHttp(415, "Unsupported Media Type", -32700, msg)
            }
        }
        return null
    }

    private fun jsonRpcResponse(
        id: Any?,
        result: JSONObject?,
        errorCode: Int = 0,
        errorMessage: String = "",
        errorData: JSONObject? = null,
        preferSse: Boolean,
        sessionId: String?,
        protocolVersion: String = McpProtocolConstants.PROTOCOL_VERSION_LATEST,
    ): McpHttpResponse {
        val envelope = JSONObject().apply {
            put("jsonrpc", McpProtocolConstants.JSONRPC_VERSION)
            put("id", id ?: JSONObject.NULL)
            if (result != null) {
                put("result", result)
            } else {
                val errObj = JSONObject()
                    .put("code", errorCode)
                    .put("message", errorMessage)
                if (errorData != null) errObj.put("data", errorData)
                put("error", errObj)
            }
        }
        val extra = buildSessionHeaders(sessionId, protocolVersion)
        return if (preferSse) {
            val ssePayload = "event: message\ndata: ${envelope}\n\n"
            McpHttpResponse(
                statusCode = 200,
                statusReason = "OK",
                contentType = "text/event-stream; charset=utf-8",
                bodyBytes = ssePayload.toByteArray(Charsets.UTF_8),
                extraHeaders = extra + ("Cache-Control" to "no-cache"),
            )
        } else {
            McpHttpResponse(
                statusCode = 200,
                statusReason = "OK",
                contentType = "application/json; charset=utf-8",
                bodyBytes = envelope.toString().toByteArray(Charsets.UTF_8),
                extraHeaders = extra,
            )
        }
    }

    private data class ActiveLocalModelMetadata(
        val modelId: String,
        val loaded: Boolean,
        val contextLength: Int,
        val sizeBytes: Long,
    )

    private suspend fun resolveActiveLocalModelMetadata(): ActiveLocalModelMetadata {
        val fallback = defaultModelIdProvider().trim().ifEmpty { ApiHubConfig.DEFAULT_MODEL_ID }
        val statusRes = runCatching { host.harmonyStatus() }.getOrNull()
            ?: return ActiveLocalModelMetadata(fallback, loaded = true, contextLength = DEFAULT_OLLAMA_CONTEXT_LENGTH, sizeBytes = 0L)
        val candidateJson = statusRes.structuredContentJson?.takeIf { it.isNotBlank() }
            ?: statusRes.combinedText.trim().takeIf { it.startsWith("{") }
        if (candidateJson != null && !exceedsJsonNestingDepth(candidateJson, MAX_JSON_NESTING_DEPTH)) {
            val obj = runCatching { JSONObject(candidateJson) }.getOrNull()
            if (obj != null) {
                var resolvedId = fallback
                for (key in listOf("model", "model_id", "active_model", "loaded_model")) {
                    val v = optNonNullString(obj, key).trim()
                    if (v.isNotEmpty()) {
                        resolvedId = v
                        break
                    }
                }
                val explicitlyUnloaded =
                    (obj.has("loaded") && !obj.optBoolean("loaded", true)) ||
                        (obj.has("running") && !obj.optBoolean("running", true)) ||
                        optNonNullString(obj, "status").equals("stopped", ignoreCase = true) ||
                        optNonNullString(obj, "status").equals("unloaded", ignoreCase = true)
                val ctx = listOf("context_length", "n_ctx", "max_context")
                    .firstNotNullOfOrNull { k ->
                        if (obj.has(k) && !obj.isNull(k)) obj.optInt(k, 0).takeIf { it > 0 } else null
                    }
                    ?: DEFAULT_OLLAMA_CONTEXT_LENGTH
                val sizeB = listOf("size", "size_bytes", "model_size_bytes")
                    .firstNotNullOfOrNull { k ->
                        if (obj.has(k) && !obj.isNull(k)) obj.optLong(k, -1L).takeIf { it >= 0L } else null
                    }
                    ?: 0L
                return ActiveLocalModelMetadata(
                    modelId = resolvedId,
                    loaded = !explicitlyUnloaded,
                    contextLength = ctx,
                    sizeBytes = sizeB,
                )
            }
        }
        return ActiveLocalModelMetadata(fallback, loaded = true, contextLength = DEFAULT_OLLAMA_CONTEXT_LENGTH, sizeBytes = 0L)
    }

    private suspend fun resolveActiveLocalModelId(): String =
        resolveActiveLocalModelMetadata().modelId

    private fun buildOllamaModelDetailsJson(): JSONObject = JSONObject()
        .put("parent_model", "")
        .put("format", "q4rm")
        .put("family", "qwen4")
        .put("families", JSONArray().put("qwen4"))
        .put("parameter_size", "local")
        .put("quantization_level", "Q4")

    private fun handleOllamaVersion(): McpHttpResponse {
        val payload = JSONObject()
            .put("version", serverVersion)
            .put("harmony_compat", "ollama")
        return McpHttpResponse(
            statusCode = 200,
            statusReason = "OK",
            contentType = "application/json; charset=utf-8",
            bodyBytes = payload.toString().toByteArray(Charsets.UTF_8),
        )
    }

    private suspend fun handleOllamaTags(): McpHttpResponse {
        val meta = resolveActiveLocalModelMetadata()
        val nowIso = Instant.ofEpochMilli(clockMs()).toString()
        val modelEntry = JSONObject()
            .put("name", meta.modelId)
            .put("model", meta.modelId)
            .put("modified_at", nowIso)
            .put("size", meta.sizeBytes)
            .put("digest", "local-offline")
            .put("details", buildOllamaModelDetailsJson())
        val payload = JSONObject().put("models", JSONArray().put(modelEntry))
        return McpHttpResponse(
            statusCode = 200,
            statusReason = "OK",
            contentType = "application/json; charset=utf-8",
            bodyBytes = payload.toString().toByteArray(Charsets.UTF_8),
        )
    }

    private suspend fun handleOllamaPs(): McpHttpResponse {
        val meta = resolveActiveLocalModelMetadata()
        val modelsArr = JSONArray()
        if (meta.loaded) {
            val expiresIso = Instant.ofEpochMilli(clockMs() + DEFAULT_SESSION_TTL_MS).toString()
            modelsArr.put(
                JSONObject()
                    .put("name", meta.modelId)
                    .put("model", meta.modelId)
                    .put("size", meta.sizeBytes)
                    .put("digest", "local-offline")
                    .put("details", buildOllamaModelDetailsJson())
                    .put("expires_at", expiresIso)
                    .put("size_vram", meta.sizeBytes)
                    .put("context_length", meta.contextLength),
            )
        }
        val payload = JSONObject().put("models", modelsArr)
        return McpHttpResponse(
            statusCode = 200,
            statusReason = "OK",
            contentType = "application/json; charset=utf-8",
            bodyBytes = payload.toString().toByteArray(Charsets.UTF_8),
        )
    }

    private suspend fun handleOllamaShow(body: String): McpHttpResponse {
        if (exceedsJsonNestingDepth(body, MAX_JSON_NESTING_DEPTH)) {
            return ollamaErrorHttp(400, "Bad Request", "JSON nesting depth exceeds $MAX_JSON_NESTING_DEPTH limit")
        }
        val trimmed = body.trim()
        val reqObj = if (trimmed.isEmpty()) {
            JSONObject()
        } else {
            runCatching { JSONObject(trimmed) }.getOrElse {
                return ollamaErrorHttp(400, "Bad Request", "Invalid JSON request body for POST /api/show")
            }
        }
        val meta = resolveActiveLocalModelMetadata()
        val requestedModel = optNonNullString(reqObj, "model")
            .ifBlank { optNonNullString(reqObj, "name") }
            .trim()
        val fellBack = requestedModel.isNotEmpty() && !requestedModel.equals(meta.modelId, ignoreCase = true)
        val nowIso = Instant.ofEpochMilli(clockMs()).toString()
        val capabilities = JSONArray()
            .put("completion")
            .put("thinking")
            .put("tools")
        val modelInfo = JSONObject()
            .put("general.architecture", "qwen4")
            .put("general.file_type", "q4rm")
            .put("qwen4.context_length", meta.contextLength)
        val payload = JSONObject()
            .put("modelfile", "FROM ${meta.modelId}")
            .put("parameters", "num_ctx ${meta.contextLength}")
            .put("template", "{{ .Prompt }}")
            .put("details", buildOllamaModelDetailsJson())
            .put("model_info", modelInfo)
            .put("capabilities", capabilities)
            .put("modified_at", nowIso)
        val extra = if (fellBack) mapOf("X-Harmony-Model-Fallback" to meta.modelId) else emptyMap()
        return McpHttpResponse(
            statusCode = 200,
            statusReason = "OK",
            contentType = "application/json; charset=utf-8",
            bodyBytes = payload.toString().toByteArray(Charsets.UTF_8),
            extraHeaders = extra,
        )
    }

    private suspend fun handleOllamaChat(body: String): McpHttpResponse {
        if (exceedsJsonNestingDepth(body, MAX_JSON_NESTING_DEPTH)) {
            return ollamaErrorHttp(400, "Bad Request", "JSON nesting depth exceeds $MAX_JSON_NESTING_DEPTH limit")
        }
        val reqObj = runCatching { JSONObject(body) }.getOrElse {
            return ollamaErrorHttp(400, "Bad Request", "Invalid JSON request body for POST /api/chat")
        }

        val activeModel = resolveActiveLocalModelId()
        val requestedModel = optNonNullString(reqObj, "model").trim()
        // Graceful fallback to Harmony's currently loaded local model when an Ollama client
        // omits `model` or passes a generic alias (e.g. "llama3", "qwen3").
        val resolvedModel = if (requestedModel.isEmpty() || !requestedModel.equals(activeModel, ignoreCase = true)) {
            activeModel
        } else {
            requestedModel
        }
        val fellBackToActiveModel = requestedModel.isNotEmpty() && !requestedModel.equals(activeModel, ignoreCase = true)

        val optionsObj = reqObj.optJSONObject("options")
        val hasExplicitZeroPredict =
            (optionsObj != null && optionsObj.has("num_predict") && !optionsObj.isNull("num_predict") && optionsObj.optInt("num_predict", -1) == 0) ||
                (reqObj.has("max_tokens") && !reqObj.isNull("max_tokens") && reqObj.optInt("max_tokens", -1) == 0)

        // Ollama `/api/chat` defaults to NDJSON streaming unless `"stream": false` is explicitly requested.
        val stream = reqObj.optBoolean("stream", true)
        val extraHeaders = buildMap {
            if (fellBackToActiveModel) {
                put("X-Harmony-Model-Fallback", resolvedModel)
            }
            if (stream) {
                put("Cache-Control", "no-cache")
            }
        }

        // Ollama/llama.cpp#35893: num_predict == 0 performs zero-token warm-load ack (including
        // standard Ollama pings with empty `messages: []`) without running generation.
        if (hasExplicitZeroPredict) {
            val nowIso = Instant.ofEpochMilli(clockMs()).toString()
            val doneObj = JSONObject()
                .put("model", resolvedModel)
                .put("created_at", nowIso)
                .put("message", JSONObject().put("role", "assistant").put("content", ""))
                .put("done", true)
                .put("done_reason", "load")
                .put("total_duration", 0L)
                .put("eval_count", 0)
            return if (!stream) {
                McpHttpResponse(
                    statusCode = 200,
                    statusReason = "OK",
                    contentType = "application/json; charset=utf-8",
                    bodyBytes = doneObj.toString().toByteArray(Charsets.UTF_8),
                    extraHeaders = extraHeaders,
                )
            } else {
                McpHttpResponse(
                    statusCode = 200,
                    statusReason = "OK",
                    contentType = CONTENT_TYPE_NDJSON,
                    bodyBytes = (doneObj.toString() + "\n").toByteArray(Charsets.UTF_8),
                    extraHeaders = extraHeaders,
                )
            }
        }

        val messagesArr = reqObj.optJSONArray("messages")
        if (messagesArr == null || messagesArr.length() == 0) {
            return ollamaErrorHttp(400, "Bad Request", "Missing non-empty 'messages' array")
        }

        val systemParts = mutableListOf<String>()
        val turns = mutableListOf<Pair<String, String>>()
        for (i in 0 until messagesArr.length()) {
            val msgObj = messagesArr.optJSONObject(i) ?: continue
            val role = optNonNullString(msgObj, "role").trim().lowercase(Locale.ROOT).ifEmpty { "user" }
            val rawContent = optNonNullString(msgObj, "content")
            val content = neutralizeControlTokens(rawContent).trim()
            if (content.isEmpty()) continue
            if (role == "system") {
                systemParts += content
            } else {
                turns += role to content
            }
        }
        if (turns.isEmpty()) {
            return ollamaErrorHttp(400, "Bad Request", "At least one non-empty user/assistant message is required")
        }

        val systemPrompt = systemParts.joinToString("\n\n").ifBlank { null }
        val prompt = if (turns.size == 1 && turns.first().first == "user") {
            turns.first().second
        } else {
            turns.joinToString("\n") { (role, content) -> "${role.replaceFirstChar { it.uppercase(Locale.ROOT) }}: $content" }
        }

        val maxTokens = when {
            optionsObj != null && optionsObj.has("num_predict") && !optionsObj.isNull("num_predict") ->
                optionsObj.optInt("num_predict", 1024).takeIf { it > 0 }?.coerceIn(1, 4096)
            reqObj.has("max_tokens") && !reqObj.isNull("max_tokens") ->
                reqObj.optInt("max_tokens", 1024).takeIf { it > 0 }?.coerceIn(1, 4096)
            else -> null
        }

        val reasoningEffort = when {
            reqObj.has("reasoning_effort") && !reqObj.isNull("reasoning_effort") ->
                optNonNullString(reqObj, "reasoning_effort").trim().ifBlank { null }
            reqObj.has("think") && !reqObj.isNull("think") -> {
                val thinkVal = reqObj.opt("think")
                when (thinkVal) {
                    is Boolean -> if (thinkVal) "medium" else "off"
                    is String -> thinkVal.trim().lowercase(Locale.ROOT).let {
                        when (it) {
                            "false", "off", "none", "0" -> "off"
                            "true", "on", "1" -> "medium"
                            else -> it.ifBlank { null }
                        }
                    }
                    else -> null
                }
            }
            else -> null
        }

        val startMs = clockMs()
        val chatResult = try {
            host.harmonyChat(
                prompt = prompt,
                systemPrompt = systemPrompt,
                reasoningEffort = reasoningEffort,
                maxTokens = maxTokens,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return ollamaErrorHttp(500, "Internal Server Error", redactSecrets(t.message ?: t.javaClass.simpleName))
        }

        if (chatResult.isError) {
            val errMsg = redactSecrets(chatResult.combinedText.ifBlank { "Local model execution failed" })
            return ollamaErrorHttp(500, "Internal Server Error", errMsg)
        }

        val rawAssistantText = redactSecrets(chatResult.combinedText)
        val split = splitThinkingAndContent(rawAssistantText, chatResult.structuredContentJson)
        val thinkingText = redactSecrets(split.thinking)
        val assistantText = redactSecrets(split.content)
        val doneReason = resolveOllamaDoneReason(chatResult, split.thinkingUnclosed)
        val nowMs = clockMs()
        val nowIso = Instant.ofEpochMilli(nowMs).toString()
        val totalDurationNs = ((nowMs - startMs).coerceAtLeast(0L)) * 1_000_000L
        val combinedWordSource = if (thinkingText.isNotEmpty() && assistantText.isNotEmpty()) {
            "$thinkingText $assistantText"
        } else {
            assistantText.ifEmpty { thinkingText }
        }
        val approxEvalCount = combinedWordSource.split(Regex("\\s+")).count { it.isNotEmpty() }
            .coerceAtLeast(if (combinedWordSource.isEmpty()) 0 else 1)

        return if (!stream) {
            val msgJson = JSONObject()
                .put("role", "assistant")
                .put("content", assistantText)
            if (thinkingText.isNotEmpty()) {
                msgJson.put("thinking", thinkingText)
            }
            val payload = JSONObject()
                .put("model", resolvedModel)
                .put("created_at", nowIso)
                .put("message", msgJson)
                .put("done", true)
                .put("done_reason", doneReason)
                .put("total_duration", totalDurationNs)
                .put("eval_count", approxEvalCount)
            McpHttpResponse(
                statusCode = 200,
                statusReason = "OK",
                contentType = "application/json; charset=utf-8",
                bodyBytes = payload.toString().toByteArray(Charsets.UTF_8),
                extraHeaders = extraHeaders,
            )
        } else {
            val ndjson = StringBuilder(assistantText.length + thinkingText.length + 384)
            if (thinkingText.isNotEmpty()) {
                val thinkChunk = JSONObject()
                    .put("model", resolvedModel)
                    .put("created_at", nowIso)
                    .put(
                        "message",
                        JSONObject()
                            .put("role", "assistant")
                            .put("content", "")
                            .put("thinking", thinkingText),
                    )
                    .put("done", false)
                ndjson.append(thinkChunk.toString()).append('\n')
            }
            if (assistantText.isNotEmpty()) {
                val chunkLine = JSONObject()
                    .put("model", resolvedModel)
                    .put("created_at", nowIso)
                    .put(
                        "message",
                        JSONObject()
                            .put("role", "assistant")
                            .put("content", assistantText),
                    )
                    .put("done", false)
                ndjson.append(chunkLine.toString()).append('\n')
            }
            val doneLine = JSONObject()
                .put("model", resolvedModel)
                .put("created_at", nowIso)
                .put(
                    "message",
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", ""),
                )
                .put("done", true)
                .put("done_reason", doneReason)
                .put("total_duration", totalDurationNs)
                .put("eval_count", approxEvalCount)
            ndjson.append(doneLine.toString()).append('\n')
            McpHttpResponse(
                statusCode = 200,
                statusReason = "OK",
                contentType = CONTENT_TYPE_NDJSON,
                bodyBytes = ndjson.toString().toByteArray(Charsets.UTF_8),
                extraHeaders = extraHeaders,
            )
        }
    }

    private fun ollamaErrorHttp(httpCode: Int, reason: String, msg: String): McpHttpResponse {
        val body = JSONObject().put("error", msg)
        return McpHttpResponse(
            statusCode = httpCode,
            statusReason = reason,
            contentType = "application/json; charset=utf-8",
            bodyBytes = body.toString().toByteArray(Charsets.UTF_8),
        )
    }

    private fun jsonErrorHttp(httpCode: Int, reason: String, rpcCode: Int, msg: String): McpHttpResponse {
        val body = JSONObject()
            .put("jsonrpc", McpProtocolConstants.JSONRPC_VERSION)
            .put("error", JSONObject().put("code", rpcCode).put("message", msg))
        return McpHttpResponse(
            statusCode = httpCode,
            statusReason = reason,
            bodyBytes = body.toString().toByteArray(Charsets.UTF_8),
        )
    }

    private fun buildSessionHeaders(
        sessionId: String?,
        protocolVersion: String = McpProtocolConstants.PROTOCOL_VERSION_LATEST,
    ): Map<String, String> = buildMap {
        put(McpProtocolConstants.HEADER_PROTOCOL_VERSION, protocolVersion.ifBlank { McpProtocolConstants.PROTOCOL_VERSION_LATEST })
        if (!sessionId.isNullOrBlank()) {
            put(McpProtocolConstants.HEADER_SESSION_ID, sessionId)
        }
    }

    private fun generateSessionId(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return "hrm_mcp_" + bytes.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
    }

    companion object {
        const val MAX_ACTIVE_SESSIONS = 64
        const val MAX_TRACKED_TASKS = 256
        const val MAX_ISSUED_GROUNDING_NONCES = 256
        const val MAX_QURAN_LOOKUP_AYAH_RANGE = 20
        const val MAX_SESSION_ID_LENGTH = 128
        const val MAX_JSON_NESTING_DEPTH = 32
        const val MAX_LOG_LINE_CHARS = 4096
        const val DEFAULT_OLLAMA_CONTEXT_LENGTH = 32_768
        const val DEFAULT_SESSION_TTL_MS = 30L * 60L * 1000L // 30 minutes
        const val OLLAMA_PATH_VERSION = "/api/version"
        const val OLLAMA_PATH_TAGS = "/api/tags"
        const val OLLAMA_PATH_PS = "/api/ps"
        const val OLLAMA_PATH_SHOW = "/api/show"
        const val OLLAMA_PATH_CHAT = "/api/chat"
        const val META_KEY_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion"
        const val CONTENT_TYPE_NDJSON = "application/x-ndjson; charset=utf-8"
        val SUPPORTED_PROTOCOL_VERSIONS = listOf(
            McpProtocolConstants.PROTOCOL_VERSION_2026,
            McpProtocolConstants.PROTOCOL_VERSION_2025_11,
            McpProtocolConstants.PROTOCOL_VERSION_LATEST,
            McpProtocolConstants.PROTOCOL_VERSION_COMPAT,
        )
        private val SINGLE_VALUE_SECURITY_HEADERS = setOf(
            "host",
            "origin",
            "authorization",
            "x-api-key",
            "content-type",
            "content-length",
            "transfer-encoding",
            McpProtocolConstants.HEADER_SESSION_ID.lowercase(Locale.ROOT),
        )
        const val TOOL_HARMONY_CHAT = "harmony_chat"
        const val TOOL_HARMONY_OCR_ARABIC = "harmony_ocr_arabic"
        const val TOOL_HARMONY_GENERATE_IMAGE = "harmony_generate_image"
        const val TOOL_HARMONY_STATUS = "harmony_status"
        const val TOOL_PHONE_DEVICE_STATUS = "phone_device_status"
        const val TOOL_PHONE_CLIPBOARD_ACTION = "phone_clipboard_action"
        const val TOOL_PHONE_SET_TIMER_ALARM = "phone_set_timer_alarm"
        const val TOOL_PHONE_CREATE_NOTE_CALENDAR = "phone_create_note_calendar"
        const val TOOL_PHONE_OPEN_APP_OR_URL = "phone_open_app_or_url"
        const val TOOL_PHONE_SHARE_CONTENT = "phone_share_content"
        const val TOOL_PHONE_OCR_SEARCHABLE_PDF = "phone_ocr_searchable_pdf"
        const val TOOL_QURAN_GROUNDING_RULES = "quran_grounding_rules"
        const val TOOL_QURAN_VERIFY_QUOTE = "quran_verify_quote"
        const val TOOL_QURAN_LOOKUP_AYAH = "quran_lookup_ayah"
        const val TOOL_QURAN_METADATA = "quran_metadata"
        const val RESOURCE_HARMONY_STATUS = "harmony://status"
        const val PROMPT_HARMONY_ARABIC_OCR_SUMMARY = "harmony_arabic_ocr_summary"

        val CORE_TOOL_NAMES = listOf(
            TOOL_HARMONY_CHAT,
            TOOL_HARMONY_OCR_ARABIC,
            TOOL_HARMONY_GENERATE_IMAGE,
            TOOL_HARMONY_STATUS,
        )

        val PHONE_CONTROL_TOOL_NAMES = listOf(
            TOOL_PHONE_DEVICE_STATUS,
            TOOL_PHONE_CLIPBOARD_ACTION,
            TOOL_PHONE_SET_TIMER_ALARM,
            TOOL_PHONE_CREATE_NOTE_CALENDAR,
            TOOL_PHONE_OPEN_APP_OR_URL,
            TOOL_PHONE_SHARE_CONTENT,
            TOOL_PHONE_OCR_SEARCHABLE_PDF,
        )

        val QURAN_TOOL_NAMES = listOf(
            TOOL_QURAN_GROUNDING_RULES,
            TOOL_QURAN_VERIFY_QUOTE,
            TOOL_QURAN_LOOKUP_AYAH,
            TOOL_QURAN_METADATA,
        )

        val ALL_TOOL_NAMES = CORE_TOOL_NAMES + PHONE_CONTROL_TOOL_NAMES + QURAN_TOOL_NAMES

        private val SAFE_PACKAGE_NAME_RE = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")

        private val CONTROL_TOKEN_RE = Regex(
            """(?i)<(\|(?:im_start|im_end|endoftext|end|assistant|user|system|tool|turn|channel)\||/?(?:think|tool_call|tool_response))>""",
        )

        data class ThinkingSplitResult(
            val thinking: String,
            val content: String,
            val thinkingUnclosed: Boolean = false,
        )

        /**
         * Linear `O(n)` pre-parse JSON nesting-depth scanner defending against recursive
         * `org.json.JSONTokener` `StackOverflowError` DoS payloads (MCP python-sdk#4170).
         *
         * Mirrors `org.json.JSONTokener.nextCleanInternal()` by tracking both `"` and `'` strings
         * and skipping `//`, `/*...*/`, and `#` comments so a lone quote inside a single-quoted
         * string or comment cannot invert string tracking and bypass the depth limit (#242.3).
         */
        fun exceedsJsonNestingDepth(
            rawJson: String,
            maxDepth: Int = MAX_JSON_NESTING_DEPTH,
        ): Boolean {
            if (maxDepth <= 0) return rawJson.isNotBlank()
            val len = rawJson.length
            var depth = 0
            var quoteChar = '\u0000'
            var i = 0
            while (i < len) {
                val ch = rawJson[i]
                if (quoteChar != '\u0000') {
                    if (ch == '\\') {
                        i += 2
                        continue
                    }
                    if (ch == quoteChar) {
                        quoteChar = '\u0000'
                    }
                    i++
                    continue
                }
                when (ch) {
                    '"', '\'' -> {
                        quoteChar = ch
                        i++
                    }
                    '/' -> {
                        if (i + 1 < len && rawJson[i + 1] == '/') {
                            i += 2
                            while (i < len && rawJson[i] != '\n' && rawJson[i] != '\r') i++
                        } else if (i + 1 < len && rawJson[i + 1] == '*') {
                            i += 2
                            while (i < len) {
                                if (rawJson[i] == '*' && i + 1 < len && rawJson[i + 1] == '/') {
                                    i += 2
                                    break
                                }
                                i++
                            }
                        } else {
                            i++
                        }
                    }
                    '#' -> {
                        i++
                        while (i < len && rawJson[i] != '\n' && rawJson[i] != '\r') i++
                    }
                    '{', '[' -> {
                        depth++
                        if (depth > maxDepth) return true
                        i++
                    }
                    '}', ']' -> {
                        if (depth > 0) depth--
                        i++
                    }
                    else -> i++
                }
            }
            return false
        }

        /**
         * Returns `true` when [contentTypeHeader] contains comma-joined media types (which per
         * Fetch / MCP typescript-sdk#2912 have no valid MIME essence and enable proxy smuggling).
         */
        fun hasCommaJoinedContentType(contentTypeHeader: String?): Boolean {
            val raw = contentTypeHeader?.trim().orEmpty()
            if (raw.isEmpty()) return false
            var inQuotes = false
            var escaped = false
            for (ch in raw) {
                if (inQuotes) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inQuotes = false
                    }
                } else {
                    when (ch) {
                        '"' -> inQuotes = true
                        ',' -> return true
                    }
                }
            }
            return false
        }

        /**
         * Validates that an optional `Content-Type` header on JSON POST endpoints is absent or
         * strictly has `application/json` MIME essence (zero comma-joined smuggling).
         */
        fun isValidJsonContentTypeHeader(contentTypeHeader: String?): Boolean {
            val raw = contentTypeHeader?.trim().orEmpty()
            if (raw.isEmpty()) return true
            if (hasCommaJoinedContentType(raw)) return false
            val essence = raw.substringBefore(';').trim().lowercase(Locale.ROOT)
            return essence == "application/json" || essence == "application/json-rpc"
        }

        /**
         * Neutralizes model role/reasoning/tool special control tokens in untrusted external user
         * input (`llama.cpp#36122`), iterating to a fixed point so nested smuggling (`<th<think>ink>`)
         * cannot reassemble a raw control token.
         */
        fun neutralizeControlTokens(input: String): String {
            if (input.isEmpty() || !input.contains('<')) return input
            var current = input
            repeat(4) {
                val next = CONTROL_TOKEN_RE.replace(current) { m -> "[${m.groupValues[1]}]" }
                if (next == current) return current
                current = next
            }
            return current
        }

        /**
         * Strips URL query strings (`?...`), fragments (`#...`), and control characters from HTTP
         * paths/strings before logging or echoing in error messages (`ollama 74753581`, `python-sdk#4166`).
         */
        fun sanitizePathForLog(rawPath: String, maxLen: Int = 256): String {
            val stripped = rawPath
                .substringBefore('?')
                .substringBefore('#')
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace('\u0000', ' ')
                .trim()
            val boundedLen = maxLen.coerceIn(16, MAX_LOG_LINE_CHARS)
            return if (stripped.length <= boundedLen) stripped else stripped.substring(0, boundedLen)
        }

        /**
         * Formats an arbitrary URL down to strictly `scheme://host[:port]` (or `host[:port]`),
         * stripping userinfo, path, query string, and fragment (`ollama ad856b46`).
         */
        fun formatHostOnlyForError(rawUrl: String): String =
            McpStreamableHttpClient.formatHostOnlyForError(rawUrl)

        /**
         * Splits assistant reasoning/thinking from user-facing content for Ollama `/api/chat`
         * (`message.thinking` vs `message.content`). Guards against stray plain-text `</think>`
         * closing tags (`ollama#19829`) and detects unclosed `<think>` truncation (`ollama#21007`).
         */
        fun splitThinkingAndContent(
            rawAssistantText: String,
            structuredJson: String? = null,
        ): ThinkingSplitResult {
            if (!structuredJson.isNullOrBlank() && !exceedsJsonNestingDepth(structuredJson, MAX_JSON_NESTING_DEPTH)) {
                val obj = runCatching { JSONObject(structuredJson) }.getOrNull()
                if (obj != null) {
                    val sThink = listOf("thinking", "reasoning_content", "reasoning")
                        .firstNotNullOfOrNull { k ->
                            if (obj.has(k) && !obj.isNull(k)) obj.optString(k, "").takeIf { it.isNotBlank() } else null
                        }
                    if (sThink != null) {
                        val sContent = if (obj.has("content") && !obj.isNull("content")) {
                            obj.optString("content", "")
                        } else {
                            rawAssistantText
                        }
                        val sUnclosed = obj.optBoolean("thinking_unclosed", false)
                        return ThinkingSplitResult(
                            thinking = sThink.trim(),
                            content = sContent.trim(),
                            thinkingUnclosed = sUnclosed,
                        )
                    }
                }
            }

            // Scan rawAssistantText directly with ignoreCase=true (NEVER slice by indices from
            // lowercase(Locale.ROOT), which expands length on chars like Turkish U+0130 'İ'!).
            val openTag = "<think>"
            val closeTag = "</think>"
            val firstOpen = rawAssistantText.indexOf(openTag, 0, ignoreCase = true)
            if (firstOpen < 0) {
                return ThinkingSplitResult(thinking = "", content = rawAssistantText, thinkingUnclosed = false)
            }

            val thinkingBuf = StringBuilder()
            val contentBuf = StringBuilder()
            var cursor = 0
            var unclosed = false
            while (cursor < rawAssistantText.length) {
                val openIdx = rawAssistantText.indexOf(openTag, cursor, ignoreCase = true)
                if (openIdx < 0) {
                    contentBuf.append(rawAssistantText, cursor, rawAssistantText.length)
                    break
                }
                if (openIdx > cursor) {
                    contentBuf.append(rawAssistantText, cursor, openIdx)
                }
                val innerStart = openIdx + openTag.length
                val closeIdx = rawAssistantText.indexOf(closeTag, innerStart, ignoreCase = true)
                if (closeIdx < 0) {
                    if (thinkingBuf.isNotEmpty()) thinkingBuf.append('\n')
                    thinkingBuf.append(rawAssistantText, innerStart, rawAssistantText.length)
                    unclosed = true
                    break
                }
                if (thinkingBuf.isNotEmpty()) thinkingBuf.append('\n')
                thinkingBuf.append(rawAssistantText, innerStart, closeIdx)
                cursor = closeIdx + closeTag.length
            }
            return ThinkingSplitResult(
                thinking = thinkingBuf.toString().trim(),
                content = contentBuf.toString().trim(),
                thinkingUnclosed = unclosed,
            )
        }

        /**
         * Resolves Ollama `done_reason` (`"length"` vs `"stop"`) from structured host metadata or
         * unclosed thinking-budget truncation (`ollama#20109`, `#20514`, `#21007`).
         */
        fun resolveOllamaDoneReason(
            chatResult: McpToolCallResult,
            thinkingUnclosed: Boolean,
        ): String {
            val structured = chatResult.structuredContentJson
            if (!structured.isNullOrBlank() && !exceedsJsonNestingDepth(structured, MAX_JSON_NESTING_DEPTH)) {
                val obj = runCatching { JSONObject(structured) }.getOrNull()
                if (obj != null) {
                    val raw = listOf("done_reason", "finish_reason", "status")
                        .firstNotNullOfOrNull { k ->
                            if (obj.has(k) && !obj.isNull(k)) obj.optString(k, "").trim().takeIf { it.isNotEmpty() } else null
                        }
                        ?.lowercase(Locale.ROOT)
                    if (raw != null) {
                        return when (raw) {
                            "length", "max_tokens", "incomplete" -> "length"
                            "stop", "eos", "completed", "end_turn" -> "stop"
                            else -> raw
                        }
                    }
                }
            }
            if (thinkingUnclosed) return "length"
            return "stop"
        }

        private val SECRET_REDACT_PATTERNS: List<Pair<Regex, String>> = listOf(
            Regex("""\bhrm_[A-Za-z0-9]{16,}\b""") to "[REDACTED_HARMONY_KEY]",
            Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{12,}\b""") to "Bearer [REDACTED]",
            Regex("""\b(?:sk-proj-|sk-|hf_|ghp_|gho_|github_pat_|AIza|AKIA|xox[baprs]-|tvly-|hmcp_)[A-Za-z0-9_\-]{12,}\b""") to "[REDACTED_SECRET]",
            Regex("""(?i)(password|passcode|otp|pin|secret|token)\s*[:=]\s*\S+""") to "$1=[REDACTED]",
            Regex("""(?i)\b(?:verification|security|login|auth|one[- ]time|2fa|otp)\s+(?:code|pin|number)(?:\s+is)?\s*[:#-]?\s*\d{4,8}\b""") to "[REDACTED_OTP]",
        )

        fun redactSecrets(input: String): String {
            var out = input
            for ((re, repl) in SECRET_REDACT_PATTERNS) {
                out = re.replace(out, repl)
            }
            return McpAuditLogger.scrubSecretsInString(out)
        }

        /**
         * Validates `Mcp-Session-Id` syntax per MCP Streamable HTTP spec:
         * strictly visible ASCII (`0x21..0x7E`), length `1..128` (zero whitespace/CR/LF/control chars).
         */
        fun isValidSessionIdFormat(sessionId: String): Boolean {
            if (sessionId.isEmpty() || sessionId.length > MAX_SESSION_ID_LENGTH) return false
            for (ch in sessionId) {
                if (ch.code !in 0x21..0x7E) return false
            }
            return true
        }

        fun isSafePhoneLaunchUrl(rawUrl: String): Boolean {
            val u = rawUrl.trim()
            if (u.isEmpty() || u.length > 2048 || u.contains('\u0000')) return false
            val lower = u.lowercase(Locale.ROOT)
            return lower.startsWith("https://") || lower.startsWith("mailto:") || lower.startsWith("tel:")
        }

        fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

        fun extractHostFromHostHeader(hostHeader: String): String {
            val clean = hostHeader.trim()
            if (clean.isEmpty()) return ""
            for (ch in clean) {
                if (ch.isWhitespace() || ch.code < 0x21 || ch.code > 0x7E) return ""
                if (ch == '@' || ch == '/' || ch == '\\' || ch == '?' || ch == '#') return ""
            }
            if (clean.startsWith("[")) {
                val closeIdx = clean.indexOf(']')
                if (closeIdx <= 1) return ""
                val hostPart = clean.substring(1, closeIdx).lowercase(Locale.ROOT)
                val suffix = clean.substring(closeIdx + 1)
                if (suffix.isNotEmpty()) {
                    if (!suffix.startsWith(":")) return ""
                    val portStr = suffix.substring(1)
                    if (!isValidHostHeaderPort(portStr)) return ""
                }
                return hostPart
            }
            if (clean.contains(']')) return ""
            val colonIdx = clean.indexOf(':')
            if (colonIdx >= 0) {
                if (clean.indexOf(':', colonIdx + 1) >= 0) return ""
                val hostPart = clean.substring(0, colonIdx).lowercase(Locale.ROOT)
                val portStr = clean.substring(colonIdx + 1)
                if (hostPart.isEmpty() || !isValidHostHeaderPort(portStr)) return ""
                return hostPart
            }
            return clean.lowercase(Locale.ROOT)
        }

        private fun isValidHostHeaderPort(portStr: String): Boolean {
            if (portStr.isEmpty() || portStr.length > 5) return false
            if (!portStr.all { it in '0'..'9' }) return false
            val num = portStr.toIntOrNull() ?: return false
            return num in 1..65535
        }

        fun isAllowedHostHeader(hostHeader: String, allowPrivateLan: Boolean): Boolean {
            val hostOnly = extractHostFromHostHeader(hostHeader)
            if (hostOnly.isEmpty()) return false
            if (McpNetworkSecurityGuard.isLoopbackHostname(hostOnly)) return true
            if (allowPrivateLan && McpNetworkSecurityGuard.isPrivateLanOrTailscaleOriginHost(hostOnly)) return true
            return false
        }

        fun isAllowedOriginHeader(
            originHeader: String,
            allowPrivateLan: Boolean,
            explicitAllowedOrigins: Set<String> = emptySet(),
        ): Boolean = McpNetworkSecurityGuard.isAllowedOrigin(
            originHeader = originHeader,
            allowPrivateLan = allowPrivateLan,
            explicitAllowedOrigins = explicitAllowedOrigins,
        )
    }
}

/**
 * Lightweight zero-dependency embedded HTTP/1.1 Streamable-HTTP server hosting Harmony's `/mcp`
 * endpoint (`127.0.0.1` loopback by default; opt-in LAN `0.0.0.0` strictly gated by a valid
 * 128-bit Bearer token matching [ApiHubConfig]).
 */
class McpLocalHttpServer(
    private val handler: McpLocalServerHandler,
) {
    private val lock = Any()
    private val activeClientSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val preAuthRejections = AtomicLong(0L)
    private val clientDisconnectCancels = AtomicLong(0L)
    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null

    @Volatile
    internal var headerReadDeadlineMsOverride: Long = HEADER_READ_DEADLINE_MS

    @Volatile
    internal var bodyReadDeadlineMsOverride: Long = BODY_READ_DEADLINE_MS

    val preAuthRejectedCount: Long
        get() = preAuthRejections.get()

    val clientDisconnectedCancelCount: Long
        get() = clientDisconnectCancels.get()

    @Volatile
    var boundHost: String = "127.0.0.1"
        private set

    @Volatile
    var boundPort: Int = 0
        private set

    val isRunning: Boolean
        get() = synchronized(lock) { serverSocket?.let { !it.isClosed } == true }

    val isLanBound: Boolean
        get() = synchronized(lock) {
            serverSocket?.let { !it.isClosed } == true && !isLoopbackBindHost(boundHost)
        }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun start(
        bindHost: String = "127.0.0.1",
        port: Int = ApiHubConfig.DEFAULT_MCP_PORT,
        requireValidLanToken: String = "",
    ): Int = synchronized(lock) {
        stopLocked()
        val cleanHost = bindHost.trim().ifBlank { "127.0.0.1" }
        val isLoopback = isLoopbackBindHost(cleanHost)
        if (!isLoopback && !ApiHubConfig.isValidLanBearerToken(requireValidLanToken)) {
            throw IllegalStateException("LAN MCP server requires a valid >= 24-char Bearer token.")
        }

        val addr = InetAddress.getByName(cleanHost)
        val ss = ServerSocket(port.coerceIn(0, 65535), 16, addr).apply {
            reuseAddress = true
        }
        serverSocket = ss
        boundHost = cleanHost
        boundPort = ss.localPort

        // Two-stage concurrency gates (#202 item 10 + [B3] pre-body auth gate):
        // - preAuthSemaphore bounds raw socket header reads under HEADER_READ_DEADLINE_MS.
        // - workSemaphore is acquired ONLY AFTER validateRequestPreBody() passes, so unauthenticated
        //   or forged-Host/Origin requests NEVER consume body memory OR worker execution slots!
        val preAuthSemaphore = Semaphore(MAX_PREAUTH_CONNECTIONS)
        val workSemaphore = Semaphore(MAX_CONCURRENT_CONNECTIONS)
        val connExHandler = CoroutineExceptionHandler { _, _ -> }
        val srvScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + connExHandler)
        scope = srvScope
        acceptJob = srvScope.launch {
            while (isActive && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                if (!isActive || ss.isClosed) {
                    runCatching { client.close() }
                    break
                }
                if (!preAuthSemaphore.tryAcquire()) {
                    runCatching {
                        client.use { sock ->
                            sock.soTimeout = 2_000
                            writeHttpResponse(
                                sock.getOutputStream(),
                                McpHttpResponse(
                                    statusCode = 503,
                                    statusReason = "Service Unavailable",
                                    bodyBytes = JSONObject()
                                        .put("error", "Too many concurrent local API connections")
                                        .toString()
                                        .toByteArray(Charsets.UTF_8),
                                ),
                            )
                        }
                    }
                    continue
                }
                activeClientSockets.add(client)
                try {
                    srvScope.launch(start = CoroutineStart.ATOMIC) {
                        try {
                            handleConnection(client, srvScope, workSemaphore)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            // Closed/malformed client handled cleanly in finally
                        } finally {
                            activeClientSockets.remove(client)
                            runCatching { client.close() }
                            preAuthSemaphore.release()
                        }
                    }
                } catch (_: Throwable) {
                    activeClientSockets.remove(client)
                    runCatching { client.close() }
                    preAuthSemaphore.release()
                }
            }
        }
        boundPort
    }

    fun stop() = synchronized(lock) {
        stopLocked()
    }

    private fun stopLocked() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        // Drain via weakly-consistent iterator (never Collection.toList() on ConcurrentHashMap.KeySetView:
        // Kotlin stdlib toList() optimizes size == 1 into iterator().next(), which throws
        // NoSuchElementException if a handler coroutine removes the last socket between size and next()!).
        val snapshot = ArrayList<Socket>()
        val it = activeClientSockets.iterator()
        while (it.hasNext()) {
            snapshot.add(it.next())
            it.remove()
        }
        for (sock in snapshot) {
            runCatching { sock.close() }
        }
        scope?.cancel()
        scope = null
        boundPort = 0
    }

    private suspend fun handleConnection(
        socket: Socket,
        srvScope: CoroutineScope,
        workSemaphore: Semaphore,
    ) {
        socket.use { sock ->
            sock.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            val output = sock.getOutputStream()
            // Total wall-clock header deadline independent of per-read soTimeout so slow-loris /
            // trickled bytes cannot hold connection slots indefinitely (#202 item 3).
            val headerDeadlineMs = headerReadDeadlineMsOverride.coerceAtLeast(1L)
            val headerDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(headerDeadlineMs)

            fun applyRemainingHeaderTimeout() {
                val remMs = TimeUnit.NANOSECONDS.toMillis(headerDeadlineNanos - System.nanoTime())
                if (remMs <= 0L) throw SocketTimeoutException("HTTP header deadline exceeded")
                sock.soTimeout = remMs.coerceIn(1L, SOCKET_TIMEOUT_MS.toLong()).toInt()
            }

            val requestLine = try {
                applyRemainingHeaderTimeout()
                readAsciiLine(input, headerDeadlineNanos)
            } catch (e: HeaderLineTooLargeException) {
                writeHttpResponse(
                    output,
                    McpHttpResponse(
                        431,
                        "Request Header Fields Too Large",
                        bodyBytes = JSONObject().put("error", e.message ?: "Request line too large").toString().toByteArray(Charsets.UTF_8),
                    ),
                )
                return
            } catch (e: MalformedHttpLineException) {
                writeHttpResponse(
                    output,
                    McpHttpResponse(
                        400,
                        "Bad Request",
                        bodyBytes = JSONObject().put("error", e.message ?: "Malformed HTTP request line").toString().toByteArray(Charsets.UTF_8),
                    ),
                )
                return
            } catch (_: SocketTimeoutException) {
                writeHttpResponse(
                    output,
                    McpHttpResponse(
                        408,
                        "Request Timeout",
                        bodyBytes = JSONObject().put("error", "Request headers timed out").toString().toByteArray(Charsets.UTF_8),
                    ),
                )
                return
            } ?: return
            val parts = requestLine.trim().split(' ')
            if (parts.size < 2) {
                writeHttpResponse(output, McpHttpResponse(400, "Bad Request"))
                return
            }
            val method = parts[0]
            val path = parts[1]

            val headers = linkedMapOf<String, String>()
            val seenSingleHeaders = hashSetOf<String>()
            var headerCount = 0
            var totalHeaderBytes = requestLine.length
            var sawHeaderTerminator = false
            while (headerCount < MAX_HEADERS) {
                val line = try {
                    applyRemainingHeaderTimeout()
                    readAsciiLine(input, headerDeadlineNanos)
                } catch (e: HeaderLineTooLargeException) {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            431,
                            "Request Header Fields Too Large",
                            bodyBytes = JSONObject().put("error", e.message ?: "Header line exceeds byte cap").toString().toByteArray(Charsets.UTF_8),
                        ),
                    )
                    return
                } catch (e: MalformedHttpLineException) {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            400,
                            "Bad Request",
                            bodyBytes = JSONObject().put("error", e.message ?: "Malformed HTTP header line").toString().toByteArray(Charsets.UTF_8),
                        ),
                    )
                    return
                } catch (_: SocketTimeoutException) {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            408,
                            "Request Timeout",
                            bodyBytes = JSONObject().put("error", "Request headers timed out").toString().toByteArray(Charsets.UTF_8),
                        ),
                    )
                    return
                } ?: break
                if (line.isEmpty()) {
                    sawHeaderTerminator = true
                    break
                }
                totalHeaderBytes += line.length + 2
                if (totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            431,
                            "Request Header Fields Too Large",
                            bodyBytes = JSONObject().put("error", "Total HTTP headers exceed $MAX_TOTAL_HEADER_BYTES byte cap").toString().toByteArray(Charsets.UTF_8),
                        ),
                    )
                    return
                }
                val colon = line.indexOf(':')
                if (colon <= 0) {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            400,
                            "Bad Request",
                            bodyBytes = JSONObject().put("error", "Malformed HTTP header line").toString().toByteArray(Charsets.UTF_8),
                        ),
                    )
                    return
                }
                val k = line.substring(0, colon).trim()
                val v = line.substring(colon + 1).trim()
                val lowerK = k.lowercase(Locale.ROOT)
                if (lowerK in SINGLE_VALUE_HTTP_HEADERS && !seenSingleHeaders.add(lowerK)) {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            400,
                            "Bad Request",
                            bodyBytes = JSONObject().put("error", "Duplicate $k header rejected").toString().toByteArray(Charsets.UTF_8),
                        ),
                    )
                    return
                }
                headers[k] = v
                headerCount++
            }
            if (!sawHeaderTerminator) {
                if (headerCount >= MAX_HEADERS) {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            431,
                            "Request Header Fields Too Large",
                            bodyBytes = JSONObject().put("error", "Too many HTTP headers (max $MAX_HEADERS)").toString().toByteArray(Charsets.UTF_8),
                        ),
                    )
                } else {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            400,
                            "Bad Request",
                            bodyBytes = JSONObject().put("error", "Incomplete HTTP headers before EOF").toString().toByteArray(Charsets.UTF_8),
                        ),
                    )
                }
                return
            }

            // Enforce Host, Origin, path, method, Bearer/X-Api-Key auth, and header hygiene
            // BEFORE taking a worker execution permit OR reading any body bytes!
            handler.validateRequestPreBody(method = method, path = path, headers = headers)?.let { preAuthErr ->
                preAuthRejections.incrementAndGet()
                writeHttpResponse(output, preAuthErr)
                return
            }

            if (!workSemaphore.tryAcquire()) {
                writeHttpResponse(
                    output,
                    McpHttpResponse(
                        statusCode = 503,
                        statusReason = "Service Unavailable",
                        bodyBytes = JSONObject()
                            .put("error", "Too many concurrent local API executions")
                            .toString()
                            .toByteArray(Charsets.UTF_8),
                    ),
                )
                return
            }
            try {
                // Restore full SOCKET_TIMEOUT_MS after header parsing may have shrunk soTimeout
                // down to 1 ms (#242.9), then enforce a dedicated wall-clock BODY_READ_DEADLINE_MS
                // across both chunked and fixed-length body reads to block slow-loris body trickling (#362).
                sock.soTimeout = SOCKET_TIMEOUT_MS
                val bodyDeadlineMs = bodyReadDeadlineMsOverride.coerceAtLeast(1L)
                val bodyDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(bodyDeadlineMs)

                fun applyRemainingBodyTimeout() {
                    val remMs = TimeUnit.NANOSECONDS.toMillis(bodyDeadlineNanos - System.nanoTime())
                    if (remMs <= 0L) throw SocketTimeoutException("HTTP body deadline exceeded")
                    sock.soTimeout = remMs.coerceIn(1L, SOCKET_TIMEOUT_MS.toLong()).toInt()
                }

                val transferEncodingEntry = headers.entries
                    .firstOrNull { it.key.equals("Transfer-Encoding", ignoreCase = true) }
                val contentLengthEntry = headers.entries
                    .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }

                val transferEncoding = transferEncodingEntry?.value?.trim().orEmpty().lowercase(Locale.ROOT)
                if (transferEncodingEntry != null && transferEncoding != "chunked") {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            501,
                            "Not Implemented",
                            bodyBytes = JSONObject().put("error", "Unsupported Transfer-Encoding '$transferEncoding'").toString().toByteArray(Charsets.UTF_8),
                        ),
                    )
                    return
                }

                val bodyBytes = if (transferEncoding == "chunked") {
                    try {
                        readChunkedBody(
                            input = input,
                            maxBytes = MAX_REQUEST_BODY_BYTES,
                            deadlineNanos = bodyDeadlineNanos,
                            onBeforeRead = ::applyRemainingBodyTimeout,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: ChunkPayloadTooLargeException) {
                        writeHttpResponse(
                            output,
                            McpHttpResponse(
                                413,
                                "Payload Too Large",
                                bodyBytes = JSONObject().put("error", e.message ?: "Chunked payload too large").toString().toByteArray(Charsets.UTF_8),
                            ),
                        )
                        return
                    } catch (_: SocketTimeoutException) {
                        writeHttpResponse(
                            output,
                            McpHttpResponse(
                                408,
                                "Request Timeout",
                                bodyBytes = JSONObject().put("error", "Request body timed out").toString().toByteArray(Charsets.UTF_8),
                            ),
                        )
                        return
                    } catch (_: Throwable) {
                        writeHttpResponse(output, McpHttpResponse(400, "Bad Request"))
                        return
                    }
                } else if (contentLengthEntry != null) {
                    val rawCl = contentLengthEntry.value.trim()
                    if (rawCl.isEmpty() || !rawCl.all { it in '0'..'9' }) {
                        writeHttpResponse(
                            output,
                            McpHttpResponse(
                                400,
                                "Bad Request",
                                bodyBytes = JSONObject().put("error", "Invalid Content-Length header").toString().toByteArray(Charsets.UTF_8),
                            ),
                        )
                        return
                    }
                    val contentLengthLong = rawCl.toLongOrNull()
                    if (contentLengthLong == null || contentLengthLong > MAX_REQUEST_BODY_BYTES.toLong()) {
                        writeHttpResponse(
                            output,
                            McpHttpResponse(
                                413,
                                "Payload Too Large",
                                bodyBytes = JSONObject().put("error", "Request exceeds $MAX_REQUEST_BODY_BYTES byte cap").toString().toByteArray(Charsets.UTF_8),
                            ),
                        )
                        return
                    }
                    val contentLength = contentLengthLong.toInt()
                    if (contentLength > 0) {
                        try {
                            readExactBytes(
                                input = input,
                                count = contentLength,
                                deadlineNanos = bodyDeadlineNanos,
                                onBeforeRead = ::applyRemainingBodyTimeout,
                            ) ?: run {
                                writeHttpResponse(output, McpHttpResponse(400, "Bad Request"))
                                return
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: SocketTimeoutException) {
                            writeHttpResponse(
                                output,
                                McpHttpResponse(
                                    408,
                                    "Request Timeout",
                                    bodyBytes = JSONObject().put("error", "Request body timed out").toString().toByteArray(Charsets.UTF_8),
                                ),
                            )
                            return
                        }
                    } else {
                        ByteArray(0)
                    }
                } else {
                    ByteArray(0)
                }
                sock.soTimeout = SOCKET_TIMEOUT_MS

                // Client-disconnect EOF cancellation ([B3]): watch for TCP peer FIN/RST while long-running
                // inference or tool work executes, cancelling the in-flight request coroutine promptly so
                // abandoned generations never wedge the engine (with 15 ms arm delay -> 0 overhead on fast RPCs).
                // Standard HTTP/1.1 clients (OkHttp/curl/Ollama/MCP) keep their write half open while
                // awaiting the response; half-closed (shutdownOutput) clients are treated as disconnected.
                val bodyText = String(bodyBytes, Charsets.UTF_8)
                val workCompleted = AtomicBoolean(false)
                val workJob = srvScope.async {
                    handler.handleHttpRequest(
                        method = method,
                        path = path,
                        headers = headers,
                        body = bodyText,
                    )
                }
                val disconnectWatcher = srvScope.launch(Dispatchers.IO) {
                    delay(CLIENT_DISCONNECT_ARM_DELAY_MS)
                    if (workCompleted.get() || !workJob.isActive) return@launch
                    runCatching { sock.soTimeout = CLIENT_DISCONNECT_POLL_MS }
                    while (isActive && !workCompleted.get() && workJob.isActive) {
                        val b = try {
                            input.read()
                        } catch (_: SocketTimeoutException) {
                            continue
                        } catch (_: IOException) {
                            -1
                        }
                        if (b == -1) {
                            if (!workCompleted.get() && workJob.isActive) {
                                clientDisconnectCancels.incrementAndGet()
                                workJob.cancel(CancellationException("Client disconnected before response"))
                            }
                            break
                        }
                    }
                }

                val resp = try {
                    workJob.await()
                } catch (ce: CancellationException) {
                    // Distinguish client disconnect (server still alive -> clean return) from server stop().
                    if (!currentCoroutineContext().isActive) throw ce
                    return
                } finally {
                    workCompleted.set(true)
                    disconnectWatcher.cancel()
                }
                writeHttpResponse(output, resp)
            } finally {
                workSemaphore.release()
            }
        }
    }

    /**
     * Reads a single CRLF/LF-delimited ASCII HTTP line with strict raw-byte counting, RFC 9112 §2.2
     * bare-CR rejection (`\r` MUST be immediately followed by `\n`), and wall-clock deadline checks
     * so unauthenticated `\r` flood / slow-loris peers can never spin CPU or exhaust slots (#202 item 3).
     */
    internal fun readAsciiLine(input: InputStream, deadlineNanos: Long = 0L): String? {
        val buf = ByteArrayOutputStream(128)
        var rawRead = 0
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (deadlineNanos != 0L && System.nanoTime() > deadlineNanos) {
                throw SocketTimeoutException("HTTP header deadline exceeded")
            }
            if (++rawRead > MAX_HEADER_LINE_BYTES + 2) {
                throw HeaderLineTooLargeException("HTTP header line exceeds $MAX_HEADER_LINE_BYTES byte cap")
            }
            if (b == '\n'.code) break
            if (b == '\r'.code) {
                val next = input.read()
                if (next == '\n'.code) {
                    break
                }
                throw MalformedHttpLineException("Bare CR without LF rejected (RFC 9112 §2.2)")
            }
            if (buf.size() >= MAX_HEADER_LINE_BYTES) {
                throw HeaderLineTooLargeException("HTTP header line exceeds $MAX_HEADER_LINE_BYTES byte cap")
            }
            buf.write(b)
            b = input.read()
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }

    private class HeaderLineTooLargeException(message: String) : IOException(message)

    private class MalformedHttpLineException(message: String) : IOException(message)

    private class ChunkPayloadTooLargeException(message: String) : IOException(message)

    internal fun readChunkedBody(
        input: InputStream,
        maxBytes: Int,
        deadlineNanos: Long = 0L,
        onBeforeRead: (() -> Unit)? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val scratch = ByteArray(STREAM_BUFFER_BYTES)

        fun checkBodyDeadline() {
            if (deadlineNanos != 0L && System.nanoTime() > deadlineNanos) {
                throw SocketTimeoutException("HTTP body deadline exceeded")
            }
            onBeforeRead?.invoke()
        }

        while (true) {
            checkBodyDeadline()
            val sizeLine = readAsciiLine(input, deadlineNanos) ?: throw IOException("Unexpected EOF in chunked body")
            val hexPart = sizeLine.substringBefore(';').trim()
            if (hexPart.isEmpty() || !hexPart.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                throw IOException("Invalid chunk size '$hexPart'")
            }
            if (hexPart.length > 15) {
                throw ChunkPayloadTooLargeException("Chunked request exceeds $maxBytes byte cap")
            }
            val chunkSizeLong = hexPart.toLongOrNull(16) ?: throw IOException("Invalid chunk size '$hexPart'")
            if (chunkSizeLong < 0L) throw IOException("Negative chunk size")
            if (chunkSizeLong == 0L) {
                // Consume optional trailer headers until terminating blank line
                var trailers = 0
                while (trailers < MAX_HEADERS) {
                    checkBodyDeadline()
                    val tLine = readAsciiLine(input, deadlineNanos) ?: break
                    if (tLine.isEmpty()) break
                    trailers++
                }
                break
            }
            // Overflow-safe subtraction in Long prevents Int32 wraparound (e.g. out.size()=1 + 0x7fffffff -> -2^31)
            val remainingAllowed = (maxBytes - out.size()).toLong()
            if (chunkSizeLong > remainingAllowed) {
                throw ChunkPayloadTooLargeException("Chunked request exceeds $maxBytes byte cap")
            }
            var remaining = chunkSizeLong.toInt()
            while (remaining > 0) {
                checkBodyDeadline()
                val n = input.read(scratch, 0, minOf(remaining, scratch.size))
                if (n <= 0) throw IOException("Truncated chunk data")
                out.write(scratch, 0, n)
                remaining -= n
                if (remaining > 0 && deadlineNanos != 0L && System.nanoTime() > deadlineNanos) {
                    throw SocketTimeoutException("HTTP body deadline exceeded")
                }
            }
            // Consume CRLF following chunk data
            checkBodyDeadline()
            val crlf = readAsciiLine(input, deadlineNanos) ?: throw IOException("Missing CRLF after chunk")
            if (crlf.isNotEmpty()) throw IOException("Unexpected bytes after chunk data")
        }
        return out.toByteArray()
    }

    internal fun readExactBytes(
        input: InputStream,
        count: Int,
        deadlineNanos: Long = 0L,
        onBeforeRead: (() -> Unit)? = null,
    ): ByteArray? {
        val out = ByteArrayOutputStream(minOf(count, STREAM_BUFFER_BYTES))
        val scratch = ByteArray(minOf(count, STREAM_BUFFER_BYTES))
        var remaining = count
        while (remaining > 0) {
            if (deadlineNanos != 0L && System.nanoTime() > deadlineNanos) {
                throw SocketTimeoutException("HTTP body deadline exceeded")
            }
            onBeforeRead?.invoke()
            val n = input.read(scratch, 0, minOf(remaining, scratch.size))
            if (n <= 0) return null
            out.write(scratch, 0, n)
            remaining -= n
            if (remaining > 0 && deadlineNanos != 0L && System.nanoTime() > deadlineNanos) {
                throw SocketTimeoutException("HTTP body deadline exceeded")
            }
        }
        return out.toByteArray()
    }

    private fun writeHttpResponse(output: OutputStream, resp: McpHttpResponse) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(resp.statusCode).append(' ').append(resp.statusReason).append("\r\n")
        sb.append("Content-Type: ").append(resp.contentType).append("\r\n")
        sb.append("Content-Length: ").append(resp.bodyBytes.size).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in resp.extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (resp.bodyBytes.isNotEmpty()) {
            output.write(resp.bodyBytes)
        }
        output.flush()
    }

    companion object {
        internal const val SOCKET_TIMEOUT_MS = 30_000
        internal const val HEADER_READ_DEADLINE_MS = 10_000L
        internal const val BODY_READ_DEADLINE_MS = 30_000L
        private const val CLIENT_DISCONNECT_ARM_DELAY_MS = 15L
        private const val CLIENT_DISCONNECT_POLL_MS = 100
        private const val MAX_PREAUTH_CONNECTIONS = 32
        private const val MAX_CONCURRENT_CONNECTIONS = 16
        private const val MAX_HEADERS = 64
        private const val MAX_HEADER_LINE_BYTES = 8192
        private const val MAX_TOTAL_HEADER_BYTES = 32_768
        private const val STREAM_BUFFER_BYTES = 8192
        private const val MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024 // 4 MiB max (supports base64 OCR images)

        fun isLoopbackBindHost(host: String): Boolean {
            val h = host.trim().lowercase(Locale.ROOT).removeSurrounding("[", "]")
            return h == "127.0.0.1" || h == "localhost" || h == "::1"
        }
        private val SINGLE_VALUE_HTTP_HEADERS = setOf(
            "host",
            "origin",
            "authorization",
            "x-api-key",
            "content-type",
            "content-length",
            "transfer-encoding",
            McpProtocolConstants.HEADER_SESSION_ID.lowercase(Locale.ROOT),
        )
    }
}
