// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Faithfully ported from inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — ling-ui-design).
package com.harmony.qwen4.studio

import com.harmony.qwen4.image.MingPromptEnhancer

enum class PictureToCodePath(val wire: String) {
    /** Path A: User supplies a screenshot, app UI, or whiteboard sketch. */
    PICTURE_TO_CODE("picture_to_code"),

    /** Path B: User supplies a brief -> visual direction mockup via Ming-Image-0.2-Design -> live code. */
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
 * - **Path A (Picture-to-Code):** screenshot/sketch -> chrome strip -> Pre-Implementation Analysis ->
 *   Asset Gate + physical raster crops (`assets/<slot>.png`) -> responsive HTML5 + CSS + JS (EN LTR & Arabic RTL `dir="rtl"`).
 * - **Path B (Visual-First Text-to-Code):** app/web brief -> `MingPromptEnhancer` visual direction
 *   mockup via `#1 Ming-Image-0.2-Design` -> identical Asset Gate + crop + responsive HTML/CSS/JS compiler.
 * - **Live Visual Self-Validation Loop:** capped strictly at `MAX_VALIDATION_CYCLES = 5` across
 *   Mobile (`390px`), Tablet (`768px`), and Desktop (`1280px`) viewports.
 */
object PictureToCodeEngine {

    const val MAX_VALIDATION_CYCLES: Int = 5

    /**
     * Builds the `ling-ui-design` Pre-Implementation Analysis prompt for local `Q4V1` Vision + `Qwen4`
     * (+ `Waraqa` OCR transcript when Arabic/English copy is detected).
     */
    fun buildPreImplementationAnalysisPrompt(
        userBrief: String,
        waraqaOcrText: String = "",
    ): String {
        val ocrBlock = if (waraqaOcrText.isNotBlank()) {
            "\nVerified offline Waraqa OCR text from screenshot:\n\"\"\"\n${waraqaOcrText.trim()}\n\"\"\"\n"
        } else {
            ""
        }
        return "Run the ling-ui-design Pre-Implementation Analysis before writing code.\n" +
            "1. Separate product UI from OS status bar, browser chrome, and device bezels.\n" +
            "2. Identify layout regions, column proportions, alignment edges, heading hierarchy, and hex color palette.\n" +
            "3. Classify every material raster region (`hero`, `card-photo`, `avatar`, `illustration`) with exact bbox `[left,top,right,bottom]` and `cover`/`contain` fit.\n" +
            "4. Never substitute a gradient, emoji, or the complete screenshot for a real raster asset.\n" +
            "User brief: ${userBrief.trim()}$ocrBlock"
    }

    /**
     * Path B Visual-First prompt builder using `MingPromptEnhancer`'s official Figma-JSON contract
     * so `#1 Ming-Image-0.2-Design` produces a clean, high-resolution UI direction mockup first.
     */
    fun buildVisualFirstMockupRequest(
        brief: String,
        viewport: PreviewViewportPreset = PreviewViewportPreset.DESKTOP,
    ): Pair<String, String> {
        val ratio = when (viewport) {
            PreviewViewportPreset.MOBILE -> "9:16"
            PreviewViewportPreset.TABLET -> "3:4"
            PreviewViewportPreset.DESKTOP -> "16:9"
        }
        val prompt = "High-resolution production web application UI mockup for: ${brief.trim()}. " +
            "Clean product interface only without browser frame or phone bezel, crisp layout grid, modern typography, high-contrast cards."
        return MingPromptEnhancer.buildT2iEnhancementRequest(prompt, aspectRatio = ratio, transparentRgba = false)
    }

    /**
     * Enforces the `ling-ui-design` Asset Gate, crops real raster assets into `assets/<slot>.png`, and
     * compiles a clean, responsive, self-contained HTML5 + CSS + JS bundle supporting both EN LTR
     * and Arabic RTL (`dir="rtl" lang="ar"`).
     */
    fun compileWebProject(
        path: PictureToCodePath,
        analysis: PreImplementationAnalysis,
        sourcePixels: IntArray,
        canvasWidth: Int,
        canvasHeight: Int,
        visualDirectionPrompt: String = "",
    ): PictureToCodeBuildResult {
        val gate = UiAssetCropper.evaluateAssetGateAndCrop(
            sourcePixels = sourcePixels,
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            regions = analysis.assetRegions,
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

        val isRtl = analysis.isRtlArabic ||
            NativePptxCompiler.containsArabicScript(analysis.headingCopy) ||
            NativePptxCompiler.containsArabicScript(analysis.bodyCopy)
        val dirAttr = if (isRtl) "rtl" else "ltr"
        val langAttr = if (isRtl) "ar" else "en"
        val primary = "#${SlideSceneDom.normalizeHex(analysis.primaryColorHex, "0F766E")}"
        val bg = "#${SlideSceneDom.normalizeHex(analysis.backgroundColorHex, "F8FAFC")}"
        val fg = "#${SlideSceneDom.normalizeHex(analysis.textColorHex, "0F172A")}"
        val title = analysis.headingCopy.ifBlank { if (isRtl) "تطبيق ويب تفاعلي" else "Interactive Web UI" }
        val subtitle = analysis.bodyCopy.ifBlank {
            if (isRtl) "واجهة متجاوبة مُولَّدة محلياً بالكامل مع أصول رسومية حقيقية." else "Responsive web interface built 100% locally with real cropped visual assets."
        }
        val cta = analysis.ctaLabel.ifBlank { if (isRtl) "ابدأ الآن" else "Get Started" }

        val assetMap = linkedMapOf<String, ByteArray>()
        val assetFiguresHtml = StringBuilder()
        for (asset in gate.resolvedAssets) {
            assetMap[asset.assetRelPath] = asset.pngBytes
            assetFiguresHtml.append(
                """
                <figure class="asset-card" data-slot="${escHtml(asset.slotName)}">
                  <img src="${escHtml(asset.assetRelPath)}" alt="${escHtml(asset.slotName)}" style="object-fit:${asset.fit.cssValue};aspect-ratio:${asset.width}/${asset.height};" loading="eager" />
                </figure>
                """.trimIndent(),
            ).append('\n')
        }

        val sectionChipsHtml = analysis.layoutRegions
            .ifEmpty { listOf(if (isRtl) "نظرة عامة" else "Overview", if (isRtl) "المزايا" else "Highlights") }
            .joinToString("\n") { region ->
                """<article class="region-card"><h3>${escHtml(region)}</h3><p>${escHtml(subtitle)}</p></article>"""
            }

        val indexHtml = """
            <!DOCTYPE html>
            <html lang="$langAttr" dir="$dirAttr">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>${escHtml(title)}</title>
              <link rel="stylesheet" href="styles.css" />
            </head>
            <body>
              <header class="top-nav">
                <div class="brand">${escHtml(title)}</div>
                <button class="cta-btn" id="primaryActionBtn" type="button">${escHtml(cta)}</button>
              </header>
              <main class="page-shell">
                <section class="hero">
                  <div class="hero-copy">
                    <h1>${escHtml(title)}</h1>
                    <p>${escHtml(subtitle)}</p>
                    <div class="hero-actions">
                      <button class="cta-btn" id="heroActionBtn" type="button">${escHtml(cta)}</button>
                      <span class="status-pill" id="actionStatus" aria-live="polite"></span>
                    </div>
                  </div>
                  ${if (assetFiguresHtml.isNotEmpty()) "<div class=\"asset-grid\">\n$assetFiguresHtml</div>" else ""}
                </section>
                <section class="regions-grid">
                  $sectionChipsHtml
                </section>
              </main>
              <script src="app.js"></script>
            </body>
            </html>
        """.trimIndent()

        val stylesCss = """
            :root {
              --primary: $primary;
              --bg: $bg;
              --fg: $fg;
              --surface: #ffffff;
              --border: rgba(15, 23, 42, 0.12);
            }
            * { box-sizing: border-box; }
            body {
              margin: 0;
              font-family: system-ui, -apple-system, "Segoe UI", Tahoma, Arial, sans-serif;
              background: var(--bg);
              color: var(--fg);
              line-height: 1.55;
            }
            .top-nav {
              display: flex;
              align-items: center;
              justify-content: space-between;
              padding: 16px 24px;
              border-bottom: 1px solid var(--border);
              background: var(--surface);
            }
            .brand { font-weight: 700; font-size: 1.05rem; }
            .page-shell { max-width: 1120px; margin: 0 auto; padding: 24px; display: grid; gap: 24px; }
            .hero {
              display: grid;
              grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
              gap: 24px;
              align-items: center;
              background: var(--surface);
              border: 1px solid var(--border);
              border-radius: 20px;
              padding: 24px;
            }
            .hero-copy h1 { margin: 0 0 12px; font-size: clamp(1.6rem, 3.2vw, 2.5rem); line-height: 1.2; }
            .hero-copy p { margin: 0 0 18px; opacity: 0.82; }
            .hero-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; }
            .cta-btn {
              border: 0;
              border-radius: 999px;
              background: var(--primary);
              color: #ffffff;
              padding: 10px 20px;
              font-weight: 600;
              cursor: pointer;
            }
            .asset-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 12px; }
            .asset-card { margin: 0; border-radius: 14px; overflow: hidden; border: 1px solid var(--border); }
            .asset-card img { display: block; width: 100%; height: auto; }
            .regions-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 16px; }
            .region-card {
              background: var(--surface);
              border: 1px solid var(--border);
              border-radius: 16px;
              padding: 18px;
            }
            .region-card h3 { margin: 0 0 8px; font-size: 1.05rem; }
            .region-card p { margin: 0; font-size: 0.92rem; opacity: 0.8; }
            .status-pill { font-size: 0.85rem; color: var(--primary); font-weight: 600; }
        """.trimIndent()

        val readyMsg = if (isRtl) "جاهز للتفاعل" else "Interactive ready"
        val appJs = """
            (function () {
              const statusEl = document.getElementById("actionStatus");
              const trigger = () => {
                if (statusEl) statusEl.textContent = "$readyMsg";
              };
              const b1 = document.getElementById("primaryActionBtn");
              const b2 = document.getElementById("heroActionBtn");
              if (b1) b1.addEventListener("click", trigger);
              if (b2) b2.addEventListener("click", trigger);
            })();
        """.trimIndent()

        val bundle = WebUiProjectBundle(
            title = title,
            isRtlArabic = isRtl,
            indexHtml = indexHtml,
            stylesCss = stylesCss,
            appJs = appJs,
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

    private fun escHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
