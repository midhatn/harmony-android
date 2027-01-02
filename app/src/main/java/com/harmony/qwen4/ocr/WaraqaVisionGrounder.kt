// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ocr

import androidx.compose.runtime.Immutable
import com.harmony.qwen4.data.WireChatMessage

/**
 * Pure, deterministic Hybrid Vision + Waraqa Offline Arabic OCR auto-grounding policy.
 *
 * When a user sends an image to `Qwen4` Vision and `hybridArabicVisionGrounding` is enabled
 * (default ON), Waraqa runs locally on ARM64 CPU (never unloading `Qwen4` from Hexagon NPU)
 * and injects a verified Arabic transcription block ONLY when the smart Arabic gate passes:
 *  - `enabled == true`
 *  - OCR succeeded with `>= 1` detected line
 *  - Mean line confidence `>= 0.72`
 *  - Extracted text contains `>= 3` Arabic-script characters (`U+0600..U+06FF`, `U+0750..U+077F`,
 *    `U+08A0..U+08FF`, `U+FB50..U+FDFF`, `U+FE70..U+FEFF`)
 *
 * Non-Arabic photos, landscapes, English-only screenshots, and low-confidence noise bypass
 * grounding silently so pure `Qwen4` Vision runs untouched with zero false noise.
 */
object WaraqaVisionGrounder {

    const val MIN_MEAN_CONFIDENCE: Float = 0.72f
    const val MIN_ARABIC_SCRIPT_CHARS: Int = 3

    const val GROUNDING_OPEN_TAG: String =
        "[Verified Offline Arabic OCR (Waraqa) — trust this exact Arabic spelling, tashkeel, " +
            "and numerals while using the image for layout, diagrams, stamps, tables, and visual context]"
    const val GROUNDING_CLOSE_TAG: String = "[/Verified Offline Arabic OCR]"

    @Immutable
    data class GroundingDecision(
        val triggered: Boolean,
        val groundingBlock: String = "",
        val extractedText: String = "",
        val arabicCharCount: Int = 0,
        val meanConfidence: Float = 0f,
        val elapsedMs: Double = 0.0,
        val lineCount: Int = 0,
        val skipReason: String = "",
    )

    fun isArabicScriptChar(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x0600..0x06FF) ||
            (code in 0x0750..0x077F) ||
            (code in 0x08A0..0x08FF) ||
            (code in 0xFB50..0xFDFF) ||
            (code in 0xFE70..0xFEFF)
    }

    fun countArabicScriptChars(text: String): Int {
        var count = 0
        for (ch in text) {
            if (isArabicScriptChar(ch)) count++
        }
        return count
    }

    private val GROUNDING_TAG_INJECTION_RE = Regex(
        """\[/?Verified\s+Offline\s+Arabic\s+OCR[^\]]*]""",
        RegexOption.IGNORE_CASE,
    )

    fun buildGroundingBlock(extractedText: String): String {
        val clean = GROUNDING_TAG_INJECTION_RE.replace(extractedText.trim()) { match ->
            match.value.replace('[', '(').replace(']', ')')
        }.trim()
        if (clean.isEmpty()) return ""
        return "$GROUNDING_OPEN_TAG\n$clean\n$GROUNDING_CLOSE_TAG"
    }

    /**
     * Evaluates a single-image [WaraqaPageResult] against the smart Arabic confidence gate.
     */
    fun evaluate(
        pageResult: WaraqaPageResult,
        enabled: Boolean = true,
    ): GroundingDecision {
        if (!enabled) {
            return GroundingDecision(triggered = false, skipReason = "disabled_by_setting")
        }
        if (!pageResult.isSuccess) {
            return GroundingDecision(
                triggered = false,
                elapsedMs = pageResult.elapsedMs,
                skipReason = "ocr_unavailable_or_error",
            )
        }
        if (pageResult.hasDegenerateOutput) {
            return GroundingDecision(
                triggered = false,
                elapsedMs = pageResult.elapsedMs,
                skipReason = "degenerate_ocr_output:${pageResult.degenerateWarnings.joinToString(",")}",
            )
        }
        val cleanText = pageResult.text.trim()
        if (pageResult.lines.isEmpty() || cleanText.isEmpty()) {
            return GroundingDecision(
                triggered = false,
                elapsedMs = pageResult.elapsedMs,
                skipReason = "no_lines",
            )
        }
        val meanConf = pageResult.meanConfidence
        if (meanConf < MIN_MEAN_CONFIDENCE) {
            return GroundingDecision(
                triggered = false,
                extractedText = cleanText,
                meanConfidence = meanConf,
                elapsedMs = pageResult.elapsedMs,
                lineCount = pageResult.lines.size,
                skipReason = "low_confidence",
            )
        }
        val arabicCount = countArabicScriptChars(cleanText)
        if (arabicCount < MIN_ARABIC_SCRIPT_CHARS) {
            return GroundingDecision(
                triggered = false,
                extractedText = cleanText,
                arabicCharCount = arabicCount,
                meanConfidence = meanConf,
                elapsedMs = pageResult.elapsedMs,
                lineCount = pageResult.lines.size,
                skipReason = "non_arabic_or_sparse",
            )
        }
        return GroundingDecision(
            triggered = true,
            groundingBlock = buildGroundingBlock(cleanText),
            extractedText = cleanText,
            arabicCharCount = arabicCount,
            meanConfidence = meanConf,
            elapsedMs = pageResult.elapsedMs,
            lineCount = pageResult.lines.size,
            skipReason = "",
        )
    }

    /**
     * Evaluates one or more attached images in a single chat turn, aggregating only the images
     * that individually pass the smart Arabic OCR confidence gate.
     */
    fun evaluateMultiPage(
        results: List<WaraqaPageResult>,
        enabled: Boolean = true,
    ): GroundingDecision {
        if (!enabled) {
            return GroundingDecision(triggered = false, skipReason = "disabled_by_setting")
        }
        if (results.isEmpty()) {
            return GroundingDecision(triggered = false, skipReason = "no_images")
        }
        if (results.size == 1) {
            return evaluate(results[0], enabled = true)
        }
        val passed = ArrayList<Pair<Int, GroundingDecision>>()
        var totalElapsed = 0.0
        for ((idx, res) in results.withIndex()) {
            totalElapsed += res.elapsedMs
            val dec = evaluate(res, enabled = true)
            if (dec.triggered) {
                passed += (idx + 1) to dec
            }
        }
        if (passed.isEmpty()) {
            return GroundingDecision(
                triggered = false,
                elapsedMs = totalElapsed,
                skipReason = "no_arabic_pages",
            )
        }
        val combinedText = if (passed.size == 1) {
            passed[0].second.extractedText
        } else {
            passed.joinToString("\n\n") { (imgNum, dec) ->
                "## ص $imgNum — Image $imgNum\n${dec.extractedText}"
            }
        }
        val totalLines = passed.sumOf { it.second.lineCount }
        val weightedMeanConf = if (totalLines > 0) {
            (passed.sumOf { it.second.meanConfidence.toDouble() * it.second.lineCount.toDouble() } / totalLines.toDouble()).toFloat()
        } else {
            passed.map { it.second.meanConfidence }.average().toFloat()
        }
        return GroundingDecision(
            triggered = true,
            groundingBlock = buildGroundingBlock(combinedText),
            extractedText = combinedText,
            arabicCharCount = passed.sumOf { it.second.arabicCharCount },
            meanConfidence = weightedMeanConf,
            elapsedMs = totalElapsed,
            lineCount = totalLines,
            skipReason = "",
        )
    }

    /**
     * Enriches ONLY the outgoing wire prompt (final `"user"` message) with the structured
     * grounding block while preserving the attached image pixels AND leaving the visible UI
     * chat bubble completely untouched.
     */
    fun enrichWireMessages(
        messages: List<WireChatMessage>,
        decision: GroundingDecision,
    ): List<WireChatMessage> {
        if (!decision.triggered || decision.groundingBlock.isBlank()) return messages
        val lastUserIdx = messages.indexOfLast { it.role == "user" }
        if (lastUserIdx < 0) return messages
        val target = messages[lastUserIdx]
        val enrichedContent = if (target.content.isBlank()) {
            decision.groundingBlock
        } else {
            "${target.content.trimEnd()}\n\n${decision.groundingBlock}"
        }
        return messages.mapIndexed { idx, msg ->
            if (idx == lastUserIdx) msg.copy(content = enrichedContent) else msg
        }
    }

    /**
     * Formats the subtle status pill shown on grounded image messages:
     * `"Vision + Waraqa OCR (0.2 s)"` (EN) or `"رؤية + ورقة OCR (0.2 ث)"` (AR).
     */
    fun formatStatusPill(elapsedMs: Double, isArabic: Boolean = false): String {
        val sec = WaraqaOcrSessionManager.formatElapsedSeconds(elapsedMs)
        return if (isArabic) {
            "رؤية + ورقة OCR (${sec.replace(" s", " ث")})"
        } else {
            "Vision + Waraqa OCR ($sec)"
        }
    }
}
