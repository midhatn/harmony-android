// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import androidx.compose.runtime.Immutable
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.video.VideoTimelineFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

enum class EndpointMode(val label: String) {
    LOCAL_NPU("Local NPU"),
    CUSTOM_URL("Custom HTTPS"),
    DEMO_REPLAY("Preview Demo");

    companion object {
        fun fromName(raw: String): EndpointMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: LOCAL_NPU
    }
}

/**
 * Generalized OpenAI endpoint configuration enabling:
 *  - `LOCAL_NPU`: zero-overhead loopback `http://127.0.0.1:<port>` (`:engine` Hexagon / ARM64)
 *  - `CUSTOM_URL`: user-supplied HTTPS OpenAI-compatible server (BYO-Endpoint)
 *  - `DEMO_REPLAY`: 0-download interactive preview exercising streaming, `<think>`, Vision,
 *    Tool Calls, and mandatory Play Generative AI Flagging on any device (incl. Play Pixel tests)
 */
data class EndpointConfig(
    val mode: EndpointMode = EndpointMode.LOCAL_NPU,
    val localPort: Int = 8080,
    val customBaseUrl: String = "",
    val apiKey: String = "",
) {
    val normalizedRootUrl: String
        get() = when (mode) {
            EndpointMode.LOCAL_NPU -> "http://127.0.0.1:$localPort"
            EndpointMode.CUSTOM_URL -> customBaseUrl.trim().trimEnd('/').removeSuffix("/v1")
            EndpointMode.DEMO_REPLAY -> "demo://harmony-preview"
        }

    val chatCompletionsUrl: String
        get() = when (mode) {
            EndpointMode.LOCAL_NPU -> "http://127.0.0.1:$localPort/v1/chat/completions"
            EndpointMode.CUSTOM_URL -> {
                val base = customBaseUrl.trim().trimEnd('/')
                if (base.endsWith("/v1")) "$base/chat/completions" else "$base/v1/chat/completions"
            }
            EndpointMode.DEMO_REPLAY -> "demo://harmony-preview/v1/chat/completions"
        }

    companion object {
        fun validateCustomUrl(url: String): String? {
            val u = url.trim()
            if (u.isBlank()) return "Enter an HTTPS OpenAI-compatible base URL (e.g., https://api.example.com/v1)."
            val parsed = u.toHttpUrlOrNull()
                ?: return "Invalid endpoint URL format. Enter a valid HTTPS URL (e.g., https://api.example.com/v1)."
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
                return "Custom endpoint URL must not include embedded credentials (userinfo)."
            }
            if (parsed.scheme == "https") {
                return null
            }
            if (parsed.scheme == "http") {
                val host = parsed.host.lowercase(Locale.ROOT)
                if (host == "127.0.0.1" || host == "localhost") {
                    return null
                }
            }
            return "Custom endpoints must use HTTPS (cleartext HTTP is restricted to 127.0.0.1 / localhost)."
        }
    }
}

@Immutable
data class ToolCallRecord(
    val index: Int,
    val id: String = "",
    val name: String = "",
    val arguments: String = "",
)

@Immutable
data class MediaAttachment(
    val kind: Kind,
    val label: String,
    val dataUris: List<String>, // 1 URI for IMAGE, up to 16 adaptive frame URIs for VIDEO
    val fps: Double = 1.0,
    val frameTimestampsMs: List<Long> = emptyList(),
    val durationMs: Long = 0L,
    val audioTranscript: String? = null,
    val sourceUri: String = "",
) {
    enum class Kind { IMAGE, VIDEO }
}

data class WireChatMessage(
    val role: String,
    val content: String,
    val attachments: List<MediaAttachment> = emptyList(),
)

sealed interface ChatStreamEvent {
    data class ReasoningDelta(val text: String) : ChatStreamEvent
    data class ContentDelta(val text: String) : ChatStreamEvent
    data class ToolCallDelta(
        val index: Int,
        val id: String?,
        val name: String?,
        val argumentsDelta: String?,
    ) : ChatStreamEvent
    data class TelemetryUpdate(val telemetry: EngineTelemetry) : ChatStreamEvent
    data class UsageUpdate(val promptTokens: Int, val completionTokens: Int, val totalTokens: Int) : ChatStreamEvent
    data object Done : ChatStreamEvent
    data class Error(
        val message: String,
        val httpCode: Int = 0,
        val dispatched: Boolean = true,
        val engineEpoch: Long = 0L,
        val safeResourceWaiting: Boolean = false,
        val interrupted: Boolean = false,
    ) : ChatStreamEvent
}

/**
 * Deterministic HTTP dispatch classification backed by native `X-Harmony-Dispatch: not-dispatched`
 * and `X-Harmony-Engine-Epoch` headers. Only explicit `503` + `not-dispatched` is safe to treat as
 * resource-waiting; mid-stream disconnects and all other errors assume `dispatched == true` and
 * must NEVER be blind-replayed.
 */
data class HttpErrorDispatchClassification(
    val httpCode: Int,
    val dispatched: Boolean,
    val engineEpoch: Long,
    val errorCode: String,
    val safeResourceWaiting: Boolean,
)

data class PrewarmResult(
    val httpCode: Int,
    val status: String,
    val reason: String = "",
    val warmedTokens: Int = 0,
    val targetTokens: Int = 0,
    val matchedTokens: Int = 0,
    val diskBytesWritten: Long = 0L,
    val silentSkip: Boolean = false,
    val cancelled: Boolean = false,
    val dispatched: Boolean = true,
    val engineEpoch: Long = 0L,
) {
    val isSuccess: Boolean
        get() = httpCode == 200 && (status == "ok" || status == "already_cached")

    val isSilentNonError: Boolean
        get() = httpCode == 200 || httpCode == 202 || silentSkip || cancelled
}

data class ElasticShrinkResult(
    val ok: Boolean = false,
    val action: String = "shrink",
    val shrunk: Boolean = false,
    val bytesReclaimed: Long = 0L,
    val elapsedMs: Double = 0.0,
    val kvAeadShredded: Boolean = false,
    val kvAeadShredNs: Long = 0L,
    val kvAeadShredEvents: Long = 0L,
    val urgentReclaim: Boolean = false,
)

/**
 * Generalized OpenAI HTTP/SSE client speaking to Harmony `:engine` (`LOCAL_NPU`),
 * user-supplied HTTPS OpenAI servers (`CUSTOM_URL`), or zero-download interactive
 * preview replay (`DEMO_REPLAY`).
 */
class HarmonyApiClient {

    private val shortClient: OkHttpClient by lazy {
        sharedBaseOkHttpClient.newBuilder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val prewarmClient: OkHttpClient by lazy {
        sharedBaseOkHttpClient.newBuilder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    internal val streamClient: OkHttpClient by lazy {
        sharedBaseOkHttpClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            // Bounded read deadline aligned with Engine E-3 periodic SSE `: keepalive\n\n` (5 s):
            // keepalives reset the read timer across long prefill/decode while wedged sockets fail cleanly (#308).
            .readTimeout(DEFAULT_LOCAL_STREAM_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    internal val remoteStreamClient: OkHttpClient by lazy {
        sharedBaseOkHttpClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_REMOTE_STREAM_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private fun resolveStreamClient(
        endpointMode: EndpointMode,
        readTimeoutMsOverride: Long?,
    ): OkHttpClient {
        if (readTimeoutMsOverride != null && readTimeoutMsOverride > 0L) {
            return streamClient.newBuilder()
                .readTimeout(readTimeoutMsOverride, TimeUnit.MILLISECONDS)
                .build()
        }
        return if (endpointMode == EndpointMode.CUSTOM_URL) remoteStreamClient else streamClient
    }

    private suspend inline fun <T> executeShortCancellable(
        req: Request,
        crossinline block: (Response) -> T,
    ): T = coroutineScope {
        val call = shortClient.newCall(req)
        val completed = AtomicBoolean(false)
        val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!completed.get()) {
                    call.cancel()
                }
            }
        }
        try {
            call.execute().use { resp ->
                val result = block(resp)
                completed.set(true)
                result
            }
        } finally {
            cancelWatcher.cancel()
        }
    }

    suspend fun fetchHealth(port: Int, apiKey: String = ""): EngineTelemetry? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/v1/health")
                .applyAuth(apiKey)
                .get()
                .build()
            executeShortCancellable(req) { resp ->
                if (!resp.isSuccessful) return@executeShortCancellable null
                val body = readBoundedBodyString(resp, MAX_CONTROL_BODY_BYTES, failOnTruncation = true)
                    ?: return@executeShortCancellable null
                EngineTelemetry.fromJson(body, fallbackPort = port)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun fetchStats(port: Int, apiKey: String = ""): EngineTelemetry? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/api/stats")
                .applyAuth(apiKey)
                .get()
                .build()
            executeShortCancellable(req) { resp ->
                if (!resp.isSuccessful) return@executeShortCancellable null
                val body = readBoundedBodyString(resp, MAX_CONTROL_BODY_BYTES, failOnTruncation = true)
                    ?: return@executeShortCancellable null
                EngineTelemetry.fromJson(body, fallbackPort = port)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun abortGeneration(port: Int, apiKey: String = ""): Boolean = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/api/abort")
                .applyAuth(apiKey)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeShortCancellable(req) { it.isSuccessful }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Triggers native `:engine` `POST /api/trim` (`moderate` | `ui_hidden` | `critical`) to flush
     * reclaimable prefix/visual/engram caches immediately on Android memory pressure, and optionally
     * triggers PR `#320` hardware `0 ms` AES-256-GCM AEAD crypto-shredding (`shred_aead` + `reason`).
     */
    suspend fun trimEngineMemory(
        port: Int,
        apiKey: String = "",
        level: String = "moderate",
        baseUrlOverride: String? = null,
        shredAead: Boolean = false,
        reason: String = "",
    ): ElasticShrinkResult = withContext(Dispatchers.IO) {
        val safeLevel = when (level.lowercase(Locale.ROOT)) {
            "critical", "ui_hidden", "moderate" -> level.lowercase(Locale.ROOT)
            else -> "moderate"
        }
        val root = baseUrlOverride?.trimEnd('/') ?: "http://127.0.0.1:$port"
        val body = buildTrimRequestJson(level = safeLevel, shredAead = shredAead, reason = reason)
        try {
            val req = Request.Builder()
                .url("$root/api/trim")
                .applyAuth(apiKey)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeShortCancellable(req) { resp ->
                if (!resp.isSuccessful) return@executeShortCancellable ElasticShrinkResult(ok = false, action = "trim:$safeLevel")
                val bodyStr = readBoundedBodyString(resp, MAX_CONTROL_BODY_BYTES, failOnTruncation = true)
                    ?: return@executeShortCancellable ElasticShrinkResult(ok = false, action = "trim:$safeLevel")
                parseElasticShrinkJson(bodyStr, fallbackAction = "trim:$safeLevel")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ElasticShrinkResult(ok = false, action = "trim:$safeLevel")
        }
    }

    /**
     * Synchronous loopback `POST /api/trim` variant for non-coroutine teardown paths (such as
     * `ViewModel.onCleared()` daemon cleanup thread when `viewModelScope` is already cancelled).
     */
    fun trimEngineMemoryBlocking(
        port: Int,
        apiKey: String = "",
        level: String = "critical",
        baseUrlOverride: String? = null,
        shredAead: Boolean = false,
        reason: String = "",
    ): ElasticShrinkResult {
        val safeLevel = when (level.lowercase(Locale.ROOT)) {
            "critical", "ui_hidden", "moderate" -> level.lowercase(Locale.ROOT)
            else -> "moderate"
        }
        val root = baseUrlOverride?.trimEnd('/') ?: "http://127.0.0.1:$port"
        val body = buildTrimRequestJson(level = safeLevel, shredAead = shredAead, reason = reason)
        return try {
            val req = Request.Builder()
                .url("$root/api/trim")
                .applyAuth(apiKey)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            shortClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return ElasticShrinkResult(ok = false, action = "trim:$safeLevel")
                val bodyStr = readBoundedBodyString(resp, MAX_CONTROL_BODY_BYTES, failOnTruncation = true)
                    ?: return ElasticShrinkResult(ok = false, action = "trim:$safeLevel")
                parseElasticShrinkJson(bodyStr, fallbackAction = "trim:$safeLevel")
            }
        } catch (_: Throwable) {
            ElasticShrinkResult(ok = false, action = "trim:$safeLevel")
        }
    }

    /**
     * Triggers native `:engine` `POST /v1/harmony/shrink` (`q4_engine_elastic_shrink()`) to
     * reclaim elastic expert-cache growth chunks / KV spill / visual cache cleanly before Vision/Voice
     * or under Android LMKD pressure.
     */
    suspend fun shrinkEngineElastic(
        port: Int,
        apiKey: String = "",
        baseUrlOverride: String? = null,
    ): ElasticShrinkResult = withContext(Dispatchers.IO) {
        val root = baseUrlOverride?.trimEnd('/') ?: "http://127.0.0.1:$port"
        try {
            val req = Request.Builder()
                .url("$root/v1/harmony/shrink")
                .applyAuth(apiKey)
                .post("""{"action":"shrink"}""".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeShortCancellable(req) { resp ->
                if (!resp.isSuccessful) return@executeShortCancellable ElasticShrinkResult(ok = false, action = "shrink")
                val bodyStr = readBoundedBodyString(resp, MAX_CONTROL_BODY_BYTES, failOnTruncation = true)
                    ?: return@executeShortCancellable ElasticShrinkResult(ok = false, action = "shrink")
                parseElasticShrinkJson(bodyStr, fallbackAction = "shrink")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ElasticShrinkResult(ok = false, action = "shrink")
        }
    }

    /**
     * Triggers native `:engine` `POST /v1/harmony/reclaim` (`q4_engine_elastic_reclaim()`) to
     * restore elastic buffers ONLY when permitted by `ElasticRegrowChurnGuard`.
     */
    suspend fun reclaimEngineElastic(
        port: Int,
        apiKey: String = "",
        baseUrlOverride: String? = null,
    ): ElasticShrinkResult = withContext(Dispatchers.IO) {
        val root = baseUrlOverride?.trimEnd('/') ?: "http://127.0.0.1:$port"
        try {
            val req = Request.Builder()
                .url("$root/v1/harmony/reclaim")
                .applyAuth(apiKey)
                .post("""{"action":"reclaim"}""".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeShortCancellable(req) { resp ->
                if (!resp.isSuccessful) return@executeShortCancellable ElasticShrinkResult(ok = false, action = "reclaim")
                val bodyStr = readBoundedBodyString(resp, MAX_CONTROL_BODY_BYTES, failOnTruncation = true)
                    ?: return@executeShortCancellable ElasticShrinkResult(ok = false, action = "reclaim")
                parseElasticShrinkJson(bodyStr, fallbackAction = "reclaim")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ElasticShrinkResult(ok = false, action = "reclaim")
        }
    }

    /**
     * Wave-15B RAM-only typing pre-warm (`POST /api/prewarm`, `0 B` flash wear).
     * Strictly cancellable: cancelling the coroutine immediately aborts the underlying OkHttp call.
     * HTTP `202` (busy / thermal / low_memory / cancelled) and transport cancellations return silently
     * with `isSilentNonError == true` so the UI never displays an error toast.
     */
    suspend fun sendPrewarm(
        port: Int,
        apiKey: String = "",
        messages: List<WireChatMessage>,
        draftText: String,
        reasoningEffort: String,
        priority: String = "typing",
        baseUrlOverride: String? = null,
    ): PrewarmResult = withContext(Dispatchers.IO) {
        val payload = buildPrewarmRequestJson(
            messages = messages,
            draftText = draftText,
            reasoningEffort = reasoningEffort,
            priority = priority,
        )
        val root = baseUrlOverride?.trimEnd('/') ?: "http://127.0.0.1:$port"
        val req = Request.Builder()
            .url("$root/api/prewarm")
            .applyAuth(apiKey)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        suspendCancellableCoroutine { cont ->
            val call = prewarmClient.newCall(req)
            cont.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!cont.isActive) return
                        val wasCancelled = call.isCanceled()
                        cont.resume(
                            PrewarmResult(
                                httpCode = 0,
                                status = if (wasCancelled) "cancelled" else "unavailable",
                                reason = if (wasCancelled) "client_cancelled" else (e.message ?: "io_error"),
                                silentSkip = true,
                                cancelled = wasCancelled,
                            ),
                        )
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val parsed = response.use { resp ->
                            val rawBody = runCatching {
                                readBoundedBodyString(resp, MAX_CONTROL_BODY_BYTES, failOnTruncation = true)
                            }.getOrNull()
                            parsePrewarmResponse(
                                httpCode = resp.code,
                                rawBody = rawBody,
                                dispatchHeader = resp.header(HEADER_HARMONY_DISPATCH),
                                engineEpochHeader = resp.header(HEADER_HARMONY_ENGINE_EPOCH),
                            )
                        }
                        if (cont.isActive) {
                            cont.resume(parsed)
                        }
                    }
                },
            )
        }
    }

    fun streamChatCompletion(
        endpoint: EndpointConfig,
        model: String,
        messages: List<WireChatMessage>,
        reasoningEffort: String,
        maxTokens: Int = 2048,
        temperature: Double = 0.7,
        thinkingBudget: Int? = null,
        visionMaxTokens: Int? = null,
        includeLogprobs: Boolean = false,
        topLogprobs: Int = 3,
        draftAdaptive: Boolean = false,
        draftTree: Boolean = HarmonyPreferences.DEFAULT_DRAFT_TREE,
        priorityHeader: String? = null,
        toolsJson: JSONArray? = null,
        stopSequences: List<String> = emptyList(),
        v8ReflexFastpath: Boolean? = null,
        v8AutoEffort: Boolean? = null,
        v8NoiseGate: Boolean? = null,
        v8UseNotes: Boolean? = null,
        readTimeoutMsOverride: Long? = null,
    ): Flow<ChatStreamEvent> {
        if (endpoint.mode == EndpointMode.DEMO_REPLAY) {
            return streamDemoPreview(messages = messages, reasoningEffort = reasoningEffort)
        }
        return flow {
            if (endpoint.mode == EndpointMode.CUSTOM_URL) {
                val err = EndpointConfig.validateCustomUrl(endpoint.customBaseUrl)
                if (err != null) {
                    emit(ChatStreamEvent.Error(err))
                    return@flow
                }
            }
            val payload = buildChatRequestJson(
                model = model,
                messages = messages,
                reasoningEffort = reasoningEffort,
                maxTokens = maxTokens,
                temperature = temperature,
                thinkingBudget = thinkingBudget,
                visionMaxTokens = visionMaxTokens,
                includeLogprobs = includeLogprobs,
                topLogprobs = topLogprobs,
                draftAdaptive = draftAdaptive,
                draftTree = draftTree,
                includeHarmonyExtensions = endpoint.mode == EndpointMode.LOCAL_NPU,
                toolsJson = toolsJson,
                stopSequences = stopSequences,
            )
            val reqBuilder = Request.Builder()
                .url(endpoint.chatCompletionsUrl)
                .header("Accept", "text/event-stream")
                .applyAuth(endpoint.apiKey)
            if (!priorityHeader.isNullOrBlank()) {
                reqBuilder.header(HEADER_HARMONY_PRIORITY, priorityHeader.trim())
            }
            if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                v8ReflexFastpath?.let { reqBuilder.header(HEADER_HARMONY_V8_REFLEX, if (it) "1" else "0") }
                v8AutoEffort?.let { reqBuilder.header(HEADER_HARMONY_AUTO_EFFORT, if (it) "1" else "0") }
                v8NoiseGate?.let { reqBuilder.header(HEADER_HARMONY_NOISE_GATE, if (it) "1" else "0") }
                v8UseNotes?.let { reqBuilder.header(HEADER_HARMONY_USE_NOTES, if (it) "1" else "0") }
            }
            val req = reqBuilder
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val activeStreamClient = resolveStreamClient(endpoint.mode, readTimeoutMsOverride)
            val call = activeStreamClient.newCall(req)
            val isLocalNpu = endpoint.mode == EndpointMode.LOCAL_NPU
            val estimatedPromptTokens = if (isLocalNpu) estimateLocalPromptTokens(messages) else 0
            executeStreamingCall(
                call = call,
                port = endpoint.localPort,
                isLocalNpu = isLocalNpu,
                estimatedPromptTokens = estimatedPromptTokens,
            )
        }.flowOn(Dispatchers.IO)
    }

    private suspend fun FlowCollector<ChatStreamEvent>.executeStreamingCall(
        call: Call,
        port: Int,
        isLocalNpu: Boolean,
        estimatedPromptTokens: Int,
    ) {
        var sawAnyStreamEvent = false
        var ndGuardTurnRecorded = false
        if (isLocalNpu && estimatedPromptTokens >= NdGuardNpuLease.DEFAULT_LONG_PROMPT_TOKEN_THRESHOLD) {
            NdGuardNpuLease.shared.recordInferenceTurn(estimatedPromptTokens)
            ndGuardTurnRecorded = true
        }
        try {
            // UNDISPATCHED awaitCancellation() watcher fires call.cancel() IMMEDIATELY when
            // the collector cancels while blocked inside call.execute() or body.source().read(),
            // eliminating the default invokeOnCompletion(onCancelling=false) deadlock (#308).
            coroutineScope {
                val callCompleted = AtomicBoolean(false)
                val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!callCompleted.get()) {
                            call.cancel()
                        }
                    }
                }
                try {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val errBody = readBoundedBodyString(resp, MAX_ERROR_BODY_BYTES).orEmpty().take(300)
                            val cls = classifyHttpErrorResponse(
                                httpCode = resp.code,
                                dispatchHeader = resp.header(HEADER_HARMONY_DISPATCH),
                                engineEpochHeader = resp.header(HEADER_HARMONY_ENGINE_EPOCH),
                                rawBody = errBody,
                            )
                            currentCoroutineContext().ensureActive()
                            emit(
                                ChatStreamEvent.Error(
                                    message = "HTTP ${resp.code}: ${errBody.ifBlank { resp.message }}",
                                    httpCode = cls.httpCode,
                                    dispatched = cls.dispatched,
                                    engineEpoch = cls.engineEpoch,
                                    safeResourceWaiting = cls.safeResourceWaiting,
                                    interrupted = false,
                                ),
                            )
                            callCompleted.set(true)
                            return@use
                        }
                        val body = resp.body ?: run {
                            currentCoroutineContext().ensureActive()
                            emit(ChatStreamEvent.Error("Empty response stream"))
                            callCompleted.set(true)
                            return@use
                        }
                        // Zero-lock bulk Okio BufferedSource SSE reader ([P0-4] / [D2-6]): avoids
                        // InputStreamReader + BufferedReader double buffering & per-char synchronized read().
                        readSseStream(
                        source = body.source(),
                            port = port,
                            onEventObserved = { sawAnyStreamEvent = true },
                            emitEvent = { ev ->
                                if (isLocalNpu && !ndGuardTurnRecorded && ev is ChatStreamEvent.UsageUpdate && ev.promptTokens > 0) {
                                    NdGuardNpuLease.shared.recordInferenceTurn(ev.promptTokens)
                                    ndGuardTurnRecorded = true
                                }
                                emit(ev)
                            },
                        )
                        callCompleted.set(true)
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    // Never convert cancellation-induced SocketException/IOException into a synthetic Error (#308).
                    currentCoroutineContext().ensureActive()
                    // Mid-stream disconnect or read stall timeout: assume dispatched == true (NEVER blind-replay!)
                    emit(
                        ChatStreamEvent.Error(
                            message = t.message ?: t::class.java.simpleName,
                            httpCode = 0,
                            dispatched = true,
                            engineEpoch = 0L,
                            safeResourceWaiting = false,
                            interrupted = sawAnyStreamEvent || t is java.net.SocketTimeoutException,
                        ),
                    )
                } finally {
                    cancelWatcher.cancel()
                }
            }
        } finally {
            if (isLocalNpu && !ndGuardTurnRecorded && sawAnyStreamEvent) {
                NdGuardNpuLease.shared.recordInferenceTurn(estimatedPromptTokens)
            }
        }
    }

    /**
     * Honest zero-download guided setup stream shown when no local AI model is loaded
     * (`EndpointMode.DEMO_REPLAY`). Never fabricates AI answers, canned tool calls, or fake
     * `tok/s` speed telemetry.
     */
    fun streamDemoPreview(
        messages: List<WireChatMessage>,
        reasoningEffort: String,
        delayMs: Long = 18L,
    ): Flow<ChatStreamEvent> = flow {
        val last = messages.lastOrNull()
        val prompt = last?.content.orEmpty().trim()
        val attachments = last?.attachments.orEmpty()
        val coreSizeLabel = HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.CORE_PACK.totalBytes)

        val reply = buildString {
            append("**No local AI model is loaded** (Guided Preview Mode — offline UI preview only)\n\n")
            if (attachments.isNotEmpty()) {
                val labels = attachments.joinToString(", ") { it.label }
                append("Attached media received ($labels), but no local Vision model is running yet to inspect it.\n\n")
            }
            if (prompt.isNotBlank()) {
                append("Your message was not sent to an AI model because Harmony Core AI (~$coreSizeLabel) is not downloaded or started yet.\n\n")
            }
            append(
                "Next steps to run real AI inference:\n" +
                    "1. **Run 100% offline on-device:** Open **Models & Storage** to download **Harmony Core AI (~$coreSizeLabel)** and switch Endpoint Mode to **Local NPU**.\n" +
                    "2. **Or connect your own server:** Configure any **Custom HTTPS** OpenAI-compatible endpoint in **Settings → Developer & Engine Tools**.\n\n" +
                    "You can also tap the **Flag** icon on any message to verify Harmony's local privacy-preserving output reporting.",
            )
        }

        val words = reply.split(" ")
        for ((idx, w) in words.withIndex()) {
            val chunk = if (idx == 0) w else " $w"
            emit(ChatStreamEvent.ContentDelta(chunk))
            if (delayMs > 0L) delay(delayMs)
        }

        emit(
            ChatStreamEvent.TelemetryUpdate(
                EngineTelemetry(
                    running = false,
                    backend = "preview-setup",
                    modelLoaded = false,
                    modelProfile = "",
                    lastWriteTps = 0.0,
                    lastReadTps = 0.0,
                ),
            ),
        )
        emit(ChatStreamEvent.UsageUpdate(promptTokens = 0, completionTokens = 0, totalTokens = 0))
        emit(ChatStreamEvent.Done)
    }.flowOn(Dispatchers.Default)

    private fun Request.Builder.applyAuth(apiKey: String): Request.Builder {
        if (apiKey.isNotBlank()) {
            header("Authorization", "Bearer ${apiKey.trim()}")
        }
        return this
    }

    companion object {
        /**
         * Lazily initialized shared OkHttpClient base sharing one `ConnectionPool`, `Dispatcher`,
         * and TLS platform setup across `HarmonyApiClient` and `ModelRepository` (0 ms cold-start
         * main-thread cost; eliminates duplicate OkHttp thread pools & SSLContext initialization).
         */
        internal val sharedBaseOkHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder().build()
        }

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        const val MAX_CONTROL_BODY_BYTES = 256 * 1024
        const val MAX_ERROR_BODY_BYTES = 4 * 1024
        const val DEFAULT_LOCAL_STREAM_READ_TIMEOUT_MS = 45_000L
        const val DEFAULT_REMOTE_STREAM_READ_TIMEOUT_MS = 90_000L
        const val VIDEO_VOLUME_PIXELS_PER_TOKEN = 2_048L // 2 * 32 * 32 merged video volume px (Engine E-3 #304)

        /**
         * Conservative UTF-16 character + vision-frame prompt token estimator for NDGuard
         * long-prompt burst tracking (`>= 2,048` tokens triggers back-to-back `ELEVATED` tier).
         */
        fun estimateLocalPromptTokens(messages: List<WireChatMessage>): Int {
            var totalChars = 0L
            var mediaFrames = 0
            for (m in messages) {
                totalChars += m.content.length
                for (att in m.attachments) {
                    mediaFrames += att.dataUris.size.coerceAtLeast(1)
                }
            }
            val textTokens = (totalChars + 2L) / 3L
            val visionTokens = mediaFrames.toLong() * 256L
            return (textTokens + visionTokens).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        const val MAX_SSE_LINE_CHARS = 512 * 1024

        const val VIDEO_MIN_TOKENS = 384
        const val VIDEO_MAX_TOKENS = 1536

        internal data class BoundedBodyStringResult(
            val text: String,
            val truncated: Boolean,
        )

        /**
         * Reads up to [maxBytes] from [resp] with a `+1`-byte overflow probe and UTF-8 boundary
         * trimming when truncated (#347).
         */
        internal fun readBoundedBodyStringWithStatus(resp: Response, maxBytes: Int): BoundedBodyStringResult? {
            val body = resp.body ?: return null
            val safeMax = maxBytes.coerceAtLeast(0)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            var truncated = false
            body.byteStream().use { ins ->
                while (total < safeMax) {
                    val toRead = minOf(buf.size, safeMax - total)
                    val n = ins.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                if (total == safeMax) {
                    truncated = runCatching { ins.read() != -1 }.getOrDefault(false)
                }
            }
            val raw = out.toByteArray()
            val safeBytes = if (truncated) WebResearchEngine.trimTrailingIncompleteUtf8(raw) else raw
            return BoundedBodyStringResult(
                text = String(safeBytes, Charsets.UTF_8),
                truncated = truncated,
            )
        }

        internal fun readBoundedBodyString(
            resp: Response,
            maxBytes: Int,
            failOnTruncation: Boolean = false,
        ): String? {
            val res = readBoundedBodyStringWithStatus(resp, maxBytes) ?: return null
            if (failOnTruncation && res.truncated) return null
            return res.text
        }

        private const val LF_BYTE: Byte = '\n'.code.toByte()
        private const val CR_BYTE: Byte = '\r'.code.toByte()

        /**
         * Zero-lock bulk Okio `BufferedSource` bounded UTF-8 SSE line reader (`[P0-4]` / `[D2-6]`):
         * - Scans directly over Okio's internal byte segments without `InputStreamReader` or
         *   `synchronized BufferedReader.read()` per-character locks (~200+ locks/token eliminated).
         * - Preserves exact multi-byte UTF-8 / Arabic / emoji integrity across arbitrary TCP chunks.
         * - Strictly enforces bounded memory (`<= maxChars * 4 + 1` UTF-8 bytes) and exact UTF-16
         *   `maxChars` length cap against adversarial infinite lines without `\n`.
         * - Handles `\n`, `\r\n`, standalone `\r`, and EOF without trailing newline identically.
         */
        internal fun readBoundedUtf8Line(
            source: BufferedSource,
            maxChars: Int = MAX_SSE_LINE_CHARS,
        ): String? {
            if (source.exhausted()) return null
            val safeMaxChars = maxChars.coerceAtLeast(0)
            val maxUtf8Bytes = safeMaxChars.toLong() * 4L + 1L
            var scanned = 0L
            while (true) {
                val buf = source.buffer
                val buffered = buf.size
                if (buffered > scanned) {
                    val lfIdx = buf.indexOf(LF_BYTE, scanned)
                    val crIdx = buf.indexOf(CR_BYTE, scanned)
                    val breakIdx = when {
                        lfIdx >= 0L && crIdx >= 0L -> minOf(lfIdx, crIdx)
                        lfIdx >= 0L -> lfIdx
                        crIdx >= 0L -> crIdx
                        else -> -1L
                    }
                    if (breakIdx >= 0L) {
                        if (breakIdx > maxUtf8Bytes) {
                            throw IOException("SSE line exceeded maximum allowed length ($safeMaxChars chars)")
                        }
                        val line = source.readUtf8(breakIdx)
                        val brk = source.readByte()
                        if (brk == CR_BYTE && source.request(1L) && source.buffer[0] == LF_BYTE) {
                            source.skip(1L)
                        }
                        if (line.length > safeMaxChars) {
                            throw IOException("SSE line exceeded maximum allowed length ($safeMaxChars chars)")
                        }
                        return line
                    }
                    scanned = buffered
                }
                if (scanned > maxUtf8Bytes) {
                    throw IOException("SSE line exceeded maximum allowed length ($safeMaxChars chars)")
                }
                if (!source.request(scanned + 1L)) {
                    val tail = source.readUtf8()
                    if (tail.length > safeMaxChars) {
                        throw IOException("SSE line exceeded maximum allowed length ($safeMaxChars chars)")
                    }
                    return tail
                }
            }
        }

        internal fun readBoundedLine(
            reader: BufferedReader,
            maxChars: Int = MAX_SSE_LINE_CHARS,
        ): String? {
            val sb = StringBuilder()
            var ch = reader.read()
            if (ch == -1) return null
            while (ch != -1) {
                if (ch == '\n'.code) {
                    break
                }
                if (ch == '\r'.code) {
                    reader.mark(1)
                    val next = reader.read()
                    if (next != '\n'.code && next != -1) {
                        reader.reset()
                    }
                    break
                }
                if (sb.length >= maxChars) {
                    throw IOException("SSE line exceeded maximum allowed length ($maxChars chars)")
                }
                sb.append(ch.toChar())
                ch = reader.read()
            }
            return sb.toString()
        }

        /**
         * Scales per-image [VisionPreset.maxTokens] across temporal frame pairs (`ceil(frames / 2)`)
         * so multi-frame videos receive a readable 3D Conv3D token budget (`384..1536` tokens)
         * instead of being crushed into a single still-image `64/128/256`-token pixel budget.
         */
        fun computeVideoTokenBudget(perImageVisionMaxTokens: Int, totalVideoFrames: Int): Int {
            val safePerImage = perImageVisionMaxTokens.coerceAtLeast(32)
            val temporalPairs = (totalVideoFrames.coerceAtLeast(2) + 1) / 2
            return (safePerImage * temporalPairs).coerceIn(VIDEO_MIN_TOKENS, VIDEO_MAX_TOKENS)
        }

        fun computeVideoMaxPixels(videoTokenBudget: Int): Long =
            videoTokenBudget.coerceIn(VIDEO_MIN_TOKENS, VIDEO_MAX_TOKENS).toLong() * VIDEO_VOLUME_PIXELS_PER_TOKEN

        fun buildTrimRequestJson(
            level: String = "moderate",
            shredAead: Boolean = false,
            reason: String = "",
        ): String {
            val safeLevel = when (level.lowercase(Locale.ROOT)) {
                "critical", "ui_hidden", "moderate" -> level.lowercase(Locale.ROOT)
                else -> "moderate"
            }
            val obj = JSONObject().put("level", safeLevel)
            if (shredAead) {
                obj.put("shred_aead", true)
            }
            val cleanReason = reason.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_").take(32)
            if (cleanReason.isNotEmpty()) {
                obj.put("reason", cleanReason)
            }
            return obj.toString()
        }

        fun parseElasticShrinkJson(raw: String, fallbackAction: String = "shrink"): ElasticShrinkResult {
            if (raw.isBlank()) return ElasticShrinkResult(ok = false, action = fallbackAction)
            return try {
                val obj = JSONObject(raw)
                ElasticShrinkResult(
                    ok = obj.optBoolean("ok", false),
                    action = obj.optString("action", fallbackAction).ifBlank { fallbackAction },
                    shrunk = obj.optBoolean("shrunk", false),
                    bytesReclaimed = obj.optLong("bytes_reclaimed", 0L).coerceAtLeast(0L),
                    elapsedMs = obj.optDouble("elapsed_ms", 0.0).coerceAtLeast(0.0),
                    kvAeadShredded = obj.optBoolean("kv_aead_shredded", false),
                    kvAeadShredNs = obj.optLong("kv_aead_shred_ns", 0L).coerceAtLeast(0L),
                    kvAeadShredEvents = obj.optLong("kv_aead_shred_events", 0L).coerceAtLeast(0L),
                    urgentReclaim = obj.optBoolean("urgent_reclaim", false),
                )
            } catch (_: Throwable) {
                ElasticShrinkResult(ok = false, action = fallbackAction)
            }
        }

        fun buildChatRequestJson(
            model: String,
            messages: List<WireChatMessage>,
            reasoningEffort: String,
            maxTokens: Int = 2048,
            temperature: Double = 0.7,
            thinkingBudget: Int? = null,
            visionMaxTokens: Int? = null,
            includeLogprobs: Boolean = false,
            topLogprobs: Int = 3,
            draftAdaptive: Boolean = false,
            draftTree: Boolean = HarmonyPreferences.DEFAULT_DRAFT_TREE,
            includeHarmonyExtensions: Boolean = true,
            toolsJson: JSONArray? = null,
            stopSequences: List<String> = emptyList(),
        ): String {
            val msgsArr = JSONArray()
            for (m in messages) {
                val obj = JSONObject()
                obj.put("role", m.role)
                if (m.attachments.isEmpty()) {
                    obj.put("content", m.content)
                } else {
                    val parts = JSONArray()
                    for (att in m.attachments) {
                        when (att.kind) {
                            MediaAttachment.Kind.IMAGE -> {
                                att.dataUris.firstOrNull()?.let { uri ->
                                    parts.put(
                                        JSONObject().apply {
                                            put("type", "image_url")
                                            put("image_url", JSONObject().put("url", uri))
                                        },
                                    )
                                }
                            }
                            MediaAttachment.Kind.VIDEO -> {
                                // Strictly emit the video part BEFORE its [MM:SS] grounding text
                                // and BEFORE the user's text prompt (Qwen3-VL/Qwen4-VL & Gemini best practice).
                                val framesArr = JSONArray()
                                att.dataUris.forEach { framesArr.put(it) }
                                parts.put(
                                    JSONObject().apply {
                                        put("type", "video")
                                        put("frames", framesArr)
                                        put("fps", att.fps)
                                    },
                                )
                                val grounding = VideoTimelineFormatter.formatVideoGroundingBlock(
                                    frameTimestampsMs = att.frameTimestampsMs,
                                    frameCount = att.dataUris.size,
                                    durationMs = att.durationMs,
                                    audioTranscript = att.audioTranscript,
                                )
                                if (grounding.isNotEmpty()) {
                                    val textPayload = if (m.content.isNotBlank()) "$grounding\n" else grounding
                                    parts.put(
                                        JSONObject().apply {
                                            put("type", "text")
                                            put("text", textPayload)
                                        },
                                    )
                                }
                            }
                        }
                    }
                    if (m.content.isNotBlank()) {
                        parts.put(
                            JSONObject().apply {
                                put("type", "text")
                                put("text", m.content)
                            },
                        )
                    }
                    obj.put("content", parts)
                }
                msgsArr.put(obj)
            }

            val normalizedEffort = reasoningEffort.trim().lowercase(Locale.ROOT)
            return JSONObject().apply {
                put("model", model.ifBlank { "qwen4-35b-a3b" })
                put("messages", msgsArr)
                put("stream", true)
                put("stream_options", JSONObject().put("include_usage", true))
                if (includeHarmonyExtensions) {
                    put("reasoning_effort", normalizedEffort)
                    if (thinkingBudget != null) {
                        val safeBudget = thinkingBudget.coerceAtLeast(0)
                        put("thinking_budget", safeBudget)
                        // Align enable_thinking with reasoningEffort (thinkingBudget == 0 means unlimited
                        // in native q4_gen_params_t, NOT disabled — prevents HTTP 400 conflict!).
                        val enableThinking = normalizedEffort != "off" && normalizedEffort != "none"
                        put(
                            "chat_template_kwargs",
                            JSONObject().apply {
                                put("enable_thinking", enableThinking)
                                put("thinking_budget", safeBudget)
                            },
                        )
                    }
                    if (visionMaxTokens != null && messages.any { it.attachments.isNotEmpty() }) {
                        val safePerImage = visionMaxTokens.coerceAtLeast(32)
                        // Always preserve per-image vision_max_tokens so still images in mixed/multi-turn
                        // video threads are never inflated 4x-16x (#304).
                        put("vision_max_tokens", safePerImage)
                        val maxVideoFrames = messages
                            .asSequence()
                            .flatMap { it.attachments.asSequence() }
                            .filter { it.kind == MediaAttachment.Kind.VIDEO && it.dataUris.isNotEmpty() }
                            .maxOfOrNull { it.dataUris.size }
                            ?: 0
                        if (maxVideoFrames > 0) {
                            val videoBudget = computeVideoTokenBudget(safePerImage, maxVideoFrames)
                            put("video_max_tokens", videoBudget)
                            put("video_max_pixels", computeVideoMaxPixels(videoBudget))
                        }
                    }
                    put("draft_adaptive", draftAdaptive)
                    put("draft_tree", draftTree)
                } else {
                    // Strict OpenAI-compatible CUSTOM_URL endpoints: omit Harmony-specific fields
                    // and omit reasoning_effort when "off" / "none".
                    if (normalizedEffort.isNotEmpty() && normalizedEffort != "off" && normalizedEffort != "none") {
                        put("reasoning_effort", normalizedEffort)
                    }
                }
                if (toolsJson != null && toolsJson.length() > 0) {
                    put("tools", toolsJson)
                }
                if (stopSequences.isNotEmpty()) {
                    val stopArr = JSONArray()
                    for (s in stopSequences) {
                        if (s.isNotEmpty()) stopArr.put(s)
                    }
                    if (stopArr.length() > 0) {
                        put("stop", stopArr)
                    }
                }
                if (includeLogprobs) {
                    put("logprobs", true)
                    put("top_logprobs", topLogprobs.coerceIn(0, 5))
                }
                put("max_tokens", maxTokens)
                put("temperature", temperature)
            }.toString()
        }

        /**
         * Builds the exact JSON payload accepted by native `POST /api/prewarm` (`src/http_server.c`):
         * prior text-only `messages`, current composer `draft_text`, `priority` (`"typing"`),
         * and matching `reasoning_effort`.
         */
        fun buildPrewarmRequestJson(
            messages: List<WireChatMessage>,
            draftText: String,
            reasoningEffort: String,
            priority: String = "typing",
        ): String {
            val msgsArr = JSONArray()
            for (m in messages) {
                if (m.attachments.isNotEmpty()) continue
                if (m.content.isBlank()) continue
                msgsArr.put(
                    JSONObject().apply {
                        put("role", m.role)
                        put("content", m.content)
                    },
                )
            }
            val safePriority = when (priority.lowercase()) {
                "idle", "explicit" -> priority.lowercase()
                else -> "typing"
            }
            return JSONObject().apply {
                put("priority", safePriority)
                put("reasoning_effort", reasoningEffort.lowercase())
                put("messages", msgsArr)
                if (draftText.isNotBlank()) {
                    put("draft_text", draftText)
                }
            }.toString()
        }

        const val HEADER_HARMONY_DISPATCH = "X-Harmony-Dispatch"
        const val HEADER_HARMONY_ENGINE_EPOCH = "X-Harmony-Engine-Epoch"
        const val HEADER_HARMONY_PRIORITY = "X-Harmony-Priority"
        const val HEADER_HARMONY_V8_REFLEX = "X-Harmony-V8-Reflex"
        const val HEADER_HARMONY_AUTO_EFFORT = "X-Harmony-Auto-Effort"
        const val HEADER_HARMONY_NOISE_GATE = "X-Harmony-Noise-Gate"
        const val HEADER_HARMONY_USE_NOTES = "X-Harmony-Use-Notes"
        const val DISPATCH_NOT_DISPATCHED = "not-dispatched"

        /**
         * Classifies a non-2xx HTTP response using native `X-Harmony-Dispatch: not-dispatched`
         * and `X-Harmony-Engine-Epoch` headers + structured JSON `error.dispatched`.
         * Strictly fail-closed: only explicit HTTP `503` with `not-dispatched` proof sets
         * `dispatched = false` and `safeResourceWaiting = true`.
         */
        fun classifyHttpErrorResponse(
            httpCode: Int,
            dispatchHeader: String?,
            engineEpochHeader: String?,
            rawBody: String?,
        ): HttpErrorDispatchClassification {
            val epoch = engineEpochHeader?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val headerNotDispatched = dispatchHeader?.trim()?.equals(DISPATCH_NOT_DISPATCHED, ignoreCase = true) == true
            var bodyNotDispatched = false
            var errCode = ""
            if (!rawBody.isNullOrBlank()) {
                runCatching {
                    val root = JSONObject(rawBody)
                    val errObj = root.optJSONObject("error") ?: root
                    errCode = errObj.optString("code", "").trim()
                    if (errObj.has("dispatched") && !errObj.optBoolean("dispatched", true)) {
                        bodyNotDispatched = true
                    }
                }
            }
            val safeWaiting = httpCode == 503 && (headerNotDispatched || bodyNotDispatched)
            return HttpErrorDispatchClassification(
                httpCode = httpCode,
                dispatched = !safeWaiting,
                engineEpoch = epoch,
                errorCode = errCode,
                safeResourceWaiting = safeWaiting,
            )
        }

        /**
         * Parses `POST /api/prewarm` HTTP `200`, `202`, and `503` (`X-Harmony-Dispatch: not-dispatched`)
         * JSON bodies without throwing. HTTP `202` and `503 not-dispatched` are treated strictly as
         * silent non-error resource-waiting skips (`silentSkip = true`, zero error toast).
         */
        fun parsePrewarmResponse(
            httpCode: Int,
            rawBody: String?,
            dispatchHeader: String? = null,
            engineEpochHeader: String? = null,
        ): PrewarmResult {
            val cls = classifyHttpErrorResponse(httpCode, dispatchHeader, engineEpochHeader, rawBody)
            val obj = try {
                if (!rawBody.isNullOrBlank()) JSONObject(rawBody) else null
            } catch (_: Throwable) {
                null
            }
            val defaultStatus = when {
                httpCode == 200 -> "ok"
                httpCode == 202 -> "busy"
                cls.safeResourceWaiting -> cls.errorCode.ifBlank { "engine_suspended" }
                else -> "http_$httpCode"
            }
            val status = obj?.optString("status", defaultStatus)?.ifBlank { defaultStatus } ?: defaultStatus
            val reason = obj?.optString("reason", "")?.ifBlank { cls.errorCode } ?: cls.errorCode
            val warmed = obj?.optInt("warmed_tokens", 0)?.coerceAtLeast(0) ?: 0
            val target = obj?.optInt("target_tokens", 0)?.coerceAtLeast(0) ?: 0
            val matched = obj?.optInt("matched_tokens", 0)?.coerceAtLeast(0) ?: 0
            val diskBytes = obj?.optLong("disk_bytes_written", 0L)?.coerceAtLeast(0L) ?: 0L
            val isCancelled = status.equals("cancelled", ignoreCase = true)
            val isSilent = httpCode == 202 ||
                cls.safeResourceWaiting ||
                isCancelled ||
                status.equals("skipped", ignoreCase = true) ||
                status.equals("busy", ignoreCase = true)
            return PrewarmResult(
                httpCode = httpCode,
                status = status,
                reason = reason,
                warmedTokens = warmed,
                targetTokens = target,
                matchedTokens = matched,
                diskBytesWritten = diskBytes,
                silentSkip = isSilent,
                cancelled = isCancelled,
                dispatched = cls.dispatched,
                engineEpoch = cls.engineEpoch,
            )
        }

        private fun JSONObject.optNonNullString(key: String): String =
            if (isNull(key)) "" else optString(key, "")

        /**
         * Returns `true` iff an SSE `data:` JSON line contains a non-null, non-blank
         * `choices[0].finish_reason` (e.g. `"stop"`, `"length"`, `"tool_calls"`).
         */
        fun hasFinishReason(rawLine: String): Boolean {
            val line = rawLine.trim()
            if (!line.startsWith("data:")) return false
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") return false
            return try {
                val obj = JSONObject(payload)
                val choices = obj.optJSONArray("choices") ?: return false
                if (choices.length() == 0) return false
                val choice0 = choices.optJSONObject(0) ?: return false
                choice0.optNonNullString("finish_reason").trim().isNotEmpty()
            } catch (_: Throwable) {
                false
            }
        }

        internal suspend fun readSseStream(
            source: BufferedSource,
            port: Int,
            onEventObserved: () -> Unit = {},
            maxLineChars: Int = MAX_SSE_LINE_CHARS,
            emitEvent: suspend (ChatStreamEvent) -> Unit,
        ) {
            readSseStreamLines(
                nextLine = { readBoundedUtf8Line(source, maxLineChars) },
                port = port,
                onEventObserved = onEventObserved,
                emitEvent = emitEvent,
            )
        }

        /**
         * Honest SSE stream reader (`[P1-2]` / `#209`): parses each bounded SSE line in a single
         * pass, surfaces mid-stream SSE `"error"` events immediately instead of persisting partial
         * replies as completed, and emits [ChatStreamEvent.Done] ONLY when the server explicitly
         * terminated the stream with `data: [DONE]` or a valid `finish_reason`.
         */
        internal suspend fun readSseStream(
            reader: BufferedReader,
            port: Int,
            onEventObserved: () -> Unit = {},
            maxLineChars: Int = MAX_SSE_LINE_CHARS,
            emitEvent: suspend (ChatStreamEvent) -> Unit,
        ) {
            readSseStreamLines(
                nextLine = { readBoundedLine(reader, maxLineChars) },
                port = port,
                onEventObserved = onEventObserved,
                emitEvent = emitEvent,
            )
        }

        private suspend inline fun readSseStreamLines(
            nextLine: () -> String?,
            port: Int,
            onEventObserved: () -> Unit,
            emitEvent: suspend (ChatStreamEvent) -> Unit,
        ) {
            var sawDoneMarker = false
            var sawFinishReason = false
            var sawAnyChunk = false
            while (true) {
                val line = nextLine() ?: break
                val (events, lineHasFinishReason) = parseSseLineWithMeta(line, port)
                if (lineHasFinishReason) {
                    sawFinishReason = true
                }
                for (ev in events) {
                    if (ev is ChatStreamEvent.Error) {
                        emitEvent(ev.copy(interrupted = sawAnyChunk || ev.interrupted))
                        return
                    }
                    if (ev is ChatStreamEvent.Done) {
                        sawDoneMarker = true
                        emitEvent(ev)
                        return
                    }
                    sawAnyChunk = true
                    onEventObserved()
                    emitEvent(ev)
                }
            }
            if (sawDoneMarker || sawFinishReason) {
                emitEvent(ChatStreamEvent.Done)
            } else {
                val msg = if (sawAnyChunk) {
                    "Stream interrupted before completion — partial response saved"
                } else {
                    "Stream closed unexpectedly before receiving any tokens"
                }
                emitEvent(
                    ChatStreamEvent.Error(
                        message = msg,
                        httpCode = 0,
                        dispatched = true,
                        engineEpoch = 0L,
                        safeResourceWaiting = false,
                        interrupted = true,
                    ),
                )
            }
        }

        fun parseSseLine(rawLine: String, port: Int = 8080): List<ChatStreamEvent> =
            parseSseLineWithMeta(rawLine, port).first

        /**
         * Fast-path zero-`JSONObject` SSE delta extractor for the 99% common token chunk
         * (`"choices":[{"index":0,"delta":{"content":"..."},"finish_reason":null}]`).
         * Strictly fail-safe: verifies `"choices":[{` precedes `"delta"`, enforces strict JSON
         * comma/delimiter syntax and balanced valid JSON through the end of [payload], and falls
         * back to full `JSONObject(payload)` whenever `"error"`, `"tool_calls"`, `"timings"`,
         * `"usage"`, non-null `"finish_reason"`, or any malformed/truncated/unexpected structure
         * appears.
         */
        internal fun tryParseFastDeltaOnly(payload: String): List<ChatStreamEvent>? {
            val n = payload.length
            if (n < 24 || payload[0] != '{' || payload[n - 1] != '}') return null
            if (
                payload.indexOf("\"error\"") >= 0 ||
                payload.indexOf("\"tool_calls\"") >= 0 ||
                payload.indexOf("\"timings\"") >= 0 ||
                payload.indexOf("\"usage\"") >= 0
            ) {
                return null
            }
            // Validate `"choices": [{` appears strictly BEFORE `"delta"` and at root nesting depth
            val choicesKeyIdx = payload.indexOf("\"choices\"")
            if (choicesKeyIdx < 0) return null
            var cPos = choicesKeyIdx + 9
            while (cPos < n && payload[cPos].isWhitespace()) cPos++
            if (cPos >= n || payload[cPos] != ':') return null
            cPos++
            while (cPos < n && payload[cPos].isWhitespace()) cPos++
            if (cPos >= n || payload[cPos] != '[') return null
            cPos++
            while (cPos < n && payload[cPos].isWhitespace()) cPos++
            if (cPos >= n || payload[cPos] != '{') return null
            val choice0ObjStart = cPos

            // Confirm no earlier `"delta"` precedes choices[0] (rejects metadata.delta hijacking!)
            val deltaKeyIdx = payload.indexOf("\"delta\"")
            if (deltaKeyIdx <= choice0ObjStart) return null

            val finishIdx = payload.indexOf("\"finish_reason\"")
            if (finishIdx >= 0) {
                if (payload.indexOf("\"finish_reason\"", finishIdx + 15) >= 0) return null
                var p = finishIdx + 15
                while (p < n && payload[p].isWhitespace()) p++
                if (p >= n || payload[p] != ':') return null
                p++
                while (p < n && payload[p].isWhitespace()) p++
                if (!payload.regionMatches(p, "null", 0, 4)) return null
                if (!isJsonValueTerminator(payload, p + 4)) return null
            }

            // Ensure choicesKeyIdx sits at top-level depth 1 (root object) and deltaKeyIdx sits at
            // depth 2 (directly inside choices[0]), with zero nested objects/arrays opening before it.
            if (!verifyFastChoiceDeltaNesting(payload, choicesKeyIdx, choice0ObjStart, deltaKeyIdx)) {
                return null
            }

            var i = deltaKeyIdx + 7
            while (i < n && payload[i].isWhitespace()) i++
            if (i >= n || payload[i] != ':') return null
            i++
            while (i < n && payload[i].isWhitespace()) i++
            if (i >= n || payload[i] != '{') return null
            i++ // enter delta object

            var reasoning: String? = null
            var content: String? = null
            var expectComma = false
            while (i < n) {
                while (i < n && payload[i].isWhitespace()) i++
                if (i >= n) return null
                if (payload[i] == '}') {
                    // Reject duplicate/second `"delta"` and strictly validate trailing JSON structure!
                    if (payload.indexOf("\"delta\"", i + 1) >= 0) return null
                    if (!validateBalancedTrailingJson(payload, i + 1)) return null
                    if (reasoning == null && content == null) return emptyList()
                    val out = ArrayList<ChatStreamEvent>(2)
                    if (!reasoning.isNullOrEmpty()) out += ChatStreamEvent.ReasoningDelta(reasoning)
                    if (!content.isNullOrEmpty()) out += ChatStreamEvent.ContentDelta(content)
                    return out
                }
                if (expectComma) {
                    if (payload[i] != ',') return null
                    i++
                    while (i < n && payload[i].isWhitespace()) i++
                    if (i >= n || payload[i] == '}') return null
                }
                if (payload[i] != '"') return null
                val keyRes = parseJsonStringToken(payload, i) ?: return null
                val key = keyRes.first
                i = keyRes.second
                while (i < n && payload[i].isWhitespace()) i++
                if (i >= n || payload[i] != ':') return null
                i++
                while (i < n && payload[i].isWhitespace()) i++
                if (i >= n) return null
                when {
                    payload[i] == '"' -> {
                        val valRes = parseJsonStringToken(payload, i) ?: return null
                        val strVal = valRes.first
                        i = valRes.second
                        when (key) {
                            "content" -> content = strVal
                            "reasoning_content" -> reasoning = strVal
                            "role" -> Unit
                            else -> return null
                        }
                    }
                    payload.regionMatches(i, "null", 0, 4) && isJsonValueTerminator(payload, i + 4) -> {
                        i += 4
                    }
                    else -> return null
                }
                expectComma = true
            }
            return null
        }

        private fun isJsonValueTerminator(src: String, idx: Int): Boolean {
            if (idx >= src.length) return true
            val ch = src[idx]
            return ch == ',' || ch == '}' || ch == ']' || ch.isWhitespace()
        }

        /**
         * Verifies that [choicesKeyIdx] is a top-level root property (depth 1, no unclosed strings
         * or nested containers) and [deltaKeyIdx] is directly inside `choices[0]` (no extra `{`/`[`
         * opened between [choice0ObjStart] and [deltaKeyIdx]).
         */
        private fun verifyFastChoiceDeltaNesting(
            src: String,
            choicesKeyIdx: Int,
            choice0ObjStart: Int,
            deltaKeyIdx: Int,
        ): Boolean {
            var depth = 0
            var i = 0
            while (i < choicesKeyIdx) {
                when (src[i]) {
                    '"' -> {
                        val end = skipJsonString(src, i)
                        if (end < 0 || end > choicesKeyIdx) return false
                        i = end
                        continue
                    }
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth <= 0) return false
                    }
                }
                i++
            }
            if (depth != 1) return false

            // Inside choices[0] up to deltaKeyIdx: must remain strictly at choice0 level (depth 0 relative)
            var innerDepth = 0
            i = choice0ObjStart + 1
            while (i < deltaKeyIdx) {
                when (src[i]) {
                    '"' -> {
                        val end = skipJsonString(src, i)
                        if (end < 0 || end > deltaKeyIdx) return false
                        i = end
                        continue
                    }
                    '{', '[' -> innerDepth++
                    '}', ']' -> {
                        innerDepth--
                        if (innerDepth < 0) return false
                    }
                }
                i++
            }
            return innerDepth == 0
        }

        /**
         * Validates that the remainder of [src] after `delta`'s closing `}` properly closes
         * `choices[0]` (`}`), `choices` (`]`), and the root object (`}`) with strictly valid
         * JSON strings/literals and zero truncated/malformed tail tokens.
         */
        private fun validateBalancedTrailingJson(src: String, afterDeltaCloseIdx: Int): Boolean {
            val n = src.length
            // Open container stack at afterDeltaCloseIdx: root '{', choices '[', choice0 '{'
            val stack = CharArray(16)
            var top = 3
            stack[0] = '}'
            stack[1] = ']'
            stack[2] = '}'
            var i = afterDeltaCloseIdx
            var prevToken = '}' // delta object just closed
            while (i < n) {
                val ch = src[i]
                when {
                    ch.isWhitespace() -> i++
                    ch == '"' -> {
                        if (prevToken != ',' && prevToken != ':' && prevToken != '{' && prevToken != '[') return false
                        val end = skipJsonString(src, i)
                        if (end < 0) return false
                        i = end
                        prevToken = 'V'
                    }
                    ch == '{' -> {
                        if (prevToken != ',' && prevToken != ':' && prevToken != '[') return false
                        if (top >= stack.size) return false
                        stack[top++] = '}'
                        i++
                        prevToken = '{'
                    }
                    ch == '[' -> {
                        if (prevToken != ',' && prevToken != ':' && prevToken != '[') return false
                        if (top >= stack.size) return false
                        stack[top++] = ']'
                        i++
                        prevToken = '['
                    }
                    ch == '}' || ch == ']' -> {
                        if (prevToken == ',' || prevToken == ':') return false
                        if (top <= 0 || stack[top - 1] != ch) return false
                        top--
                        i++
                        prevToken = ch
                        if (top == 0) {
                            while (i < n && src[i].isWhitespace()) i++
                            return i == n
                        }
                    }
                    ch == ',' -> {
                        if (prevToken == ',' || prevToken == ':' || prevToken == '{' || prevToken == '[') return false
                        i++
                        prevToken = ','
                    }
                    ch == ':' -> {
                        if (prevToken != 'V') return false
                        i++
                        prevToken = ':'
                    }
                    ch == 't' && src.regionMatches(i, "true", 0, 4) && isJsonValueTerminator(src, i + 4) -> {
                        if (prevToken != ',' && prevToken != ':' && prevToken != '[') return false
                        i += 4
                        prevToken = 'V'
                    }
                    ch == 'f' && src.regionMatches(i, "false", 0, 5) && isJsonValueTerminator(src, i + 5) -> {
                        if (prevToken != ',' && prevToken != ':' && prevToken != '[') return false
                        i += 5
                        prevToken = 'V'
                    }
                    ch == 'n' && src.regionMatches(i, "null", 0, 4) && isJsonValueTerminator(src, i + 4) -> {
                        if (prevToken != ',' && prevToken != ':' && prevToken != '[') return false
                        i += 4
                        prevToken = 'V'
                    }
                    ch == '-' || ch in '0'..'9' -> {
                        if (prevToken != ',' && prevToken != ':' && prevToken != '[') return false
                        i++
                        while (i < n && (src[i] in '0'..'9' || src[i] == '.' || src[i] == 'e' || src[i] == 'E' || src[i] == '+' || src[i] == '-')) {
                            i++
                        }
                        if (!isJsonValueTerminator(src, i)) return false
                        prevToken = 'V'
                    }
                    else -> return false
                }
            }
            return false
        }

        private fun skipJsonString(src: String, openQuoteIdx: Int): Int {
            val n = src.length
            if (openQuoteIdx >= n || src[openQuoteIdx] != '"') return -1
            var i = openQuoteIdx + 1
            while (i < n) {
                val ch = src[i]
                if (ch == '"') return i + 1
                if (ch == '\\') {
                    if (i + 1 >= n) return -1
                    val esc = src[i + 1]
                    if (esc == 'u') {
                        if (i + 5 >= n || parseHex4(src, i + 2) < 0) return -1
                        i += 6
                    } else if (esc == '"' || esc == '\\' || esc == '/' || esc == 'b' || esc == 'f' || esc == 'n' || esc == 'r' || esc == 't') {
                        i += 2
                    } else {
                        return -1
                    }
                } else {
                    if (ch.code < 0x20) return -1
                    i++
                }
            }
            return -1
        }

        private fun parseJsonStringToken(src: String, openQuoteIdx: Int): Pair<String, Int>? {
            val n = src.length
            if (openQuoteIdx >= n || src[openQuoteIdx] != '"') return null
            var i = openQuoteIdx + 1
            // Fast path: unescaped ASCII/UTF-8 string slice with zero StringBuilder allocation
            while (i < n) {
                val ch = src[i]
                if (ch == '"') {
                    return src.substring(openQuoteIdx + 1, i) to (i + 1)
                }
                if (ch == '\\' || ch.code < 0x20) {
                    break
                }
                i++
            }
            if (i >= n) return null
            val sb = StringBuilder(i - openQuoteIdx + 16)
            if (i > openQuoteIdx + 1) {
                sb.append(src, openQuoteIdx + 1, i)
            }
            while (i < n) {
                val ch = src[i]
                if (ch == '"') {
                    return sb.toString() to (i + 1)
                }
                if (ch == '\\') {
                    if (i + 1 >= n) return null
                    when (val esc = src[i + 1]) {
                        '"' -> { sb.append('"'); i += 2 }
                        '\\' -> { sb.append('\\'); i += 2 }
                        '/' -> { sb.append('/'); i += 2 }
                        'b' -> { sb.append('\b'); i += 2 }
                        'f' -> { sb.append('\u000C'); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'u' -> {
                            if (i + 5 >= n) return null
                            val hex = parseHex4(src, i + 2)
                            if (hex < 0) return null
                            sb.append(hex.toChar())
                            i += 6
                        }
                        else -> return null
                    }
                } else {
                    if (ch.code < 0x20) return null
                    sb.append(ch)
                    i++
                }
            }
            return null
        }

        private fun parseHex4(src: String, start: Int): Int {
            var acc = 0
            for (k in 0 until 4) {
                val d = when (val c = src[start + k]) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> return -1
                }
                acc = (acc shl 4) or d
            }
            return acc
        }

        internal fun parseSseLineWithMeta(
            rawLine: String,
            port: Int = 8080,
        ): Pair<List<ChatStreamEvent>, Boolean> {
            val line = rawLine.trim()
            if (!line.startsWith("data:")) return emptyList<ChatStreamEvent>() to false
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty()) return emptyList<ChatStreamEvent>() to false
            if (payload == "[DONE]") return listOf(ChatStreamEvent.Done) to false

            tryParseFastDeltaOnly(payload)?.let { fastEvents ->
                return fastEvents to false
            }

            val events = mutableListOf<ChatStreamEvent>()
            var lineHasFinishReason = false
            val obj = try {
                JSONObject(payload)
            } catch (_: Throwable) {
                return emptyList<ChatStreamEvent>() to false
            }

            if (obj.has("error") && !obj.isNull("error")) {
                val errObj = obj.optJSONObject("error")
                val errMsg = when {
                    errObj != null -> {
                        val m = errObj.optNonNullString("message").trim()
                        val code = errObj.optNonNullString("code").trim()
                        when {
                            m.isNotEmpty() && code.isNotEmpty() -> "$m ($code)"
                            m.isNotEmpty() -> m
                            code.isNotEmpty() -> code
                            else -> "Stream error"
                        }
                    }
                    else -> obj.optNonNullString("error").trim().ifBlank { "Stream error" }
                }
                val errCode = errObj?.optInt("http_code", 0) ?: 0
                events += ChatStreamEvent.Error(
                    message = errMsg.take(400),
                    httpCode = errCode,
                    dispatched = true,
                    engineEpoch = 0L,
                    safeResourceWaiting = false,
                    interrupted = true,
                )
                return events to false
            }

            val choices = obj.optJSONArray("choices")
            if (choices != null && choices.length() > 0) {
                val choice0 = choices.optJSONObject(0)
                if (choice0 != null && choice0.optNonNullString("finish_reason").trim().isNotEmpty()) {
                    lineHasFinishReason = true
                }
                val delta = choice0?.optJSONObject("delta")
                if (delta != null) {
                    val reasoning = delta.optNonNullString("reasoning_content")
                    if (reasoning.isNotEmpty()) {
                        events += ChatStreamEvent.ReasoningDelta(reasoning)
                    }
                    val content = delta.optNonNullString("content")
                    if (content.isNotEmpty()) {
                        events += ChatStreamEvent.ContentDelta(content)
                    }
                    val toolCalls = delta.optJSONArray("tool_calls")
                    if (toolCalls != null) {
                        for (i in 0 until toolCalls.length()) {
                            val tc = toolCalls.optJSONObject(i) ?: continue
                            val fn = tc.optJSONObject("function")
                            events += ChatStreamEvent.ToolCallDelta(
                                index = tc.optInt("index", i),
                                id = tc.optNonNullString("id").takeIf { it.isNotEmpty() },
                                name = fn?.optNonNullString("name")?.takeIf { it.isNotEmpty() },
                                argumentsDelta = fn?.optNonNullString("arguments")?.takeIf { it.isNotEmpty() },
                            )
                        }
                    }
                }
            }

            val timings = obj.optJSONObject("timings")
            if (timings != null) {
                events += ChatStreamEvent.TelemetryUpdate(
                    EngineTelemetry.fromJsonObject(timings, fallbackPort = port),
                )
            }

            val usage = obj.optJSONObject("usage")
            if (usage != null) {
                events += ChatStreamEvent.UsageUpdate(
                    promptTokens = usage.optInt("prompt_tokens", 0),
                    completionTokens = usage.optInt("completion_tokens", 0),
                    totalTokens = usage.optInt("total_tokens", 0),
                )
            }

            return events to lineHasFinishReason
        }
    }
}
