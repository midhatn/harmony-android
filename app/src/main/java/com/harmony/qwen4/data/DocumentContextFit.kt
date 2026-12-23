// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * 1-tap Document Context Auto-Fit recommendation computed directly from Harmony's already-parsed
 * [AttachedDocument] token estimates (`estimatedTokens`) without re-parsing any file!
 */
data class DocumentContextFitAdvice(
    val fitsCurrentContext: Boolean,
    val totalDocumentTokens: Int,
    val totalRequiredTokens: Int,
    val currentContextTokens: Int,
    val suggestedContextTokens: Int,
    val deviceSafeMaxContextTokens: Int,
    val exceedsDeviceSafeMax: Boolean,
    val recommendedChunkTopK: Int,
    val summaryEn: String,
    val summaryAr: String,
)

/**
 * Computes the next RAM-safe context preset (`4K -> 8K -> 16K -> 32K -> 64K -> 128K`) whenever
 * attached documents + active conversation exceed the current context budget, capped strictly at
 * the device's physical-RAM-safe ceiling (so 12 GB phones never trigger LMKD!).
 */
object DocumentContextFit {

    val CONTEXT_PRESETS: List<Int> = listOf(4_096, 8_192, 16_384, 32_768, 65_536, 131_072)
    const val DEFAULT_RESPONSE_RESERVE_TOKENS: Int = 1_536
    const val HIGH_RAM_THRESHOLD_MB: Long = 14_500L
    const val MID_RAM_THRESHOLD_MB: Long = 10_500L

    /**
     * Fails closed to the safe 16K context ceiling when physical RAM telemetry is unavailable
     * (`memTotalMb <= 0L`) so low-RAM devices never OOM (`#137`).
     */
    fun deviceSafeMaxContext(
        memTotalMb: Long,
        streamingKvEnabled: Boolean = false,
    ): Int = when {
        memTotalMb <= 0L -> 16_384
        memTotalMb >= HIGH_RAM_THRESHOLD_MB ->
            if (streamingKvEnabled) 131_072 else 65_536
        memTotalMb >= MID_RAM_THRESHOLD_MB ->
            if (streamingKvEnabled) 65_536 else 32_768
        else -> 16_384
    }

    fun evaluateContextFit(
        attachedDocuments: List<AttachedDocument>,
        conversationTokens: Int,
        activeContextTokens: Int,
        memTotalMb: Long,
        streamingKvEnabled: Boolean = false,
        responseReserveTokens: Int = DEFAULT_RESPONSE_RESERVE_TOKENS,
    ): DocumentContextFitAdvice {
        val docTokens = attachedDocuments.sumOf { it.estimatedTokens.coerceAtLeast(0) }
        val convTokens = conversationTokens.coerceAtLeast(0)
        val reserve = responseReserveTokens.coerceAtLeast(256)
        val required = docTokens + convTokens + reserve
        val currentCtx = activeContextTokens.coerceAtLeast(2_048)
        val safeMax = deviceSafeMaxContext(memTotalMb, streamingKvEnabled)

        if (required <= currentCtx) {
            return DocumentContextFitAdvice(
                fitsCurrentContext = true,
                totalDocumentTokens = docTokens,
                totalRequiredTokens = required,
                currentContextTokens = currentCtx,
                suggestedContextTokens = currentCtx,
                deviceSafeMaxContextTokens = safeMax,
                exceedsDeviceSafeMax = false,
                recommendedChunkTopK = 6,
                summaryEn = "Attached document fits cleanly inside ${formatK(currentCtx)} context.",
                summaryAr = "المستند المرفق يناسب سياق ${formatK(currentCtx)} بالكامل.",
            )
        }

        val nextSafePreset = CONTEXT_PRESETS.firstOrNull { it >= required && it <= safeMax }
        val exceedsMax = nextSafePreset == null
        val suggested = nextSafePreset ?: safeMax
        val topK = if (exceedsMax) 8 else 6

        val en = if (!exceedsMax) {
            "Document needs ~${formatK(required)}. Tap to auto-fit context from ${formatK(currentCtx)} to ${formatK(suggested)} (RAM-safe)."
        } else {
            "Document needs ~${formatK(required)} (exceeds device-safe ${formatK(safeMax)}). Auto-fit to ${formatK(suggested)} with smart chunk retrieval (top-$topK sections)."
        }
        val ar = if (!exceedsMax) {
            "يحتاج المستند ~${formatK(required)}. اضغط لضبط السياق تلقائياً من ${formatK(currentCtx)} إلى ${formatK(suggested)} بأمان."
        } else {
            "يحتاج المستند ~${formatK(required)} (يتجاوز الحد الآمن ${formatK(safeMax)}). اضبط السياق إلى ${formatK(suggested)} مع استرجاع ذكي لأهم $topK مقاطع."
        }

        return DocumentContextFitAdvice(
            fitsCurrentContext = false,
            totalDocumentTokens = docTokens,
            totalRequiredTokens = required,
            currentContextTokens = currentCtx,
            suggestedContextTokens = suggested,
            deviceSafeMaxContextTokens = safeMax,
            exceedsDeviceSafeMax = exceedsMax,
            recommendedChunkTopK = topK,
            summaryEn = en,
            summaryAr = ar,
        )
    }

    private fun formatK(tokens: Int): String {
        return if (tokens >= 1_024 && tokens % 1_024 == 0) {
            "${tokens / 1_024}K"
        } else if (tokens >= 1_000) {
            "${(tokens + 500) / 1_000}K"
        } else {
            "$tokens tok"
        }
    }
}
