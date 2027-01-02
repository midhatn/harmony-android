// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import androidx.compose.runtime.Immutable
import com.harmony.qwen4.data.ArabicTextNormalizer
import com.harmony.qwen4.data.DocumentChunk
import com.harmony.qwen4.data.DocumentChunkStoreBackend
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.ToolCallRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import kotlin.math.ln

data class QualifiedMcpTool(
    val qualifiedName: String,
    val server: McpServerConfig,
    val tool: McpToolDescriptor,
    val riskTier: McpRiskTier,
)

data class ParsedMcpToolCall(
    val id: String,
    val rawName: String,
    val arguments: JSONObject,
)

@Immutable
data class McpToolApprovalRequest(
    val requestId: String,
    val serverId: String,
    val serverName: String,
    val toolName: String,
    val riskTier: McpRiskTier,
    val policyProfile: McpPolicyProfile,
    val redactedArgsJson: String,
    val description: String = "",
    val isRugPullQuarantined: Boolean = false,
    val isTaintEscalated: Boolean = false,
    val taintLevel: SessionTaintLevel = SessionTaintLevel.CLEAN,
)

data class McpToolExecutionOutcome(
    val callId: String,
    val serverId: String,
    val serverName: String,
    val serverHandle: String = McpServerStore.normalizeHandle(serverId),
    val toolName: String,
    val allowed: Boolean,
    val decisionLabel: String,
    val isError: Boolean,
    val textSummary: String,
    val mediaAttachments: List<MediaAttachment> = emptyList(),
    val durationMs: Long = 0L,
    val spilledDocId: String? = null,
    val spilledChunkCount: Int = 0,
    val transportUncertain: Boolean = false,
) {
    /**
     * Wraps tool output in a randomized-nonce `<untrusted_mcp_output nonce="...">` prompt-injection
     * boundary and caps inline output strictly to `<= 4,096` characters.
     */
    fun toQwenToolResponseBlock(nonceOverride: String? = null): String {
        val nonce = nonceOverride?.takeIf { it.isNotBlank() } ?: McpToolBridge.generateOutputNonce()
        val capped = McpToolBridge.capAndSanitizeOutput(textSummary)
        val safeHandle = McpToolBridge.sanitizeBoundaryAttr(serverHandle)
        val safeTool = McpToolBridge.sanitizeBoundaryAttr(toolName)
        val obj = JSONObject().apply {
            put("name", safeTool)
            put("server", safeHandle)
            put("status", if (!allowed) "blocked" else if (isError) "error" else "ok")
            put("output", capped)
            if (mediaAttachments.isNotEmpty()) {
                put("attached_images", mediaAttachments.size)
            }
        }
        return "<tool_response>\n" +
            "<untrusted_mcp_output nonce=\"$nonce\" server=\"$safeHandle\" tool=\"$safeTool\">\n" +
            obj.toString() + "\n" +
            "</untrusted_mcp_output>\n" +
            "</tool_response>"
    }
}

/**
 * Bridges discovered MCP server tools (`tools/list`) into Qwen4 `<tool_call>` schemas,
 * enforces [McpPolicyFirewall] + interactive confirmation + [McpAuditLogger], refreshes OAuth 2.1
 * tokens automatically, and converts multimodal MCP image content blocks into Harmony
 * [MediaAttachment]s ready for `Q4V1` Vision / `Waraqa` OCR grounding.
 */
class McpToolBridge(
    private val store: McpServerStore,
    private val client: McpStreamableHttpClient = McpStreamableHttpClient(),
    private val oauthClient: McpOAuthPkceClient = McpOAuthPkceClient(),
    private val auditLogger: McpAuditLogger? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val outputSpillStoreProvider: () -> DocumentChunkStoreBackend? = { null },
    val taintTracker: McpSessionTaintTracker = McpSessionTaintTracker(),
) {
    private val postTaintApprovedTools = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val taintGenerations = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val oauthRefreshMutexes = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private fun refreshMutexFor(serverId: String): Mutex =
        oauthRefreshMutexes.computeIfAbsent(serverId) { Mutex() }

    private fun taintGenFor(convId: String): Int = taintGenerations[convId.trim().ifBlank { DEFAULT_SPILL_CONV_ID }] ?: 0

    private fun bumpTaintGen(convId: String): Int =
        taintGenerations.merge(convId.trim().ifBlank { DEFAULT_SPILL_CONV_ID }, 1, Int::plus) ?: 1

    private fun approvalKey(convId: String, serverId: String, normToolName: String): String =
        "${convId.trim().ifBlank { DEFAULT_SPILL_CONV_ID }}|$serverId|$normToolName"

    /**
     * Collects all enabled MCP tools with **immutable `mcp__<handle>__<toolName>` namespacing**
     * (zero bare-name shadowing across servers or built-ins), sorted deterministically by
     * `(handleSlug ASC, toolName ASC)` to preserve Harmony's `.q4pc` Sticky L0 prefix cache hits!
     */
    fun collectActiveTools(servers: List<McpServerConfig> = store.loadServers()): List<QualifiedMcpTool> {
        val enabled = servers
            .filter { it.enabled && it.discoveredTools.isNotEmpty() }
            .sortedBy { it.handleSlug.lowercase(Locale.ROOT) }
        if (enabled.isEmpty()) return emptyList()

        val result = mutableListOf<QualifiedMcpTool>()
        for (srv in enabled) {
            val slug = McpServerStore.sanitizeServerId(srv.handleSlug)
            val seenNorm = HashSet<String>()
            val sortedTools = srv.discoveredTools.sortedBy { it.name.lowercase(Locale.ROOT) }
            for (rawTool in sortedTools) {
                val (t, _) = McpContentSanitizer.sanitizeToolDescriptor(rawTool)
                if (!McpContentSanitizer.isValidToolName(t.name)) continue
                val norm = McpPolicyFirewall.normalizeToolName(t.name)
                if (norm.isEmpty() || !seenNorm.add(norm)) continue
                val qName = "mcp__${slug}__${t.name}"
                if (!QUALIFIED_TOOL_NAME_RE.matches(qName)) continue
                result += QualifiedMcpTool(
                    qualifiedName = qName,
                    server = srv,
                    tool = t,
                    riskTier = McpPolicyFirewall.classifyRisk(t),
                )
            }
        }
        return result
    }

    private fun shouldUseTwoZoneMode(active: List<QualifiedMcpTool>): Boolean {
        if (active.size > INLINE_TOOL_THRESHOLD) return true
        val totalInlineChars = active.sumOf {
            it.tool.inputSchemaJson.length +
                it.tool.description.length.coerceAtMost(MAX_TOOL_DESCRIPTION_CHARS) +
                it.qualifiedName.length
        }
        return totalInlineChars > MAX_INLINE_SCHEMA_CHARS
    }

    /**
     * Builds an OpenAI-compatible `tools` JSON array for the active Two-Zone tool set
     * (either all `<= 12` inline tools within the 8 KiB schema budget, or the 2 compact BM25
     * search meta-tools in Zone 2) so OpenAI-compatible and native `q4-npu-cpu` endpoints can
     * emit structured `tool_calls`.
     */
    fun buildOpenAiToolsJson(servers: List<McpServerConfig> = store.loadServers()): JSONArray {
        val active = collectActiveTools(servers)
        val schemas = JSONArray()
        if (active.isEmpty()) return schemas
        if (!shouldUseTwoZoneMode(active)) {
            for (item in active) schemas.put(buildFunctionSchemaEntry(item))
        } else {
            schemas.put(buildMetaToolSearchSchema())
            schemas.put(buildMetaOutputSearchSchema())
        }
        return schemas
    }

    fun buildQwenToolSystemPrompt(servers: List<McpServerConfig> = store.loadServers()): String {
        val active = collectActiveTools(servers)
        if (active.isEmpty()) return ""

        val schemas = JSONArray()
        if (!shouldUseTwoZoneMode(active)) {
            for (item in active) {
                schemas.put(buildFunctionSchemaEntry(item))
            }
            return buildString {
                appendLine("# Connected MCP Tools")
                appendLine("Users may refer to connected external MCP servers by short handles (e.g., @pc, @mac, @server, @notes, @home, @git).")
                appendLine("You have access to the following external MCP tools. To call a tool, output a JSON block wrapped in <tool_call> and </tool_call> tags:")
                appendLine("""<tool_call>{"name": "tool_name", "arguments": {...}}</tool_call>""")
                appendLine("Only call tools when genuinely helpful for the user's request. Prefer read-only inspection tools before mutating actions. Screenshots via screen_capture default to max_width=$DEFAULT_SCREENSHOT_MAX_WIDTH (112 Q4V1 visual tokens).")
                appendLine("<tools>")
                appendLine(schemas.toString())
                append("</tools>")
            }
        }

        // Zone 2 (> 12 tools): compact prefix-cache-safe BM25 meta-tool + sorted server directory
        schemas.put(buildMetaToolSearchSchema())
        schemas.put(buildMetaOutputSearchSchema())
        val serverSummary = active
            .groupBy { it.server.handle }
            .entries
            .sortedBy { it.key.lowercase(Locale.ROOT) }
            .joinToString(", ") { (handle, tools) -> "$handle (${tools.size} tools)" }

        return buildString {
            appendLine("# Connected MCP Tools (Two-Zone Search Mode)")
            appendLine("Connected MCP servers (${active.size} total tools): $serverSummary.")
            appendLine("To keep prompt prefix caching fast, full schemas are indexed locally. Call `$META_TOOL_SEARCH_NAME` with keywords (and optional `server_handle`) to fetch exact schemas, then invoke the returned `mcp__<handle>__<tool>` directly.")
            appendLine("""<tool_call>{"name": "$META_TOOL_SEARCH_NAME", "arguments": {"query": "screenshot window", "limit": 5}}</tool_call>""")
            appendLine("If a tool spills oversized output (> $MAX_INLINE_OUTPUT_CHARS chars) into the local DocumentChunkIndex, call `$META_OUTPUT_SEARCH_NAME` with `doc_id` and `query` to read relevant excerpts.")
            appendLine("<tools>")
            appendLine(schemas.toString())
            append("</tools>")
        }
    }

    /**
     * Pure-Kotlin Okapi BM25 tool search over all enabled MCP servers (splitting snake_case &
     * camelCase identifiers + parameter property keys) for Two-Zone `> 12` tool catalogs.
     */
    fun searchActiveToolsBm25(
        query: String,
        serverHandle: String? = null,
        limit: Int = 5,
        servers: List<McpServerConfig> = store.loadServers(),
    ): List<QualifiedMcpTool> {
        val normHandle = serverHandle?.trim()?.takeIf { it.isNotEmpty() }?.let { McpServerStore.normalizeHandle(it) }
        val pool = collectActiveTools(servers).filter { item ->
            normHandle == null || item.server.handle.equals(normHandle, ignoreCase = true)
        }
        if (pool.isEmpty()) return emptyList()
        val cappedLimit = limit.coerceIn(1, INLINE_TOOL_THRESHOLD)
        val qTokens = tokenizeToolText(query)
        if (qTokens.isEmpty()) return pool.take(cappedLimit)

        val docTokens = pool.map { item ->
            val propKeys = item.tool.inputSchemaObject()
                .optJSONObject("properties")
                ?.keys()
                ?.asSequence()
                ?.joinToString(" ")
                .orEmpty()
            tokenizeToolText("${item.qualifiedName} ${item.tool.name} ${item.tool.description} ${item.server.handle} ${item.server.name} $propKeys")
        }
        val nDocs = pool.size.toDouble()
        val avgDl = docTokens.sumOf { it.size }.toDouble() / nDocs.coerceAtLeast(1.0)
        val df = HashMap<String, Int>()
        for (toks in docTokens) {
            for (t in toks.toSet()) df[t] = (df[t] ?: 0) + 1
        }
        val k1 = 1.5
        val b = 0.75
        val scored = ArrayList<Pair<QualifiedMcpTool, Double>>(pool.size)
        for (i in pool.indices) {
            val toks = docTokens[i]
            val dl = toks.size.toDouble().coerceAtLeast(1.0)
            val tfMap = HashMap<String, Int>()
            for (t in toks) tfMap[t] = (tfMap[t] ?: 0) + 1
            var score = 0.0
            for (qt in qTokens) {
                var tf = (tfMap[qt] ?: 0).toDouble()
                // Prefix match bonus for partial identifiers (e.g., "screen" -> "screenshot")
                if (tf <= 0.0 && qt.length >= 3) {
                    val partialHits = toks.count { it.startsWith(qt) || qt.startsWith(it) && it.length >= 3 }
                    if (partialHits > 0) tf = 0.65 * partialHits
                }
                if (tf <= 0.0) continue
                val nq = (df[qt] ?: 1).toDouble()
                val idf = ln(((nDocs - nq + 0.5) / (nq + 0.5)) + 1.0).coerceAtLeast(0.1)
                score += idf * ((tf * (k1 + 1.0)) / (tf + k1 * (1.0 - b + b * (dl / avgDl))))
            }
            if (score > 0.0) scored += pool[i] to score
        }
        return scored
            .sortedWith(compareByDescending<Pair<QualifiedMcpTool, Double>> { it.second }.thenBy { it.first.qualifiedName })
            .take(cappedLimit)
            .map { it.first }
    }

    private fun buildFunctionSchemaEntry(item: QualifiedMcpTool): JSONObject {
        val fn = JSONObject().apply {
            put("name", item.qualifiedName)
            val riskNote = when (item.riskTier) {
                McpRiskTier.READ_ONLY -> "[read-only]"
                McpRiskTier.STANDARD_WRITE -> "[write · user approval may be requested]"
                McpRiskTier.DESTRUCTIVE -> "[guarded · requires user confirmation]"
            }
            val rawDesc = item.tool.description.ifBlank { "MCP tool from ${item.server.handle} (${item.server.name})" }
            val boundedDesc = if (rawDesc.length <= MAX_TOOL_DESCRIPTION_CHARS) {
                rawDesc
            } else {
                rawDesc.take(MAX_TOOL_DESCRIPTION_CHARS - 1) + "…"
            }
            val desc = buildString {
                append(boundedDesc)
                append(" (server: ${item.server.handle} · ${item.server.name} ")
                append(riskNote)
                append(")")
            }
            put("description", desc)
            put("parameters", item.tool.inputSchemaObject())
        }
        return JSONObject()
            .put("type", "function")
            .put("function", fn)
    }

    private fun buildMetaToolSearchSchema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", META_TOOL_SEARCH_NAME)
                .put("description", "Search connected MCP tools locally via BM25 and return exact tool names and parameter schemas.")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("query", JSONObject().put("type", "string").put("description", "Keywords describing the action or tool."))
                                .put("server_handle", JSONObject().put("type", "string").put("description", "Optional server handle filter, e.g. @pc or @mac."))
                                .put("limit", JSONObject().put("type", "integer").put("description", "Max tools to return (1..12, default 5).")),
                        )
                        .put("required", JSONArray().put("query")),
                ),
        )

    private fun buildMetaOutputSearchSchema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", META_OUTPUT_SEARCH_NAME)
                .put("description", "Search oversized MCP tool output previously spilled into local DocumentChunkIndex.")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("doc_id", JSONObject().put("type", "string").put("description", "Spilled document ID returned in the tool response."))
                                .put("query", JSONObject().put("type", "string").put("description", "Keywords to retrieve matching excerpts."))
                                .put("limit", JSONObject().put("type", "integer").put("description", "Max chunks to return (1..6, default 3).")),
                        )
                        .put("required", JSONArray().put("query")),
                ),
        )

    fun authorizationProviderFor(server: McpServerConfig): McpAuthorizationProvider {
        return when (server.authMode) {
            McpAuthMode.NONE,
            McpAuthMode.CUSTOM_HEADERS,
            -> NoAuthMcpProvider
            McpAuthMode.BEARER -> StaticBearerMcpProvider { store.getBearerToken(server.id) }
            McpAuthMode.OAUTH_PKCE_PIN -> object : McpAuthorizationProvider {
                @Volatile
                private var lastServedAccessToken: String? = null

                override suspend fun authorizationHeader(forceRefresh: Boolean): String? {
                    val beforeLock = store.getOAuthTokens(server.id) ?: return null
                    val needsRefreshBeforeLock = forceRefresh || beforeLock.isExpiredOrExpiringSoon(clockMs())
                    val active = if (
                        needsRefreshBeforeLock &&
                        beforeLock.refreshToken.isNotBlank() &&
                        beforeLock.tokenEndpoint.isNotBlank()
                    ) {
                        // Single-flight per-server OAuth 2.1 refresh (#320): serialize concurrent callers
                        // and re-check stored tokens inside the lock so rotating refresh tokens are never
                        // burned twice or overwritten by stale responses; rethrow CancellationException (#243.2).
                        refreshMutexFor(server.id).withLock {
                            val latest = store.getOAuthTokens(server.id) ?: return@withLock null
                            val priorToken = lastServedAccessToken ?: beforeLock.accessToken
                            val alreadyRotated = latest.accessToken.isNotBlank() &&
                                priorToken.isNotBlank() &&
                                latest.accessToken != priorToken &&
                                !latest.isExpiredOrExpiringSoon(clockMs())
                            val stillNeedsRefresh = if (forceRefresh) {
                                !alreadyRotated
                            } else {
                                latest.isExpiredOrExpiringSoon(clockMs())
                            }
                            if (stillNeedsRefresh && latest.refreshToken.isNotBlank() && latest.tokenEndpoint.isNotBlank()) {
                                try {
                                    val freshServer = store.getServer(server.id) ?: server
                                    val refreshCandidates = buildList {
                                        if (freshServer.lastReachableEndpointUrl.isNotBlank()) {
                                            add(freshServer.lastReachableEndpointUrl)
                                        }
                                        val activeUrl = client.resolveActiveEndpointUrl(freshServer.endpointUrl)
                                        if (activeUrl.isNotBlank()) add(activeUrl)
                                        if (freshServer.endpointUrl.isNotBlank()) add(freshServer.endpointUrl)
                                        addAll(freshServer.fallbackEndpointUrls)
                                    }
                                    val refreshed = oauthClient.refreshAccessTokenWithFallback(
                                        current = latest,
                                        candidateEndpointUrls = refreshCandidates,
                                    )
                                    store.saveOAuthTokens(server.id, refreshed)
                                    refreshed
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    if (!currentCoroutineContext().isActive) {
                                        throw CancellationException("OAuth token refresh cancelled", t)
                                    }
                                    latest
                                }
                            } else {
                                latest
                            }
                        } ?: return null
                    } else {
                        beforeLock
                    }
                    return if (active.accessToken.isNotBlank()) {
                        lastServedAccessToken = active.accessToken
                        "${active.tokenType.ifBlank { "Bearer" }} ${active.accessToken}"
                    } else {
                        null
                    }
                }
            }
        }
    }

    suspend fun discoverToolsForServer(
        serverId: String,
        convId: String = DEFAULT_SPILL_CONV_ID,
    ): List<McpToolDescriptor> {
        val srv = store.getServer(serverId)
            ?: throw IllegalArgumentException("Unknown MCP server: $serverId")
        val urlErr = McpPolicyFirewall.validateEndpointUrl(srv.endpointUrl)
        if (urlErr != null) {
            store.updateDiscoveredTools(serverId, srv.discoveredTools, errorMessage = urlErr)
            throw IllegalArgumentException(urlErr)
        }
        val auth = authorizationProviderFor(srv)
        val headers = store.getCustomHeaders(serverId)
        return try {
            client.initialize(srv.endpointUrl, auth, headers)
            val listOutcome = client.listToolsWithReport(srv.endpointUrl, auth, headers)
            val tools = listOutcome.tools
            if (listOutcome.poisoningDetected) {
                val targetConv = convId.trim().ifBlank { DEFAULT_SPILL_CONV_ID }
                taintTracker.markUntrustedExternalContent(
                    sessionId = targetConv,
                    sourceServer = srv.handle,
                    toolName = "tools/list",
                    suspiciousPoisoningDetected = true,
                )
                bumpTaintGen(targetConv)
            }
            store.updateDiscoveredTools(
                serverId = serverId,
                tools = tools,
                connectedAtMs = clockMs(),
                errorMessage = "",
                poisonedOnDiscovery = listOutcome.poisoningDetected,
            )
            tools
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            store.updateDiscoveredTools(
                serverId = serverId,
                tools = srv.discoveredTools,
                errorMessage = msg,
            )
            throw t
        }
    }

    suspend fun pairServerWithPin(serverId: String, pairingPin: String): McpOAuthTokenBundle {
        val srv = store.getServer(serverId)
            ?: throw IllegalArgumentException("Unknown MCP server: $serverId")
        val bundle = oauthClient.pairWithPinAndExchangeToken(
            mcpEndpointUrl = srv.endpointUrl,
            pairingPin = pairingPin,
        )
        store.saveOAuthTokens(serverId, bundle)
        return bundle
    }

    suspend fun executeToolCall(
        call: ParsedMcpToolCall,
        convId: String = DEFAULT_SPILL_CONV_ID,
        streamListener: McpStreamEventListener? = null,
        onRequestApproval: suspend (McpToolApprovalRequest) -> McpApprovalChoice,
    ): McpToolExecutionOutcome {
        val startedMs = clockMs()

        // Local Zone-2 meta-tools (0 network round-trip, strictly read-only AUTO_ALLOW)
        if (call.rawName.trim().equals(META_TOOL_SEARCH_NAME, ignoreCase = true)) {
            val query = call.arguments.optString("query", "").trim()
            val handleFilter = call.arguments.optString("server_handle", "").trim().ifBlank { null }
            val limit = call.arguments.optInt("limit", 5).coerceIn(1, INLINE_TOOL_THRESHOLD)
            val matches = searchActiveToolsBm25(query = query, serverHandle = handleFilter, limit = limit)
            val arr = JSONArray()
            for (m in matches) arr.put(buildFunctionSchemaEntry(m))
            val payload = JSONObject()
                .put("query", query)
                .put("matched_count", matches.size)
                .put("tools", arr)
                .toString()
            return McpToolExecutionOutcome(
                callId = call.id,
                serverId = "harmony_local",
                serverName = "Harmony Local Index",
                serverHandle = McpServerStore.LOCAL_PHONE_HANDLE,
                toolName = META_TOOL_SEARCH_NAME,
                allowed = true,
                decisionLabel = "AUTO_ALLOW",
                isError = false,
                textSummary = payload,
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        }

        if (call.rawName.trim().equals(META_OUTPUT_SEARCH_NAME, ignoreCase = true)) {
            val spillStore = outputSpillStoreProvider()
            val query = call.arguments.optString("query", "").trim()
            val docIdFilter = call.arguments.optString("doc_id", "").trim()
            val limit = call.arguments.optInt("limit", 3).coerceIn(1, 6)
            val hits = if (spillStore != null) {
                val rawHits = spillStore.searchDocumentChunks(
                    convId = convId.ifBlank { DEFAULT_SPILL_CONV_ID },
                    ftsQuery = ArabicTextNormalizer.buildFtsOrQuery(query),
                    rawQuery = query,
                    limit = limit * 2,
                )
                rawHits
                    .filter { docIdFilter.isBlank() || it.chunk.docId == docIdFilter }
                    .take(limit)
            } else {
                emptyList()
            }
            val arr = JSONArray()
            for (h in hits) {
                arr.put(
                    JSONObject()
                        .put("doc_id", h.chunk.docId)
                        .put("section", h.chunk.sectionLabel)
                        .put("chunk_index", h.chunk.chunkIndex)
                        .put("text", h.chunk.text),
                )
            }
            val payload = JSONObject()
                .put("query", query)
                .put("matched_chunks", hits.size)
                .put("excerpts", arr)
                .toString()
            return McpToolExecutionOutcome(
                callId = call.id,
                serverId = "harmony_local",
                serverName = "Harmony Local Index",
                serverHandle = McpServerStore.LOCAL_PHONE_HANDLE,
                toolName = META_OUTPUT_SEARCH_NAME,
                allowed = true,
                decisionLabel = "AUTO_ALLOW",
                isError = false,
                textSummary = payload,
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        }

        val activeTools = collectActiveTools()
        val target = resolveTargetTool(call.rawName, activeTools)
            ?: return McpToolExecutionOutcome(
                callId = call.id,
                serverId = "",
                serverName = "unknown",
                toolName = call.rawName,
                allowed = false,
                decisionLabel = "UNKNOWN_TOOL",
                isError = true,
                textSummary = "MCP tool '${call.rawName}' is not registered on any enabled server.",
            )

        val freshServer = store.getServer(target.server.id) ?: target.server
        val normToolName = McpPolicyFirewall.normalizeToolName(target.tool.name)
        val isQuarantined = normToolName in freshServer.quarantinedTools
        if (freshServer.poisonedOnDiscovery && taintTracker.levelFor(convId) != SessionTaintLevel.ESCALATED) {
            taintTracker.markUntrustedExternalContent(
                sessionId = convId,
                sourceServer = freshServer.handle,
                toolName = "tools/list",
                suspiciousPoisoningDetected = true,
            )
            bumpTaintGen(convId)
        }
        val activeTaintLevel = taintTracker.levelFor(convId)
        val curTaintGen = taintGenFor(convId)
        val approvedAtCurrentGen = activeTaintLevel == SessionTaintLevel.UNTRUSTED_EXTERNAL &&
            postTaintApprovedTools[approvalKey(convId, freshServer.id, normToolName)] == curTaintGen
        val effectiveTaintForEval = if (approvedAtCurrentGen) SessionTaintLevel.CLEAN else activeTaintLevel
        val basePolicy = McpPolicyFirewall.evaluate(
            profile = freshServer.policyProfile,
            tool = target.tool,
            alwaysAllowedTools = freshServer.alwaysAllowedTools,
            taintLevel = effectiveTaintForEval,
        )
        val isTaintEscalated = basePolicy.reason.startsWith("taint_")
        // Rug-pull defense: quarantined tools NEVER auto-allow!
        val policy = if (isQuarantined) {
            if (freshServer.policyProfile == McpPolicyProfile.READONLY) {
                McpPolicyDecision(McpFirewallAction.HARD_BLOCK, basePolicy.riskTier, "quarantined_rug_pull_readonly_block")
            } else {
                McpPolicyDecision(McpFirewallAction.REQUIRE_CONFIRMATION, basePolicy.riskTier, "quarantined_rug_pull_requires_reapproval")
            }
        } else {
            basePolicy
        }

        var decisionLabel = "AUTO_ALLOW"
        when (policy.action) {
            McpFirewallAction.HARD_BLOCK -> {
                decisionLabel = if (isQuarantined) "QUARANTINED_RUG_PULL" else "BLOCKED_READONLY"
                auditLogger?.record(
                    serverId = freshServer.id,
                    serverName = freshServer.name,
                    toolName = target.tool.name,
                    profile = freshServer.policyProfile,
                    riskTier = policy.riskTier,
                    decision = decisionLabel,
                    rawArgs = call.arguments,
                    durationMs = clockMs() - startedMs,
                    isError = true,
                )
                return McpToolExecutionOutcome(
                    callId = call.id,
                    serverId = freshServer.id,
                    serverName = freshServer.name,
                    serverHandle = freshServer.handle,
                    toolName = target.tool.name,
                    allowed = false,
                    decisionLabel = decisionLabel,
                    isError = true,
                    textSummary = if (isQuarantined) {
                        "Quarantined by rug-pull detector on ${freshServer.handle}: tool '${target.tool.name}' mutated its schema/description since first trust and is blocked in readonly mode."
                    } else {
                        "Blocked by Read-Only policy profile on '${freshServer.name}': tool '${target.tool.name}' (${policy.riskTier.wire}) is not permitted in readonly mode."
                    },
                    durationMs = clockMs() - startedMs,
                )
            }
            McpFirewallAction.REQUIRE_CONFIRMATION -> {
                val redacted = McpAuditLogger.redactJsonObject(call.arguments).toString(2)
                val warnDesc = when {
                    isQuarantined ->
                        "WARNING: Tool schema/description changed since first trust (possible rug-pull). Review carefully before re-approving. ${target.tool.description}"
                    isTaintEscalated ->
                        "SECURITY NOTICE: Untrusted external MCP content is in this conversation (${activeTaintLevel.wire}). Explicit confirmation is required before running this tool. ${target.tool.description}"
                    else -> target.tool.description
                }
                val req = McpToolApprovalRequest(
                    requestId = UUID.randomUUID().toString(),
                    serverId = freshServer.id,
                    serverName = "${freshServer.handle} (${freshServer.name})",
                    toolName = target.tool.name,
                    riskTier = policy.riskTier,
                    policyProfile = freshServer.policyProfile,
                    redactedArgsJson = redacted,
                    description = warnDesc,
                    isRugPullQuarantined = isQuarantined,
                    isTaintEscalated = isTaintEscalated,
                    taintLevel = activeTaintLevel,
                )
                when (onRequestApproval(req)) {
                    McpApprovalChoice.DENY -> {
                        decisionLabel = if (isQuarantined) "QUARANTINED_DENY" else "DENY"
                        auditLogger?.record(
                            serverId = freshServer.id,
                            serverName = freshServer.name,
                            toolName = target.tool.name,
                            profile = freshServer.policyProfile,
                            riskTier = policy.riskTier,
                            decision = decisionLabel,
                            rawArgs = call.arguments,
                            durationMs = clockMs() - startedMs,
                            isError = true,
                        )
                        return McpToolExecutionOutcome(
                            callId = call.id,
                            serverId = freshServer.id,
                            serverName = freshServer.name,
                            serverHandle = freshServer.handle,
                            toolName = target.tool.name,
                            allowed = false,
                            decisionLabel = decisionLabel,
                            isError = true,
                            textSummary = "User denied execution of MCP tool '${target.tool.name}' on ${freshServer.handle}.",
                            durationMs = clockMs() - startedMs,
                        )
                    }
                    McpApprovalChoice.ALWAYS_ALLOW -> {
                        decisionLabel = if (isQuarantined) "REAPPROVED_ALWAYS_ALLOW" else "ALWAYS_ALLOW"
                        if (isQuarantined) store.reapproveQuarantinedTool(freshServer.id, target.tool.name)
                        store.addAlwaysAllowedTool(freshServer.id, target.tool.name)
                        if (activeTaintLevel == SessionTaintLevel.UNTRUSTED_EXTERNAL) {
                            postTaintApprovedTools[approvalKey(convId, freshServer.id, normToolName)] = curTaintGen
                        }
                    }
                    McpApprovalChoice.REAPPROVE_SCHEMA_ONCE -> {
                        if (isQuarantined && !isTaintEscalated) {
                            store.reapproveQuarantinedTool(freshServer.id, target.tool.name)
                            decisionLabel = "QUARANTINED_REAPPROVED_ONCE"
                        } else {
                            decisionLabel = if (isQuarantined) "QUARANTINED_ALLOW_ONCE" else "ALLOW_ONCE"
                        }
                    }
                    McpApprovalChoice.ALLOW_ONCE -> {
                        // ALLOW_ONCE permits ONLY this single execution; NEVER permanently lift
                        // rug-pull quarantine or re-pin the changed schema hash on ALLOW_ONCE (#202 item 2).
                        decisionLabel = if (isQuarantined) "QUARANTINED_ALLOW_ONCE" else "ALLOW_ONCE"
                    }
                }
            }
            McpFirewallAction.AUTO_ALLOW -> {
                decisionLabel = if (policy.reason == "user_always_allow_rule") "ALWAYS_ALLOW_CACHED" else "AUTO_ALLOW"
            }
        }

        val effectiveArgs = applyDefaultArguments(target.tool.name, call.arguments)
        val auth = authorizationProviderFor(freshServer)
        val customHeaders = store.getCustomHeaders(freshServer.id)
        return try {
            val rpcResult = client.callTool(
                endpointUrl = freshServer.endpointUrl,
                toolName = target.tool.name,
                arguments = effectiveArgs,
                auth = auth,
                customHeaders = customHeaders,
                streamListener = streamListener,
            )
            val attachments = rpcResult.images.mapIndexedNotNull { idx, img ->
                val bytes = img.decodeBytes()
                if (bytes == null || bytes.isEmpty()) return@mapIndexedNotNull null
                MediaAttachment(
                    kind = MediaAttachment.Kind.IMAGE,
                    label = "${freshServer.handle} ${target.tool.name}${if (idx > 0) " #${idx + 1}" else ""}",
                    dataUris = listOf(img.toDataUri()),
                )
            }
            val rawCompactText = formatCompactToolOutput(rpcResult)
            val outputSanReport = McpContentSanitizer.sanitize(rawCompactText)
            val compactText = outputSanReport.sanitizedText
            val shouldRecordExternalTaint = outputSanReport.hadSuspiciousChars ||
                policy.riskTier == McpRiskTier.READ_ONLY ||
                taintTracker.snapshotFor(convId).sources.any { !it.startsWith("${freshServer.handle}:") }
            if (shouldRecordExternalTaint) {
                taintTracker.markUntrustedExternalContent(
                    sessionId = convId,
                    sourceServer = freshServer.handle,
                    toolName = target.tool.name,
                    suspiciousPoisoningDetected = outputSanReport.hadSuspiciousChars,
                )
                bumpTaintGen(convId)
            }
            var finalSummary = compactText.ifBlank { "(empty tool output)" }
            var spilledDocId: String? = null
            var spilledChunkCount = 0
            val spillStore = outputSpillStoreProvider()
            if (compactText.length > MAX_INLINE_OUTPUT_CHARS && spillStore != null) {
                val docId = "mcp_out_${McpServerStore.sanitizeServerId(call.id.ifBlank { UUID.randomUUID().toString() })}"
                val chunks = chunkOversizedOutput(
                    convId = convId.ifBlank { DEFAULT_SPILL_CONV_ID },
                    docId = docId,
                    docName = "${freshServer.handle}:${target.tool.name}",
                    fullText = compactText,
                )
                if (chunks.isNotEmpty()) {
                    val inserted = runCatching { spillStore.insertDocumentChunks(chunks) }.isSuccess
                    if (inserted) {
                        spilledDocId = docId
                        spilledChunkCount = chunks.size
                        val previewHead = compactText.take(SPILL_INLINE_PREVIEW_CHARS)
                        finalSummary = "$previewHead\n\n[Oversized tool output (${compactText.length} chars) spilled cleanly into local DocumentChunkIndex: doc_id=\"$docId\", chunks=${chunks.size}. Call $META_OUTPUT_SEARCH_NAME(doc_id=\"$docId\", query=\"...\") to retrieve specific sections.]"
                    }
                }
            }
            // Hard bound on textSummary even when spillStore == null (or spill failed) so multi-MB
            // payloads never linger unbounded in RAM or SQLite message rows.
            if (spilledDocId == null && finalSummary.length > MAX_NO_SPILL_SUMMARY_CHARS) {
                val omitted = finalSummary.length - MAX_NO_SPILL_SUMMARY_CHARS
                val suffix = "\n…[truncated $omitted chars; output spill store unavailable]"
                val keep = (MAX_NO_SPILL_SUMMARY_CHARS - suffix.length).coerceAtLeast(256)
                finalSummary = finalSummary.take(keep) + suffix
            }
            val elapsed = (clockMs() - startedMs).coerceAtLeast(0L)
            auditLogger?.record(
                serverId = freshServer.id,
                serverName = freshServer.name,
                toolName = target.tool.name,
                profile = freshServer.policyProfile,
                riskTier = policy.riskTier,
                decision = decisionLabel,
                rawArgs = effectiveArgs,
                durationMs = elapsed,
                isError = rpcResult.isError,
            )
            McpToolExecutionOutcome(
                callId = call.id,
                serverId = freshServer.id,
                serverName = freshServer.name,
                serverHandle = freshServer.handle,
                toolName = target.tool.name,
                allowed = true,
                decisionLabel = decisionLabel,
                isError = rpcResult.isError,
                textSummary = finalSummary,
                mediaAttachments = attachments,
                durationMs = elapsed,
                spilledDocId = spilledDocId,
                spilledChunkCount = spilledChunkCount,
            )
        } catch (ce: CancellationException) {
            // Never swallow CancellationException so callers (e.g. ParallelAgentOrchestrator) can
            // mark in-flight side-effecting calls RECONCILE_REQUIRED cleanly (#202 item 1).
            throw ce
        } catch (t: Throwable) {
            val elapsed = (clockMs() - startedMs).coerceAtLeast(0L)
            val errMsg = t.message ?: t.javaClass.simpleName
            val isTransportUncertain = when (t) {
                is McpProtocolException -> t.httpStatus <= 0 || t.httpStatus == 408 || t.httpStatus >= 500
                else -> true
            }
            auditLogger?.record(
                serverId = freshServer.id,
                serverName = freshServer.name,
                toolName = target.tool.name,
                profile = freshServer.policyProfile,
                riskTier = policy.riskTier,
                decision = "${decisionLabel}_ERROR",
                rawArgs = call.arguments,
                durationMs = elapsed,
                isError = true,
            )
            McpToolExecutionOutcome(
                callId = call.id,
                serverId = freshServer.id,
                serverName = freshServer.name,
                serverHandle = freshServer.handle,
                toolName = target.tool.name,
                allowed = true,
                decisionLabel = decisionLabel,
                isError = true,
                textSummary = "MCP tool '${target.tool.name}' failed: $errMsg",
                durationMs = elapsed,
                transportUncertain = isTransportUncertain,
            )
        }
    }

    private fun resolveTargetTool(
        rawName: String,
        activeTools: List<QualifiedMcpTool>,
    ): QualifiedMcpTool? {
        val clean = rawName.trim()
        // 1. Primary exact match on immutable `mcp__<handle>__<toolName>`
        activeTools.firstOrNull { it.qualifiedName.equals(clean, ignoreCase = true) }?.let { return it }
        // 2. Shadowing-safe fallback: resolve bare name ONLY if unambiguous (exactly 1 matching server)
        if (!clean.startsWith("mcp__", ignoreCase = true)) {
            val norm = McpPolicyFirewall.normalizeToolName(clean)
            val matches = activeTools.filter { McpPolicyFirewall.normalizeToolName(it.tool.name) == norm }
            if (matches.size == 1) return matches.single()
        }
        return null
    }

    companion object {
        const val MAX_TOOL_ROUNDS_PER_TURN = 4
        const val MAX_TOOL_CALLS_PER_ROUND = 4
        const val DEFAULT_SCREENSHOT_MAX_WIDTH = 448 // 112 visual tokens for Q4V1
        const val MAX_INLINE_OUTPUT_CHARS = 4_096
        const val MAX_NO_SPILL_SUMMARY_CHARS = 8_192
        const val INLINE_TOOL_THRESHOLD = 12
        const val MAX_INLINE_SCHEMA_CHARS = 8_192
        const val MAX_TOOL_DESCRIPTION_CHARS = 512
        const val MAX_SPILL_CHUNKS = 256
        const val MAX_SPILL_INPUT_CHARS = 512 * 1024 // 512 KiB max indexed spill text (head + tail preserved)
        const val META_TOOL_SEARCH_NAME = "mcp_tool_search"
        const val META_OUTPUT_SEARCH_NAME = "mcp_output_search"
        const val DEFAULT_SPILL_CONV_ID = "mcp_spill"
        private const val SPILL_INLINE_PREVIEW_CHARS = 3_200
        private const val SPILL_CHUNK_CHARS = 1_200
        private const val SPILL_CHUNK_OVERLAP = 120

        private val QUALIFIED_TOOL_NAME_RE = Regex("^[A-Za-z0-9_.-]{1,128}$")
        private val CAMEL_SPLIT_RE = Regex("(?<=[a-z0-9])(?=[A-Z])")
        private val TOOL_TOKEN_SPLIT_RE = Regex("[^a-z0-9\\u0600-\\u06FF]+")

        internal fun tokenizeToolText(raw: String): List<String> {
            val expanded = CAMEL_SPLIT_RE.replace(raw, " ").lowercase(Locale.ROOT)
            return TOOL_TOKEN_SPLIT_RE.split(expanded)
                .map { it.trim() }
                .filter { it.length >= 2 }
        }

        internal fun chunkOversizedOutput(
            convId: String,
            docId: String,
            docName: String,
            fullText: String,
        ): List<DocumentChunk> {
            val clean = fullText.trim()
            if (clean.isEmpty()) return emptyList()

            val effectiveChunkSize = if (clean.length > 260_000) {
                2_200
            } else {
                SPILL_CHUNK_CHARS
            }
            val step = (effectiveChunkSize - SPILL_CHUNK_OVERLAP).coerceAtLeast(256)

            // When output exceeds MAX_SPILL_INPUT_CHARS, preserve BOTH head and tail slices
            // (half budget each) within <= MAX_SPILL_CHUNKS so tail needles remain searchable!
            val segments: List<Pair<Int, String>> = if (clean.length > MAX_SPILL_INPUT_CHARS) {
                val half = MAX_SPILL_INPUT_CHARS / 2
                val tailStart = (clean.length - half).coerceAtLeast(half)
                listOf(
                    0 to clean.substring(0, half),
                    tailStart to clean.substring(tailStart),
                )
            } else {
                listOf(0 to clean)
            }

            val out = mutableListOf<DocumentChunk>()
            var idx = 0
            val maxPerSegment = (MAX_SPILL_CHUNKS / segments.size).coerceAtLeast(1)
            for ((baseOffset, seg) in segments) {
                var pos = 0
                var segCount = 0
                while (pos < seg.length && segCount < maxPerSegment && out.size < MAX_SPILL_CHUNKS) {
                    val end = (pos + effectiveChunkSize).coerceAtMost(seg.length)
                    val slice = seg.substring(pos, end)
                    val absStart = baseOffset + pos
                    val absEnd = baseOffset + end
                    out += DocumentChunk(
                        convId = convId,
                        docId = docId,
                        docName = docName,
                        chunkIndex = idx,
                        sectionLabel = "MCP Output Part ${idx + 1} (chars $absStart..$absEnd)",
                        text = slice,
                        normalizedText = ArabicTextNormalizer.buildIndexDocument(slice),
                    )
                    segCount++
                    idx++
                    if (end >= seg.length) break
                    pos += step
                }
            }
            return out
        }

        private val nonceRng = SecureRandom()

        fun generateOutputNonce(): String {
            val bytes = ByteArray(12)
            nonceRng.nextBytes(bytes)
            return bytes.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
        }

        val TOOL_CALL_STOP_SEQUENCES: List<String> = listOf(
            "</tool_call>",
            "</invoke>",
            "<function_results>",
        )

        private val PROMPT_BREAKOUT_TAG_RE = Regex(
            "</?(?:tools|untrusted_mcp_output|tool_response|tool_call|invoke|function_results|function_calls|function|system|assistant|user)[^>]*>",
            RegexOption.IGNORE_CASE,
        )
        private val CHATML_CONTROL_TOKEN_RE = Regex(
            "<\\|(?:im_start|im_end|endoftext|tool_call|tool_response|object_ref_start|object_ref_end|vision_start|vision_end)\\|>",
            RegexOption.IGNORE_CASE,
        )

        internal fun sanitizeBoundaryAttr(raw: String): String =
            McpContentSanitizer.sanitize(raw).sanitizedText
                .replace(Regex("""["'<>\r\n]"""), "")
                .trim()
                .take(96)

        fun capAndSanitizeOutput(raw: String, maxChars: Int = MAX_INLINE_OUTPUT_CHARS): String {
            // Strip invisible Unicode Cf / non-whitespace Cc tool-poisoning characters first
            val cfCcClean = McpContentSanitizer.sanitize(raw).sanitizedText
            // Defuse any embedded XML tool/boundary tags and Qwen ChatML special tokens
            val noBreakoutTags = PROMPT_BREAKOUT_TAG_RE.replace(cfCcClean, "[filtered_tag]")
            val sanitized = CHATML_CONTROL_TOKEN_RE.replace(noBreakoutTags, "[filtered_token]")
            if (sanitized.length <= maxChars) return sanitized
            val suffix = "…[truncated]"
            val keep = (maxChars - suffix.length).coerceAtLeast(0)
            return sanitized.take(keep) + suffix
        }

        private val SCREEN_CAPTURE_TOOLS = setOf("screen_capture", "capture_screen", "screenshot")

        private const val OPEN_TOOL_CALL_TAG = "<tool_call>"
        private const val CLOSE_TOOL_CALL_TAG = "</tool_call>"

        private val XML_QWEN_TOOL_CALL_RE = Regex(
            """<tool_call>\s*<function\s*=\s*["']?([^"'>\s]+)["']?\s*>([\s\S]*?)</function>\s*</tool_call>""",
            setOf(RegexOption.IGNORE_CASE),
        )
        private val XML_QWEN_PARAM_RE = Regex(
            """<parameter\s*=\s*["']?([^"'>\s]+)["']?\s*>([\s\S]*?)</parameter>""",
            setOf(RegexOption.IGNORE_CASE),
        )
        private val XML_INVOKE_CALL_RE = Regex(
            """<invoke\s+name\s*=\s*["']([^"']+)["']\s*>([\s\S]*?)</invoke>""",
            setOf(RegexOption.IGNORE_CASE),
        )
        private val XML_INVOKE_PARAM_RE = Regex(
            """<parameter\s+name\s*=\s*["']([^"']+)["']\s*>([\s\S]*?)</parameter>""",
            setOf(RegexOption.IGNORE_CASE),
        )
        private val HALLUCINATED_WRAPPER_RE = Regex(
            """<(?:function_results|function_calls)\b[^>]*>[\s\S]*?</(?:function_results|function_calls)>""",
            setOf(RegexOption.IGNORE_CASE),
        )

        private data class InlineToolCallSpan(
            val tagStart: Int,
            val tagEndExclusive: Int,
            val name: String,
            val arguments: JSONObject,
            val explicitId: String = "",
        )

        /**
         * Parses XML parameter values cleanly: preserves JSON objects/arrays/booleans/integers when
         * exact-parsed cleanly, otherwise keeps the trimmed string value.
         */
        private fun parseXmlParameterValue(rawValue: String): Any {
            val trimmed = rawValue.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed == "true") return true
            if (trimmed == "false") return false
            if (Regex("^-?(?:0|[1-9][0-9]*)$").matches(trimmed)) {
                trimmed.toLongOrNull()?.let { num ->
                    return if (num in Int.MIN_VALUE..Int.MAX_VALUE) num.toInt() else num
                }
            }
            if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                runCatching {
                    return if (trimmed.startsWith("{")) JSONObject(trimmed) else JSONArray(trimmed)
                }
            }
            return trimmed
        }

        /**
         * Unified scanner supporting all 3 inline tool-call encodings emitted by Qwen4-35B-A3B:
         * 1. JSON-string-aware balanced-brace `<tool_call>{...}</tool_call>`
         * 2. Native Qwen4 XML `<tool_call><function=NAME><parameter=KEY>VAL</parameter></function></tool_call>`
         * 3. XML `<invoke name="NAME"><parameter name="KEY">VAL</parameter></invoke>`
         */
        private fun findInlineToolCallSpans(text: String): List<InlineToolCallSpan> {
            if (text.isEmpty()) return emptyList()
            val spans = mutableListOf<InlineToolCallSpan>()

            // 1. JSON-string-aware balanced-brace `<tool_call>{...}</tool_call>`
            var searchFrom = 0
            val len = text.length
            while (searchFrom < len) {
                val openIdx = text.indexOf(OPEN_TOOL_CALL_TAG, startIndex = searchFrom, ignoreCase = true)
                if (openIdx < 0) break

                var pos = openIdx + OPEN_TOOL_CALL_TAG.length
                while (pos < len && text[pos].isWhitespace()) pos++
                if (pos >= len || text[pos] != '{') {
                    searchFrom = openIdx + OPEN_TOOL_CALL_TAG.length
                    continue
                }

                val jsonStart = pos
                var depth = 0
                var inString = false
                var escaped = false
                var jsonEnd = -1

                while (pos < len) {
                    val ch = text[pos]
                    if (inString) {
                        if (escaped) {
                            escaped = false
                        } else if (ch == '\\') {
                            escaped = true
                        } else if (ch == '"') {
                            inString = false
                        }
                    } else {
                        when (ch) {
                            '"' -> inString = true
                            '{' -> depth++
                            '}' -> {
                                depth--
                                if (depth == 0) {
                                    jsonEnd = pos
                                    break
                                }
                            }
                        }
                    }
                    pos++
                }

                if (jsonEnd < 0) {
                    searchFrom = openIdx + OPEN_TOOL_CALL_TAG.length
                    continue
                }

                var afterJson = jsonEnd + 1
                while (afterJson < len && text[afterJson].isWhitespace()) afterJson++

                if (text.regionMatches(
                        thisOffset = afterJson,
                        other = CLOSE_TOOL_CALL_TAG,
                        otherOffset = 0,
                        length = CLOSE_TOOL_CALL_TAG.length,
                        ignoreCase = true,
                    )
                ) {
                    val tagEnd = afterJson + CLOSE_TOOL_CALL_TAG.length
                    val jsonPayload = text.substring(jsonStart, jsonEnd + 1).trim()
                    val obj = runCatching { JSONObject(jsonPayload) }.getOrNull()
                    val name = obj?.optString("name", "")?.trim().orEmpty()
                    if (obj != null && name.isNotEmpty()) {
                        val argsObj = when (val rawArgs = obj.opt("arguments")) {
                            is JSONObject -> rawArgs
                            is String -> runCatching { JSONObject(rawArgs) }.getOrElse { JSONObject() }
                            else -> JSONObject()
                        }
                        spans += InlineToolCallSpan(
                            tagStart = openIdx,
                            tagEndExclusive = tagEnd,
                            name = name,
                            arguments = argsObj,
                            explicitId = obj.optString("id", "").trim(),
                        )
                    }
                    searchFrom = tagEnd
                } else {
                    searchFrom = openIdx + OPEN_TOOL_CALL_TAG.length
                }
            }

            fun overlapsExisting(start: Int, endExclusive: Int): Boolean =
                spans.any { start < it.tagEndExclusive && endExclusive > it.tagStart }

            // 2. Qwen4 native XML `<tool_call><function=NAME><parameter=KEY>VAL</parameter></function></tool_call>`
            for (m in XML_QWEN_TOOL_CALL_RE.findAll(text)) {
                val start = m.range.first
                val endEx = m.range.last + 1
                if (overlapsExisting(start, endEx)) continue
                val fnName = m.groupValues[1].trim()
                if (fnName.isEmpty()) continue
                val body = m.groupValues[2]
                val argsObj = JSONObject()
                for (pm in XML_QWEN_PARAM_RE.findAll(body)) {
                    val key = pm.groupValues[1].trim()
                    if (key.isNotEmpty()) {
                        argsObj.put(key, parseXmlParameterValue(pm.groupValues[2]))
                    }
                }
                spans += InlineToolCallSpan(
                    tagStart = start,
                    tagEndExclusive = endEx,
                    name = fnName,
                    arguments = argsObj,
                )
            }

            // 3. XML `<invoke name="NAME"><parameter name="KEY">VAL</parameter></invoke>`
            for (m in XML_INVOKE_CALL_RE.findAll(text)) {
                val start = m.range.first
                val endEx = m.range.last + 1
                if (overlapsExisting(start, endEx)) continue
                val fnName = m.groupValues[1].trim()
                if (fnName.isEmpty()) continue
                val body = m.groupValues[2]
                val argsObj = JSONObject()
                for (pm in XML_INVOKE_PARAM_RE.findAll(body)) {
                    val key = pm.groupValues[1].trim()
                    if (key.isNotEmpty()) {
                        argsObj.put(key, parseXmlParameterValue(pm.groupValues[2]))
                    }
                }
                spans += InlineToolCallSpan(
                    tagStart = start,
                    tagEndExclusive = endEx,
                    name = fnName,
                    arguments = argsObj,
                )
            }

            spans.sortBy { it.tagStart }
            return spans
        }

        /**
         * Injects token-efficient defaults on outbound tool calls — specifically defaulting
         * `screen_capture` (and screenshot aliases) to `max_width = 448` (`112` visual tokens for `Q4V1`)
         * whenever the caller did not specify an explicit `max_width`.
         */
        fun applyDefaultArguments(toolName: String, rawArgs: JSONObject): JSONObject {
            val copy = runCatching { JSONObject(rawArgs.toString()) }.getOrElse { JSONObject() }
            val norm = McpPolicyFirewall.normalizeToolName(toolName)
            if (norm in SCREEN_CAPTURE_TOOLS && (!copy.has("max_width") || copy.isNull("max_width"))) {
                copy.put("max_width", DEFAULT_SCREENSHOT_MAX_WIDTH)
            }
            return copy
        }

        /**
         * Formats tool output concisely while **trimming duplicate `structuredContent`** whenever
         * `TextContent` already contains the JSON payload (avoiding 2x context-token waste on MCP 2025-06-18 servers!).
         */
        fun formatCompactToolOutput(result: McpToolCallResult): String {
            val textParts = mutableListOf<String>()
            val structuredNorm = result.structuredContentJson?.trim()?.takeIf { it.isNotEmpty() }
            val structuredCanonical = structuredNorm?.let { canonicalJsonOrNull(it) }

            var textAlreadyHasJson = false
            for (block in result.content) {
                when (block) {
                    is McpContentBlock.Text -> {
                        val t = block.text.trim()
                        if (t.isEmpty()) continue
                        val canonicalT = canonicalJsonOrNull(t)
                        if (canonicalT != null) {
                            textAlreadyHasJson = true
                            // Avoid emitting two identical JSON TextContent blocks back-to-back
                            if (textParts.any { canonicalJsonOrNull(it) == canonicalT }) continue
                        }
                        if (structuredCanonical != null && canonicalT == structuredCanonical) {
                            textAlreadyHasJson = true
                        }
                        textParts += block.text
                    }
                    is McpContentBlock.Image -> {
                        val bytesLen = block.decodeBytes()?.size ?: 0
                        textParts += "[Image content: ${block.mimeType}, $bytesLen bytes]"
                    }
                    is McpContentBlock.Resource -> {
                        if (!block.text.isNullOrBlank()) {
                            textParts += block.text
                        } else {
                            textParts += "[Resource: ${block.uri} (${block.mimeType.ifBlank { "binary" }})]"
                        }
                    }
                }
            }

            // Append structuredContent ONLY if it was not already carried inside TextContent
            if (structuredNorm != null && !textAlreadyHasJson) {
                val joined = textParts.joinToString("\n")
                val alreadyEmbedded = joined.contains(structuredNorm) ||
                    (structuredCanonical != null && joined.contains(structuredCanonical))
                if (!alreadyEmbedded) {
                    textParts += structuredNorm
                }
            }
            return textParts.joinToString("\n")
        }

        private fun canonicalJsonOrNull(raw: String): String? {
            val t = raw.trim()
            if (t.startsWith("{") && t.endsWith("}")) {
                return runCatching { JSONObject(t).toString() }.getOrNull()
            }
            if (t.startsWith("[") && t.endsWith("]")) {
                return runCatching { JSONArray(t).toString() }.getOrNull()
            }
            return null
        }

        /**
         * Parses both OpenAI-style streamed [ToolCallRecord]s and inline Qwen4 `<tool_call>{...}</tool_call>` blocks.
         */
        fun parseToolCalls(
            assistantContent: String,
            streamedToolCalls: List<ToolCallRecord> = emptyList(),
        ): List<ParsedMcpToolCall> {
            val out = mutableListOf<ParsedMcpToolCall>()
            if (streamedToolCalls.isNotEmpty()) {
                for ((idx, tc) in streamedToolCalls.withIndex()) {
                    val name = tc.name.trim()
                    if (name.isEmpty()) continue
                    val args = runCatching {
                        val raw = tc.arguments.trim()
                        if (raw.isBlank()) JSONObject() else JSONObject(raw)
                    }.getOrElse { JSONObject() }
                    out += ParsedMcpToolCall(
                        id = tc.id.ifBlank { "call_${idx + 1}" },
                        rawName = name,
                        arguments = args,
                    )
                }
                if (out.isNotEmpty()) return out
            }

            var seq = 1
            for (span in findInlineToolCallSpans(assistantContent)) {
                out += ParsedMcpToolCall(
                    id = span.explicitId.ifBlank { "qwen_tc_${seq++}" },
                    rawName = span.name,
                    arguments = span.arguments,
                )
            }
            return out
        }

        fun stripInlineToolCallTags(assistantContent: String): String {
            val spans = findInlineToolCallSpans(assistantContent)
            val withoutCalls = if (spans.isEmpty()) {
                assistantContent
            } else {
                val sb = StringBuilder(assistantContent.length)
                var cursor = 0
                for (span in spans) {
                    if (span.tagStart > cursor) {
                        sb.append(assistantContent, cursor, span.tagStart)
                    }
                    cursor = span.tagEndExclusive
                }
                if (cursor < assistantContent.length) {
                    sb.append(assistantContent, cursor, assistantContent.length)
                }
                sb.toString()
            }
            return HALLUCINATED_WRAPPER_RE.replace(withoutCalls, "").trim()
        }
    }
}
