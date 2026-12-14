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
 * parent awaits, shared immutable L0 system prefix for `Q4PC` prefix-cache reuse, `+0 B` extra RAM).
 *
 * Supports:
 * - [AgentMode.WEB_SEARCH]: fast live search + parallel page fetch + cited synthesis
 * - [AgentMode.DEEP_RESEARCH]: Planner sub-queries -> parallel multi-query search -> page reader -> executive brief
 * - [AgentMode.SERIAL_TEAM]: 100% offline `Planner -> Builder -> Independent Critic` serial specialists
 * - Single pasted-URL grounding via [prepareSingleUrlRead]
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
    )

    data class SerialTeamPrompts(
        val plannerMessages: List<WireChatMessage>,
        val builderMessages: (plan: String) -> List<WireChatMessage>,
        val criticMessages: (plan: String, draft: String) -> List<WireChatMessage>,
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
     * Builds the grounded synthesis wire messages for [AgentMode.WEB_SEARCH],
     * [AgentMode.DEEP_RESEARCH], or single-URL reading with inline `[1]..[N]` citation rules.
     */
    fun buildGroundedResearchMessages(
        userPrompt: String,
        sources: List<WebSource>,
        dateIso: String = formatDateIso(),
        baseDirective: String = "",
        isDeepResearch: Boolean = false,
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
                appendLine("No external web pages could be fetched (offline or unreachable). Answer transparently from your offline knowledge and note that live sources were unavailable.")
            } else {
                appendLine("Retrieved Web Sources:")
                for (src in sources) {
                    appendLine("[${src.index}] ${src.title} (${src.domain})")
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
     * Builds fresh isolated specialist prompt builders for 100% offline sequential
     * `Planner -> Builder -> Independent Critic` execution, sharing [SHARED_AGENT_PREFIX].
     */
    fun buildSerialTeamPrompts(
        userPrompt: String,
        baseDirective: String = "",
    ): SerialTeamPrompts {
        val extra = if (baseDirective.isNotBlank()) "\n\n${baseDirective.trim()}" else ""
        val plannerSys = "$SHARED_AGENT_PREFIX\nRole: Planner. Break the user's request into a crisp 3–5 bullet execution plan and list critical edge cases or traps to avoid.$extra"
        val builderSys = "$SHARED_AGENT_PREFIX\nRole: Builder & Analyst. Execute the plan thoroughly, accurately, and cleanly.$extra"
        val criticSys = "$SHARED_AGENT_PREFIX\nRole: Independent Critic & Final Editor. Audit the Builder's draft objectively for bugs, logical gaps, contradictions, or missing edge cases, then output ONLY the polished, verified final answer for the user.$extra"

        return SerialTeamPrompts(
            plannerMessages = listOf(
                WireChatMessage(role = "system", content = plannerSys),
                WireChatMessage(role = "user", content = "Create a concise 3–5 bullet plan & key edge cases for:\n\n${userPrompt.trim()}"),
            ),
            builderMessages = { plan ->
                listOf(
                    WireChatMessage(role = "system", content = builderSys),
                    WireChatMessage(
                        role = "user",
                        content = "Request:\n${userPrompt.trim()}\n\nExecution Plan:\n${plan.trim()}\n\nProduce a thorough draft solution.",
                    ),
                )
            },
            criticMessages = { plan, draft ->
                listOf(
                    WireChatMessage(role = "system", content = criticSys),
                    WireChatMessage(
                        role = "user",
                        content = "Original Request:\n${userPrompt.trim()}\n\nPlan:\n${plan.trim()}\n\nBuilder Draft:\n${draft.trim()}\n\nVerify accuracy, fix any issues, and write the final response directly to the user.",
                    ),
                )
            },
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
        val rawSources = WebResearchEngine.searchWeb(
            query = query,
            maxResults = 4,
            customSearchEndpoint = customSearchEndpoint,
        )
        steps[0] = steps[0].copy(
            title = if (rawSources.isNotEmpty()) "Found ${rawSources.size} sources" else "No live web results",
            detail = rawSources.joinToString(" · ") { it.domain }.take(80),
            status = if (rawSources.isNotEmpty()) AgentStepStatus.DONE else AgentStepStatus.FAILED,
        )
        steps[1] = steps[1].copy(status = AgentStepStatus.RUNNING, detail = "Reading ${minOf(3, rawSources.size)} pages…")
        onStepsUpdate(steps.toList(), rawSources)

        val fetched = if (rawSources.isNotEmpty()) {
            WebResearchEngine.fetchPagesParallel(rawSources, maxPages = 3, maxCharsPerPage = 2200)
        } else {
            emptyList()
        }
        steps[1] = steps[1].copy(
            title = "Read ${fetched.size} pages",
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
        )
        val elapsedSec = ((System.currentTimeMillis() - startedMs) / 1000.0).coerceAtLeast(0.1)
        val summary = String.format("Searched %d sources · %.1fs", fetched.size, elapsedSec)
        return PreparedAgentTurn(
            wireMessages = wire,
            sources = fetched,
            finalSteps = steps.map { if (it.id == "synth") it.copy(status = AgentStepStatus.DONE) else it },
            summaryLabel = summary,
        )
    }

    suspend fun prepareDeepResearch(
        userPrompt: String,
        api: HarmonyApiClient,
        endpoint: EndpointConfig,
        model: String,
        customSearchEndpoint: String,
        baseDirective: String,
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

        // Step 2: Parallel multi-query web search (pure I/O while NPU rests)
        val allCandidates = coroutineScope {
            subQueries.map { q ->
                async {
                    WebResearchEngine.searchWeb(
                        query = q,
                        maxResults = 4,
                        customSearchEndpoint = customSearchEndpoint,
                    )
                }
            }.awaitAll().flatten()
        }
        val uniqueSources = WebResearchEngine.deduplicateSources(allCandidates, maxResults = 6)
        steps[1] = steps[1].copy(
            title = "Found ${uniqueSources.size} unique sources",
            detail = uniqueSources.joinToString(" · ") { it.domain }.take(90),
            status = if (uniqueSources.isNotEmpty()) AgentStepStatus.DONE else AgentStepStatus.FAILED,
        )
        steps[2] = steps[2].copy(status = AgentStepStatus.RUNNING, detail = "Reading ${minOf(5, uniqueSources.size)} pages…")
        onStepsUpdate(steps.toList(), uniqueSources)

        // Step 3: Parallel page reader (top 5 pages, ~10-12 KB cleaned context)
        val readSources = if (uniqueSources.isNotEmpty()) {
            WebResearchEngine.fetchPagesParallel(uniqueSources, maxPages = 5, maxCharsPerPage = 2200)
        } else {
            emptyList()
        }
        steps[2] = steps[2].copy(
            title = "Read ${readSources.size}/${uniqueSources.size} pages",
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
        )
        val elapsedSec = ((System.currentTimeMillis() - startedMs) / 1000.0).coerceAtLeast(0.1)
        val summary = String.format("Researched %d sources · %.1fs", readSources.size, elapsedSec)
        return PreparedAgentTurn(
            wireMessages = wire,
            sources = readSources,
            finalSteps = steps.map { if (it.id == "synth") it.copy(status = AgentStepStatus.DONE) else it },
            summaryLabel = summary,
        )
    }

    suspend fun prepareSerialTeam(
        userPrompt: String,
        api: HarmonyApiClient,
        endpoint: EndpointConfig,
        model: String,
        baseDirective: String,
        onStepsUpdate: (List<AgentStep>) -> Unit,
    ): PreparedAgentTurn {
        val startedMs = System.currentTimeMillis()
        val prompts = buildSerialTeamPrompts(userPrompt, baseDirective = baseDirective)
        val steps = mutableListOf(
            AgentStep("planner", "Planner · Outlining approach", "", AgentStepStatus.RUNNING),
            AgentStep("builder", "Builder · Drafting solution", "", AgentStepStatus.PENDING),
            AgentStep("critic", "Critic · Verifying & polishing", "", AgentStepStatus.PENDING),
        )
        onStepsUpdate(steps.toList())

        // Step 1: Planner specialist (1 active NPU worker)
        val plan = runCatching {
            collectCompletionText(api, endpoint, model, prompts.plannerMessages, maxTokens = 320)
        }.getOrDefault("").ifBlank { "- Understand requirements\n- Implement clean solution\n- Verify edge cases" }
        steps[0] = steps[0].copy(
            title = "Planner · Outline ready",
            detail = plan.lines().firstOrNull { it.isNotBlank() }?.take(80).orEmpty(),
            status = AgentStepStatus.DONE,
        )
        steps[1] = steps[1].copy(status = AgentStepStatus.RUNNING)
        onStepsUpdate(steps.toList())

        // Step 2: Builder specialist (fresh isolated context, shared L0 prefix)
        val draft = runCatching {
            collectCompletionText(api, endpoint, model, prompts.builderMessages(plan), maxTokens = 900)
        }.getOrDefault("").ifBlank { userPrompt }
        steps[1] = steps[1].copy(
            title = "Builder · Draft complete",
            detail = "${draft.length} chars drafted",
            status = AgentStepStatus.DONE,
        )
        steps[2] = steps[2].copy(status = AgentStepStatus.RUNNING)
        onStepsUpdate(steps.toList())

        // Step 3: Independent Critic streams final verified answer directly to the user
        val criticWire = prompts.criticMessages(plan, draft)
        val elapsedSec = ((System.currentTimeMillis() - startedMs) / 1000.0).coerceAtLeast(0.1)
        val summary = String.format("Agent Team · 3 steps · %.1fs", elapsedSec)
        return PreparedAgentTurn(
            wireMessages = criticWire,
            sources = emptyList(),
            finalSteps = steps.map { if (it.id == "critic") it.copy(status = AgentStepStatus.DONE) else it },
            summaryLabel = summary,
        )
    }

    suspend fun prepareSingleUrlRead(
        userPrompt: String,
        url: String,
        baseDirective: String,
        onStepsUpdate: (List<AgentStep>, List<WebSource>) -> Unit,
    ): PreparedAgentTurn {
        val startedMs = System.currentTimeMillis()
        val domain = WebResearchEngine.domainFromUrl(url)
        val steps = mutableListOf(
            AgentStep("read_url", "Reading $domain", url.take(72), AgentStepStatus.RUNNING),
            AgentStep("synth", "Answering from link", "", AgentStepStatus.PENDING),
        )
        onStepsUpdate(steps.toList(), emptyList())

        val source = WebResearchEngine.fetchSingleUrlSource(url)
        val sources = listOfNotNull(source)
        steps[0] = steps[0].copy(
            title = if (source != null) "Read ${source.domain}" else "Could not fetch $domain",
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
            String.format("Read %s · %.1fs", source.domain, elapsedSec)
        } else {
            "Link unreachable"
        }
        return PreparedAgentTurn(
            wireMessages = wire,
            sources = sources,
            finalSteps = steps.map { if (it.id == "synth") it.copy(status = AgentStepStatus.DONE) else it },
            summaryLabel = summary,
        )
    }
}
