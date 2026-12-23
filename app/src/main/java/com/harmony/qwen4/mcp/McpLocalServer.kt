// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import com.harmony.qwen4.data.ApiHubConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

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
            description = "Generate an image locally on-device using Harmony Image Studio (Ming-Image-0.2-Design FP8).",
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

        // DNS-Rebinding Protection (MCP 2025-11-25 & 2026-07-28) enforced on ALL endpoints (including /health):
        // 1. Require non-empty Host header and validate against loopback (or private LAN IP/Tailnet when LAN mode is enabled).
        val hostHeader = normalizedHeaders["host"].orEmpty().trim()
        val lanAllowed = lanExposureProvider()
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
        // 2. Validate Origin header strictly whenever present (reject non-loopback/unrecognized/wildcard .local Origins with 403).
        val originHeader = normalizedHeaders["origin"].orEmpty().trim()
        if (originHeader.isNotEmpty() && !isAllowedOriginHeader(originHeader, lanAllowed, allowedOriginsProvider())) {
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

        if (cleanPath != "/mcp") {
            return jsonErrorHttp(404, "Not Found", -32004, "Unknown endpoint '$cleanPath'; use POST /mcp")
        }

        // Enforce Bearer token authentication BEFORE reading request body
        val expectedToken = bearerTokenProvider().trim()
        val mustAuth = requireAuthProvider() || expectedToken.isNotEmpty()
        if (mustAuth) {
            val authHeader = normalizedHeaders["authorization"].orEmpty().trim()
            val provided = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
                authHeader.substring(7).trim()
            } else {
                ""
            }
            if (expectedToken.isEmpty() || !constantTimeEquals(expectedToken, provided)) {
                return McpHttpResponse(
                    statusCode = 401,
                    statusReason = "Unauthorized",
                    bodyBytes = JSONObject().put("error", "Unauthorized: valid Bearer token required").toString().toByteArray(Charsets.UTF_8),
                    extraHeaders = mapOf("WWW-Authenticate" to "Bearer realm=\"Harmony MCP\""),
                )
            }
        }

        if (!method.equals("POST", ignoreCase = true) && !method.equals("DELETE", ignoreCase = true)) {
            return McpHttpResponse(
                statusCode = 405,
                statusReason = "Method Not Allowed",
                bodyBytes = JSONObject().put("error", "Method $method not allowed; use POST /mcp").toString().toByteArray(Charsets.UTF_8),
                extraHeaders = mapOf("Allow" to "POST, DELETE"),
            )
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
            return McpHttpResponse(200, "OK", bodyBytes = health.toString().toByteArray(Charsets.UTF_8))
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

        // Enforce strict MCP session lifecycle: any non-initialize request carrying Mcp-Session-Id
        // MUST reference an active, non-expired, non-revoked session (otherwise HTTP 404 Not Found).
        var negotiatedProtocolVersion = McpProtocolConstants.PROTOCOL_VERSION_LATEST
        if (rpcMethod != "initialize" && hasSessionHeader) {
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
                    put(
                        "capabilities",
                        JSONObject()
                            .put("tools", JSONObject().put("listChanged", false))
                            .put("resources", JSONObject().put("listChanged", false))
                            .put("prompts", JSONObject().put("listChanged", false))
                            .put("tasks", JSONObject()),
                    )
                    put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "Harmony")
                            .put("handle", McpServerStore.LOCAL_PHONE_HANDLE)
                            .put("version", serverVersion),
                    )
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
                    jsonRpcResponse(
                        id = rpcId,
                        result = null,
                        errorCode = -32002,
                        errorMessage = "Resource not found: $uri",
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
                    val prompt = args.optString("prompt", "").trim()
                    if (prompt.isEmpty()) {
                        McpToolCallResult(listOf(McpContentBlock.Text("Missing required parameter 'prompt'.")), isError = true)
                    } else {
                        host.harmonyChat(
                            prompt = prompt,
                            systemPrompt = args.optString("system_prompt", "").takeIf { it.isNotBlank() },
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
                else -> McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Unknown tool '$toolName'. Available: $ALL_TOOL_NAMES")),
                    isError = true,
                )
            }
        } catch (t: Throwable) {
            McpToolCallResult(
                content = listOf(McpContentBlock.Text("Tool '$toolName' execution failed: ${redactSecrets(t.message ?: t.javaClass.simpleName)}")),
                isError = true,
            )
        }
    }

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

    private fun jsonRpcResponse(
        id: Any?,
        result: JSONObject?,
        errorCode: Int = 0,
        errorMessage: String = "",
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
                put("error", JSONObject().put("code", errorCode).put("message", errorMessage))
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
        const val MAX_SESSION_ID_LENGTH = 128
        const val DEFAULT_SESSION_TTL_MS = 30L * 60L * 1000L // 30 minutes
        private val SINGLE_VALUE_SECURITY_HEADERS = setOf(
            "host",
            "origin",
            "authorization",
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

        val ALL_TOOL_NAMES = CORE_TOOL_NAMES + PHONE_CONTROL_TOOL_NAMES

        private val SAFE_PACKAGE_NAME_RE = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")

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
            if (clean.startsWith("[")) {
                return clean.substringAfter("[").substringBefore("]").lowercase(Locale.ROOT)
            }
            return clean.substringBefore(':').lowercase(Locale.ROOT)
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
    private val connectionSemaphore = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null

    @Volatile
    var boundHost: String = "127.0.0.1"
        private set

    @Volatile
    var boundPort: Int = 0
        private set

    val isRunning: Boolean
        get() = synchronized(lock) { serverSocket?.let { !it.isClosed } == true }

    fun start(
        bindHost: String = "127.0.0.1",
        port: Int = ApiHubConfig.DEFAULT_MCP_PORT,
        requireValidLanToken: String = "",
    ): Int = synchronized(lock) {
        stopLocked()
        val cleanHost = bindHost.trim().ifBlank { "127.0.0.1" }
        val isLoopback = cleanHost == "127.0.0.1" || cleanHost == "localhost"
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

        val srvScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = srvScope
        acceptJob = srvScope.launch {
            while (isActive && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                if (!connectionSemaphore.tryAcquire()) {
                    runCatching {
                        client.use { sock ->
                            sock.soTimeout = 2_000
                            writeHttpResponse(
                                sock.getOutputStream(),
                                McpHttpResponse(
                                    statusCode = 503,
                                    statusReason = "Service Unavailable",
                                    bodyBytes = JSONObject()
                                        .put("error", "Too many concurrent MCP connections")
                                        .toString()
                                        .toByteArray(Charsets.UTF_8),
                                ),
                            )
                        }
                    }
                    continue
                }
                srvScope.launch {
                    try {
                        handleConnection(client)
                    } finally {
                        connectionSemaphore.release()
                    }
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
        scope?.cancel()
        scope = null
        boundPort = 0
    }

    private suspend fun handleConnection(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            val output = sock.getOutputStream()

            val requestLine = try {
                readAsciiLine(input)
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
                    readAsciiLine(input)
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
            if (!sawHeaderTerminator && headerCount >= MAX_HEADERS) {
                writeHttpResponse(
                    output,
                    McpHttpResponse(
                        431,
                        "Request Header Fields Too Large",
                        bodyBytes = JSONObject().put("error", "Too many HTTP headers (max $MAX_HEADERS)").toString().toByteArray(Charsets.UTF_8),
                    ),
                )
                return
            }

            // Enforce Host, Origin, path, method, Bearer auth, and header hygiene BEFORE reading any body bytes!
            handler.validateRequestPreBody(method = method, path = path, headers = headers)?.let { preAuthErr ->
                writeHttpResponse(output, preAuthErr)
                return
            }

            val transferEncodingEntry = headers.entries
                .firstOrNull { it.key.equals("Transfer-Encoding", ignoreCase = true) }
            val contentLengthEntry = headers.entries
                .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }

            val transferEncoding = transferEncodingEntry?.value.orEmpty().lowercase(Locale.ROOT)

            val bodyBytes = if (transferEncoding.contains("chunked")) {
                try {
                    readChunkedBody(input, MAX_REQUEST_BODY_BYTES)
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
                    readExactBytes(input, contentLength) ?: run {
                        writeHttpResponse(output, McpHttpResponse(400, "Bad Request"))
                        return
                    }
                } else {
                    ByteArray(0)
                }
            } else {
                ByteArray(0)
            }

            val resp = handler.handleHttpRequest(
                method = method,
                path = path,
                headers = headers,
                body = String(bodyBytes, Charsets.UTF_8),
            )
            writeHttpResponse(output, resp)
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (buf.size() >= MAX_HEADER_LINE_BYTES) {
                    throw HeaderLineTooLargeException("HTTP header line exceeds $MAX_HEADER_LINE_BYTES byte cap")
                }
                buf.write(b)
            }
            b = input.read()
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }

    private class HeaderLineTooLargeException(message: String) : IOException(message)

    private class ChunkPayloadTooLargeException(message: String) : IOException(message)

    internal fun readChunkedBody(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val scratch = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            val sizeLine = readAsciiLine(input) ?: throw IOException("Unexpected EOF in chunked body")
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
                    val tLine = readAsciiLine(input) ?: break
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
                val n = input.read(scratch, 0, minOf(remaining, scratch.size))
                if (n <= 0) throw IOException("Truncated chunk data")
                out.write(scratch, 0, n)
                remaining -= n
            }
            // Consume CRLF following chunk data
            val crlf = readAsciiLine(input) ?: throw IOException("Missing CRLF after chunk")
            if (crlf.isNotEmpty()) throw IOException("Unexpected bytes after chunk data")
        }
        return out.toByteArray()
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray? {
        val out = ByteArrayOutputStream(minOf(count, STREAM_BUFFER_BYTES))
        val scratch = ByteArray(minOf(count, STREAM_BUFFER_BYTES))
        var remaining = count
        while (remaining > 0) {
            val n = input.read(scratch, 0, minOf(remaining, scratch.size))
            if (n <= 0) return null
            out.write(scratch, 0, n)
            remaining -= n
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
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val MAX_CONCURRENT_CONNECTIONS = 16
        private const val MAX_HEADERS = 64
        private const val MAX_HEADER_LINE_BYTES = 8192
        private const val MAX_TOTAL_HEADER_BYTES = 32_768
        private const val STREAM_BUFFER_BYTES = 8192
        private const val MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024 // 4 MiB max (supports base64 OCR images)
        private val SINGLE_VALUE_HTTP_HEADERS = setOf(
            "host",
            "origin",
            "authorization",
            "content-length",
            "transfer-encoding",
            McpProtocolConstants.HEADER_SESSION_ID.lowercase(Locale.ROOT),
        )
    }
}
