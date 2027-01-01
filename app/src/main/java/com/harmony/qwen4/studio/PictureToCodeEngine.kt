// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Faithfully ported from inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — ling-ui-design).
package com.harmony.qwen4.studio

import com.harmony.qwen4.image.MingPromptEnhancer
import org.json.JSONObject
import java.util.Locale

enum class PictureToCodePath(val wire: String) {
    /** Path A: User supplies a screenshot, app UI, or whiteboard sketch -> live Qwen4 Vision -> code. */
    PICTURE_TO_CODE("picture_to_code"),

    /** Path B: User supplies a brief -> live FLUX.2 Image Studio mockup -> live Qwen4 Vision -> code. */
    VISUAL_FIRST_TEXT_TO_CODE("visual_first_text_to_code"),
}

enum class PreviewViewportPreset(val label: String, val widthPx: Int, val heightPx: Int) {
    MOBILE("Mobile 390px", 390, 844),
    TABLET("Tablet 768px", 768, 1024),
    DESKTOP("Desktop 1280px", 1280, 832),
}

/**
 * `ling-ui-design` Pre-Implementation Analysis checklist record completed before page code is emitted.
 */
data class PreImplementationAnalysis(
    val layoutRegions: List<String>,
    val headingCopy: String,
    val bodyCopy: String,
    val ctaLabel: String,
    val primaryColorHex: String = "#0F766E",
    val backgroundColorHex: String = "#F8FAFC",
    val textColorHex: String = "#0F172A",
    val isRtlArabic: Boolean = false,
    val assetRegions: List<MaterialRasterRegion> = emptyList(),
)

/**
 * Genuine model-authored web project code produced by live local Qwen4 Vision/Text inference.
 */
data class GeneratedWebCodePayload(
    val title: String,
    val indexHtml: String,
    val stylesCss: String = "",
    val appJs: String = "",
    val isRtlArabic: Boolean = false,
    val assetRegions: List<MaterialRasterRegion> = emptyList(),
)

data class VisualValidationFeedback(
    val cycleIndex: Int,
    val viewport: PreviewViewportPreset,
    val consoleErrors: List<String> = emptyList(),
    val brokenImageCount: Int = 0,
    val structuralMismatches: List<String> = emptyList(),
) {
    val isClean: Boolean
        get() = consoleErrors.isEmpty() && brokenImageCount == 0 && structuralMismatches.isEmpty()
}

data class VisualValidationLoopResult(
    val cyclesRun: Int,
    val passed: Boolean,
    val cappedAtMaxCycles: Boolean,
    val finalBundle: WebUiProjectBundle,
    val history: List<VisualValidationFeedback>,
)

data class PictureToCodeBuildResult(
    val ok: Boolean,
    val path: PictureToCodePath,
    val bundle: WebUiProjectBundle?,
    val zipBytes: ByteArray?,
    val assetGate: AssetGateDecision,
    val visualDirectionPrompt: String = "",
    val error: String = "",
)

/**
 * Faithful Kotlin port of `inclusionAI/ling-cookbook`'s **`ling-ui-design`** workflow:
 * - **Path A (Picture-to-Code):** real screenshot/sketch -> live `Qwen4` Vision Pre-Implementation
 *   Analysis + model-authored HTML5/CSS/JS -> Asset Gate + physical raster crops (`assets/<slot>.png`).
 * - **Path B (Visual-First Text-to-Code):** app/web brief -> live `FLUX.2` Image Studio mockup ->
 *   live `Qwen4` Vision analysis & model-authored HTML5/CSS/JS matching the generated mockup.
 * - **Zero Fake Boilerplate:** fails closed whenever live model output or valid raster pixels are absent.
 * - **Live Visual Self-Validation Loop:** capped strictly at `MAX_VALIDATION_CYCLES = 5` across
 *   Mobile (`390px`), Tablet (`768px`), and Desktop (`1280px`) viewports.
 */
object PictureToCodeEngine {

    const val MAX_VALIDATION_CYCLES: Int = 5
    const val MIN_REAL_CANVAS_SIDE_PX: Int = 16
    const val MAX_ASSET_REGIONS: Int = 32

    /**
     * Builds the `ling-ui-design` Pre-Implementation Analysis + code generation prompt for live
     * local `Q4V1` Vision + `Qwen4` (+ `Waraqa` OCR transcript when Arabic/English copy is detected).
     */
    fun buildPreImplementationAnalysisPrompt(
        userBrief: String,
        waraqaOcrText: String = "",
        imageWidth: Int = 0,
        imageHeight: Int = 0,
        viewport: PreviewViewportPreset = PreviewViewportPreset.MOBILE,
        isRtlArabic: Boolean = false,
    ): String {
        val ocrBlock = if (waraqaOcrText.isNotBlank()) {
            "\nVerified offline Waraqa OCR text from image:\n\"\"\"\n${waraqaOcrText.trim()}\n\"\"\"\n"
        } else {
            ""
        }
        val dimNote = if (imageWidth > 0 && imageHeight > 0) {
            "Image dimensions: ${imageWidth}x${imageHeight} pixels. Target viewport: ${viewport.label} (${viewport.widthPx}x${viewport.heightPx}).\n"
        } else {
            "Target viewport: ${viewport.label} (${viewport.widthPx}x${viewport.heightPx}).\n"
        }
        val dirNote = if (isRtlArabic) {
            "Preserve Arabic RTL direction (`dir=\"rtl\" lang=\"ar\"`) whenever the design or brief is Arabic.\n"
        } else {
            "Match the exact language and reading direction (`dir=\"rtl\"` for Arabic, `dir=\"ltr\"` for English) seen in the design.\n"
        }
        val briefLine = userBrief.trim().ifBlank { "Faithfully implement the attached UI design." }
        return "Run the ling-ui-design Pre-Implementation Analysis on the attached image and then author the complete matching web application.\n" +
            dimNote +
            dirNote +
            "1. Separate product UI from OS status bar, browser chrome, and device bezels.\n" +
            "2. Identify exact layout regions, column proportions, alignment edges, heading hierarchy, typography, and hex color palette from the image.\n" +
            "3. Classify any material raster region (`hero`, `card-photo`, `avatar`, `illustration`) with exact pixel bbox `[left,top,right,bottom]` inside the image bounds and `cover`/`contain` fit.\n" +
            "4. Never substitute a gradient, emoji, or the complete screenshot for a real raster asset.\n" +
            "5. Respond ONLY with a single JSON object using keys: " +
            "`title` (string), `is_rtl_arabic` (boolean), " +
            "`asset_regions` (array of `{\"slot_name\":string,\"description\":string,\"bbox\":[left,top,right,bottom],\"fit\":\"cover\"|\"contain\",\"is_full_bleed_background\":boolean}`), " +
            "`index_html` (complete HTML5 referencing `styles.css`, `app.js`, and any `assets/<slot>.png`), " +
            "`styles_css` (complete responsive CSS matching the attached visual), " +
            "`app_js` (real interactive JavaScript for the UI controls in the design).\n" +
            "User brief: $briefLine$ocrBlock"
    }

    /**
     * Path B Visual-First prompt builder using `MingPromptEnhancer`'s Figma-JSON visual direction
     * contract so live local Image Studio (`FLUX.2`) generates a clean UI mockup first.
     */
    fun buildVisualFirstMockupRequest(
        brief: String,
        viewport: PreviewViewportPreset = PreviewViewportPreset.DESKTOP,
    ): Pair<String, String> {
        val ratio = aspectRatioForViewport(viewport)
        val prompt = "High-resolution production web application UI mockup for: ${brief.trim()}. " +
            "Clean product interface only without browser frame or phone bezel, crisp layout grid, modern typography, high-contrast cards."
        return MingPromptEnhancer.buildT2iEnhancementRequest(prompt, aspectRatio = ratio, transparentRgba = false)
    }

    fun aspectRatioForViewport(viewport: PreviewViewportPreset): String = when (viewport) {
        PreviewViewportPreset.MOBILE -> "9:16"
        PreviewViewportPreset.TABLET -> "3:4"
        PreviewViewportPreset.DESKTOP -> "16:9"
    }

    /**
     * Parses genuine model-authored web project output from live Qwen4 inference.
     * Supports either a structured JSON payload (`index_html`, `styles_css`, `app_js`, `asset_regions`)
     * or markdown fenced code blocks (`html`, `css`, `js`/`javascript`).
     * Returns `null` if no genuine HTML document/markup was produced (fail-closed, zero boilerplate).
     */
    fun parseLiveModelWebOutput(
        rawModelOutput: String,
        canvasWidth: Int,
        canvasHeight: Int,
        fallbackTitle: String = "",
        preferRtlArabic: Boolean = false,
    ): GeneratedWebCodePayload? {
        val cleanedOutput = THINK_BLOCK_RE.replace(rawModelOutput, " ").trim()
        if (cleanedOutput.isEmpty()) return null

        // 1) Try structured JSON object (stripping <think> preamble, optional ```json ... ``` wrapper, or outer prose)
        val jsonObj = extractJsonObject(cleanedOutput)
        if (jsonObj != null) {
            val rawHtml = jsonObj.optString("index_html").ifBlank { jsonObj.optString("html") }.trim()
            if (isGenuineHtmlMarkup(rawHtml)) {
                val css = jsonObj.optString("styles_css").ifBlank { jsonObj.optString("css") }.trim()
                val js = jsonObj.optString("app_js").ifBlank { jsonObj.optString("js") }.trim()
                val title = jsonObj.optString("title").trim()
                    .ifBlank { extractHtmlTitle(rawHtml) }
                    .ifBlank { fallbackTitle.trim() }
                    .ifBlank { "Web App" }
                val rtl = jsonObj.optBoolean(
                    "is_rtl_arabic",
                    preferRtlArabic ||
                        rawHtml.contains("dir=\"rtl\"", ignoreCase = true) ||
                        NativePptxCompiler.containsArabicScript(rawHtml),
                )
                val regions = parseAssetRegions(jsonObj, canvasWidth, canvasHeight)
                return GeneratedWebCodePayload(
                    title = title,
                    indexHtml = ensureLinkedAssets(rawHtml, css, js, rtl),
                    stylesCss = css,
                    appJs = js,
                    isRtlArabic = rtl,
                    assetRegions = regions,
                )
            }
        }

        // 2) Fallback: extract markdown fenced ```html / ```css / ```js blocks from live Qwen4 output
        val htmlFence = extractFencedBlock(cleanedOutput, listOf("html", "htm"))
            ?: if (isGenuineHtmlMarkup(cleanedOutput) && (cleanedOutput.contains("<!doctype", ignoreCase = true) || cleanedOutput.contains("<html", ignoreCase = true))) {
                cleanedOutput
            } else {
                null
            }
        if (htmlFence == null || !isGenuineHtmlMarkup(htmlFence)) return null

        val cssFence = extractFencedBlock(cleanedOutput, listOf("css")).orEmpty()
        val jsFence = extractFencedBlock(cleanedOutput, listOf("js", "javascript")).orEmpty()
        val regionsFromJsonFence = extractFencedBlock(cleanedOutput, listOf("json"))
            ?.let(::extractJsonObject)
            ?.let { parseAssetRegions(it, canvasWidth, canvasHeight) }
            .orEmpty()
        val rtl = preferRtlArabic ||
            htmlFence.contains("dir=\"rtl\"", ignoreCase = true) ||
            NativePptxCompiler.containsArabicScript(htmlFence)
        val title = extractHtmlTitle(htmlFence).ifBlank { fallbackTitle.trim() }.ifBlank { "Web App" }
        return GeneratedWebCodePayload(
            title = title,
            indexHtml = ensureLinkedAssets(htmlFence, cssFence, jsFence, rtl),
            stylesCss = cssFence,
            appJs = jsFence,
            isRtlArabic = rtl,
            assetRegions = regionsFromJsonFence,
        )
    }

    /**
     * Enforces real canvas pixel validation, the `ling-ui-design` Asset Gate, physical raster
     * asset cropping (`assets/<slot>.png`), and strict live-model-code requirements before packaging
     * a responsive HTML5 + CSS + JS bundle and `.zip` archive.
     *
     * Strictly fails closed whenever live model output or valid raster pixels are absent
     * (zero static HTML/CSS/JS boilerplate templates and zero dummy pixel arrays).
     */
    fun compileWebProject(
        path: PictureToCodePath,
        analysis: PreImplementationAnalysis,
        sourcePixels: IntArray,
        canvasWidth: Int,
        canvasHeight: Int,
        generatedCode: GeneratedWebCodePayload? = null,
        visualDirectionPrompt: String = "",
    ): PictureToCodeBuildResult {
        val expectedPixels = if (canvasWidth > 0 && canvasHeight > 0) {
            canvasWidth.toLong() * canvasHeight.toLong()
        } else {
            -1L
        }
        if (canvasWidth < MIN_REAL_CANVAS_SIDE_PX ||
            canvasHeight < MIN_REAL_CANVAS_SIDE_PX ||
            expectedPixels <= 0L ||
            sourcePixels.size.toLong() < expectedPixels
        ) {
            return PictureToCodeBuildResult(
                ok = false,
                path = path,
                bundle = null,
                zipBytes = null,
                assetGate = AssetGateDecision(
                    passed = false,
                    blockingReasons = listOf("Valid source image pixels (>= ${MIN_REAL_CANVAS_SIDE_PX}x${MIN_REAL_CANVAS_SIDE_PX}) are required"),
                    resolvedAssets = emptyList(),
                ),
                visualDirectionPrompt = visualDirectionPrompt,
                error = "Valid source image pixels (>= ${MIN_REAL_CANVAS_SIDE_PX}x${MIN_REAL_CANVAS_SIDE_PX}) are required.",
            )
        }

        val combinedRegions = if (analysis.assetRegions.isNotEmpty()) {
            analysis.assetRegions
        } else {
            generatedCode?.assetRegions.orEmpty()
        }
        val gate = UiAssetCropper.evaluateAssetGateAndCrop(
            sourcePixels = sourcePixels,
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            regions = combinedRegions,
        )
        if (!gate.passed) {
            return PictureToCodeBuildResult(
                ok = false,
                path = path,
                bundle = null,
                zipBytes = null,
                assetGate = gate,
                visualDirectionPrompt = visualDirectionPrompt,
                error = gate.blockingReasons.joinToString("; "),
            )
        }

        if (generatedCode == null || !isGenuineHtmlMarkup(generatedCode.indexHtml)) {
            return PictureToCodeBuildResult(
                ok = false,
                path = path,
                bundle = null,
                zipBytes = null,
                assetGate = gate,
                visualDirectionPrompt = visualDirectionPrompt,
                error = "Live Qwen4 model output is required to compile web code.",
            )
        }

        val isRtl = generatedCode.isRtlArabic ||
            analysis.isRtlArabic ||
            NativePptxCompiler.containsArabicScript(generatedCode.indexHtml) ||
            NativePptxCompiler.containsArabicScript(analysis.headingCopy)
        val title = generatedCode.title.trim()
            .ifBlank { analysis.headingCopy.trim() }
            .ifBlank { extractHtmlTitle(generatedCode.indexHtml) }
            .ifBlank { if (isRtl) "تطبيق ويب" else "Web App" }

        val assetMap = linkedMapOf<String, ByteArray>()
        for (asset in gate.resolvedAssets) {
            assetMap[asset.assetRelPath] = asset.pngBytes
        }

        val finalHtml = ensureLinkedAssets(
            rawHtml = generatedCode.indexHtml.trim(),
            css = generatedCode.stylesCss,
            js = generatedCode.appJs,
            isRtl = isRtl,
        )

        val bundle = WebUiProjectBundle(
            title = title,
            isRtlArabic = isRtl,
            indexHtml = finalHtml,
            stylesCss = generatedCode.stylesCss,
            appJs = generatedCode.appJs,
            assets = assetMap,
        )
        val zipBytes = WebProjectZipExporter.exportToZipBytes(bundle)
        return PictureToCodeBuildResult(
            ok = true,
            path = path,
            bundle = bundle,
            zipBytes = zipBytes,
            assetGate = gate,
            visualDirectionPrompt = visualDirectionPrompt,
        )
    }

    /**
     * Static structural inspection used as the first pass inside [runVisualValidationLoop] to catch
     * broken `assets/<slot>.png` references or malformed HTML structure before presenting output.
     */
    fun inspectBundleStructure(
        cycleIndex: Int,
        bundle: WebUiProjectBundle,
        viewport: PreviewViewportPreset,
    ): VisualValidationFeedback {
        val mismatches = mutableListOf<String>()
        if (!isGenuineHtmlMarkup(bundle.indexHtml)) {
            mismatches += "Missing valid HTML markup"
        }
        val referencedAssets = ASSET_SRC_RE.findAll(bundle.indexHtml)
            .map { it.groupValues[1] }
            .toSet()
        val missingAssets = referencedAssets.filter { it !in bundle.assets }
        if (missingAssets.isNotEmpty()) {
            mismatches += "Missing cropped assets: ${missingAssets.joinToString(", ")}"
        }
        if (bundle.isRtlArabic && !bundle.indexHtml.contains("dir=\"rtl\"", ignoreCase = true)) {
            mismatches += "Missing dir=\"rtl\" on Arabic RTL document"
        }
        return VisualValidationFeedback(
            cycleIndex = cycleIndex,
            viewport = viewport,
            brokenImageCount = missingAssets.size,
            structuralMismatches = mismatches,
        )
    }

    /**
     * Builds a concise repair prompt for live Qwen4 when [runVisualValidationLoop] detects issues.
     */
    fun buildVisualFixPrompt(
        bundle: WebUiProjectBundle,
        feedback: VisualValidationFeedback,
    ): String {
        val issues = buildList {
            if (feedback.consoleErrors.isNotEmpty()) add("JS console errors: ${feedback.consoleErrors.joinToString("; ")}")
            if (feedback.brokenImageCount > 0) add("Broken asset references (${feedback.brokenImageCount})")
            if (feedback.structuralMismatches.isNotEmpty()) add("Structural mismatches: ${feedback.structuralMismatches.joinToString("; ")}")
        }.joinToString("\n- ", prefix = "- ")
        val availableAssets = if (bundle.assets.isEmpty()) "none" else bundle.assets.keys.joinToString(", ")
        return "Fix the following issues in this web UI for viewport ${feedback.viewport.label} and return ONLY the updated JSON object with keys `title`, `is_rtl_arabic`, `index_html`, `styles_css`, `app_js`:\n" +
            "$issues\n" +
            "Available cropped asset paths: $availableAssets\n\n" +
            "Current index.html:\n${bundle.indexHtml.take(6000)}\n\n" +
            "Current styles.css:\n${bundle.stylesCss.take(3000)}\n\n" +
            "Current app.js:\n${bundle.appJs.take(2000)}"
    }

    /**
     * Pure-JVM testable live visual self-validation loop (`ling-ui-design` `visual-validation.md`):
     * runs up to [maxCycles] (strictly clamped to `1..MAX_VALIDATION_CYCLES` = `5`), stopping early
     * as soon as the rendered viewport has zero console errors, zero broken images, and zero
     * structural mismatches.
     */
    suspend fun runVisualValidationLoop(
        initialBundle: WebUiProjectBundle,
        maxCycles: Int = MAX_VALIDATION_CYCLES,
        viewport: PreviewViewportPreset = PreviewViewportPreset.MOBILE,
        inspectBundle: suspend (cycle: Int, bundle: WebUiProjectBundle, vp: PreviewViewportPreset) -> VisualValidationFeedback,
        applyFix: suspend (bundle: WebUiProjectBundle, feedback: VisualValidationFeedback) -> WebUiProjectBundle,
    ): VisualValidationLoopResult {
        val safeMax = maxCycles.coerceIn(1, MAX_VALIDATION_CYCLES)
        var current = initialBundle
        val history = mutableListOf<VisualValidationFeedback>()

        for (cycle in 1..safeMax) {
            val feedback = inspectBundle(cycle, current, viewport)
            history += feedback
            if (feedback.isClean) {
                return VisualValidationLoopResult(
                    cyclesRun = cycle,
                    passed = true,
                    cappedAtMaxCycles = false,
                    finalBundle = current,
                    history = history,
                )
            }
            if (cycle < safeMax) {
                current = applyFix(current, feedback)
            }
        }
        return VisualValidationLoopResult(
            cyclesRun = safeMax,
            passed = false,
            cappedAtMaxCycles = true,
            finalBundle = current,
            history = history,
        )
    }

    private fun isGenuineHtmlMarkup(raw: String): Boolean {
        val s = raw.trim()
        if (s.length < 12) return false
        return HTML_STRUCTURAL_TAG_RE.containsMatchIn(s)
    }

    private fun extractJsonObject(raw: String): JSONObject? {
        val cleaned = THINK_BLOCK_RE.replace(raw, " ")
        val fenced = extractFencedBlock(cleaned, listOf("json"))
        val candidates = listOfNotNull(fenced, cleaned)
        var firstValid: JSONObject? = null
        for (cand in candidates) {
            for (slice in extractBalancedJsonObjects(cand)) {
                val parsed = runCatching { JSONObject(slice) }.getOrNull() ?: continue
                if (parsed.has("index_html") || parsed.has("html")) {
                    return parsed
                }
                if (firstValid == null) {
                    firstValid = parsed
                }
            }
        }
        return firstValid
    }

    private fun extractBalancedJsonObjects(text: String): List<String> {
        val results = mutableListOf<String>()
        var i = 0
        val n = text.length
        while (i < n) {
            if (text[i] != '{') {
                i++
                continue
            }
            val start = i
            var depth = 0
            var inString = false
            var escaped = false
            var end = -1
            var j = start
            while (j < n) {
                val c = text[j]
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
                                end = j
                                break
                            }
                        }
                    }
                }
                j++
            }
            if (end > start) {
                results += text.substring(start, end + 1)
                i = end + 1
            } else {
                i = start + 1
            }
        }
        return results
    }

    private fun extractFencedBlock(raw: String, languages: List<String>): String? {
        val langAlt = languages.joinToString("|")
        val regex = Regex("""```(?:$langAlt)\s*\r?\n([\s\S]*?)```""", RegexOption.IGNORE_CASE)
        return regex.find(raw)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractHtmlTitle(html: String): String =
        HTML_TITLE_RE.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()

    private fun parseAssetRegions(
        root: JSONObject,
        canvasWidth: Int,
        canvasHeight: Int,
    ): List<MaterialRasterRegion> {
        val arr = root.optJSONArray("asset_regions") ?: return emptyList()
        if (canvasWidth < MIN_REAL_CANVAS_SIDE_PX || canvasHeight < MIN_REAL_CANVAS_SIDE_PX) return emptyList()
        val out = mutableListOf<MaterialRasterRegion>()
        val limit = minOf(arr.length(), MAX_ASSET_REGIONS)
        for (i in 0 until limit) {
            val obj = arr.optJSONObject(i) ?: continue
            val slot = obj.optString("slot_name", obj.optString("slot", "")).trim()
            if (slot.isBlank()) continue
            val bboxArr = obj.optJSONArray("bbox") ?: continue
            if (bboxArr.length() < 4) continue
            val l = bboxArr.optInt(0, -1).coerceIn(0, canvasWidth - 1)
            val t = bboxArr.optInt(1, -1).coerceIn(0, canvasHeight - 1)
            val r = bboxArr.optInt(2, -1).coerceIn(0, canvasWidth)
            val b = bboxArr.optInt(3, -1).coerceIn(0, canvasHeight)
            if (r - l < 8 || b - t < 8) continue
            val fitStr = obj.optString("fit", "cover").trim().lowercase(Locale.ROOT)
            val fit = if (fitStr == "contain") AssetObjectFit.CONTAIN else AssetObjectFit.COVER
            val isBg = obj.optBoolean("is_full_bleed_background", false)
            // Skip accidental full-screenshot bbox claims on non-background slots
            val wFrac = (r - l).toDouble() / canvasWidth.toDouble()
            val hFrac = (b - t).toDouble() / canvasHeight.toDouble()
            if (!isBg && wFrac >= 0.92 && hFrac >= 0.92) continue
            out += MaterialRasterRegion(
                slotName = slot,
                description = obj.optString("description", slot),
                bbox = PixelRect(l, t, r, b),
                isFullBleedBackground = isBg,
                isEssential = false,
                preferredFit = fit,
                outcome = AssetGateOutcome.ACCEPTED,
            )
            if (out.size >= MAX_ASSET_REGIONS) break
        }
        return out
    }

    private fun ensureLinkedAssets(
        rawHtml: String,
        css: String,
        js: String,
        isRtl: Boolean,
    ): String {
        var html = rawHtml
        if (!html.contains("<html", ignoreCase = true)) {
            val dirAttr = if (isRtl) " dir=\"rtl\" lang=\"ar\"" else " dir=\"ltr\" lang=\"en\""
            html = "<!DOCTYPE html>\n<html$dirAttr>\n<head>\n<meta charset=\"UTF-8\" />\n" +
                "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\" />\n</head>\n<body>\n$html\n</body>\n</html>"
        } else if (isRtl) {
            HTML_OPEN_TAG_RE.find(html)?.let { m ->
                val tag = m.value
                val dirMatch = HTML_DIR_ATTR_RE.find(tag)
                val withDir = if (dirMatch != null) {
                    val existingVal = dirMatch.groupValues[1]
                        .ifEmpty { dirMatch.groupValues[2] }
                        .ifEmpty { dirMatch.groupValues[3] }
                    if (existingVal.equals("rtl", ignoreCase = true)) {
                        tag
                    } else {
                        tag.replaceRange(dirMatch.range, "dir=\"rtl\"")
                    }
                } else {
                    "${tag.dropLast(1)} dir=\"rtl\">"
                }
                val withLang = if (!HTML_LANG_ATTR_RE.containsMatchIn(withDir)) {
                    "${withDir.dropLast(1)} lang=\"ar\">"
                } else {
                    withDir
                }
                if (withLang != tag) {
                    html = html.replaceRange(m.range, withLang)
                }
            }
        }
        if (css.isNotBlank() && !html.contains("styles.css", ignoreCase = true)) {
            val linkTag = "<link rel=\"stylesheet\" href=\"styles.css\" />"
            val headClose = HEAD_CLOSE_RE.find(html)
            html = if (headClose != null) {
                html.replaceRange(headClose.range, "$linkTag\n</head>")
            } else {
                "$linkTag\n$html"
            }
        }
        if (js.isNotBlank() && !html.contains("app.js", ignoreCase = true)) {
            val scriptTag = "<script src=\"app.js\"></script>"
            val bodyClose = BODY_CLOSE_RE.find(html)
            html = if (bodyClose != null) {
                html.replaceRange(bodyClose.range, "$scriptTag\n</body>")
            } else {
                "$html\n$scriptTag"
            }
        }
        return html
    }

    private val THINK_BLOCK_RE = Regex("""(?is)<think>.*?</think>""")
    private val HTML_STRUCTURAL_TAG_RE = Regex(
        """<(?:!doctype\s+html|html|head|body|main|section|header|nav|article|div|form|table|canvas|svg|h1|p|button)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val HTML_TITLE_RE = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
    private val HTML_OPEN_TAG_RE = Regex("""<html\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_DIR_ATTR_RE = Regex("""\bdir\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val HTML_LANG_ATTR_RE = Regex("""\blang\s*=""", RegexOption.IGNORE_CASE)
    private val HEAD_CLOSE_RE = Regex("""</head>""", RegexOption.IGNORE_CASE)
    private val BODY_CLOSE_RE = Regex("""</body>""", RegexOption.IGNORE_CASE)
    private val ASSET_SRC_RE = Regex("""(?:\./)?(assets/[a-zA-Z0-9._-]+\.png)""")
}
