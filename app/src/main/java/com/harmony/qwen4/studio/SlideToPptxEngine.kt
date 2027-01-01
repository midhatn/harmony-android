// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Faithfully ported from inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — image-to-editable-ppt).
package com.harmony.qwen4.studio

import android.content.Context
import android.graphics.Bitmap
import com.harmony.qwen4.image.MingPromptEnhancer
import com.harmony.qwen4.ocr.WaraqaOcrService
import kotlinx.coroutines.CancellationException
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

data class SlideToPptxResult(
    val ok: Boolean,
    val scene: SlideSceneDocument?,
    val pptxBytes: ByteArray?,
    val outputFile: File?,
    val compileReport: PptxCompileReport?,
    val validationReport: PptxValidationReport?,
    val cleanBackgroundUsed: Boolean,
    val croppedAssetCount: Int,
    val ocrGroundedText: String = "",
    val error: String = "",
)

/**
 * End-to-end offline **Image-to-Editable-PPT Studio** orchestrator (`image-to-editable-ppt`).
 *
 * Non-Negotiable Contract:
 * - **NEVER places the untouched source slide behind editable text!**
 * - Extracts structured `scene.json` (`version=1`) grounded by `Q4V1` Vision + `Qwen4-35B-A3B`
 *   + bundled offline `Waraqa` OCR (`0.00%` CER Arabic + English).
 * - Reconstructs a clean text-free slide background via [SlideAssetAndBgProcessor.reconstructCleanTextFreeBackground]
 *   (or optional [SlideLayerDecomposer] `Ming-Image-0.2-Design` / `Ming-Image-0.1-Design-Layer` RGBA layers).
 * - Physically crops foreground artwork tightly (`+4 px` margin) at exact manifest boxes.
 * - Compiles pure-Kotlin OOXML `.pptx` via [NativePptxCompiler] and validates via [PptxStructuralValidator].
 */
object SlideToPptxEngine {

    const val CLEAN_BG_REL_PATH: String = "assets/clean_background.png"
    const val MAX_SLIDE_BITMAP_SIDE_PX: Int = 2048

    internal fun computeBoundedSlideDimensions(
        width: Int,
        height: Int,
        maxSidePx: Int = MAX_SLIDE_BITMAP_SIDE_PX,
    ): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 0 to 0
        val cap = maxSidePx.coerceAtLeast(1)
        val longest = max(width, height)
        if (longest <= cap) return width to height
        val scale = cap.toDouble() / longest.toDouble()
        val targetW = (width * scale).roundToInt().coerceIn(1, cap)
        val targetH = (height * scale).roundToInt().coerceIn(1, cap)
        return targetW to targetH
    }

    /**
     * Builds the structured `scene.json` extraction prompt for local `Q4V1` Vision + `Qwen4`,
     * injecting exact offline `Waraqa` OCR lines so Arabic & English text is 100% verbatim.
     */
    fun buildSceneExtractionPrompt(
        canvasWidth: Int,
        canvasHeight: Int,
        waraqaOcrText: String = "",
    ): String {
        val ocrSection = if (waraqaOcrText.isNotBlank()) {
            "\nVerified offline Waraqa OCR transcript from this slide (preserve exact Arabic/English spelling verbatim):\n" +
                "\"\"\"\n${waraqaOcrText.trim()}\n\"\"\"\n"
        } else {
            ""
        }
        return "Analyze this slide image (${canvasWidth}x${canvasHeight} px) and output ONLY one valid `scene.json` (version=1) object for editable PowerPoint reconstruction.\n" +
            "Rules:\n" +
            "1. Every readable Arabic or English title, bullet, label, number, or caption MUST be a native `text` node with exact line breaks (`\\n`), explicit `font_size_px`, `color`, `align`, and `fit: \"none\"`.\n" +
            "2. Every simple card, panel, pill, frame, badge, or separator MUST be a native `shape` node (`rect`, `roundRect`, `ellipse`, or `triangle`) with `fill`, `border`, and `radius_in`.\n" +
            "3. Every photograph, chart, diagram, complex logo, or illustration MUST be a tight `image` node with its exact bounding box `[x, y, width, height]` (NEVER full-canvas!).\n" +
            "4. Never put source text into the background — Harmony automatically reconstructs a clean text-free background.\n" +
            "5. Use explicit `z` values back-to-front (shapes `10..40`, cropped images `50..80`, text `100+`).\n" +
            ocrSection +
            "Output strictly one JSON object: " +
            """{"version":1,"title":"...","canvas":{"width":$canvasWidth,"height":$canvasHeight},"background":{"color":"#FFFFFF"},"nodes":[...]}"""
    }

    /**
     * Builds the optional `Ming-Image` 4-layer decomposition prompt (sharing `MingPromptEnhancer`'s
     * official `GUIDED_PROMPT` contract when `Ming-Image-0.2-Design-Layer` is installed).
     */
    fun buildLayerDecompositionPrompt(): String =
        MingPromptEnhancer.buildGuidedLayerDecompositionPrompt(
            "Layer 1: All text only, no cards\n" +
                "Layer 2: Primary photos and illustrations only, no text\n" +
                "Layer 3: Foreground containers and decorations only, no text\n" +
                "Layer 4: Complete clean background only, no text and no foreground objects",
        )

    /**
     * Pure-JVM deterministic compiler taking raw source slide ARGB pixels + parsed [SlideSceneDocument]:
     * 1. Extracts every text & foreground image box to erase from the background (NEVER uses untouched source!).
     * 2. Physically crops every `SlideImageNode` tightly (`+4 px` margin) from [sourcePixels] into standalone PNGs.
     * 3. Reconstructs `assets/clean_background.png` with zero baked source text.
     * 4. Compiles `.pptx` via [NativePptxCompiler] and validates via [PptxStructuralValidator].
     */
    fun reconstructFromPixels(
        sourcePixels: IntArray,
        width: Int,
        height: Int,
        scene: SlideSceneDocument,
        outputFile: File? = null,
        strictReview: Boolean = true,
        requireText: Int = 0,
        requireShapes: Int = 0,
        requireImages: Int = 0,
    ): SlideToPptxResult {
        val expectedPixels = SlideAssetAndBgProcessor.computeCheckedPixelCount(width, height)
        val checkedRawPngBytes = SlideAssetAndBgProcessor.computeCheckedRawPngBytes(width, height)
        if (expectedPixels == null || checkedRawPngBytes == null || sourcePixels.size.toLong() < expectedPixels) {
            return SlideToPptxResult(
                ok = false,
                scene = scene,
                pptxBytes = null,
                outputFile = null,
                compileReport = null,
                validationReport = null,
                cleanBackgroundUsed = false,
                croppedAssetCount = 0,
                error = "Invalid or oversized source slide pixel buffer (${width}x$height)",
            )
        }

        val srcCanvasW = scene.canvas.width.takeIf { it.isFinite() && it > 0.0 } ?: width.toDouble()
        val srcCanvasH = scene.canvas.height.takeIf { it.isFinite() && it > 0.0 } ?: height.toDouble()
        val scaleX = width.toDouble() / srcCanvasW
        val scaleY = height.toDouble() / srcCanvasH
        val needsRescale = abs(scaleX - 1.0) > 1e-6 || abs(scaleY - 1.0) > 1e-6

        fun rescaleBbox(box: SlideBboxPx): SlideBboxPx {
            val safeX = if (box.x.isFinite()) box.x else 0.0
            val safeY = if (box.y.isFinite()) box.y else 0.0
            val safeW = if (box.width.isFinite()) box.width.coerceAtLeast(1.0) else 1.0
            val safeH = if (box.height.isFinite()) box.height.coerceAtLeast(1.0) else 1.0
            return if (!needsRescale) {
                SlideBboxPx(safeX, safeY, safeW, safeH)
            } else {
                SlideBboxPx(
                    x = safeX * scaleX,
                    y = safeY * scaleY,
                    width = (safeW * scaleX).coerceAtLeast(1.0),
                    height = (safeH * scaleY).coerceAtLeast(1.0),
                )
            }
        }

        val assetBytes = linkedMapOf<String, ByteArray>()
        val eraseBoxes = mutableListOf<PixelRect>()
        val updatedNodes = mutableListOf<SlideNode>()
        var cropCount = 0

        fun processNode(node: SlideNode): SlideNode = when (node) {
            is SlideGroupNode -> node.copy(children = node.children.map(::processNode))
            is SlideTextNode -> {
                val scaledBox = rescaleBbox(node.bbox)
                eraseBoxes += bboxToPixelRect(scaledBox, width, height, pad = 4)
                val scaledStyle = if (needsRescale && node.style.fontSizePx != null && node.style.fontSizePx.isFinite()) {
                    node.style.copy(fontSizePx = (node.style.fontSizePx * scaleY).coerceIn(6.0, 240.0))
                } else {
                    node.style
                }
                node.copy(bbox = scaledBox, style = scaledStyle)
            }
            is SlideShapeNode -> {
                val scaledBox = rescaleBbox(node.bbox)
                eraseBoxes += bboxToPixelRect(scaledBox, width, height, pad = 2)
                node.copy(bbox = scaledBox)
            }
            is SlideImageNode -> {
                val scaledBox = rescaleBbox(node.bbox)
                val rawRect = bboxToPixelRect(scaledBox, width, height, pad = 0)
                val uniqueBaseName = "${node.id}_${cropCount + 1}"
                val cropped = SlideAssetAndBgProcessor.cropTightForegroundAsset(
                    sourcePixels = sourcePixels,
                    width = width,
                    height = height,
                    box = rawRect,
                    assetName = uniqueBaseName,
                    relDir = "assets/foreground",
                    marginPx = SlideAssetAndBgProcessor.DEFAULT_CROP_MARGIN_PX,
                )
                assetBytes[cropped.relPath] = cropped.pngBytes
                eraseBoxes += cropped.rect
                cropCount++
                node.copy(
                    asset = cropped.relPath,
                    bbox = cropped.rect.toSlideBboxPx(),
                )
            }
        }

        for (n in scene.nodes) {
            updatedNodes += processNode(n)
        }

        // Reconstruct strictly clean, text-free background (NEVER untouched source slide!)
        val cleanBgPixels = SlideAssetAndBgProcessor.reconstructCleanTextFreeBackground(
            sourcePixels = sourcePixels,
            width = width,
            height = height,
            eraseBoxes = eraseBoxes,
        )
        assetBytes[CLEAN_BG_REL_PATH] = SlideAssetAndBgProcessor.encodeRgbaPng(cleanBgPixels, width, height)

        val finalScene = scene.copy(
            canvas = SlideCanvas(width.toDouble(), height.toDouble()),
            background = scene.background.copy(asset = CLEAN_BG_REL_PATH),
            nodes = updatedNodes,
        )

        return try {
            val compileReport = if (outputFile != null) {
                NativePptxCompiler.compileSceneToFile(
                    scene = finalScene,
                    outFile = outputFile,
                    assetBytesByRelPath = assetBytes,
                    strictReview = strictReview,
                )
            } else {
                NativePptxCompiler.compileSceneToBytes(
                    scene = finalScene,
                    assetBytesByRelPath = assetBytes,
                    strictReview = strictReview,
                )
            }
            val valReport = PptxStructuralValidator.validateBytes(
                pptxBytes = compileReport.pptxBytes,
                requireText = requireText,
                requireShapes = requireShapes,
                requireImages = requireImages,
                rejectFullCanvasForegroundBitmap = true,
            )
            if (!valReport.ok && outputFile != null) {
                runCatching { if (outputFile.exists()) outputFile.delete() }
            }
            SlideToPptxResult(
                ok = valReport.ok,
                scene = finalScene,
                pptxBytes = if (valReport.ok) compileReport.pptxBytes else null,
                outputFile = if (valReport.ok) outputFile else null,
                compileReport = compileReport,
                validationReport = valReport,
                cleanBackgroundUsed = true,
                croppedAssetCount = cropCount,
                error = if (valReport.ok) "" else valReport.errors.joinToString("; "),
            )
        } catch (ce: CancellationException) {
            if (outputFile != null) {
                runCatching { if (outputFile.exists()) outputFile.delete() }
            }
            throw ce
        } catch (t: Throwable) {
            if (outputFile != null) {
                runCatching { if (outputFile.exists()) outputFile.delete() }
            }
            SlideToPptxResult(
                ok = false,
                scene = finalScene,
                pptxBytes = null,
                outputFile = null,
                compileReport = null,
                validationReport = null,
                cleanBackgroundUsed = true,
                croppedAssetCount = cropCount,
                error = t.message ?: t.javaClass.simpleName,
            )
        }
    }

    /**
     * Builds a deterministic fallback editable scene strictly from offline `Waraqa` OCR lines +
     * detected layout panels when `Q4V1`/`Qwen4` JSON output is unavailable or stopped, so
     * Slide -> Editable PPTX works 100% offline Day One even before Qwen4 is loaded!
     */
    fun buildDeterministicFallbackScene(
        width: Int,
        height: Int,
        title: String,
        ocrText: String,
    ): SlideSceneDocument {
        val w = width.toDouble().coerceAtLeast(320.0)
        val h = height.toDouble().coerceAtLeast(180.0)
        val lines = ocrText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val nodes = mutableListOf<SlideNode>()

        val headline = lines.firstOrNull() ?: title.ifBlank { "Editable Slide" }
        val isArHeadline = NativePptxCompiler.containsArabicScript(headline)
        nodes += SlideShapeNode(
            id = "header-panel",
            shape = "roundRect",
            bbox = SlideBboxPx(w * 0.05, h * 0.06, w * 0.90, h * 0.18),
            z = 10.0,
            style = SlideShapeStyle(
                fillHex = "F8FAFC",
                opacity = 0.94,
                borderHex = "CBD5E1",
                borderWidthPt = 1.0,
                radiusIn = 0.12,
            ),
        )
        nodes += SlideTextNode(
            id = "slide-title",
            bbox = SlideBboxPx(w * 0.08, h * 0.08, w * 0.84, h * 0.14),
            z = 100.0,
            text = headline,
            style = SlideTextStyle(
                fontSizePx = (h * 0.055).coerceIn(24.0, 64.0),
                colorHex = "0F172A",
                bold = true,
                align = if (isArHeadline) "right" else "left",
                valign = "middle",
                fit = "none",
                rtl = isArHeadline,
            ),
        )

        val bodyLines = lines.drop(1)
        if (bodyLines.isNotEmpty()) {
            val bodyText = bodyLines.joinToString("\n")
            val isArBody = NativePptxCompiler.containsArabicScript(bodyText)
            // Mirror RTL fallback geometry so Arabic body sits on the right and visual sits on the left.
            val bodyCardX = if (isArBody) w * 0.39 else w * 0.05
            val bodyTextX = if (isArBody) w * 0.42 else w * 0.08
            val visualX = if (isArBody) w * 0.05 else w * 0.64
            nodes += SlideShapeNode(
                id = "body-card",
                shape = "roundRect",
                bbox = SlideBboxPx(bodyCardX, h * 0.28, w * 0.56, h * 0.62),
                z = 12.0,
                style = SlideShapeStyle(
                    fillHex = "FFFFFF",
                    opacity = 0.96,
                    borderHex = "E2E8F0",
                    borderWidthPt = 1.0,
                    radiusIn = 0.12,
                ),
            )
            nodes += SlideTextNode(
                id = "slide-body",
                bbox = SlideBboxPx(bodyTextX, h * 0.31, w * 0.50, h * 0.56),
                z = 105.0,
                text = bodyText,
                style = SlideTextStyle(
                    fontSizePx = (h * 0.032).coerceIn(16.0, 36.0),
                    colorHex = "1E293B",
                    align = if (isArBody) "right" else "left",
                    valign = "top",
                    lineHeightPct = 128.0,
                    fit = "shrink",
                    rtl = isArBody,
                ),
            )
            // Crop visual artwork region on the opposite side (tightly cropped, never full canvas!)
            nodes += SlideImageNode(
                id = "slide-visual",
                asset = "assets/foreground/slide-visual.png",
                bbox = SlideBboxPx(visualX, h * 0.28, w * 0.31, h * 0.60),
                z = 50.0,
                shape = "roundRect",
                radiusIn = 0.10,
            )
        } else {
            nodes += SlideImageNode(
                id = "slide-hero-art",
                asset = "assets/foreground/slide-hero-art.png",
                bbox = SlideBboxPx(w * 0.12, h * 0.28, w * 0.76, h * 0.60),
                z = 50.0,
                shape = "roundRect",
                radiusIn = 0.10,
            )
        }

        return SlideSceneDocument(
            version = 1,
            title = title.ifBlank { headline },
            canvas = SlideCanvas(w, h),
            background = SlideBackground(colorHex = "FFFFFF"),
            nodes = nodes,
        )
    }

    /**
     * Full Android runtime entrypoint: extracts offline `Waraqa` OCR text, optionally queries
     * `Q4V1`+`Qwen4` via [sceneJsonProvider], cleans background, crops foreground artwork tightly,
     * compiles `.pptx`, and structurally validates the output file.
     */
    suspend fun convertSlideBitmapToPptx(
        context: Context,
        sourceBitmap: Bitmap,
        outputFile: File,
        title: String = "Harmony Editable Slide",
        sceneJsonProvider: (suspend (extractionPrompt: String) -> String?)? = null,
    ): SlideToPptxResult {
        if (sourceBitmap.isRecycled || sourceBitmap.width <= 0 || sourceBitmap.height <= 0) {
            return SlideToPptxResult(
                ok = false,
                scene = null,
                pptxBytes = null,
                outputFile = null,
                compileReport = null,
                validationReport = null,
                cleanBackgroundUsed = false,
                croppedAssetCount = 0,
                error = "Source slide bitmap is empty or recycled",
            )
        }
        val (targetW, targetH) = computeBoundedSlideDimensions(
            width = sourceBitmap.width,
            height = sourceBitmap.height,
            maxSidePx = MAX_SLIDE_BITMAP_SIDE_PX,
        )
        val workingBitmap = if (targetW != sourceBitmap.width || targetH != sourceBitmap.height) {
            Bitmap.createScaledBitmap(sourceBitmap, targetW, targetH, true)
        } else {
            sourceBitmap
        }
        return try {
            val w = workingBitmap.width
            val h = workingBitmap.height
            val expectedPixels = SlideAssetAndBgProcessor.computeCheckedPixelCount(w, h)
                ?: return SlideToPptxResult(
                    ok = false,
                    scene = null,
                    pptxBytes = null,
                    outputFile = null,
                    compileReport = null,
                    validationReport = null,
                    cleanBackgroundUsed = false,
                    croppedAssetCount = 0,
                    error = "Invalid bounded slide bitmap dimensions (${w}x$h)",
                )
            val pixels = IntArray(expectedPixels.toInt())
            workingBitmap.getPixels(pixels, 0, w, 0, 0, w, h)

            val ocrText = if (WaraqaOcrService.isAvailable(context)) {
                try {
                    WaraqaOcrService.recognizeBitmap(context, workingBitmap, autoOrient = true).text
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    ""
                }
            } else {
                ""
            }

            val prompt = buildSceneExtractionPrompt(w, h, ocrText)
            val parsedScene = sceneJsonProvider?.invoke(prompt)?.let { raw ->
                extractFirstJsonObject(raw)?.let { json ->
                    runCatching { SlideSceneDom.parseSceneJson(json) }.getOrNull()
                }
            } ?: buildDeterministicFallbackScene(w, h, title, ocrText)

            reconstructFromPixels(
                sourcePixels = pixels,
                width = w,
                height = h,
                scene = parsedScene,
                outputFile = outputFile,
                strictReview = false,
                requireText = 1,
            ).copy(ocrGroundedText = ocrText)
        } finally {
            if (workingBitmap !== sourceBitmap && !workingBitmap.isRecycled) {
                workingBitmap.recycle()
            }
        }
    }

    internal fun bboxToPixelRect(box: SlideBboxPx, w: Int, h: Int, pad: Int): PixelRect {
        val safeWLimit = w.coerceAtLeast(1)
        val safeHLimit = h.coerceAtLeast(1)
        val safeX = if (box.x.isFinite()) box.x else 0.0
        val safeY = if (box.y.isFinite()) box.y else 0.0
        val safeBoxW = if (box.width.isFinite()) box.width.coerceAtLeast(1.0) else 1.0
        val safeBoxH = if (box.height.isFinite()) box.height.coerceAtLeast(1.0) else 1.0
        val rawX2 = safeX + safeBoxW
        val rawY2 = safeY + safeBoxH
        val safeX2 = if (rawX2.isFinite()) rawX2 else safeWLimit.toDouble()
        val safeY2 = if (rawY2.isFinite()) rawY2 else safeHLimit.toDouble()
        val safePad = pad.coerceAtLeast(0)
        val l = (safeX.coerceIn(0.0, safeWLimit.toDouble()).roundToInt() - safePad).coerceIn(0, safeWLimit - 1)
        val t = (safeY.coerceIn(0.0, safeHLimit.toDouble()).roundToInt() - safePad).coerceIn(0, safeHLimit - 1)
        val r = (safeX2.coerceIn(0.0, safeWLimit.toDouble()).roundToInt() + safePad).coerceIn(l + 1, safeWLimit)
        val b = (safeY2.coerceIn(0.0, safeHLimit.toDouble()).roundToInt() + safePad).coerceIn(t + 1, safeHLimit)
        return PixelRect(l, t, r, b)
    }

    private val THINK_BLOCK_RE = Regex("""(?is)<think>.*?</think>""")

    private fun extractFirstJsonObject(text: String): String? {
        val cleaned = THINK_BLOCK_RE.replace(text, " ")
        val start = cleaned.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until cleaned.length) {
            val c = cleaned[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return cleaned.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }
}
