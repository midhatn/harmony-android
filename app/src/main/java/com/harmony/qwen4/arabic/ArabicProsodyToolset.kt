// SPDX-License-Identifier: Apache-2.0
//
// Local deterministic Classical Arabic Prosody (علم العروض) tool backed by
// ArabicProsodyEngine (ported from MIT-licensed ieasybooks/poetry-kitab).
package com.harmony.qwen4.arabic

import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpToolExecutionOutcome
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Zero-permission, 100% offline local Qwen4 tool exposing `verify_arabic_meter` alongside
 * Harmony's built-in Office document tools.
 *
 * Lets `Qwen4-35B-A3B` deterministically verify and repair diacritized classical Arabic poetry
 * across all 16 Al-Khalil meters (`< 0.1 ms` local CPU, zero network calls, zero extra permissions,
 * and zero consumer settings UI clutter).
 */
object ArabicProsodyToolset {

    const val LOCAL_PROSODY_SERVER_ID = "harmony_arabic_prosody_local"
    const val LOCAL_PROSODY_SERVER_NAME = "Harmony Arabic Prosody"
    const val TOOL_VERIFY_ARABIC_METER = "verify_arabic_meter"
    const val MAX_POEM_CHARS: Int = 32_768
    const val MAX_ABYAT: Int = 128
    const val MAX_HEMISTICH_CHARS: Int = 512

    private val POETRY_INTENT_KEYWORDS_RE = Regex(
        "(?i)(?:\\b(?:arabic\\s+(?:poem|poetry|verse|meter|prosody)|classical\\s+arabic\\s+(?:poem|poetry|verse)|" +
            "qasida|qasidah|arud|arood|scansion|tafila|tafilat|hemistich|bayt|abyat|al-?khalil|" +
            "tawil|basit|kamil|wafir|rajaz|ramal|khafif|mutaqarib|munsarih|madid|hazaj|mujtath|mudari|muqtadab|mutadarik)\\b|" +
            "قصيد(?:ة|ه|تين|اً)?|أبيات|ابيات|بيت(?:ين|اً)?\\s+شعر|" +
            "(?:ال)?شعر(?:اً|ا)?\\s+(?:الفصيح|فصيح|العمودي|عمودي|العربي|عربي|الموزون|موزون|الكلاسيكي|كلاسيكي|الجاهلي|جاهلي)|" +
            "(?:علم\\s+)?العروض|عروضي(?:ة|ه)?|تقطيع\\s+عروضي|تفعيلة|تفعيلات|وزن\\s+شعري|قافية|" +
            "انظم|أنظم|نظم\\s+(?:قصيدة|أبيات|شعر)|صدر\\s+وعجز|شطرين|" +
            "بحر\\s+(?:الطويل|البسيط|الكامل|الوافر|الرجز|الرمل|الخفيف|المتقارب|السريع|المنسرح|المديد|الهزج|المجتث|المضارع|المقتضب|المتدارك|الخبب))",
    )

    fun isProsodyTool(rawName: String?): Boolean =
        rawName?.trim()?.lowercase(Locale.ROOT) == TOOL_VERIFY_ARABIC_METER

    /**
     * Scopes `verify_arabic_meter` strictly to poetry/prosody turns so unrelated casual/coding
     * chats keep Harmony's `.q4pc` Sticky L0 prefix cache untouched at `0` token cost.
     */
    fun shouldExposeToolForTurn(
        userPrompt: String,
        conversationHasPoetryContext: Boolean = false,
    ): Boolean {
        if (conversationHasPoetryContext) return true
        if (userPrompt.isBlank()) return false
        if (POETRY_INTENT_KEYWORDS_RE.containsMatchIn(userPrompt)) return true
        return ArabicProsodyEngine.containsPoetryCouplet(userPrompt)
    }

    /**
     * Builds the OpenAI-compatible `tools` JSON array for `verify_arabic_meter`.
     */
    fun buildOpenAiToolsJson(): JSONArray = JSONArray().put(
        JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", TOOL_VERIFY_ARABIC_METER)
                    .put(
                        "description",
                        "Deterministically verify Classical Arabic poetry (علم العروض) across all 16 Al-Khalil meters using an exact 342-state DFA. Input verses MUST include Arabic Tashkeel diacritics (تشكيل). Returns the exact Arabic meter name, canonical تفعيلات, and per-bayt / per-hemistich scansion (sound vs broken side) so you can fix broken verses before replying.",
                    )
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "object")
                            .put(
                                "properties",
                                JSONObject()
                                    .put(
                                        "poem",
                                        JSONObject()
                                            .put("type", "string")
                                            .put(
                                                "description",
                                                "Diacritized Arabic poem with one bayt per line formatted as 'صدر   عجز' (3+ spaces, '...', or '***' between hemistichs).",
                                            ),
                                    )
                                    .put(
                                        "sadr",
                                        JSONObject()
                                            .put("type", "string")
                                            .put("description", "Optional first hemistich (الصدر) of a single bayt, paired with 'ajuz'."),
                                    )
                                    .put(
                                        "ajuz",
                                        JSONObject()
                                            .put("type", "string")
                                            .put("description", "Optional second hemistich (العجز) of a single bayt, paired with 'sadr'."),
                                    )
                                    .put(
                                        "abyat",
                                        JSONObject()
                                            .put("type", "array")
                                            .put("description", "Optional array of {sadr, ajuz} objects to verify."),
                                    )
                                    .put(
                                        "expected_meter",
                                        JSONObject()
                                            .put("type", "string")
                                            .put("description", "Optional target classical Arabic meter name (e.g. 'الطويل', 'البسيط', 'kamil')."),
                                    ),
                            )
                            .put("required", JSONArray()),
                    ),
            ),
    )

    /**
     * Compact Qwen4 `<tools>` system instruction for self-verifying classical Arabic poetry.
     */
    fun buildQwenToolSystemPrompt(): String {
        val schemas = buildOpenAiToolsJson()
        return buildString {
            appendLine("# Built-in Offline Classical Arabic Prosody Verifier (علم العروض)")
            appendLine("You have a deterministic 100% offline 16-meter Al-Khalil prosody verifier (`verify_arabic_meter`).")
            appendLine("When composing, checking, or scanning classical Arabic poetry (`الشعر العمودي`):")
            appendLine("1. Always diacritize (`التشكيل الكامل`) every verse and format each bayt as `صدر   عجز` (3 spaces between hemistichs).")
            appendLine("2. Call `verify_arabic_meter` before finalizing your reply; if any hemistich is reported `broken`, revise it and re-verify until all abyat are `sound` on the target meter.")
            appendLine("3. Once `verify_arabic_meter` passes (or on the final round), NEVER apologize for, mention, or reference earlier draft attempts or failed meter checks in your final reply.")
            appendLine("4. When replying in Arabic, write 100% pure Arabic prose with ZERO stray English words.")
            appendLine("5. Present the final verified poem inside a fenced ```poetry code block with one bayt per line as `صدر   عجز` (3 spaces between hemistichs) so the classical two-column card renders cleanly.")
            appendLine("To invoke the tool, emit a JSON block wrapped in <tool_call> and </tool_call> tags:")
            appendLine("""<tool_call>{"name": "verify_arabic_meter", "arguments": {"poem": "قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ   بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ", "expected_meter": "الطويل"}}</tool_call>""")
            appendLine("<tools>")
            appendLine(schemas.toString())
            append("</tools>")
        }
    }

    /**
     * Executes a parsed `verify_arabic_meter` tool call and returns structured JSON prosody output.
     */
    fun execute(
        call: ParsedMcpToolCall,
        clockMs: () -> Long = { System.currentTimeMillis() },
    ): McpToolExecutionOutcome {
        val startedMs = clockMs()
        val toolName = call.rawName.trim().lowercase(Locale.ROOT)
        return try {
            if (toolName != TOOL_VERIFY_ARABIC_METER) {
                throw IllegalArgumentException("Unknown prosody tool '${call.rawName}'")
            }
            val resultJson = verifyJson(call.arguments)
            val ok = resultJson.optBoolean("ok", true)
            McpToolExecutionOutcome(
                callId = call.id,
                serverId = LOCAL_PROSODY_SERVER_ID,
                serverName = LOCAL_PROSODY_SERVER_NAME,
                serverHandle = McpServerStore.LOCAL_PHONE_HANDLE,
                toolName = TOOL_VERIFY_ARABIC_METER,
                allowed = true,
                decisionLabel = if (ok) "AUTO_ALLOW_LOCAL_PROSODY" else "LOCAL_PROSODY_ERROR",
                isError = !ok,
                textSummary = resultJson.toString(),
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        } catch (t: Throwable) {
            val errObj = JSONObject()
                .put("ok", false)
                .put("tool", TOOL_VERIFY_ARABIC_METER)
                .put("error", t.message ?: t.javaClass.simpleName)
            McpToolExecutionOutcome(
                callId = call.id,
                serverId = LOCAL_PROSODY_SERVER_ID,
                serverName = LOCAL_PROSODY_SERVER_NAME,
                serverHandle = McpServerStore.LOCAL_PHONE_HANDLE,
                toolName = TOOL_VERIFY_ARABIC_METER,
                allowed = true,
                decisionLabel = "LOCAL_PROSODY_ERROR",
                isError = true,
                textSummary = errObj.toString(),
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        }
    }

    /**
     * Pure JSON execution helper for direct unit testing and tool execution.
     */
    fun verifyJson(args: JSONObject): JSONObject {
        val (couplets, validationError) = extractCoupletsFromArgs(args)
        if (validationError != null) {
            return JSONObject()
                .put("ok", false)
                .put("tool", TOOL_VERIFY_ARABIC_METER)
                .put("error", validationError)
        }
        if (couplets.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("tool", TOOL_VERIFY_ARABIC_METER)
                .put("error", "Provide either 'poem' (diacritized verses), 'sadr'+'ajuz', or 'abyat' array.")
        }

        val expectedRaw = args.optNonNullString("expected_meter").ifBlank {
            args.optNonNullString("meter")
        }
        val expectedMeter = ClassicalArabicMeter.fromFlexibleName(expectedRaw)

        val analysis = ArabicProsodyEngine.analyzePoem(couplets)
        val expectedMatch: Boolean? = if (expectedMeter != null) {
            analysis.allSound && analysis.dominantMeter == expectedMeter &&
                analysis.couplets.all { it.meter == expectedMeter }
        } else {
            null
        }

        val abyatArray = JSONArray()
        analysis.couplets.forEachIndexed { idx, bayt ->
            val obj = JSONObject()
                .put("line", idx + 1)
                .put("sadr", bayt.sadr)
                .put("ajuz", bayt.ajuz)
                .put("verdict", bayt.verdict.wireValue)
                .put("sound", bayt.isSound)
                .put("tashkeel_ratio", round2(bayt.tashkeelRatio))
                .put("meter_ar", bayt.meter?.arabicName ?: JSONObject.NULL)
                .put("meter_en", bayt.meter?.key ?: JSONObject.NULL)
                .put("submeter", bayt.submeterKey ?: JSONObject.NULL)
                .put("broken_side", bayt.brokenSide?.wireValue ?: JSONObject.NULL)
                .put("sadr_sound", bayt.sadrSound)
                .put("ajuz_sound", bayt.ajuzSound)
                .put("sadr_tafila", bayt.sadrTafila ?: JSONObject.NULL)
                .put("ajuz_tafila", bayt.ajuzTafila ?: JSONObject.NULL)
                .put("sadr_bits", bayt.sadrBits)
                .put("ajuz_bits", bayt.ajuzBits)
            abyatArray.put(obj)
        }

        val guidance = buildString {
            when {
                analysis.unverifiedCount == analysis.couplets.size -> {
                    append("Insufficient Arabic diacritics (tashkeel_ratio < 0.25). Add full Tashkeel (حركات) and re-run verify_arabic_meter.")
                }
                analysis.allSound && expectedMeter != null && expectedMatch == false -> {
                    val detected = analysis.dominantMeter?.arabicName ?: "unknown"
                    append("Verses are metrically sound on بحر $detected, but expected بحر ${expectedMeter.arabicName} (${expectedMeter.canonicalTafila}).")
                }
                analysis.allSound -> {
                    val meterName = analysis.dominantMeter?.arabicName ?: ""
                    append("All ${analysis.soundCount} bayt(s) are metrically sound on بحر $meterName (${analysis.dominantTafila ?: ""}).")
                }
                else -> {
                    val brokenLines = analysis.couplets.mapIndexedNotNull { idx, b ->
                        if (b.isBroken) "#${idx + 1}(${b.brokenSide?.wireValue})" else null
                    }
                    val target = expectedMeter ?: analysis.dominantMeter
                    append("Broken meter on bayt(s): ${brokenLines.joinToString(", ")}.")
                    if (target != null) {
                        append(" Target meter: بحر ${target.arabicName} (${target.canonicalTafila}).")
                    }
                    if (analysis.unverifiedCount > 0) {
                        append(" ${analysis.unverifiedCount} bayt(s) lacked sufficient diacritics.")
                    }
                }
            }
        }

        val summary = JSONObject()
            .put("total_abyat", analysis.couplets.size)
            .put("sound", analysis.soundCount)
            .put("broken", analysis.brokenCount)
            .put("unverified_undiacritized", analysis.unverifiedCount)

        return JSONObject()
            .put("ok", true)
            .put("tool", TOOL_VERIFY_ARABIC_METER)
            .put("all_sound", analysis.allSound)
            .put("meter_ar", analysis.dominantMeter?.arabicName ?: JSONObject.NULL)
            .put("meter_en", analysis.dominantMeter?.key ?: JSONObject.NULL)
            .put("tafila", analysis.dominantTafila ?: JSONObject.NULL)
            .put("expected_meter_ar", expectedMeter?.arabicName ?: JSONObject.NULL)
            .put("expected_meter_match", expectedMatch ?: JSONObject.NULL)
            .put("tashkeel_ratio", round2(analysis.overallTashkeelRatio))
            .put("diacritization_sufficient", analysis.isDiacritizedSufficient)
            .put("summary", summary)
            .put("abyat", abyatArray)
            .put("guidance", guidance)
    }

    private fun JSONObject.optNonNullString(key: String): String =
        if (!has(key) || isNull(key)) "" else optString(key, "").trim()

    private fun extractCoupletsFromArgs(args: JSONObject): Pair<List<PoetryCouplet>, String?> {
        val abyatArr = args.optJSONArray("abyat") ?: args.optJSONArray("verses")
        if (abyatArr != null && abyatArr.length() > 0) {
            if (abyatArr.length() > MAX_ABYAT) {
                return emptyList<PoetryCouplet>() to
                    "Input exceeds maximum $MAX_ABYAT abyat (got ${abyatArr.length()})."
            }
            val out = ArrayList<PoetryCouplet>(abyatArr.length())
            var totalChars = 0
            for (i in 0 until abyatArr.length()) {
                if (abyatArr.isNull(i)) continue
                val item = abyatArr.opt(i)
                when (item) {
                    is JSONObject -> {
                        val s = item.optNonNullString("sadr")
                        val a = item.optNonNullString("ajuz")
                        if (s.length > MAX_HEMISTICH_CHARS || a.length > MAX_HEMISTICH_CHARS) {
                            return emptyList<PoetryCouplet>() to
                                "Hemistich exceeds maximum length of $MAX_HEMISTICH_CHARS characters."
                        }
                        totalChars += s.length + a.length
                        if (totalChars > MAX_POEM_CHARS) {
                            return emptyList<PoetryCouplet>() to
                                "Poem exceeds maximum total length of $MAX_POEM_CHARS characters."
                        }
                        if (s.isNotEmpty() || a.isNotEmpty()) {
                            out += PoetryCouplet(s, a)
                        }
                    }
                    is String -> {
                        totalChars += item.length
                        if (totalChars > MAX_POEM_CHARS) {
                            return emptyList<PoetryCouplet>() to
                                "Poem exceeds maximum total length of $MAX_POEM_CHARS characters."
                        }
                        val trimmedLine = item.trim()
                        if (trimmedLine.length > MAX_HEMISTICH_CHARS * 2 + 16) {
                            return emptyList<PoetryCouplet>() to
                                "Verse line exceeds maximum length."
                        }
                        val parsed = ArabicProsodyEngine.parseFencedPoetryLines(trimmedLine)
                        for (c in parsed) {
                            if (c.sadr.length > MAX_HEMISTICH_CHARS || c.ajuz.length > MAX_HEMISTICH_CHARS) {
                                return emptyList<PoetryCouplet>() to
                                    "Hemistich exceeds maximum length of $MAX_HEMISTICH_CHARS characters."
                            }
                            if (out.size >= MAX_ABYAT) {
                                return emptyList<PoetryCouplet>() to
                                    "Input exceeds maximum $MAX_ABYAT abyat."
                            }
                            out += c
                        }
                    }
                }
            }
            if (out.isNotEmpty()) return out to null
        }

        val sadr = args.optNonNullString("sadr")
        val ajuz = args.optNonNullString("ajuz")
        if (sadr.isNotEmpty() || ajuz.isNotEmpty()) {
            if (sadr.length > MAX_HEMISTICH_CHARS || ajuz.length > MAX_HEMISTICH_CHARS) {
                return emptyList<PoetryCouplet>() to
                    "Hemistich exceeds maximum length of $MAX_HEMISTICH_CHARS characters."
            }
            if (sadr.isNotEmpty()) {
                return listOf(PoetryCouplet(sadr, ajuz)) to null
            }
        }

        val poem = args.optNonNullString("poem").ifBlank {
            args.optNonNullString("text").ifBlank { args.optNonNullString("verse") }
        }
        if (poem.isEmpty()) return emptyList<PoetryCouplet>() to null
        if (poem.length > MAX_POEM_CHARS) {
            return emptyList<PoetryCouplet>() to
                "Poem exceeds maximum length of $MAX_POEM_CHARS characters (got ${poem.length})."
        }
        val nonEmptyLines = poem.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (nonEmptyLines.size > MAX_ABYAT) {
            return emptyList<PoetryCouplet>() to
                "Poem exceeds maximum $MAX_ABYAT abyat (got ${nonEmptyLines.size} lines)."
        }
        for (line in nonEmptyLines) {
            if (line.length > MAX_HEMISTICH_CHARS * 2 + 16) {
                return emptyList<PoetryCouplet>() to
                    "Verse line exceeds maximum allowed length."
            }
        }
        val parsed = ArabicProsodyEngine.parseFencedPoetryLines(poem)
        if (parsed.size > MAX_ABYAT) {
            return emptyList<PoetryCouplet>() to
                "Poem exceeds maximum $MAX_ABYAT abyat."
        }
        for (c in parsed) {
            if (c.sadr.length > MAX_HEMISTICH_CHARS || c.ajuz.length > MAX_HEMISTICH_CHARS) {
                return emptyList<PoetryCouplet>() to
                    "Hemistich exceeds maximum length of $MAX_HEMISTICH_CHARS characters."
            }
        }
        return parsed to null
    }

    private fun round2(v: Float): Double = kotlin.math.round(v.toDouble() * 100.0) / 100.0
}
