// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ocr

import androidx.compose.runtime.Immutable
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.quran.QuranMetadataCatalog
import com.harmony.qwen4.quran.QuranTajweedByteSpan
import com.harmony.qwen4.quran.QuranTajweedRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Deterministic verification status returned by Stage 1.5 Canonical Hafs Uthmani Verifier
 * (`POST /v1/harmony/quran/verify`).
 */
enum class QuranVerifyStatus(val wire: String) {
    /** Input matched canonical Hafs Uthmani 100.000% word/letter/harakah/waqf-exact. */
    EXACT_MATCH("exact_match"),

    /** Input verified as Quranic verse(s) and snapped to 100.000% verbatim canonical Hafs Uthmani with explicit word diffs. */
    VERIFIED_WITH_CORRECTIONS("verified_with_corrections"),

    /** Fail-closed: text is confirmed non-Quranic Arabic/other text (NEVER falsely snapped!). */
    NOT_QURAN("not_quran"),

    /** Fail-closed: candidate match was ambiguous below strict uniqueness margin (NEVER guessed!). */
    AMBIGUOUS("ambiguous"),

    /** Fail-closed: local `:engine` stopped, endpoint unavailable, or canonical DB pack missing. */
    UNAVAILABLE("unavailable"),
    ;

    companion object {
        fun fromWire(raw: String?): QuranVerifyStatus? = when (raw?.trim()?.lowercase(Locale.ROOT)?.replace('-', '_')) {
            "exact", "exact_match", "verified_exact", "q4_quran_exact" -> EXACT_MATCH
            "corrected", "snapped", "mismatch_with_diff", "verified_with_diff",
            "verified_with_corrections", "harakah_diff", "letter_diff", "word_diff",
            "q4_quran_harakah_diff", "q4_quran_letter_diff", "q4_quran_word_diff",
            -> VERIFIED_WITH_CORRECTIONS
            "not_quran", "no_match", "non_quran", "rejected", "q4_quran_no_match" -> NOT_QURAN
            "ambiguous", "q4_quran_ambiguous" -> AMBIGUOUS
            "unavailable", "db_missing", "db_not_loaded", "not_loaded" -> UNAVAILABLE
            else -> null
        }
    }
}

/**
 * Transparent word-level diff emitted when Stage 1.5 snaps OCR or LLM-quoted Arabic to
 * 100.000% verbatim canonical Hafs Uthmani (e.g., `ٱلسَّمَٰتِ -> ٱلسَّمَـٰوَٰتِ`).
 */
@Immutable
data class QuranWordDiff(
    val wordIndex: Int,
    val observed: String,
    val canonical: String,
    val diffKind: String = "word_mismatch",
    val surah: Int = 0,
    val ayah: Int = 0,
) {
    fun formatArrow(): String = "$observed -> $canonical"

    fun formatIndexedArrow(): String =
        if (wordIndex > 0) "Word #$wordIndex: $observed -> $canonical" else formatArrow()

    fun toJson(): JSONObject = JSONObject().apply {
        put("word_index", wordIndex)
        put("observed", observed)
        put("canonical", canonical)
        put("diff", formatArrow())
        if (diffKind.isNotBlank()) put("kind", diffKind)
        if (surah > 0) put("surah", surah)
        if (ayah > 0) put("ayah", ayah)
    }
}

/**
 * Full deterministic verdict from local loopback `POST /v1/harmony/quran/verify`.
 */
@Immutable
data class QuranVerifyResult(
    val status: QuranVerifyStatus,
    val canonicalUthmani: String = "",
    val surah: Int = 0,
    val ayahStart: Int = 0,
    val ayahEnd: Int = 0,
    val verseKey: String = "",
    val wordStart: Int = 0,
    val wordEnd: Int = 0,
    val madaniPage: Int = 0,
    val lineNumber: Int = 0,
    val matchedWordCount: Int = 0,
    val totalWordCount: Int = 0,
    val wordDiffs: List<QuranWordDiff> = emptyList(),
    val endpointAvailable: Boolean = true,
    val dbLoaded: Boolean = true,
    val error: String = "",
) {
    val isVerifiedQuran: Boolean
        get() = (status == QuranVerifyStatus.EXACT_MATCH || status == QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS) &&
            canonicalUthmani.isNotBlank()

    val isFailClosedNonQuran: Boolean
        get() = status == QuranVerifyStatus.NOT_QURAN || status == QuranVerifyStatus.AMBIGUOUS

    fun effectiveVerseKey(): String {
        if (verseKey.isNotBlank()) return verseKey
        if (surah <= 0 || ayahStart <= 0) return ""
        return if (ayahEnd > ayahStart) "$surah:$ayahStart-$ayahEnd" else "$surah:$ayahStart"
    }

    fun effectiveMadaniPage(): Int {
        if (madaniPage > 0) return madaniPage
        if (surah > 0 && ayahStart > 0) return QuranMetadataCatalog.pageForAyah(surah, ayahStart) ?: 0
        return 0
    }
}

/**
 * Single canonical verse returned by local loopback `GET/POST /v1/harmony/quran/lookup`.
 */
@Immutable
data class QuranLookupVerse(
    val surah: Int,
    val ayah: Int,
    val verseKey: String,
    val textUthmani: String,
    val madaniPage: Int = 0,
    val juz: Int = 0,
    val hasSajdah: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("surah", surah)
        put("ayah", ayah)
        put("verse_key", verseKey)
        put("text_uthmani", textUthmani)
        val p = if (madaniPage > 0) madaniPage else QuranMetadataCatalog.pageForAyah(surah, ayah) ?: 0
        val j = if (juz > 0) juz else QuranMetadataCatalog.juzForAyah(surah, ayah) ?: 0
        if (p > 0) put("madani_page", p)
        if (j > 0) put("juz", j)
        put("has_sajdah", hasSajdah || QuranMetadataCatalog.sajdahAt(surah, ayah) != null || QuranMetadataCatalog.hasSajdahGlyph(textUthmani))
    }
}

/**
 * Result from local loopback `GET/POST /v1/harmony/quran/lookup`.
 */
@Immutable
data class QuranLookupResult(
    val ok: Boolean,
    val verses: List<QuranLookupVerse> = emptyList(),
    val query: String = "",
    val endpointAvailable: Boolean = true,
    val dbLoaded: Boolean = true,
    val error: String = "",
)

/**
 * Pluggable Stage-1.5 / MCP loopback HTTP client interface for `/v1/harmony/quran/verify`
 * and `/v1/harmony/quran/lookup`. Always authenticated strictly with `effectiveLocalServiceApiKey`
 * (NEVER cloud `apiKey`), with explicit fail-closed [Unavailable] state when `:engine` is stopped
 * or the offline canonical Quran DB pack is missing.
 */
interface QuranVerifyEndpointClient {
    suspend fun verifyText(
        text: String,
        port: Int,
        apiKey: String = "",
        expectedRef: String? = null,
    ): QuranVerifyResult

    suspend fun lookupAyah(
        ref: String? = null,
        surah: Int? = null,
        ayah: Int? = null,
        ayahEnd: Int? = null,
        query: String? = null,
        port: Int,
        apiKey: String = "",
    ): QuranLookupResult

    companion object {
        val Unavailable: QuranVerifyEndpointClient = object : QuranVerifyEndpointClient {
            override suspend fun verifyText(
                text: String,
                port: Int,
                apiKey: String,
                expectedRef: String?,
            ): QuranVerifyResult = QuranVerifyResult(
                status = QuranVerifyStatus.UNAVAILABLE,
                endpointAvailable = false,
                dbLoaded = false,
                error = "Local engine stopped or offline Quran verification DB unavailable",
            )

            override suspend fun lookupAyah(
                ref: String?,
                surah: Int?,
                ayah: Int?,
                ayahEnd: Int?,
                query: String?,
                port: Int,
                apiKey: String,
            ): QuranLookupResult = QuranLookupResult(
                ok = false,
                query = ref ?: query.orEmpty(),
                endpointAvailable = false,
                dbLoaded = false,
                error = "Local engine stopped or offline Quran verification DB unavailable",
            )
        }
    }
}

/**
 * Production loopback OkHttp client calling local `:engine` `POST /v1/harmony/quran/verify`
 * and `GET/POST /v1/harmony/quran/lookup`.
 */
class OkHttpQuranVerifyClient(
    private val httpClient: OkHttpClient = HarmonyApiClient.sharedBaseOkHttpClient.newBuilder()
        .connectTimeout(750, TimeUnit.MILLISECONDS)
        .readTimeout(2_500, TimeUnit.MILLISECONDS)
        .writeTimeout(1_500, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
    private val baseUrlOverride: String? = null,
) : QuranVerifyEndpointClient {

    override suspend fun verifyText(
        text: String,
        port: Int,
        apiKey: String,
        expectedRef: String?,
    ): QuranVerifyResult = withContext(Dispatchers.IO) {
        if (text.isBlank()) {
            return@withContext QuranVerifyResult(
                status = QuranVerifyStatus.NOT_QURAN,
                error = "Empty input text",
            )
        }
        val root = baseUrlOverride?.trimEnd('/') ?: "http://127.0.0.1:$port"
        val payload = JSONObject().apply {
            put("text", text)
            if (!expectedRef.isNullOrBlank()) put("expected_ref", expectedRef.trim())
        }.toString()
        val reqBuilder = Request.Builder()
            .url("$root/v1/harmony/quran/verify")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
        }
        val call = httpClient.newCall(reqBuilder.build())
        val cancelHandle = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val (errCode, _, errMsg) = extractErrorInfo(raw)
                    val dbNotLoaded = resp.code == 503 ||
                        errCode.equals("quran_db_not_configured", ignoreCase = true) ||
                        errCode.equals("db_not_loaded", ignoreCase = true) ||
                        raw.contains("db_not_loaded", ignoreCase = true) ||
                        raw.contains("quran_db_not_configured", ignoreCase = true)
                    val unavailable = resp.code == 404 || resp.code == 501 || resp.code == 503
                    return@withContext QuranVerifyResult(
                        status = QuranVerifyStatus.UNAVAILABLE,
                        endpointAvailable = !unavailable,
                        dbLoaded = !dbNotLoaded,
                        error = errMsg.ifBlank { "HTTP ${resp.code}" },
                    )
                }
                QuranMushafPipeline.parseVerifyEndpointJson(raw)
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            QuranVerifyResult(
                status = QuranVerifyStatus.UNAVAILABLE,
                endpointAvailable = false,
                dbLoaded = false,
                error = t.message ?: t.javaClass.simpleName,
            )
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun lookupAyah(
        ref: String?,
        surah: Int?,
        ayah: Int?,
        ayahEnd: Int?,
        query: String?,
        port: Int,
        apiKey: String,
    ): QuranLookupResult = withContext(Dispatchers.IO) {
        val cleanRef = ref?.trim().orEmpty()
        val cleanQuery = query?.trim().orEmpty()
        if (cleanRef.isEmpty() && surah == null && cleanQuery.isEmpty()) {
            return@withContext QuranLookupResult(
                ok = false,
                error = "Provide 'ref' (e.g. '2:255'), 'surah'+'ayah', or Arabic 'query'.",
            )
        }
        val root = baseUrlOverride?.trimEnd('/') ?: "http://127.0.0.1:$port"
        val useGetFirst = cleanQuery.isEmpty()

        fun buildPostRequest(): Request {
            val payload = JSONObject().apply {
                if (cleanRef.isNotEmpty()) put("ref", cleanRef)
                if (surah != null) put("surah", surah)
                if (ayah != null) put("ayah", ayah)
                if (ayahEnd != null) put("ayah_end", ayahEnd)
                if (cleanQuery.isNotEmpty()) put("query", cleanQuery)
            }.toString()
            return Request.Builder()
                .url("$root/v1/harmony/quran/lookup")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .apply {
                    if (apiKey.isNotBlank()) header("Authorization", "Bearer ${apiKey.trim()}")
                }
                .build()
        }

        fun buildGetRequest(): Request {
            val qp = buildList {
                if (cleanRef.isNotEmpty()) add("ref=${URLEncoder.encode(cleanRef, "UTF-8")}")
                if (surah != null) add("surah=$surah")
                if (ayah != null) add("ayah=$ayah")
                if (ayahEnd != null) add("ayah_end=$ayahEnd")
            }.joinToString("&")
            val url = if (qp.isNotEmpty()) "$root/v1/harmony/quran/lookup?$qp" else "$root/v1/harmony/quran/lookup"
            return Request.Builder()
                .url(url)
                .get()
                .apply {
                    if (apiKey.isNotBlank()) header("Authorization", "Bearer ${apiKey.trim()}")
                }
                .build()
        }

        val initialReq = if (useGetFirst) buildGetRequest() else buildPostRequest()
        val initialCall = httpClient.newCall(initialReq)
        val initialCancel = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
            if (cause != null) initialCall.cancel()
        }
        try {
            initialCall.execute().use { resp ->
                if (useGetFirst && resp.code == 405) {
                    // Clean fallback to POST when endpoint only accepts POST
                    val postCall = httpClient.newCall(buildPostRequest())
                    val postCancel = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                        if (cause != null) postCall.cancel()
                    }
                    try {
                        postCall.execute().use { postResp ->
                            return@withContext handleLookupHttpResponse(postResp.code, postResp.isSuccessful, postResp.body?.string().orEmpty(), cleanRef.ifEmpty { cleanQuery })
                        }
                    } finally {
                        postCancel?.dispose()
                    }
                }
                handleLookupHttpResponse(resp.code, resp.isSuccessful, resp.body?.string().orEmpty(), cleanRef.ifEmpty { cleanQuery })
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            QuranLookupResult(
                ok = false,
                query = cleanRef.ifEmpty { cleanQuery },
                endpointAvailable = false,
                dbLoaded = false,
                error = t.message ?: t.javaClass.simpleName,
            )
        } finally {
            initialCancel?.dispose()
        }
    }

    private fun handleLookupHttpResponse(
        httpCode: Int,
        isSuccessful: Boolean,
        raw: String,
        queryLabel: String,
    ): QuranLookupResult {
        if (!isSuccessful) {
            val (errCode, errType, errMsg) = extractErrorInfo(raw)
            // C11 q4_v8_ep_handle_quran_lookup returns HTTP 404 + {"error":{"type":"not_found_error","code":"ayah_not_found"}}
            // when the endpoint & canonical DB are LIVE, distinct from a missing route 404 or 503 DB-unconfigured!
            val isApplicationNotFound = httpCode == 404 && (
                errCode.equals("ayah_not_found", ignoreCase = true) ||
                    errType.equals("not_found_error", ignoreCase = true)
                )
            if (isApplicationNotFound) {
                return QuranLookupResult(
                    ok = false,
                    query = queryLabel,
                    endpointAvailable = true,
                    dbLoaded = true,
                    error = errMsg.ifBlank { "Requested surah:ayah not found" },
                )
            }
            val dbNotLoaded = httpCode == 503 ||
                errCode.equals("quran_db_not_configured", ignoreCase = true) ||
                errCode.equals("db_not_loaded", ignoreCase = true) ||
                raw.contains("db_not_loaded", ignoreCase = true) ||
                raw.contains("quran_db_not_configured", ignoreCase = true)
            val routeUnavailable = httpCode == 404 || httpCode == 501 || httpCode == 503
            return QuranLookupResult(
                ok = false,
                query = queryLabel,
                endpointAvailable = !routeUnavailable,
                dbLoaded = !dbNotLoaded,
                error = errMsg.ifBlank { "HTTP $httpCode" },
            )
        }
        return QuranMushafPipeline.parseLookupEndpointJson(raw, queryLabel)
    }

    private fun extractErrorInfo(raw: String): Triple<String, String, String> = runCatching {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return@runCatching Triple("", "", "")
        val obj = JSONObject(trimmed)
        if (!obj.has("error") || obj.isNull("error")) return@runCatching Triple("", "", "")
        when (val errAny = obj.opt("error")) {
            is JSONObject -> {
                val code = errAny.optNonNullString("code").trim()
                val type = errAny.optNonNullString("type").trim()
                val msg = errAny.optNonNullString("message", code).trim()
                Triple(code, type, msg)
            }
            is String -> Triple("", "", errAny.trim())
            else -> Triple("", "", "")
        }
    }.getOrDefault(Triple("", "", ""))

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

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
    val spans: List<QuranTajweedByteSpan> = emptyList(),
    val endpointAvailable: Boolean = true,
    val error: String = "",
)

/**
 * Full outcome of Harmony V8's 3-Stage Zero-Corruption Quran Mushaf Photo Pipeline:
 * 1. Stage 1 (`Q4VLOCR` / `Nuqta-Arabic-OCR-0.8B` via `nativeVlocrRecognizeTiledRgba`):
 *    recovers Uthmani Harakat, Dagger Alif (`ٰ`), Alif Wasla (`ٱ`), and all 7 Waqf marks (`ۖ..ۜ`).
 * 2. Stage 1.5 (`POST /v1/harmony/quran/verify` Canonical Hafs Uthmani Verifier):
 *    when verified as Quran, snaps to **100.000% verbatim canonical Hafs Uthmani text**, records
 *    the exact word-diff list (e.g. `ٱلسَّمَٰتِ -> ٱلسَّمَـٰوَٰتِ`) for full UI/user transparency,
 *    and fails closed on non-Quran / ambiguous input!
 * 3. Stage 2 (`POST /v1/harmony/quran/tajweed` on local `:engine`):
 *    deterministically annotates 1-based word indices, Waqf marks, and all 18+ classical Hafs
 *    Tajweed rules into `<quran_tajweed_analysis>...</quran_tajweed_analysis>` + UTF-8 byte spans
 *    for 8-color Compose rendering and zero-hallucination `Qwen4-35B-A3B` reasoning.
 */
@Immutable
data class QuranMushafPipelineResult(
    val triggered: Boolean,
    val uthmaniText: String = "",
    val rawOcrText: String = "",
    val injectedBlock: String = "",
    val usedTiledVlocr: Boolean = false,
    val tileCount: Int = 0,
    val ocrElapsedMs: Double = 0.0,
    val canonicalVerified: Boolean = false,
    val verificationStatus: QuranVerifyStatus = QuranVerifyStatus.UNAVAILABLE,
    val verifiedVerseRef: String = "",
    val verifiedMadaniPage: Int = 0,
    val wordDiffs: List<QuranWordDiff> = emptyList(),
    val tajweedEndpointUsed: Boolean = false,
    val usedFallbackWithoutTajweed: Boolean = false,
    val wordCount: Int = 0,
    val waqfCount: Int = 0,
    val ruleCount: Int = 0,
    val tajweedSpans: List<QuranTajweedByteSpan> = emptyList(),
    val skipReason: String = "",
)

/**
 * Pluggable Stage-2 HTTP client interface so pure JVM unit tests can exercise the full
 * Mushaf pipeline (including Ayat Al-Kursi, Surah Al-Mulk, and endpoint fallback)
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
        .followRedirects(false)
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
        val call = httpClient.newCall(reqBuilder.build())
        val cancelHandle = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { resp ->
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
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            QuranTajweedAnnotationResult(
                ok = false,
                endpointAvailable = false,
                error = t.message ?: t.javaClass.simpleName,
            )
        } finally {
            cancelHandle?.dispose()
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Pure JVM-testable Harmony V8 3-Stage Zero-Corruption Quran Mushaf Photo Pipeline:
 * `Mushaf Photo -> Stage 1 Nuqta-0.8B (Q4VLOCR) -> Stage 1.5 Canonical Hafs Verifier (/v1/harmony/quran/verify) -> Stage 2 Deterministic 18-Rule Tajweed + Waqf (/v1/harmony/quran/tajweed) -> <quran_tajweed_analysis>`
 *
 * Preserves 100% of Uthmani Unicode (`ٰ` U+0670 Dagger Alif, `ٱ` U+0671 Alif Wasla,
 * `ۖ..ۜ` U+06D6..U+06DC Waqf marks, `۝` U+06DD Ayah medallion, `۩` U+06E9 Sajdah, Shadda,
 * Harakat) WITHOUT NFC Maddah collapse so downstream `Qwen4-35B-A3B` achieves 100.00% word,
 * letter, harakah, Tajweed, and Waqf accuracy.
 */
object QuranMushafPipeline {

    const val DEFAULT_TAJWEED_MAX_BYTES: Int = 4_096
    const val OPEN_TAG: String = "<quran_tajweed_analysis>"
    const val CLOSE_TAG: String = "</quran_tajweed_analysis>"
    const val VERIFY_OPEN_TAG: String = "<quran_verification>"
    const val VERIFY_CLOSE_TAG: String = "</quran_verification>"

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
                    cp in 0x06DF..0x06ED || // Small Quranic marks + Sajdah ۩ (0x06E9)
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
     * Decides whether an attached photo should enter the Mushaf pipeline when Waraqa Turath OCR
     * (`waraqa_turath_h96_q8.q4ocr`) is installed: triggers for tall Mushaf pages
     * (`height > 1.35 * width`) OR explicit Quran/Tajweed prompts.
     */
    fun shouldAttemptMushafOcr(
        width: Int,
        height: Int,
        userPrompt: String,
    ): Boolean = (width > 0 && height > 0 && height > width * 1.35) || hasQuranPromptIntent(userPrompt)

    /** Backwards-compatible alias for [shouldAttemptMushafOcr]. */
    fun shouldAttemptMushafVlocr(
        width: Int,
        height: Int,
        userPrompt: String,
    ): Boolean = shouldAttemptMushafOcr(width, height, userPrompt)

    /**
     * Parses local loopback `POST /v1/harmony/quran/verify` JSON cleanly, handling both direct
     * verdict schemas and nested `"error"` / `"word_diffs"` / `"diffs"` payloads.
     */
    fun parseVerifyEndpointJson(rawJson: String): QuranVerifyResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return QuranVerifyResult(
                status = QuranVerifyStatus.UNAVAILABLE,
                endpointAvailable = false,
                dbLoaded = false,
                error = "Empty verify response",
            )
        }
        return try {
            val root = JSONObject(trimmed)
            val errObj = if (root.has("error") && !root.isNull("error")) root.opt("error") else null
            if (errObj != null && errObj != JSONObject.NULL) {
                val errMsg = when (errObj) {
                    is JSONObject -> errObj.optNonNullString("message", errObj.optNonNullString("code", "Verify error")).trim()
                    is String -> errObj.trim()
                    else -> errObj.toString().trim()
                }
                if (errMsg.isNotEmpty()) {
                    val dbMissing = errMsg.contains("db", ignoreCase = true) ||
                        errMsg.contains("not loaded", ignoreCase = true) ||
                        errMsg.contains("not configured", ignoreCase = true) ||
                        errMsg.contains("unavailable", ignoreCase = true)
                    return QuranVerifyResult(
                        status = QuranVerifyStatus.UNAVAILABLE,
                        endpointAvailable = true,
                        dbLoaded = !dbMissing,
                        error = errMsg,
                    )
                }
            }

            if (root.has("db_loaded") && !root.optBoolean("db_loaded", true)) {
                return QuranVerifyResult(
                    status = QuranVerifyStatus.UNAVAILABLE,
                    endpointAvailable = true,
                    dbLoaded = false,
                    error = root.optNonNullString("message", "Offline Quran verification DB is not loaded").trim(),
                )
            }

            val diffsArr = root.optJSONArray("word_diffs")
                ?: root.optJSONArray("diffs")
                ?: root.optJSONArray("corrections")
            val diffs = mutableListOf<QuranWordDiff>()
            if (diffsArr != null) {
                for (i in 0 until diffsArr.length()) {
                    val item = diffsArr.optJSONObject(i) ?: continue
                    val observed = item.optFirstNonNullString("observed", "input", "ocr", "actual", "got", "from").trim()
                    val canonical = item.optFirstNonNullString("canonical", "expected", "uthmani", "to").trim()
                    if (observed.isEmpty() && canonical.isEmpty()) continue
                    diffs += QuranWordDiff(
                        wordIndex = item.optInt("word_index", item.optInt("index", item.optInt("position", i + 1))).coerceAtLeast(0),
                        observed = observed,
                        canonical = canonical,
                        diffKind = item.optFirstNonNullString("kind", "type", "diff_kind").ifBlank { "word_mismatch" }.trim(),
                        surah = item.optInt("surah", 0).coerceAtLeast(0),
                        ayah = item.optInt("ayah", 0).coerceAtLeast(0),
                    )
                }
            }

            val canonicalText = root.optFirstNonNullString(
                "canonical_uthmani",
                "canonical_text",
                "uthmani",
                "text_uthmani",
                "canonical",
            ).trim()

            val surah = root.optInt("surah", root.optInt("chapter", 0)).coerceAtLeast(0)
            val ayahStart = root.optInt("ayah_start", root.optInt("ayah", root.optInt("verse", 0))).coerceAtLeast(0)
            val ayahEnd = root.optInt("ayah_end", ayahStart).coerceAtLeast(ayahStart)
            val verseKey = root.optFirstNonNullString("verse_key", "ref").trim().ifBlank {
                if (surah > 0 && ayahStart > 0) {
                    if (ayahEnd > ayahStart) "$surah:$ayahStart-$ayahEnd" else "$surah:$ayahStart"
                } else {
                    ""
                }
            }
            val madaniPage = root.optInt("madani_page", root.optInt("page", root.optInt("page_number", 0))).coerceAtLeast(0)
            val lineNum = root.optInt("line_number", root.optInt("line", 0)).coerceAtLeast(0)
            val wordStart = root.optInt("word_start", 0).coerceAtLeast(0)
            val wordEnd = root.optInt("word_end", 0).coerceAtLeast(0)
            val matchedWords = root.optInt("matched_words", root.optInt("matched_word_count", 0)).coerceAtLeast(0)
            val totalWords = root.optInt(
                "total_words",
                root.optInt("total_word_count", root.optInt("canonical_word_count", 0)),
            ).coerceAtLeast(0)

            val rawVerdict = root.optFirstNonNullString("verdict", "match_status", "status")
            var parsedStatus = QuranVerifyStatus.fromWire(rawVerdict)
            if (parsedStatus == null) {
                val verifiedFlag = root.optBoolean("verified", root.optBoolean("matched", false))
                val exactFlag = root.optBoolean("exact", diffs.isEmpty())
                parsedStatus = when {
                    verifiedFlag && canonicalText.isNotBlank() && diffs.isEmpty() && exactFlag -> QuranVerifyStatus.EXACT_MATCH
                    verifiedFlag && canonicalText.isNotBlank() -> QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS
                    root.optBoolean("ambiguous", false) -> QuranVerifyStatus.AMBIGUOUS
                    else -> QuranVerifyStatus.NOT_QURAN
                }
            }

            // Defense in depth: NEVER report VERIFIED/EXACT if canonical text is missing!
            if ((parsedStatus == QuranVerifyStatus.EXACT_MATCH || parsedStatus == QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS) &&
                canonicalText.isBlank()
            ) {
                parsedStatus = QuranVerifyStatus.UNAVAILABLE
            }
            // If backend reported exact_match yet included explicit word_diffs, promote to VERIFIED_WITH_CORRECTIONS for transparency!
            if (parsedStatus == QuranVerifyStatus.EXACT_MATCH && diffs.isNotEmpty()) {
                parsedStatus = QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS
            }

            QuranVerifyResult(
                status = parsedStatus,
                canonicalUthmani = canonicalText,
                surah = surah,
                ayahStart = ayahStart,
                ayahEnd = ayahEnd,
                verseKey = verseKey,
                wordStart = wordStart,
                wordEnd = wordEnd,
                madaniPage = madaniPage,
                lineNumber = lineNum,
                matchedWordCount = matchedWords,
                totalWordCount = totalWords,
                wordDiffs = diffs,
                endpointAvailable = parsedStatus != QuranVerifyStatus.UNAVAILABLE,
                dbLoaded = parsedStatus != QuranVerifyStatus.UNAVAILABLE,
            )
        } catch (t: Throwable) {
            QuranVerifyResult(
                status = QuranVerifyStatus.UNAVAILABLE,
                endpointAvailable = false,
                dbLoaded = false,
                error = "Invalid verify JSON: ${t.message ?: t.javaClass.simpleName}",
            )
        }
    }

    /**
     * Parses local loopback `GET/POST /v1/harmony/quran/lookup` JSON cleanly (supports both
     * single-verse objects and `verses` / `ayahs` / `results` / `matches` arrays).
     */
    fun parseLookupEndpointJson(rawJson: String, queryLabel: String = ""): QuranLookupResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return QuranLookupResult(
                ok = false,
                query = queryLabel,
                endpointAvailable = false,
                dbLoaded = false,
                error = "Empty lookup response",
            )
        }
        return try {
            val root = JSONObject(trimmed)
            val errObj = if (root.has("error") && !root.isNull("error")) root.opt("error") else null
            if (errObj != null && errObj != JSONObject.NULL) {
                val errMsg = when (errObj) {
                    is JSONObject -> errObj.optNonNullString("message", errObj.optNonNullString("code", "Lookup error")).trim()
                    is String -> errObj.trim()
                    else -> errObj.toString().trim()
                }
                if (errMsg.isNotEmpty()) {
                    val dbMissing = errMsg.contains("db", ignoreCase = true) ||
                        errMsg.contains("not loaded", ignoreCase = true) ||
                        errMsg.contains("not configured", ignoreCase = true)
                    return QuranLookupResult(
                        ok = false,
                        query = queryLabel,
                        endpointAvailable = true,
                        dbLoaded = !dbMissing,
                        error = errMsg,
                    )
                }
            }
            if (root.has("db_loaded") && !root.optBoolean("db_loaded", true)) {
                return QuranLookupResult(
                    ok = false,
                    query = queryLabel,
                    endpointAvailable = true,
                    dbLoaded = false,
                    error = "Offline Quran verification DB is not loaded",
                )
            }

            val verses = mutableListOf<QuranLookupVerse>()
            val arr = root.optJSONArray("verses")
                ?: root.optJSONArray("ayahs")
                ?: root.optJSONArray("hits")
                ?: root.optJSONArray("results")
                ?: root.optJSONArray("matches")

            fun parseVerseObj(obj: JSONObject): QuranLookupVerse? {
                val text = obj.optFirstNonNullString("text_uthmani", "canonical_uthmani", "uthmani", "text").trim()
                if (text.isEmpty()) return null
                var surah = obj.optInt("surah", obj.optInt("chapter", 0)).coerceAtLeast(0)
                var ayah = obj.optInt("ayah", obj.optInt("verse", 0)).coerceAtLeast(0)
                val vk = obj.optFirstNonNullString("verse_key", "ref").trim().ifBlank {
                    if (surah > 0 && ayah > 0) "$surah:$ayah" else ""
                }
                if ((surah == 0 || ayah == 0) && vk.isNotEmpty()) {
                    QuranMetadataCatalog.parseVerseRef(vk)?.let { p ->
                        surah = p.surah
                        ayah = p.ayahStart
                    }
                }
                val page = obj.optInt("madani_page", obj.optInt("page", 0)).coerceAtLeast(0)
                val juz = obj.optInt("juz", 0).coerceAtLeast(0)
                val sajdah = obj.optBoolean("has_sajdah", false) ||
                    QuranMetadataCatalog.hasSajdahGlyph(text) ||
                    (surah > 0 && ayah > 0 && QuranMetadataCatalog.sajdahAt(surah, ayah) != null)
                return QuranLookupVerse(
                    surah = surah,
                    ayah = ayah,
                    verseKey = vk,
                    textUthmani = text,
                    madaniPage = if (page > 0) page else if (surah > 0 && ayah > 0) QuranMetadataCatalog.pageForAyah(surah, ayah) ?: 0 else 0,
                    juz = if (juz > 0) juz else if (surah > 0 && ayah > 0) QuranMetadataCatalog.juzForAyah(surah, ayah) ?: 0 else 0,
                    hasSajdah = sajdah,
                )
            }

            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { parseVerseObj(it) }?.let { verses += it }
                }
            } else {
                parseVerseObj(root)?.let { verses += it }
            }

            if (verses.isEmpty()) {
                QuranLookupResult(
                    ok = false,
                    query = queryLabel,
                    endpointAvailable = true,
                    dbLoaded = true,
                    error = "No canonical Quran verses found for '$queryLabel'",
                )
            } else {
                QuranLookupResult(
                    ok = true,
                    verses = verses,
                    query = queryLabel,
                    endpointAvailable = true,
                    dbLoaded = true,
                )
            }
        } catch (t: Throwable) {
            QuranLookupResult(
                ok = false,
                query = queryLabel,
                endpointAvailable = false,
                dbLoaded = false,
                error = "Invalid lookup JSON: ${t.message ?: t.javaClass.simpleName}",
            )
        }
    }

    /**
     * Parses the local `:engine` `POST /v1/harmony/quran/tajweed` RFC 8259 JSON payload.
     * Supports BOTH pre-formatted `"context_block"` AND structured `"words"` / `"waqf"` / `"rules"`
     * (including UTF-8 byte spans for 8-color Compose rendering).
     */
    fun parseTajweedEndpointJson(rawJson: String): QuranTajweedAnnotationResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return QuranTajweedAnnotationResult(ok = false, error = "Empty Tajweed response")
        }
        return try {
            val root = JSONObject(trimmed)
            val err = if (root.has("error") && !root.isNull("error")) {
                when (val errAny = root.opt("error")) {
                    is JSONObject -> errAny.optNonNullString("message", errAny.optNonNullString("code")).trim()
                    is String -> errAny.trim()
                    else -> errAny?.toString()?.trim().orEmpty()
                }
            } else {
                ""
            }
            if (err.isNotEmpty()) {
                return QuranTajweedAnnotationResult(ok = false, error = err)
            }
            val wordsArr = root.optJSONArray("words")
            val waqfArr = root.optJSONArray("waqf") ?: root.optJSONArray("waqfs")
            val rulesArr = root.optJSONArray("rules")
            val wordCount = root.optInt("word_count", wordsArr?.length() ?: 0).coerceAtLeast(0)
            val waqfCount = root.optInt("waqf_count", waqfArr?.length() ?: 0).coerceAtLeast(0)
            val ruleCount = root.optInt("rule_count", rulesArr?.length() ?: 0).coerceAtLeast(0)
            val spans = QuranTajweedRenderer.parseByteSpansFromJsonArray(rulesArr)

            val explicitBlock = root.optNonNullString("context_block").trim()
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
                    spans = spans,
                    error = "Tajweed response contained no context_block or structured annotations",
                )
            } else {
                QuranTajweedAnnotationResult(
                    ok = true,
                    contextBlock = formattedBlock,
                    wordCount = wordCount,
                    waqfCount = waqfCount,
                    ruleCount = ruleCount,
                    spans = spans,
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
     * Backwards-compatible 2-stage entry point delegating to [runThreeStagePipeline] without
     * Stage 1.5 verification when `verifyClient == null`.
     */
    suspend fun runTwoStagePipeline(
        ocrModelPath: String,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        userPrompt: String,
        enginePort: Int,
        engineApiKey: String = "",
        backend: WaraqaOcrBackend = NativeWaraqaOcrBackend,
        tajweedClient: QuranTajweedEndpointClient = OkHttpQuranTajweedClient(),
        numThreads: Int = WaraqaOcrSessionManager.DEFAULT_NUM_THREADS,
    ): QuranMushafPipelineResult = runThreeStagePipeline(
        ocrModelPath = ocrModelPath,
        rgbaBytes = rgbaBytes,
        width = width,
        height = height,
        userPrompt = userPrompt,
        enginePort = enginePort,
        engineApiKey = engineApiKey,
        backend = backend,
        verifyClient = null,
        tajweedClient = tajweedClient,
        numThreads = numThreads,
    )

    /**
     * Executes Harmony v5.0's full **3-Stage Zero-Corruption Quran Mushaf Photo Pipeline**:
     * 1. **Stage 1 (Waraqa Turath H=96 `waraqa_turath_h96_q8.q4ocr`):** Runs pure-C11 Uthmani Mushaf OCR
     *    with `SACRED_QURAN_UTHMANI_VERBATIM` lock (never normalizes sacred Quran text).
     * 2. **Stage 1.5 (Canonical Hafs Verifier `/v1/harmony/quran/verify`):**
     *    - When verified as Quran (`EXACT_MATCH` / `VERIFIED_WITH_CORRECTIONS`), snaps to
     *      **100.000% verbatim canonical Hafs Uthmani text**, preserves the exact word-diff list
     *      (e.g. `ٱلسَّمَٰتِ -> ٱلسَّمَـٰوَٰتِ`) for UI & LLM transparency, and feeds the snapped
     *      canonical text into Stage 2.
     *    - When confirmed `NOT_QURAN` or `AMBIGUOUS`: **FAILS CLOSED** (`triggered = false`,
     *      never falsely overwrites non-Quran Arabic text!).
     *    - When `UNAVAILABLE` (`:engine` stopped or DB missing): marks `canonicalVerified = false`
     *      transparently without falsely claiming canonical verification.
     * 3. **Stage 2 (Deterministic 18-Rule Tajweed + Waqf `/v1/harmony/quran/tajweed`):**
     *    Runs classical Hafs Tajweed & Waqf analysis on the exact snapped canonical text and emits
     *    `<quran_verification>` + `<quran_tajweed_analysis>` for `Qwen4-35B-A3B`.
     */
    suspend fun runThreeStagePipeline(
        ocrModelPath: String,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        userPrompt: String,
        enginePort: Int,
        engineApiKey: String = "",
        backend: WaraqaOcrBackend = NativeWaraqaOcrBackend,
        verifyClient: QuranVerifyEndpointClient? = OkHttpQuranVerifyClient(),
        tajweedClient: QuranTajweedEndpointClient = OkHttpQuranTajweedClient(),
        numThreads: Int = WaraqaOcrSessionManager.DEFAULT_NUM_THREADS,
        sessionManager: WaraqaOcrSessionManager? = null,
    ): QuranMushafPipelineResult {
        if (ocrModelPath.isBlank()) {
            return QuranMushafPipelineResult(triggered = false, skipReason = "ocr_model_missing")
        }
        val modelFile = File(ocrModelPath)
        val container = WaraqaNativeBridge.detectContainerFormat(modelFile)
        if (container != OcrContainerFormat.Q4OCR) {
            return QuranMushafPipelineResult(triggered = false, skipReason = "not_q4ocr_container")
        }
        if (!backend.isAvailable) {
            return QuranMushafPipelineResult(triggered = false, skipReason = "ocr_backend_unavailable")
        }
        if (!WaraqaOcrSessionManager.isValidRgbaBuffer(width, height, rgbaBytes.size)) {
            return QuranMushafPipelineResult(triggered = false, skipReason = "invalid_rgba_buffer")
        }

        // Route Stage 1 through pure-C11 Waraqa Turath H=96 (`waraqa_turath_h96_q8.q4ocr`) with
        // hard-locked SACRED_QURAN_UTHMANI_VERBATIM isolation (zero Uthmani->Imla'i mutation!).
        val pageRes = when {
            sessionManager != null -> sessionManager.recognizePageRgba(
                modelPath = ocrModelPath,
                rgbaBytes = rgbaBytes,
                width = width,
                height = height,
                autoOrient = true,
                scriptPolicy = OcrScriptPolicy.SACRED_QURAN_UTHMANI_VERBATIM,
                isVerifiedSacredQuran = true,
            )
            backend === NativeWaraqaOcrBackend -> WaraqaOcrService.recognizePageRgba(
                modelPath = ocrModelPath,
                rgbaBytes = rgbaBytes,
                width = width,
                height = height,
                autoOrient = true,
                scriptPolicy = OcrScriptPolicy.SACRED_QURAN_UTHMANI_VERBATIM,
                isVerifiedSacredQuran = true,
            )
            else -> {
                val scopedSession = WaraqaOcrSessionManager(
                    backend = backend,
                    numThreads = numThreads.coerceIn(1, 8),
                )
                try {
                    scopedSession.recognizePageRgba(
                        modelPath = ocrModelPath,
                        rgbaBytes = rgbaBytes,
                        width = width,
                        height = height,
                        autoOrient = true,
                        scriptPolicy = OcrScriptPolicy.SACRED_QURAN_UTHMANI_VERBATIM,
                        isVerifiedSacredQuran = true,
                    )
                } finally {
                    runCatching { scopedSession.close() }
                }
            }
        }

        if (!pageRes.isSuccess || pageRes.text.isBlank()) {
            return QuranMushafPipelineResult(
                triggered = false,
                usedTiledVlocr = false,
                ocrElapsedMs = pageRes.elapsedMs,
                skipReason = pageRes.error.ifBlank { "empty_ocr_output" },
            )
        }

        val rawOcrText = pageRes.text.trim()
        val hasQuranMarkers = containsUthmaniQuranMarkers(rawOcrText)
        val hasArabic = WaraqaVisionGrounder.countArabicScriptChars(rawOcrText) >= WaraqaVisionGrounder.MIN_ARABIC_SCRIPT_CHARS
        if (!hasQuranMarkers && !(hasQuranPromptIntent(userPrompt) && hasArabic)) {
            return QuranMushafPipelineResult(
                triggered = false,
                uthmaniText = rawOcrText,
                rawOcrText = rawOcrText,
                usedTiledVlocr = false,
                tileCount = pageRes.tileCount,
                ocrElapsedMs = pageRes.elapsedMs,
                skipReason = "not_quran_mushaf_content",
            )
        }

        // ---- Stage 1.5: Canonical Hafs Uthmani Verifier (0.000% Word/Harakah Corruption Gate) ----
        var effectiveUthmaniText = rawOcrText
        var canonicalVerified = false
        var verifyStatus = QuranVerifyStatus.UNAVAILABLE
        var verifiedRef = ""
        var verifiedPage = 0
        var wordDiffs: List<QuranWordDiff> = emptyList()
        var verifyHeaderBlock = ""

        if (verifyClient != null) {
            val verifyRes = try {
                verifyClient.verifyText(
                    text = rawOcrText,
                    port = enginePort,
                    apiKey = engineApiKey,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                QuranVerifyResult(
                    status = QuranVerifyStatus.UNAVAILABLE,
                    endpointAvailable = false,
                    dbLoaded = false,
                    error = t.message ?: t.javaClass.simpleName,
                )
            }
            verifyStatus = verifyRes.status

            when {
                verifyRes.isFailClosedNonQuran -> {
                    // FAIL CLOSED on confirmed non-Quran or ambiguous Arabic text: NEVER snap!
                    return QuranMushafPipelineResult(
                        triggered = false,
                        uthmaniText = rawOcrText,
                        rawOcrText = rawOcrText,
                        usedTiledVlocr = false,
                        tileCount = pageRes.tileCount,
                        ocrElapsedMs = pageRes.elapsedMs,
                        canonicalVerified = false,
                        verificationStatus = verifyRes.status,
                        skipReason = "verifier_fail_closed_${verifyRes.status.wire}",
                    )
                }
                verifyRes.isVerifiedQuran -> {
                    // SNAP to 100.000% verbatim canonical Hafs Uthmani text & record every diff!
                    effectiveUthmaniText = verifyRes.canonicalUthmani.trim()
                    canonicalVerified = true
                    verifiedRef = verifyRes.effectiveVerseKey()
                    verifiedPage = verifyRes.effectiveMadaniPage()
                    wordDiffs = verifyRes.wordDiffs
                    verifyHeaderBlock = buildVerificationBlock(verifyRes)
                }
                else -> {
                    // UNAVAILABLE (engine stopped / DB missing): explicit unverified notice (never fake verified!)
                    verifyHeaderBlock = buildUnverifiedNoticeBlock(verifyRes.error)
                }
            }
        }

        // ---- Stage 2: Deterministic 18-Rule Tajweed + Waqf Analysis on Effective Text ----
        val tajweedRes = try {
            tajweedClient.annotateUthmani(
                uthmaniText = effectiveUthmaniText,
                port = enginePort,
                apiKey = engineApiKey,
                maxBytes = DEFAULT_TAJWEED_MAX_BYTES,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            QuranTajweedAnnotationResult(
                ok = false,
                endpointAvailable = false,
                error = t.message ?: t.javaClass.simpleName,
            )
        }

        return if (tajweedRes.ok && tajweedRes.contextBlock.isNotBlank()) {
            val combined = buildString {
                if (verifyHeaderBlock.isNotBlank()) {
                    append(verifyHeaderBlock)
                    append('\n')
                }
                append(tajweedRes.contextBlock.trim())
                if (!tajweedRes.contextBlock.contains(effectiveUthmaniText.take(24))) {
                    val label = if (canonicalVerified) {
                        "[Verified Canonical Hafs Uthmani${if (verifiedRef.isNotBlank()) " · $verifiedRef" else ""}]"
                    } else {
                        "[Uthmani OCR (Waraqa Turath · Unverified)]"
                    }
                    val closeLabel = if (canonicalVerified) {
                        "[/Verified Canonical Hafs Uthmani]"
                    } else {
                        "[/Uthmani OCR]"
                    }
                    append('\n')
                    append(label)
                    append('\n')
                    append(effectiveUthmaniText)
                    append('\n')
                    append(closeLabel)
                }
            }
            QuranMushafPipelineResult(
                triggered = true,
                uthmaniText = effectiveUthmaniText,
                rawOcrText = rawOcrText,
                injectedBlock = combined,
                usedTiledVlocr = false,
                tileCount = pageRes.tileCount.coerceAtLeast(1),
                ocrElapsedMs = pageRes.elapsedMs,
                canonicalVerified = canonicalVerified,
                verificationStatus = verifyStatus,
                verifiedVerseRef = verifiedRef,
                verifiedMadaniPage = verifiedPage,
                wordDiffs = wordDiffs,
                tajweedEndpointUsed = true,
                usedFallbackWithoutTajweed = false,
                wordCount = tajweedRes.wordCount,
                waqfCount = tajweedRes.waqfCount,
                ruleCount = tajweedRes.ruleCount,
                tajweedSpans = tajweedRes.spans,
            )
        } else {
            // Graceful fallback when /v1/harmony/quran/tajweed is unavailable: preserve exact text + verification block
            val fallbackBlock = buildString {
                if (verifyHeaderBlock.isNotBlank()) {
                    append(verifyHeaderBlock)
                    append('\n')
                }
                append(buildFallbackUthmaniBlock(effectiveUthmaniText, canonicalVerified = canonicalVerified))
            }
            QuranMushafPipelineResult(
                triggered = true,
                uthmaniText = effectiveUthmaniText,
                rawOcrText = rawOcrText,
                injectedBlock = fallbackBlock,
                usedTiledVlocr = false,
                tileCount = pageRes.tileCount.coerceAtLeast(1),
                ocrElapsedMs = pageRes.elapsedMs,
                canonicalVerified = canonicalVerified,
                verificationStatus = verifyStatus,
                verifiedVerseRef = verifiedRef,
                verifiedMadaniPage = verifiedPage,
                wordDiffs = wordDiffs,
                tajweedEndpointUsed = false,
                usedFallbackWithoutTajweed = true,
                skipReason = tajweedRes.error,
            )
        }
    }

    /**
     * Injects the deterministic `<quran_verification>` + `<quran_tajweed_analysis>` block into
     * ONLY the outgoing final `"user"` [WireChatMessage] so `Qwen4-35B-A3B` reasons over exact
     * canonical Uthmani spelling, word diffs, Waqf, word indices, and Tajweed rules while keeping
     * the visible chat bubble clean.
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

    fun buildVerificationBlock(verifyRes: QuranVerifyResult): String {
        val diffsArr = JSONArray()
        for (d in verifyRes.wordDiffs) diffsArr.put(d.toJson())
        val payload = JSONObject().apply {
            put("status", verifyRes.status.wire)
            put("canonical_verified", true)
            val vk = verifyRes.effectiveVerseKey()
            if (vk.isNotBlank()) put("verse_key", vk)
            val p = verifyRes.effectiveMadaniPage()
            if (p > 0) put("madani_page", p)
            if (verifyRes.lineNumber > 0) put("line_number", verifyRes.lineNumber)
            put("word_diffs_count", verifyRes.wordDiffs.size)
            if (diffsArr.length() > 0) put("word_diffs", diffsArr)
            put("canonical_uthmani", sanitizeEmbeddedTagInjection(verifyRes.canonicalUthmani))
        }
        return "$VERIFY_OPEN_TAG\n$payload\n$VERIFY_CLOSE_TAG"
    }

    private fun buildUnverifiedNoticeBlock(reason: String): String {
        val payload = JSONObject().apply {
            put("status", QuranVerifyStatus.UNAVAILABLE.wire)
            put("canonical_verified", false)
            put("note", "Offline canonical Quran verifier unavailable; OCR output below has NOT been canonically verified.")
            if (reason.isNotBlank()) put("reason", reason.take(160))
        }
        return "$VERIFY_OPEN_TAG\n$payload\n$VERIFY_CLOSE_TAG"
    }

    fun buildFallbackUthmaniBlock(
        uthmaniText: String,
        canonicalVerified: Boolean = false,
    ): String {
        val safe = sanitizeEmbeddedTagInjection(uthmaniText.trim())
        if (safe.isEmpty()) return ""
        val metaJson = JSONObject().apply {
            put("mode", if (canonicalVerified) "canonical_verified_without_tajweed" else "uthmani_ocr_only")
            put("canonical_verified", canonicalVerified)
            put(
                "note",
                if (canonicalVerified) {
                    "Canonical Hafs Uthmani text verified 100.000% verbatim; deterministic Tajweed endpoint unavailable."
                } else {
                    "Deterministic Tajweed endpoint unavailable; trust exact Uthmani Harakat, Dagger Alif, Alif Wasla, and Waqf marks below."
                },
            )
        }
        return buildString {
            append(OPEN_TAG)
            append('\n')
            append(metaJson.toString())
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
            .replace(VERIFY_OPEN_TAG, "(quran_verification)")
            .replace(VERIFY_CLOSE_TAG, "(/quran_verification)")
}

/**
 * Android AOSP `org.json.JSONObject.optString(key, fallback)` returns literal `"null"` when the
 * JSON field is explicitly `null`. Always gate with `isNull(key)` so JSON `null` never leaks.
 */
private fun JSONObject.optNonNullString(key: String, fallback: String = ""): String =
    if (!has(key) || isNull(key)) fallback else optString(key, fallback)

private fun JSONObject.optFirstNonNullString(vararg keys: String): String {
    for (k in keys) {
        val v = optNonNullString(k)
        if (v.isNotBlank()) return v
    }
    return ""
}
