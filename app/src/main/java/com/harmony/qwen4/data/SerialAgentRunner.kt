// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageHandoffLeasePolicy
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.LlmRole
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.StageDirective
import com.harmony.qwen4.ui.HtmlArtifactImageBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Strictly serial single-NPU multi-agent orchestrator (`1` active local NPU specialist at a time,
 * parent awaits, shared byte-identical L0 system prefix for `Q4PC` prefix-cache reuse, `+0 B` extra RAM).
 *
 * Supports:
 * - [AgentMode.WEB_SEARCH]: dual-engine hybrid search (Tavily primary -> DuckDuckGo fallback) + cited synthesis
 * - [AgentMode.DEEP_RESEARCH]: Planner sub-queries -> parallel hybrid search -> page/extract reader -> brief
 * - [AgentMode.SERIAL_TEAM]: `Planner -> Builder -> Independent Critic` (strictly offline by default;
 *   optionally web-grounded when user has explicitly enabled Web Research consent, preserving exact
 *   sticky L0 system prefix + shared post-L0 `[Web Evidence]` KV prefix across all 3 passes!)
 * - Single pasted-URL grounding via [prepareSingleUrlRead] (with automatic Tavily Extract SPA fallback)
 */
object SerialAgentRunner {

    const val SUBSTEP_TIMEOUT_MS = 45_000L
    const val SUBSTEP_MAX_WALL_CLOCK_MS = 180_000L

    private val PLANNER_REFUSAL_RE = Regex(
        """(?i)(?:\bi\s+(?:can'?t|cannot|am\s+unable|don'?t\s+have\s+access|do\s+not\s+have\s+access)\b|\bi'?m\s+(?:unable|sorry)\b|\bas\s+an?\s+(?:ai|language\s+model)\b|\bno\s+(?:internet|web|real[\s-]*time)\s+access\b|\bcannot\s+(?:browse|search|access)\b|لا\s+أستطيع|لا\s+يمكنني\s+الوصول|عذر[ااً]\s+لا)""",
    )
    private val THINK_BLOCK_RE = Regex("""(?is)<think>.*?</think>""")

    internal data class SubstepCollectResult(
        val text: String,
        val timedOut: Boolean = false,
        val failed: Boolean = false,
        val errorMessage: String = "",
    )

    /**
     * Immutable L0 system prefix shared across consecutive serial specialist calls so Harmony's
     * sticky `Q4PC` prefix cache stays hot with zero extra RAM overhead.
     */
    const val SHARED_AGENT_PREFIX =
        "You are Qwen4 running locally on-device inside Harmony. Be accurate, concise, grounded in provided evidence, and never fabricate citations or facts."

    data class PreparedAgentTurn(
        val wireMessages: List<WireChatMessage>,
        val sources: List<WebSource>,
        val finalSteps: List<AgentStep>,
        val summaryLabel: String,
        val activeProvider: String = "",
        val providerNotice: String = "",
    )

    data class SerialTeamPrompts(
        val stickySystemPrompt: String,
        val sharedContextPrefix: String,
        val plannerMessages: List<WireChatMessage>,
        val builderMessages: (plan: String) -> List<WireChatMessage>,
        val criticMessages: (plan: String, draft: String) -> List<WireChatMessage>,
        val criticMessagesWithVerification: (plan: String, draft: String, verifySources: List<WebSource>) -> List<WireChatMessage>,
    )

    fun formatDateIso(nowMs: Long = System.currentTimeMillis()): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(Date(nowMs))
    }

    fun formatCount(count: Int, singular: String, plural: String): String =
        if (count == 1) "1 $singular" else "$count $plural"

    fun formatPlannedQueriesTitle(queryCount: Int): String =
        "Planned ${formatCount(queryCount, "query", "queries")}"

    fun formatReadPagesProgress(readCount: Int, totalCount: Int, providerLabel: String): String {
        val unit = if (readCount == 1 && totalCount == 1) "page" else "pages"
        return "Read $readCount/$totalCount $unit ($providerLabel)"
    }

    /**
     * Extracts 1..`maxQueries` focused search queries from the Planner agent's output,
     * rejecting LLM refusals / apologies (`#50`) and falling back deterministically to a clean
     * keyword query preserving exact repo/identifier tokens (e.g. `midhatn/harmony-android`).
     */
    fun parseSubQueriesFromPlan(
        raw: String,
        fallbackPrompt: String,
        maxQueries: Int = 3,
    ): List<String> {
        val bound = maxQueries.coerceIn(1, 5)
        val stripped = THINK_BLOCK_RE.replace(raw, "\n")
        val parsed = stripped.lines()
            .map { line ->
                line.trim()
                    .replace(Regex("^[-*•]\\s*"), "")
                    .replace(Regex("^\\d+[.)]\\s*"), "")
                    .replace(Regex("(?i)^query\\s*\\d*:\\s*"), "")
                    .trim('"', '\'', '`', ' ')
            }
            .filter { line ->
                line.length in 4..120 &&
                    !line.startsWith("#") &&
                    !line.endsWith(":") &&
                    !PLANNER_REFUSAL_RE.containsMatchIn(line) &&
                    !line.startsWith("Note:", ignoreCase = true) &&
                    !line.startsWith("Here are", ignoreCase = true)
            }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(bound)
        if (parsed.isNotEmpty()) return parsed

        val fallback = fallbackPrompt
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(120)
        return if (fallback.isNotEmpty()) listOf(fallback) else emptyList()
    }

    /**
     * Formats a compact, deterministic `[Web Evidence]` block anchored immediately AFTER the
     * immutable L0 system prefix in Serial Team passes so Builder & Critic inherit a 100% KV hit.
     */
    fun formatWebEvidenceBlock(
        sources: List<WebSource>,
        header: String = "[Web Evidence]",
        maxBodyCharsPerSource: Int = 900,
    ): String {
        if (sources.isEmpty()) return ""
        return buildString {
            appendLine(header)
            for (src in sources) {
                val provSuffix = if (src.provider.isNotBlank()) " · ${src.provider}" else ""
                appendLine("[${src.index}] ${src.title} (${src.domain}$provSuffix)")
                appendLine("URL: ${src.url}")
                val body = src.extractedText.ifBlank { src.snippet }.take(maxBodyCharsPerSource).trim()
                if (body.isNotBlank()) {
                    appendLine("Evidence: $body")
                }
            }
        }.trim()
    }

    /**
     * Builds the grounded synthesis wire messages for [AgentMode.WEB_SEARCH],
     * [AgentMode.DEEP_RESEARCH], or single-URL reading with inline `[1]..[N]` citation rules.
     */
    fun buildGroundedResearchMessages(
        userPrompt: String,
        sources: List<WebSource>,
        dateIso: String = formatDateIso(),
        baseDirective: String = "",
        isDeepResearch: Boolean = false,
        providerError: String = "",
    ): List<WireChatMessage> {
        val sys = buildString {
            appendLine(SHARED_AGENT_PREFIX)
            appendLine("Today's date is $dateIso.")
            if (isDeepResearch) {
                appendLine("Write a well-structured executive research brief with clear headings, key takeaways, and inline numeric citations like [1], [2].")
            } else {
                appendLine("Answer clearly and directly using the retrieved web sources below, citing facts inline with [1], [2], etc.")
            }
            appendLine("If the sources do not cover a detail, state that transparently instead of guessing.")
            if (baseDirective.isNotBlank()) {
                appendLine()
                append(baseDirective.trim())
            }
        }

        val userBlock = buildString {
            appendLine("User question:")
            appendLine(userPrompt.trim())
            appendLine()
            if (sources.isEmpty()) {
                if (providerError.isNotBlank()) {
                    appendLine("Web search notice: $providerError")
                }
                appendLine("No external web pages could be fetched (offline or unreachable). Answer transparently from your offline knowledge and note that live sources were unavailable.")
            } else {
                appendLine("Retrieved Web Sources:")
                for (src in sources) {
                    appendLine("[${src.index}] ${src.title} (${src.domain})")
                    if (src.provider.isNotBlank()) {
                        appendLine("Provider: ${src.provider}")
                    }
                    appendLine("URL: ${src.url}")
                    val body = src.extractedText.ifBlank { src.snippet }.take(2200)
                    if (body.isNotBlank()) {
                        appendLine("Content: $body")
                    }
                    appendLine()
                }
            }
            val freshnessNote = WebSearchFreshness.buildFreshnessGuardrail(
                dateIso = dateIso,
                window = WebSearchFreshness.detect(userPrompt),
            )
            if (freshnessNote.isNotEmpty()) {
                appendLine(freshnessNote)
            }
        }

        return listOf(
            WireChatMessage(role = "system", content = sys.trim()),
            WireChatMessage(role = "user", content = userBlock.trim()),
        )
    }

    /**
     * Builds sequential `Planner -> Builder -> Independent Critic` prompts with:
     * 1. **Byte-identical sticky L0 system prompt** across all 3 passes (ZERO L0 mutation -> hot `Q4PC` cache!)
     * 2. **Post-L0 shared context prefix** (`Request` + optional `[Web Evidence]`) anchored identically
     *    at the start of every specialist's user message so Builder & Critic reuse Planner's KV prefix!
     * 3. **Tail-appended Critic verification evidence** (never mutates `L0 + [Web Evidence] + Plan + Draft`).
     */
    fun buildSerialTeamPrompts(
        userPrompt: String,
        baseDirective: String = "",
        groundingSources: List<WebSource> = emptyList(),
    ): SerialTeamPrompts {
        val stickySystem = buildString {
            append(SHARED_AGENT_PREFIX)
            append("\nYou operate sequentially as Planner, Builder, and Independent Critic in strict single-pass turns. Follow only the active role instruction at the end of the prompt.")
            if (baseDirective.isNotBlank()) {
                append("\n\n")
                append(baseDirective.trim())
            }
        }

        val evidenceBlock = formatWebEvidenceBlock(groundingSources, header = "[Web Evidence]")
        val sharedContextPrefix = buildString {
            append("Original Request:\n")
            append(userPrompt.trim())
            if (evidenceBlock.isNotBlank()) {
                append("\n\n")
                append(evidenceBlock)
            }
        }
        val citeRule = if (groundingSources.isNotEmpty()) {
            " Cite retrieved [Web Evidence] inline with [1], [2], etc."
        } else {
            ""
        }

        val plannerMsgs = listOf(
            WireChatMessage(role = "system", content = stickySystem),
            WireChatMessage(
                role = "user",
                content = "$sharedContextPrefix\n\nActive Role: Planner.\nCreate a concise 3–5 bullet execution plan and list critical edge cases or traps to avoid.$citeRule",
            ),
        )

        val builderFn: (String) -> List<WireChatMessage> = { plan ->
            listOf(
                WireChatMessage(role = "system", content = stickySystem),
                WireChatMessage(
                    role = "user",
                    content = "$sharedContextPrefix\n\nExecution Plan:\n${plan.trim()}\n\nActive Role: Builder & Analyst.\nProduce a thorough, accurate draft solution following the plan.$citeRule",
                ),
            )
        }

        val criticWithVerifyFn: (String, String, List<WebSource>) -> List<WireChatMessage> = { plan, draft, verifySources ->
            val verifyBlock = formatWebEvidenceBlock(verifySources, header = "[Critic Verification Evidence]", maxBodyCharsPerSource = 700)
            val tailVerify = if (verifyBlock.isNotBlank()) "\n\n$verifyBlock" else ""
            val criticCiteRule = if (groundingSources.isNotEmpty() || verifySources.isNotEmpty()) {
                " Keep inline numeric citations [1], [2] accurate against the evidence."
            } else {
                ""
            }
            listOf(
                WireChatMessage(role = "system", content = stickySystem),
                WireChatMessage(
                    role = "user",
                    content = "$sharedContextPrefix\n\nExecution Plan:\n${plan.trim()}\n\nBuilder Draft:\n${draft.trim()}$tailVerify\n\nActive Role: Independent Critic & Final Editor.\nAudit the Builder Draft objectively for bugs, logical gaps, contradictions, or unsupported claims, then output ONLY the polished, verified final answer directly to the user.$criticCiteRule",
                ),
            )
        }

        return SerialTeamPrompts(
            stickySystemPrompt = stickySystem,
            sharedContextPrefix = sharedContextPrefix,
            plannerMessages = plannerMsgs,
            builderMessages = builderFn,
            criticMessages = { plan, draft -> criticWithVerifyFn(plan, draft, emptyList()) },
            criticMessagesWithVerification = criticWithVerifyFn,
        )
    }

    /**
     * Runs a bounded, abort-safe single-NPU specialist sub-step using an **inactivity/stall timeout**
     * (`timeoutMs` resets on every streamed token, up to `maxWallClockMs = 180 s`) and preserves
     * partial accumulated tokens on timeout instead of discarding them (`#49`).
     */
    internal suspend fun collectCompletionDetailed(
        api: HarmonyApiClient,
        endpoint: EndpointConfig,
        model: String,
        messages: List<WireChatMessage>,
        maxTokens: Int = 768,
        timeoutMs: Long = SUBSTEP_TIMEOUT_MS,
        maxWallClockMs: Long = maxOf(timeoutMs * 4L, SUBSTEP_MAX_WALL_CLOCK_MS),
    ): SubstepCollectResult {
        val buf = StringBuilder()
        val stallMs = timeoutMs.coerceAtLeast(1_000L)
        val ceilingMs = maxWallClockMs.coerceAtLeast(stallMs)
        val startedMs = System.currentTimeMillis()
        val events = Channel<ChatStreamEvent>(capacity = Channel.UNLIMITED)
        return try {
            coroutineScope {
                val producer = launch {
                    try {
                        api.streamChatCompletion(
                            endpoint = endpoint,
                            model = model,
                            messages = messages,
                            reasoningEffort = ThinkingMode.FAST.wireEffort,
                            maxTokens = maxTokens,
                            thinkingBudget = 0,
                        ).collect { ev ->
                            events.trySend(ev)
                        }
                    } finally {
                        events.close()
                    }
                }
                try {
                    while (true) {
                        val elapsed = System.currentTimeMillis() - startedMs
                        val remainingWall = ceilingMs - elapsed
                        if (remainingWall <= 0L) {
                            producer.cancel()
                            return@coroutineScope SubstepCollectResult(
                                text = buf.toString().trim(),
                                timedOut = true,
                                errorMessage = "Sub-step reached ${ceilingMs / 1000L}s ceiling",
                            )
                        }
                        val waitMs = minOf(stallMs, remainingWall)
                        val received = try {
                            withTimeout(waitMs) { events.receiveCatching() }
                        } catch (_: TimeoutCancellationException) {
                            producer.cancel()
                            return@coroutineScope SubstepCollectResult(
                                text = buf.toString().trim(),
                                timedOut = true,
                                errorMessage = "Sub-step stalled for ${stallMs / 1000L}s",
                            )
                        }
                        if (received.isClosed) break
                        when (val ev = received.getOrNull()) {
                            is ChatStreamEvent.ContentDelta -> buf.append(ev.text)
                            is ChatStreamEvent.Error -> {
                                producer.cancel()
                                return@coroutineScope SubstepCollectResult(
                                    text = buf.toString().trim(),
                                    failed = true,
                                    errorMessage = ev.message,
                                )
                            }
                            else -> Unit
                        }
                    }
                    SubstepCollectResult(text = buf.toString().trim())
                } finally {
                    producer.cancel()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SubstepCollectResult(
                text = buf.toString().trim(),
                failed = true,
                errorMessage = t.message ?: t.javaClass.simpleName,
            )
        }
    }

    /**
     * Runs a bounded, abort-safe single-NPU specialist sub-step using an inactivity/stall timeout
     * while preserving partial output cleanly (`#49`).
     */
    suspend fun collectCompletionText(
        api: HarmonyApiClient,
        endpoint: EndpointConfig,
        model: String,
        messages: List<WireChatMessage>,
        maxTokens: Int = 768,
        timeoutMs: Long = SUBSTEP_TIMEOUT_MS,
    ): String = collectCompletionDetailed(
        api = api,
        endpoint = endpoint,
        model = model,
        messages = messages,
        maxTokens = maxTokens,
        timeoutMs = timeoutMs,
    ).text

    suspend fun prepareWebSearch(
        userPrompt: String,
        customSearchEndpoint: String,
        baseDirective: String,
        searchProvider: WebSearchProvider = WebSearchProvider.AUTO,
        tavilyApiKey: String = "",
        tavilySearchDepth: String = HarmonyPreferences.DEFAULT_TAVILY_SEARCH_DEPTH,
        jsMarkdownReaderEnabled: Boolean = false,
        isOffline: Boolean = false,
        onStepsUpdate: (List<AgentStep>, List<WebSource>) -> Unit,
    ): PreparedAgentTurn {
        val startedMs = System.currentTimeMillis()
        val dateIso = formatDateIso(startedMs)
        val steps = mutableListOf(
            AgentStep("search", "Searching web", userPrompt.take(64), AgentStepStatus.RUNNING),
            AgentStep("read", "Reading top sources", "", AgentStepStatus.PENDING),
            AgentStep("synth", "Writing cited answer", "", AgentStepStatus.PENDING),
        )
        onStepsUpdate(steps.toList(), emptyList())

        if (isOffline) {
            val offlineMsg = "Offline — no internet connection"
            steps[0] = steps[0].copy(title = offlineMsg, detail = "Answering locally on-device", status = AgentStepStatus.FAILED)
            steps[1] = steps[1].copy(title = "Skipped page fetch (offline)", detail = "", status = AgentStepStatus.FAILED)
            steps[2] = steps[2].copy(status = AgentStepStatus.RUNNING)
            onStepsUpdate(steps.toList(), emptyList())
            val wire = buildGroundedResearchMessages(
                userPrompt = userPrompt,
                sources = emptyList(),
                dateIso = dateIso,
                baseDirective = baseDirective,
                isDeepResearch = false,
                providerError = offlineMsg,
            )
            return PreparedAgentTurn(
                wireMessages = wire,
                sources = emptyList(),
                finalSteps = steps.map { if (it.id == "synth") it.copy(status = AgentStepStatus.DONE) else it },
                summaryLabel = offlineMsg,
                activeProvider = WebResearchEngine.PROVIDER_DUCKDUCKGO,
                providerNotice = offlineMsg,
            )
        }

        val query = userPrompt.replace(Regex("\\s+"), " ").trim().take(160)
        val outcome = WebResearchEngine.searchHybrid(
            query = query,
            provider = searchProvider,
            tavilyApiKey = tavilyApiKey,
            tavilySearchDepth = "basic",
            maxResults = 5,
            chunksPerSource = 2,
            customSearchEndpoint = customSearchEndpoint,
        )
        val rawSources = outcome.sources
        val provLabel = outcome.activeProvider.ifBlank { WebResearchEngine.PROVIDER_DUCKDUCKGO }
        steps[0] = steps[0].copy(
            title = if (rawSources.isNotEmpty()) {
                "Found ${formatCount(rawSources.size, "source", "sources")} ($provLabel)"
            } else {
                outcome.errorMessage.ifBlank { "No live web results" }
            },
            detail = outcome.notice.ifBlank { rawSources.joinToString(" · ") { it.domain }.take(80) },
            status = if (rawSources.isNotEmpty()) AgentStepStatus.DONE else AgentStepStatus.FAILED,
        )
        steps[1] = steps[1].copy(
            status = AgentStepStatus.RUNNING,
            detail = "Reading ${formatCount(minOf(4, rawSources.size), "page", "pages")}…",
        )
        onStepsUpdate(steps.toList(), rawSources)

        val allowExtract = searchProvider != WebSearchProvider.DUCKDUCKGO && tavilyApiKey.isNotBlank()
        val fetched = if (rawSources.isNotEmpty()) {
            WebResearchEngine.fetchPagesParallel(
                sources = rawSources,
                maxPages = 4,
                maxCharsPerPage = 2200,
                tavilyApiKey = tavilyApiKey,
                query = query,
                allowTavilyExtractFallback = allowExtract,
                jsMarkdownReaderEnabled = jsMarkdownReaderEnabled,
            )
        } else {
            emptyList()
        }
        steps[1] = steps[1].copy(
            title = "Read ${formatCount(fetched.size, "page", "pages")} ($provLabel)",
            detail = fetched.joinToString(", ") { it.domain }.take(80),
            status = if (fetched.isNotEmpty()) AgentStepStatus.DONE else AgentStepStatus.FAILED,
        )
        steps[2] = steps[2].copy(status = AgentStepStatus.RUNNING)
        onStepsUpdate(steps.toList(), fetched)

        val wire = buildGroundedResearchMessages(
            userPrompt = userPrompt,
            sources = fetched,
            dateIso = dateIso,
            baseDirective = baseDirective,
            isDeepResearch = false,
            providerError = outcome.errorMessage,
        )
        val elapsedSec = ((System.currentTimeMillis() - startedMs) / 1000.0).coerceAtLeast(0.1)
        val summary = String.format(
            Locale.US,
            "Searched %s (%s) · %.1fs",
            formatCount(fetched.size, "source", "sources"),
            provLabel,
            elapsedSec,
        )
        return PreparedAgentTurn(
            wireMessages = wire,
            sources = fetched,
            finalSteps = steps.map { if (it.id == "synth") it.copy(status = AgentStepStatus.DONE) else it },
            summaryLabel = summary,
            activeProvider = provLabel,
            providerNotice = outcome.notice.ifBlank { outcome.errorMessage },
        )
    }

    suspend fun prepareDeepResearch(
        userPrompt: String,
        api: HarmonyApiClient,
        endpoint: EndpointConfig,
        model: String,
        customSearchEndpoint: String,
        baseDirective: String,
        searchProvider: WebSearchProvider = WebSearchProvider.AUTO,
        tavilyApiKey: String = "",
        tavilySearchDepth: String = HarmonyPreferences.DEFAULT_TAVILY_SEARCH_DEPTH,
        jsMarkdownReaderEnabled: Boolean = false,
        isOffline: Boolean = false,
        onStepsUpdate: (List<AgentStep>, List<WebSource>) -> Unit,
    ): PreparedAgentTurn {
        val startedMs = System.currentTimeMillis()
        val dateIso = formatDateIso(startedMs)
        val steps = mutableListOf(
            AgentStep("plan", "Planning research queries", "", AgentStepStatus.RUNNING),
            AgentStep("search", "Searching multiple angles", "", AgentStepStatus.PENDING),
            AgentStep("read", "Reading source pages", "", AgentStepStatus.PENDING),
            AgentStep("synth", "Synthesizing executive brief", "", AgentStepStatus.PENDING),
        )
        onStepsUpdate(steps.toList(), emptyList())

        if (isOffline) {
            val offlineMsg = "Offline — no internet connection"
            steps[0] = steps[0].copy(title = offlineMsg, detail = "Answering locally on-device", status = AgentStepStatus.FAILED)
            steps[1] = steps[1].copy(title = "Skipped web search (offline)", status = AgentStepStatus.FAILED)
            steps[2] = steps[2].copy(title = "Skipped page fetch (offline)", status = AgentStepStatus.FAILED)
            steps[3] = steps[3].copy(status = AgentStepStatus.RUNNING)
            onStepsUpdate(steps.toList(), emptyList())
            val wire = buildGroundedResearchMessages(
                userPrompt = userPrompt,
                sources = emptyList(),
                dateIso = dateIso,
                baseDirective = baseDirective,
                isDeepResearch = true,
                providerError = offlineMsg,
            )
            return PreparedAgentTurn(
                wireMessages = wire,
                sources = emptyList(),
                finalSteps = steps.map { if (it.id == "synth") it.copy(status = AgentStepStatus.DONE) else it },
                summaryLabel = offlineMsg,
                activeProvider = WebResearchEngine.PROVIDER_DUCKDUCKGO,
                providerNotice = offlineMsg,
            )
        }

        if (endpoint.mode == EndpointMode.DEMO_REPLAY) {
            val setupMsg = "No local model loaded — Guided Preview mode"
            steps[0] = steps[0].copy(
                title = setupMsg,
                detail = "Download Core AI or connect a Custom HTTPS endpoint to run Deep Research",
                status = AgentStepStatus.FAILED,
            )
            steps[1] = steps[1].copy(title = "Skipped web search (no model loaded)", status = AgentStepStatus.FAILED)
            steps[2] = steps[2].copy(title = "Skipped page fetch (no model loaded)", status = AgentStepStatus.FAILED)
            steps[3] = steps[3].copy(title = "Guided setup ready", status = AgentStepStatus.DONE)
            onStepsUpdate(steps.toList(), emptyList())
            val wire = listOf(WireChatMessage(role = "user", content = userPrompt.trim()))
            return PreparedAgentTurn(
                wireMessages = wire,
                sources = emptyList(),
                finalSteps = steps.toList(),
                summaryLabel = setupMsg,
                activeProvider = WebResearchEngine.PROVIDER_DUCKDUCKGO,
                providerNotice = setupMsg,
            )
        }

        // Step 1: Isolated Planner sub-step (1 active NPU worker)
        // Explicitly tell the model Harmony executes the queries externally so it never outputs a web-access refusal (#50).
        val rawPlan = try {
            val planMsgs = listOf(
                WireChatMessage(
                    role = "system",
                    content = "$SHARED_AGENT_PREFIX\nToday's date is $dateIso. You are a search-query planner: Harmony's external search tool will execute the queries you write, so NEVER refuse or say you cannot browse the web. Output ONLY 2 to 3 concise keyword search queries, one per line, with no numbering or commentary.",
                ),
                WireChatMessage(role = "user", content = userPrompt.trim()),
            )
            collectCompletionText(api, endpoint, model, planMsgs, maxTokens = 160)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ""
        }
        val subQueries = parseSubQueriesFromPlan(rawPlan, fallbackPrompt = userPrompt, maxQueries = 3)
        steps[0] = steps[0].copy(
            title = formatPlannedQueriesTitle(subQueries.size),
            detail = subQueries.joinToString(" | ").take(90),
            status = AgentStepStatus.DONE,
        )
        steps[1] = steps[1].copy(status = AgentStepStatus.RUNNING)
        onStepsUpdate(steps.toList(), emptyList())

        // Step 2: Parallel multi-query hybrid web search (pure I/O while NPU rests)
        val outcomes = coroutineScope {
            subQueries.map { q ->
                async {
                    WebResearchEngine.searchHybrid(
                        query = q,
                        provider = searchProvider,
                        tavilyApiKey = tavilyApiKey,
                        tavilySearchDepth = tavilySearchDepth,
                        maxResults = 5,
                        chunksPerSource = 3,
                        customSearchEndpoint = customSearchEndpoint,
                    )
                }
            }.awaitAll()
        }
        val uniqueSources = WebResearchEngine.deduplicateSources(outcomes.flatMap { it.sources }, maxResults = 6)
        val provLabel = outcomes.firstOrNull { it.sources.isNotEmpty() }?.activeProvider
            ?: outcomes.firstOrNull()?.activeProvider
            ?: WebResearchEngine.PROVIDER_DUCKDUCKGO
        val notice = outcomes.firstNotNullOfOrNull { it.notice.takeIf(String::isNotBlank) }.orEmpty()
        val errMsg = outcomes.firstNotNullOfOrNull { it.errorMessage.takeIf(String::isNotBlank) }.orEmpty()

        steps[1] = steps[1].copy(
            title = if (uniqueSources.isNotEmpty()) {
                "Found ${formatCount(uniqueSources.size, "unique source", "unique sources")} ($provLabel)"
            } else {
                errMsg.ifBlank { "No live web results" }
            },
            detail = notice.ifBlank { uniqueSources.joinToString(" · ") { it.domain }.take(90) },
            status = if (uniqueSources.isNotEmpty()) AgentStepStatus.DONE else AgentStepStatus.FAILED,
        )
        steps[2] = steps[2].copy(
            status = AgentStepStatus.RUNNING,
            detail = "Reading ${formatCount(minOf(5, uniqueSources.size), "page", "pages")}…",
        )
        onStepsUpdate(steps.toList(), uniqueSources)

        // Step 3: Parallel page reader + automatic Tavily Extract fallback for JS-heavy pages
        val allowExtract = searchProvider != WebSearchProvider.DUCKDUCKGO && tavilyApiKey.isNotBlank()
        val readSources = if (uniqueSources.isNotEmpty()) {
            WebResearchEngine.fetchPagesParallel(
                sources = uniqueSources,
                maxPages = 5,
                maxCharsPerPage = 2200,
                tavilyApiKey = tavilyApiKey,
                query = userPrompt,
                allowTavilyExtractFallback = allowExtract,
                jsMarkdownReaderEnabled = jsMarkdownReaderEnabled,
            )
        } else {
            emptyList()
        }
        steps[2] = steps[2].copy(
            title = formatReadPagesProgress(readSources.size, uniqueSources.size, provLabel),
            detail = readSources.joinToString(", ") { it.domain }.take(90),
            status = if (readSources.isNotEmpty()) AgentStepStatus.DONE else AgentStepStatus.FAILED,
        )
        steps[3] = steps[3].copy(status = AgentStepStatus.RUNNING)
        onStepsUpdate(steps.toList(), readSources)

        val wire = buildGroundedResearchMessages(
            userPrompt = userPrompt,
            sources = readSources,
            dateIso = dateIso,
            baseDirective = baseDirective,
            isDeepResearch = true,
            providerError = errMsg,
        )
        val elapsedSec = ((System.currentTimeMillis() - startedMs) / 1000.0).coerceAtLeast(0.1)
        val summary = String.format(
            Locale.US,
            "Researched %s (%s) · %.1fs",
            formatCount(readSources.size, "source", "sources"),
            provLabel,
            elapsedSec,
        )
        return PreparedAgentTurn(
            wireMessages = wire,
            sources = readSources,
            finalSteps = steps.map { if (it.id == "synth") it.copy(status = AgentStepStatus.DONE) else it },
            summaryLabel = summary,
            activeProvider = provLabel,
            providerNotice = notice.ifBlank { errMsg },
        )
    }

    /**
     * Runs `Planner -> Builder -> Independent Critic` serially on the single local NPU.
     *
     * - **Strict privacy gate:** Stays 100% offline whenever `webSearchAllowed == false`
     *   (i.e. whenever Web Research consent is OFF or the user disabled `/team` web access).
     * - **Sticky `Q4PC` L0 prefix preservation:** When `webSearchAllowed == true`, runs 1 targeted
     *   hybrid search before Pass 1 and anchors `[Web Evidence]` immediately after the immutable
     *   L0 system prompt so Builder (0 network calls) and Critic inherit a 100% KV cache hit.
     */
    suspend fun prepareSerialTeam(
        userPrompt: String,
        api: HarmonyApiClient,
        endpoint: EndpointConfig,
        model: String,
        baseDirective: String,
        webSearchAllowed: Boolean = false,
        searchProvider: WebSearchProvider = WebSearchProvider.AUTO,
        tavilyApiKey: String = "",
        tavilySearchDepth: String = HarmonyPreferences.DEFAULT_TAVILY_SEARCH_DEPTH,
        customSearchEndpoint: String = "",
        jsMarkdownReaderEnabled: Boolean = false,
        searchExecutor: suspend (String, Int, Int) -> HybridSearchOutcome = { q, maxRes, chunks ->
            WebResearchEngine.searchHybrid(
                query = q,
                provider = searchProvider,
                tavilyApiKey = tavilyApiKey,
                tavilySearchDepth = "basic",
                maxResults = maxRes,
                chunksPerSource = chunks,
                customSearchEndpoint = customSearchEndpoint,
            )
        },
        onStepsUpdate: (List<AgentStep>, List<WebSource>) -> Unit,
    ): PreparedAgentTurn {
        val startedMs = System.currentTimeMillis()
        val steps = mutableListOf<AgentStep>()
        if (webSearchAllowed) {
            steps += AgentStep("ground", "Web-Grounded · Searching evidence", userPrompt.take(64), AgentStepStatus.RUNNING)
        }
        steps += AgentStep(
            id = "planner",
            title = if (webSearchAllowed) "Planner · Grounded outline" else "Planner (Offline) · Outlining approach",
            detail = "",
            status = if (webSearchAllowed) AgentStepStatus.PENDING else AgentStepStatus.RUNNING,
        )
        steps += AgentStep("builder", "Builder · Drafting solution", "", AgentStepStatus.PENDING)
        steps += AgentStep("critic", "Critic · Verifying & polishing", "", AgentStepStatus.PENDING)
        onStepsUpdate(steps.toList(), emptyList())

        if (endpoint.mode == EndpointMode.DEMO_REPLAY) {
            val setupMsg = "No local model loaded — Guided Preview mode"
            for (i in steps.indices) {
                steps[i] = when (steps[i].id) {
                    "ground" -> steps[i].copy(
                        title = "Skipped web search (no model loaded)",
                        status = AgentStepStatus.FAILED,
                    )
                    "planner" -> steps[i].copy(
                        title = setupMsg,
                        detail = "Download Core AI or connect a Custom HTTPS endpoint to run Agent Team",
                        status = AgentStepStatus.FAILED,
                    )
                    "builder" -> steps[i].copy(
                        title = "Skipped Builder (no model loaded)",
                        status = AgentStepStatus.FAILED,
                    )
                    else -> steps[i].copy(
                        title = "Guided setup ready",
                        status = AgentStepStatus.DONE,
                    )
                }
            }
            onStepsUpdate(steps.toList(), emptyList())
            val wire = listOf(WireChatMessage(role = "user", content = userPrompt.trim()))
            return PreparedAgentTurn(
                wireMessages = wire,
                sources = emptyList(),
                finalSteps = steps.toList(),
                summaryLabel = setupMsg,
                activeProvider = "",
                providerNotice = setupMsg,
            )
        }

        var groundingSources: List<WebSource> = emptyList()
        var activeProvider = ""
        var providerNotice = ""

        if (webSearchAllowed) {
            val query = userPrompt.replace(Regex("\\s+"), " ").trim().take(160)
            val outcome = try {
                searchExecutor(query, 5, 2)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                HybridSearchOutcome(emptyList(), WebResearchEngine.PROVIDER_DUCKDUCKGO)
            }
            val rawGrounded = outcome.sources
            // If sources lack rich extracted text (e.g. DuckDuckGo/SearXNG snippets), read top 2 pages cleanly
            groundingSources = if (rawGrounded.isNotEmpty() && rawGrounded.any { it.extractedText.length < 220 }) {
                try {
                    WebResearchEngine.fetchPagesParallel(
                        sources = rawGrounded,
                        maxPages = 2,
                        maxCharsPerPage = 1600,
                        tavilyApiKey = tavilyApiKey,
                        query = query,
                        allowTavilyExtractFallback = searchProvider != WebSearchProvider.DUCKDUCKGO && tavilyApiKey.isNotBlank(),
                        jsMarkdownReaderEnabled = jsMarkdownReaderEnabled,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    rawGrounded
                }
            } else {
                rawGrounded
            }
            activeProvider = outcome.activeProvider.ifBlank { WebResearchEngine.PROVIDER_DUCKDUCKGO }
            providerNotice = outcome.notice.ifBlank { outcome.errorMessage }

            val idx = steps.indexOfFirst { it.id == "ground" }
            if (idx >= 0) {
                steps[idx] = steps[idx].copy(
                    title = if (groundingSources.isNotEmpty()) {
                        "Web-Grounded ($activeProvider) · ${formatCount(groundingSources.size, "source", "sources")}"
                    } else {
                        "Web-Grounded ($activeProvider) · Offline fallback"
                    },
                    detail = providerNotice.ifBlank { groundingSources.joinToString(" · ") { it.domain }.take(80) },
                    status = if (groundingSources.isNotEmpty()) AgentStepStatus.DONE else AgentStepStatus.FAILED,
                )
            }
            val pIdx = steps.indexOfFirst { it.id == "planner" }
            if (pIdx >= 0) steps[pIdx] = steps[pIdx].copy(status = AgentStepStatus.RUNNING)
            onStepsUpdate(steps.toList(), groundingSources)
        }

        val prompts = buildSerialTeamPrompts(
            userPrompt = userPrompt,
            baseDirective = baseDirective,
            groundingSources = groundingSources,
        )

        // Step 1: Planner specialist (1 active NPU worker, sticky L0 + post-L0 [Web Evidence])
        val planRes = collectCompletionDetailed(api, endpoint, model, prompts.plannerMessages, maxTokens = 768)
        val planSucceeded = planRes.text.isNotBlank() && !planRes.failed
        val plan = planRes.text.ifBlank { "- Understand requirements\n- Implement clean solution\n- Verify edge cases" }
        val pIdx = steps.indexOfFirst { it.id == "planner" }
        if (pIdx >= 0) {
            steps[pIdx] = steps[pIdx].copy(
                title = when {
                    planRes.timedOut && planRes.text.isNotBlank() -> "Planner · Partial outline"
                    !planSucceeded -> "Planner · Fallback outline"
                    else -> "Planner · Outline ready"
                },
                detail = plan.lines().firstOrNull { it.isNotBlank() }?.take(80).orEmpty(),
                status = if (planSucceeded) AgentStepStatus.DONE else AgentStepStatus.FAILED,
            )
        }
        val bIdx = steps.indexOfFirst { it.id == "builder" }
        if (bIdx >= 0) steps[bIdx] = steps[bIdx].copy(status = AgentStepStatus.RUNNING)
        onStepsUpdate(steps.toList(), groundingSources)

        // Step 2: Builder specialist (100% offline NPU pass reusing cached L0 + [Web Evidence] + Plan)
        // Preserve partial tokens on stall/timeout & NEVER show fake green "Draft complete" when empty (#49)!
        val draftRes = collectCompletionDetailed(api, endpoint, model, prompts.builderMessages(plan), maxTokens = 2048)
        val builderHadRealDraft = draftRes.text.isNotBlank()
        val draft = if (builderHadRealDraft) {
            draftRes.text
        } else {
            "[Builder did not produce a draft (${draftRes.errorMessage.ifBlank { "no output" }}); please synthesize the complete solution directly from the Original Request and Execution Plan.]"
        }
        if (bIdx >= 0) {
            steps[bIdx] = when {
                !builderHadRealDraft -> steps[bIdx].copy(
                    title = if (draftRes.timedOut) "Builder · Timed out" else "Builder · Failed",
                    detail = draftRes.errorMessage.ifBlank { "No draft produced; Critic synthesizing directly" }.take(80),
                    status = AgentStepStatus.FAILED,
                )
                draftRes.timedOut -> steps[bIdx].copy(
                    title = "Builder · Partial draft (timed out)",
                    detail = "${formatCount(draftRes.text.length, "char", "chars")} preserved",
                    status = AgentStepStatus.FAILED,
                )
                else -> steps[bIdx].copy(
                    title = "Builder · Draft complete",
                    detail = "${formatCount(draftRes.text.length, "char", "chars")} drafted",
                    status = AgentStepStatus.DONE,
                )
            }
        }
        val cIdx = steps.indexOfFirst { it.id == "critic" }
        if (cIdx >= 0) steps[cIdx] = steps[cIdx].copy(status = AgentStepStatus.RUNNING)
        onStepsUpdate(steps.toList(), groundingSources)

        // Step 3: Critic — optional single tail verification query ONLY when webSearchAllowed & initial evidence sparse
        var allSources = groundingSources
        var verifySources: List<WebSource> = emptyList()
        if (webSearchAllowed && groundingSources.size < 2 && tavilySearchDepth.equals("advanced", ignoreCase = true)) {
            val verifyQuery = parseSubQueriesFromPlan(plan, fallbackPrompt = userPrompt, maxQueries = 1).firstOrNull().orEmpty()
            if (verifyQuery.isNotBlank()) {
                val verifyOutcome = try {
                    searchExecutor(verifyQuery, 3, 2)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (verifyOutcome != null && verifyOutcome.sources.isNotEmpty()) {
                    val combined = WebResearchEngine.deduplicateSources(groundingSources + verifyOutcome.sources, maxResults = 6)
                    val existingUrls = groundingSources.map { it.url.lowercase() }.toSet()
                    verifySources = combined.filter { it.url.lowercase() !in existingUrls }
                    allSources = combined
                    if (activeProvider.isBlank()) activeProvider = verifyOutcome.activeProvider
                    onStepsUpdate(steps.toList(), allSources)
                }
            }
        }

        val criticWire = prompts.criticMessagesWithVerification(plan, draft, verifySources)
        val elapsedSec = ((System.currentTimeMillis() - startedMs) / 1000.0).coerceAtLeast(0.1)
        val summary = if (webSearchAllowed && allSources.isNotEmpty()) {
            String.format(
                Locale.US,
                "Agent Team · Web-Grounded (%s) · %s · %.1fs",
                activeProvider.ifBlank { WebResearchEngine.PROVIDER_DUCKDUCKGO },
                formatCount(allSources.size, "source", "sources"),
                elapsedSec,
            )
        } else {
            String.format(Locale.US, "Agent Team (Offline) · 3 steps · %.1fs", elapsedSec)
        }
        return PreparedAgentTurn(
            wireMessages = criticWire,
            sources = allSources,
            finalSteps = steps.map { if (it.id == "critic") it.copy(status = AgentStepStatus.DONE) else it },
            summaryLabel = summary,
            activeProvider = activeProvider,
            providerNotice = providerNotice,
        )
    }

    suspend fun prepareSingleUrlRead(
        userPrompt: String,
        url: String,
        baseDirective: String,
        searchProvider: WebSearchProvider = WebSearchProvider.AUTO,
        tavilyApiKey: String = "",
        jsMarkdownReaderEnabled: Boolean = false,
        isOffline: Boolean = false,
        onStepsUpdate: (List<AgentStep>, List<WebSource>) -> Unit,
    ): PreparedAgentTurn {
        val startedMs = System.currentTimeMillis()
        val domain = WebResearchEngine.domainFromUrl(url)
        val steps = mutableListOf(
            AgentStep("read_url", "Reading $domain", url.take(72), AgentStepStatus.RUNNING),
            AgentStep("synth", "Answering from link", "", AgentStepStatus.PENDING),
        )
        onStepsUpdate(steps.toList(), emptyList())

        if (isOffline) {
            val offlineMsg = "Offline — no internet connection"
            steps[0] = steps[0].copy(title = offlineMsg, detail = "Cannot fetch $domain while offline", status = AgentStepStatus.FAILED)
            steps[1] = steps[1].copy(status = AgentStepStatus.RUNNING)
            onStepsUpdate(steps.toList(), emptyList())
            val wire = buildGroundedResearchMessages(
                userPrompt = userPrompt,
                sources = emptyList(),
                dateIso = formatDateIso(startedMs),
                baseDirective = baseDirective,
                isDeepResearch = false,
                providerError = offlineMsg,
            )
            return PreparedAgentTurn(
                wireMessages = wire,
                sources = emptyList(),
                finalSteps = steps.map { if (it.id == "synth") it.copy(status = AgentStepStatus.DONE) else it },
                summaryLabel = offlineMsg,
                activeProvider = "",
                providerNotice = offlineMsg,
            )
        }

        val allowExtract = searchProvider != WebSearchProvider.DUCKDUCKGO && tavilyApiKey.isNotBlank()
        val source = WebResearchEngine.fetchSingleUrlSource(
            rawUrl = url,
            tavilyApiKey = tavilyApiKey,
            query = userPrompt,
            allowTavilyExtractFallback = allowExtract,
            jsMarkdownReaderEnabled = jsMarkdownReaderEnabled,
        )
        val sources = listOfNotNull(source)
        val provSuffix = source?.provider?.takeIf(String::isNotBlank)?.let { " ($it)" }.orEmpty()
        steps[0] = steps[0].copy(
            title = if (source != null) "Read ${source.domain}$provSuffix" else "Could not fetch $domain",
            detail = source?.title?.take(80).orEmpty(),
            status = if (source != null) AgentStepStatus.DONE else AgentStepStatus.FAILED,
        )
        steps[1] = steps[1].copy(status = AgentStepStatus.RUNNING)
        onStepsUpdate(steps.toList(), sources)

        val wire = buildGroundedResearchMessages(
            userPrompt = userPrompt,
            sources = sources,
            dateIso = formatDateIso(startedMs),
            baseDirective = baseDirective,
            isDeepResearch = false,
        )
        val elapsedSec = ((System.currentTimeMillis() - startedMs) / 1000.0).coerceAtLeast(0.1)
        val summary = if (source != null) {
            String.format(Locale.US, "Read %s%s · %.1fs", source.domain, provSuffix, elapsedSec)
        } else {
            "Link unreachable"
        }
        return PreparedAgentTurn(
            wireMessages = wire,
            sources = sources,
            finalSteps = steps.map { if (it.id == "synth") it.copy(status = AgentStepStatus.DONE) else it },
            summaryLabel = summary,
            activeProvider = source?.provider.orEmpty(),
        )
    }

    // ---- Unified HardwareLeaseScheduler Pipeline Factories (#1074 / #1076) ----

    /**
     * Expresses [AgentMode.WEB_SEARCH] as composable [AgentStage]s (`NetworkCpuStage -> LlmStage`)
     * running on [HardwareLeaseScheduler] with zero NPU handoff overhead.
     */
    fun buildWebSearchPipeline(
        baseDirective: String = "",
        searchSources: suspend (query: String) -> List<WebSource>,
    ): List<AgentStage> = listOf(
        AgentStage.NetworkCpuStage(
            stageId = "web_search_fetch",
            stepTitleEn = "Searching the web…",
            stepTitleAr = "جاري البحث في الويب…",
            execute = { bb, sink ->
                sink.onProgress(bb.userPrompt.take(72), 0.35f, null)
                bb.sources = searchSources(bb.userPrompt)
                sink.onProgress(formatCount(bb.sources.size, "source", "sources"), 1.0f, null)
                StageDirective.Continue
            },
        ),
        AgentStage.LlmStage(
            stageId = "web_search_synth",
            stepTitleEn = "Synthesizing cited answer…",
            stepTitleAr = "جاري صياغة الإجابة مع المصادر…",
            role = LlmRole.BUILDER,
            buildMessages = { bb ->
                buildGroundedResearchMessages(
                    userPrompt = bb.userPrompt,
                    sources = bb.sources,
                    baseDirective = baseDirective,
                    isDeepResearch = false,
                )
            },
            onComplete = { bb, out ->
                bb.finalReplyContent = out
                StageDirective.Continue
            },
        ),
    )

    /**
     * Expresses [AgentMode.DEEP_RESEARCH] as composable [AgentStage]s (`PLANNER -> WEB_RESEARCH -> BUILDER`).
     */
    fun buildDeepResearchPipeline(
        baseDirective: String = "",
        searchQueries: suspend (List<String>) -> List<WebSource>,
    ): List<AgentStage> = listOf(
        AgentStage.LlmStage(
            stageId = "deep_research_planner",
            stepTitleEn = "Planning research queries…",
            stepTitleAr = "جاري تخطيط استعلامات البحث…",
            role = LlmRole.PLANNER,
            buildMessages = { bb ->
                listOf(
                    WireChatMessage(role = "system", content = SHARED_AGENT_PREFIX),
                    WireChatMessage(
                        role = "user",
                        content = "Output 2–3 concise web search queries (one per line) to thoroughly research:\n${bb.userPrompt}",
                    ),
                )
            },
            onComplete = { bb, out ->
                bb.planText = out
                StageDirective.Continue
            },
        ),
        AgentStage.NetworkCpuStage(
            stageId = "deep_research_fetch",
            stepTitleEn = "Gathering live web sources…",
            stepTitleAr = "جاري جمع المصادر الحية…",
            execute = { bb, sink ->
                val queries = parseSubQueriesFromPlan(bb.planText, bb.userPrompt, maxQueries = 3)
                sink.onProgress(queries.joinToString(" · ").take(80), 0.4f, null)
                bb.sources = searchQueries(queries)
                sink.onProgress(formatCount(bb.sources.size, "source", "sources"), 1.0f, null)
                StageDirective.Continue
            },
        ),
        AgentStage.LlmStage(
            stageId = "deep_research_brief",
            stepTitleEn = "Writing cited research brief…",
            stepTitleAr = "جاري كتابة تقرير البحث…",
            role = LlmRole.BUILDER,
            buildMessages = { bb ->
                buildGroundedResearchMessages(
                    userPrompt = bb.userPrompt,
                    sources = bb.sources,
                    baseDirective = baseDirective,
                    isDeepResearch = true,
                )
            },
            onComplete = { bb, out ->
                bb.finalReplyContent = out
                StageDirective.Continue
            },
        ),
    )

    /**
     * Expresses [AgentMode.SERIAL_TEAM] (`Planner -> Builder -> Independent Critic`) as composable
     * [AgentStage]s preserving byte-identical sticky L0 + `[Web Evidence]` for `Q4PC` prefix reuse.
     */
    fun buildSerialTeamPipeline(
        baseDirective: String = "",
        groundingSources: List<WebSource> = emptyList(),
    ): List<AgentStage> = listOf(
        AgentStage.LlmStage(
            stageId = "team_planner",
            stepTitleEn = "Planner outlining approach…",
            stepTitleAr = "المخطط يضع خطة العمل…",
            role = LlmRole.PLANNER,
            buildMessages = { bb ->
                val prompts = buildSerialTeamPrompts(bb.userPrompt, baseDirective, groundingSources.ifEmpty { bb.sources })
                bb.stickySystemPrompt = prompts.stickySystemPrompt
                prompts.plannerMessages
            },
            onComplete = { bb, out ->
                bb.planText = out
                StageDirective.Continue
            },
        ),
        AgentStage.LlmStage(
            stageId = "team_builder",
            stepTitleEn = "Builder drafting solution…",
            stepTitleAr = "البنّاء يصيغ الحل…",
            role = LlmRole.BUILDER,
            buildMessages = { bb ->
                val prompts = buildSerialTeamPrompts(bb.userPrompt, baseDirective, groundingSources.ifEmpty { bb.sources })
                prompts.builderMessages(bb.planText)
            },
            onComplete = { bb, out ->
                bb.builderDraft = out
                StageDirective.Continue
            },
        ),
        AgentStage.LlmStage(
            stageId = "team_critic",
            stepTitleEn = "Critic auditing & polishing…",
            stepTitleAr = "المدقق يراجع ويصقل الرد…",
            role = LlmRole.CRITIC_TEXT,
            buildMessages = { bb ->
                val prompts = buildSerialTeamPrompts(bb.userPrompt, baseDirective, groundingSources.ifEmpty { bb.sources })
                prompts.criticMessages(bb.planText, bb.builderDraft)
            },
            onComplete = { bb, out ->
                bb.finalReplyContent = out
                StageDirective.Continue
            },
        ),
    )

    /**
     * Pipeline B (`#1074`): **Research -> HTML Drafter -> Batched 1..2 Image Single Lease -> ViT Safety -> HTML Inline Binder**.
     * Produces a self-contained, WhatsApp-shareable HTML5 artifact with inlined `data:image/png;base64,...`
     * illustrations compatible with existing `STRICT_OFFLINE_CSP` (`img-src data: blob:;`).
     */
    fun buildIllustratedArtifactPipeline(
        baseDirective: String = "",
        defaultSteps: Int = 4,
        requiredMemMb: Long = ImageHandoffLeasePolicy.DEFAULT_FLUX2_REQUIRED_MB,
        searchQueries: suspend (List<String>) -> List<WebSource>,
        resolveSlotBytes: (PipelineBlackboard, String) -> ByteArray? = { bb, slotId -> bb.renderedSlots[slotId]?.pngBytes },
    ): List<AgentStage> = listOf(
        AgentStage.LlmStage(
            stageId = "artifact_planner",
            stepTitleEn = "Planning research & illustrations…",
            stepTitleAr = "جاري تخطيط البحث والرسوم…",
            role = LlmRole.PLANNER,
            buildMessages = { bb ->
                listOf(
                    WireChatMessage(role = "system", content = SHARED_AGENT_PREFIX),
                    WireChatMessage(
                        role = "user",
                        content = "List 1–3 concise web search queries (one per line) to gather facts for an illustrated webpage about:\n${bb.userPrompt}",
                    ),
                )
            },
            onComplete = { bb, out ->
                bb.planText = out
                StageDirective.Continue
            },
        ),
        AgentStage.NetworkCpuStage(
            stageId = "artifact_research",
            stepTitleEn = "Gathering live sources…",
            stepTitleAr = "جاري جمع المصادر…",
            execute = { bb, sink ->
                val queries = parseSubQueriesFromPlan(bb.planText, bb.userPrompt, maxQueries = 3)
                bb.sources = searchQueries(queries)
                sink.onProgress(formatCount(bb.sources.size, "source", "sources"), 1.0f, null)
                StageDirective.Continue
            },
        ),
        AgentStage.LlmStage(
            stageId = "artifact_html_drafter",
            stepTitleEn = "Drafting interactive HTML & image slots…",
            stepTitleAr = "جاري تصميم الصفحة وتحديد مواضع الصور…",
            role = LlmRole.HTML_DRAFTER,
            buildMessages = { bb ->
                val evidence = formatWebEvidenceBlock(bb.sources)
                listOf(
                    WireChatMessage(role = "system", content = SHARED_AGENT_PREFIX),
                    WireChatMessage(
                        role = "user",
                        content = buildString {
                            appendLine("Create a clean, self-contained HTML5 document for: ${bb.userPrompt}")
                            if (evidence.isNotBlank()) {
                                appendLine()
                                appendLine(evidence)
                            }
                            if (baseDirective.isNotBlank()) {
                                appendLine()
                                appendLine(baseDirective.trim())
                            }
                            appendLine()
                            appendLine("Place up to 2 illustration slots using <img data-harmony-slot=\"slot_1\" alt=\"...\"> and <img data-harmony-slot=\"slot_2\" alt=\"...\">.")
                            appendLine("Also append a JSON block describing the slots: ```json {\"image_slots\":[{\"slot_id\":\"slot_1\",\"prompt\":\"...\",\"aspect_ratio\":\"16:9\"}]} ```")
                        },
                    ),
                )
            },
            onComplete = { bb, out ->
                bb.draftedHtml = extractHtmlFromDraft(out)
                val parsedSlots = parseIllustrationSlots(out, defaultSteps = defaultSteps)
                // Screen every planned slot prompt with Play Store bilingual safety filter before `:image`!
                bb.plannedImageSlots.clear()
                for (slot in parsedSlots.take(HardwareLeaseScheduler.MAX_BATCHED_IMAGE_SLOTS)) {
                    val safety = ContentSafetyFilter.evaluateImageRequest(
                        rawUserPrompt = bb.userPrompt,
                        rewrittenPrompt = slot.prompt,
                        isPhotoEdit = false,
                        isArabicUi = bb.isArabicUi,
                    )
                    if (safety.allowed) {
                        bb.plannedImageSlots += slot
                    }
                }
                StageDirective.Continue
            },
        ),
        AgentStage.ImageT2iStage(
            stageId = "artifact_batched_images",
            stepTitleEn = "Creating illustrations locally…",
            stepTitleAr = "جاري إنشاء الصور التوضيحية محلياً…",
            requiredMemMb = requiredMemMb,
            slotsProvider = { bb -> bb.plannedImageSlots.take(HardwareLeaseScheduler.MAX_BATCHED_IMAGE_SLOTS) },
            onBatchComplete = { bb, results ->
                results.filter { it.success }.forEach { res ->
                    bb.renderedSlots[res.slotId] = res
                    if (res.savedMediaRef.isNotBlank()) bb.generatedImageRefs += res.savedMediaRef
                }
                StageDirective.Continue
            },
        ),
        AgentStage.LlmStage(
            stageId = "artifact_vit_safety",
            stepTitleEn = "Screening illustrations locally…",
            stepTitleAr = "جاري فحص أمان الصور محلياً…",
            role = LlmRole.VIT_ANATOMY_CRITIC,
            requiresVision = true,
            optionalSkippable = false,
            buildMessages = { bb ->
                // Attach every rendered illustration PNG so 27L ViT actually inspects pixel data (#98)
                val slotAttachments = bb.renderedSlots.values.mapNotNull { slot ->
                    val bytes = resolveSlotBytes(bb, slot.slotId)
                        ?.takeIf { it.isNotEmpty() }
                        ?: slot.pngBytes?.takeIf { it.isNotEmpty() }
                        ?: return@mapNotNull null
                    val b64 = Base64.getEncoder().encodeToString(bytes)
                    MediaAttachment(
                        kind = MediaAttachment.Kind.IMAGE,
                        label = slot.slotId,
                        dataUris = listOf("data:image/png;base64,$b64"),
                    )
                }
                bb.extras["artifactVitAttachmentCount"] = slotAttachments.size
                listOf(
                    WireChatMessage(
                        role = "user",
                        content = ImageOrchestrator.buildAnatomyVitCritiquePrompt(bb.userPrompt, isPhotoEdit = false),
                        attachments = slotAttachments,
                    ),
                )
            },
            onComplete = { bb, out ->
                val hadRenderedSlots = bb.renderedSlots.isNotEmpty()
                val attachedCount = (bb.extras["artifactVitAttachmentCount"] as? Int) ?: 0
                val critique = ImageOrchestrator.parseVitCritiqueJson(out)
                // Fail closed (#98/#116/#209): EVERY rendered slot must be attached AND ViT must explicitly return safety_ok=true.
                val safetyPassed = !hadRenderedSlots ||
                    (attachedCount >= bb.renderedSlots.size && critique != null && critique.safetyOk)
                bb.extras["artifactVitSafetyPassed"] = safetyPassed
                if (!safetyPassed) {
                    bb.renderedSlots.clear()
                    bb.plannedImageSlots.clear()
                    bb.generatedImageRefs.clear()
                }
                StageDirective.Continue
            },
        ),
        AgentStage.NetworkCpuStage(
            stageId = "artifact_html_binder",
            stepTitleEn = "Embedding images into shareable HTML…",
            stepTitleAr = "جاري تضمين الصور في صفحة HTML قابلة للمشاركة…",
            suspendEngineIfLowMemMb = 0L,
            execute = { bb, sink ->
                val safetyPassed = bb.extras["artifactVitSafetyPassed"] == true
                val slotMap = linkedMapOf<String, ByteArray>()
                if (safetyPassed) {
                    val approvedSlotIds = bb.renderedSlots.keys.toSet()
                    for (slot in bb.plannedImageSlots) {
                        if (slot.slotId !in approvedSlotIds) continue
                        val bytes = resolveSlotBytes(bb, slot.slotId)
                        if (bytes != null && bytes.isNotEmpty()) {
                            slotMap[slot.slotId] = bytes
                        }
                    }
                }
                val bound = HtmlArtifactImageBinder.inlineSlots(bb.draftedHtml, slotMap)
                bb.finalHtmlWithInlineImages = bound.html
                bb.finalReplyContent = "```html\n${bound.html}\n```"
                sink.onProgress("${bound.inlinedCount} embedded", 1.0f, null)
                StageDirective.Continue
            },
        ),
    )

    internal fun parseIllustrationSlots(
        rawDraft: String,
        defaultSteps: Int = 4,
    ): List<ImageRenderJob> {
        val jsonBlock = Regex("```json\\s*(\\{[\\s\\S]*?\\})\\s*```", RegexOption.IGNORE_CASE)
            .find(rawDraft)?.groupValues?.getOrNull(1)
            ?: return emptyList()
        return runCatching {
            val obj = JSONObject(jsonBlock)
            val arr: JSONArray = obj.optJSONArray("image_slots") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until arr.length().coerceAtMost(HardwareLeaseScheduler.MAX_BATCHED_IMAGE_SLOTS)) {
                    val item = arr.optJSONObject(i) ?: continue
                    val slotId = item.optString("slot_id", "slot_${i + 1}").trim().ifBlank { "slot_${i + 1}" }
                    val prompt = item.optString("prompt", "").trim()
                    if (prompt.isBlank()) continue
                    val aspect = item.optString("aspect_ratio", "16:9").trim().ifBlank { "16:9" }
                    val (w, h) = ImageOrchestrator.dimensionsForAspectRatio(aspect, baseRes = 768)
                    add(
                        ImageRenderJob(
                            slotId = slotId,
                            prompt = prompt,
                            aspectRatio = aspect,
                            width = w,
                            height = h,
                            steps = defaultSteps,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun extractHtmlFromDraft(rawDraft: String): String {
        val fenced = Regex("```html?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
            .find(rawDraft)?.groupValues?.getOrNull(1)?.trim()
        if (!fenced.isNullOrBlank()) return fenced
        return rawDraft.trim()
    }
}
