// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import com.harmony.qwen4.data.RepetitionLoopBreaker
import java.util.Locale

data class BenchmarkPrompt(
    val id: String,
    val title: String,
    val prompt: String,
    val maxTokens: Int = 128,
    val temperature: Double = 0.0,
    val seed: Int = 42,
)

data class BenchmarkRawSample(
    val promptId: String,
    val outputText: String,
    val promptTokens: Int,
    val completionTokens: Int,
    val prefillMs: Double,
    val decodeMs: Double,
    val ttftMs: Double,
    val specAcceptedTokens: Int = 0,
    val specDraftedTokens: Int = 0,
    val error: String = "",
)

data class BenchmarkPromptResult(
    val promptId: String,
    val title: String,
    val prefillTokPerSec: Double,
    val decodeTokPerSec: Double,
    val ttftMs: Double,
    val specAcceptanceRate: Double,
    val completionTokens: Int,
    val repetitionLoopDetected: Boolean,
    val loopReason: String,
    val error: String = "",
    val specDraftedTokens: Int = 0,
)

data class BenchmarkSuiteReport(
    val results: List<BenchmarkPromptResult>,
    val avgPrefillTokPerSec: Double,
    val avgDecodeTokPerSec: Double,
    val avgTtftMs: Double,
    val avgSpecAcceptanceRate: Double,
    val repetitionLoopCount: Int,
    val validForScoreboard: Boolean,
) {
    fun formatSummary(): String = buildString {
        appendLine("=== Harmony Deterministic Benchmark Suite ===")
        appendLine(
            String.format(
                Locale.US,
                "Prefill: %.2f tok/s | Decode: %.2f tok/s | TTFT: %.0f ms | Spec Accept: %.1f%% | Loops: %d | Valid: %s",
                avgPrefillTokPerSec,
                avgDecodeTokPerSec,
                avgTtftMs,
                avgSpecAcceptanceRate * 100.0,
                repetitionLoopCount,
                validForScoreboard,
            ),
        )
        for (r in results) {
            appendLine(
                String.format(
                    Locale.US,
                    "- %s: prefill=%.1f tok/s, decode=%.1f tok/s, accept=%.1f%%, loop=%s%s",
                    r.promptId,
                    r.prefillTokPerSec,
                    r.decodeTokPerSec,
                    r.specAcceptanceRate * 100.0,
                    r.repetitionLoopDetected,
                    if (r.loopReason.isNotBlank()) " (${r.loopReason})" else "",
                ),
            )
        }
    }
}

/**
 * Deterministic in-app benchmark runner with built-in **Repetition-Loop Guard**:
 * - Executes a fixed deterministic prompt suite (`temperature=0.0`, `seed=42`).
 * - Reports `prefill tok/s`, `decode tok/s`, `TTFT`, `specAcceptanceRate`, and `repetitionLoopCount`.
 * - Flags any run containing a repetition loop (`validForScoreboard = false`) so degraded/looping
 *   output can NEVER masquerade as high decode throughput!
 */
object BenchmarkRunner {

    val DEFAULT_SUITE: List<BenchmarkPrompt> = listOf(
        BenchmarkPrompt(
            id = "reasoning_math",
            title = "Deterministic Math",
            prompt = "Compute 17 * 24 + 91 step by step and give the final integer.",
            maxTokens = 96,
        ),
        BenchmarkPrompt(
            id = "code_kotlin",
            title = "Kotlin Binary Search",
            prompt = "Write a concise Kotlin function binarySearch(arr: IntArray, target: Int): Int with zero dependencies.",
            maxTokens = 144,
        ),
        BenchmarkPrompt(
            id = "structured_table",
            title = "Markdown Summary Table",
            prompt = "Produce a 3-row Markdown table comparing TCP, UDP, and QUIC with columns Protocol, Reliability, and Typical Use.",
            maxTokens = 144,
        ),
    )

    /**
     * Evaluates [outputText] using BOTH Harmony's streaming [RepetitionLoopBreaker] AND a word-level
     * periodic cycle detector (`period = 4..32` words repeating `>= 4` consecutive cycles) so short
     * or long repetition loops are caught reliably.
     */
    fun detectRepetitionLoop(outputText: String): String? {
        if (outputText.isBlank()) return null
        RepetitionLoopBreaker.detect(outputText)?.let { trigger ->
            return trigger.summary
        }
        val words = outputText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size >= 16) {
            val maxPeriod = minOf(32, words.size / 4)
            for (period in 4..maxPeriod) {
                var matches = true
                val baseStart = words.size - period
                for (cycle in 1..3) {
                    val cmpStart = words.size - (cycle + 1) * period
                    for (k in 0 until period) {
                        if (!words[baseStart + k].equals(words[cmpStart + k], ignoreCase = true)) {
                            matches = false
                            break
                        }
                    }
                    if (!matches) break
                }
                if (matches) {
                    return "4x repeated $period-word cycle"
                }
            }
        }
        return null
    }

    suspend fun runSuite(
        prompts: List<BenchmarkPrompt> = DEFAULT_SUITE,
        executePrompt: suspend (BenchmarkPrompt) -> BenchmarkRawSample,
    ): BenchmarkSuiteReport {
        val results = ArrayList<BenchmarkPromptResult>(prompts.size)
        var loopCount = 0
        var anyError = false

        for (p in prompts) {
            val sample = executePrompt(p)
            val prefillTps = if (sample.prefillMs > 0.0 && sample.promptTokens > 0) {
                (sample.promptTokens.toDouble() * 1_000.0) / sample.prefillMs
            } else {
                0.0
            }
            val decodeTps = if (sample.decodeMs > 0.0 && sample.completionTokens > 0) {
                (sample.completionTokens.toDouble() * 1_000.0) / sample.decodeMs
            } else {
                0.0
            }
            val acceptRate = if (sample.specDraftedTokens > 0) {
                (sample.specAcceptedTokens.toDouble() / sample.specDraftedTokens.toDouble()).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            val loopReason = detectRepetitionLoop(sample.outputText).orEmpty()
            val looped = loopReason.isNotEmpty()
            if (looped) loopCount++
            if (sample.error.isNotBlank()) anyError = true

            results += BenchmarkPromptResult(
                promptId = p.id,
                title = p.title,
                prefillTokPerSec = prefillTps,
                decodeTokPerSec = decodeTps,
                ttftMs = sample.ttftMs.coerceAtLeast(0.0),
                specAcceptanceRate = acceptRate,
                completionTokens = sample.completionTokens.coerceAtLeast(0),
                repetitionLoopDetected = looped,
                loopReason = loopReason,
                error = sample.error,
                specDraftedTokens = sample.specDraftedTokens.coerceAtLeast(0),
            )
        }

        val count = results.size.coerceAtLeast(1).toDouble()
        val avgPrefill = results.sumOf { it.prefillTokPerSec } / count
        val avgDecode = results.sumOf { it.decodeTokPerSec } / count
        val avgTtft = results.sumOf { it.ttftMs } / count
        // Include 0%-acceptance prompts where speculative drafting actually ran (specDraftedTokens > 0)
        // so avgSpecAcceptanceRate is never artificially inflated!
        val specEligible = results.filter { it.specDraftedTokens > 0 }
        val avgAccept = if (specEligible.isNotEmpty()) {
            specEligible.sumOf { it.specAcceptanceRate } / specEligible.size.toDouble()
        } else {
            0.0
        }
        val valid = !anyError &&
            loopCount == 0 &&
            results.isNotEmpty() &&
            results.all { it.completionTokens > 0 && it.decodeTokPerSec > 0.0 }

        return BenchmarkSuiteReport(
            results = results,
            avgPrefillTokPerSec = avgPrefill,
            avgDecodeTokPerSec = avgDecode,
            avgTtftMs = avgTtft,
            avgSpecAcceptanceRate = avgAccept,
            repetitionLoopCount = loopCount,
            validForScoreboard = valid,
        )
    }
}
