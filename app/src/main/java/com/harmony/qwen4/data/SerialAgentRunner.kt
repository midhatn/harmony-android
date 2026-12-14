// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.text.SimpleDateFormat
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

    /**
     * Extracts 1..`maxQueries` focused search queries from the Planner agent's output,
     * falling back deterministically to the user's prompt if the output is empty or unusable.
     */
    fun parseSubQueriesFromPlan(
        raw: String,
        fallbackPrompt: String,
        maxQueries: Int = 3,
    ): List<String> {
        val bound = maxQueries.coerceIn(1, 5)
        val parsed = raw.lines()
            .map { line ->
                line.trim()
                    .replace(Regex("^[-*•]\\s*"), "")
                    .replace(Regex("^\\d+[.)]\\s*"), "")
                    .replace(Regex("(?i)^query\\s*\\d*:\\s*"), "")
                    .trim('"', '\'', ' ')
            }
            .filter { it.length >= 4 && !it.startsWith("#") }
            .distinctBy { it.lowercase() }
            .take(bound)
        if (parsed.isNotEmpty()) return parsed

        val fallback = fallbackPrompt.replace(Regex("\\s+"), " ").trim().take(120)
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
     * Runs a bounded, abort-safe single-NPU specialist sub-step (max `45 s` wall clock).
     */
    suspend fun collectCompletionText(
        api: HarmonyApiClient,
        endpoint: EndpointConfig,
        model: String,
        messages: List<WireChatMessage>,
        maxTokens: Int = 512,
        timeoutMs: Long = SUBSTEP_TIMEOUT_MS,
    ): String = withTimeout(timeoutMs) {
        val buf = StringBuilder()
        api.streamChatCompletion(
            endpoint = endpoint,
            model = model,
            messages = messages,
            reasoningEffort = ThinkingMode.FAST.wireEffort,
            maxTokens = maxTokens,
            thinkingBudget = 0,
        ).collect { ev ->
            if (ev is ChatStreamEvent.ContentDelta) {
                buf.append(ev.text)
            }
        }
        buf.toString().trim()
    }

    suspend fun prepareWebSearch(
        userPrompt: String,
        customSearchEndpoint: String,
        baseDirective: String,
        searchProvider: WebSearchProvider = WebSearchProvider.AUTO,
        tavilyApiKey: String = "",
        tavilySearchDepth: String = HarmonyPreferences.DEFAULT_TAVILY_SEARCH_DEPTH,
        jsMarkdownReaderEnabled: Boolean = false,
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
                "Found ${rawSources.size} sources ($provLabel)"
            } else {
                outcome.errorMessage.ifBlank { "No live web results" }
            },
            detail = outcome.notice.ifBlank { rawSources.joinToString(" · ") { it.domain }.take(80) },
            status = if (rawSources.isNotEmpty()) AgentStepStatus.DONE else AgentStepStatus.FAILED,
        )
        steps[1] = steps[1].copy(status = AgentStepStatus.RUNNING, detail = "Reading ${minOf(4, rawSources.size)} pages…")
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
            title = "Read ${fetched.size} pages ($provLabel)",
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
        val summary = String.format("Searched %d sources (%s) · %.1fs", fetched.size, provLabel, elapsedSec)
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

        // Step 1: Isolated Planner sub-step (1 active NPU worker)
        val rawPlan = if (endpoint.mode == EndpointMode.DEMO_REPLAY) {
            userPrompt
        } else {
            runCatching {
                val planMsgs = listOf(
                    WireChatMessage(
                        role = "system",
                        content = "$SHARED_AGENT_PREFIX\nToday's date is $dateIso. Decompose the user's question into 2 to 3 concise web search queries, one per line, with no numbering or commentary.",
                    ),
                    WireChatMessage(role = "user", content = userPrompt.trim()),
                )
                collectCompletionText(api, endpoint, model, planMsgs, maxTokens = 128)
            }.getOrDefault("")
        }
        val subQueries = parseSubQueriesFromPlan(rawPlan, fallbackPrompt = userPrompt, maxQueries = 3)
        steps[0] = steps[0].copy(
            title = "Planned ${subQueries.size} queries",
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
                "Found ${uniqueSources.size} unique sources ($provLabel)"
            } else {
                errMsg.ifBlank { "No live web results" }
            },
            detail = notice.ifBlank { uniqueSources.joinToString(" · ") { it.domain }.take(90) },
            status = if (uniqueSources.isNotEmpty()) AgentStepStatus.DONE else AgentStepStatus.FAILED,
        )
        steps[2] = steps[2].copy(status = AgentStepStatus.RUNNING, detail = "Reading ${minOf(5, uniqueSources.size)} pages…")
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
            title = "Read ${readSources.size}/${uniqueSources.size} pages ($provLabel)",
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
        val summary = String.format("Researched %d sources (%s) · %.1fs", readSources.size, provLabel, elapsedSec)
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

        var groundingSources: List<WebSource> = emptyList()
        var activeProvider = ""
        var providerNotice = ""

        if (webSearchAllowed) {
            val query = userPrompt.replace(Regex("\\s+"), " ").trim().take(160)
            val outcome = runCatching { searchExecutor(query, 5, 2) }
                .getOrElse { HybridSearchOutcome(emptyList(), WebResearchEngine.PROVIDER_DUCKDUCKGO) }
            val rawGrounded = outcome.sources
            // If sources lack rich extracted text (e.g. DuckDuckGo/SearXNG snippets), read top 2 pages cleanly
            groundingSources = if (rawGrounded.isNotEmpty() && rawGrounded.any { it.extractedText.length < 220 }) {
                runCatching {
                    WebResearchEngine.fetchPagesParallel(
                        sources = rawGrounded,
                        maxPages = 2,
                        maxCharsPerPage = 1600,
                        tavilyApiKey = tavilyApiKey,
                        query = query,
                        allowTavilyExtractFallback = searchProvider != WebSearchProvider.DUCKDUCKGO && tavilyApiKey.isNotBlank(),
                        jsMarkdownReaderEnabled = jsMarkdownReaderEnabled,
                    )
                }.getOrDefault(rawGrounded)
            } else {
                rawGrounded
            }
            activeProvider = outcome.activeProvider.ifBlank { WebResearchEngine.PROVIDER_DUCKDUCKGO }
            providerNotice = outcome.notice.ifBlank { outcome.errorMessage }

            val idx = steps.indexOfFirst { it.id == "ground" }
            if (idx >= 0) {
                steps[idx] = steps[idx].copy(
                    title = if (groundingSources.isNotEmpty()) {
                        "Web-Grounded ($activeProvider) · ${groundingSources.size} sources"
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
        val plan = runCatching {
            collectCompletionText(api, endpoint, model, prompts.plannerMessages, maxTokens = 320)
        }.getOrDefault("").ifBlank { "- Understand requirements\n- Implement clean solution\n- Verify edge cases" }
        val pIdx = steps.indexOfFirst { it.id == "planner" }
        if (pIdx >= 0) {
            steps[pIdx] = steps[pIdx].copy(
                title = "Planner · Outline ready",
                detail = plan.lines().firstOrNull { it.isNotBlank() }?.take(80).orEmpty(),
                status = AgentStepStatus.DONE,
            )
        }
        val bIdx = steps.indexOfFirst { it.id == "builder" }
        if (bIdx >= 0) steps[bIdx] = steps[bIdx].copy(status = AgentStepStatus.RUNNING)
        onStepsUpdate(steps.toList(), groundingSources)

        // Step 2: Builder specialist (100% offline NPU pass reusing cached L0 + [Web Evidence] + Plan)
        val draft = runCatching {
            collectCompletionText(api, endpoint, model, prompts.builderMessages(plan), maxTokens = 900)
        }.getOrDefault("").ifBlank { userPrompt }
        if (bIdx >= 0) {
            steps[bIdx] = steps[bIdx].copy(
                title = "Builder · Draft complete",
                detail = "${draft.length} chars drafted",
                status = AgentStepStatus.DONE,
            )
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
                val verifyOutcome = runCatching { searchExecutor(verifyQuery, 3, 2) }.getOrNull()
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
                "Agent Team · Web-Grounded (%s) · %d sources · %.1fs",
                activeProvider.ifBlank { WebResearchEngine.PROVIDER_DUCKDUCKGO },
                allSources.size,
                elapsedSec,
            )
        } else {
            String.format("Agent Team (Offline) · 3 steps · %.1fs", elapsedSec)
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
        onStepsUpdate: (List<AgentStep>, List<WebSource>) -> Unit,
    ): PreparedAgentTurn {
        val startedMs = System.currentTimeMillis()
        val domain = WebResearchEngine.domainFromUrl(url)
        val steps = mutableListOf(
            AgentStep("read_url", "Reading $domain", url.take(72), AgentStepStatus.RUNNING),
            AgentStep("synth", "Answering from link", "", AgentStepStatus.PENDING),
        )
        onStepsUpdate(steps.toList(), emptyList())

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
            String.format("Read %s%s · %.1fs", source.domain, provSuffix, elapsedSec)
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
}
