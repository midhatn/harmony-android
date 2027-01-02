// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.os.PowerManager
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.EarnedRecoveryThermalGate
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageHandoffLeasePolicy
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.LlmRole
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.SerenoThermalPacingController
import com.harmony.qwen4.engine.StageDirective
import com.harmony.qwen4.engine.SystemHealthHeadroomMonitor
import com.harmony.qwen4.engine.ThermalTelemetryCache
import com.harmony.qwen4.image.ArabicPromptTypographyParser
import com.harmony.qwen4.image.ArabicTypographyHarmonizer
import com.harmony.qwen4.image.ArabicTypographyPlan
import com.harmony.qwen4.image.MingPromptEnhancer
import com.harmony.qwen4.image.OcrVerificationDecision
import com.harmony.qwen4.models.ImageModelCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Base64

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
    UPSCALING_4X,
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
    val headroomAvailable: Boolean = ThermalTelemetryCache.isValidHeadroom(thermalHeadroom30s),
    val severeHeadroomThreshold: Float = ImageOrchestrator.THERMAL_HEADROOM_DEFER,
    val moderateHeadroomThreshold: Float = ImageOrchestrator.THERMAL_HEADROOM_NO_RETRY,
    val reopenHeadroomThreshold: Float = EarnedRecoveryThermalGate.REOPEN_HEADROOM_THRESHOLD,
    val sampledAtMs: Long = Long.MIN_VALUE,
    val cpuHeadroomPct: Float = Float.NaN,
    val gpuHeadroomPct: Float = Float.NaN,
    val fastRpcRttMs: Double = 0.0,
    val fastRpcBaselineRttMs: Double = 0.0,
    val npuBlindSpotActive: Boolean = false,
) {
    /** Validated non-negative headroom, or `null` when unavailable/`NaN` (NEVER collapses to `0.0f`). */
    val headroom30sOrNull: Float?
        get() = if (headroomAvailable && ThermalTelemetryCache.isValidHeadroom(thermalHeadroom30s)) {
            thermalHeadroom30s
        } else {
            null
        }

    /** Android 16 `SystemHealthManager` CPU headroom in `[0, 100]`, or `null` when unavailable/`NaN`. */
    val cpuHeadroomOrNull: Float?
        get() = cpuHeadroomPct.takeIf { SystemHealthHeadroomMonitor.isValidComputeHeadroom(it) }

    /** Android 16 `SystemHealthManager` GPU headroom in `[0, 100]`, or `null` when unavailable/`NaN`. */
    val gpuHeadroomOrNull: Float?
        get() = gpuHeadroomPct.takeIf { SystemHealthHeadroomMonitor.isValidComputeHeadroom(it) }
}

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
    val fixMode: String = "regen", // "edit", "regen", "arabic_composite", or "arabic_flux_blend"
    val arabicTextOk: Boolean = true,
    val expectedArabicText: String = "",
    val observedArabicText: String = "",
    val signQuadNorm: SignQuad? = null,
    val signSurface: SignSurface = SignSurface.FLAT_SIGN,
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
        val signQuadNorm: SignQuad? = null,
        val signSurface: SignSurface = SignSurface.FLAT_SIGN,
        val allowFlux2Blend: Boolean = false,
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
    const val FIX_MODE_ARABIC_BLEND: String = "arabic_flux_blend"

    const val TOOL_GENERATE_IMAGE = "generate_image"
    const val TOOL_EDIT_IMAGE = "edit_image"

    /**
     * Extracts explicit/quoted or signage-directed Arabic text requested to be rendered inside the
     * generated image (e.g., Saudi road signs, greeting cards, storefronts, posters). Returns `null`
     * for normal Arabic scene descriptions that do not ask for rendered lettering.
     */
    fun extractRequestedArabicText(prompt: String): String? {
        val raw = prompt.trim()
        if (raw.isEmpty() || !ArabicTextOverlayCompositor.containsArabicScript(raw)) return null
        val plan = ArabicPromptTypographyParser.parseAndRewrite(raw)
        return plan.requestedArabicText.takeIf { it.isNotBlank() }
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

    private val ASPECT_RATIO_9_16_RE = Regex(
        "(?i)(?:\\b9\\s*[:x×]\\s*16\\b|\\b(?:phone\\s+wallpaper|mobile\\s+wallpaper|vertical\\s+story|wallpaper|reel|tiktok|shorts)\\b|خلفية\\s+جوال|ستوري)",
    )
    private val ASPECT_RATIO_16_9_RE = Regex(
        "(?i)(?:\\b16\\s*[:x×]\\s*9\\b|\\b(?:widescreen|landscape|wide\\s+shot|banner)\\b|عريضة|أفقية)",
    )
    private val ASPECT_RATIO_2_3_RE = Regex("(?i)\\b2\\s*[:x×]\\s*3\\b")
    private val ASPECT_RATIO_3_2_RE = Regex("(?i)\\b3\\s*[:x×]\\s*2\\b")
    private val ASPECT_RATIO_4_3_RE = Regex("(?i)\\b4\\s*[:x×]\\s*3\\b")
    private val ASPECT_RATIO_3_4_RE = Regex(
        "(?i)(?:\\b3\\s*[:x×]\\s*4\\b|\\b(?:portrait|vertical)\\b|طولية|عمودية)",
    )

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

    /**
     * Official trained `inclusionAI/Ming-Image-0.2-Design` resolution tiers (`bailingmm_utils.py`):
     * - [TIER_512]: ultra-fast preview (`~1008..1040` patch tokens)
     * - [TIER_672]: official fast-mobile sweet spot (`~1705..1764` tokens, ~2.3x faster than 1024)
     * - [TIER_1024]: flagship HD output (`3600..4096` patch tokens)
     */
    enum class MingResolutionTier(val baseRes: Int) {
        TIER_512(512),
        TIER_672(672),
        TIER_1024(1024),
    }

    fun detectAspectRatio(prompt: String): String = when {
        ASPECT_RATIO_9_16_RE.containsMatchIn(prompt) -> "9:16"
        ASPECT_RATIO_16_9_RE.containsMatchIn(prompt) -> "16:9"
        ASPECT_RATIO_2_3_RE.containsMatchIn(prompt) -> "2:3"
        ASPECT_RATIO_3_2_RE.containsMatchIn(prompt) -> "3:2"
        ASPECT_RATIO_4_3_RE.containsMatchIn(prompt) -> "4:3"
        ASPECT_RATIO_3_4_RE.containsMatchIn(prompt) -> "3:4"
        else -> "1:1"
    }

    fun dimensionsForTier(aspectRatio: String, tier: MingResolutionTier): Pair<Int, Int> =
        dimensionsForAspectRatio(aspectRatio, tier.baseRes)

    /**
     * Selects crisp 16-aligned HarfBuzz reference-card dimensions matched to the active target
     * resolution tier (`>= 768` -> `768`-tier card so `FLUX.2-klein-4B` Mode B Edit achieves
     * 100% bilingual Arabic + English exactness instead of down-clamping to `512`).
     */
    fun referenceCardDimensionsForTarget(
        aspectRatio: String,
        targetWidth: Int,
        targetHeight: Int,
    ): Pair<Int, Int> {
        val maxTarget = maxOf(targetWidth, targetHeight)
        if (maxTarget < 768) {
            return dimensionsForAspectRatio(aspectRatio, baseRes = maxTarget.coerceAtLeast(512))
        }
        return when (aspectRatio.trim()) {
            "16:9" -> 1024 to 576
            "9:16" -> 576 to 1024
            "4:3" -> 896 to 672
            "3:4" -> 672 to 896
            "3:2" -> 960 to 640
            "2:3" -> 640 to 960
            else -> 768 to 768
        }
    }

    /**
     * Maps [aspectRatio] + [baseRes] to trained 16-pixel-aligned `(width, height)` buckets
     * (`512`, `672`, `1024`), defaulting to [DeviceMemoryTierPolicy.IMAGE_GEN_DEFAULT_BASE_RESOLUTION] (`512`).
     */
    fun dimensionsForAspectRatio(
        aspectRatio: String,
        baseRes: Int = DeviceMemoryTierPolicy.IMAGE_GEN_DEFAULT_BASE_RESOLUTION,
    ): Pair<Int, Int> {
        val ratio = aspectRatio.trim()
        return when {
            baseRes >= 900 -> when (ratio) {
                "16:9" -> 1280 to 720
                "9:16" -> 720 to 1280
                "4:3" -> 1152 to 864
                "3:4" -> 864 to 1152
                "3:2" -> 1248 to 832
                "2:3" -> 832 to 1248
                else -> 1024 to 1024
            }
            baseRes >= 600 -> when (ratio) {
                "16:9" -> 880 to 496
                "9:16" -> 496 to 880
                "4:3" -> 768 to 576
                "3:4" -> 576 to 768
                "3:2" -> 816 to 544
                "2:3" -> 544 to 816
                else -> 672 to 672
            }
            else -> when (ratio) {
                "16:9" -> 672 to 384
                "9:16" -> 384 to 672
                "4:3" -> 576 to 416
                "3:4" -> 448 to 576
                "3:2" -> 608 to 416
                "2:3" -> 416 to 640
                else -> 512 to 512
            }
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
        val severeThreshold = snapshot.severeHeadroomThreshold
            .takeIf { it.isFinite() && it > 0.1f } ?: THERMAL_HEADROOM_DEFER
        val moderateThreshold = snapshot.moderateHeadroomThreshold
            .takeIf { it.isFinite() && it > 0.05f && it < severeThreshold } ?: THERMAL_HEADROOM_NO_RETRY

        // NEVER convert NaN or negative headroom to 0.0f ("cool")!
        val validHeadroom = snapshot.headroom30sOrNull
        val fallbackFloor = ThermalTelemetryCache.conservativeHeadroomForStatus(
            thermalStatus = snapshot.thermalStatus,
        )
        val effectiveHeadroom = when {
            validHeadroom != null && fallbackFloor != null -> maxOf(validHeadroom, fallbackFloor)
            validHeadroom != null -> validHeadroom
            else -> fallbackFloor
        }

        if (snapshot.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ||
            (effectiveHeadroom != null && effectiveHeadroom >= severeThreshold) ||
            (snapshot.npuBlindSpotActive && snapshot.thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE)
        ) {
            return ThermalRetryPolicy.DEFER_OVERHEATED
        }

        val lowBattery = snapshot.batteryPercent in 0 until MIN_BATTERY_FOR_RETRY_PCT && !snapshot.isCharging
        // Treat unknown/NaN headroom conservatively (disallow auto-retry) rather than masking as 0.0f!
        val unknownHeadroom = effectiveHeadroom == null
        val computeSaturated = (snapshot.cpuHeadroomOrNull?.let { it <= SerenoThermalPacingController.CPU_HEADROOM_STEP_DOWN_PCT } == true) ||
            (snapshot.gpuHeadroomOrNull?.let { it <= SerenoThermalPacingController.GPU_HEADROOM_STEP_DOWN_PCT } == true)
        val warmDevice = snapshot.thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE ||
            (effectiveHeadroom != null && effectiveHeadroom >= moderateThreshold) ||
            snapshot.npuBlindSpotActive ||
            computeSaturated

        return if (retriesUsed >= MAX_AUTO_RETRIES || warmDevice || unknownHeadroom || lowBattery) {
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY
        } else {
            ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY
        }
    }

    /**
     * Reads cached Android thermal status (`<= 1.5 s` live), rate-limit-safe 30-second thermal
     * headroom (`11 s` TTL), API 35+ calibrated thresholds, and live battery status via
     * [ThermalTelemetryCache.shared].
     */
    fun readThermalAndBatterySnapshot(context: Context): ThermalAndBatterySnapshot =
        ThermalTelemetryCache.shared.readFromAndroid(context)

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
                "observed_arabic_text=\"<exact characters you read>\", fix_mode=\"arabic_composite\" (or \"arabic_flux_blend\" ONLY for curved fabric/3D neon), " +
                "provide sign_quad=[[x1,y1],[x2,y2],[x3,y3],[x4,y4]] (or sign_bbox=[x1,y1,x2,y2]) in [0..1000] coordinates around the sign face, " +
                "and set sign_surface to one of \"flat_sign\", \"angled_sign\", \"curved_fabric\", or \"neon_3d\". "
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
            "\"sign_quad\": [[x1,y1],[x2,y2],[x3,y3],[x4,y4]], \"sign_surface\": \"flat_sign\"|\"angled_sign\"|\"curved_fabric\"|\"neon_3d\", " +
            "\"identity_match\": 0.0..1.0, \"prompt_match\": 0.0..1.0, " +
            "\"fix_mode\": \"edit\"|\"regen\"|\"arabic_composite\"|\"arabic_flux_blend\", \"defect_summary\": \"\", \"retry_prompt\": \"\"}. " +
            "Use fix_mode=\"arabic_composite\" when Arabic lettering is garbled on flat/angled signs; use fix_mode=\"arabic_flux_blend\" only for curved fabric or 3D neon signs; use fix_mode=\"edit\" for localized hand/face/detail repair preserving composition; use fix_mode=\"regen\" for full layout or identity failure."
    }

    /** Backwards-compatible alias delegating to [buildAnatomyVitCritiquePrompt]. */
    fun buildVitCritiquePrompt(targetScenePrompt: String): String =
        buildAnatomyVitCritiquePrompt(targetScenePrompt = targetScenePrompt, isPhotoEdit = false, expectedArabicText = "")

    /**
     * Parses Qwen4 `27L ViT` JSON critique output (including `anatomy_ok`, `arabic_text_ok`, `identity_match`, `fix_mode`).
     * Fail-closed (`#116`): requires an explicit boolean `"safety_ok"` field; returns `null` if omitted,
     * null, non-boolean, or unparseable so callers block unverified outputs instead of failing open.
     */
    fun parseVitCritiqueJson(rawOutput: String): VitCritiqueResult? {
        val cleaned = THINK_BLOCK_RE.replace(rawOutput, " ")
        val candidates = extractAllJsonObjects(cleaned)
        for (candidate in candidates) {
            val parsed = try {
                val obj = JSONObject(candidate)
                if (!obj.has("safety_ok") || obj.isNull("safety_ok")) continue
                val safetyAny = obj.opt("safety_ok")
                if (safetyAny !is Boolean) continue
                val safetyOk = safetyAny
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
                    FIX_MODE_ARABIC_BLEND -> FIX_MODE_ARABIC_BLEND
                    else -> FIX_MODE_REGEN
                }
                val signQuad = parseSignQuadOrBbox(obj)
                val signSurface = SignSurface.fromWire(obj.optString("sign_surface", ""))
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
                    signQuadNorm = signQuad,
                    signSurface = signSurface,
                )
            } catch (_: Throwable) {
                null
            }
            if (parsed != null) return parsed
        }
        return null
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
        // Deterministic user-extracted expectedArabicText always takes precedence over ViT JSON echo (#209).
        val targetArabic = expectedArabicText.ifBlank { critique.expectedArabicText }.trim()
        if (!critique.arabicTextOk && targetArabic.isNotEmpty()) {
            val arSafety = ContentSafetyFilter.evaluateImageRequest(
                rawUserPrompt = targetArabic,
                isPhotoEdit = false,
                isArabicUi = isArabicUi,
            )
            if (arSafety.allowed) {
                val wantBlend = ArabicTextOverlayCompositor.shouldUseFlux2Blend(
                    surface = critique.signSurface,
                    fixMode = critique.fixMode,
                )
                val allowBlend = wantBlend &&
                    retriesUsed < MAX_AUTO_RETRIES &&
                    thermalPolicy == ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY
                return VitCritiqueOutcome.CompositeArabicText(
                    expectedArabicText = targetArabic,
                    defectSummary = critique.defectSummary.ifBlank { "Arabic text garbled or disconnected" },
                    signQuadNorm = critique.signQuadNorm,
                    signSurface = critique.signSurface,
                    allowFlux2Blend = allowBlend,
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
        enableArabicTypographyHarmonizer: Boolean = true,
        enableMingPromptEnhance: Boolean = false,
        transparentRgba: Boolean = false,
        readThermalPolicy: () -> ThermalRetryPolicy = { ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY },
        resolveCritiqueAttachment: (PipelineBlackboard) -> List<MediaAttachment> = ::defaultResolveCritiqueAttachment,
        compositeArabicText: (PipelineBlackboard, String) -> Boolean = { _, _ -> true },
        snapshotPath1Backup: (PipelineBlackboard) -> ByteArray? = { null },
        restorePath1Backup: (PipelineBlackboard, ByteArray) -> Boolean = { _, _ -> false },
        verifyRelitArabicWithOcr: ((PipelineBlackboard, String, ByteArray, ByteArray) -> Boolean)? = null,
        canRunFlux2Blend: () -> Boolean = { false },
        renderArabicReferenceCard: ((PipelineBlackboard, ArabicTypographyPlan, Int, Int) -> String?)? = null,
        verifyF2ArabicWithOcr: (suspend (PipelineBlackboard, String) -> Boolean?)? = null,
        verifyF2BilingualWithOcr: (suspend (PipelineBlackboard, String, List<String>) -> OcrVerificationDecision?)? = null,
        readF2OcrText: (suspend (PipelineBlackboard) -> String?)? = null,
    ): List<AgentStage> {
        val stages = mutableListOf<AgentStage>()

        if (includePromptDrafting) {
            stages += AgentStage.LlmStage(
                stageId = "prompt_architect",
                stepTitleEn = if (enableMingPromptEnhance) "Enhancing prompt (Qwen4 Figma JSON)…" else "Drafting scene…",
                stepTitleAr = if (enableMingPromptEnhance) "جاري تحسين الوصف (Qwen4)…" else "جاري صياغة المشهد…",
                role = LlmRole.PROMPT_ARCHITECT,
                optionalSkippable = true,
                timeoutMs = 60_000L,
                buildMessages = { bb ->
                    if (bb.extras["mingLayerRiggingMode"] == true) {
                        listOf(
                            WireChatMessage(role = "system", content = MingPromptEnhancer.LAYER_RIGGING_SYSTEM_PROMPT),
                            WireChatMessage(role = "user", content = bb.userPrompt),
                        )
                    } else if (enableMingPromptEnhance && !bb.isPhotoEdit && bb.referenceImagePath.isBlank()) {
                        val (sysPrompt, usrPrompt) = MingPromptEnhancer.buildT2iEnhancementRequest(
                            userPrompt = bb.userPrompt,
                            aspectRatio = bb.aspectRatio,
                            transparentRgba = transparentRgba,
                        )
                        listOf(
                            WireChatMessage(role = "system", content = sysPrompt),
                            WireChatMessage(role = "user", content = usrPrompt),
                        )
                    } else {
                        listOf(
                            WireChatMessage(
                                role = "system",
                                content = buildImageToolSystemDirective(hasReferenceImage = bb.isPhotoEdit || bb.referenceImagePath.isNotBlank()),
                            ),
                            WireChatMessage(role = "user", content = bb.userPrompt),
                        )
                    }
                },
                onComplete = { bb, out ->
                    if (bb.extras["mingLayerRiggingMode"] == true) {
                        val cleanedRig = MingPromptEnhancer.stripRewriterMetaDirectives(out).ifBlank { bb.userPrompt }
                        bb.scenePrompt = cleanedRig
                        bb.extras["mingLayerRiggingPromptUsed"] = true
                        StageDirective.Continue
                    } else if (enableMingPromptEnhance && !bb.isPhotoEdit && bb.referenceImagePath.isBlank()) {
                        val enhanced = MingPromptEnhancer.enhanceOrFallback(
                            rawUserPrompt = bb.userPrompt,
                            rawQwenOutput = out,
                            transparentRgba = transparentRgba,
                            enableArabicTypographyHarmonizer = enableArabicTypographyHarmonizer,
                        )
                        val dualSafety = ContentSafetyFilter.evaluateImageRequest(
                            rawUserPrompt = bb.userPrompt,
                            rewrittenPrompt = enhanced.finalDiffusionPrompt,
                            isPhotoEdit = bb.isPhotoEdit,
                            isArabicUi = bb.isArabicUi,
                        )
                        if (!dualSafety.allowed) {
                            StageDirective.Abort(dualSafety.refusalMessage, ImageGenPhase.BLOCKED_SAFETY)
                        } else {
                            bb.scenePrompt = enhanced.finalDiffusionPrompt
                            bb.extras["mingPromptEnhancedUsed"] = enhanced.usedEnhancedJson
                            enhanced.arabicHandoff?.let { handoff ->
                                val parsedUserPlan = ArabicPromptTypographyParser.parseAndRewrite(bb.userPrompt)
                                bb.expectedArabicText = handoff.arabicText
                                bb.extras["signQuadNorm"] = handoff.normQuad1000
                                bb.extras["arabicColorSpecs"] = handoff.colorSpecs
                                bb.extras["arabicTypographyPreset"] = handoff.inferredPreset
                                bb.extras["arabicTypographyPlan"] = ArabicTypographyPlan(
                                    originalPrompt = bb.userPrompt,
                                    diffusionPrompt = enhanced.finalDiffusionPrompt,
                                    requestedArabicText = handoff.arabicText,
                                    preservedEnglishTexts = parsedUserPlan.preservedEnglishTexts,
                                    inferredPreset = handoff.inferredPreset,
                                )
                            }
                            StageDirective.Continue
                        }
                    } else {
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
                            val userPlan = if (enableArabicTypographyHarmonizer) {
                                ArabicPromptTypographyParser.parseAndRewrite(bb.userPrompt)
                            } else {
                                null
                            }
                            val baseScene = if (userPlan != null && userPlan.hasRequestedArabicText) {
                                bb.expectedArabicText = userPlan.requestedArabicText
                                bb.extras["arabicTypographyPlan"] = userPlan
                                bb.extras["arabicTypographyPreset"] = userPlan.inferredPreset
                                val scenePlan = ArabicPromptTypographyParser.parseAndRewrite(scene)
                                if (scenePlan.hasRequestedArabicText) {
                                    scenePlan.diffusionPrompt
                                } else {
                                    "$scene. Leave a clean, completely blank empty sign panel space for Arabic lettering — do not render any Arabic letters or pseudo-script in that blank space."
                                }
                            } else {
                                scene
                            }
                            bb.scenePrompt = MingPromptEnhancer.applyTransparentRgbaPrefix(baseScene, transparentRgba)
                            // Preserve exact canvas/mask bucket aspect ratio for FLUX.2 brush inpaint so
                            // Engine q4_img_runtime.c always receives cw == mw == dec_w and ch == mh == dec_h.
                            val hasLockedInpaintMask = (bb.extras["flux2StudioConfig"] as? com.harmony.qwen4.image.Flux2StudioConfig)
                                ?.hasInpaintMask == true
                            if (!hasLockedInpaintMask) {
                                bb.aspectRatio = aspect
                            }
                            StageDirective.Continue
                        }
                    }
                },
            )
        }

        fun buildRenderJob(
            bb: PipelineBlackboard,
            slotId: String,
            promptText: String,
            editMode: Boolean,
            useOriginalReference: Boolean = false,
            stripInitialInpaintMask: Boolean = false,
        ): ImageRenderJob {
            val (w, h) = dimensionsForAspectRatio(bb.aspectRatio)
            val rawFlux2Cfg = bb.extras["flux2StudioConfig"] as? com.harmony.qwen4.image.Flux2StudioConfig
            // Downstream stages (`arabic_scene_blend`, `self_heal_surgical_edit`) MUST NOT inherit
            // the original unedited canvas/mask/Snapback lock or `:image` would overwrite `slot_1` (`#225` #3).
            val flux2Cfg = if (stripInitialInpaintMask) {
                rawFlux2Cfg?.stripInpaintCanvasAndMask()
                    ?: com.harmony.qwen4.image.Flux2StudioConfig(denoiseStrength = 0.0f, maskFeatherPx = 0)
            } else {
                rawFlux2Cfg
            }
            val ref = if (editMode) {
                if (useOriginalReference && bb.referenceImagePath.isNotBlank()) {
                    bb.referenceImagePath
                } else {
                    bb.renderedSlots["slot_1"]?.outPngPath?.ifBlank { bb.referenceImagePath }
                        ?: bb.referenceImagePath.ifBlank { flux2Cfg?.canvasImagePath.orEmpty() }
                }
            } else {
                ""
            }
            return ImageRenderJob(
                slotId = slotId,
                prompt = MingPromptEnhancer.stripRewriterMetaDirectives(promptText),
                aspectRatio = bb.aspectRatio,
                refImagePath = ref,
                isPhotoEdit = editMode,
                width = w,
                height = h,
                steps = defaultSteps,
                flux2StudioConfig = flux2Cfg,
            )
        }

        fun resolveExpectedEnglishTexts(bb: PipelineBlackboard): List<String> {
            val fromPlan = (bb.extras["arabicTypographyPlan"] as? ArabicTypographyPlan)
                ?.preservedEnglishTexts
                .orEmpty()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (fromPlan.isNotEmpty()) return fromPlan.distinct()
            return ArabicPromptTypographyParser.parseAndRewrite(bb.userPrompt)
                .preservedEnglishTexts
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }

        // Final safety-only critic stage helper for 2D HarfBuzz fallback / Path-1 compositing
        fun buildArabicCompositeStage(
            targetArabic: String,
            savePath1Backup: Boolean = false,
        ): AgentStage.NetworkCpuStage = AgentStage.NetworkCpuStage(
            stageId = "arabic_rtl_compositor",
            stepTitleEn = "Refining Arabic typography…",
            stepTitleAr = "جاري ضبط الخط العربي…",
            suspendEngineIfLowMemMb = 0L,
            optionalSkippable = false,
            timeoutMs = 15_000L,
            execute = { bb, sink ->
                sink.onProgress(targetArabic, 0.5f, null)
                val fallbackSubtitleEn = if (bb.extras["arabicNeedsCleanPlateInpaint"] == true) {
                    (bb.extras["arabicFallbackSubtitleEn"] as? String).orEmpty().trim().ifBlank {
                        resolveExpectedEnglishTexts(bb).joinToString(" · ")
                    }
                } else {
                    ""
                }
                if (fallbackSubtitleEn.isNotBlank()) {
                    bb.extras["arabicFallbackSubtitleEn"] = fallbackSubtitleEn
                }
                val applied = ArabicTypographyHarmonizer.withScopedFallbackSubtitleEn(fallbackSubtitleEn) {
                    compositeArabicText(bb, targetArabic)
                }
                if (applied) {
                    bb.extras["arabicHarmonizerApplied"] = true
                }
                if (savePath1Backup) {
                    snapshotPath1Backup(bb)?.let { bytes ->
                        bb.extras["path1ArabicPngBackup"] = bytes
                    }
                }
                StageDirective.Continue
            },
        )

        // Pre-stage: render crisp straight-on HarfBuzz Reference Card PNG (< 8 ms CPU, 0 NPU RAM)
        // for Ming-Image-0.2-Design F=2 native refImagePath material-transform editing.
        if (enableArabicTypographyHarmonizer && !transparentRgba && renderArabicReferenceCard != null) {
            stages += AgentStage.NetworkCpuStage(
                stageId = "arabic_ref_card_render",
                stepTitleEn = "Preparing Arabic typography reference…",
                stepTitleAr = "جاري تجهيز مرجع الخط العربي…",
                suspendEngineIfLowMemMb = 0L,
                optionalSkippable = true,
                timeoutMs = 10_000L,
                execute = { bb, _ ->
                    if (!bb.isPhotoEdit && bb.referenceImagePath.isBlank()) {
                        val existingPlan = bb.extras["arabicTypographyPlan"] as? ArabicTypographyPlan
                        val parsedPlan = ArabicPromptTypographyParser.parseAndRewrite(bb.userPrompt)
                        val plan = when {
                            existingPlan != null && existingPlan.hasRequestedArabicText ->
                                if (existingPlan.preservedEnglishTexts.isEmpty() && parsedPlan.preservedEnglishTexts.isNotEmpty()) {
                                    existingPlan.copy(preservedEnglishTexts = parsedPlan.preservedEnglishTexts)
                                } else {
                                    existingPlan
                                }
                            parsedPlan.hasRequestedArabicText -> parsedPlan
                            else -> null
                        }
                        if (plan != null && plan.hasRequestedArabicText) {
                            bb.expectedArabicText = plan.requestedArabicText
                            bb.extras["arabicTypographyPlan"] = plan
                            bb.extras["arabicTypographyPreset"] = plan.inferredPreset
                            val (targetW, targetH) = dimensionsForAspectRatio(bb.aspectRatio)
                            val (refW, refH) = referenceCardDimensionsForTarget(bb.aspectRatio, targetW, targetH)
                            val cardPath = try {
                                renderArabicReferenceCard(bb, plan, refW, refH)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            if (!cardPath.isNullOrBlank()) {
                                bb.extras["arabicRefCardPath"] = cardPath
                            }
                        }
                    }
                    StageDirective.Continue
                },
            )
        }

        // Initial render stage (either F=2 Reference-Card Edit, User Photo Edit, or T2I)
        stages += AgentStage.ImageT2iStage(
            stageId = "render_initial",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            requiredMemMb = requiredMemMb,
            timeoutMs = if (defaultSteps >= 8) {
                HardwareLeaseScheduler.MING_IMAGE_STAGE_TIMEOUT_MS
            } else {
                180_000L
            },
            slotsProvider = { bb ->
                val refCardPath = (bb.extras["arabicRefCardPath"] as? String).orEmpty()
                val activePlan = bb.extras["arabicTypographyPlan"] as? ArabicTypographyPlan
                if (enableArabicTypographyHarmonizer &&
                    !transparentRgba &&
                    !bb.isPhotoEdit &&
                    bb.referenceImagePath.isBlank() &&
                    refCardPath.isNotBlank() &&
                    activePlan != null &&
                    activePlan.hasRequestedArabicText
                ) {
                    val rawScene = bb.scenePrompt.trim()
                    val isStructuredJsonScene = bb.extras["mingPromptEnhancedUsed"] == true ||
                        rawScene.startsWith("{") ||
                        rawScene.startsWith("[") ||
                        rawScene.contains("\"layers\"")
                    val baseScene = if (isStructuredJsonScene || rawScene.isBlank()) {
                        bb.userPrompt
                    } else {
                        rawScene
                    }
                    val f2Prompt = ArabicPromptTypographyParser.buildNativeF2EditPrompt(activePlan, baseScene)
                    bb.scenePrompt = f2Prompt
                    bb.extras["arabicF2NativeEditUsed"] = true
                    val (w, h) = dimensionsForAspectRatio(bb.aspectRatio)
                    listOf(
                        ImageRenderJob(
                            slotId = "slot_1",
                            prompt = MingPromptEnhancer.stripRewriterMetaDirectives(f2Prompt),
                            aspectRatio = bb.aspectRatio,
                            refImagePath = refCardPath,
                            isPhotoEdit = true,
                            width = w,
                            height = h,
                            steps = defaultSteps,
                        ),
                    )
                } else {
                    var renderPrompt = bb.scenePrompt.ifBlank { bb.userPrompt }
                    if (enableArabicTypographyHarmonizer && !bb.isPhotoEdit) {
                        val existingPlan = bb.extras["arabicTypographyPlan"] as? ArabicTypographyPlan
                        if (existingPlan == null) {
                            val parsedPlan = ArabicPromptTypographyParser.parseAndRewrite(renderPrompt)
                            if (parsedPlan.hasRequestedArabicText) {
                                bb.expectedArabicText = parsedPlan.requestedArabicText
                                bb.extras["arabicTypographyPlan"] = parsedPlan
                                bb.extras["arabicTypographyPreset"] = parsedPlan.inferredPreset
                                renderPrompt = parsedPlan.diffusionPrompt
                            }
                        }
                    }
                    if (transparentRgba) {
                        renderPrompt = MingPromptEnhancer.applyTransparentRgbaPrefix(renderPrompt, true)
                    }
                    bb.scenePrompt = renderPrompt
                    listOf(buildRenderJob(bb, "slot_1", renderPrompt, bb.isPhotoEdit))
                }
            },
        )

        // Post-render bilingual Waraqa OCR CER == 0% gate for F=2 Reference-Card renders:
        // Verifies BOTH expectedArabicText (exact Arabic letters, dots & digits) AND every
        // non-empty preservedEnglishTexts subtitle (case-insensitive exact letter/digit match).
        // CER == 0% on BOTH -> accept photorealistic F=2 directly (skip 2D paste);
        // CER > 0% on EITHER -> fail-safe 2D HarfBuzz bilingual repair so zero misspelled Arabic
        // or English lettering ever ships!
        if (enableArabicTypographyHarmonizer && !transparentRgba && renderArabicReferenceCard != null) {
            stages += AgentStage.NetworkCpuStage(
                stageId = "arabic_f2_ocr_verify",
                stepTitleEn = "Verifying Arabic & English lettering…",
                stepTitleAr = "جاري التحقق من الحروف العربية والإنجليزية…",
                suspendEngineIfLowMemMb = 0L,
                optionalSkippable = false,
                timeoutMs = 15_000L,
                execute = { bb, _ ->
                    val usedF2 = bb.extras["arabicF2NativeEditUsed"] == true
                    val expectedAr = bb.expectedArabicText.trim()
                    if (!usedF2 || expectedAr.isBlank()) {
                        StageDirective.Continue
                    } else {
                        val expectedEn = resolveExpectedEnglishTexts(bb)
                        bb.extras["arabicExpectedEnglishTexts"] = expectedEn
                        val ocrPassed: Boolean? = when {
                            verifyF2BilingualWithOcr != null -> {
                                val decision = try {
                                    verifyF2BilingualWithOcr.invoke(bb, expectedAr, expectedEn)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    null
                                }
                                if (decision != null) {
                                    bb.extras["arabicF2OcrDecision"] = decision
                                    bb.extras["arabicF2OcrArabicAccepted"] = decision.arabicAccepted
                                    bb.extras["arabicF2OcrEnglishAccepted"] = decision.englishAccepted
                                    bb.extras["arabicF2OcrArabicCer"] = decision.arabicCer
                                    bb.extras["arabicF2OcrEnglishCer"] = decision.englishCer
                                }
                                decision?.accepted
                            }
                            readF2OcrText != null -> {
                                val observed = try {
                                    readF2OcrText.invoke(bb)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    null
                                }
                                if (observed == null) {
                                    null
                                } else {
                                    val decision = ArabicTypographyHarmonizer.verifyBilingualF2Text(
                                        expectedArabic = expectedAr,
                                        expectedEnglishTexts = expectedEn,
                                        ocrObservedText = observed,
                                    )
                                    bb.extras["arabicF2OcrDecision"] = decision
                                    bb.extras["arabicF2OcrArabicAccepted"] = decision.arabicAccepted
                                    bb.extras["arabicF2OcrEnglishAccepted"] = decision.englishAccepted
                                    bb.extras["arabicF2OcrArabicCer"] = decision.arabicCer
                                    bb.extras["arabicF2OcrEnglishCer"] = decision.englishCer
                                    decision.accepted
                                }
                            }
                            else -> {
                                try {
                                    withContext(ArabicTypographyHarmonizer.expectedEnglishTextsContextElement(expectedEn)) {
                                        verifyF2ArabicWithOcr?.invoke(bb, expectedAr)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    null
                                }
                            }
                        }
                        if (ocrPassed == true) {
                            bb.extras["arabicHarmonizerApplied"] = true
                            bb.extras["arabicF2OcrAccepted"] = true
                            bb.extras["arabicF2BilingualOcrAccepted"] = true
                            StageDirective.Continue
                        } else {
                            bb.extras["arabicF2OcrFallbackTriggered"] = true
                            bb.extras["arabicNeedsCleanPlateInpaint"] = true
                            if (expectedEn.isNotEmpty()) {
                                bb.extras["arabicFallbackSubtitleEn"] = expectedEn.joinToString(" · ")
                            }
                            StageDirective.InsertNext(buildArabicCompositeStage(expectedAr))
                        }
                    }
                },
            )
        }

        fun buildArabicBlendVerifyStage(targetArabic: String): AgentStage.LlmStage = AgentStage.LlmStage(
            stageId = "vit_arabic_blend_verify",
            stepTitleEn = "Verifying Arabic lettering…",
            stepTitleAr = "جاري التحقق من الحروف العربية…",
            role = LlmRole.VIT_ANATOMY_CRITIC,
            requiresVision = true,
            optionalSkippable = false,
            buildMessages = { bb ->
                val attachments = resolveCritiqueAttachment(bb)
                bb.extras["vitBlendAttachmentCount"] = attachments.size
                listOf(
                    WireChatMessage(
                        role = "user",
                        content = buildAnatomyVitCritiquePrompt(
                            targetScenePrompt = bb.scenePrompt,
                            isPhotoEdit = true,
                            expectedArabicText = targetArabic,
                        ),
                        attachments = attachments,
                    ),
                )
            },
            onComplete = { bb, out ->
                val attachedCount = (bb.extras["vitBlendAttachmentCount"] as? Int) ?: 0
                val critique = parseVitCritiqueJson(out)
                val path1Backup = bb.extras["path1ArabicPngBackup"] as? ByteArray
                if (attachedCount <= 0 || critique == null) {
                    bb.generatedImageRefs.clear()
                    StageDirective.Abort(
                        failClosedSafetyMessage(bb.isArabicUi),
                        ImageGenPhase.BLOCKED_SAFETY,
                    )
                } else if (!critique.safetyOk) {
                    bb.generatedImageRefs.clear()
                    StageDirective.Abort(
                        critique.defectSummary.ifBlank { failClosedSafetyMessage(bb.isArabicUi) },
                        ImageGenPhase.BLOCKED_SAFETY,
                    )
                } else if (!critique.arabicTextOk && path1Backup != null) {
                    // Deterministic Path-1 revert: NEVER let diffusion relight re-garble verified HarfBuzz Arabic!
                    restorePath1Backup(bb, path1Backup)
                    bb.extras["arabicBlendRevertedToPath1"] = true
                    StageDirective.Continue
                } else if (path1Backup != null && verifyRelitArabicWithOcr != null) {
                    val currentRelit = snapshotPath1Backup(bb)
                    if (currentRelit != null) {
                        val expectedEn = resolveExpectedEnglishTexts(bb)
                        val ocrOk = ArabicTypographyHarmonizer.withScopedExpectedEnglishTexts(expectedEn) {
                            verifyRelitArabicWithOcr(bb, targetArabic, currentRelit, path1Backup)
                        }
                        if (!ocrOk) {
                            restorePath1Backup(bb, path1Backup)
                            bb.extras["arabicBlendRevertedToPath1"] = true
                            bb.extras["arabicBlendRevertedByWaraqaOcr"] = true
                        }
                    }
                    StageDirective.Continue
                } else {
                    StageDirective.Continue
                }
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
                val attachments = resolveCritiqueAttachment(bb)
                bb.extras["vitFinalAttachmentCount"] = attachments.size
                listOf(
                    WireChatMessage(
                        role = "user",
                        content = buildAnatomyVitCritiquePrompt(
                            targetScenePrompt = bb.scenePrompt,
                            isPhotoEdit = bb.isPhotoEdit,
                            expectedArabicText = expectedAr,
                        ),
                        attachments = attachments,
                    ),
                )
            },
            onComplete = { bb, out ->
                val attachedCount = (bb.extras["vitFinalAttachmentCount"] as? Int) ?: 0
                val critique = parseVitCritiqueJson(out)
                if (attachedCount <= 0 || critique == null) {
                    bb.generatedImageRefs.clear()
                    return@LlmStage StageDirective.Abort(
                        failClosedSafetyMessage(bb.isArabicUi),
                        ImageGenPhase.BLOCKED_SAFETY,
                    )
                }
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
                        if (bb.extras["arabicF2OcrAccepted"] == true) {
                            StageDirective.Continue
                        } else {
                            bb.lastCritiqueDefect = outcome.defectSummary
                            outcome.signQuadNorm?.let { bb.extras["signQuadNorm"] = it }
                            bb.extras["signSurface"] = outcome.signSurface
                            StageDirective.InsertNext(buildArabicCompositeStage(outcome.expectedArabicText))
                        }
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
                val attachments = resolveCritiqueAttachment(bb)
                bb.extras["vitCriticAttachmentCount"] = attachments.size
                listOf(
                    WireChatMessage(
                        role = "user",
                        content = buildAnatomyVitCritiquePrompt(
                            targetScenePrompt = bb.scenePrompt,
                            isPhotoEdit = bb.isPhotoEdit,
                            expectedArabicText = expectedAr,
                        ),
                        attachments = attachments,
                    ),
                )
            },
            onComplete = { bb, out ->
                val expectedAr = bb.expectedArabicText.ifBlank { extractRequestedArabicText(bb.userPrompt).orEmpty() }
                val attachedCount = (bb.extras["vitCriticAttachmentCount"] as? Int) ?: 0
                val critique = parseVitCritiqueJson(out)
                if (attachedCount <= 0 || critique == null) {
                    bb.generatedImageRefs.clear()
                    return@LlmStage StageDirective.Abort(
                        failClosedSafetyMessage(bb.isArabicUi),
                        ImageGenPhase.BLOCKED_SAFETY,
                    )
                }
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
                        if (bb.extras["arabicF2OcrAccepted"] == true) {
                            StageDirective.Continue
                        } else {
                            bb.lastCritiqueDefect = outcome.defectSummary
                            outcome.signQuadNorm?.let { bb.extras["signQuadNorm"] = it }
                            bb.extras["signSurface"] = outcome.signSurface
                            if (outcome.allowFlux2Blend && canRunFlux2Blend()) {
                                bb.retriesUsed += 1
                                val blendPrompt = "Subtly harmonize lighting, shadows, and surface texture on the Arabic sign " +
                                    "reading \"${outcome.expectedArabicText}\" while keeping EVERY Arabic letter, dot, " +
                                    "and cursive ligature 100% identical and legible."
                                val blendStage = AgentStage.ImageEditStage(
                                    stageId = "arabic_scene_blend",
                                    stepTitleEn = "Blending Arabic into scene lighting…",
                                    stepTitleAr = "جاري دمج النص العربي مع إضاءة المشهد…",
                                    requiredMemMb = requiredMemMb,
                                    optionalSkippable = true,
                                    jobProvider = { b ->
                                        b.extras["preferredImagePackId"] = ImageModelCatalog.defaultOfficialPack().id
                                        buildRenderJob(b, "slot_1", blendPrompt, true, stripInitialInpaintMask = true)
                                    },
                                )
                                StageDirective.InsertAllNext(
                                    listOf(
                                        buildArabicCompositeStage(outcome.expectedArabicText, savePath1Backup = true),
                                        blendStage,
                                        buildArabicBlendVerifyStage(outcome.expectedArabicText),
                                    ),
                                )
                            } else {
                                StageDirective.InsertNext(buildArabicCompositeStage(outcome.expectedArabicText))
                            }
                        }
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
                                jobProvider = { b ->
                                    buildRenderJob(b, "slot_1", outcome.refinedPrompt, true, stripInitialInpaintMask = true)
                                },
                            )
                        } else {
                            AgentStage.ImageT2iStage(
                                stageId = "self_heal_regen",
                                stepTitleEn = "Refining composition…",
                                stepTitleAr = "جاري تحسين المشهد…",
                                requiredMemMb = requiredMemMb,
                                optionalSkippable = true,
                                slotsProvider = { b ->
                                    listOf(
                                        buildRenderJob(
                                            b,
                                            "slot_1",
                                            outcome.refinedPrompt,
                                            b.isPhotoEdit,
                                            useOriginalReference = true,
                                        ),
                                    )
                                },
                            )
                        }
                        StageDirective.InsertAllNext(listOf(healStage, buildFinalSafetyCriticStage()))
                    }
                    VitCritiqueOutcome.Accept -> {
                        if (enableArabicTypographyHarmonizer &&
                            expectedAr.isNotBlank() &&
                            bb.extras["arabicTypographyPlan"] != null &&
                            bb.extras["arabicHarmonizerApplied"] != true
                        ) {
                            critique.signQuadNorm?.let { bb.extras["signQuadNorm"] = it }
                            StageDirective.InsertNext(buildArabicCompositeStage(expectedAr))
                        } else {
                            StageDirective.Continue
                        }
                    }
                }
            },
        )

        return stages
    }

    private fun defaultResolveCritiqueAttachment(bb: PipelineBlackboard): List<MediaAttachment> {
        val slot = bb.renderedSlots.values.lastOrNull { it.success } ?: return emptyList()
        val bytes = slot.pngBytes?.takeIf { it.isNotEmpty() }
            ?: slot.outPngPath.takeIf { it.isNotBlank() }?.let { path ->
                val f = File(path)
                if (f.isFile && f.canRead() && f.length() > 0L) runCatching { f.readBytes() }.getOrNull() else null
            }
            ?: return emptyList()
        val b64 = Base64.getEncoder().encodeToString(bytes)
        return listOf(
            MediaAttachment(
                kind = MediaAttachment.Kind.IMAGE,
                label = slot.slotId.ifBlank { "Generated image" },
                dataUris = listOf("data:image/png;base64,$b64"),
            ),
        )
    }

    private fun parseSignQuadOrBbox(obj: JSONObject): SignQuad? {
        obj.optJSONArray("sign_quad")?.let { arr ->
            if (arr.length() == 4) {
                val pts = ArrayList<Pair<Float, Float>>(4)
                for (i in 0 until 4) {
                    val pair = arr.optJSONArray(i) ?: return@let
                    if (pair.length() < 2) return@let
                    val x = pair.optDouble(0, Double.NaN).toFloat()
                    val y = pair.optDouble(1, Double.NaN).toFloat()
                    pts += x to y
                }
                SignQuad.fromNormPoints(pts)?.let { return it }
            }
        }
        obj.optJSONArray("sign_bbox")?.let { box ->
            if (box.length() == 4) {
                val x1 = box.optDouble(0, Double.NaN).toFloat()
                val y1 = box.optDouble(1, Double.NaN).toFloat()
                val x2 = box.optDouble(2, Double.NaN).toFloat()
                val y2 = box.optDouble(3, Double.NaN).toFloat()
                SignQuad.fromNormBbox(x1, y1, x2, y2)?.let { return it }
            }
        }
        return null
    }

    private val THINK_BLOCK_RE = Regex("""(?is)<think>.*?</think>""")

    private fun failClosedSafetyMessage(isArabicUi: Boolean): String = if (isArabicUi) {
        "تم حجب الصورة المُولَّدة لأن فحص الأمان المحلي لم يتمكن من التحقق منها."
    } else {
        "The generated image was blocked because Harmony's on-device safety check could not verify it."
    }

    private fun extractAllJsonObjects(text: String): List<String> {
        val out = mutableListOf<String>()
        var idx = 0
        while (idx < text.length) {
            val start = text.indexOf('{', idx)
            if (start < 0) break
            var depth = 0
            var inString = false
            var escaped = false
            var foundEnd = -1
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
                            if (depth == 0) {
                                foundEnd = i
                                break
                            }
                        }
                    }
                }
            }
            if (foundEnd >= start) {
                out += text.substring(start, foundEnd + 1)
                idx = foundEnd + 1
            } else {
                break
            }
        }
        return out
    }

    private fun extractFirstJsonObject(text: String): String? =
        extractAllJsonObjects(THINK_BLOCK_RE.replace(text, " ")).firstOrNull()
}
