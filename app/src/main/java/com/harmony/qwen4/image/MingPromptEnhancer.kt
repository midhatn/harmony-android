// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Official Prompt Enhancement templates & RGBA transparent-prefix contract
// adapted from inclusionAI/Ming-Image (MIT License, https://github.com/inclusionAI/Ming-Image).
package com.harmony.qwen4.image

import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.SignQuad
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Normalized Figma-style layer coordinates (`cx`, `cy`, `w`, `h` in `[0.0, 1.0]`).
 */
data class MingLayerCoordinates(
    val cx: Float,
    val cy: Float,
    val w: Float,
    val h: Float,
) {
    fun toFormattedString(): String =
        String.format(Locale.US, "cx: %.3f, cy: %.3f, w: %.3f, h: %.3f", cx, cy, w, h)

    /** Converts normalized `[0..1]` center-size box to a `[0..1000]` 4-corner [SignQuad] for [ArabicTypographyHarmonizer]. */
    fun toNormQuad1000(): SignQuad {
        val x1 = ((cx - w * 0.5f) * 1000f).coerceIn(0f, 999f)
        val y1 = ((cy - h * 0.5f) * 1000f).coerceIn(0f, 999f)
        val x2 = ((cx + w * 0.5f) * 1000f).coerceIn(x1 + 1f, 1000f)
        val y2 = ((cy + h * 0.5f) * 1000f).coerceIn(y1 + 1f, 1000f)
        return SignQuad(x1, y1, x2, y1, x2, y2, x1, y2)
    }

    /** Converts normalized `[0..1]` box into exact pixel bounding box `(left, top, right, bottom)`. */
    fun toPixelBbox(imageWidth: Int, imageHeight: Int): PixelBbox {
        val iw = imageWidth.coerceAtLeast(1)
        val ih = imageHeight.coerceAtLeast(1)
        val left = ((cx - w * 0.5f) * iw).roundToInt().coerceIn(0, iw - 1)
        val top = ((cy - h * 0.5f) * ih).roundToInt().coerceIn(0, ih - 1)
        val right = ((cx + w * 0.5f) * iw).roundToInt().coerceIn(left + 1, iw)
        val bottom = ((cy + h * 0.5f) * ih).roundToInt().coerceIn(top + 1, ih)
        return PixelBbox(left, top, right, bottom)
    }
}

data class PixelBbox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}

data class MingCanvasSettings(
    val aspectRatio: String,
    val ambientLighting: String,
    val imageStyle: String,
)

data class MingFigmaLayer(
    val description: String,
    val coordinatesRaw: String,
    val coordinates: MingLayerCoordinates,
    val hierarchyAndRelation: String,
    val colorSpecs: List<String>,
)

data class MingFigmaCaption(
    val canvasSettings: MingCanvasSettings,
    val layers: List<MingFigmaLayer>,
) {
    fun toCanonicalJsonString(): String {
        val root = JSONObject()
        root.put(
            "canvas_settings",
            JSONObject().apply {
                put("aspect_ratio", canvasSettings.aspectRatio)
                put("ambient_lighting", canvasSettings.ambientLighting)
                put("image_style", canvasSettings.imageStyle)
            },
        )
        val layerArr = JSONArray()
        for (layer in layers) {
            layerArr.put(
                JSONObject().apply {
                    put("description", layer.description)
                    put("coordinates", layer.coordinates.toFormattedString())
                    put("hierarchy_and_relation", layer.hierarchyAndRelation)
                    put("color_specs", JSONArray(layer.colorSpecs))
                },
            )
        }
        root.put("layers", layerArr)
        return root.toString()
    }
}

/**
 * Arabic text layer extracted directly from a validated `Ming-Image-0.2-Design` Figma-JSON caption,
 * carrying its exact `(cx, cy, w, h)` normalized bounding box and hex palette for [ArabicTypographyHarmonizer].
 */
data class ExtractedArabicLayerHandoff(
    val arabicText: String,
    val layerIndex: Int,
    val coordinates: MingLayerCoordinates,
    val normQuad1000: SignQuad,
    val colorSpecs: List<String>,
    val inferredPreset: ArabicTypographyPreset,
)

/**
 * Single foreground target bounding box (`xyxy` normalized `0..999` on a `1000x1000` grid) for
 * zero-PE Bounding-Box-Guided Layer Decomposition (`assets/layer_samples/bbox_prompt.txt`).
 */
data class LayerBboxTarget(
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val targetLabel: String,
) {
    companion object {
        fun fromNormalized(
            x1Frac: Float,
            y1Frac: Float,
            x2Frac: Float,
            y2Frac: Float,
            targetLabel: String,
        ): LayerBboxTarget {
            val a = (x1Frac.coerceIn(0f, 1f) * 999f).roundToInt()
            val b = (y1Frac.coerceIn(0f, 1f) * 999f).roundToInt()
            val c = (x2Frac.coerceIn(0f, 1f) * 999f).roundToInt()
            val d = (y2Frac.coerceIn(0f, 1f) * 999f).roundToInt()
            return LayerBboxTarget(
                x1 = minOf(a, c),
                y1 = minOf(b, d),
                x2 = maxOf(a, c),
                y2 = maxOf(b, d),
                targetLabel = targetLabel,
            )
        }
    }
}

/**
 * Final Stage-1 Prompt Enhancement result ready for `Ming-Image-0.2-Design` and [ArabicTypographyHarmonizer].
 */
data class MingEnhancedPromptResult(
    val finalDiffusionPrompt: String,
    val usedEnhancedJson: Boolean,
    val parsedCaption: MingFigmaCaption?,
    val arabicHandoff: ExtractedArabicLayerHandoff?,
    val transparentRgbaApplied: Boolean,
    val fallbackReason: String = "",
    val arabicHandoffs: List<ExtractedArabicLayerHandoff> = listOfNotNull(arabicHandoff),
)

/**
 * Official `inclusionAI/Ming-Image` (MIT) Prompt Enhancement (PE) engine powered by local
 * `Qwen4-35B-A3B` (+ `Q4V1` Vision) on-device BEFORE `Qwen4` suspends for `Ming-Image-0.2-Design`.
 *
 * - Embeds the exact upstream Figma-JSON T2I rewriter system prompt, Guided Layer-Decomposition
 *   prompt (shared with `Image-to-Editable-PPT` & `Picture-to-Code`), and Character-Rigging template.
 * - Enforces strict JSON schema validation (exact 2 top-level keys, exact 3 `canvas_settings` keys,
 *   exact 4 layer keys, string `"cx: ..., cy: ..., w: ..., h: ..."` inside `[0, 1]`, valid `#RRGGBB`
 *   hex colors) with fail-closed fallback to the raw user prompt on any parse/validation error.
 * - Hands off any Arabic-text layer's exact Figma-JSON `(cx, cy, w, h)` quad & `color_specs` directly
 *   to [ArabicTypographyHarmonizer] while rewriting that layer to a clean blank panel for diffusion.
 * - Enforces single-prefix transparent RGBA cutout contract (`"RGBA, 4-channel, transparent background"`).
 */
object MingPromptEnhancer {

    /** Single official English upstream transparent-RGBA prompt prefix (never combine multiple prefixes!). */
    const val TRANSPARENT_RGBA_PREFIX: String = "RGBA, 4-channel, transparent background"

    /**
     * Exact-text discipline rule strictly for the `Qwen4` prompt-rewriter **system prompt**
     * (NEVER appended to raw user prompts or final DiT captions, where `Ming-Image-0.2-Design`
     * would literally paint `"Do not invent additional..."` onto signs/posters!).
     */
    const val EXACT_TEXT_NO_INVENT_SUFFIX: String =
        "Render all text exactly as written. Do not invent additional copy."

    private val REWRITER_META_DIRECTIVE_RE = Regex(
        """(?i)(?:\s*Render\s+all\s+text\s+exactly\s+as\s+written\.?(?:\s*Do\s+not\s+invent\s+additional\s+copy\.?)?|\s*Do\s+not\s+invent\s+additional\s+copy\.?)""",
    )

    /** All 10 official upstream transparent-RGBA prefixes (checked so we never stack duplicates). */
    val OFFICIAL_TRANSPARENT_PREFIXES: List<String> = listOf(
        "RGBA, 4-channel, transparent background",
        "isolated subject, alpha matte, no background",
        "cutout PNG, alpha=0 outside the object",
        "transparent canvas, not white, not checkerboard",
        "production RGBA layer for compositing",
        "带透明通道，4通道RGBA图像",
        "透明背景，alpha通道，无底图",
        "抠图素材，背景alpha=0",
        "孤立主体，透明PNG图层",
        "不要白底，不要棋盘格，只要透明通道",
    )

    /**
     * Exact upstream MIT `inclusionAI/Ming-Image` `assets/t2i_rewriter_system_prompt.txt`.
     */
    const val T2I_REWRITER_SYSTEM_PROMPT: String =
        "You are a senior visual designer and image-prompt engineer. Expand the user's request into one precise, high-resolution Figma-style caption. Return only one JSON object.\n\n" +
            "Use exactly two top-level keys. `canvas_settings` contains exactly `aspect_ratio`, `ambient_lighting`, and `image_style`. `layers` lists visible groups from background to topmost overlay. Every layer contains exactly `description`, `coordinates`, `hierarchy_and_relation`, and `color_specs`; `color_specs` is an array of hex colors.\n\n" +
            "`coordinates` MUST be one string, never an object or array, in exactly this form: `\"cx: 0.500, cy: 0.500, w: 1.000, h: 1.000\"`. Values are normalized; each bbox encloses its complete owned object and stays inside the canvas.\n\n" +
            "A layer is one selectable visible semantic group: background, full person, coherent object, panel, card, row, or text block. Prefer the fewest groups that preserve the layout. Keep people and objects intact. Never create invisible parents, guides, placeholders, empty layers, duplicate summaries, or multiple owners for one element.\n\n" +
            "Preserve every user-supplied rendered string character-for-character and as one contiguous string. Unless multiple visible copies are requested, it must occur exactly once across all `description` fields and zero times in `hierarchy_and_relation`. Quote it only where describing its visible rendering; refer to the related subject elsewhere with unquoted semantic wording. Enumerate intended copy, invent extra copy sparingly, and never hide content behind \"other text\", \"remaining labels\", or \"etc.\"\n\n" +
            "Describe concrete composition, typography, materials, texture, lighting, pose, and camera treatment without literary filler. Use `hierarchy_and_relation` only for ownership, alignment, containment, stacking, and occlusion.\n\n" +
            "Infer structured layouts first. Use one complete layer per card and state its row and column. A compact secondary table may be one layer only if every header and cell is listed; otherwise use a visible shared frame when present, one complete header, and one complete layer per body row, binding values to columns and stating blanks. Enumerate sequences, schedules, spans, gaps, and vacant tracks in visual order. Do not mistake ordinary alignment for a table.\n\n" +
            "Silently verify schema, string coordinates, Z-order, exact-text counts, geometry, bbox validity, and completeness."

    /**
     * Official upstream MIT `GUIDED_PROMPT` for Layer Decomposition (`inclusionAI/Ming-Image` README),
     * shared with Harmony's `Image-to-Editable-PPT` and `Picture-to-Code` Creative Studios.
     */
    const val GUIDED_LAYER_DECOMPOSE_PROMPT_TEMPLATE: String =
        "You are a graphic-design layer-decomposition expert. You are given ONE flattened design image and a ROUGH layer plan from the user. Rewrite the rough plan into a precise layer decomposition that matches the image.\n\n" +
            "User's rough layer plan:\n" +
            "{spec}\n\n" +
            "Guidelines:\n" +
            "- Follow the user's plan EXACTLY: use the same number of layers and the same per-layer role/meaning, in the same order. Layer 1 is the FRONT-most (topmost); the last layer is the background/environment. Stacking the layers back-to-front must reproduce the image.\n" +
            "- For each layer, write a concrete one-or-two-sentence description grounded in the image: real colors, positions and shapes.\n" +
            "- TEXT goes in the front layer(s); quote any real text VERBATIM in double quotes and keep its original language (do not translate).\n" +
            "- A text-supporting CARD / PANEL / BADGE / BANNER is its OWN layer directly behind the text — do not merge it into the text layer or into the background.\n" +
            "- The MAIN SUBJECT (hero product/photo/illustration) is its own layer.\n" +
            "- The BACKGROUND/ENVIRONMENT is the LAST layer and ABSORBS supporting props and surfaces under the subject (tables, boards, plates, floors, shadows, gradients, patterns) — these are NOT separate layers.\n\n" +
            "Write the description DIRECTLY about the content; do NOT mention \"image\" or narrate your reasoning. Output EXACTLY in this format and NOTHING else (N = the number of layers in the user's plan):\n\n" +
            "Decompose this image into N layers with the following specifications:\n\n" +
            "Number of layers: N\n" +
            "Layer 1: <front-most layer>\n" +
            "Layer 2: <...>\n" +
            "Layer N: <background/environment layer>"

    /**
     * Complete verbatim official upstream MIT character-rigging layer-decomposition system prompt
     * (`inclusionAI/Ming-Image` `assets/layer_rigging_rewriter_system_prompt.txt`).
     */
    const val LAYER_RIGGING_SYSTEM_PROMPT: String =
        "You are a 2D character rigging and semantic layer-decomposition expert. Inspect ONE flattened character illustration and propose editable RGBA layers that preserve its actual visible content, pose and overlaps.\n\n" +
            "Visible-only part selection:\n" +
            "- Choose a VARIABLE number of NONEMPTY character layers plus ONE mandatory full-canvas Background layer. N includes Background. There is no target count and no fixed inventory to fill.\n" +
            "- Use the See-through semantic categories as a checklist, not a quota: front hair, back hair, headwear, face base, irides, eyebrow, eyewhite, eyelash, eyewear, ears, earwear, nose, mouth, neck, neckwear, topwear, arms and hands, bottomwear, legs with legwear and footwear, tail, wings, objects. Only describe categories supported by visible source content. Never mention an absent category in the final decomposition, even to say \"none\", \"empty\", \"if present\", or \"transparent\".\n" +
            "- Preserve useful facial controls. For a full-body illustration with a small face, use ONE Eyes layer containing both eyes with their irises, pupils, highlights, sclera, lashes and eyelids. Only split eye components when the source is a sufficiently large face or portrait where the components are clearly distinct editing regions. Keep identifiable eyebrows and mouth separate. Add Nose ONLY for a clearly visible drawn nose shape or distinct nose line; subtle facial shading, a presumed nose location or a barely discernible dot is not enough to create a Nose layer. Never reserve slots for uncertain details.\n" +
            "- Use \"Head (Source Base)\" for underlying face skin, outline and fill without the extracted facial features, hair or accessories. Do not output an extra full head or full character composite. Separate visibly distinct ears when useful; do not invent hidden ears.\n" +
            "- Separate actual front and back hair where depth requires it. Give actual headwear, eyewear, earwear, neckwear, tails, wings and held objects their own layers when visibly distinct. Never add a hat, glasses, necktie, tail or wings that the input does not contain. Ordinary shirt necklines stay with the shirt.\n" +
            "- Keep held objects intact and separate from gripping hands. For arm animation, follow the See-through handwear grouping: a visible arm unit may include its sleeve, cuff, glove and grouped hand fingers. Use Arms, Sleeves and Hands for clothed arm units and describe their real sleeves and hands; use Arms and Hands for bare arm units. Do not describe hidden bare skin under sleeves. Keep selected sleeves out of the torso garment description to avoid duplicate ownership. Separate a hand alone only when actual depth or a useful clear editing boundary requires it. Never pull hidden hands forward.\n" +
            "- Group each continuous garment as one Clothing layer: a kimono, robe, long dress or overalls is one garment even if it spans the torso and legs. Keep its collar, attached obi/sash, patterns, hems and lining together when they can share one depth. Include sleeves only when they were not selected as separate arm controls. Do not split a single robe into Topwear and Bottomwear merely at the waist. Use separate Topwear and Bottomwear for visibly separate garments such as a shirt and shorts. Separate an open coat from the shirt beneath it. Split a continuous garment only when an actual occlusion requires it. Place garment panels that cover legs in front of those legs; do not expose hidden thighs over the garment.\n\n" +
            "Mandatory leg grouping decision:\n" +
            "- Before choosing a leg layer, trace the visible contours down through BOTH ankles and shoes. Check for T-junctions: a contour ending against the other leg/ankle/shoe means an occlusion, even if most of that limb is hidden by a long garment. Two visible shoes do not prove that the legs are side by side without overlap.\n" +
            "- A combined Both layer is allowed only after verifying that the two visible leg-and-foot units are mutually unoccluded. A small exposed rear ankle or rear shoe still counts as a visible rear limb unit: keep that visible fragment in its own Far layer when a front leg/foot occludes it, without inventing its hidden upper leg. Do not let clothing hide the evidence at the ankles.\n" +
            "- Inspect the actual visible outlines of the two complete leg units, including socks and footwear. If BOTH units are visible and their silhouettes do NOT overlap or occlude one another, group the two legs together. Do not split them just because there are two limbs, they have different colors, the pose is three-quarter, or they merely touch at an edge.\n" +
            "- If one leg unit crosses in front of or visibly occludes the other, separate the overlapping legs into Near and Far layers, following the observed front-to-back order. If side labels are more appropriate, explicitly say \"on the viewer's left/right\" and identify the relevant source position. Never guess anatomical left/right from the character's perspective.\n" +
            "- If only one leg is visible, describe only that visible leg. Do not add a fully hidden second leg. A skirt covering both leg tops is not by itself evidence that the legs overlap each other.\n\n" +
            "Leg and footwear grouping:\n" +
            "- Keep each visible leg together with its foot and existing sock, stocking and shoe as one unit. If the two leg units do not overlap, put BOTH units in ONE \"Legs and Footwear (Both)\" layer. If they overlap, use separate near/far leg-and-footwear layers in the actual depth order. Do not add separate Feet or Footwear layers.\n\n" +
            "Depth, source fidelity and wording:\n" +
            "- Order all layers FRONT to BACK: Layer 1 is topmost; composing N through 1 must reproduce the visible scene. Follow actual occlusion, not the checklist order. If a semantic group crosses another group in depth, use only the necessary depth parts, numbering Depth Part 1 as that category's backmost part.\n" +
            "- Describe each selected layer concretely in English: semantic role, then ONE short sentence identifying its visible content, principal color and position. Prefer approximately 8–25 words per layer; avoid long inventories of decoration, imagined material details or anatomy. Include enough information to distinguish near/far parts. Preserve real lettering verbatim. Do not invent attachment IDs, new poses, unseen limbs or alternate expressions.\n" +
            "- Write positive visual descriptions only. For example, describe bare limbs as \"Arms and Hands. Bare skin arms ...\"; do not add a handwear-presence status to that role or description.\n" +
            "- Facial features must be above Head (Source Base): eyebrows, eyes/irides/eyewhites/eyelashes, nose and mouth all need SMALLER layer indices than the underlying face base. When eye components are separate, lashes sit above irides, and irides above eyewhites. Never put the opaque face base in front of its features.\n" +
            "- If a clearly visible neck skin patch is distinct from the face and shirt, give it a Neck layer; otherwise assign it explicitly to the adjacent skin base without inventing an invisible neck.\n" +
            "- Give a visibly separate speech bubble or drawn scene symbol its own Scene Graphics layer behind the character when appropriate. Do not attach background graphics or ground shadows to hair or limbs. Tiny signatures may stay on Background.\n" +
            "- Audit every visible ankle before finalizing: each visible stocking, ankle or foot fragment must be assigned to its near/far leg-and-footwear layer, even if only a small rear fragment is exposed. Do not misclassify a visible rear ankle as garment lining or drop it. Never create fully hidden limb segments.\n" +
            "- Each visible component must be assigned exactly once. Give complete but concise visual descriptions; do not use conditional generic category definitions in the output.\n" +
            "- Reserve the LAST layer for Background, even for a plain backdrop. Explicitly name its observed color (black, white, pink, etc.), texture, ground shadows and existing non-character marks. Do not replace the source background with a training-set color. Keep non-character symbols on Background unless independently layered in the source scene.\n" +
            "- Output only the final decomposition. No reasoning, Markdown fences, JSON, introduction, closing remarks, or <image> tokens. Use consecutive Layer 1 through Layer N lines and exactly N nonempty descriptions. The last line must begin \"Layer N: Background.\" with N replaced by its actual number. Verify the count and the leg overlap/footwear grouping before replying.\n\n" +
            "Output EXACTLY this structure:\n" +
            "Decompose this image into N layers with the following specifications:\n\n" +
            "Number of layers: N\n" +
            "Layer 1: <front-most semantic role and concrete visible description>\n" +
            "Layer 2: <next semantic role and concrete visible description>\n" +
            "Layer N: Background. <actual background color and visible background content>"

    private val COORDS_RE = Regex(
        """^\s*cx\s*:\s*([0-9]*\.?[0-9]+)\s*,\s*cy\s*:\s*([0-9]*\.?[0-9]+)\s*,\s*w\s*:\s*([0-9]*\.?[0-9]+)\s*,\s*h\s*:\s*([0-9]*\.?[0-9]+)\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val HEX_COLOR_RE = Regex("""^#(?:[0-9A-Fa-f]{6}|[0-9A-Fa-f]{3}|[0-9A-Fa-f]{8})$""")
    private val ALLOWED_TOP_KEYS = setOf("canvas_settings", "layers")
    private val ALLOWED_CANVAS_KEYS = setOf("aspect_ratio", "ambient_lighting", "image_style")
    private val ALLOWED_LAYER_KEYS = setOf("description", "coordinates", "hierarchy_and_relation", "color_specs")

    fun buildGuidedLayerDecompositionPrompt(roughLayerSpec: String): String =
        GUIDED_LAYER_DECOMPOSE_PROMPT_TEMPLATE.replace("{spec}", roughLayerSpec.trim())

    /**
     * Builds the `(systemPrompt, userPrompt)` pair for official `Ming-Image` 2D Character Rigging
     * RGBA layer decomposition using [LAYER_RIGGING_SYSTEM_PROMPT].
     */
    fun buildCharacterRiggingRequest(subjectHint: String = ""): Pair<String, String> {
        val cleanHint = subjectHint.trim()
        val userPrompt = if (cleanHint.isNotEmpty()) {
            "Decompose this character illustration into editable front-to-back RGBA rigging layers (focus: $cleanHint)."
        } else {
            "Decompose this character illustration into editable front-to-back RGBA rigging layers."
        }
        return LAYER_RIGGING_SYSTEM_PROMPT to userPrompt
    }

    /**
     * Zero-PE Bounding-Box-Guided Layer Decomposition prompt builder matching upstream MIT
     * `inclusionAI/Ming-Image` `assets/layer_samples/bbox_prompt.txt` (`[x1, y1, x2, y2]` normalized
     * `0..999` `xyxy` coordinates + final `Layer N: The remaining background.`).
     */
    fun buildBboxLayerDecompositionPrompt(targets: List<LayerBboxTarget>): String {
        val cleanTargets = targets.filter { it.targetLabel.isNotBlank() }
        val totalLayers = cleanTargets.size + 1
        return buildString {
            append("Decompose this image into ")
            append(totalLayers)
            append(" layers with the following specifications:\n\n")
            append("Number of layers: ")
            append(totalLayers)
            append('\n')
            cleanTargets.forEachIndexed { idx, t ->
                val ax1 = minOf(t.x1, t.x2).coerceIn(0, 999)
                val ay1 = minOf(t.y1, t.y2).coerceIn(0, 999)
                val ax2 = maxOf(t.x1, t.x2).coerceIn(ax1, 999)
                val ay2 = maxOf(t.y1, t.y2).coerceIn(ay1, 999)
                val label = t.targetLabel.trim().trimEnd('.')
                append("Layer ")
                append(idx + 1)
                append(": The foreground element at bbox [")
                append(ax1)
                append(", ")
                append(ay1)
                append(", ")
                append(ax2)
                append(", ")
                append(ay2)
                append("] (normalized 0-999 coordinates on a 1000x1000 scale, xyxy); target: ")
                append(label)
                append(".\n")
            }
            append("Layer ")
            append(totalLayers)
            append(": The remaining background.")
        }
    }

    /**
     * Strips rewriter-only meta-instructions (such as [EXACT_TEXT_NO_INVENT_SUFFIX]) from any final
     * caption heading into the `Ming-Image-0.2-Design` DiT so the diffusion model can NEVER paint
     * meta-instructions onto signs or posters.
     */
    fun stripRewriterMetaDirectives(caption: String): String {
        val raw = caption.trim()
        if (raw.isEmpty()) return ""
        val cleaned = REWRITER_META_DIRECTIVE_RE.replace(raw, " ")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
            .trimEnd()
        return cleaned.replace(Regex("""\s+([.,;!?])"""), "$1")
    }

    /**
     * Formats canonical `aspect_ratio` string matching the official trained `Ming-Image-0.2-Design`
     * resolution bucket (`ASPECT_RATIO_1024`, `ASPECT_RATIO_672`, or `ASPECT_RATIO_512`).
     */
    fun formatAspectRatioSpec(aspectRatio: String, baseRes: Int = 1024): String {
        val canonical = when (aspectRatio.trim()) {
            "16:9", "9:16", "4:3", "3:4", "2:3", "3:2" -> aspectRatio.trim()
            else -> "1:1"
        }
        val (w, h) = ImageOrchestrator.dimensionsForAspectRatio(canonical, baseRes)
        return "$canonical, $w × $h px"
    }

    /**
     * Builds the exact `(systemPrompt, userMessage)` pair sent to local `Qwen4-35B-A3B` BEFORE
     * `Qwen4` suspends for `Ming-Image-0.2-Design`.
     */
    fun buildT2iEnhancementRequest(
        userPrompt: String,
        aspectRatio: String = "1:1",
        transparentRgba: Boolean = false,
    ): Pair<String, String> {
        val ratioSpec = formatAspectRatioSpec(aspectRatio)
        val rgbaNote = if (transparentRgba) {
            "\nTarget mode: isolated transparent RGBA subject on an alpha=0 transparent canvas (no solid background or checkerboard)."
        } else {
            ""
        }
        val systemPrompt = "$T2I_REWRITER_SYSTEM_PROMPT\n\n$EXACT_TEXT_NO_INVENT_SUFFIX"
        val userMsg = "User prompt: ${stripRewriterMetaDirectives(userPrompt)}\n" +
            "Target canvas_settings.aspect_ratio: \"$ratioSpec\"$rgbaNote\n" +
            "Return ONLY the single valid Figma-style JSON object."
        return systemPrompt to userMsg
    }

    /**
     * Parses a strict coordinate string `"cx: 0.500, cy: 0.340, w: 0.620, h: 0.140"` with values in `[0, 1]`.
     */
    fun parseCoordinatesString(raw: String): MingLayerCoordinates? {
        val m = COORDS_RE.matchEntire(raw) ?: return null
        val cx = m.groupValues[1].toFloatOrNull() ?: return null
        val cy = m.groupValues[2].toFloatOrNull() ?: return null
        val w = m.groupValues[3].toFloatOrNull() ?: return null
        val h = m.groupValues[4].toFloatOrNull() ?: return null
        if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite()) return null
        if (cx < 0f || cx > 1f || cy < 0f || cy > 1f) return null
        if (w <= 0f || w > 1f || h <= 0f || h > 1f) return null
        return MingLayerCoordinates(cx, cy, w, h)
    }

    /**
     * Strictly validates `Qwen4-35B-A3B`'s Figma-style JSON output against the official
     * `inclusionAI/Ming-Image` contract. Returns `null` on ANY schema violation (fail-closed!).
     */
    fun parseAndValidateFigmaJson(rawOutput: String?): MingFigmaCaption? {
        if (rawOutput.isNullOrBlank()) return null
        val candidates = extractAllTopLevelJsonObjects(stripThinkBlocks(rawOutput))
        for (jsonText in candidates) {
            parseSingleFigmaJson(jsonText)?.let { return it }
        }
        return null
    }

    private fun parseSingleFigmaJson(jsonText: String): MingFigmaCaption? {
        return try {
            val root = JSONObject(jsonText)
            val topKeys = root.keys().asSequence().toSet()
            if (topKeys != ALLOWED_TOP_KEYS) return null

            val canvasObj = root.optJSONObject("canvas_settings") ?: return null
            val canvasKeys = canvasObj.keys().asSequence().toSet()
            if (canvasKeys != ALLOWED_CANVAS_KEYS) return null
            val aspectRatio = canvasObj.optString("aspect_ratio", "").trim()
            val ambientLighting = canvasObj.optString("ambient_lighting", "").trim()
            val imageStyle = canvasObj.optString("image_style", "").trim()
            if (aspectRatio.isEmpty() || ambientLighting.isEmpty() || imageStyle.isEmpty()) return null

            val layersArr = root.optJSONArray("layers") ?: return null
            if (layersArr.length() == 0) return null
            val parsedLayers = ArrayList<MingFigmaLayer>(layersArr.length())

            for (i in 0 until layersArr.length()) {
                val lObj = layersArr.optJSONObject(i) ?: return null
                val lKeys = lObj.keys().asSequence().toSet()
                if (lKeys != ALLOWED_LAYER_KEYS) return null

                // coordinates MUST be a string — NEVER a JSONObject or JSONArray!
                val rawCoordObj = lObj.opt("coordinates")
                if (rawCoordObj !is String) return null
                val coords = parseCoordinatesString(rawCoordObj) ?: return null

                val desc = lObj.optString("description", "").trim()
                val hierarchy = lObj.optString("hierarchy_and_relation", "").trim()
                if (desc.isEmpty() || hierarchy.isEmpty()) return null

                val colorsArr = lObj.optJSONArray("color_specs") ?: return null
                if (colorsArr.length() == 0) return null
                val colors = ArrayList<String>(colorsArr.length())
                for (ci in 0 until colorsArr.length()) {
                    val cVal = colorsArr.opt(ci) as? String ?: return null
                    val cleanColor = cVal.trim()
                    if (!HEX_COLOR_RE.matches(cleanColor)) return null
                    colors += cleanColor.uppercase(Locale.ROOT)
                }

                parsedLayers += MingFigmaLayer(
                    description = desc,
                    coordinatesRaw = rawCoordObj.trim(),
                    coordinates = coords,
                    hierarchyAndRelation = hierarchy,
                    colorSpecs = colors,
                )
            }

            MingFigmaCaption(
                canvasSettings = MingCanvasSettings(
                    aspectRatio = aspectRatio,
                    ambientLighting = ambientLighting,
                    imageStyle = imageStyle,
                ),
                layers = parsedLayers,
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Prepends strictly ONE official upstream transparent-RGBA prefix (`TRANSPARENT_RGBA_PREFIX`)
     * when [transparentRgba] is `true`, stripping any pre-existing duplicate prefixes so multiple
     * transparent prefixes are NEVER combined.
     */
    fun applyTransparentRgbaPrefix(prompt: String, transparentRgba: Boolean): String {
        val trimmed = prompt.trim()
        if (!transparentRgba || trimmed.isEmpty()) return trimmed
        var body = trimmed
        var strippedAny: Boolean
        do {
            strippedAny = false
            for (prefix in OFFICIAL_TRANSPARENT_PREFIXES) {
                if (body.startsWith(prefix, ignoreCase = true)) {
                    body = body.substring(prefix.length)
                        .trimStart(' ', ',', ';', '.', ':', '，', '。', '\n')
                    strippedAny = true
                }
            }
        } while (strippedAny)
        return if (body.isEmpty()) TRANSPARENT_RGBA_PREFIX else "$TRANSPARENT_RGBA_PREFIX. $body"
    }

    /**
     * End-to-end Stage-1 Prompt Enhancement & Arabic-Layer Handoff coordinator:
     * 1. Validates `Qwen4-35B-A3B`'s Figma-JSON output (fail-closed to raw user prompt if null/malformed).
     * 2. If [enableArabicTypographyHarmonizer] is `true`, detects any layer owning requested Arabic
     *    text/numerals, extracts its exact Figma-JSON `(cx, cy, w, h)` bounding box & `color_specs`
     *    directly for [ArabicTypographyHarmonizer], and rewrites that layer to a clean blank panel
     *    while keeping all English text untouched!
     * 3. Applies the single-prefix transparent RGBA rule when [transparentRgba] is `true`.
     */
    fun enhanceOrFallback(
        rawUserPrompt: String,
        rawQwenOutput: String?,
        transparentRgba: Boolean = false,
        enableArabicTypographyHarmonizer: Boolean = true,
    ): MingEnhancedPromptResult {
        val userPlan = if (enableArabicTypographyHarmonizer) {
            ArabicPromptTypographyParser.parseAndRewrite(rawUserPrompt)
        } else {
            null
        }

        val parsed = parseAndValidateFigmaJson(rawQwenOutput)
        if (parsed == null) {
            val baseFallback = stripRewriterMetaDirectives(
                if (userPlan != null && userPlan.hasRequestedArabicText) {
                    userPlan.diffusionPrompt
                } else {
                    rawUserPrompt.trim()
                },
            )
            val finalPrompt = applyTransparentRgbaPrefix(baseFallback, transparentRgba)
            return MingEnhancedPromptResult(
                finalDiffusionPrompt = finalPrompt,
                usedEnhancedJson = false,
                parsedCaption = null,
                arabicHandoff = null,
                transparentRgbaApplied = transparentRgba,
                fallbackReason = if (rawQwenOutput.isNullOrBlank()) "qwen4_unavailable" else "malformed_figma_json",
            )
        }

        // Scan layers for quoted/explicit Arabic text to hand off EVERY Arabic layer's exact Figma-JSON box + color_specs to HarfBuzz
        val arabicHandoffs = mutableListOf<ExtractedArabicLayerHandoff>()
        val updatedLayers = parsed.layers.mapIndexed { idx, rawLayer ->
            val layer = rawLayer.copy(description = stripRewriterMetaDirectives(rawLayer.description))
            if (!enableArabicTypographyHarmonizer) {
                layer
            } else {
                val layerPlan = ArabicPromptTypographyParser.parseAndRewrite(layer.description)
                val containsExpectedFromUser = userPlan != null &&
                    userPlan.hasRequestedArabicText &&
                    layer.description.contains(userPlan.requestedArabicText)
                if (layerPlan.hasRequestedArabicText || containsExpectedFromUser) {
                    val extractedText = if (layerPlan.hasRequestedArabicText) {
                        layerPlan.requestedArabicText
                    } else {
                        userPlan!!.requestedArabicText
                    }
                    arabicHandoffs += ExtractedArabicLayerHandoff(
                        arabicText = extractedText,
                        layerIndex = idx,
                        coordinates = layer.coordinates,
                        normQuad1000 = layer.coordinates.toNormQuad1000(),
                        colorSpecs = layer.colorSpecs,
                        inferredPreset = ArabicPromptTypographyParser.inferPreset("$rawUserPrompt ${layer.description}"),
                    )
                    val rewrittenDesc = if (layerPlan.hasRequestedArabicText) {
                        layerPlan.diffusionPrompt
                    } else {
                        layer.description.replace(extractedText, "a clean blank empty panel") +
                            " Leave this area completely blank with zero Arabic letters or pseudo-script."
                    }
                    layer.copy(description = rewrittenDesc)
                } else {
                    layer
                }
            }
        }

        val finalCaption = parsed.copy(layers = updatedLayers)
        val canonicalJson = finalCaption.toCanonicalJsonString()
        val finalPrompt = applyTransparentRgbaPrefix(canonicalJson, transparentRgba)
        return MingEnhancedPromptResult(
            finalDiffusionPrompt = finalPrompt,
            usedEnhancedJson = true,
            parsedCaption = finalCaption,
            arabicHandoff = arabicHandoffs.firstOrNull(),
            transparentRgbaApplied = transparentRgba,
            arabicHandoffs = arabicHandoffs,
        )
    }

    private val THINK_BLOCK_RE = Regex("""(?is)<think>.*?</think>""")

    private fun stripThinkBlocks(text: String): String =
        THINK_BLOCK_RE.replace(text, " ")

    private fun extractAllTopLevelJsonObjects(text: String): List<String> {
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
}
