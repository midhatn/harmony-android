// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ocr

import androidx.compose.runtime.Immutable
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.WireChatMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Result of Stage 2 local Tajweed/Waqf annotation (`POST /v1/harmony/quran/tajweed`).
 */
@Immutable
data class QuranTajweedAnnotationResult(
    val ok: Boolean,
    val contextBlock: String = "",
    val wordCount: Int = 0,
    val waqfCount: Int = 0,
    val ruleCount: Int = 0,
    val endpointAvailable: Boolean = true,
    val error: String = "",
)

/**
 * Full outcome of Harmony V8's 2-Stage Quran Mushaf Photo Pipeline:
 * 1. Stage 1 (`Q4VLOCR` / `Nuqta-Arabic-OCR-0.8B` via `nativeVlocrRecognizeTiledRgba`):
 *    recovers exact Uthmani Harakat, Dagger Alif (`ٰ`), Alif Wasla (`ٱ`), and all 7 Waqf marks (`ۖ..ۜ`).
 * 2. Stage 2 (`POST /v1/harmony/quran/tajweed` on local `:engine`):
 *    deterministically annotates 1-based word indices, Waqf marks, and classical Hafs 'an 'Asim
 *    Tajweed rules into `<quran_tajweed_analysis>...</quran_tajweed_analysis>` (gracefully falling
 *    back to Stage-1 Uthmani OCR text if the local endpoint is unavailable).
 */
@Immutable
data class QuranMushafPipelineResult(
    val triggered: Boolean,
    val uthmaniText: String = "",
    val injectedBlock: String = "",
    val usedTiledVlocr: Boolean = false,
    val tileCount: Int = 0,
    val ocrElapsedMs: Double = 0.0,
    val tajweedEndpointUsed: Boolean = false,
    val usedFallbackWithoutTajweed: Boolean = false,
    val wordCount: Int = 0,
    val waqfCount: Int = 0,
    val ruleCount: Int = 0,
    val skipReason: String = "",
)

/**
 * Pluggable Stage-2 HTTP client interface so pure JVM unit tests can exercise the full
 * 2-stage Mushaf pipeline (including Ayat Al-Kursi, Surah Al-Mulk, and endpoint fallback)
 * deterministically without binding a live loopback socket.
 */
interface QuranTajweedEndpointClient {
    suspend fun annotateUthmani(
        uthmaniText: String,
        port: Int,
        apiKey: String = "",
        maxBytes: Int = QuranMushafPipeline.DEFAULT_TAJWEED_MAX_BYTES,
    ): QuranTajweedAnnotationResult

    companion object {
        val Unavailable: QuranTajweedEndpointClient = object : QuranTajweedEndpointClient {
            override suspend fun annotateUthmani(
                uthmaniText: String,
                port: Int,
                apiKey: String,
                maxBytes: Int,
            ): QuranTajweedAnnotationResult = QuranTajweedAnnotationResult(
                ok = false,
                endpointAvailable = false,
                error = "Local engine stopped",
            )
        }
    }
}

/**
 * Production loopback OkHttp client calling local `:engine` `POST /v1/harmony/quran/tajweed`.
 */
class OkHttpQuranTajweedClient(
    private val httpClient: OkHttpClient = HarmonyApiClient.sharedBaseOkHttpClient.newBuilder()
        .connectTimeout(750, TimeUnit.MILLISECONDS)
        .readTimeout(2_500, TimeUnit.MILLISECONDS)
        .writeTimeout(1_500, TimeUnit.MILLISECONDS)
        .followSslRedirects(false)
        .build(),
    private val baseUrlOverride: String? = null,
) : QuranTajweedEndpointClient {

    override suspend fun annotateUthmani(
        uthmaniText: String,
        port: Int,
        apiKey: String,
        maxBytes: Int,
    ): QuranTajweedAnnotationResult = withContext(Dispatchers.IO) {
        if (uthmaniText.isBlank()) {
            return@withContext QuranTajweedAnnotationResult(
                ok = false,
                endpointAvailable = true,
                error = "Empty Uthmani text",
            )
        }
        val root = baseUrlOverride?.trimEnd('/') ?: "http://127.0.0.1:$port"
        val payload = JSONObject().apply {
            put("text", uthmaniText)
            put("max_bytes", maxBytes.coerceIn(256, 16_384))
        }.toString()
        val reqBuilder = Request.Builder()
            .url("$root/v1/harmony/quran/tajweed")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
        }
        try {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext QuranTajweedAnnotationResult(
                        ok = false,
                        endpointAvailable = resp.code != 404 && resp.code != 501 && resp.code != 503,
                        error = "HTTP ${resp.code}",
                    )
                }
                val raw = resp.body?.string().orEmpty()
                QuranMushafPipeline.parseTajweedEndpointJson(raw)
            }
        } catch (t: Throwable) {
            QuranTajweedAnnotationResult(
                ok = false,
                endpointAvailable = false,
                error = t.message ?: t.javaClass.simpleName,
            )
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Pure JVM-testable Harmony V8 2-Stage Quran Mushaf Photo Pipeline:
 * `Mushaf Photo -> Q4VLOCR (Nuqta-0.8B nativeVlocrRecognizeTiledRgba) -> POST /v1/harmony/quran/tajweed -> <quran_tajweed_analysis>`
 *
 * Preserves 100% of Uthmani Unicode (`ٰ` U+0670 Dagger Alif, `ٱ` U+0671 Alif Wasla,
 * `ۖ..ۜ` U+06D6..U+06DC Waqf marks, `۝` U+06DD Ayah medallion, Shadda, Harakat) WITHOUT NFC
 * Maddah collapse so downstream `Qwen4-35B-A3B` achieves deterministic Tajweed/Waqf & word-index accuracy.
 */
object QuranMushafPipeline {

    const val DEFAULT_TAJWEED_MAX_BYTES: Int = 4_096
    const val OPEN_TAG: String = "<quran_tajweed_analysis>"
    const val CLOSE_TAG: String = "</quran_tajweed_analysis>"

    private val QURAN_INTENT_KEYWORDS: List<String> = listOf(
        "quran", "qur'an", "mushaf", "tajweed", "tajwid", "waqf", "ayah", "ayat", "surah", "sura",
        "uthmani", "hafs", "idgham", "ikhfa", "iqlab", "izhar", "qalqalah", "madd", "ghunnah",
        "قرآن", "القرآن", "مصحف", "المصحف", "تجويد", "التجويد", "وقف", "الوقف", "آية", "آيات",
        "سورة", "عثماني", "حفص", "إدغام", "إخفاء", "إقلاب", "إظهار", "قلقلة", "مد", "غنة",
    )

    /**
     * Returns `true` if the user's prompt explicitly asks about Quran, Mushaf, Tajweed, or Waqf.
     */
    fun hasQuranPromptIntent(userPrompt: String): Boolean {
        val lower = userPrompt.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        return QURAN_INTENT_KEYWORDS.any { kw -> lower.contains(kw) }
    }

    /**
     * Inspects exact Uthmani Unicode markers (Dagger Alif `U+0670`, Alif Wasla `U+0671`,
     * Waqf signs `U+06D6..U+06DC`, Ayah medallion `U+06DD`, small Quranic marks `U+06DF..U+06ED`,
     * open tanween `U+08F0..U+08F2`, or dense vocalized Harakat) WITHOUT modifying or NFC-collapsing text.
     */
    fun containsUthmaniQuranMarkers(text: String): Boolean {
        if (text.isBlank()) return false
        var arabicLetters = 0
        var harakatCount = 0
        var strongUthmaniMarks = 0
        for (ch in text) {
            val cp = ch.code
            when {
                cp == 0x0670 || // Dagger Alif ٰ
                    cp == 0x0671 || // Alif Wasla ٱ
                    cp in 0x06D6..0x06DD || // Waqf marks ۖ..ۜ + End of Ayah ۝
                    cp in 0x06DF..0x06E8 ||
                    cp in 0x06EA..0x06ED ||
                    cp in 0x08F0..0x08F2 -> {
                    strongUthmaniMarks++
                }
                cp in 0x064B..0x065F -> harakatCount++
                cp in 0x0621..0x064A -> arabicLetters++
            }
        }
        if (strongUthmaniMarks >= 2) return true
        if (strongUthmaniMarks >= 1 && arabicLetters >= 6 && harakatCount >= 4) return true
        // Dense fully vocalized classical Arabic/Quranic verse (>= 12 Arabic letters & >= 35% Harakat ratio)
        return arabicLetters >= 12 && harakatCount.toDouble() / arabicLetters.toDouble() >= 0.35
    }

    /**
     * Decides whether an attached photo should enter the 2-Stage Mushaf pipeline when `Q4VLOCR`
     * (`Nuqta-0.8B`) is installed: triggers for tall Mushaf pages (`height > 1.35 * width`) OR
     * explicit Quran/Tajweed prompts.
     */
    fun shouldAttemptMushafVlocr(
        width: Int,
        height: Int,
        userPrompt: String,
    ): Boolean = WaraqaNativeBridge.shouldAutoTileMushaf(width, height) || hasQuranPromptIntent(userPrompt)

    /**
     * Parses the local `:engine` `POST /v1/harmony/quran/tajweed` RFC 8259 JSON payload.
     * Supports BOTH pre-formatted `"context_block"` AND structured `"words"` / `"waqf"` / `"rules"`.
     */
    fun parseTajweedEndpointJson(rawJson: String): QuranTajweedAnnotationResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return QuranTajweedAnnotationResult(ok = false, error = "Empty Tajweed response")
        }
        return try {
            val root = JSONObject(trimmed)
            val err = root.optString("error", "").trim()
            if (err.isNotEmpty()) {
                return QuranTajweedAnnotationResult(ok = false, error = err)
            }
            val wordsArr = root.optJSONArray("words")
            val waqfArr = root.optJSONArray("waqf") ?: root.optJSONArray("waqfs")
            val rulesArr = root.optJSONArray("rules")
            val wordCount = root.optInt("word_count", wordsArr?.length() ?: 0).coerceAtLeast(0)
            val waqfCount = root.optInt("waqf_count", waqfArr?.length() ?: 0).coerceAtLeast(0)
            val ruleCount = root.optInt("rule_count", rulesArr?.length() ?: 0).coerceAtLeast(0)

            val explicitBlock = root.optString("context_block", "").trim()
            val formattedBlock = when {
                explicitBlock.isNotEmpty() -> ensureWrappedBlock(explicitBlock)
                wordsArr != null || waqfArr != null || rulesArr != null ->
                    formatStructuredAnalysisBlock(wordsArr, waqfArr, rulesArr)
                else -> ""
            }
            if (formattedBlock.isEmpty()) {
                QuranTajweedAnnotationResult(
                    ok = false,
                    wordCount = wordCount,
                    waqfCount = waqfCount,
                    ruleCount = ruleCount,
                    error = "Tajweed response contained no context_block or structured annotations",
                )
            } else {
                QuranTajweedAnnotationResult(
                    ok = true,
                    contextBlock = formattedBlock,
                    wordCount = wordCount,
                    waqfCount = waqfCount,
                    ruleCount = ruleCount,
                    endpointAvailable = true,
                )
            }
        } catch (t: Throwable) {
            QuranTajweedAnnotationResult(
                ok = false,
                error = "Invalid Tajweed JSON: ${t.message ?: t.javaClass.simpleName}",
            )
        }
    }

    /**
     * Executes Harmony V8's full 2-Stage Quran Mushaf Photo Pipeline cleanly without modifying
     * Uthmani diacritics/marks:
     * 1. Runs `Q4VLOCR` (`nativeVlocrRecognizeTiledRgba` for tall Mushaf pages or Quran intent).
     * 2. Verifies Uthmani Quranic markers (or explicit Quran prompt with Arabic OCR output).
     * 3. Calls `POST /v1/harmony/quran/tajweed` via [tajweedClient], gracefully falling back to
     *    a deterministic Stage-1 Uthmani OCR block if the endpoint is unavailable.
     */
    suspend fun runTwoStagePipeline(
        vlocrModelPath: String,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        userPrompt: String,
        enginePort: Int,
        engineApiKey: String = "",
        backend: WaraqaOcrBackend = NativeWaraqaOcrBackend,
        tajweedClient: QuranTajweedEndpointClient = OkHttpQuranTajweedClient(),
        numThreads: Int = WaraqaOcrSessionManager.DEFAULT_NUM_THREADS,
        maxTokens: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_TOKENS,
        maxStrips: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_STRIPS,
    ): QuranMushafPipelineResult {
        if (vlocrModelPath.isBlank()) {
            return QuranMushafPipelineResult(triggered = false, skipReason = "vlocr_model_missing")
        }
        val modelFile = File(vlocrModelPath)
        val container = WaraqaNativeBridge.detectContainerFormat(modelFile)
        if (container != OcrContainerFormat.Q4VLOCR) {
            return QuranMushafPipelineResult(triggered = false, skipReason = "not_q4vlocr_container")
        }
        if (!backend.isAvailable) {
            return QuranMushafPipelineResult(triggered = false, skipReason = "ocr_backend_unavailable")
        }
        if (!WaraqaOcrSessionManager.isValidRgbaBuffer(width, height, rgbaBytes.size)) {
            return QuranMushafPipelineResult(triggered = false, skipReason = "invalid_rgba_buffer")
        }

        val handle = runCatching {
            backend.vlocrOpen(vlocrModelPath, numThreads.coerceIn(1, 8), false)
        }.getOrDefault(0L)
        if (handle <= 0L) {
            return QuranMushafPipelineResult(triggered = false, skipReason = "vlocr_open_failed")
        }

        val forceTile = hasQuranPromptIntent(userPrompt)
        val useTiled = forceTile || WaraqaNativeBridge.shouldAutoTileMushaf(width, height)
        val pageRes = try {
            val rawJson = if (useTiled) {
                backend.vlocrRecognizeTiledRgba(handle, rgbaBytes, width, height, maxTokens, maxStrips)
            } else {
                backend.vlocrRecognizeRgba(handle, rgbaBytes, width, height, maxTokens)
            }
            WaraqaNativeBridge.parseRecognitionJson(rawJson)
        } finally {
            runCatching { backend.vlocrClose(handle) }
        }

        if (!pageRes.isSuccess || pageRes.text.isBlank()) {
            return QuranMushafPipelineResult(
                triggered = false,
                usedTiledVlocr = useTiled,
                ocrElapsedMs = pageRes.elapsedMs,
                skipReason = pageRes.error.ifBlank { "empty_vlocr_output" },
            )
        }

        val uthmaniText = pageRes.text.trim()
        val hasQuranMarkers = containsUthmaniQuranMarkers(uthmaniText)
        val hasArabic = WaraqaVisionGrounder.countArabicScriptChars(uthmaniText) >= WaraqaVisionGrounder.MIN_ARABIC_SCRIPT_CHARS
        if (!hasQuranMarkers && !(hasQuranPromptIntent(userPrompt) && hasArabic)) {
            return QuranMushafPipelineResult(
                triggered = false,
                uthmaniText = uthmaniText,
                usedTiledVlocr = useTiled,
                tileCount = pageRes.tileCount,
                ocrElapsedMs = pageRes.elapsedMs,
                skipReason = "not_quran_mushaf_content",
            )
        }

        val tajweedRes = runCatching {
            tajweedClient.annotateUthmani(
                uthmaniText = uthmaniText,
                port = enginePort,
                apiKey = engineApiKey,
                maxBytes = DEFAULT_TAJWEED_MAX_BYTES,
            )
        }.getOrElse {
            QuranTajweedAnnotationResult(
                ok = false,
                endpointAvailable = false,
                error = it.message ?: it.javaClass.simpleName,
            )
        }

        return if (tajweedRes.ok && tajweedRes.contextBlock.isNotBlank()) {
            val combined = buildString {
                append(tajweedRes.contextBlock.trim())
                if (!tajweedRes.contextBlock.contains(uthmaniText.take(24))) {
                    append("\n[Verified Uthmani OCR (Nuqta-0.8B)]\n")
                    append(uthmaniText)
                    append("\n[/Verified Uthmani OCR]")
                }
            }
            QuranMushafPipelineResult(
                triggered = true,
                uthmaniText = uthmaniText,
                injectedBlock = combined,
                usedTiledVlocr = useTiled,
                tileCount = pageRes.tileCount.coerceAtLeast(if (useTiled) 1 else 0),
                ocrElapsedMs = pageRes.elapsedMs,
                tajweedEndpointUsed = true,
                usedFallbackWithoutTajweed = false,
                wordCount = tajweedRes.wordCount,
                waqfCount = tajweedRes.waqfCount,
                ruleCount = tajweedRes.ruleCount,
            )
        } else {
            // Graceful fallback when /v1/harmony/quran/tajweed is unavailable: preserve exact Stage-1 Uthmani OCR
            val fallbackBlock = buildFallbackUthmaniBlock(uthmaniText)
            QuranMushafPipelineResult(
                triggered = true,
                uthmaniText = uthmaniText,
                injectedBlock = fallbackBlock,
                usedTiledVlocr = useTiled,
                tileCount = pageRes.tileCount.coerceAtLeast(if (useTiled) 1 else 0),
                ocrElapsedMs = pageRes.elapsedMs,
                tajweedEndpointUsed = false,
                usedFallbackWithoutTajweed = true,
                skipReason = tajweedRes.error,
            )
        }
    }

    /**
     * Injects the deterministic `<quran_tajweed_analysis>` block into ONLY the outgoing final
     * `"user"` [WireChatMessage] so `Qwen4-35B-A3B` reasons over exact Uthmani spelling, Waqf,
     * word indices, and Tajweed rules while keeping the visible chat bubble clean.
     */
    fun enrichWireMessages(
        messages: List<WireChatMessage>,
        result: QuranMushafPipelineResult,
    ): List<WireChatMessage> {
        if (!result.triggered || result.injectedBlock.isBlank()) return messages
        val lastUserIdx = messages.indexOfLast { it.role == "user" }
        if (lastUserIdx < 0) return messages
        val target = messages[lastUserIdx]
        val enriched = if (target.content.isBlank()) {
            result.injectedBlock
        } else {
            "${target.content.trimEnd()}\n\n${result.injectedBlock}"
        }
        return messages.mapIndexed { idx, msg ->
            if (idx == lastUserIdx) msg.copy(content = enriched) else msg
        }
    }

    fun buildFallbackUthmaniBlock(uthmaniText: String): String {
        val safe = sanitizeEmbeddedTagInjection(uthmaniText.trim())
        if (safe.isEmpty()) return ""
        return buildString {
            append(OPEN_TAG)
            append('\n')
            append("""{"mode":"uthmani_ocr_only","note":"Deterministic Tajweed endpoint unavailable; trust exact Uthmani Harakat, Dagger Alif, Alif Wasla, and Waqf marks below."}""")
            append('\n')
            append(safe)
            append('\n')
            append(CLOSE_TAG)
        }
    }

    private fun ensureWrappedBlock(block: String): String {
        val trimmed = block.trim()
        if (trimmed.startsWith(OPEN_TAG) && trimmed.endsWith(CLOSE_TAG)) {
            return trimmed
        }
        val safeInner = sanitizeEmbeddedTagInjection(trimmed)
        return "$OPEN_TAG\n$safeInner\n$CLOSE_TAG"
    }

    private fun formatStructuredAnalysisBlock(
        words: JSONArray?,
        waqf: JSONArray?,
        rules: JSONArray?,
    ): String {
        val payload = JSONObject().apply {
            if (words != null) put("words", words)
            if (waqf != null) put("waqf", waqf)
            if (rules != null) put("rules", rules)
        }
        return "$OPEN_TAG\n${payload}\n$CLOSE_TAG"
    }

    private fun sanitizeEmbeddedTagInjection(text: String): String =
        text.replace(OPEN_TAG, "(quran_tajweed_analysis)")
            .replace(CLOSE_TAG, "(/quran_tajweed_analysis)")
}
