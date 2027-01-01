// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.appfunctions

import com.harmony.qwen4.mcp.McpContentSanitizer
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Play-safe Android 16/17 AppFunctions schema catalog (`AND-05`, ZERO extra permissions).
 *
 * Exposes Harmony's 5 structured on-device capabilities (`ask_harmony`, `ocr_arabic_document`,
 * `generate_image`, `summarize_note`, `voice_brief`) with strict JSON schema validation,
 * Unicode invisible-character sanitization, secret redaction, and explicit user-consent gating.
 */
enum class HarmonyAppFunctionId(
    val wireId: String,
    val titleEn: String,
    val titleAr: String,
    val description: String,
    val requiresExplicitConsent: Boolean,
    val isReadOnly: Boolean,
) {
    ASK_HARMONY(
        wireId = "ask_harmony",
        titleEn = "Ask Harmony",
        titleAr = "اسأل هارموني",
        description = "Answer a question or perform private on-device reasoning using Harmony Qwen4.",
        requiresExplicitConsent = false,
        isReadOnly = true,
    ),
    OCR_ARABIC_DOCUMENT(
        wireId = "ocr_arabic_document",
        titleEn = "OCR Arabic Document",
        titleAr = "قراءة مستند عربي (ورقة)",
        description = "Extract Arabic & bilingual text offline via Waraqa OCR and optionally export a searchable stacked-diacritic PDF.",
        requiresExplicitConsent = true,
        isReadOnly = false,
    ),
    GENERATE_IMAGE(
        wireId = "generate_image",
        titleEn = "Generate Image",
        titleAr = "توليد صورة محلياً",
        description = "Create an image 100% locally on-device via Harmony Image Studio (FLUX.2-klein-4B, Apache-2.0).",
        requiresExplicitConsent = true,
        isReadOnly = false,
    ),
    SUMMARIZE_NOTE(
        wireId = "summarize_note",
        titleEn = "Summarize Note",
        titleAr = "تلخيص ملاحظة",
        description = "Produce a concise structured summary of local text or notes offline on-device.",
        requiresExplicitConsent = false,
        isReadOnly = true,
    ),
    VOICE_BRIEF(
        wireId = "voice_brief",
        titleEn = "Voice Brief",
        titleAr = "ملخص صوتي فوري",
        description = "Generate a concise spoken briefing via Harmony's offline Full-Duplex bilingual voice engine.",
        requiresExplicitConsent = true,
        isReadOnly = false,
    );

    companion object {
        fun fromWireId(raw: String?): HarmonyAppFunctionId? {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.wireId == clean }
        }
    }
}

data class HarmonyAppFunctionParameterSchema(
    val name: String,
    val type: String,
    val description: String,
    val required: Boolean = false,
    val maxLength: Int = 16_384,
    val allowedValues: Set<String> = emptySet(),
    val minInt: Int? = null,
    val maxInt: Int? = null,
) {
    fun toJsonSchemaObject(): JSONObject = JSONObject().apply {
        put("type", type)
        put("description", description)
        if (allowedValues.isNotEmpty()) {
            val arr = JSONArray()
            allowedValues.sorted().forEach { arr.put(it) }
            put("enum", arr)
        }
        if (minInt != null) put("minimum", minInt)
        if (maxInt != null) put("maximum", maxInt)
        if (type == "string") put("maxLength", maxLength)
    }
}

data class HarmonyAppFunctionSchema(
    val id: HarmonyAppFunctionId,
    val parameters: List<HarmonyAppFunctionParameterSchema>,
    val returnsDescription: String,
) {
    fun toJsonSchemaString(): String {
        val props = JSONObject()
        val req = JSONArray()
        for (p in parameters) {
            props.put(p.name, p.toJsonSchemaObject())
            if (p.required) req.put(p.name)
        }
        return JSONObject().apply {
            put("id", id.wireId)
            put("title_en", id.titleEn)
            put("title_ar", id.titleAr)
            put("description", id.description)
            put("requires_explicit_consent", id.requiresExplicitConsent)
            put("read_only", id.isReadOnly)
            put("returns", returnsDescription)
            put(
                "parameters",
                JSONObject().apply {
                    put("type", "object")
                    put("properties", props)
                    put("required", req)
                    put("additionalProperties", false)
                },
            )
        }.toString()
    }
}

data class HarmonyAppFunctionValidationResult(
    val valid: Boolean,
    val sanitizedArgs: JSONObject = JSONObject(),
    val errorCode: String = "",
    val errorMessage: String = "",
)

data class HarmonyAppFunctionRequest(
    val functionId: String,
    val argumentsJson: String,
    val callerPackage: String = "",
    val explicitUserConsentGranted: Boolean = false,
)

data class HarmonyAppFunctionResult(
    val ok: Boolean,
    val functionId: String,
    val outputText: String = "",
    val structuredJson: String = "{}",
    val errorCode: String = "",
    val errorMessage: String = "",
    val consentRequired: Boolean = false,
) {
    fun toEnvelopeJson(): String = JSONObject().apply {
        put("ok", ok)
        put("function_id", functionId)
        put("output_text", outputText)
        put("structured", runCatching { JSONObject(structuredJson) }.getOrElse { JSONObject() })
        if (errorCode.isNotBlank()) put("error_code", errorCode)
        if (errorMessage.isNotBlank()) put("error_message", errorMessage)
        put("consent_required", consentRequired)
    }.toString()
}

/**
 * Pure JVM-testable AppFunctions schema registry, validator, and consent gate.
 */
object HarmonyAppFunctionsRegistry {

    const val SCHEMA_VERSION: Int = 1
    const val NAMESPACE: String = "com.harmony.qwen4.appfunctions"

    private val SECRET_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""\bhrm_[A-Za-z0-9]{16,}\b""") to "[REDACTED_HARMONY_KEY]",
        Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-]{12,}\b""") to "Bearer [REDACTED]",
        Regex("""\b(?:sk|hf|ghp|gho|AIza)[A-Za-z0-9_\-]{12,}\b""") to "[REDACTED_SECRET]",
    )

    val schemas: List<HarmonyAppFunctionSchema> = listOf(
        HarmonyAppFunctionSchema(
            id = HarmonyAppFunctionId.ASK_HARMONY,
            parameters = listOf(
                HarmonyAppFunctionParameterSchema(
                    name = "prompt",
                    type = "string",
                    description = "Question or task prompt for Harmony Qwen4.",
                    required = true,
                    maxLength = 16_384,
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "reasoning_effort",
                    type = "string",
                    description = "Thinking depth preset (low, medium, high).",
                    required = false,
                    allowedValues = setOf("low", "medium", "high"),
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "max_tokens",
                    type = "integer",
                    description = "Maximum response tokens (1..4096).",
                    required = false,
                    minInt = 1,
                    maxInt = 4096,
                ),
            ),
            returnsDescription = "On-device Qwen4 text response.",
        ),
        HarmonyAppFunctionSchema(
            id = HarmonyAppFunctionId.OCR_ARABIC_DOCUMENT,
            parameters = listOf(
                HarmonyAppFunctionParameterSchema(
                    name = "image_base64",
                    type = "string",
                    description = "Base64-encoded PNG/JPEG document image.",
                    required = true,
                    maxLength = 12 * 1024 * 1024,
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "auto_orient",
                    type = "boolean",
                    description = "Auto-rotate scanned document orientation (default true).",
                    required = false,
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "export_searchable_pdf",
                    type = "boolean",
                    description = "Also export a searchable stacked-diacritic Arabic PDF (waraqa#26).",
                    required = false,
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "uthmani_normalize",
                    type = "boolean",
                    description = "Normalize Uthmani script to modern Imla'i.",
                    required = false,
                ),
            ),
            returnsDescription = "Extracted Arabic/bilingual text and optional searchable PDF path.",
        ),
        HarmonyAppFunctionSchema(
            id = HarmonyAppFunctionId.GENERATE_IMAGE,
            parameters = listOf(
                HarmonyAppFunctionParameterSchema(
                    name = "prompt",
                    type = "string",
                    description = "Image description prompt for local FLUX.2-klein-4B Image Studio.",
                    required = true,
                    maxLength = 4096,
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "aspect_ratio",
                    type = "string",
                    description = "Aspect ratio preset (1:1, 16:9, 9:16, 4:3, 3:4).",
                    required = false,
                    allowedValues = setOf("1:1", "16:9", "9:16", "4:3", "3:4"),
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "transparent_rgba",
                    type = "boolean",
                    description = "Request transparent RGBA layer output when supported.",
                    required = false,
                ),
            ),
            returnsDescription = "Queued local image generation job status and output metadata.",
        ),
        HarmonyAppFunctionSchema(
            id = HarmonyAppFunctionId.SUMMARIZE_NOTE,
            parameters = listOf(
                HarmonyAppFunctionParameterSchema(
                    name = "text",
                    type = "string",
                    description = "Source note or document excerpt to summarize offline.",
                    required = true,
                    maxLength = 32_768,
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "bullet_count",
                    type = "integer",
                    description = "Desired number of concise bullet points (1..10).",
                    required = false,
                    minInt = 1,
                    maxInt = 10,
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "language",
                    type = "string",
                    description = "Output summary language (auto, en, ar).",
                    required = false,
                    allowedValues = setOf("auto", "en", "ar"),
                ),
            ),
            returnsDescription = "Structured offline note summary.",
        ),
        HarmonyAppFunctionSchema(
            id = HarmonyAppFunctionId.VOICE_BRIEF,
            parameters = listOf(
                HarmonyAppFunctionParameterSchema(
                    name = "topic",
                    type = "string",
                    description = "Topic or note text for the spoken voice briefing.",
                    required = true,
                    maxLength = 8192,
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "voice_preset",
                    type = "string",
                    description = "Optional Audar synthetic voice preset (demo_male_1..3, demo_female_1..3).",
                    required = false,
                    allowedValues = setOf(
                        "demo_male_1",
                        "demo_male_2",
                        "demo_male_3",
                        "demo_female_1",
                        "demo_female_2",
                        "demo_female_3",
                    ),
                ),
                HarmonyAppFunctionParameterSchema(
                    name = "speak_aloud",
                    type = "boolean",
                    description = "Speak the briefing aloud via offline Audar-TTS (default false).",
                    required = false,
                ),
            ),
            returnsDescription = "Briefing script and offline audio playback status.",
        ),
    )

    private val schemaById: Map<HarmonyAppFunctionId, HarmonyAppFunctionSchema> =
        schemas.associateBy { it.id }

    fun schemaFor(id: HarmonyAppFunctionId): HarmonyAppFunctionSchema? = schemaById[id]

    fun schemaForWireId(wireId: String): HarmonyAppFunctionSchema? =
        HarmonyAppFunctionId.fromWireId(wireId)?.let { schemaById[it] }

    fun redactSecrets(raw: String): String {
        var out = raw
        for ((re, repl) in SECRET_PATTERNS) {
            out = re.replace(out, repl)
        }
        return out
    }

    /**
     * Strictly validates & sanitizes AppFunction arguments against the declared schema,
     * rejecting unknown keys, missing required fields, type mismatches, out-of-range integers,
     * enum violations, and oversized payloads.
     */
    fun validateArguments(
        wireId: String,
        argumentsJson: String,
    ): HarmonyAppFunctionValidationResult {
        val schema = schemaForWireId(wireId)
            ?: return HarmonyAppFunctionValidationResult(
                valid = false,
                errorCode = "unknown_function",
                errorMessage = "Unknown Harmony AppFunction '$wireId'.",
            )
        val rawObj = if (argumentsJson.isBlank()) {
            JSONObject()
        } else {
            runCatching { JSONObject(argumentsJson) }.getOrElse {
                return HarmonyAppFunctionValidationResult(
                    valid = false,
                    errorCode = "invalid_json",
                    errorMessage = "Arguments must be a valid JSON object.",
                )
            }
        }

        val allowedNames = schema.parameters.map { it.name }.toSet()
        val keyIter = rawObj.keys()
        while (keyIter.hasNext()) {
            val k = keyIter.next()
            if (k !in allowedNames) {
                return HarmonyAppFunctionValidationResult(
                    valid = false,
                    errorCode = "unexpected_parameter",
                    errorMessage = "Parameter '$k' is not permitted for '${schema.id.wireId}'.",
                )
            }
        }

        val sanitized = JSONObject()
        for (p in schema.parameters) {
            val hasVal = rawObj.has(p.name) && !rawObj.isNull(p.name)
            if (!hasVal) {
                if (p.required) {
                    return HarmonyAppFunctionValidationResult(
                        valid = false,
                        errorCode = "missing_required",
                        errorMessage = "Missing required parameter '${p.name}' for '${schema.id.wireId}'.",
                    )
                }
                continue
            }
            val rawVal = rawObj.get(p.name)
            when (p.type) {
                "string" -> {
                    if (rawVal !is String) {
                        return HarmonyAppFunctionValidationResult(
                            valid = false,
                            errorCode = "type_mismatch",
                            errorMessage = "Parameter '${p.name}' must be a string.",
                        )
                    }
                    val cleaned = if (p.name == "image_base64") {
                        rawVal.trim()
                    } else {
                        McpContentSanitizer.sanitize(rawVal).sanitizedText.trim()
                    }
                    if (p.required && cleaned.isEmpty()) {
                        return HarmonyAppFunctionValidationResult(
                            valid = false,
                            errorCode = "empty_required",
                            errorMessage = "Required parameter '${p.name}' cannot be blank.",
                        )
                    }
                    if (cleaned.length > p.maxLength) {
                        return HarmonyAppFunctionValidationResult(
                            valid = false,
                            errorCode = "value_too_long",
                            errorMessage = "Parameter '${p.name}' exceeds max length ${p.maxLength}.",
                        )
                    }
                    if (p.allowedValues.isNotEmpty() && cleaned.lowercase(Locale.ROOT) !in p.allowedValues) {
                        return HarmonyAppFunctionValidationResult(
                            valid = false,
                            errorCode = "invalid_enum",
                            errorMessage = "Parameter '${p.name}' must be one of ${p.allowedValues.sorted()}.",
                        )
                    }
                    sanitized.put(
                        p.name,
                        if (p.allowedValues.isNotEmpty()) cleaned.lowercase(Locale.ROOT) else cleaned,
                    )
                }

                "integer" -> {
                    if (rawVal is java.math.BigInteger) {
                        val minBound = (p.minInt ?: Int.MIN_VALUE).toLong()
                        val maxBound = (p.maxInt ?: Int.MAX_VALUE).toLong()
                        return HarmonyAppFunctionValidationResult(
                            valid = false,
                            errorCode = "out_of_range",
                            errorMessage = "Parameter '${p.name}' must be within [$minBound, $maxBound].",
                        )
                    }
                    if (rawVal !is Byte && rawVal !is Short && rawVal !is Int && rawVal !is Long) {
                        return HarmonyAppFunctionValidationResult(
                            valid = false,
                            errorCode = "type_mismatch",
                            errorMessage = "Parameter '${p.name}' must be an integer.",
                        )
                    }
                    val longVal = rawVal.toLong()
                    val minBound = (p.minInt ?: Int.MIN_VALUE).toLong()
                    val maxBound = (p.maxInt ?: Int.MAX_VALUE).toLong()
                    if (longVal < minBound || longVal > maxBound) {
                        return HarmonyAppFunctionValidationResult(
                            valid = false,
                            errorCode = "out_of_range",
                            errorMessage = "Parameter '${p.name}' must be within [$minBound, $maxBound].",
                        )
                    }
                    sanitized.put(p.name, longVal.toInt())
                }

                "boolean" -> {
                    if (rawVal !is Boolean) {
                        return HarmonyAppFunctionValidationResult(
                            valid = false,
                            errorCode = "type_mismatch",
                            errorMessage = "Parameter '${p.name}' must be a boolean.",
                        )
                    }
                    sanitized.put(p.name, rawVal)
                }
            }
        }
        return HarmonyAppFunctionValidationResult(valid = true, sanitizedArgs = sanitized)
    }

    /**
     * Evaluates schema + explicit consent gate before invoking [executor].
     */
    suspend fun dispatchValidated(
        request: HarmonyAppFunctionRequest,
        appFunctionsEnabled: Boolean,
        executor: suspend (HarmonyAppFunctionId, JSONObject, String) -> HarmonyAppFunctionResult,
    ): HarmonyAppFunctionResult {
        val fnId = HarmonyAppFunctionId.fromWireId(request.functionId)
            ?: return HarmonyAppFunctionResult(
                ok = false,
                functionId = request.functionId,
                errorCode = "unknown_function",
                errorMessage = "Unknown Harmony AppFunction '${request.functionId}'.",
            )
        if (!appFunctionsEnabled) {
            return HarmonyAppFunctionResult(
                ok = false,
                functionId = fnId.wireId,
                errorCode = "appfunctions_disabled",
                errorMessage = "Harmony AppFunctions integration is disabled in settings.",
                consentRequired = true,
            )
        }
        val validation = validateArguments(fnId.wireId, request.argumentsJson)
        if (!validation.valid) {
            return HarmonyAppFunctionResult(
                ok = false,
                functionId = fnId.wireId,
                errorCode = validation.errorCode,
                errorMessage = validation.errorMessage,
            )
        }
        if (fnId.requiresExplicitConsent && !request.explicitUserConsentGranted) {
            return HarmonyAppFunctionResult(
                ok = false,
                functionId = fnId.wireId,
                errorCode = "consent_required",
                errorMessage = "Explicit user confirmation is required before running '${fnId.wireId}'.",
                consentRequired = true,
            )
        }
        val rawResult = try {
            executor(fnId, validation.sanitizedArgs, request.callerPackage.trim())
        } catch (ce: CancellationException) {
            // Preserve TimeoutCancellationException / coroutine cancellation so HarmonyAppFunctionsService
            // emits ipc_timeout instead of swallowing cancellation (#202 item 9).
            throw ce
        } catch (t: Throwable) {
            HarmonyAppFunctionResult(
                ok = false,
                functionId = fnId.wireId,
                errorCode = "execution_error",
                errorMessage = t.message ?: t.javaClass.simpleName,
            )
        }
        return rawResult.copy(
            outputText = redactSecrets(rawResult.outputText),
            structuredJson = redactSecretsInJson(rawResult.structuredJson),
            errorMessage = redactSecrets(rawResult.errorMessage),
        )
    }

    /**
     * Recursively scrubs EVERY JSON string value inside [rawJson] through [redactSecrets] so
     * OCR/tool outputs embedded in `structuredJson` can never leak Bearer/API/Harmony tokens (#202 item 9).
     */
    fun redactSecretsInJson(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return "{}"
        return try {
            when {
                trimmed.startsWith("{") -> scrubJsonObject(JSONObject(trimmed)).toString()
                trimmed.startsWith("[") -> scrubJsonArray(JSONArray(trimmed)).toString()
                else -> redactSecrets(trimmed)
            }
        } catch (_: Throwable) {
            redactSecrets(trimmed)
        }
    }

    private fun scrubJsonObject(obj: JSONObject): JSONObject {
        val out = JSONObject()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.opt(k)
            out.put(k, scrubJsonValue(v))
        }
        return out
    }

    private fun scrubJsonArray(arr: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            out.put(scrubJsonValue(arr.opt(i)))
        }
        return out
    }

    private fun scrubJsonValue(v: Any?): Any? = when (v) {
        is String -> redactSecrets(v)
        is JSONObject -> scrubJsonObject(v)
        is JSONArray -> scrubJsonArray(v)
        else -> v
    }

    /**
     * Exports the complete Android 16/17 AppFunctions schema catalog as compact JSON metadata.
     */
    fun exportManifestMetadataJson(): String {
        val arr = JSONArray()
        for (s in schemas) {
            arr.put(JSONObject(s.toJsonSchemaString()))
        }
        return JSONObject().apply {
            put("schema_version", SCHEMA_VERSION)
            put("namespace", NAMESPACE)
            put("function_count", schemas.size)
            put("functions", arr)
        }.toString()
    }
}
