// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class McpTransportEra(val wire: String) {
    DISCOVER_2026("2026-07-28"),
    STREAMABLE_HTTP_2025("2025-11-25"),
    LEGACY_SSE_2024("2024-11-05"),
}

/**
 * Standard MCP Streamable HTTP (`2026-07-28` / `2025-11-25` / `2025-06-18` / `2025-03-26`)
 * plus `2024-11-05` Legacy HTTP+SSE JSON-RPC 2.0 protocol definitions, SSE frame parser,
 * multimodal content blocks, tool schema SHA-256 pinning, and 3-era client transport.
 */
object McpProtocolConstants {
    const val PROTOCOL_VERSION_2026 = "2026-07-28"
    const val PROTOCOL_VERSION_2025_11 = "2025-11-25"
    const val PROTOCOL_VERSION_HANDSHAKE_LATEST = PROTOCOL_VERSION_2025_11
    const val PROTOCOL_VERSION_LATEST = "2025-06-18"
    const val PROTOCOL_VERSION_COMPAT = "2025-03-26"
    const val PROTOCOL_VERSION_LEGACY_SSE = "2024-11-05"
    const val RPC_ERR_INVALID_PARAMS = -32602
    const val RPC_ERR_RESOURCE_NOT_FOUND_LEGACY = -32002
    const val HEADER_SESSION_ID = "Mcp-Session-Id"
    const val HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version"
    const val HEADER_LAST_EVENT_ID = "Last-Event-ID"
    const val ACCEPT_STREAMABLE_HTTP = "application/json, text/event-stream"
    const val CONTENT_TYPE_JSON = "application/json"
    const val CONTENT_TYPE_SSE = "text/event-stream"
    const val DEFAULT_CLIENT_NAME = "Harmony"
    const val DEFAULT_CLIENT_VERSION = "1.1.0"
    const val JSONRPC_VERSION = "2.0"
}

data class McpToolAnnotations(
    val title: String = "",
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val openWorldHint: Boolean? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        if (title.isNotBlank()) put("title", title)
        if (readOnlyHint != null) put("readOnlyHint", readOnlyHint)
        if (destructiveHint != null) put("destructiveHint", destructiveHint)
        if (idempotentHint != null) put("idempotentHint", idempotentHint)
        if (openWorldHint != null) put("openWorldHint", openWorldHint)
    }

    companion object {
        fun fromJson(obj: JSONObject?): McpToolAnnotations {
            if (obj == null) return McpToolAnnotations()
            return McpToolAnnotations(
                title = obj.optString("title", ""),
                readOnlyHint = if (obj.has("readOnlyHint") && !obj.isNull("readOnlyHint")) obj.optBoolean("readOnlyHint") else null,
                destructiveHint = if (obj.has("destructiveHint") && !obj.isNull("destructiveHint")) obj.optBoolean("destructiveHint") else null,
                idempotentHint = if (obj.has("idempotentHint") && !obj.isNull("idempotentHint")) obj.optBoolean("idempotentHint") else null,
                openWorldHint = if (obj.has("openWorldHint") && !obj.isNull("openWorldHint")) obj.optBoolean("openWorldHint") else null,
            )
        }
    }
}

@Immutable
data class McpToolDescriptor(
    val name: String,
    val description: String = "",
    val inputSchemaJson: String = """{"type":"object","properties":{}}""",
    val annotations: McpToolAnnotations = McpToolAnnotations(),
) {
    fun inputSchemaObject(): JSONObject {
        val parsed = runCatching {
            JSONObject(inputSchemaJson)
        }.getOrElse {
            JSONObject().put("type", "object").put("properties", JSONObject())
        }
        return McpContentSanitizer.normalizeAndBoundInputSchema(parsed)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        if (description.isNotBlank()) put("description", description)
        put("inputSchema", inputSchemaObject())
        val ann = annotations.toJson()
        if (ann.length() > 0) put("annotations", ann)
    }

    /**
     * Canonical deterministic SHA-256 hex digest of `(name, description, inputSchema, annotations)`
     * used for Trust-On-First-Use (TOFU) tool pinning & rug-pull detection.
     */
    fun computePinSha256(): String {
        val canonical = canonicalizeJsonValue(
            JSONObject().apply {
                put("name", name)
                put("description", description)
                put("inputSchema", inputSchemaObject())
                put("annotations", annotations.toJson())
            },
        )
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
    }

    companion object {
        private fun canonicalizeJsonValue(v: Any?): String = when (v) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> {
                val keys = mutableListOf<String>()
                val it = v.keys()
                while (it.hasNext()) keys += it.next()
                keys.sort()
                keys.joinToString(prefix = "{", postfix = "}", separator = ",") { k ->
                    "${JSONObject.quote(k)}:${canonicalizeJsonValue(v.opt(k))}"
                }
            }
            is JSONArray -> {
                val parts = ArrayList<String>(v.length())
                for (i in 0 until v.length()) parts += canonicalizeJsonValue(v.opt(i))
                parts.joinToString(prefix = "[", postfix = "]", separator = ",")
            }
            is String -> JSONObject.quote(v)
            else -> v.toString()
        }

        fun fromJson(obj: JSONObject): McpToolDescriptor {
            val rawSchema = obj.optJSONObject("inputSchema")
                ?: JSONObject().put("type", "object").put("properties", JSONObject())
            val schema = McpContentSanitizer.normalizeAndBoundInputSchema(rawSchema)
            return McpToolDescriptor(
                name = obj.optString("name", "").trim(),
                description = obj.optString("description", "").trim(),
                inputSchemaJson = schema.toString(),
                annotations = McpToolAnnotations.fromJson(obj.optJSONObject("annotations")),
            )
        }
    }
}

data class McpResourceDescriptor(
    val uri: String,
    val name: String,
    val description: String = "",
    val mimeType: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("uri", uri)
        put("name", name)
        if (description.isNotBlank()) put("description", description)
        if (mimeType.isNotBlank()) put("mimeType", mimeType)
    }

    companion object {
        fun fromJson(obj: JSONObject): McpResourceDescriptor = McpResourceDescriptor(
            uri = obj.optString("uri", "").trim(),
            name = obj.optString("name", "").trim(),
            description = obj.optString("description", "").trim(),
            mimeType = obj.optString("mimeType", "").trim(),
        )
    }
}

sealed interface McpContentBlock {
    fun toJson(): JSONObject

    data class Text(val text: String) : McpContentBlock {
        override fun toJson(): JSONObject = JSONObject()
            .put("type", "text")
            .put("text", text)
    }

    data class Image(
        val dataBase64: String,
        val mimeType: String = "image/png",
    ) : McpContentBlock {
        fun decodeBytes(): ByteArray? = runCatching {
            Base64.getDecoder().decode(dataBase64.trim().replace("\n", "").replace("\r", ""))
        }.getOrNull()

        fun toDataUri(): String {
            val cleanMime = mimeType.trim().ifBlank { "image/png" }
            val cleanData = dataBase64.trim().replace("\n", "").replace("\r", "")
            return "data:$cleanMime;base64,$cleanData"
        }

        override fun toJson(): JSONObject = JSONObject()
            .put("type", "image")
            .put("data", dataBase64)
            .put("mimeType", mimeType)
    }

    data class Resource(
        val uri: String,
        val mimeType: String = "",
        val text: String? = null,
        val blobBase64: String? = null,
    ) : McpContentBlock {
        override fun toJson(): JSONObject = JSONObject()
            .put("type", "resource")
            .put(
                "resource",
                JSONObject().apply {
                    put("uri", uri)
                    if (mimeType.isNotBlank()) put("mimeType", mimeType)
                    if (text != null) put("text", text)
                    if (blobBase64 != null) put("blob", blobBase64)
                },
            )
    }

    companion object {
        fun fromJson(obj: JSONObject): McpContentBlock? {
            return when (obj.optString("type", "").lowercase()) {
                "text" -> Text(obj.optString("text", ""))
                "image" -> {
                    val data = obj.optString("data", "").trim()
                    if (data.isEmpty()) return null
                    val mime = obj.optString("mimeType", "image/png").ifBlank { "image/png" }
                    Image(dataBase64 = data, mimeType = mime)
                }
                "audio" -> {
                    val data = obj.optString("data", "").trim()
                    if (data.isEmpty()) return null
                    val mime = obj.optString("mimeType", "audio/wav").ifBlank { "audio/wav" }
                    Resource(
                        uri = "mcp://audio",
                        mimeType = mime,
                        blobBase64 = data,
                    )
                }
                "resource" -> {
                    val res = obj.optJSONObject("resource") ?: return null
                    Resource(
                        uri = res.optString("uri", ""),
                        mimeType = res.optString("mimeType", ""),
                        text = if (res.has("text") && !res.isNull("text")) res.optString("text") else null,
                        blobBase64 = if (res.has("blob") && !res.isNull("blob")) res.optString("blob") else null,
                    )
                }
                else -> {
                    val fallbackText = obj.optString("text", "")
                    if (fallbackText.isNotEmpty()) Text(fallbackText) else null
                }
            }
        }
    }
}

data class McpToolCallResult(
    val content: List<McpContentBlock>,
    val isError: Boolean = false,
    val structuredContentJson: String? = null,
) {
    val images: List<McpContentBlock.Image>
        get() = content.filterIsInstance<McpContentBlock.Image>()

    val combinedText: String
        get() = buildString {
            for (block in content) {
                when (block) {
                    is McpContentBlock.Text -> {
                        if (isNotEmpty()) append('\n')
                        append(block.text)
                    }
                    is McpContentBlock.Image -> {
                        if (isNotEmpty()) append('\n')
                        val bytesLen = block.decodeBytes()?.size ?: 0
                        append("[Image content: ${block.mimeType}, $bytesLen bytes]")
                    }
                    is McpContentBlock.Resource -> {
                        if (isNotEmpty()) append('\n')
                        if (!block.text.isNullOrBlank()) {
                            append(block.text)
                        } else {
                            append("[Resource: ${block.uri} (${block.mimeType.ifBlank { "binary" }})]")
                        }
                    }
                }
            }
            if (isEmpty() && !structuredContentJson.isNullOrBlank()) {
                append(structuredContentJson)
            }
        }

    fun toJson(): JSONObject = JSONObject().apply {
        val arr = JSONArray()
        for (block in content) arr.put(block.toJson())
        put("content", arr)
        put("isError", isError)
        if (!structuredContentJson.isNullOrBlank()) {
            runCatching { JSONObject(structuredContentJson) }.getOrNull()?.let {
                put("structuredContent", it)
            }
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): McpToolCallResult {
            val blocks = mutableListOf<McpContentBlock>()
            val arr = obj.optJSONArray("content")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    McpContentBlock.fromJson(item)?.let { blocks += it }
                }
            }
            val structured = obj.optJSONObject("structuredContent")?.toString()
            return McpToolCallResult(
                content = blocks,
                isError = obj.optBoolean("isError", false),
                structuredContentJson = structured,
            )
        }
    }
}

data class McpResourceReadResult(
    val contents: List<McpContentBlock.Resource>,
)

data class McpPromptArgument(
    val name: String,
    val description: String = "",
    val required: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        if (description.isNotBlank()) put("description", description)
        put("required", required)
    }

    companion object {
        fun fromJson(obj: JSONObject): McpPromptArgument = McpPromptArgument(
            name = obj.optString("name", "").trim(),
            description = obj.optString("description", "").trim(),
            required = obj.optBoolean("required", false),
        )
    }
}

data class McpPromptDescriptor(
    val name: String,
    val description: String = "",
    val arguments: List<McpPromptArgument> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        if (description.isNotBlank()) put("description", description)
        if (arguments.isNotEmpty()) {
            put("arguments", JSONArray().apply { arguments.forEach { put(it.toJson()) } })
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): McpPromptDescriptor {
            val args = mutableListOf<McpPromptArgument>()
            val arr = obj.optJSONArray("arguments")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val parsed = McpPromptArgument.fromJson(item)
                    if (parsed.name.isNotBlank()) args += parsed
                }
            }
            return McpPromptDescriptor(
                name = McpContentSanitizer.sanitize(obj.optString("name", "")).sanitizedText.trim(),
                description = McpContentSanitizer.sanitize(obj.optString("description", "")).sanitizedText.trim(),
                arguments = args,
            )
        }
    }
}

data class McpPromptMessage(
    val role: String,
    val content: McpContentBlock,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("role", role)
        .put("content", content.toJson())

    companion object {
        fun fromJson(obj: JSONObject): McpPromptMessage? {
            val role = obj.optString("role", "user").trim().ifBlank { "user" }
            val contentObj = obj.optJSONObject("content") ?: return null
            val block = McpContentBlock.fromJson(contentObj) ?: return null
            return McpPromptMessage(role = role, content = block)
        }
    }
}

data class McpPromptGetResult(
    val description: String = "",
    val messages: List<McpPromptMessage> = emptyList(),
)

enum class McpElicitationAction(val wire: String) {
    ACCEPT("accept"),
    DECLINE("decline"),
    CANCEL("cancel");

    companion object {
        fun fromWire(raw: String?): McpElicitationAction =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: DECLINE
    }
}

@Immutable
data class McpElicitationRequest(
    val requestId: String,
    val serverId: String = "",
    val serverName: String = "",
    val message: String,
    val requestedSchemaJson: String = """{"type":"object","properties":{}}""",
) {
    fun requestedSchemaObject(): JSONObject = runCatching {
        JSONObject(requestedSchemaJson)
    }.getOrElse {
        JSONObject().put("type", "object").put("properties", JSONObject())
    }

    companion object {
        fun fromParams(
            requestId: String,
            params: JSONObject,
            serverId: String = "",
            serverName: String = "",
        ): McpElicitationRequest {
            val cleanMsg = McpContentSanitizer.sanitize(params.optString("message", "")).sanitizedText.trim()
            val rawSchema = params.optJSONObject("requestedSchema")
                ?: JSONObject().put("type", "object").put("properties", JSONObject())
            val (cleanSchema, _) = McpContentSanitizer.sanitizeJsonObject(rawSchema)
            return McpElicitationRequest(
                requestId = requestId,
                serverId = serverId,
                serverName = serverName,
                message = cleanMsg,
                requestedSchemaJson = cleanSchema.toString(),
            )
        }
    }
}

data class McpElicitationResponse(
    val action: McpElicitationAction,
    val content: JSONObject? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("action", action.wire)
        if (action == McpElicitationAction.ACCEPT && content != null) {
            put("content", content)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): McpElicitationResponse {
            val action = McpElicitationAction.fromWire(obj.optString("action", "decline"))
            val content = if (action == McpElicitationAction.ACCEPT) obj.optJSONObject("content") else null
            return McpElicitationResponse(action = action, content = content)
        }
    }
}

fun interface McpElicitationHandler {
    fun onElicitationRequested(request: McpElicitationRequest): McpElicitationResponse
}

data class McpTaskStatus(
    val taskId: String,
    val status: String,
    val statusMessage: String = "",
    val progress: Double? = null,
    val total: Double? = null,
    val resultJson: String? = null,
) {
    val isTerminal: Boolean
        get() = status.lowercase(Locale.ROOT) in setOf("completed", "failed", "cancelled")

    fun toJson(): JSONObject = JSONObject().apply {
        put("taskId", taskId)
        put("status", status)
        if (statusMessage.isNotBlank()) put("statusMessage", statusMessage)
        if (progress != null) put("progress", progress)
        if (total != null) put("total", total)
        if (!resultJson.isNullOrBlank()) {
            runCatching { JSONObject(resultJson) }.getOrNull()?.let { put("result", it) }
        }
    }

    companion object {
        fun fromJson(obj: JSONObject, fallbackTaskId: String = ""): McpTaskStatus = McpTaskStatus(
            taskId = obj.optString("taskId", obj.optString("id", fallbackTaskId)).trim(),
            status = obj.optString("status", "unknown").trim(),
            statusMessage = McpContentSanitizer.sanitize(obj.optString("statusMessage", obj.optString("message", ""))).sanitizedText.trim(),
            progress = if (obj.has("progress") && !obj.isNull("progress")) obj.optDouble("progress") else null,
            total = if (obj.has("total") && !obj.isNull("total")) obj.optDouble("total") else null,
            resultJson = obj.optJSONObject("result")?.toString(),
        )
    }
}

data class McpListToolsOutcome(
    val tools: List<McpToolDescriptor>,
    val poisoningDetected: Boolean = false,
    val strippedCount: Int = 0,
)

data class McpInitializeResult(
    val protocolVersion: String,
    val serverName: String,
    val serverVersion: String,
    val sessionId: String?,
    val capabilitiesJson: String,
    val transportEra: McpTransportEra = McpTransportEra.STREAMABLE_HTTP_2025,
)

open class McpProtocolException(
    message: String,
    val rpcErrorCode: Int = 0,
    val httpStatus: Int = 0,
    cause: Throwable? = null,
) : IOException(message, cause) {
    /**
     * MCP SEP-2164 / kotlin-sdk 0.17.0 (#1172): servers report unknown resources as `-32602`
     * (`INVALID_PARAMS`), while older servers return `-32002`. Clients should accept both.
     */
    val isResourceNotFound: Boolean
        get() = rpcErrorCode == McpProtocolConstants.RPC_ERR_INVALID_PARAMS ||
            rpcErrorCode == McpProtocolConstants.RPC_ERR_RESOURCE_NOT_FOUND_LEGACY

    /**
     * MCP 2026-07-28 / kotlin-sdk 0.17.0 (#1120): unknown tool names return `-32602`.
     */
    val isInvalidParams: Boolean
        get() = rpcErrorCode == McpProtocolConstants.RPC_ERR_INVALID_PARAMS
}

data class McpProgressNotification(
    val progressToken: String?,
    val progress: Double,
    val total: Double? = null,
    val message: String = "",
)

data class McpCancelledNotification(
    val requestId: String?,
    val reason: String = "",
)

/**
 * Optional streaming callback receiving real-time MCP `notifications/progress` and
 * `notifications/cancelled` frames parsed incrementally from OkHttp `BufferedSource` SSE streams.
 */
interface McpStreamEventListener {
    fun onProgress(notification: McpProgressNotification) = Unit
    fun onCancelled(notification: McpCancelledNotification) = Unit
}

/**
 * Pure parsers for MCP Streamable HTTP (`application/json` & `text/event-stream`) JSON-RPC 2.0 frames.
 */
object McpStreamableParser {

    const val MAX_CLIENT_JSON_NESTING_DEPTH = 64

    fun exceedsJsonNestingDepth(
        rawJson: String,
        maxDepth: Int = MAX_CLIENT_JSON_NESTING_DEPTH,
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
     * Parses a Streamable HTTP SSE (`text/event-stream`) response body into ordered JSON-RPC 2.0 objects.
     * Supports multi-line `data:` payloads, CRLF/LF framing, `event:`/`id:` fields, and comment lines (`:`).
     */
    fun parseSseJsonRpcMessages(rawBody: String): List<JSONObject> {
        val messages = mutableListOf<JSONObject>()
        val dataLines = mutableListOf<String>()

        fun flushEvent() {
            if (dataLines.isEmpty()) return
            val payload = dataLines.joinToString("\n").trim()
            dataLines.clear()
            if (payload.isEmpty() || payload == "[DONE]") return
            if (exceedsJsonNestingDepth(payload, MAX_CLIENT_JSON_NESTING_DEPTH)) {
                throw McpProtocolException("MCP SSE JSON nesting depth exceeds $MAX_CLIENT_JSON_NESTING_DEPTH limit")
            }
            runCatching { JSONObject(payload) }.getOrNull()?.let { messages += it }
        }

        val normalized = rawBody.replace("\r\n", "\n").replace("\r", "\n")
        for (line in normalized.split('\n')) {
            when {
                line.isEmpty() -> flushEvent()
                line.startsWith(":") -> Unit // SSE comment / keep-alive
                line.startsWith("data:") -> {
                    val value = line.removePrefix("data:").let {
                        if (it.startsWith(" ")) it.substring(1) else it
                    }
                    dataLines += value
                }
                else -> Unit // event:, id:, retry:
            }
        }
        flushEvent()
        return messages
    }

    /**
     * Extracts the JSON-RPC response matching [expectedId] from either a single JSON object,
     * a JSON-RPC batch array, or an SSE event stream containing interleaved notifications.
     */
    fun extractJsonRpcResponse(
        contentType: String?,
        rawBody: String,
        expectedId: Long,
    ): JSONObject {
        val ct = contentType.orEmpty().lowercase()
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) {
            throw McpProtocolException("Empty response body from MCP server")
        }

        val candidates: List<JSONObject> = when {
            ct.contains(McpProtocolConstants.CONTENT_TYPE_SSE) -> parseSseJsonRpcMessages(rawBody)
            trimmed.startsWith("[") -> {
                if (exceedsJsonNestingDepth(trimmed, MAX_CLIENT_JSON_NESTING_DEPTH)) {
                    throw McpProtocolException("MCP JSON-RPC batch nesting depth exceeds $MAX_CLIENT_JSON_NESTING_DEPTH limit")
                }
                val arr = runCatching { JSONArray(trimmed) }.getOrElse {
                    throw McpProtocolException("Invalid JSON-RPC batch array: ${it.message}", cause = it)
                }
                buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(it) }
                    }
                }
            }
            trimmed.startsWith("{") -> {
                if (exceedsJsonNestingDepth(trimmed, MAX_CLIENT_JSON_NESTING_DEPTH)) {
                    throw McpProtocolException("MCP JSON-RPC object nesting depth exceeds $MAX_CLIENT_JSON_NESTING_DEPTH limit")
                }
                listOf(
                    runCatching { JSONObject(trimmed) }.getOrElse {
                        throw McpProtocolException("Invalid JSON-RPC response object: ${it.message}", cause = it)
                    },
                )
            }
            trimmed.contains("data:") -> parseSseJsonRpcMessages(rawBody)
            else -> throw McpProtocolException("Unrecognized MCP response content-type '$contentType'")
        }

        val matched = candidates.firstOrNull { obj ->
            matchesRpcId(obj, expectedId)
        } ?: candidates.lastOrNull { obj ->
            (!obj.has("id") || obj.isNull("id")) && (obj.has("result") || obj.has("error"))
        } ?: run {
            val wrongIds = candidates
                .filter { it.has("id") && !it.isNull("id") && (it.has("result") || it.has("error")) }
                .mapNotNull { it.opt("id")?.toString() }
            if (wrongIds.isNotEmpty()) {
                throw McpProtocolException(
                    "JSON-RPC response id mismatch: expected id=$expectedId but received id=${wrongIds.joinToString(",")}",
                )
            }
            throw McpProtocolException("No JSON-RPC response matching id=$expectedId in MCP reply")
        }

        val err = matched.optJSONObject("error")
        if (err != null) {
            throw McpProtocolException(
                message = err.optString("message", "MCP JSON-RPC error"),
                rpcErrorCode = err.optInt("code", -32000),
            )
        }
        return matched
    }

    internal fun matchesRpcId(obj: JSONObject, expectedId: Long): Boolean {
        val hasId = obj.has("id") && !obj.isNull("id")
        if (!hasId) return false
        return when (val idVal = obj.opt("id")) {
            is Number -> idVal.toLong() == expectedId
            is String -> idVal == expectedId.toString()
            else -> false
        }
    }

    internal fun dispatchNotificationIfApplicable(
        obj: JSONObject,
        expectedId: Long,
        listener: McpStreamEventListener?,
    ): McpCancelledNotification? {
        val method = obj.optString("method", "").trim()
        if (method.isEmpty()) return null
        val params = obj.optJSONObject("params") ?: JSONObject()
        when (method) {
            "notifications/progress" -> {
                val token = if (params.has("progressToken") && !params.isNull("progressToken")) {
                    params.opt("progressToken")?.toString()
                } else {
                    null
                }
                val total = if (params.has("total") && !params.isNull("total")) params.optDouble("total") else null
                listener?.onProgress(
                    McpProgressNotification(
                        progressToken = token,
                        progress = params.optDouble("progress", 0.0),
                        total = total?.takeIf { !it.isNaN() },
                        message = params.optString("message", "").trim(),
                    ),
                )
            }
            "notifications/cancelled" -> {
                val reqId = if (params.has("requestId") && !params.isNull("requestId")) {
                    params.opt("requestId")?.toString()?.trim()
                } else {
                    null
                }
                val cancel = McpCancelledNotification(
                    requestId = reqId,
                    reason = params.optString("reason", "").trim(),
                )
                listener?.onCancelled(cancel)
                if (reqId == null || reqId == expectedId.toString()) {
                    return cancel
                }
            }
        }
        return null
    }
}

/**
 * Authorization provider invoked per MCP request, with optional reactive 401 token refresh.
 */
interface McpAuthorizationProvider {
    suspend fun authorizationHeader(forceRefresh: Boolean = false): String?
}

object NoAuthMcpProvider : McpAuthorizationProvider {
    override suspend fun authorizationHeader(forceRefresh: Boolean): String? = null
}

class StaticBearerMcpProvider(private val tokenProvider: () -> String) : McpAuthorizationProvider {
    override suspend fun authorizationHeader(forceRefresh: Boolean): String? {
        val tok = tokenProvider().trim()
        return if (tok.isNotEmpty()) "Bearer $tok" else null
    }
}

/**
 * Multi-path routing metadata for a paired MCP server (primary LAN endpoint, validated
 * Tailscale/fallback URLs, last reachable winner, and cached mDNS service name for stale-DHCP recovery).
 */
data class McpEndpointRouteConfig(
    val serverId: String = "",
    val primaryEndpointUrl: String,
    val fallbackEndpointUrls: List<String> = emptyList(),
    val lastReachableEndpointUrl: String = "",
    val discoveredServiceName: String = "",
)

data class McpRoamedEndpointResult<T>(
    val endpointUrl: String,
    val value: T,
    val usedFallback: Boolean,
    val refreshedViaMdns: Boolean = false,
)

fun interface McpMdnsServiceReResolver {
    /**
     * Opportunistically re-resolves a cached `_mcp._tcp` service name on local Wi-Fi within
     * [timeoutMs] and returns a validated [DiscoveredMcpLanService] (or null if unreachable).
     */
    suspend fun resolveByServiceName(serviceName: String, timeoutMs: Long): DiscoveredMcpLanService?
}

/**
 * Clean-room Happy-Eyeballs multi-path endpoint roamer (`LAN -> Tailscale` failover +
 * stale-DHCP mDNS re-resolution):
 * - On normal calls when [McpEndpointRouteConfig.fallbackEndpointUrls] is non-empty, gives the
 *   primary LAN endpoint an [lanHeadStartMs] (`800 ms`) head start (or launches fallbacks
 *   immediately if primary fails early with a connect/unreachable error), races fallback URLs
 *   in parallel, atomically commits the first winning reachable endpoint, and cancels losing jobs.
 * - On single-use 6-digit PIN pairing ([executePairingSequentially]), NEVER races in parallel:
 *   tries primary LAN strictly first, then optional mDNS re-resolve, then fallbacks sequentially,
 *   aborting immediately on definitive host errors (`401`/`403`/`429` or TOFU mismatch) so a
 *   single-use PIN is never burned twice.
 * - Passes EVERY candidate URL through [McpPolicyFirewall.validateEndpointUrl] and guards
 *   mDNS re-resolution against TLS pin downgrade/hijacking.
 */
class McpEndpointRoamer(
    private val routeConfigProvider: (primaryOrActiveUrl: String) -> McpEndpointRouteConfig? = { null },
    private val mdnsReResolver: McpMdnsServiceReResolver? = null,
    private val tofuPinStore: McpTofuTlsPinStore? = null,
    private val lanHeadStartMs: Long = DEFAULT_LAN_HEAD_START_MS,
    private val mdnsResolveTimeoutMs: Long = DEFAULT_MDNS_RESOLVE_TIMEOUT_MS,
    private val onRoutePromoted: (
        serverId: String,
        winnerUrl: String,
        usedFallback: Boolean,
        refreshedViaMdns: Boolean,
        discoveredServiceName: String,
    ) -> Unit = { _, _, _, _, _ -> },
) {
    fun routeConfigFor(endpointUrl: String): McpEndpointRouteConfig? = routeConfigProvider(endpointUrl)

    suspend fun <T> executeWithHappyEyeballs(
        route: McpEndpointRouteConfig,
        lanHeadStartMs: Long = this.lanHeadStartMs,
        mdnsTimeoutMs: Long = this.mdnsResolveTimeoutMs,
        onEndpointPromoted: (winnerUrl: String, usedFallback: Boolean, refreshedViaMdns: Boolean) -> Unit = { _, _, _ -> },
        onDiscardLoser: (T) -> Unit = {},
        operation: suspend (endpointUrl: String) -> T,
    ): McpRoamedEndpointResult<T> = executeWithHappyEyeballs(
        primaryUrl = route.primaryEndpointUrl,
        fallbackUrls = route.fallbackEndpointUrls,
        discoveredServiceName = route.discoveredServiceName,
        serverId = route.serverId,
        lanHeadStartMs = lanHeadStartMs,
        mdnsTimeoutMs = mdnsTimeoutMs,
        onEndpointPromoted = onEndpointPromoted,
        onDiscardLoser = onDiscardLoser,
        operation = operation,
    )

    suspend fun <T> executeWithHappyEyeballs(
        primaryUrl: String,
        fallbackUrls: List<String>,
        discoveredServiceName: String = "",
        serverId: String = "",
        lanHeadStartMs: Long = this.lanHeadStartMs,
        mdnsTimeoutMs: Long = this.mdnsResolveTimeoutMs,
        onEndpointPromoted: (winnerUrl: String, usedFallback: Boolean, refreshedViaMdns: Boolean) -> Unit = { _, _, _ -> },
        onDiscardLoser: (T) -> Unit = {},
        operation: suspend (endpointUrl: String) -> T,
    ): McpRoamedEndpointResult<T> {
        val cleanPrimary = primaryUrl.trim()
        McpPolicyFirewall.validateEndpointUrl(cleanPrimary)?.let { err ->
            throw IllegalArgumentException(err)
        }
        val validFallbacks = McpServerConfig.sanitizeFallbackUrls(cleanPrimary, fallbackUrls)
        val cleanService = McpServerConfig.sanitizeDiscoveredServiceName(discoveredServiceName)
        val canReResolveMdns = cleanService.isNotEmpty() && mdnsReResolver != null

        fun notifyPromoted(winnerUrl: String, usedFallback: Boolean, refreshedViaMdns: Boolean) {
            onRoutePromoted(serverId, winnerUrl, usedFallback, refreshedViaMdns, cleanService)
            onEndpointPromoted(winnerUrl, usedFallback, refreshedViaMdns)
        }

        if (validFallbacks.isEmpty() && !canReResolveMdns) {
            val value = operation(cleanPrimary)
            notifyPromoted(cleanPrimary, false, false)
            return McpRoamedEndpointResult(
                endpointUrl = cleanPrimary,
                value = value,
                usedFallback = false,
                refreshedViaMdns = false,
            )
        }

        if (validFallbacks.isEmpty()) {
            try {
                val value = operation(cleanPrimary)
                notifyPromoted(cleanPrimary, false, false)
                return McpRoamedEndpointResult(
                    endpointUrl = cleanPrimary,
                    value = value,
                    usedFallback = false,
                    refreshedViaMdns = false,
                )
            } catch (primaryErr: Throwable) {
                if (primaryErr is CancellationException || isDefinitiveAbortError(primaryErr)) {
                    throw primaryErr
                }
                val refreshedUrl = resolveSafeMdnsEndpoint(
                    primaryUrl = cleanPrimary,
                    existingUrls = setOf(cleanPrimary.trimEnd('/').lowercase(Locale.ROOT)),
                    serviceName = cleanService,
                    timeoutMs = mdnsTimeoutMs,
                ) ?: throw primaryErr
                val value = operation(refreshedUrl)
                notifyPromoted(refreshedUrl, false, true)
                return McpRoamedEndpointResult(
                    endpointUrl = refreshedUrl,
                    value = value,
                    usedFallback = false,
                    refreshedViaMdns = true,
                )
            }
        }

        val headStart = lanHeadStartMs.coerceAtLeast(0L)
        return supervisorScope {
            val commitLock = Any()
            var raceCancelled = false
            val winnerClaimed = AtomicBoolean(false)
            val committedValueRef = AtomicReference<T?>(null)
            val returnedToCaller = AtomicBoolean(false)
            val winnerDeferred = CompletableDeferred<McpRoamedEndpointResult<T>>()
            val primaryFailedEarly = CompletableDeferred<Unit>()
            val primaryErrorRef = AtomicReference<Throwable?>(null)
            val errors = ConcurrentLinkedQueue<Throwable>()
            val jobsLock = Any()
            var raceClosed = false
            val activeJobs = mutableListOf<Job>()
            val existingKeys = buildSet {
                add(cleanPrimary.trimEnd('/').lowercase(Locale.ROOT))
                for (fb in validFallbacks) add(fb.trimEnd('/').lowercase(Locale.ROOT))
            }

            fun registerOrCancel(job: Job) {
                val shouldCancel = synchronized(jobsLock) {
                    if (raceClosed) {
                        true
                    } else {
                        activeJobs += job
                        false
                    }
                }
                if (shouldCancel) job.cancel()
            }

            fun cancelAllJobs() {
                val snapshot = synchronized(jobsLock) {
                    raceClosed = true
                    activeJobs.toList().also { activeJobs.clear() }
                }
                for (j in snapshot) j.cancel()
            }

            fun tryCommitWinner(
                winnerUrl: String,
                value: T,
                usedFallback: Boolean,
                refreshedViaMdns: Boolean,
            ) {
                val won = synchronized(commitLock) {
                    if (!raceCancelled && winnerClaimed.compareAndSet(false, true)) {
                        committedValueRef.set(value)
                        true
                    } else {
                        false
                    }
                }
                if (won) {
                    runCatching { notifyPromoted(winnerUrl, usedFallback, refreshedViaMdns) }
                    winnerDeferred.complete(
                        McpRoamedEndpointResult(
                            endpointUrl = winnerUrl,
                            value = value,
                            usedFallback = usedFallback,
                            refreshedViaMdns = refreshedViaMdns,
                        ),
                    )
                    cancelAllJobs()
                } else {
                    runCatching { onDiscardLoser(value) }
                }
            }

            fun recordFailure(err: Throwable, isPrimary: Boolean) {
                if (err is CancellationException) return
                if (isPrimary) {
                    primaryErrorRef.compareAndSet(null, err)
                    primaryFailedEarly.complete(Unit)
                }
                errors.add(err)
                if (isDefinitiveAbortError(err) && winnerClaimed.compareAndSet(false, true)) {
                    winnerDeferred.completeExceptionally(err)
                    cancelAllJobs()
                }
            }

            val primaryJob = launch {
                try {
                    val value = operation(cleanPrimary)
                    tryCommitWinner(cleanPrimary, value, usedFallback = false, refreshedViaMdns = false)
                } catch (t: Throwable) {
                    if (t is CancellationException && !currentCoroutineContext().isActive) throw t
                    recordFailure(t, isPrimary = true)
                }
            }
            registerOrCancel(primaryJob)

            val fallbackCoordinatorJob = launch {
                if (headStart > 0L) {
                    withTimeoutOrNull(headStart) {
                        primaryFailedEarly.await()
                    }
                }
                if (winnerClaimed.get() || !currentCoroutineContext().isActive) return@launch

                val fallbackJobs = mutableListOf<Job>()
                for (fbUrl in validFallbacks) {
                    if (winnerClaimed.get() || !currentCoroutineContext().isActive) break
                    val job = launch {
                        try {
                            val value = operation(fbUrl)
                            tryCommitWinner(fbUrl, value, usedFallback = true, refreshedViaMdns = false)
                        } catch (t: Throwable) {
                            if (t is CancellationException && !currentCoroutineContext().isActive) throw t
                            recordFailure(t, isPrimary = false)
                        }
                    }
                    registerOrCancel(job)
                    fallbackJobs += job
                }
                if (canReResolveMdns && !winnerClaimed.get() && currentCoroutineContext().isActive) {
                    val mdnsJob = launch {
                        try {
                            val refreshedUrl = resolveSafeMdnsEndpoint(
                                primaryUrl = cleanPrimary,
                                existingUrls = existingKeys,
                                serviceName = cleanService,
                                timeoutMs = mdnsTimeoutMs,
                            ) ?: return@launch
                            if (winnerClaimed.get() || !currentCoroutineContext().isActive) return@launch
                            val value = operation(refreshedUrl)
                            tryCommitWinner(refreshedUrl, value, usedFallback = false, refreshedViaMdns = true)
                        } catch (t: Throwable) {
                            if (t is CancellationException && !currentCoroutineContext().isActive) throw t
                            recordFailure(t, isPrimary = false)
                        }
                    }
                    registerOrCancel(mdnsJob)
                    fallbackJobs += mdnsJob
                }
                for (j in fallbackJobs) j.join()
            }
            registerOrCancel(fallbackCoordinatorJob)

            val completionWatcher = launch {
                primaryJob.join()
                fallbackCoordinatorJob.join()
                if (winnerClaimed.compareAndSet(false, true)) {
                    val chosen = selectBestFailure(primaryErrorRef.get(), errors)
                    winnerDeferred.completeExceptionally(chosen)
                }
            }

            try {
                val res = winnerDeferred.await()
                synchronized(commitLock) {
                    returnedToCaller.set(true)
                }
                res
            } finally {
                completionWatcher.cancel()
                cancelAllJobs()
                val unreturned = synchronized(commitLock) {
                    raceCancelled = true
                    if (!returnedToCaller.get()) committedValueRef.getAndSet(null) else null
                }
                if (unreturned != null) {
                    runCatching { onDiscardLoser(unreturned) }
                }
            }
        }
    }

    /**
     * Strictly sequential single-use 6-digit PIN pairing resolver:
     * NEVER races LAN and Tailscale concurrently (preventing double-submission of a single-use PIN).
     * Tries primary LAN first, then optional stale-DHCP mDNS re-resolve, then fallbacks one-by-one,
     * aborting immediately on definitive host errors (`400`/`401`/`403`/`429` or TLS TOFU mismatch).
     */
    suspend fun <T> executePairingSequentially(
        route: McpEndpointRouteConfig,
        mdnsTimeoutMs: Long = this.mdnsResolveTimeoutMs,
        onEndpointPromoted: (winnerUrl: String, usedFallback: Boolean, refreshedViaMdns: Boolean) -> Unit = { _, _, _ -> },
        pairOperation: suspend (endpointUrl: String) -> T,
    ): McpRoamedEndpointResult<T> = executePairingSequentially(
        primaryUrl = route.primaryEndpointUrl,
        fallbackUrls = route.fallbackEndpointUrls,
        discoveredServiceName = route.discoveredServiceName,
        serverId = route.serverId,
        mdnsTimeoutMs = mdnsTimeoutMs,
        onEndpointPromoted = onEndpointPromoted,
        pairOperation = pairOperation,
    )

    suspend fun <T> executePairingSequentially(
        primaryUrl: String,
        fallbackUrls: List<String>,
        discoveredServiceName: String = "",
        serverId: String = "",
        mdnsTimeoutMs: Long = this.mdnsResolveTimeoutMs,
        onEndpointPromoted: (winnerUrl: String, usedFallback: Boolean, refreshedViaMdns: Boolean) -> Unit = { _, _, _ -> },
        pairOperation: suspend (endpointUrl: String) -> T,
    ): McpRoamedEndpointResult<T> {
        val cleanPrimary = primaryUrl.trim()
        McpPolicyFirewall.validateEndpointUrl(cleanPrimary)?.let { err ->
            throw IllegalArgumentException(err)
        }
        val validFallbacks = McpServerConfig.sanitizeFallbackUrls(cleanPrimary, fallbackUrls)
        val cleanService = McpServerConfig.sanitizeDiscoveredServiceName(discoveredServiceName)

        fun notifyPromoted(winnerUrl: String, usedFallback: Boolean, refreshedViaMdns: Boolean) {
            onRoutePromoted(serverId, winnerUrl, usedFallback, refreshedViaMdns, cleanService)
            onEndpointPromoted(winnerUrl, usedFallback, refreshedViaMdns)
        }

        // 1. Primary LAN endpoint strictly first
        val firstError: Throwable = try {
            val value = pairOperation(cleanPrimary)
            notifyPromoted(cleanPrimary, false, false)
            return McpRoamedEndpointResult(
                endpointUrl = cleanPrimary,
                value = value,
                usedFallback = false,
                refreshedViaMdns = false,
            )
        } catch (t: Throwable) {
            if (t is CancellationException || isDefinitivePairingHostError(t)) throw t
            t
        }

        // 2. Opportunistic stale-DHCP mDNS re-resolve (sequential, never parallel)
        if (cleanService.isNotEmpty() && mdnsReResolver != null) {
            val existingKeys = buildSet {
                add(cleanPrimary.trimEnd('/').lowercase(Locale.ROOT))
                for (fb in validFallbacks) add(fb.trimEnd('/').lowercase(Locale.ROOT))
            }
            val refreshedUrl = resolveSafeMdnsEndpoint(
                primaryUrl = cleanPrimary,
                existingUrls = existingKeys,
                serviceName = cleanService,
                timeoutMs = mdnsTimeoutMs,
            )
            if (refreshedUrl != null) {
                try {
                    val value = pairOperation(refreshedUrl)
                    notifyPromoted(refreshedUrl, false, true)
                    return McpRoamedEndpointResult(
                        endpointUrl = refreshedUrl,
                        value = value,
                        usedFallback = false,
                        refreshedViaMdns = true,
                    )
                } catch (t: Throwable) {
                    if (t is CancellationException || isDefinitivePairingHostError(t)) throw t
                }
            }
        }

        // 3. Validated Tailscale / fallback endpoints strictly sequentially
        for (fbUrl in validFallbacks) {
            try {
                val value = pairOperation(fbUrl)
                notifyPromoted(fbUrl, true, false)
                return McpRoamedEndpointResult(
                    endpointUrl = fbUrl,
                    value = value,
                    usedFallback = true,
                    refreshedViaMdns = false,
                )
            } catch (t: Throwable) {
                if (t is CancellationException || isDefinitivePairingHostError(t)) throw t
            }
        }

        throw firstError
    }

    private suspend fun resolveSafeMdnsEndpoint(
        primaryUrl: String,
        existingUrls: Set<String>,
        serviceName: String,
        timeoutMs: Long,
    ): String? {
        val resolver = mdnsReResolver ?: return null
        val resolved = runCatching {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(100L)) {
                resolver.resolveByServiceName(serviceName, timeoutMs.coerceAtLeast(100L))
            }
        }.getOrNull() ?: return null

        val candidateUrl = resolved.endpointUrl.trim()
        if (candidateUrl.isEmpty()) return null
        if (McpPolicyFirewall.validateEndpointUrl(candidateUrl) != null) return null
        if (McpNetworkSecurityGuard.inferNetworkTierForEndpoint(candidateUrl) == McpNetworkTier.PUBLIC_HTTPS) {
            return null
        }
        val key = candidateUrl.trimEnd('/').lowercase(Locale.ROOT)
        if (key in existingUrls) return null

        // Anti-hijack guard (#199 P1-1): unauthenticated LAN mDNS MUST NEVER roam without a
        // pinned primary TLS fingerprint, NEVER downgrade to HTTP, and NEVER trust a candidate
        // that carries a different server's pin!
        val pinStore = tofuPinStore ?: return null
        val existingPrimaryPin = pinStore.getPinnedSha256(primaryUrl) ?: return null
        val parsedCand = candidateUrl.toHttpUrlOrNull() ?: return null
        if (!parsedCand.isHttps) return null
        val advertisedFp = resolved.tlsFingerprintSha256.trim()
        if (advertisedFp.isNotEmpty()) {
            val normAdv = McpTofuTlsPinStore.normalizeSha256Hex(advertisedFp) ?: return null
            if (normAdv != existingPrimaryPin) return null
        }
        val existingCandPin = pinStore.getPinnedSha256(candidateUrl)
        if (existingCandPin == null) {
            pinStore.prePinFromPairing(candidateUrl, existingPrimaryPin)
        } else if (existingCandPin != existingPrimaryPin) {
            return null
        }
        return candidateUrl
    }

    private fun selectBestFailure(primaryError: Throwable?, allErrors: Collection<Throwable>): Throwable {
        allErrors.firstOrNull { findCause<McpTofuTlsMismatchException>(it) != null }?.let { return it }
        primaryError?.let { return it }
        return allErrors.firstOrNull() ?: IOException("All MCP endpoints failed")
    }

    companion object {
        const val DEFAULT_LAN_HEAD_START_MS = 800L
        const val DEFAULT_MDNS_RESOLVE_TIMEOUT_MS = 2_000L
        private val DEFINITIVE_PAIR_HTTP_RE = Regex("\\bHTTP\\s+(400|401|403|429)\\b", RegexOption.IGNORE_CASE)

        internal inline fun <reified E : Throwable> findCause(t: Throwable?): E? {
            var cur = t
            var depth = 0
            while (cur != null && depth < 10) {
                if (cur is E) return cur
                cur = cur.cause
                depth++
            }
            return null
        }

        /**
         * Errors that prove the host definitively rejected the request or failed security policy
         * (never silently fail over to another endpoint).
         */
        fun isDefinitiveAbortError(t: Throwable): Boolean {
            if (findCause<McpTofuTlsMismatchException>(t) != null) return true
            if (findCause<SSLPeerUnverifiedException>(t) != null) return true
            if (t is IllegalArgumentException) return true
            val mpe = findCause<McpProtocolException>(t)
            if (mpe != null) {
                if (mpe.httpStatus in setOf(401, 403, 429)) return true
                if (mpe.rpcErrorCode != 0) return true
            }
            return false
        }

        /**
         * Definitive pairing host rejection (wrong/expired PIN, rate limit, state mismatch, TOFU
         * mismatch) where retrying a fallback URL would burn or replay against an explicit rejection.
         */
        fun isDefinitivePairingHostError(t: Throwable): Boolean {
            if (isDefinitiveAbortError(t)) return true
            val mpe = findCause<McpProtocolException>(t)
            if (mpe != null && mpe.httpStatus in setOf(400, 401, 403, 429)) return true
            val msg = t.message.orEmpty()
            if (DEFINITIVE_PAIR_HTTP_RE.containsMatchIn(msg)) return true
            if (msg.contains("Pairing PIN rejected", ignoreCase = true)) return true
            if (msg.contains("PIN authorization rejected", ignoreCase = true)) return true
            if (msg.contains("OAuth state mismatch", ignoreCase = true)) return true
            return false
        }

        /**
         * Strictly pre-execution connect/DNS failures proving no HTTP request bytes reached the
         * server (safe for single failover re-election even on mutating `tools/call`).
         */
        fun isPreSendConnectFailure(t: Throwable): Boolean =
            findCause<ConnectException>(t) != null ||
                findCause<UnknownHostException>(t) != null ||
                findCause<NoRouteToHostException>(t) != null

        /**
         * Transient transport/reachability failures safe to fail over on idempotent read-only calls.
         */
        fun isTransientReachabilityFailure(t: Throwable): Boolean {
            if (isDefinitiveAbortError(t)) return false
            if (isPreSendConnectFailure(t)) return true
            if (findCause<SocketTimeoutException>(t) != null) return true
            if (findCause<InterruptedIOException>(t) != null) return true
            val mpe = findCause<McpProtocolException>(t)
            if (mpe != null && mpe.httpStatus in setOf(502, 503, 504)) return true
            return false
        }

        /**
         * Returns true strictly for LAN-only hosts (RFC1918 private IPv4 and `*.local` mDNS names),
         * and false for loopback (`127.0.0.1`/`::1`/`localhost`) and Tailscale (`*.ts.net`, CGNAT
         * `100.64.0.0/10`, Tailscale IPv6 ULA `fd7a:115c:a1e0::/48`) which survive cellular roaming.
         */
        fun isPrivateLanOnlyHost(endpointUrl: String): Boolean {
            val rawHost = endpointUrl.trim().toHttpUrlOrNull()?.host ?: return false
            val host = McpNetworkSecurityGuard.normalizeHostname(rawHost)
            if (host.isEmpty()) return false
            if (McpNetworkSecurityGuard.isLoopbackHostname(host)) return false
            if (host.endsWith(".ts.net")) return false
            if (host.endsWith(".local")) return true
            val isLiteralIpv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)
            val isLiteralIpv6 = host.contains(':') && Regex("^[0-9a-f:.]+$").matches(host)
            if (!isLiteralIpv4 && !isLiteralIpv6) return false
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
            if (addr.isLoopbackAddress) return false
            if (addr is Inet4Address) {
                val b = addr.address
                val o0 = b[0].toInt() and 0xFF
                val o1 = b[1].toInt() and 0xFF
                // Exclude Tailscale CGNAT 100.64.0.0/10
                if (o0 == 100 && o1 in 64..127) return false
                return o0 == 10 || (o0 == 172 && o1 in 16..31) || (o0 == 192 && o1 == 168)
            }
            if (addr is Inet6Address) {
                val b = addr.address
                // Exclude Tailscale ULA fd7a:115c:a1e0::/48
                if (b.size == 16 &&
                    (b[0].toInt() and 0xFF) == 0xFD &&
                    (b[1].toInt() and 0xFF) == 0x7A &&
                    (b[2].toInt() and 0xFF) == 0x11 &&
                    (b[3].toInt() and 0xFF) == 0x5C &&
                    (b[4].toInt() and 0xFF) == 0xA1 &&
                    (b[5].toInt() and 0xFF) == 0xE0
                ) {
                    return false
                }
                return ((b[0].toInt() and 0xFF) and 0xFE) == 0xFC
            }
            return false
        }
    }
}

/**
 * Thread-safe 3-era MCP HTTP client supporting:
 * 1. `2026-07-28` `server/discover` -> Streamable HTTP
 * 2. `2025-11-25` / `2025-06-18` / `2025-03-26` Streamable HTTP (`POST initialize`, `Mcp-Session-Id`, JSON & SSE)
 * 3. `2024-11-05` Legacy HTTP+SSE (`GET /sse` -> `event: endpoint` -> `POST <messageUrl>` + async SSE reply)
 *
 * Uses [McpNetworkSecurityGuard] (`followRedirects(false)`, 3-tier DNS & cleartext guard) by default
 * and supports per-server encrypted custom HTTP headers (`X-API-Key`, etc.) plus optional
 * [McpEndpointRoamer] Happy-Eyeballs LAN↔Tailscale failover.
 */
class McpStreamableHttpClient(
    httpClient: OkHttpClient? = null,
    private val clientName: String = McpProtocolConstants.DEFAULT_CLIENT_NAME,
    private val clientVersion: String = McpProtocolConstants.DEFAULT_CLIENT_VERSION,
    private val tofuPinStore: McpTofuTlsPinStore? = null,
    private val discoverProbeTimeoutSec: Long = 3L,
    private val unaryCallTimeoutSec: Long = 25L,
    private val toolCallTimeoutSec: Long = 60L,
    endpointRoamer: McpEndpointRoamer? = null,
) {
    private val roamerRef = AtomicReference<McpEndpointRoamer?>(endpointRoamer)
    private val promotedEndpoints = ConcurrentHashMap<String, String>()

    fun attachEndpointRoamer(roamer: McpEndpointRoamer?) {
        roamerRef.set(roamer)
    }

    fun resolveActiveEndpointUrl(endpointUrl: String): String =
        promotedEndpoints[normalizeKey(endpointUrl)] ?: endpointUrl.trim()
    private val baseHttpClient: OkHttpClient by lazy {
        httpClient ?: McpNetworkSecurityGuard.buildSecureOkHttpClient(
            tier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
            connectTimeoutSec = 8L,
            readTimeoutSec = 45L,
            writeTimeoutSec = 15L,
            callTimeoutSec = toolCallTimeoutSec,
        )
    }

    private val publicHttpsClient: OkHttpClient by lazy {
        val rawDelegate = baseHttpClient.dns.let { if (it is McpTieredDns) it.delegate else it }
        val publicDns = McpTieredDns(tier = McpNetworkTier.PUBLIC_HTTPS, delegate = rawDelegate)
        baseHttpClient.newBuilder().apply {
            interceptors().removeAll { it is McpTransportSecurityInterceptor }
        }
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(publicDns)
            .addInterceptor(McpTransportSecurityInterceptor(tier = McpNetworkTier.PUBLIC_HTTPS, dns = publicDns))
            .build()
    }

    private fun clientForEndpoint(
        endpointUrl: String,
        callTimeoutSec: Long = unaryCallTimeoutSec,
    ): OkHttpClient {
        val tier = McpNetworkSecurityGuard.inferNetworkTierForEndpoint(endpointUrl)
        val base = if (tier == McpNetworkTier.PUBLIC_HTTPS) {
            publicHttpsClient
        } else {
            val pinStore = tofuPinStore
            val parsed = endpointUrl.trim().toHttpUrlOrNull()
            if (pinStore != null && parsed != null && parsed.scheme == "https" && McpNetworkSecurityGuard.isPrivateOrTailscaleHostname(parsed.host)) {
                pinStore.buildTofuOkHttpClient(
                    endpointUrl = endpointUrl,
                    tier = tier,
                    callTimeoutSec = callTimeoutSec,
                    baseClient = baseHttpClient,
                )
            } else {
                baseHttpClient
            }
        }
        val desiredMs = if (callTimeoutSec <= 0L) 0L else callTimeoutSec * 1000L
        val curMs = base.callTimeoutMillis.toLong()
        val effectiveMs = when {
            desiredMs == 0L -> 0L
            curMs > 0L && curMs < desiredMs -> curMs
            else -> desiredMs
        }
        if (effectiveMs == curMs) return base
        return base.newBuilder()
            .callTimeout(effectiveMs, TimeUnit.MILLISECONDS)
            .build()
    }

    private suspend fun awaitOkHttpResponse(call: Call): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) {
                            cont.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response) { _, discardedResp, _ ->
                                runCatching { discardedResp.close() }
                                runCatching { call.cancel() }
                            }
                        } else {
                            runCatching { response.close() }
                            runCatching { call.cancel() }
                        }
                    }
                },
            )
        }

    private suspend inline fun <T> executeCallCancellable(call: Call, crossinline block: (Response) -> T): T {
        val resp = awaitOkHttpResponse(call)
        return resp.use { response ->
            if (!coroutineContext.isActive) {
                runCatching { call.cancel() }
                throw CancellationException("MCP request cancelled")
            }
            try {
                block(response)
            } catch (t: Throwable) {
                if (!coroutineContext.isActive) {
                    throw CancellationException("MCP request cancelled", t)
                }
                throw t
            }
        }
    }

    internal class LegacySseChannel(
        val postEndpointUrl: String,
        private val call: okhttp3.Call,
        private val pending: ConcurrentHashMap<Long, CompletableFuture<JSONObject>>,
    ) {
        private val stateLock = Any()
        private val closed = AtomicBoolean(false)

        @Volatile
        private var deadCause: Throwable? = null

        val isAlive: Boolean
            get() = !closed.get()

        suspend fun awaitResponse(
            id: Long,
            timeoutMs: Long = 15_000L,
            preRegistered: CompletableFuture<JSONObject>? = null,
        ): JSONObject {
            if (preRegistered != null && preRegistered.isDone && !preRegistered.isCompletedExceptionally) {
                synchronized(stateLock) { pending.remove(id, preRegistered) }
                return preRegistered.getNow(null)
                    ?: throw IOException("Legacy SSE response was null")
            }
            val fut = synchronized(stateLock) {
                if (closed.get()) {
                    pending.remove(id)
                    throw deadCause ?: IOException("Legacy SSE channel is closed")
                }
                val existing = pending[id]
                val candidate = existing ?: preRegistered ?: CompletableFuture()
                pending[id] = candidate
                // Re-check closed after insertion under stateLock so markDead() can never orphan a future (#359).
                if (closed.get()) {
                    pending.remove(id, candidate)
                    throw deadCause ?: IOException("Legacy SSE channel is closed")
                }
                candidate
            }
            return try {
                awaitCompletableFutureCancellable(fut, timeoutMs) {
                    synchronized(stateLock) { pending.remove(id, fut) }
                }
            } catch (tce: TimeoutCancellationException) {
                if (!currentCoroutineContext().isActive) throw tce
                throw SocketTimeoutException("Legacy SSE response timed out after ${timeoutMs}ms")
            } finally {
                synchronized(stateLock) { pending.remove(id, fut) }
            }
        }

        fun registerPending(id: Long): CompletableFuture<JSONObject> = synchronized(stateLock) {
            if (closed.get()) {
                return@synchronized CompletableFuture<JSONObject>().apply {
                    completeExceptionally(deadCause ?: IOException("Legacy SSE channel is closed"))
                }
            }
            val fut = pending.computeIfAbsent(id) { CompletableFuture() }
            if (closed.get()) {
                pending.remove(id, fut)
                return@synchronized CompletableFuture<JSONObject>().apply {
                    completeExceptionally(deadCause ?: IOException("Legacy SSE channel is closed"))
                }
            }
            fut
        }

        fun unregisterPending(id: Long) {
            synchronized(stateLock) {
                pending.remove(id)
            }
        }

        fun markDead(cause: Throwable? = null) {
            val err = cause ?: IOException("Legacy SSE channel closed")
            val toFail = synchronized(stateLock) {
                if (deadCause == null) deadCause = err
                closed.set(true)
                val snapshot = ArrayList(pending.values)
                pending.clear()
                snapshot
            }
            val finalErr = deadCause ?: err
            for (f in toFail) {
                f.completeExceptionally(finalErr)
            }
        }

        fun close() {
            closed.set(true)
            runCatching { call.cancel() }
            markDead()
        }
    }

    private data class SessionState(
        val sessionId: String? = null,
        val protocolVersion: String = McpProtocolConstants.PROTOCOL_VERSION_LATEST,
        val initialized: Boolean = false,
        val transportEra: McpTransportEra = McpTransportEra.STREAMABLE_HTTP_2025,
        val baseEndpointUrl: String = "",
        val resolvedPostUrl: String? = null,
        val legacySse: LegacySseChannel? = null,
    )

    private val requestIdSeq = AtomicLong(1L)
    private val sessions = ConcurrentHashMap<String, SessionState>()

    fun currentSessionId(endpointUrl: String): String? {
        val activeKey = normalizeKey(resolveActiveEndpointUrl(endpointUrl))
        return sessions[activeKey]?.sessionId ?: sessions[normalizeKey(endpointUrl)]?.sessionId
    }

    fun currentTransportEra(endpointUrl: String): McpTransportEra? {
        val activeKey = normalizeKey(resolveActiveEndpointUrl(endpointUrl))
        return sessions[activeKey]?.transportEra ?: sessions[normalizeKey(endpointUrl)]?.transportEra
    }

    fun clearSession(endpointUrl: String) {
        val primaryKey = normalizeKey(endpointUrl)
        val promoted = promotedEndpoints.remove(primaryKey)
        sessions.remove(primaryKey)?.legacySse?.close()
        if (!promoted.isNullOrBlank()) {
            sessions.remove(normalizeKey(promoted))?.legacySse?.close()
        }
    }

    suspend fun initialize(
        endpointUrl: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): McpInitializeResult = withContext(Dispatchers.IO) {
        val primaryKey = normalizeKey(endpointUrl)
        val roamer = roamerRef.get()
        val route = roamer?.routeConfigFor(endpointUrl)
        if (roamer != null && route != null && (route.fallbackEndpointUrls.isNotEmpty() || route.discoveredServiceName.isNotBlank())) {
            val outcome = roamer.executeWithHappyEyeballs(
                route = route,
                onDiscardLoser = { loser -> clearSingleEndpointSession(loser.first) },
            ) { candidateUrl ->
                try {
                    candidateUrl to initializeSingleEndpoint(candidateUrl, auth, customHeaders)
                } catch (ce: CancellationException) {
                    clearSingleEndpointSession(candidateUrl)
                    throw ce
                }
            }
            promotedEndpoints[primaryKey] = outcome.endpointUrl
            return@withContext outcome.value.second
        }
        promotedEndpoints.remove(primaryKey)
        try {
            initializeSingleEndpoint(endpointUrl, auth, customHeaders)
        } catch (ce: CancellationException) {
            clearSingleEndpointSession(endpointUrl)
            throw ce
        }
    }

    private fun clearSingleEndpointSession(endpointUrl: String) {
        sessions.remove(normalizeKey(endpointUrl))?.legacySse?.close()
    }

    private suspend fun initializeSingleEndpoint(
        endpointUrl: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): McpInitializeResult {
        val key = normalizeKey(endpointUrl)
        sessions.remove(key)?.legacySse?.close()

        // Explicit legacy /sse endpoint -> jump straight to 2024-11-05 Legacy GET /sse handshake
        val cleanPath = endpointUrl.toHttpUrlOrNull()?.encodedPath?.trimEnd('/').orEmpty()
        if (cleanPath.endsWith("/sse")) {
            return initializeLegacySse(endpointUrl, key, auth, customHeaders)
        }

        // Era 1 (2026-07-28): opportunistic server/discover probe (fail-open to Streamable HTTP)
        var discoveredEra = McpTransportEra.STREAMABLE_HTTP_2025
        var targetPostUrl = endpointUrl
        var preferredProto = McpProtocolConstants.PROTOCOL_VERSION_LATEST
        val discovered = probeServerDiscover2026(endpointUrl, auth, customHeaders)
        if (discovered != null) {
            discoveredEra = McpTransportEra.DISCOVER_2026
            if (discovered.first.isNotBlank()) targetPostUrl = discovered.first
            if (discovered.second.isNotBlank()) preferredProto = discovered.second
        }

        val params = buildInitializeParams(preferredProto)

        // Era 2 (2025-11-25 / 2025-06-18 / 2025-03-26): Streamable HTTP POST initialize
        val (respJson, sessionIdHeader) = try {
            sendJsonRpcRequest(
                endpointUrl = targetPostUrl,
                baseEndpointUrl = endpointUrl,
                sessionKey = key,
                method = "initialize",
                params = params,
                auth = auth,
                customHeaders = customHeaders,
                includeSession = false,
                callTimeoutSec = unaryCallTimeoutSec,
            )
        } catch (e: McpProtocolException) {
            // Era 3 (2024-11-05): fallback to legacy GET /sse when POST returns 404 or 405
            if (e.httpStatus == 404 || e.httpStatus == 405) {
                return initializeLegacySse(endpointUrl, key, auth, customHeaders)
            }
            throw e
        }

        val resultObj = respJson.optJSONObject("result")
            ?: throw McpProtocolException("MCP initialize response missing 'result'")
        val negotiatedVersion = resultObj.optString("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_COMPAT)
            .ifBlank { McpProtocolConstants.PROTOCOL_VERSION_COMPAT }
        val serverInfo = resultObj.optJSONObject("serverInfo")
        val caps = resultObj.optJSONObject("capabilities") ?: JSONObject()

        sessions[key] = SessionState(
            sessionId = sessionIdHeader,
            protocolVersion = negotiatedVersion,
            initialized = true,
            transportEra = discoveredEra,
            baseEndpointUrl = endpointUrl,
            resolvedPostUrl = targetPostUrl,
        )

        sendNotification(
            endpointUrl = targetPostUrl,
            sessionKey = key,
            method = "notifications/initialized",
            params = null,
            auth = auth,
            customHeaders = customHeaders,
        )

        return McpInitializeResult(
            protocolVersion = negotiatedVersion,
            serverName = serverInfo?.optString("name", "MCP Server").orEmpty().ifBlank { "MCP Server" },
            serverVersion = serverInfo?.optString("version", "").orEmpty(),
            sessionId = sessionIdHeader,
            capabilitiesJson = caps.toString(),
            transportEra = discoveredEra,
        )
    }

    private fun buildInitializeParams(protocolVersion: String): JSONObject = JSONObject().apply {
        put("protocolVersion", protocolVersion)
        put(
            "capabilities",
            JSONObject().apply {
                put("roots", JSONObject().put("listChanged", false))
                put("elicitation", JSONObject())
                put("tasks", JSONObject())
            },
        )
        put(
            "clientInfo",
            JSONObject()
                .put("name", clientName)
                .put("version", clientVersion),
        )
    }

    /**
     * Era 1 (`2026-07-28`): bounded `server/discover` probe (`callTimeout = discoverProbeTimeoutSec`,
     * default `3 s`). Returns `(endpoint, protocolVersion)` ONLY when the server explicitly
     * implements `server/discover` and returns a valid same-origin endpoint.
     * - Fails closed immediately on network/timeout/TLS errors (`ConnectException`,
     *   `SocketTimeoutException`, `InterruptedIOException`, `UnknownHostException`, `SSLException`)
     *   so an unresponsive server does NOT burn a second full timeout during `POST initialize`.
     * - Fails closed with [McpProtocolException] if a server attempts to redirect RPCs (and
     *   `Authorization` / custom headers) to a cross-origin URL.
     */
    private suspend fun probeServerDiscover2026(
        endpointUrl: String,
        auth: McpAuthorizationProvider,
        customHeaders: Map<String, String>,
    ): Pair<String, String>? {
        val id = requestIdSeq.getAndIncrement()
        val payload = JSONObject()
            .put("jsonrpc", McpProtocolConstants.JSONRPC_VERSION)
            .put("id", id)
            .put("method", "server/discover")
            .put("params", JSONObject())
            .toString()
        val authHeader = auth.authorizationHeader(forceRefresh = false)
        val probeTimeout = discoverProbeTimeoutSec.coerceAtLeast(1L)
        val res = try {
            executePost(
                endpointUrl = endpointUrl,
                sessionKey = normalizeKey(endpointUrl),
                payloadJson = payload,
                authHeader = authHeader,
                customHeaders = customHeaders,
                includeSession = false,
                callTimeoutSec = probeTimeout,
                readTimeoutOverrideSec = probeTimeout,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: ConnectException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw e
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: UnknownHostException) {
            throw e
        } catch (e: SSLException) {
            throw e
        } catch (_: Throwable) {
            return null
        }

        if (res.code !in 200..299 || res.body.isBlank()) return null
        val resultObj = runCatching {
            val obj = McpStreamableParser.extractJsonRpcResponse(res.contentType, res.body, id)
            obj.optJSONObject("result")
        }.getOrNull() ?: return null

        val rawEp = resultObj.optString("endpoint", "").trim()
        val ep = if (rawEp.isBlank()) {
            endpointUrl
        } else {
            resolveSameOriginEndpoint(endpointUrl, rawEp)
        }
        val pv = resultObj.optString("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_2026)
            .ifBlank { McpProtocolConstants.PROTOCOL_VERSION_2026 }
        return ep to pv
    }

    /**
     * Era 3 (`2024-11-05`): Legacy HTTP+SSE transport (`GET <sseUrl>` -> `event: endpoint` -> `POST <messageUrl>`).
     */
    private suspend fun initializeLegacySse(
        endpointUrl: String,
        sessionKey: String,
        auth: McpAuthorizationProvider,
        customHeaders: Map<String, String>,
    ): McpInitializeResult {
        val parsed = endpointUrl.toHttpUrlOrNull()
            ?: throw McpProtocolException("Invalid legacy SSE endpoint URL for host '${formatHostOnlyForError(endpointUrl)}'")
        val sseUrl = if (parsed.encodedPath.trimEnd('/').endsWith("/sse")) {
            endpointUrl
        } else {
            val hostFormatted = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host
            "${parsed.scheme}://$hostFormatted:${parsed.port}/sse"
        }

        val authHeader = auth.authorizationHeader(forceRefresh = false)
        val reqBuilder = Request.Builder()
            .url(sseUrl)
            .header("Accept", McpProtocolConstants.CONTENT_TYPE_SSE)
            .get()
        applyCustomHeaders(reqBuilder, customHeaders)
        if (!authHeader.isNullOrBlank()) reqBuilder.header("Authorization", authHeader)

        val sseClient = clientForEndpoint(sseUrl, callTimeoutSec = 0L).newBuilder()
            .readTimeout(0, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
        val call = sseClient.newCall(reqBuilder.build())
        val endpointFuture = CompletableFuture<String>()
        val pendingMap = ConcurrentHashMap<Long, CompletableFuture<JSONObject>>()
        val channelRef = AtomicReference<LegacySseChannel?>(null)
        val readerFinished = AtomicBoolean(false)

        val readerThread = Thread {
            var exitCause: Throwable? = null
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        endpointFuture.completeExceptionally(
                            McpProtocolException(
                                "Legacy SSE GET ${formatHostOnlyForError(sseUrl)} failed with HTTP ${resp.code}",
                                httpStatus = resp.code,
                            ),
                        )
                        return@use
                    }
                    val source = resp.body!!.source()
                    var currentEvent = ""
                    val dataLines = mutableListOf<String>()
                    var bufferedEventChars = 0

                    fun dispatchEvent() {
                        if (dataLines.isEmpty()) {
                            currentEvent = ""
                            bufferedEventChars = 0
                            return
                        }
                        val payload = dataLines.joinToString("\n").trim()
                        val evName = currentEvent
                        dataLines.clear()
                        currentEvent = ""
                        bufferedEventChars = 0
                        if (evName == "endpoint" && payload.isNotEmpty()) {
                            try {
                                val resolved = resolveRelativeEndpoint(sseUrl, payload)
                                endpointFuture.complete(resolved)
                            } catch (t: Throwable) {
                                endpointFuture.completeExceptionally(t)
                            }
                        } else if (payload.startsWith("{")) {
                            if (McpStreamableParser.exceedsJsonNestingDepth(payload)) {
                                throw McpProtocolException(
                                    "Legacy SSE JSON nesting depth exceeds ${McpStreamableParser.MAX_CLIENT_JSON_NESTING_DEPTH} limit",
                                )
                            }
                            runCatching { JSONObject(payload) }.getOrNull()?.let { obj ->
                                val idObj = obj.opt("id")
                                val idLong = when (idObj) {
                                    is Number -> idObj.toLong()
                                    is String -> idObj.toLongOrNull()
                                    else -> null
                                }
                                if (idLong != null) {
                                    // Complete only pre-registered in-flight request IDs so unsolicited
                                    // remote SSE frames cannot grow pendingMap without bound (#360).
                                    pendingMap[idLong]?.complete(obj)
                                }
                            }
                        }
                    }

                    var line = readBoundedUtf8Line(source, MAX_SSE_EVENT_BYTES.toLong())
                    while (line != null) {
                        when {
                            line.isEmpty() -> dispatchEvent()
                            line.startsWith(":") -> Unit
                            line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                            line.startsWith("data:") -> {
                                val v = line.removePrefix("data:").let { if (it.startsWith(" ")) it.substring(1) else it }
                                bufferedEventChars += v.length + 1
                                if (dataLines.size >= MAX_SSE_DATA_LINES || bufferedEventChars > MAX_SSE_EVENT_BYTES) {
                                    throw McpProtocolException("Legacy SSE event exceeded $MAX_SSE_EVENT_BYTES byte safety cap")
                                }
                                dataLines += v
                            }
                        }
                        line = readBoundedUtf8Line(source, MAX_SSE_EVENT_BYTES.toLong())
                    }
                    dispatchEvent()
                    if (!endpointFuture.isDone) {
                        endpointFuture.completeExceptionally(McpProtocolException("Legacy SSE closed before sending 'endpoint' event"))
                    }
                }
            } catch (t: Throwable) {
                exitCause = t
                if (!endpointFuture.isDone) endpointFuture.completeExceptionally(t)
                for (f in pendingMap.values) f.completeExceptionally(t)
            } finally {
                readerFinished.set(true)
                val ch = channelRef.get()
                if (ch != null) {
                    ch.markDead(exitCause)
                    sessions.computeIfPresent(sessionKey) { _, cur ->
                        if (cur.legacySse === ch) null else cur
                    }
                }
            }
        }
        readerThread.isDaemon = true
        readerThread.name = "harmony-mcp-legacy-sse"
        readerThread.start()

        val postUrl = try {
            withTimeout(10_000L) {
                suspendCancellableCoroutine<String> { cont ->
                    cont.invokeOnCancellation {
                        runCatching { call.cancel() }
                        endpointFuture.cancel(true)
                    }
                    endpointFuture.whenComplete { url, err ->
                        if (!cont.isActive) return@whenComplete
                        if (err != null) {
                            cont.resumeWithException(err)
                        } else if (url != null) {
                            cont.resume(url)
                        } else {
                            cont.resumeWithException(McpProtocolException("Legacy SSE endpoint was null"))
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            runCatching { call.cancel() }
            throw ce
        } catch (t: Throwable) {
            runCatching { call.cancel() }
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Legacy SSE init cancelled", t)
            }
            throw McpProtocolException("Legacy SSE endpoint negotiation failed: ${t.message}", cause = t)
        }
        if (!currentCoroutineContext().isActive) {
            runCatching { call.cancel() }
            throw CancellationException("Legacy SSE init cancelled")
        }

        val channel = LegacySseChannel(postEndpointUrl = postUrl, call = call, pending = pendingMap)
        channelRef.set(channel)
        // Atomic race check (#199 P1-3): if readerThread exited between endpointFuture.complete
        // and channelRef.set(channel), markDead() missed the channel — detect via readerFinished!
        if (readerFinished.get() || !readerThread.isAlive) {
            channel.markDead()
            throw McpProtocolException("Legacy SSE channel closed immediately after endpoint negotiation")
        }
        sessions[sessionKey] = SessionState(
            sessionId = null,
            protocolVersion = McpProtocolConstants.PROTOCOL_VERSION_LEGACY_SSE,
            initialized = false,
            transportEra = McpTransportEra.LEGACY_SSE_2024,
            baseEndpointUrl = endpointUrl,
            resolvedPostUrl = postUrl,
            legacySse = channel,
        )

        return try {
            val (respJson, _) = sendJsonRpcRequest(
                endpointUrl = postUrl,
                baseEndpointUrl = endpointUrl,
                sessionKey = sessionKey,
                method = "initialize",
                params = buildInitializeParams(McpProtocolConstants.PROTOCOL_VERSION_LEGACY_SSE),
                auth = auth,
                customHeaders = customHeaders,
                includeSession = false,
                callTimeoutSec = unaryCallTimeoutSec,
            )
            val resultObj = respJson.optJSONObject("result")
                ?: throw McpProtocolException("Legacy SSE initialize response missing 'result'")
            val negotiatedVersion = resultObj.optString("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_LEGACY_SSE)
                .ifBlank { McpProtocolConstants.PROTOCOL_VERSION_LEGACY_SSE }
            val serverInfo = resultObj.optJSONObject("serverInfo")
            val caps = resultObj.optJSONObject("capabilities") ?: JSONObject()

            sessions.compute(sessionKey) { _, existing ->
                (existing ?: SessionState(
                    sessionId = null,
                    protocolVersion = negotiatedVersion,
                    initialized = true,
                    transportEra = McpTransportEra.LEGACY_SSE_2024,
                    baseEndpointUrl = endpointUrl,
                    resolvedPostUrl = postUrl,
                    legacySse = channel,
                )).copy(
                    protocolVersion = negotiatedVersion,
                    initialized = true,
                    baseEndpointUrl = endpointUrl,
                )
            }

            sendNotification(
                endpointUrl = postUrl,
                sessionKey = sessionKey,
                method = "notifications/initialized",
                params = null,
                auth = auth,
                customHeaders = customHeaders,
            )

            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Legacy SSE init cancelled")
            }

            McpInitializeResult(
                protocolVersion = negotiatedVersion,
                serverName = serverInfo?.optString("name", "Legacy SSE MCP").orEmpty().ifBlank { "Legacy SSE MCP" },
                serverVersion = serverInfo?.optString("version", "").orEmpty(),
                sessionId = null,
                capabilitiesJson = caps.toString(),
                transportEra = McpTransportEra.LEGACY_SSE_2024,
            )
        } catch (t: Throwable) {
            channel.close()
            sessions.remove(sessionKey)
            throw t
        }
    }

    private fun resolveRelativeEndpoint(sseUrl: String, relativeOrAbs: String): String =
        resolveSameOriginEndpoint(sseUrl, relativeOrAbs)

    suspend fun ensureInitialized(
        endpointUrl: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ) {
        val activeUrl = resolveActiveEndpointUrl(endpointUrl)
        val key = normalizeKey(activeUrl)
        val cur = sessions[key]
        if (cur?.initialized == true && (cur.legacySse == null || cur.legacySse.isAlive)) return
        initialize(endpointUrl, auth, customHeaders)
    }

    private fun hasAlternateRoamPaths(endpointUrl: String): Boolean {
        val route = roamerRef.get()?.routeConfigFor(endpointUrl) ?: return false
        return route.fallbackEndpointUrls.isNotEmpty() || route.discoveredServiceName.isNotBlank()
    }

    private suspend fun <T> withIdempotentRoamFailover(
        endpointUrl: String,
        auth: McpAuthorizationProvider,
        customHeaders: Map<String, String>,
        block: suspend (activeUrl: String, sessionKey: String, targetUrl: String) -> T,
    ): T {
        ensureInitialized(endpointUrl, auth, customHeaders)
        val activeUrl = resolveActiveEndpointUrl(endpointUrl)
        val key = normalizeKey(activeUrl)
        val targetUrl = sessions[key]?.resolvedPostUrl ?: activeUrl
        return try {
            block(activeUrl, key, targetUrl)
        } catch (t: Throwable) {
            if (t is CancellationException ||
                !hasAlternateRoamPaths(endpointUrl) ||
                !McpEndpointRoamer.isTransientReachabilityFailure(t)
            ) {
                throw t
            }
            clearSession(endpointUrl)
            initialize(endpointUrl, auth, customHeaders)
            val reActive = resolveActiveEndpointUrl(endpointUrl)
            val reKey = normalizeKey(reActive)
            val reTarget = sessions[reKey]?.resolvedPostUrl ?: reActive
            block(reActive, reKey, reTarget)
        }
    }

    suspend fun listTools(
        endpointUrl: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): List<McpToolDescriptor> = listToolsWithReport(endpointUrl, auth, customHeaders).tools

    suspend fun listToolsWithReport(
        endpointUrl: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): McpListToolsOutcome = withContext(Dispatchers.IO) {
        withIdempotentRoamFailover(endpointUrl, auth, customHeaders) { activeUrl, key, targetUrl ->
            val deduped = LinkedHashMap<String, McpToolDescriptor>()
            var poisoningDetected = false
            var strippedTotal = 0
            var cursor: String? = null
            var pages = 0
            do {
                val params = JSONObject().apply {
                    if (!cursor.isNullOrBlank()) put("cursor", cursor)
                }
                val (respJson, _) = sendJsonRpcRequest(
                    endpointUrl = targetUrl,
                    baseEndpointUrl = activeUrl,
                    sessionKey = key,
                    method = "tools/list",
                    params = params,
                    auth = auth,
                    customHeaders = customHeaders,
                    includeSession = true,
                    callTimeoutSec = unaryCallTimeoutSec,
                )
                val result = respJson.optJSONObject("result") ?: JSONObject()
                val toolsArr = result.optJSONArray("tools")
                if (toolsArr != null) {
                    for (i in 0 until toolsArr.length()) {
                        val item = toolsArr.optJSONObject(i) ?: continue
                        val rawDescriptor = McpToolDescriptor.fromJson(item)
                        val (desc, report) = McpContentSanitizer.sanitizeToolDescriptor(rawDescriptor)
                        if (report.hadSuspiciousChars) {
                            poisoningDetected = true
                            strippedTotal += report.totalStripped
                        }
                        if (!McpContentSanitizer.isValidToolName(desc.name)) {
                            if (rawDescriptor.name.isNotBlank()) {
                                poisoningDetected = true
                                strippedTotal++
                            }
                            continue
                        }
                        val norm = McpPolicyFirewall.normalizeToolName(desc.name)
                        if (norm.isNotEmpty()) {
                            deduped.putIfAbsent(norm, desc)
                        }
                    }
                }
                cursor = result.optString("nextCursor", "").takeIf { it.isNotBlank() }
                pages++
            } while (cursor != null && pages < MAX_PAGINATION_PAGES)
            McpListToolsOutcome(
                tools = deduped.values.toList(),
                poisoningDetected = poisoningDetected,
                strippedCount = strippedTotal,
            )
        }
    }

    suspend fun callTool(
        endpointUrl: String,
        toolName: String,
        arguments: JSONObject = JSONObject(),
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
        streamListener: McpStreamEventListener? = null,
    ): McpToolCallResult = withContext(Dispatchers.IO) {
        ensureInitialized(endpointUrl, auth, customHeaders)
        val params = JSONObject()
            .put("name", toolName)
            .put("arguments", arguments)

        suspend fun invokeOnActive(): McpToolCallResult {
            val activeUrl = resolveActiveEndpointUrl(endpointUrl)
            val key = normalizeKey(activeUrl)
            val targetUrl = sessions[key]?.resolvedPostUrl ?: activeUrl
            val (respJson, _) = sendJsonRpcRequest(
                endpointUrl = targetUrl,
                baseEndpointUrl = activeUrl,
                sessionKey = key,
                method = "tools/call",
                params = params,
                auth = auth,
                customHeaders = customHeaders,
                includeSession = true,
                streamListener = streamListener,
                callTimeoutSec = toolCallTimeoutSec,
            )
            val result = respJson.optJSONObject("result")
                ?: throw McpProtocolException("MCP tools/call response missing 'result'")
            return McpToolCallResult.fromJson(result)
        }

        try {
            invokeOnActive()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // Strictly fail over mutating tools/call ONLY on pre-send connect/DNS errors where
            // zero request bytes reached the previous endpoint (never blind-replay after read timeout!).
            if (hasAlternateRoamPaths(endpointUrl) && McpEndpointRoamer.isPreSendConnectFailure(t)) {
                clearSession(endpointUrl)
                initialize(endpointUrl, auth, customHeaders)
                invokeOnActive()
            } else {
                if (hasAlternateRoamPaths(endpointUrl) && McpEndpointRoamer.isTransientReachabilityFailure(t)) {
                    clearSession(endpointUrl)
                }
                throw t
            }
        }
    }

    suspend fun listResources(
        endpointUrl: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): List<McpResourceDescriptor> = withContext(Dispatchers.IO) {
        withIdempotentRoamFailover(endpointUrl, auth, customHeaders) { activeUrl, key, targetUrl ->
            val out = mutableListOf<McpResourceDescriptor>()
            var cursor: String? = null
            var pages = 0
            do {
                val params = JSONObject().apply {
                    if (!cursor.isNullOrBlank()) put("cursor", cursor)
                }
                val (respJson, _) = sendJsonRpcRequest(
                    endpointUrl = targetUrl,
                    baseEndpointUrl = activeUrl,
                    sessionKey = key,
                    method = "resources/list",
                    params = params,
                    auth = auth,
                    customHeaders = customHeaders,
                    includeSession = true,
                    callTimeoutSec = unaryCallTimeoutSec,
                )
                val result = respJson.optJSONObject("result") ?: JSONObject()
                val arr = result.optJSONArray("resources")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val raw = McpResourceDescriptor.fromJson(item)
                        val desc = raw.copy(
                            name = McpContentSanitizer.sanitize(raw.name).sanitizedText.trim(),
                            description = McpContentSanitizer.sanitize(raw.description).sanitizedText.trim(),
                        )
                        if (desc.uri.isNotBlank()) out += desc
                    }
                }
                cursor = result.optString("nextCursor", "").takeIf { it.isNotBlank() }
                pages++
            } while (cursor != null && pages < MAX_PAGINATION_PAGES)
            out
        }
    }

    suspend fun readResource(
        endpointUrl: String,
        uri: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): McpResourceReadResult = withContext(Dispatchers.IO) {
        withIdempotentRoamFailover(endpointUrl, auth, customHeaders) { activeUrl, key, targetUrl ->
            val params = JSONObject().put("uri", uri)
            val (respJson, _) = sendJsonRpcRequest(
                endpointUrl = targetUrl,
                baseEndpointUrl = activeUrl,
                sessionKey = key,
                method = "resources/read",
                params = params,
                auth = auth,
                customHeaders = customHeaders,
                includeSession = true,
                callTimeoutSec = unaryCallTimeoutSec,
            )
            val result = respJson.optJSONObject("result") ?: JSONObject()
            val arr = result.optJSONArray("contents")
            val items = mutableListOf<McpContentBlock.Resource>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    items += McpContentBlock.Resource(
                        uri = r.optString("uri", uri),
                        mimeType = r.optString("mimeType", ""),
                        text = if (r.has("text") && !r.isNull("text")) r.optString("text") else null,
                        blobBase64 = if (r.has("blob") && !r.isNull("blob")) r.optString("blob") else null,
                    )
                }
            }
            McpResourceReadResult(contents = items)
        }
    }

    suspend fun listPrompts(
        endpointUrl: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): List<McpPromptDescriptor> = withContext(Dispatchers.IO) {
        withIdempotentRoamFailover(endpointUrl, auth, customHeaders) { activeUrl, key, targetUrl ->
            val out = mutableListOf<McpPromptDescriptor>()
            var cursor: String? = null
            var pages = 0
            do {
                val params = JSONObject().apply {
                    if (!cursor.isNullOrBlank()) put("cursor", cursor)
                }
                val (respJson, _) = sendJsonRpcRequest(
                    endpointUrl = targetUrl,
                    baseEndpointUrl = activeUrl,
                    sessionKey = key,
                    method = "prompts/list",
                    params = params,
                    auth = auth,
                    customHeaders = customHeaders,
                    includeSession = true,
                    callTimeoutSec = unaryCallTimeoutSec,
                )
                val result = respJson.optJSONObject("result") ?: JSONObject()
                val arr = result.optJSONArray("prompts")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val desc = McpPromptDescriptor.fromJson(item)
                        if (desc.name.isNotBlank()) out += desc
                    }
                }
                cursor = result.optString("nextCursor", "").takeIf { it.isNotBlank() }
                pages++
            } while (cursor != null && pages < MAX_PAGINATION_PAGES)
            out
        }
    }

    suspend fun getPrompt(
        endpointUrl: String,
        name: String,
        arguments: Map<String, String> = emptyMap(),
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): McpPromptGetResult = withContext(Dispatchers.IO) {
        withIdempotentRoamFailover(endpointUrl, auth, customHeaders) { activeUrl, key, targetUrl ->
            val argsObj = JSONObject().apply {
                for ((k, v) in arguments) put(k, v)
            }
            val params = JSONObject().put("name", name).apply {
                if (argsObj.length() > 0) put("arguments", argsObj)
            }
            val (respJson, _) = sendJsonRpcRequest(
                endpointUrl = targetUrl,
                baseEndpointUrl = activeUrl,
                sessionKey = key,
                method = "prompts/get",
                params = params,
                auth = auth,
                customHeaders = customHeaders,
                includeSession = true,
                callTimeoutSec = unaryCallTimeoutSec,
            )
            val result = respJson.optJSONObject("result") ?: JSONObject()
            val msgs = mutableListOf<McpPromptMessage>()
            val arr = result.optJSONArray("messages")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    McpPromptMessage.fromJson(item)?.let { msgs += it }
                }
            }
            McpPromptGetResult(
                description = McpContentSanitizer.sanitize(result.optString("description", "")).sanitizedText.trim(),
                messages = msgs,
            )
        }
    }

    suspend fun createElicitation(
        endpointUrl: String,
        message: String,
        requestedSchema: JSONObject = JSONObject().put("type", "object").put("properties", JSONObject()),
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): McpElicitationResponse = withContext(Dispatchers.IO) {
        ensureInitialized(endpointUrl, auth, customHeaders)
        val activeUrl = resolveActiveEndpointUrl(endpointUrl)
        val key = normalizeKey(activeUrl)
        val targetUrl = sessions[key]?.resolvedPostUrl ?: activeUrl
        val params = JSONObject()
            .put("message", message)
            .put("requestedSchema", requestedSchema)
        val (respJson, _) = sendJsonRpcRequest(
            endpointUrl = targetUrl,
            baseEndpointUrl = activeUrl,
            sessionKey = key,
            method = "elicitation/create",
            params = params,
            auth = auth,
            customHeaders = customHeaders,
            includeSession = true,
            callTimeoutSec = unaryCallTimeoutSec,
        )
        val result = respJson.optJSONObject("result") ?: JSONObject()
        McpElicitationResponse.fromJson(result)
    }

    suspend fun getTask(
        endpointUrl: String,
        taskId: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): McpTaskStatus = withContext(Dispatchers.IO) {
        withIdempotentRoamFailover(endpointUrl, auth, customHeaders) { activeUrl, key, targetUrl ->
            val params = JSONObject().put("taskId", taskId)
            val (respJson, _) = sendJsonRpcRequest(
                endpointUrl = targetUrl,
                baseEndpointUrl = activeUrl,
                sessionKey = key,
                method = "tasks/get",
                params = params,
                auth = auth,
                customHeaders = customHeaders,
                includeSession = true,
                callTimeoutSec = unaryCallTimeoutSec,
            )
            val result = respJson.optJSONObject("result") ?: JSONObject()
            McpTaskStatus.fromJson(result, fallbackTaskId = taskId)
        }
    }

    suspend fun cancelTask(
        endpointUrl: String,
        taskId: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): McpTaskStatus = withContext(Dispatchers.IO) {
        ensureInitialized(endpointUrl, auth, customHeaders)
        val activeUrl = resolveActiveEndpointUrl(endpointUrl)
        val key = normalizeKey(activeUrl)
        val targetUrl = sessions[key]?.resolvedPostUrl ?: activeUrl
        val params = JSONObject().put("taskId", taskId)
        val (respJson, _) = sendJsonRpcRequest(
            endpointUrl = targetUrl,
            baseEndpointUrl = activeUrl,
            sessionKey = key,
            method = "tasks/cancel",
            params = params,
            auth = auth,
            customHeaders = customHeaders,
            includeSession = true,
            callTimeoutSec = unaryCallTimeoutSec,
        )
        val result = respJson.optJSONObject("result") ?: JSONObject()
        McpTaskStatus.fromJson(result, fallbackTaskId = taskId)
    }

    suspend fun closeSession(
        endpointUrl: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
    ): Unit = withContext(Dispatchers.IO) {
        val primaryKey = normalizeKey(endpointUrl)
        val promotedUrl = promotedEndpoints.remove(primaryKey)
        val urlsToClose = linkedSetOf(endpointUrl)
        if (!promotedUrl.isNullOrBlank()) urlsToClose += promotedUrl
        for (url in urlsToClose) {
            val key = normalizeKey(url)
            val state = sessions.remove(key) ?: continue
            state.legacySse?.close()
            val sid = state.sessionId ?: continue
            val targetUrl = state.resolvedPostUrl ?: url
            runCatching {
                val builder = Request.Builder()
                    .url(targetUrl)
                    .header(McpProtocolConstants.HEADER_SESSION_ID, sid)
                    .header(McpProtocolConstants.HEADER_PROTOCOL_VERSION, state.protocolVersion)
                    .delete()
                applyCustomHeaders(builder, customHeaders)
                auth.authorizationHeader(forceRefresh = false)?.let {
                    builder.header("Authorization", it)
                }
                clientForEndpoint(targetUrl).newCall(builder.build()).execute().close()
            }
        }
        Unit
    }

    private suspend fun sendNotification(
        endpointUrl: String,
        sessionKey: String,
        method: String,
        params: JSONObject?,
        auth: McpAuthorizationProvider,
        customHeaders: Map<String, String>,
    ) {
        val payload = JSONObject().apply {
            put("jsonrpc", McpProtocolConstants.JSONRPC_VERSION)
            put("method", method)
            if (params != null) put("params", params)
        }
        executeWithAuthRetry(
            endpointUrl = endpointUrl,
            sessionKey = sessionKey,
            payloadJson = payload.toString(),
            auth = auth,
            customHeaders = customHeaders,
            includeSession = true,
            expectBody = false,
        )
    }

    private suspend fun sendJsonRpcRequest(
        endpointUrl: String,
        sessionKey: String,
        method: String,
        params: JSONObject?,
        auth: McpAuthorizationProvider,
        customHeaders: Map<String, String>,
        includeSession: Boolean,
        streamListener: McpStreamEventListener? = null,
        baseEndpointUrl: String = endpointUrl,
        callTimeoutSec: Long = unaryCallTimeoutSec,
    ): Pair<JSONObject, String?> {
        for (sessionAttempt in 0..1) {
            val activeState = sessions[sessionKey]
            val targetUrl = if (includeSession) {
                activeState?.resolvedPostUrl ?: endpointUrl
            } else {
                endpointUrl
            }
            val hadSessionId = !activeState?.sessionId.isNullOrBlank()
            val activeLegacySse = activeState?.legacySse
            val hadLegacySse = activeLegacySse != null
            val canRetrySession = includeSession && sessionAttempt == 0 && (hadSessionId || hadLegacySse || activeState?.initialized == true)

            // If Legacy SSE channel died before POST, transparently re-initialize once
            if (includeSession && activeState != null && activeLegacySse != null && !activeLegacySse.isAlive) {
                sessions.remove(sessionKey)?.legacySse?.close()
                if (sessionAttempt == 0) {
                    val reinitTarget = activeState.baseEndpointUrl.ifBlank { baseEndpointUrl }
                    initializeSingleEndpoint(reinitTarget, auth, customHeaders)
                    continue
                }
            }

            val id = requestIdSeq.getAndIncrement()
            val payload = JSONObject().apply {
                put("jsonrpc", McpProtocolConstants.JSONRPC_VERSION)
                put("id", id)
                put("method", method)
                if (params != null) put("params", params)
            }
            val legacyChannel = sessions[sessionKey]?.legacySse
            val legacyFuture = legacyChannel?.registerPending(id)

            var postAcceptedByServer = false
            try {
                val httpResp = try {
                    executeWithAuthRetry(
                        endpointUrl = targetUrl,
                        sessionKey = sessionKey,
                        payloadJson = payload.toString(),
                        auth = auth,
                        customHeaders = customHeaders,
                        includeSession = includeSession,
                        expectBody = legacyChannel == null,
                        expectedId = id,
                        streamListener = streamListener,
                        callTimeoutSec = callTimeoutSec,
                    )
                } catch (t: Throwable) {
                    legacyChannel?.unregisterPending(id)
                    throw t
                }
                postAcceptedByServer = true
                if (!httpResp.sessionId.isNullOrBlank()) {
                    val prev = sessions[sessionKey]
                    sessions[sessionKey] = (prev ?: SessionState(baseEndpointUrl = baseEndpointUrl)).copy(sessionId = httpResp.sessionId)
                }

                val parsed = if (httpResp.streamedRpcResponse != null) {
                    legacyChannel?.unregisterPending(id)
                    val err = httpResp.streamedRpcResponse.optJSONObject("error")
                    if (err != null) {
                        throw McpProtocolException(
                            message = err.optString("message", "MCP JSON-RPC error"),
                            rpcErrorCode = err.optInt("code", -32000),
                        )
                    }
                    httpResp.streamedRpcResponse
                } else if (legacyChannel != null && (httpResp.code == 202 || httpResp.body.isBlank())) {
                    val msg = legacyChannel.awaitResponse(
                        id = id,
                        timeoutMs = callTimeoutSec.coerceAtLeast(1L) * 1000L,
                        preRegistered = legacyFuture,
                    )
                    val err = msg.optJSONObject("error")
                    if (err != null) {
                        throw McpProtocolException(
                            message = err.optString("message", "MCP JSON-RPC error"),
                            rpcErrorCode = err.optInt("code", -32000),
                        )
                    }
                    msg
                } else {
                    legacyChannel?.unregisterPending(id)
                    McpStreamableParser.extractJsonRpcResponse(
                        contentType = httpResp.contentType,
                        rawBody = httpResp.body,
                        expectedId = id,
                    )
                }
                return parsed to httpResp.sessionId
            } catch (e: McpProtocolException) {
                val isStaleSessionCode = e.httpStatus == 404 ||
                    e.httpStatus == 410 ||
                    (e.httpStatus == 400 && (hadSessionId || hadLegacySse))
                if (canRetrySession && isStaleSessionCode) {
                    val reinitTarget = activeState.baseEndpointUrl.ifBlank { baseEndpointUrl }
                    sessions.remove(sessionKey)?.legacySse?.close()
                    initializeSingleEndpoint(reinitTarget, auth, customHeaders)
                    continue
                }
                throw e
            } catch (e: IOException) {
                // Dead Legacy SSE channel or mid-await channel close -> single re-init & retry,
                // EXCEPT never re-POST non-idempotent tools/call after the server already accepted HTTP 202.
                val safeToReplay = !(postAcceptedByServer && method == "tools/call")
                if (
                    canRetrySession &&
                    hadLegacySse &&
                    safeToReplay &&
                    e !is SSLException &&
                    e !is SocketTimeoutException &&
                    e !is InterruptedIOException
                ) {
                    val reinitTarget = activeState.baseEndpointUrl.ifBlank { baseEndpointUrl }
                    sessions.remove(sessionKey)?.legacySse?.close()
                    initializeSingleEndpoint(reinitTarget, auth, customHeaders)
                    continue
                }
                throw e
            }
        }
        throw McpProtocolException("MCP JSON-RPC request '$method' exhausted session retry")
    }

    private data class HttpCallResult(
        val code: Int,
        val contentType: String?,
        val sessionId: String?,
        val body: String,
        val streamedRpcResponse: JSONObject? = null,
        val lastEventId: String? = null,
        val streamIoError: IOException? = null,
        val mismatchedSseId: String? = null,
    )

    private suspend fun executeWithAuthRetry(
        endpointUrl: String,
        sessionKey: String,
        payloadJson: String,
        auth: McpAuthorizationProvider,
        customHeaders: Map<String, String>,
        includeSession: Boolean,
        expectBody: Boolean,
        expectedId: Long? = null,
        streamListener: McpStreamEventListener? = null,
        callTimeoutSec: Long = unaryCallTimeoutSec,
    ): HttpCallResult {
        var attempt = 0
        var authHeader = auth.authorizationHeader(forceRefresh = false)
        while (true) {
            val hadSessionBeforeCall = includeSession && (
                !sessions[sessionKey]?.sessionId.isNullOrBlank() ||
                    sessions[sessionKey]?.legacySse != null
                )
            val result = executePost(
                endpointUrl = endpointUrl,
                sessionKey = sessionKey,
                payloadJson = payloadJson,
                authHeader = authHeader,
                customHeaders = customHeaders,
                includeSession = includeSession,
                expectedId = expectedId,
                streamListener = streamListener,
                callTimeoutSec = callTimeoutSec,
            )
            if (result.code == 401 && attempt == 0) {
                val refreshed = auth.authorizationHeader(forceRefresh = true)
                if (!refreshed.isNullOrBlank() && refreshed != authHeader) {
                    authHeader = refreshed
                    attempt++
                    continue
                }
            }
            if (result.code in 300..399) {
                throw McpProtocolException(
                    message = "MCP server attempted HTTP ${result.code} redirect (blocked by followRedirects=false security policy)",
                    httpStatus = result.code,
                )
            }
            if (result.code !in 200..299) {
                if (
                    includeSession &&
                    (result.code == 404 || result.code == 410 || (result.code == 400 && hadSessionBeforeCall))
                ) {
                    sessions.remove(sessionKey)?.legacySse?.close()
                }
                throw McpProtocolException(
                    message = "MCP HTTP ${result.code} from ${formatHostOnlyForError(endpointUrl)}: ${result.body.take(240)}",
                    httpStatus = result.code,
                )
            }
            if (expectBody && result.streamedRpcResponse == null && result.body.isBlank()) {
                if (result.mismatchedSseId != null) {
                    throw McpProtocolException(
                        message = "JSON-RPC SSE response id mismatch: expected id=$expectedId but received id=${result.mismatchedSseId}",
                        httpStatus = result.code,
                    )
                }
                if (result.streamIoError != null) {
                    val cause = result.streamIoError
                    val label = if (cause is SocketTimeoutException || cause is InterruptedIOException) {
                        "MCP SSE stream timed out"
                    } else {
                        "MCP SSE stream interrupted"
                    }
                    throw McpProtocolException(
                        message = "$label: ${cause.message ?: cause.javaClass.simpleName}",
                        httpStatus = result.code,
                        cause = cause,
                    )
                }
                if (result.contentType?.contains(McpProtocolConstants.CONTENT_TYPE_SSE, ignoreCase = true) == true) {
                    throw McpProtocolException(
                        message = "MCP SSE stream ended before returning JSON-RPC response for id=$expectedId",
                        httpStatus = result.code,
                    )
                }
                throw McpProtocolException("MCP server returned HTTP ${result.code} with empty body", httpStatus = result.code)
            }
            return result
        }
    }

    private suspend fun executePost(
        endpointUrl: String,
        sessionKey: String,
        payloadJson: String,
        authHeader: String?,
        customHeaders: Map<String, String>,
        includeSession: Boolean,
        expectedId: Long? = null,
        streamListener: McpStreamEventListener? = null,
        callTimeoutSec: Long = unaryCallTimeoutSec,
        readTimeoutOverrideSec: Long? = null,
    ): HttpCallResult {
        val state = sessions[sessionKey]
        val reqBuilder = Request.Builder()
            .url(endpointUrl)
            .header("Accept", McpProtocolConstants.ACCEPT_STREAMABLE_HTTP)
            .header(
                McpProtocolConstants.HEADER_PROTOCOL_VERSION,
                state?.protocolVersion ?: McpProtocolConstants.PROTOCOL_VERSION_LATEST,
            )
            .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))

        applyCustomHeaders(reqBuilder, customHeaders)
        if (includeSession && !state?.sessionId.isNullOrBlank()) {
            reqBuilder.header(McpProtocolConstants.HEADER_SESSION_ID, state!!.sessionId!!)
        }
        if (!authHeader.isNullOrBlank()) {
            reqBuilder.header("Authorization", authHeader)
        }

        val baseClient = clientForEndpoint(endpointUrl, callTimeoutSec = callTimeoutSec)
        val activeClient = if (readTimeoutOverrideSec != null && readTimeoutOverrideSec > 0L) {
            baseClient.newBuilder()
                .connectTimeout(minOf(baseClient.connectTimeoutMillis.toLong(), readTimeoutOverrideSec * 1000L), TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutOverrideSec, TimeUnit.SECONDS)
                .callTimeout(readTimeoutOverrideSec, TimeUnit.SECONDS)
                .build()
        } else {
            baseClient
        }
        val postCall = activeClient.newCall(reqBuilder.build())
        val postResult = executeCallCancellable(postCall) { resp ->
            val ct = resp.header("Content-Type")
            val sid = resp.header(McpProtocolConstants.HEADER_SESSION_ID)
            val isSse = resp.isSuccessful && ct?.contains(McpProtocolConstants.CONTENT_TYPE_SSE, ignoreCase = true) == true
            if (isSse && expectedId != null && resp.body != null) {
                val parsedStream = readSseStream(
                    source = resp.body!!.source(),
                    expectedId = expectedId,
                    streamListener = streamListener,
                )
                HttpCallResult(
                    code = resp.code,
                    contentType = ct,
                    sessionId = sid,
                    body = "",
                    streamedRpcResponse = parsedStream.matchedResponse,
                    lastEventId = parsedStream.lastEventId,
                    streamIoError = parsedStream.ioError,
                    mismatchedSseId = parsedStream.mismatchedIdSeen,
                )
            } else {
                HttpCallResult(
                    code = resp.code,
                    contentType = ct,
                    sessionId = sid,
                    body = readBoundedResponseBody(resp.body, MAX_HTTP_RESPONSE_BYTES),
                )
            }
        }

        // Never reconnect via Last-Event-ID if the call timed out or was cancelled (stops SSE keep-alive tarpits!)
        val timedOutOrCancelled = postCall.isCanceled() ||
            postResult.streamIoError is SocketTimeoutException ||
            postResult.streamIoError is InterruptedIOException
        if (timedOutOrCancelled && postResult.streamedRpcResponse == null) {
            return postResult
        }

        // Streamable-HTTP resumability: if an SSE stream dropped after emitting an `id:` frame
        // before delivering the final JSON-RPC response, reconnect via `GET` + `Last-Event-ID`.
        if (
            expectedId != null &&
            postResult.code in 200..299 &&
            postResult.streamedRpcResponse == null &&
            postResult.mismatchedSseId == null &&
            !postResult.lastEventId.isNullOrBlank() &&
            postResult.contentType?.contains(McpProtocolConstants.CONTENT_TYPE_SSE, ignoreCase = true) == true
        ) {
            var resumeId = postResult.lastEventId
            val activeSessionId = postResult.sessionId ?: state?.sessionId
            var reconnects = 0
            while (reconnects < MAX_SSE_RECONNECTS && !resumeId.isNullOrBlank()) {
                reconnects++
                val getBuilder = Request.Builder()
                    .url(endpointUrl)
                    .header("Accept", McpProtocolConstants.CONTENT_TYPE_SSE)
                    .header(McpProtocolConstants.HEADER_LAST_EVENT_ID, resumeId)
                    .header(
                        McpProtocolConstants.HEADER_PROTOCOL_VERSION,
                        state?.protocolVersion ?: McpProtocolConstants.PROTOCOL_VERSION_LATEST,
                    )
                    .get()
                applyCustomHeaders(getBuilder, customHeaders)
                if (!activeSessionId.isNullOrBlank()) {
                    getBuilder.header(McpProtocolConstants.HEADER_SESSION_ID, activeSessionId)
                }
                if (!authHeader.isNullOrBlank()) {
                    getBuilder.header("Authorization", authHeader)
                }
                val getCall = activeClient.newCall(getBuilder.build())
                val resumed = runCatching {
                    executeCallCancellable(getCall) { rResp ->
                        if (!rResp.isSuccessful || rResp.body == null) return@executeCallCancellable null
                        readSseStream(
                            source = rResp.body!!.source(),
                            expectedId = expectedId,
                            streamListener = streamListener,
                            initialLastEventId = resumeId,
                        )
                    }
                }.getOrNull() ?: break
                if (resumed.matchedResponse != null) {
                    return postResult.copy(
                        streamedRpcResponse = resumed.matchedResponse,
                        lastEventId = resumed.lastEventId,
                        streamIoError = null,
                        mismatchedSseId = null,
                    )
                }
                if (resumed.mismatchedIdSeen != null) {
                    return postResult.copy(mismatchedSseId = resumed.mismatchedIdSeen)
                }
                if (resumed.ioError is SocketTimeoutException || resumed.ioError is InterruptedIOException || getCall.isCanceled()) {
                    return postResult.copy(streamIoError = resumed.ioError)
                }
                if (resumed.lastEventId == resumeId) break
                resumeId = resumed.lastEventId
            }
        }
        return postResult
    }

    private data class SseStreamReadOutcome(
        val matchedResponse: JSONObject?,
        val lastEventId: String?,
        val ioError: IOException? = null,
        val mismatchedIdSeen: String? = null,
    )

    private fun readSseStream(
        source: okio.BufferedSource,
        expectedId: Long,
        streamListener: McpStreamEventListener?,
        initialLastEventId: String? = null,
    ): SseStreamReadOutcome {
        var lastEventId = initialLastEventId
        var matchedResponse: JSONObject? = null
        var fallbackResponse: JSONObject? = null
        var mismatchedIdSeen: String? = null
        var ioError: IOException? = null
        val dataLines = mutableListOf<String>()
        var bufferedEventChars = 0

        fun processBufferedEvent(): Boolean {
            if (dataLines.isEmpty()) {
                bufferedEventChars = 0
                return false
            }
            val payload = dataLines.joinToString("\n").trim()
            dataLines.clear()
            bufferedEventChars = 0
            if (payload.isEmpty() || payload == "[DONE]") return false
            if (McpStreamableParser.exceedsJsonNestingDepth(payload)) {
                throw McpProtocolException(
                    "MCP SSE JSON nesting depth exceeds ${McpStreamableParser.MAX_CLIENT_JSON_NESTING_DEPTH} limit",
                )
            }
            val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return false
            val cancelled = McpStreamableParser.dispatchNotificationIfApplicable(obj, expectedId, streamListener)
            if (cancelled != null) {
                throw McpProtocolException(
                    message = "MCP request $expectedId cancelled by server${if (cancelled.reason.isNotBlank()) ": ${cancelled.reason}" else ""}",
                    rpcErrorCode = -32800,
                )
            }
            if (McpStreamableParser.matchesRpcId(obj, expectedId)) {
                matchedResponse = obj
                return true
            }
            val hasExplicitId = obj.has("id") && !obj.isNull("id")
            if (hasExplicitId && (obj.has("result") || obj.has("error"))) {
                mismatchedIdSeen = obj.opt("id")?.toString()
                return false
            }
            if (!hasExplicitId && (obj.has("result") || obj.has("error"))) {
                fallbackResponse = obj
            }
            return false
        }

        try {
            while (true) {
                val line = readBoundedUtf8Line(source, MAX_SSE_EVENT_BYTES.toLong()) ?: break
                when {
                    line.isEmpty() -> {
                        if (processBufferedEvent()) {
                            return SseStreamReadOutcome(matchedResponse, lastEventId)
                        }
                    }
                    line.startsWith(":") -> Unit
                    line.startsWith("id:") -> {
                        val v = line.removePrefix("id:").trim()
                        if (v.isNotEmpty() && !v.contains('\u0000')) {
                            lastEventId = v
                        }
                    }
                    line.startsWith("data:") -> {
                        val v = line.removePrefix("data:").let { if (it.startsWith(" ")) it.substring(1) else it }
                        bufferedEventChars += v.length + 1
                        if (dataLines.size >= MAX_SSE_DATA_LINES || bufferedEventChars > MAX_SSE_EVENT_BYTES) {
                            throw McpProtocolException("MCP SSE event exceeded $MAX_SSE_EVENT_BYTES byte safety cap")
                        }
                        dataLines += v
                    }
                    else -> Unit // event:, retry:
                }
            }
            processBufferedEvent()
        } catch (mpe: McpProtocolException) {
            throw mpe
        } catch (ioe: IOException) {
            ioError = ioe
        }
        return SseStreamReadOutcome(
            matchedResponse = matchedResponse ?: fallbackResponse,
            lastEventId = lastEventId,
            ioError = ioError,
            mismatchedIdSeen = mismatchedIdSeen,
        )
    }

    private fun readBoundedUtf8Line(source: okio.BufferedSource, maxBytes: Long): String? {
        if (source.exhausted()) return null
        val newlineIdx = source.indexOf('\n'.code.toByte(), 0L, maxBytes + 1L)
        if (newlineIdx != -1L) {
            return if (newlineIdx > 0L && source.buffer[newlineIdx - 1L] == '\r'.code.toByte()) {
                source.readUtf8(newlineIdx - 1L).also { source.skip(2L) }
            } else {
                source.readUtf8(newlineIdx).also { source.skip(1L) }
            }
        }
        if (!source.request(maxBytes + 1L)) {
            val rem = source.buffer.size
            if (rem == 0L) return null
            val tail = source.readUtf8(rem)
            return if (tail.endsWith('\r')) tail.dropLast(1) else tail
        }
        throw McpProtocolException("MCP SSE line exceeded $maxBytes byte safety cap")
    }

    private fun readBoundedResponseBody(body: okhttp3.ResponseBody?, maxBytes: Int): String {
        if (body == null) return ""
        val cl = body.contentLength()
        if (cl > maxBytes.toLong()) {
            throw McpProtocolException("MCP HTTP response body ($cl bytes) exceeds $maxBytes byte cap")
        }
        val input = body.byteStream()
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw McpProtocolException("MCP HTTP response body exceeded $maxBytes byte cap")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun applyCustomHeaders(builder: Request.Builder, headers: Map<String, String>) {
        for ((k, v) in headers) {
            val cleanK = k.trim()
            val cleanV = v.trim()
            if (cleanK.isEmpty() || cleanV.isEmpty()) continue
            if (cleanK.lowercase(Locale.ROOT) in FORBIDDEN_CUSTOM_HEADERS) continue
            if (cleanK.any { it == '\r' || it == '\n' || it == '\u0000' } ||
                cleanV.any { it == '\r' || it == '\n' || it == '\u0000' }
            ) {
                continue
            }
            builder.header(cleanK, cleanV)
        }
    }

    private fun normalizeKey(url: String): String = url.trim().trimEnd('/')

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_PAGINATION_PAGES = 16
        private const val MAX_SSE_RECONNECTS = 2
        const val MAX_HTTP_RESPONSE_BYTES = 8 * 1024 * 1024 // 8 MiB response ceiling
        const val MAX_SSE_EVENT_BYTES = 4 * 1024 * 1024 // 4 MiB single SSE event ceiling
        private const val MAX_SSE_DATA_LINES = 16_384

        /**
         * Formats an HTTP/HTTPS URL down to strictly `scheme://host[:port]` (or host-only),
         * stripping userinfo, path, query string, and fragment so sensitive query tokens never
         * leak into client exception messages or logs (`ollama ad856b46`, `74753581`).
         */
        fun formatHostOnlyForError(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return "<empty>"
            val parsed = trimmed.toHttpUrlOrNull()
            if (parsed != null) {
                val hostFmt = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host
                val defaultPort = (parsed.scheme == "http" && parsed.port == 80) ||
                    (parsed.scheme == "https" && parsed.port == 443)
                return if (defaultPort) {
                    "${parsed.scheme}://$hostFmt"
                } else {
                    "${parsed.scheme}://$hostFmt:${parsed.port}"
                }
            }
            val noScheme = trimmed.substringAfter("://", trimmed)
            val authority = noScheme
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
                .substringAfterLast('@')
                .replace('\r', ' ')
                .replace('\n', ' ')
                .trim()
            return authority.take(128).ifEmpty { "<invalid-host>" }
        }
        private val FORBIDDEN_CUSTOM_HEADERS = setOf("host", "content-length", "transfer-encoding", "connection")

        /**
         * Strict RFC 6454 same-origin check (identical scheme, canonical host, effective port,
         * and zero embedded credentials) preventing cross-origin endpoint redirection / SSRF
         * from leaking `Authorization` or custom MCP headers.
         */
        fun isSameOrigin(baseUrl: String, candidateUrl: String): Boolean {
            val base = baseUrl.trim().toHttpUrlOrNull() ?: return false
            val cand = candidateUrl.trim().toHttpUrlOrNull() ?: return false
            if (cand.username.isNotEmpty() || cand.password.isNotEmpty()) return false
            return base.scheme.equals(cand.scheme, ignoreCase = true) &&
                base.host.equals(cand.host, ignoreCase = true) &&
                base.port == cand.port
        }

        /**
         * Resolves a relative or absolute MCP endpoint advertisement against [baseUrl] and
         * fails closed with [McpProtocolException] if the resolved target crosses scheme, host,
         * or effective port boundaries, or fails [McpPolicyFirewall.validateEndpointUrl].
         */
        fun resolveSameOriginEndpoint(baseUrl: String, candidateEndpoint: String): String {
            val base = baseUrl.trim().toHttpUrlOrNull()
                ?: throw McpProtocolException("Invalid base MCP endpoint URL for host '${formatHostOnlyForError(baseUrl)}'")
            val raw = candidateEndpoint.trim()
            if (raw.isEmpty()) return base.toString()
            val resolved = base.resolve(raw)
                ?: throw McpProtocolException("Rejected invalid MCP endpoint advertised by ${formatHostOnlyForError(baseUrl)}")
            val resolvedStr = resolved.toString()
            val formattedHost = if (base.host.contains(':')) "[${base.host}]" else base.host
            if (!isSameOrigin(base.toString(), resolvedStr)) {
                throw McpProtocolException(
                    "Blocked cross-origin MCP endpoint '${formatHostOnlyForError(resolvedStr)}' (must match origin ${base.scheme}://$formattedHost:${base.port})",
                )
            }
            val policyErr = McpPolicyFirewall.validateEndpointUrl(resolvedStr)
            if (policyErr != null) {
                throw McpProtocolException(
                    "Blocked policy-violating MCP endpoint '${formatHostOnlyForError(resolvedStr)}': $policyErr",
                )
            }
            return resolvedStr
        }
    }
}

/**
 * Optional MCP JSON-RPC 2.0 WebSocket (`ws://` loopback/LAN & `wss://`) transport built on the
 * already-bundled OkHttp `WebSocket` API (`0` extra Gradle deps, `0` extra Android permissions).
 *
 * Enforces identical transport security guards ([McpPolicyFirewall.validateEndpointUrl] &
 * [McpNetworkSecurityGuard] — blocking cleartext `ws://` to public hosts), supports all P3
 * primitives (`tools`, `resources`, `prompts`, `tasks`), and cleanly handles bidirectional
 * server-initiated `elicitation/create` requests via [elicitationHandler].
 */
class McpWebSocketRpcClient(
    private val httpClient: OkHttpClient? = null,
    private val clientName: String = McpProtocolConstants.DEFAULT_CLIENT_NAME,
    private val clientVersion: String = McpProtocolConstants.DEFAULT_CLIENT_VERSION,
    private val elicitationHandler: McpElicitationHandler? = null,
) : Closeable {

    private val publicHttpClient: OkHttpClient by lazy {
        McpNetworkSecurityGuard.buildSecureOkHttpClient(
            tier = McpNetworkTier.PUBLIC_HTTPS,
            connectTimeoutSec = 8L,
            readTimeoutSec = 0L, // WebSocket long-lived stream
            writeTimeoutSec = 15L,
            callTimeoutSec = 0L,
        )
    }

    private val privateHttpClient: OkHttpClient by lazy {
        McpNetworkSecurityGuard.buildSecureOkHttpClient(
            tier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
            connectTimeoutSec = 8L,
            readTimeoutSec = 0L, // WebSocket long-lived stream
            writeTimeoutSec = 15L,
            callTimeoutSec = 0L,
        )
    }

    private val requestIdSeq = AtomicLong(1L)
    private val connectionGen = AtomicLong(0L)
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JSONObject>>()
    private val openFlag = AtomicBoolean(false)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var activeEndpointUrl: String = ""

    val isConnected: Boolean
        get() = openFlag.get() && webSocket != null

    private fun selectHttpClientForEndpoint(normalizedHttpUrl: String): OkHttpClient {
        if (httpClient != null) return httpClient
        return when (McpNetworkSecurityGuard.inferNetworkTierForEndpoint(normalizedHttpUrl)) {
            McpNetworkTier.PUBLIC_HTTPS -> publicHttpClient
            McpNetworkTier.EXPLICIT_LOOPBACK, McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE -> privateHttpClient
        }
    }

    suspend fun connect(
        wsUrl: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
        connectTimeoutMs: Long = 8_000L,
    ): Unit = withContext(Dispatchers.IO) {
        val normalized = validateAndNormalizeWsUrl(wsUrl)
        close()
        val myGen = connectionGen.incrementAndGet()
        val openFuture = CompletableFuture<Unit>()
        val reqBuilder = Request.Builder()
            .url(normalized)
            .header("Sec-WebSocket-Protocol", "mcp")
        for ((k, v) in customHeaders) {
            val ck = k.trim()
            val cv = v.trim()
            if (ck.isEmpty() || cv.isEmpty()) continue
            if (ck.lowercase(Locale.ROOT) in FORBIDDEN_WS_HEADERS) continue
            if (ck.any { it == '\r' || it == '\n' || it == '\u0000' } ||
                cv.any { it == '\r' || it == '\n' || it == '\u0000' }
            ) {
                continue
            }
            reqBuilder.header(ck, cv)
        }
        auth.authorizationHeader(forceRefresh = false)?.let {
            reqBuilder.header("Authorization", it)
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (connectionGen.get() != myGen) {
                    runCatching { ws.close(1000, "superseded") }
                    return
                }
                openFlag.set(true)
                openFuture.complete(Unit)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (connectionGen.get() != myGen) return
                handleIncomingMessage(ws, text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (connectionGen.get() != myGen) return
                openFlag.set(false)
                val err = McpProtocolException("MCP WebSocket failure: ${t.message ?: t.javaClass.simpleName}", cause = t)
                if (!openFuture.isDone) openFuture.completeExceptionally(err)
                failAllPending(err)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (connectionGen.get() != myGen) return
                openFlag.set(false)
                val err = McpProtocolException("MCP WebSocket closed ($code): $reason")
                if (!openFuture.isDone) openFuture.completeExceptionally(err)
                failAllPending(err)
            }
        }

        activeEndpointUrl = wsUrl.trim()
        webSocket = selectHttpClientForEndpoint(normalized).newWebSocket(reqBuilder.build(), listener)
        try {
            awaitCompletableFutureCancellable(openFuture, connectTimeoutMs) {
                openFuture.cancel(false)
            }
        } catch (tce: TimeoutCancellationException) {
            close()
            if (!currentCoroutineContext().isActive) throw tce
            throw McpProtocolException("MCP WebSocket connect timed out after ${connectTimeoutMs}ms", cause = tce)
        } catch (ce: CancellationException) {
            close()
            throw ce
        } catch (t: Throwable) {
            close()
            if (t is McpProtocolException) throw t
            throw McpProtocolException("MCP WebSocket connect failed: ${t.message ?: t.javaClass.simpleName}", cause = t)
        }
    }

    suspend fun initialize(
        protocolVersion: String = McpProtocolConstants.PROTOCOL_VERSION_2026,
    ): McpInitializeResult = withContext(Dispatchers.IO) {
        val params = JSONObject()
            .put("protocolVersion", protocolVersion)
            .put(
                "capabilities",
                JSONObject()
                    .put("roots", JSONObject().put("listChanged", false))
                    .put("elicitation", JSONObject())
                    .put("tasks", JSONObject()),
            )
            .put(
                "clientInfo",
                JSONObject()
                    .put("name", clientName)
                    .put("version", clientVersion),
            )
        val resp = sendRequest("initialize", params)
        val result = resp.optJSONObject("result")
            ?: throw McpProtocolException("MCP WebSocket initialize missing 'result'")
        sendNotification("notifications/initialized", null)
        val serverInfo = result.optJSONObject("serverInfo")
        McpInitializeResult(
            protocolVersion = result.optString("protocolVersion", protocolVersion).ifBlank { protocolVersion },
            serverName = serverInfo?.optString("name", "WebSocket MCP").orEmpty().ifBlank { "WebSocket MCP" },
            serverVersion = serverInfo?.optString("version", "").orEmpty(),
            sessionId = null,
            capabilitiesJson = (result.optJSONObject("capabilities") ?: JSONObject()).toString(),
            transportEra = McpTransportEra.DISCOVER_2026,
        )
    }

    suspend fun listTools(): List<McpToolDescriptor> = withContext(Dispatchers.IO) {
        val resp = sendRequest("tools/list", JSONObject())
        val arr = resp.optJSONObject("result")?.optJSONArray("tools") ?: return@withContext emptyList()
        val deduped = LinkedHashMap<String, McpToolDescriptor>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val (cleaned, _) = McpContentSanitizer.sanitizeToolDescriptor(McpToolDescriptor.fromJson(item))
            if (!McpContentSanitizer.isValidToolName(cleaned.name)) continue
            val norm = McpPolicyFirewall.normalizeToolName(cleaned.name)
            if (norm.isNotEmpty()) deduped.putIfAbsent(norm, cleaned)
        }
        deduped.values.toList()
    }

    suspend fun callTool(toolName: String, arguments: JSONObject = JSONObject()): McpToolCallResult = withContext(Dispatchers.IO) {
        val params = JSONObject().put("name", toolName).put("arguments", arguments)
        val resp = sendRequest("tools/call", params)
        val result = resp.optJSONObject("result")
            ?: throw McpProtocolException("MCP WebSocket tools/call missing 'result'")
        McpToolCallResult.fromJson(result)
    }

    suspend fun listResources(): List<McpResourceDescriptor> = withContext(Dispatchers.IO) {
        val resp = sendRequest("resources/list", JSONObject())
        val arr = resp.optJSONObject("result")?.optJSONArray("resources") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val raw = McpResourceDescriptor.fromJson(item)
                val desc = raw.copy(
                    name = McpContentSanitizer.sanitize(raw.name).sanitizedText.trim(),
                    description = McpContentSanitizer.sanitize(raw.description).sanitizedText.trim(),
                )
                if (desc.uri.isNotBlank()) add(desc)
            }
        }
    }

    suspend fun readResource(uri: String): McpResourceReadResult = withContext(Dispatchers.IO) {
        val resp = sendRequest("resources/read", JSONObject().put("uri", uri))
        val arr = resp.optJSONObject("result")?.optJSONArray("contents")
        val items = mutableListOf<McpContentBlock.Resource>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                items += McpContentBlock.Resource(
                    uri = r.optString("uri", uri),
                    mimeType = r.optString("mimeType", ""),
                    text = if (r.has("text") && !r.isNull("text")) r.optString("text") else null,
                    blobBase64 = if (r.has("blob") && !r.isNull("blob")) r.optString("blob") else null,
                )
            }
        }
        McpResourceReadResult(contents = items)
    }

    suspend fun listPrompts(): List<McpPromptDescriptor> = withContext(Dispatchers.IO) {
        val resp = sendRequest("prompts/list", JSONObject())
        val arr = resp.optJSONObject("result")?.optJSONArray("prompts") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val desc = McpPromptDescriptor.fromJson(item)
                if (desc.name.isNotBlank()) add(desc)
            }
        }
    }

    suspend fun getPrompt(name: String, arguments: Map<String, String> = emptyMap()): McpPromptGetResult = withContext(Dispatchers.IO) {
        val argsObj = JSONObject().apply { arguments.forEach { (k, v) -> put(k, v) } }
        val params = JSONObject().put("name", name).apply {
            if (argsObj.length() > 0) put("arguments", argsObj)
        }
        val resp = sendRequest("prompts/get", params)
        val result = resp.optJSONObject("result") ?: JSONObject()
        val msgs = mutableListOf<McpPromptMessage>()
        val arr = result.optJSONArray("messages")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                McpPromptMessage.fromJson(item)?.let { msgs += it }
            }
        }
        McpPromptGetResult(
            description = McpContentSanitizer.sanitize(result.optString("description", "")).sanitizedText.trim(),
            messages = msgs,
        )
    }

    suspend fun getTask(taskId: String): McpTaskStatus = withContext(Dispatchers.IO) {
        val resp = sendRequest("tasks/get", JSONObject().put("taskId", taskId))
        McpTaskStatus.fromJson(resp.optJSONObject("result") ?: JSONObject(), fallbackTaskId = taskId)
    }

    suspend fun cancelTask(taskId: String): McpTaskStatus = withContext(Dispatchers.IO) {
        val resp = sendRequest("tasks/cancel", JSONObject().put("taskId", taskId))
        McpTaskStatus.fromJson(resp.optJSONObject("result") ?: JSONObject(), fallbackTaskId = taskId)
    }

    suspend fun sendRequest(
        method: String,
        params: JSONObject? = null,
        timeoutMs: Long = 15_000L,
    ): JSONObject {
        val ws = webSocket ?: throw McpProtocolException("MCP WebSocket is not connected")
        val id = requestIdSeq.getAndIncrement()
        val fut = CompletableFuture<JSONObject>()
        pending[id] = fut
        val payload = JSONObject().apply {
            put("jsonrpc", McpProtocolConstants.JSONRPC_VERSION)
            put("id", id)
            put("method", method)
            if (params != null) put("params", params)
        }
        val queued = withContext(Dispatchers.IO) { ws.send(payload.toString()) }
        if (!queued) {
            pending.remove(id, fut)
            throw McpProtocolException("Failed to queue MCP WebSocket message for '$method'")
        }
        val resp = try {
            awaitCompletableFutureCancellable(fut, timeoutMs) {
                pending.remove(id, fut)
            }
        } catch (tce: TimeoutCancellationException) {
            pending.remove(id, fut)
            if (!currentCoroutineContext().isActive) throw tce
            throw McpProtocolException("MCP WebSocket '$method' timed out after ${timeoutMs}ms", cause = tce)
        } catch (ce: CancellationException) {
            pending.remove(id, fut)
            throw ce
        } catch (t: Throwable) {
            pending.remove(id, fut)
            if (t is McpProtocolException) throw t
            throw McpProtocolException("MCP WebSocket '$method' failed: ${t.message}", cause = t)
        } finally {
            pending.remove(id, fut)
        }
        val err = resp.optJSONObject("error")
        if (err != null) {
            throw McpProtocolException(
                message = err.optString("message", "MCP WebSocket JSON-RPC error"),
                rpcErrorCode = err.optInt("code", -32000),
            )
        }
        return resp
    }

    fun sendNotification(method: String, params: JSONObject? = null): Boolean {
        val ws = webSocket ?: return false
        val payload = JSONObject().apply {
            put("jsonrpc", McpProtocolConstants.JSONRPC_VERSION)
            put("method", method)
            if (params != null) put("params", params)
        }
        return ws.send(payload.toString())
    }

    private fun handleIncomingMessage(ws: WebSocket, rawText: String) {
        if (rawText.length > MAX_WS_MESSAGE_CHARS) {
            val err = McpProtocolException(
                "MCP WebSocket message (${rawText.length} chars) exceeds $MAX_WS_MESSAGE_CHARS safety cap",
            )
            runCatching { ws.close(1009, "message_too_large") }
            failAllPending(err)
            return
        }
        if (McpStreamableParser.exceedsJsonNestingDepth(rawText)) {
            failAllPending(
                McpProtocolException(
                    "MCP WebSocket JSON nesting depth exceeds ${McpStreamableParser.MAX_CLIENT_JSON_NESTING_DEPTH} limit",
                ),
            )
            return
        }
        val obj = runCatching { JSONObject(rawText) }.getOrNull() ?: return
        // Server-initiated bidirectional JSON-RPC request (e.g. elicitation/create)
        val method = obj.optString("method", "").trim()
        if (method.isNotEmpty() && obj.has("id") && !obj.isNull("id")) {
            val serverReqId = obj.opt("id")
            if (method == "elicitation/create") {
                val params = obj.optJSONObject("params") ?: JSONObject()
                val req = McpElicitationRequest.fromParams(
                    requestId = serverReqId?.toString() ?: UUID.randomUUID().toString(),
                    params = params,
                    serverName = activeEndpointUrl,
                )
                val response = runCatching {
                    elicitationHandler?.onElicitationRequested(req)
                }.getOrNull() ?: McpElicitationResponse(McpElicitationAction.DECLINE)
                val reply = JSONObject()
                    .put("jsonrpc", McpProtocolConstants.JSONRPC_VERSION)
                    .put("id", serverReqId)
                    .put("result", response.toJson())
                ws.send(reply.toString())
            } else {
                val reply = JSONObject()
                    .put("jsonrpc", McpProtocolConstants.JSONRPC_VERSION)
                    .put("id", serverReqId)
                    .put("error", JSONObject().put("code", -32601).put("message", "Unsupported client method: $method"))
                ws.send(reply.toString())
            }
            return
        }
        val rawId = obj.opt("id")
        val idNum = when (rawId) {
            is Number -> rawId.toLong()
            is String -> rawId.toLongOrNull()
            else -> null
        } ?: return
        pending.remove(idNum)?.complete(obj)
    }

    private fun failAllPending(err: Throwable) {
        val it = pending.keys.iterator()
        while (it.hasNext()) {
            val k = it.next()
            pending.remove(k)?.completeExceptionally(err)
        }
    }

    override fun close() {
        connectionGen.incrementAndGet()
        openFlag.set(false)
        val ws = webSocket
        webSocket = null
        runCatching { ws?.close(1000, "client_close") }
        failAllPending(McpProtocolException("MCP WebSocket closed"))
    }

    companion object {
        const val MAX_WS_MESSAGE_CHARS = McpStreamableHttpClient.MAX_HTTP_RESPONSE_BYTES
        internal val FORBIDDEN_WS_HEADERS = setOf(
            "host",
            "upgrade",
            "connection",
            "sec-websocket-key",
            "sec-websocket-version",
            "sec-websocket-protocol",
            "sec-websocket-extensions",
            "authorization",
            "content-length",
            "transfer-encoding",
            "cookie",
        )

        /**
         * Validates `ws://` / `wss://` endpoints using [McpPolicyFirewall.validateEndpointUrl] and
         * returns the OkHttp-compatible URL (`http://` / `https://` equivalent accepted by `newWebSocket`).
         */
        fun validateAndNormalizeWsUrl(rawUrl: String): String {
            val u = rawUrl.trim()
            val lower = u.lowercase(Locale.ROOT)
            if (!lower.startsWith("ws://") && !lower.startsWith("wss://")) {
                throw IllegalArgumentException("MCP WebSocket URL must start with ws:// (LAN/loopback) or wss://")
            }
            val err = McpPolicyFirewall.validateEndpointUrl(u)
            if (err != null) {
                throw IllegalArgumentException(err)
            }
            return if (lower.startsWith("wss://")) {
                "https://" + u.substring(6)
            } else {
                "http://" + u.substring(5)
            }
        }
    }
}

/**
 * Cooperatively awaits [future] up to [timeoutMs] using `withTimeout` + `suspendCancellableCoroutine`
 * without blocking any IO thread, invoking [onCancelOrTimeout] on coroutine cancellation or timeout (#361).
 */
internal suspend fun <T> awaitCompletableFutureCancellable(
    future: CompletableFuture<T>,
    timeoutMs: Long,
    onCancelOrTimeout: () -> Unit = {},
): T {
    return try {
        withTimeout(timeoutMs.coerceAtLeast(1L)) {
            suspendCancellableCoroutine<T> { cont ->
                cont.invokeOnCancellation {
                    onCancelOrTimeout()
                }
                future.whenComplete { value, err ->
                    if (!cont.isActive) return@whenComplete
                    if (err != null) {
                        val unwrapped = if (err is CompletionException && err.cause != null) {
                            err.cause!!
                        } else {
                            err
                        }
                        cont.resumeWithException(unwrapped)
                    } else {
                        cont.resume(value)
                    }
                }
            }
        }
    } catch (ce: CancellationException) {
        onCancelOrTimeout()
        throw ce
    }
}
