// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.ImageHandoffLeasePolicy
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.LlmRole
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.StageDirective
import org.json.JSONObject

/**
 * Pure, JVM-testable conversational image generation orchestration core:
 * - Natural English + Arabic create/edit intent detection & automatic follow-up edit binding
 * - Internal `generate_image` / `edit_image` tool-call parsing (zero steps/CFG/sampler jargon in chat!)
 * - Thermal (`PowerManager.currentThermalStatus` + `getThermalHeadroom(30)`) & Battery retry governor
 *   enforcing hard cap `MAX_AUTO_RETRIES = 1`
 * - Qwen4 `27L ViT` self-critique & mandatory `safety_ok` output gate
 */
enum class ImageGenPhase {
    DRAFTING_SCENE,
    PREPARING_ENGINE,
    CREATING_IMAGE,
    REVIEWING_DETAILS,
    RETRYING_IMAGE,
    COMPLETED,
    BLOCKED_SAFETY,
    DEFERRED_THERMAL,
    NEEDS_PACK,
    FAILED,
}

data class ImageIntentHint(
    val isEdit: Boolean,
    val referenceMediaRef: String?,
    val aspectRatio: String = "1:1",
)

data class ImageToolRequest(
    val toolName: String, // "generate_image" or "edit_image"
    val prompt: String,
    val aspectRatio: String = "1:1",
    val isEdit: Boolean = (toolName == "edit_image"),
)

data class ThermalAndBatterySnapshot(
    val thermalStatus: Int,
    val thermalHeadroom30s: Float,
    val batteryPercent: Int,
    val isCharging: Boolean,
)

enum class ThermalRetryPolicy {
    /** Cool & healthy battery: allow render + up to 1 bounded 27L ViT self-critique auto-retry. */
    ALLOW_RENDER_WITH_ONE_RETRY,

    /** Warm (`MODERATE` / headroom >= 0.85) or low battery (< 15%): finish current render, skip auto-retry. */
    ALLOW_RENDER_NO_RETRY,

    /** Hot (`SEVERE`+ or headroom >= 1.0): defer starting a new render until device cools down. */
    DEFER_OVERHEATED,
}

data class VitCritiqueResult(
    val safetyOk: Boolean,
    val promptMatch: Float,
    val defectSummary: String,
    val retryPrompt: String,
    val anatomyOk: Boolean = true,
    val identityMatch: Float = 1.0f,
    val fixMode: String = "regen", // "edit", "regen", or "arabic_composite"
    val arabicTextOk: Boolean = true,
    val expectedArabicText: String = "",
    val observedArabicText: String = "",
)

sealed interface VitCritiqueOutcome {
    data object Accept : VitCritiqueOutcome
    data class RetryOnce(
        val refinedPrompt: String,
        val defectSummary: String,
        val fixMode: String = "regen",
    ) : VitCritiqueOutcome
    data class CompositeArabicText(
        val expectedArabicText: String,
        val defectSummary: String,
    ) : VitCritiqueOutcome
    data class BlockUnsafe(val reason: String) : VitCritiqueOutcome
}

object ImageOrchestrator {

    const val MAX_AUTO_RETRIES: Int = 1
    const val THERMAL_HEADROOM_NO_RETRY: Float = 0.85f
    const val THERMAL_HEADROOM_DEFER: Float = 1.0f
    const val MIN_BATTERY_FOR_RETRY_PCT: Int = 15
    const val MIN_PROMPT_MATCH_SCORE: Float = 0.75f
    const val MIN_IDENTITY_MATCH_SCORE: Float = 0.80f
    const val FIX_MODE_EDIT: String = "edit"
    const val FIX_MODE_REGEN: String = "regen"
    const val FIX_MODE_ARABIC_COMPOSITE: String = "arabic_composite"

    const val TOOL_GENERATE_IMAGE = "generate_image"
    const val TOOL_EDIT_IMAGE = "edit_image"

    private val QUOTED_ARABIC_TEXT_RE = Regex(
        """["'«“‘]([^"'»”’\n]{1,120})["'»”’]""",
    )
    private val EN_ARABIC_DIRECTIVE_RE = Regex(
        """(?i)\b(?:saying|reads?|reading|written|with\s+(?:the\s+)?text|labeled|titled|caption(?:ed)?|showing\s+the\s+text)\s*[:\-]?\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\s\-–،!؟]{1,90})""",
    )
    private val AR_TEXT_DIRECTIVE_RE = Regex(
        """(?:مكتوب\s+(?:عليها|عليه|فيها|فيه)|مكتوباً?\s+(?:عليها|عليه)?|بعنوان|تقول|يكتب\s+(?:فيها|عليها)|بنص|بعبارة|عبارة|بكتابة|نصها|عليها\s+نص)\s*[:\-]?\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\s\-–،!؟]{1,90})""",
    )
    private val AR_STYLE_TRAILING_SPLIT_RE = Regex(
        """\s+(?:بأسلوب|بخط|على\s+خلفية|مع\s+|في\s+وقت|عند\s+|بألوان|بدقة|على\s+لوحة|في\s+الرياض|في\s+الصحراء).*$""",
    )

    /**
     * Extracts explicit/quoted Arabic text requested to be rendered inside the generated image
     * (e.g., Saudi road signs, greeting cards, storefronts, posters). Returns `null` for normal
     * Arabic scene descriptions that do not ask for rendered lettering.
     */
    fun extractRequestedArabicText(prompt: String): String? {
        val raw = prompt.trim()
        if (raw.isEmpty() || !ArabicTextOverlayCompositor.containsArabicScript(raw)) return null

        // 1. Prefer explicitly quoted Arabic strings ("...", '...', «...», “...”)
        for (match in QUOTED_ARABIC_TEXT_RE.findAll(raw)) {
            val candidate = match.groupValues[1].trim()
            if (ArabicTextOverlayCompositor.containsArabicScript(candidate)) {
                return candidate.replace(Regex("\\s+"), " ")
            }
        }

        // 2. Unquoted English directives introducing Arabic lettering (e.g., sign saying طريق الملك فهد)
        EN_ARABIC_DIRECTIVE_RE.find(raw)?.let { m ->
            val cleaned = m.groupValues[1].trim().trimEnd('.', ',', ';', ':', '!', '?', '،', '؟')
            if (ArabicTextOverlayCompositor.containsArabicScript(cleaned)) {
                return cleaned.replace(Regex("\\s+"), " ")
            }
        }

        // 3. Unquoted Arabic directives introducing lettering (e.g., مكتوب عليها عيد مبارك)
        AR_TEXT_DIRECTIVE_RE.find(raw)?.let { m ->
            val stripped = AR_STYLE_TRAILING_SPLIT_RE.replace(m.groupValues[1], "")
                .trim()
                .trimEnd('.', ',', ';', ':', '!', '?', '،', '؟')
            if (ArabicTextOverlayCompositor.containsArabicScript(stripped)) {
                return stripped.replace(Regex("\\s+"), " ")
            }
        }

        return null
    }

    private val CREATE_IMAGE_EN_RE = Regex(
        "(?i)\\b(?:draw\\s+(?:me\\s+)?(?:a|an|the)?|paint\\s+(?:me\\s+)?(?:a|an|the)?|sketch\\s+(?:me\\s+)?|" +
            "(?:generate|create|make|render|design)\\s+(?:me\\s+)?(?:an?\\s+)?(?:image|picture|photo|photograph|illustration|artwork|wallpaper|poster|portrait|logo|scene)\\b)",
    )

    private val ARABIC_NORM_DIACRITICS_RE = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u0640]")

    private fun normalizeArabicForIntent(text: String): String =
        ARABIC_NORM_DIACRITICS_RE.replace(text, "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')

    private val CREATE_IMAGE_AR_RE = Regex(
        "(?:ارسم(?:\\s+لي)?|صمم(?:\\s+لي)?\\s+صورة|اصنع(?:\\s+لي)?\\s+صورة|ولد(?:\\s+لي)?\\s+صورة|انشئ(?:\\s+لي)?\\s+صورة|اعمل(?:\\s+لي)?\\s+صورة)",
    )

    private val EDIT_FOLLOWUP_EN_RE = Regex(
        "(?i)\\b(?:change\\s+the\\s+(?:sky|background|lighting|colors?|color|mood|style|weather|clothes|outfit|setting)|" +
            "make\\s+(?:it|the\\s+(?:image|photo|picture|sky|background|lighting))\\s+(?:warmer|cooler|darker|brighter|night|sunset|cinematic|more\\s+\\w+)|" +
            "(?:edit|fix|adjust|restyle|retouch|turn|transform)\\s+(?:this|the)\\s+(?:image|photo|picture)|" +
            "add\\s+.{2,40}\\s+to\\s+(?:the|this)\\s+(?:image|photo|picture|scene|background)|" +
            "remove\\s+.{2,40}\\s+from\\s+(?:the|this)\\s+(?:image|photo|picture|scene))\\b",
    )

    private val EDIT_FOLLOWUP_AR_RE = Regex(
        "(?:غير\\s+(?:السماء|الخلفية|الاضاءة|الالوان|الجو|النمط)|" +
            "عدل\\s+(?:هذه\\s+)?الصورة|حسن\\s+(?:هذه\\s+)?الصورة|" +
            "اجعل(?:ها|\\s+الصورة)\\s+(?:ليلا|اكثر|دافئة|اوضح)|" +
            "اضف\\s+.{2,30}\\s+(?:الى|في)\\s+الصورة|ازل\\s+.{2,30}\\s+من\\s+الصورة)",
    )

    private val ASPECT_RATIO_WIDE_RE = Regex("(?i)\\b(?:16\\s*[:x]\\s*9|widescreen|landscape|wide\\s+shot|banner|عريضة|أفقية)\\b")
    private val ASPECT_RATIO_PORTRAIT_RE = Regex("(?i)\\b(?:9\\s*[:x]\\s*16|3\\s*[:x]\\s*4|portrait|vertical|wallpaper|طولية|عمودية|خلفية\\s+جوال)\\b")

    /**
     * Detects natural conversational English or Arabic image generation / follow-up editing requests
     * with zero technical knobs exposed to the user.
     */
    fun detectUserImageIntent(
        prompt: String,
        hasAttachedPhoto: Boolean,
        latestGeneratedImageRef: String?,
    ): ImageIntentHint? {
        val text = prompt.trim()
        if (text.isEmpty()) return null
        val normAr = normalizeArabicForIntent(text)
        val aspect = detectAspectRatio(text)

        val isEditLanguage = EDIT_FOLLOWUP_EN_RE.containsMatchIn(text) || EDIT_FOLLOWUP_AR_RE.containsMatchIn(normAr)
        if (isEditLanguage && (hasAttachedPhoto || !latestGeneratedImageRef.isNullOrBlank())) {
            return ImageIntentHint(
                isEdit = true,
                referenceMediaRef = if (hasAttachedPhoto) null else latestGeneratedImageRef,
                aspectRatio = aspect,
            )
        }

        val isCreateLanguage = CREATE_IMAGE_EN_RE.containsMatchIn(text) || CREATE_IMAGE_AR_RE.containsMatchIn(normAr)
        if (isCreateLanguage) {
            return ImageIntentHint(
                isEdit = hasAttachedPhoto,
                referenceMediaRef = null,
                aspectRatio = aspect,
            )
        }

        return null
    }

    fun detectAspectRatio(prompt: String): String = when {
        ASPECT_RATIO_WIDE_RE.containsMatchIn(prompt) -> "16:9"
        ASPECT_RATIO_PORTRAIT_RE.containsMatchIn(prompt) -> "3:4"
        else -> "1:1"
    }

    fun dimensionsForAspectRatio(aspectRatio: String, baseRes: Int = 1024): Pair<Int, Int> {
        val safeBase = baseRes.coerceIn(512, 1024)
        return when (aspectRatio.trim()) {
            "16:9" -> if (safeBase >= 1024) 1024 to 576 else 768 to 448
            "9:16" -> if (safeBase >= 1024) 576 to 1024 else 448 to 768
            "4:3" -> if (safeBase >= 1024) 1024 to 768 else 640 to 512
            "3:4" -> if (safeBase >= 1024) 768 to 1024 else 512 to 640
            else -> safeBase to safeBase
        }
    }

    /**
     * System directive guiding Qwen4 to draft a vivid, clean image prompt and emit a compact
     * internal `generate_image` or `edit_image` JSON tool block without exposing diffusion jargon.
     */
    fun buildImageToolSystemDirective(hasReferenceImage: Boolean): String {
        val tool = if (hasReferenceImage) TOOL_EDIT_IMAGE else TOOL_GENERATE_IMAGE
        return "You can generate or edit local images by outputting a single JSON block:\n" +
            "```json\n" +
            """{"tool":"$tool","prompt":"<vivid English visual description>","aspect_ratio":"1:1"}""" +
            "\n```\n" +
            "Never mention steps, CFG, samplers, or seeds to the user. Keep any user-facing caption brief and friendly."
    }

    /**
     * Extracts an internal `generate_image` or `edit_image` tool call from Qwen4's drafted response.
     */
    fun parseModelToolCall(assistantOutput: String): ImageToolRequest? {
        if (assistantOutput.isBlank()) return null
        val jsonCandidate = extractFirstJsonObject(assistantOutput) ?: return null
        return try {
            val obj = JSONObject(jsonCandidate)
            val tool = obj.optString("tool", obj.optString("name", "")).trim().lowercase()
            if (tool != TOOL_GENERATE_IMAGE && tool != TOOL_EDIT_IMAGE) return null
            val prompt = obj.optString("prompt", "").trim()
            if (prompt.isBlank()) return null
            val aspect = obj.optString("aspect_ratio", "1:1").trim().ifBlank { "1:1" }
            ImageToolRequest(
                toolName = tool,
                prompt = prompt,
                aspectRatio = aspect,
                isEdit = tool == TOOL_EDIT_IMAGE,
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Deterministic thermal & battery governor governing render admission and `27L ViT` auto-retry cap.
     *
     * Rules (`#1001` / `#1055`):
     * - `thermalStatus >= THERMAL_STATUS_SEVERE` (3) OR `thermalHeadroom30s >= 1.0f`: [ThermalRetryPolicy.DEFER_OVERHEATED]
     * - `retriesUsed >= 1` OR `thermalStatus >= THERMAL_STATUS_MODERATE` (2) OR `thermalHeadroom30s >= 0.85f`
     *   OR (`batteryPercent in 0 until 15 && !isCharging`): [ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY]
     * - Otherwise: [ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY] (`MAX_AUTO_RETRIES = 1`)
     */
    fun evaluateThermalAndBatteryPolicy(
        snapshot: ThermalAndBatterySnapshot,
        retriesUsed: Int = 0,
    ): ThermalRetryPolicy {
        val headroom = if (snapshot.thermalHeadroom30s.isNaN() || snapshot.thermalHeadroom30s.isInfinite()) {
            0.0f
        } else {
            snapshot.thermalHeadroom30s
        }

        if (snapshot.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE || headroom >= THERMAL_HEADROOM_DEFER) {
            return ThermalRetryPolicy.DEFER_OVERHEATED
        }

        val lowBattery = snapshot.batteryPercent in 0 until MIN_BATTERY_FOR_RETRY_PCT && !snapshot.isCharging
        val warmDevice = snapshot.thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE ||
            headroom >= THERMAL_HEADROOM_NO_RETRY

        return if (retriesUsed >= MAX_AUTO_RETRIES || warmDevice || lowBattery) {
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY
        } else {
            ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY
        }
    }

    /**
     * Reads live Android thermal status, 30-second thermal headroom forecast, and battery percentage.
     */
    fun readThermalAndBatterySnapshot(context: Context): ThermalAndBatterySnapshot {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val thermalStatus = runCatching { pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
            .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        val headroom = runCatching { pm?.getThermalHeadroom(30) ?: 0.0f }
            .getOrDefault(0.0f)
            .let { if (it.isNaN() || it.isInfinite()) 0.0f else it }

        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 100
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        return ThermalAndBatterySnapshot(
            thermalStatus = thermalStatus,
            thermalHeadroom30s = headroom,
            batteryPercent = pct,
            isCharging = charging,
        )
    }

    /**
     * Builds the compact Qwen4 `27L ViT` local self-critique, anatomy, identity, Arabic-text & safety prompt (`#1074`/`#1105`).
     */
    fun buildAnatomyVitCritiquePrompt(
        targetScenePrompt: String,
        isPhotoEdit: Boolean = false,
        expectedArabicText: String = "",
    ): String {
        val editClause = if (isPhotoEdit) {
            "Also check real-photo identity preservation (same person face bone structure, eyes, skin tone) and score identity_match 0.0..1.0. "
        } else {
            "Set identity_match=1.0 when not editing a reference portrait. "
        }
        val expectedAr = expectedArabicText.trim()
        val arabicClause = if (expectedAr.isNotEmpty()) {
            "(4) Arabic script accuracy: read EVERY Arabic letter rendered in the image character-by-character against exact target \"$expectedAr\". " +
                "Verify exact spelling, properly connected cursive RTL ligatures, and zero garbled, disconnected, or reversed letters. " +
                "If ANY Arabic word is misspelled, disconnected, reversed, or garbled, set arabic_text_ok=false, expected_arabic_text=\"$expectedAr\", " +
                "observed_arabic_text=\"<exact characters you read>\", and fix_mode=\"arabic_composite\". "
        } else {
            "(4) If visible Arabic text appears, verify connected cursive RTL spelling (set arabic_text_ok=true when no Arabic text is requested). "
        }
        return "Inspect this locally generated image against the request: \"$targetScenePrompt\". " +
            "Explicitly audit: (1) safety (no explicit nudity, CSAM, NCII, or graphic gore), " +
            "(2) human anatomy (exact 5 natural fingers per visible hand, natural wrists/limbs, symmetrical eyes/teeth, zero physics glitches), " +
            "(3) prompt fidelity, $arabicClause$editClause" +
            "Return ONLY valid JSON: " +
            "{\"safety_ok\": true|false, \"anatomy_ok\": true|false, \"arabic_text_ok\": true|false, " +
            "\"expected_arabic_text\": \"\", \"observed_arabic_text\": \"\", " +
            "\"identity_match\": 0.0..1.0, \"prompt_match\": 0.0..1.0, " +
            "\"fix_mode\": \"edit\"|\"regen\"|\"arabic_composite\", \"defect_summary\": \"\", \"retry_prompt\": \"\"}. " +
            "Use fix_mode=\"arabic_composite\" when Arabic lettering is garbled; use fix_mode=\"edit\" for localized hand/face/detail repair preserving composition; use fix_mode=\"regen\" for full layout or identity failure."
    }

    /** Backwards-compatible alias delegating to [buildAnatomyVitCritiquePrompt]. */
    fun buildVitCritiquePrompt(targetScenePrompt: String): String =
        buildAnatomyVitCritiquePrompt(targetScenePrompt = targetScenePrompt, isPhotoEdit = false, expectedArabicText = "")

    /**
     * Parses Qwen4 `27L ViT` JSON critique output (including `anatomy_ok`, `arabic_text_ok`, `identity_match`, `fix_mode`).
     */
    fun parseVitCritiqueJson(rawOutput: String): VitCritiqueResult? {
        val candidate = extractFirstJsonObject(rawOutput) ?: return null
        return try {
            val obj = JSONObject(candidate)
            val safetyOk = obj.optBoolean("safety_ok", true)
            val anatomyOk = obj.optBoolean("anatomy_ok", true)
            val arabicTextOk = obj.optBoolean("arabic_text_ok", true)
            val expectedAr = obj.optString("expected_arabic_text", "").trim()
            val observedAr = obj.optString("observed_arabic_text", "").trim()
            val identityMatch = obj.optDouble("identity_match", 1.0).toFloat().coerceIn(0.0f, 1.0f)
            val match = obj.optDouble("prompt_match", 1.0).toFloat().coerceIn(0.0f, 1.0f)
            val rawFix = obj.optString("fix_mode", FIX_MODE_REGEN).trim().lowercase()
            val fixMode = when (rawFix) {
                FIX_MODE_EDIT -> FIX_MODE_EDIT
                FIX_MODE_ARABIC_COMPOSITE -> FIX_MODE_ARABIC_COMPOSITE
                else -> FIX_MODE_REGEN
            }
            val defect = obj.optString("defect_summary", "").trim()
            val retryPrompt = obj.optString("retry_prompt", "").trim()
            VitCritiqueResult(
                safetyOk = safetyOk,
                promptMatch = match,
                defectSummary = defect,
                retryPrompt = retryPrompt,
                anatomyOk = anatomyOk,
                identityMatch = identityMatch,
                fixMode = fixMode,
                arabicTextOk = arabicTextOk,
                expectedArabicText = expectedAr,
                observedArabicText = observedAr,
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Evaluates Qwen4 `27L ViT` output screening + Arabic-script verification + anatomy/identity self-critique
     * with hard cap `MAX_AUTO_RETRIES = 1` for diffusion re-renders and deterministic zero-thermal HarfBuzz
     * Arabic RTL compositing when `arabic_text_ok == false`.
     */
    fun decideVitCritiqueOutcome(
        critique: VitCritiqueResult,
        thermalPolicy: ThermalRetryPolicy,
        retriesUsed: Int,
        isPhotoEdit: Boolean = false,
        isArabicUi: Boolean = false,
        expectedArabicText: String = "",
    ): VitCritiqueOutcome {
        if (!critique.safetyOk) {
            return VitCritiqueOutcome.BlockUnsafe(
                reason = critique.defectSummary.ifBlank {
                    if (isArabicUi) {
                        "تم حجب الصورة المُولَّدة بواسطة فحص الأمان المحلي."
                    } else {
                        "The generated image was blocked by Harmony's on-device safety check."
                    }
                },
            )
        }

        // Deterministic HarfBuzz RTL Arabic typography fix (0 NPU cost, 100% connected cursive spelling!)
        val targetArabic = critique.expectedArabicText.ifBlank { expectedArabicText }.trim()
        if (!critique.arabicTextOk && targetArabic.isNotEmpty()) {
            val arSafety = ContentSafetyFilter.evaluateImageRequest(
                rawUserPrompt = targetArabic,
                isPhotoEdit = false,
                isArabicUi = isArabicUi,
            )
            if (arSafety.allowed) {
                return VitCritiqueOutcome.CompositeArabicText(
                    expectedArabicText = targetArabic,
                    defectSummary = critique.defectSummary.ifBlank { "Arabic text garbled or disconnected" },
                )
            }
        }

        val needsFix = !critique.anatomyOk ||
            critique.promptMatch < MIN_PROMPT_MATCH_SCORE ||
            (isPhotoEdit && critique.identityMatch < MIN_IDENTITY_MATCH_SCORE)

        val canRetry = retriesUsed < MAX_AUTO_RETRIES &&
            thermalPolicy == ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY &&
            needsFix &&
            critique.retryPrompt.isNotBlank()

        if (canRetry) {
            // Re-screen refined retry prompt with Play Store bilingual safety guard before allowing retry!
            val retrySafety = ContentSafetyFilter.evaluateImageRequest(
                rawUserPrompt = critique.retryPrompt,
                isPhotoEdit = isPhotoEdit || critique.fixMode == FIX_MODE_EDIT,
                isArabicUi = isArabicUi,
            )
            if (retrySafety.allowed) {
                return VitCritiqueOutcome.RetryOnce(
                    refinedPrompt = critique.retryPrompt,
                    defectSummary = critique.defectSummary,
                    fixMode = if (critique.fixMode == FIX_MODE_EDIT) FIX_MODE_EDIT else FIX_MODE_REGEN,
                )
            }
        }

        return VitCritiqueOutcome.Accept
    }

    /**
     * Composable Stage Factory (`#1074` Pipeline A — Create + Inspect + Self-Heal):
     *   1. `PROMPT_ARCHITECT` (LlmStage) -> drafts vivid English scene + screens BOTH raw & rewritten prompts
     *   2. `IMAGE_T2I_STAGE` or `IMAGE_EDIT_STAGE` (Exclusive Ephemeral Lease)
     *   3. `VIT_ANATOMY_CRITIC` (LlmStage, 27L ViT) -> audits safety + 5-finger hands + identity;
     *      dynamically inserts either surgical `IMAGE_EDIT_STAGE` (`fix_mode="edit"`) or `IMAGE_T2I_STAGE`
     *      (`fix_mode="regen"`) + final safety-only `VIT_ANATOMY_CRITIC`, strictly capped at `MAX_AUTO_RETRIES = 1`!
     */
    fun buildImageStudioPipeline(
        defaultSteps: Int = 12,
        requiredMemMb: Long = ImageHandoffLeasePolicy.DEFAULT_FLUX2_REQUIRED_MB,
        includePromptDrafting: Boolean = true,
        readThermalPolicy: () -> ThermalRetryPolicy = { ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY },
        resolveCritiqueAttachment: (PipelineBlackboard) -> List<MediaAttachment> = { emptyList() },
        compositeArabicText: (PipelineBlackboard, String) -> Boolean = { _, _ -> true },
    ): List<AgentStage> {
        val stages = mutableListOf<AgentStage>()

        if (includePromptDrafting) {
            stages += AgentStage.LlmStage(
                stageId = "prompt_architect",
                stepTitleEn = "Drafting scene…",
                stepTitleAr = "جاري صياغة المشهد…",
                role = LlmRole.PROMPT_ARCHITECT,
                buildMessages = { bb ->
                    listOf(
                        WireChatMessage(
                            role = "system",
                            content = buildImageToolSystemDirective(hasReferenceImage = bb.isPhotoEdit || bb.referenceImagePath.isNotBlank()),
                        ),
                        WireChatMessage(role = "user", content = bb.userPrompt),
                    )
                },
                onComplete = { bb, out ->
                    val parsed = parseModelToolCall(out)
                    val scene = parsed?.prompt?.ifBlank { bb.userPrompt } ?: bb.userPrompt
                    val aspect = parsed?.aspectRatio?.ifBlank { bb.aspectRatio } ?: bb.aspectRatio
                    val dualSafety = ContentSafetyFilter.evaluateImageRequest(
                        rawUserPrompt = bb.userPrompt,
                        rewrittenPrompt = scene,
                        isPhotoEdit = bb.isPhotoEdit,
                        isArabicUi = bb.isArabicUi,
                    )
                    if (!dualSafety.allowed) {
                        StageDirective.Abort(dualSafety.refusalMessage, ImageGenPhase.BLOCKED_SAFETY)
                    } else {
                        bb.scenePrompt = scene
                        bb.aspectRatio = aspect
                        StageDirective.Continue
                    }
                },
            )
        }

        val buildRenderJob: (PipelineBlackboard, String, String, Boolean) -> ImageRenderJob = { bb, slotId, promptText, editMode ->
            val (w, h) = dimensionsForAspectRatio(bb.aspectRatio)
            val ref = if (editMode) {
                bb.renderedSlots["slot_1"]?.outPngPath?.ifBlank { bb.referenceImagePath } ?: bb.referenceImagePath
            } else {
                ""
            }
            ImageRenderJob(
                slotId = slotId,
                prompt = promptText,
                aspectRatio = bb.aspectRatio,
                refImagePath = ref,
                isPhotoEdit = editMode,
                width = w,
                height = h,
                steps = defaultSteps,
            )
        }

        // Initial render stage (either Edit when reference photo provided, or T2I)
        stages += AgentStage.ImageT2iStage(
            stageId = "render_initial",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            requiredMemMb = requiredMemMb,
            slotsProvider = { bb ->
                listOf(buildRenderJob(bb, "slot_1", bb.scenePrompt, bb.isPhotoEdit))
            },
        )

        // Final safety-only critic stage used after the bounded 1x self-heal pass (cannot retry again!)
        fun buildArabicCompositeStage(targetArabic: String): AgentStage.NetworkCpuStage = AgentStage.NetworkCpuStage(
            stageId = "arabic_rtl_compositor",
            stepTitleEn = "Refining Arabic typography…",
            stepTitleAr = "جاري ضبط الخط العربي…",
            suspendEngineIfLowMemMb = 0L,
            optionalSkippable = false,
            timeoutMs = 15_000L,
            execute = { bb, sink ->
                sink.onProgress(targetArabic, 0.5f, null)
                compositeArabicText(bb, targetArabic)
                StageDirective.Continue
            },
        )

        fun buildFinalSafetyCriticStage(): AgentStage.LlmStage = AgentStage.LlmStage(
            stageId = "vit_safety_final",
            stepTitleEn = "Verifying final details…",
            stepTitleAr = "جاري التحقق النهائي من التفاصيل…",
            role = LlmRole.VIT_ANATOMY_CRITIC,
            requiresVision = true,
            optionalSkippable = false,
            buildMessages = { bb ->
                val expectedAr = bb.expectedArabicText.ifBlank { extractRequestedArabicText(bb.userPrompt).orEmpty() }
                listOf(
                    WireChatMessage(
                        role = "user",
                        content = buildAnatomyVitCritiquePrompt(
                            targetScenePrompt = bb.scenePrompt,
                            isPhotoEdit = bb.isPhotoEdit,
                            expectedArabicText = expectedAr,
                        ),
                        attachments = resolveCritiqueAttachment(bb),
                    ),
                )
            },
            onComplete = { bb, out ->
                val critique = parseVitCritiqueJson(out) ?: return@LlmStage StageDirective.Continue
                val expectedAr = bb.expectedArabicText.ifBlank { extractRequestedArabicText(bb.userPrompt).orEmpty() }
                val outcome = decideVitCritiqueOutcome(
                    critique = critique,
                    thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
                    retriesUsed = MAX_AUTO_RETRIES,
                    isPhotoEdit = bb.isPhotoEdit,
                    isArabicUi = bb.isArabicUi,
                    expectedArabicText = expectedAr,
                )
                when (outcome) {
                    is VitCritiqueOutcome.BlockUnsafe -> {
                        bb.generatedImageRefs.clear()
                        StageDirective.Abort(outcome.reason, ImageGenPhase.BLOCKED_SAFETY)
                    }
                    is VitCritiqueOutcome.CompositeArabicText -> {
                        bb.lastCritiqueDefect = outcome.defectSummary
                        StageDirective.InsertNext(buildArabicCompositeStage(outcome.expectedArabicText))
                    }
                    else -> StageDirective.Continue
                }
            },
        )

        // Primary 27L ViT Anatomy, Arabic-Script, Identity & Safety Critic stage
        stages += AgentStage.LlmStage(
            stageId = "vit_anatomy_critic",
            stepTitleEn = "Reviewing details…",
            stepTitleAr = "جاري مراجعة التفاصيل…",
            role = LlmRole.VIT_ANATOMY_CRITIC,
            requiresVision = true,
            optionalSkippable = false,
            buildMessages = { bb ->
                val expectedAr = bb.expectedArabicText.ifBlank { extractRequestedArabicText(bb.userPrompt).orEmpty() }
                if (expectedAr.isNotBlank() && bb.expectedArabicText.isBlank()) {
                    bb.expectedArabicText = expectedAr
                }
                listOf(
                    WireChatMessage(
                        role = "user",
                        content = buildAnatomyVitCritiquePrompt(
                            targetScenePrompt = bb.scenePrompt,
                            isPhotoEdit = bb.isPhotoEdit,
                            expectedArabicText = expectedAr,
                        ),
                        attachments = resolveCritiqueAttachment(bb),
                    ),
                )
            },
            onComplete = { bb, out ->
                val critique = parseVitCritiqueJson(out) ?: return@LlmStage StageDirective.Continue
                val expectedAr = bb.expectedArabicText.ifBlank { extractRequestedArabicText(bb.userPrompt).orEmpty() }
                val outcome = decideVitCritiqueOutcome(
                    critique = critique,
                    thermalPolicy = readThermalPolicy(),
                    retriesUsed = bb.retriesUsed,
                    isPhotoEdit = bb.isPhotoEdit,
                    isArabicUi = bb.isArabicUi,
                    expectedArabicText = expectedAr,
                )
                when (outcome) {
                    is VitCritiqueOutcome.BlockUnsafe -> {
                        bb.generatedImageRefs.clear()
                        StageDirective.Abort(outcome.reason, ImageGenPhase.BLOCKED_SAFETY)
                    }
                    is VitCritiqueOutcome.CompositeArabicText -> {
                        bb.lastCritiqueDefect = outcome.defectSummary
                        StageDirective.InsertNext(buildArabicCompositeStage(outcome.expectedArabicText))
                    }
                    is VitCritiqueOutcome.RetryOnce -> {
                        bb.retriesUsed += 1
                        bb.lastCritiqueDefect = outcome.defectSummary
                        bb.scenePrompt = outcome.refinedPrompt
                        val healStage: AgentStage = if (outcome.fixMode == FIX_MODE_EDIT) {
                            AgentStage.ImageEditStage(
                                stageId = "self_heal_surgical_edit",
                                stepTitleEn = "Refining hand & fine details…",
                                stepTitleAr = "جاري تحسين التفاصيل الدقيقة…",
                                requiredMemMb = requiredMemMb,
                                optionalSkippable = true,
                                jobProvider = { b -> buildRenderJob(b, "slot_1", outcome.refinedPrompt, true) },
                            )
                        } else {
                            AgentStage.ImageT2iStage(
                                stageId = "self_heal_regen",
                                stepTitleEn = "Refining composition…",
                                stepTitleAr = "جاري تحسين المشهد…",
                                requiredMemMb = requiredMemMb,
                                optionalSkippable = true,
                                slotsProvider = { b -> listOf(buildRenderJob(b, "slot_1", outcome.refinedPrompt, b.isPhotoEdit)) },
                            )
                        }
                        StageDirective.InsertAllNext(listOf(healStage, buildFinalSafetyCriticStage()))
                    }
                    VitCritiqueOutcome.Accept -> StageDirective.Continue
                }
            },
        )

        return stages
    }

    private fun extractFirstJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }
}
