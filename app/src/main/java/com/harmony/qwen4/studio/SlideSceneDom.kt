// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Faithfully ported from inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — image-to-editable-ppt/scripts/scene_dom.py).
package com.harmony.qwen4.studio

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

class SlideSceneException(message: String) : IllegalArgumentException(message)

data class SlideCanvas(
    val width: Double,
    val height: Double,
)

data class SlideSizeInches(
    val widthIn: Double,
    val heightIn: Double,
)

data class SlideBackground(
    val asset: String? = null,
    val colorHex: String = "FFFFFF",
)

data class SlideBboxPx(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)

data class SlideBboxIn(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)

data class SlideTextStyle(
    val fontSizePx: Double? = null,
    val fontSizePt: Double? = null,
    val fontFamily: String = "Arial",
    val fontFamilyEa: String = "Microsoft YaHei",
    val colorHex: String = "18181B",
    val bold: Boolean = false,
    val italic: Boolean = false,
    val align: String = "left",
    val valign: String = "top",
    val lineHeightPct: Double = 100.0,
    val marginIn: List<Double> = listOf(0.0, 0.0, 0.0, 0.0),
    val fit: String = "shrink",
    val spaceBeforePt: Double = 0.0,
    val rtl: Boolean? = null,
)

data class SlideTextRun(
    val text: String,
    val style: SlideTextStyle? = null,
)

data class SlideShapeStyle(
    val fillHex: String? = "FFFFFF",
    val opacity: Double = 1.0,
    val borderHex: String? = null,
    val borderWidthPt: Double = 0.0,
    val borderOpacity: Double = 1.0,
    val radiusIn: Double = 0.10,
)

sealed interface SlideNode {
    val id: String
    val z: Double
    val visible: Boolean
}

data class SlideTextNode(
    override val id: String,
    val bbox: SlideBboxPx,
    override val z: Double = 0.0,
    val text: String? = null,
    val runs: List<SlideTextRun> = emptyList(),
    val style: SlideTextStyle = SlideTextStyle(),
    val rotationDeg: Double = 0.0,
    val needsReview: Boolean = false,
    override val visible: Boolean = true,
) : SlideNode {
    val combinedText: String
        get() = text ?: runs.joinToString("") { it.text }
}

data class SlideShapeNode(
    override val id: String,
    val shape: String = "rect",
    val bbox: SlideBboxPx,
    override val z: Double = 0.0,
    val style: SlideShapeStyle = SlideShapeStyle(),
    val rotationDeg: Double = 0.0,
    override val visible: Boolean = true,
) : SlideNode

data class SlideImageNode(
    override val id: String,
    val asset: String,
    val bbox: SlideBboxPx,
    override val z: Double = 0.0,
    val shape: String? = null,
    val radiusIn: Double = 0.10,
    val rotationDeg: Double = 0.0,
    override val visible: Boolean = true,
) : SlideNode

data class SlideGroupNode(
    override val id: String,
    override val z: Double = 0.0,
    val children: List<SlideNode>,
    override val visible: Boolean = true,
) : SlideNode

data class SlideSceneDocument(
    val version: Int = 1,
    val title: String = "Image to PowerPoint",
    val canvas: SlideCanvas,
    val slideOverride: SlideSizeInches? = null,
    val background: SlideBackground = SlideBackground(),
    val nodes: List<SlideNode> = emptyList(),
)

data class CompiledTextRun(
    val text: String,
    val pt: Double,
    val colorHex: String,
    val bold: Boolean,
    val italic: Boolean,
    val fontFace: String,
    val fontFaceEa: String,
)

sealed interface CompiledSlideItem {
    val role: String
    val boxIn: SlideBboxIn
    val rotationDeg: Double
}

data class CompiledImageItem(
    override val role: String,
    val assetPath: String,
    override val boxIn: SlideBboxIn,
    val shape: String? = null,
    val rectRadiusIn: Double = 0.10,
    override val rotationDeg: Double = 0.0,
) : CompiledSlideItem

data class CompiledShapeItem(
    override val role: String,
    val shape: String,
    override val boxIn: SlideBboxIn,
    val fillHex: String?,
    val borderHex: String?,
    val borderWidthPt: Double,
    val opacity: Double,
    val borderOpacity: Double,
    val rectRadiusIn: Double,
    override val rotationDeg: Double = 0.0,
) : CompiledSlideItem

data class CompiledTextItem(
    override val role: String,
    override val boxIn: SlideBboxIn,
    val text: String,
    val pt: Double,
    val colorHex: String,
    val bold: Boolean,
    val italic: Boolean,
    val align: String,
    val valign: String,
    val lineHeightPct: Double,
    val fit: String,
    val fontFace: String,
    val fontFaceEa: String,
    val marginIn: List<Double>,
    val spaceBeforePt: Double,
    val rtl: Boolean?,
    val runs: List<CompiledTextRun>,
    override val rotationDeg: Double = 0.0,
) : CompiledSlideItem

data class CompiledSlideSpec(
    val title: String,
    val slide: SlideSizeInches,
    val imgWidthPx: Int,
    val imgHeightPx: Int,
    val bgColorHex: String,
    val bgAssetPath: String?,
    val items: List<CompiledSlideItem>,
    val warnings: List<String>,
)

/**
 * Pure-Kotlin `scene.json` (`version=1`) DOM parser, strict relative-path traversal guard,
 * `needs_review` gate, group z-flattener, and pixel-to-inch EMU converter.
 */
object SlideSceneDom {

    const val EMU_PER_INCH: Long = 914_400L
    const val DEFAULT_MAX_SLIDE_WIDTH_IN: Double = 13.333
    const val DEFAULT_MAX_SLIDE_HEIGHT_IN: Double = 7.5
    private val HEX6_RE = Regex("^[0-9A-Fa-f]{6}$")
    private val SUPPORTED_SHAPES = setOf("rect", "roundRect", "ellipse", "triangle")

    /**
     * Normalizes an LLM-emitted shape preset name against OOXML `ST_ShapeType` [SUPPORTED_SHAPES],
     * mapping common aliases (`"circle"` -> `"ellipse"`, `"rounded"`/`"pill"` -> `"roundRect"`) and
     * returning `null` for unsupported names so invalid `<a:prstGeom>` values are never emitted.
     */
    fun normalizeShapePreset(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed in SUPPORTED_SHAPES) return trimmed
        return when (trimmed.lowercase(Locale.ROOT)) {
            "rect", "rectangle", "square", "box" -> "rect"
            "roundrect", "round_rect", "round-rect", "rounded", "roundedrect", "rounded_rect", "rounded-rect", "pill", "capsule" -> "roundRect"
            "ellipse", "circle", "oval" -> "ellipse"
            "triangle" -> "triangle"
            else -> null
        }
    }

    fun inchesToEmu(inches: Double): Long = round(inches * EMU_PER_INCH).toLong()

    fun normalizeHex(raw: String?, default: String = "000000"): String {
        if (raw.isNullOrBlank()) return default
        var s = raw.trim().removePrefix("#")
        if (s.length == 8 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val upper = s.uppercase(Locale.ROOT)
            // Preserve RGB whether caller supplies Android #AARRGGBB (e.g. #FF1E293B) or CSS #RRGGBBAA (e.g. #1E293BFF)
            s = if (upper.endsWith("FF") && !upper.startsWith("FF")) {
                upper.substring(0, 6)
            } else {
                upper.substring(2, 8)
            }
        }
        if (s.length == 3 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            s = buildString(6) {
                for (ch in s) {
                    append(ch)
                    append(ch)
                }
            }
        }
        return if (HEX6_RE.matches(s)) s.uppercase(Locale.ROOT) else default
    }

    /**
     * Strictly validates a scene asset relative path, rejecting `..`, backslashes, NUL bytes,
     * schemes (`file://`), leading `/`, or any path escaping [caseDir] when provided.
     */
    fun validateSafeRelativeAssetPath(
        relPath: String?,
        label: String,
        caseDir: File? = null,
        requireFileExists: Boolean = false,
    ): String {
        val raw = relPath?.trim().orEmpty()
        if (raw.isEmpty()) throw SlideSceneException("$label must be a non-empty relative asset path")
        if (raw.contains('\u0000') || raw.contains('\\') || raw.contains(':') || raw.startsWith("/")) {
            throw SlideSceneException("$label escapes the case directory: $raw")
        }
        val segments = raw.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw SlideSceneException("$label contains path traversal segment: $raw")
        }
        val normalized = segments.joinToString("/")
        if (caseDir != null) {
            val rootCanon = caseDir.canonicalFile
            val targetCanon = File(rootCanon, normalized).canonicalFile
            val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separatorChar
            if (targetCanon.path != rootCanon.path && !targetCanon.path.startsWith(rootPrefix)) {
                throw SlideSceneException("$label escapes the case directory: $raw")
            }
            if (requireFileExists && !targetCanon.isFile) {
                throw SlideSceneException("$label does not exist: $normalized")
            }
        }
        return normalized
    }

    fun parseSceneJson(rawJson: String): SlideSceneDocument {
        val root = try {
            JSONObject(rawJson)
        } catch (t: Throwable) {
            throw SlideSceneException("Invalid scene.json: ${t.message}")
        }
        val version = root.optInt("version", 1)
        if (version != 1) throw SlideSceneException("Unsupported scene version: $version")

        val title = root.optString("title", "Image to PowerPoint").ifBlank { "Image to PowerPoint" }
        val canvasObj = root.optJSONObject("canvas")
            ?: throw SlideSceneException("Missing canvas object in scene.json")
        val cw = requirePositiveFinite(canvasObj.optDouble("width", Double.NaN), "canvas.width")
        val ch = requirePositiveFinite(canvasObj.optDouble("height", Double.NaN), "canvas.height")
        val canvas = SlideCanvas(cw, ch)

        val slideOverride = root.optJSONObject("slide")?.let { sObj ->
            val sw = sObj.optDouble("width_in", Double.NaN)
            val sh = sObj.optDouble("height_in", Double.NaN)
            if (sw.isFinite() && sh.isFinite() && sw > 0.0 && sh > 0.0) SlideSizeInches(sw, sh) else null
        }

        val bgObj = root.optJSONObject("background")
        val bgAsset = bgObj?.optString("asset", "")?.trim()?.takeIf { it.isNotEmpty() }
        val bgColor = normalizeHex(bgObj?.optString("color", "")?.takeIf { it.isNotBlank() }, "FFFFFF")
        val bg = SlideBackground(asset = bgAsset, colorHex = bgColor)

        val nodesArr = root.optJSONArray("nodes") ?: JSONArray()
        val nodes = parseNodeList(nodesArr, prefix = "node")
        return SlideSceneDocument(
            version = version,
            title = title,
            canvas = canvas,
            slideOverride = slideOverride,
            background = bg,
            nodes = nodes,
        )
    }

    private fun parseNodeList(arr: JSONArray, prefix: String): List<SlideNode> {
        val out = ArrayList<SlideNode>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: throw SlideSceneException("Every node in $prefix must be a JSON object")
            out += parseNode(obj, defaultId = "$prefix-${i + 1}", defaultZ = i.toDouble())
        }
        return out
    }

    private fun parseNode(obj: JSONObject, defaultId: String, defaultZ: Double): SlideNode {
        val id = obj.optString("id", "").trim().ifEmpty { defaultId }
        val visible = obj.optBoolean("visible", true)
        val z = obj.optDouble("z", defaultZ).takeIf { it.isFinite() } ?: defaultZ
        val type = obj.optString("type", "").trim()
        val styleObj = obj.optJSONObject("style")
        val rotDeg = obj.optDouble("rotation_deg", styleObj?.optDouble("rotation_deg", 0.0) ?: 0.0)
            .takeIf { it.isFinite() } ?: 0.0

        return when (type) {
            "group" -> {
                val childrenArr = obj.optJSONArray("children") ?: JSONArray()
                SlideGroupNode(
                    id = id,
                    z = z,
                    children = parseNodeList(childrenArr, prefix = id),
                    visible = visible,
                )
            }
            "image" -> {
                val bbox = parseBbox(obj.optJSONArray("bbox"), "node $id.bbox")
                val asset = obj.optString("asset", "").trim()
                val shape = normalizeShapePreset(obj.optString("shape", ""))
                val radiusIn = styleObj?.optDouble("radius_in", 0.10)?.takeIf { it.isFinite() } ?: 0.10
                SlideImageNode(
                    id = id,
                    asset = asset,
                    bbox = bbox,
                    z = z,
                    shape = shape,
                    radiusIn = radiusIn,
                    rotationDeg = rotDeg,
                    visible = visible,
                )
            }
            "shape" -> {
                val bbox = parseBbox(obj.optJSONArray("bbox"), "node $id.bbox")
                val shapeName = obj.optString("shape", "rect").trim().ifEmpty { "rect" }
                val normalizedShape = normalizeShapePreset(shapeName) ?: "rect"
                val fillRaw = styleObj?.optString("fill", "")?.trim()?.takeIf { it.isNotEmpty() }
                val borderRaw = styleObj?.optString("border", "")?.trim()?.takeIf { it.isNotEmpty() }
                val style = SlideShapeStyle(
                    fillHex = fillRaw?.let { normalizeHex(it, "FFFFFF") },
                    opacity = (styleObj?.optDouble("opacity", 1.0) ?: 1.0).coerceIn(0.0, 1.0),
                    borderHex = borderRaw?.let { normalizeHex(it, "000000") },
                    borderWidthPt = (styleObj?.optDouble("border_width_pt", 0.0) ?: 0.0).coerceAtLeast(0.0),
                    borderOpacity = (styleObj?.optDouble("border_opacity", 1.0) ?: 1.0).coerceIn(0.0, 1.0),
                    radiusIn = (styleObj?.optDouble("radius_in", 0.10) ?: 0.10).coerceAtLeast(0.0),
                )
                SlideShapeNode(
                    id = id,
                    shape = normalizedShape,
                    bbox = bbox,
                    z = z,
                    style = style,
                    rotationDeg = rotDeg,
                    visible = visible,
                )
            }
            "text" -> {
                val bbox = parseBbox(obj.optJSONArray("bbox"), "node $id.bbox")
                val baseStyle = parseTextStyle(styleObj, fallback = SlideTextStyle())
                val rawText = if (obj.has("text") && !obj.isNull("text")) obj.optString("text", "") else null
                val runsArr = obj.optJSONArray("runs")
                val runs = if (runsArr != null && runsArr.length() > 0) {
                    (0 until runsArr.length()).mapNotNull { ri ->
                        val rObj = runsArr.optJSONObject(ri) ?: return@mapNotNull null
                        val rText = rObj.optString("text", "")
                        val rStyleObj = rObj.optJSONObject("style")
                        val rStyle = if (rStyleObj != null) parseTextStyle(rStyleObj, fallback = baseStyle) else null
                        SlideTextRun(text = rText, style = rStyle)
                    }
                } else {
                    emptyList()
                }
                if (rawText == null && runs.isEmpty()) {
                    throw SlideSceneException("Text node '$id' requires either 'text' or non-empty 'runs'")
                }
                SlideTextNode(
                    id = id,
                    bbox = bbox,
                    z = z,
                    text = rawText,
                    runs = runs,
                    style = baseStyle,
                    rotationDeg = rotDeg,
                    needsReview = obj.optBoolean("needs_review", false),
                    visible = visible,
                )
            }
            else -> throw SlideSceneException("Unsupported node type: '$type'")
        }
    }

    private fun parseTextStyle(obj: JSONObject?, fallback: SlideTextStyle): SlideTextStyle {
        if (obj == null) return fallback
        val sizePx = if (obj.has("font_size_px") && !obj.isNull("font_size_px")) {
            obj.optDouble("font_size_px", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        } else {
            fallback.fontSizePx
        }
        val sizePt = if (obj.has("font_size_pt") && !obj.isNull("font_size_pt")) {
            obj.optDouble("font_size_pt", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        } else {
            fallback.fontSizePt
        }
        val margins = if (obj.has("margin_in")) {
            val arr = obj.optJSONArray("margin_in")
            if (arr != null) {
                (0 until 4).map { idx -> arr.optDouble(idx, 0.0).takeIf { it.isFinite() } ?: 0.0 }
            } else {
                val v = obj.optDouble("margin_in", 0.0).takeIf { it.isFinite() } ?: 0.0
                listOf(v, v, v, v)
            }
        } else {
            fallback.marginIn
        }
        val rtlOpt = if (obj.has("rtl") && !obj.isNull("rtl")) obj.optBoolean("rtl") else fallback.rtl
        return SlideTextStyle(
            fontSizePx = sizePx,
            fontSizePt = sizePt,
            fontFamily = obj.optString("font_family", "").ifBlank { fallback.fontFamily },
            fontFamilyEa = obj.optString("font_family_ea", "").ifBlank {
                obj.optString("font_family", "").ifBlank { fallback.fontFamilyEa }
            },
            colorHex = if (obj.has("color")) normalizeHex(obj.optString("color"), fallback.colorHex) else fallback.colorHex,
            bold = obj.optBoolean("bold", fallback.bold),
            italic = obj.optBoolean("italic", fallback.italic),
            align = obj.optString("align", "").ifBlank { fallback.align },
            valign = obj.optString("valign", "").ifBlank { fallback.valign },
            lineHeightPct = obj.optDouble("line_height_pct", fallback.lineHeightPct).takeIf { it.isFinite() && it > 0.0 }
                ?: fallback.lineHeightPct,
            marginIn = margins,
            fit = obj.optString("fit", "").ifBlank { fallback.fit },
            spaceBeforePt = obj.optDouble("space_before_pt", fallback.spaceBeforePt).takeIf { it.isFinite() && it >= 0.0 }
                ?: fallback.spaceBeforePt,
            rtl = rtlOpt,
        )
    }

    private fun parseBbox(arr: JSONArray?, label: String): SlideBboxPx {
        if (arr == null || arr.length() != 4) {
            throw SlideSceneException("$label must be [x, y, width, height]")
        }
        val x = requireFinite(arr.optDouble(0, Double.NaN), "$label[0]")
        val y = requireFinite(arr.optDouble(1, Double.NaN), "$label[1]")
        val w = requirePositiveFinite(arr.optDouble(2, Double.NaN), "$label[2]")
        val h = requirePositiveFinite(arr.optDouble(3, Double.NaN), "$label[3]")
        return SlideBboxPx(x, y, w, h)
    }

    fun computeSlideSizeInches(scene: SlideSceneDocument): SlideSizeInches {
        scene.slideOverride?.let { return it }
        val aspect = scene.canvas.width / scene.canvas.height
        var w = DEFAULT_MAX_SLIDE_WIDTH_IN
        var h = DEFAULT_MAX_SLIDE_HEIGHT_IN
        if (aspect < w / h) {
            w = h * aspect
        } else {
            h = w / aspect
        }
        return SlideSizeInches(round4(w), round4(h))
    }

    fun compileToSpec(
        scene: SlideSceneDocument,
        caseDir: File? = null,
        requireFilesExist: Boolean = false,
        strictReview: Boolean = false,
    ): CompiledSlideSpec {
        if (scene.version != 1) throw SlideSceneException("Unsupported scene version: ${scene.version}")
        if (scene.canvas.width <= 0.0 || scene.canvas.height <= 0.0) {
            throw SlideSceneException("Canvas dimensions must be positive")
        }

        val warnings = mutableListOf<String>()
        val slide = computeSlideSizeInches(scene)
        val bgAsset = scene.background.asset?.let {
            validateSafeRelativeAssetPath(it, "background.asset", caseDir, requireFilesExist)
        }

        val flattened = flattenNodes(scene.nodes, parentZ = 0.0)
            .sortedWith(compareBy<FlattenedNode> { it.effectiveZ }.thenBy { it.order })

        val seenIds = hashSetOf<String>()
        val compiledItems = ArrayList<CompiledSlideItem>(flattened.size)

        for (entry in flattened) {
            val node = entry.node
            if (!seenIds.add(node.id)) {
                throw SlideSceneException("Duplicate node id: '${node.id}'")
            }
            when (node) {
                is SlideImageNode -> {
                    val safePath = validateSafeRelativeAssetPath(node.asset, "node ${node.id}.asset", caseDir, requireFilesExist)
                    val boxPx = validateBboxAgainstCanvas(node.bbox, "node ${node.id}.bbox", scene.canvas)
                    val boxIn = pxToInches(boxPx, scene.canvas, slide)
                    compiledItems += CompiledImageItem(
                        role = node.id,
                        assetPath = safePath,
                        boxIn = boxIn,
                        shape = node.shape,
                        rectRadiusIn = node.radiusIn,
                        rotationDeg = node.rotationDeg,
                    )
                }
                is SlideShapeNode -> {
                    val boxPx = validateBboxAgainstCanvas(node.bbox, "node ${node.id}.bbox", scene.canvas)
                    val boxIn = pxToInches(boxPx, scene.canvas, slide)
                    compiledItems += CompiledShapeItem(
                        role = node.id,
                        shape = node.shape,
                        boxIn = boxIn,
                        fillHex = node.style.fillHex,
                        borderHex = node.style.borderHex,
                        borderWidthPt = node.style.borderWidthPt,
                        opacity = node.style.opacity,
                        borderOpacity = node.style.borderOpacity,
                        rectRadiusIn = node.style.radiusIn,
                        rotationDeg = node.rotationDeg,
                    )
                }
                is SlideTextNode -> {
                    if (node.needsReview) {
                        if (strictReview) {
                            throw SlideSceneException("Text node '${node.id}' has needs_review=true (strictReview enforced)")
                        }
                        warnings += "Text node '${node.id}' still needs visual review"
                    }
                    val boxPx = validateBboxAgainstCanvas(node.bbox, "node ${node.id}.bbox", scene.canvas)
                    val boxIn = pxToInches(boxPx, scene.canvas, slide)
                    val text = node.combinedText
                    val requestedPt = fontPtForStyle(node.style, scene.canvas, slide)
                    val basePt = if (requestedPt != null && requestedPt > 0.0) {
                        round1(requestedPt)
                    } else {
                        estimatePt(text, boxIn)
                    }
                    val compiledRuns = if (node.runs.isNotEmpty()) {
                        node.runs.map { run ->
                            val st = run.style ?: node.style
                            val rPt = fontPtForStyle(st, scene.canvas, slide)?.let { round1(it) } ?: basePt
                            CompiledTextRun(
                                text = run.text,
                                pt = rPt,
                                colorHex = st.colorHex,
                                bold = st.bold,
                                italic = st.italic,
                                fontFace = st.fontFamily,
                                fontFaceEa = st.fontFamilyEa,
                            )
                        }
                    } else {
                        listOf(
                            CompiledTextRun(
                                text = text,
                                pt = basePt,
                                colorHex = node.style.colorHex,
                                bold = node.style.bold,
                                italic = node.style.italic,
                                fontFace = node.style.fontFamily,
                                fontFaceEa = node.style.fontFamilyEa,
                            ),
                        )
                    }
                    compiledItems += CompiledTextItem(
                        role = node.id,
                        boxIn = boxIn,
                        text = text,
                        pt = basePt,
                        colorHex = node.style.colorHex,
                        bold = node.style.bold,
                        italic = node.style.italic,
                        align = node.style.align,
                        valign = node.style.valign,
                        lineHeightPct = node.style.lineHeightPct,
                        fit = node.style.fit,
                        fontFace = node.style.fontFamily,
                        fontFaceEa = node.style.fontFamilyEa,
                        marginIn = node.style.marginIn,
                        spaceBeforePt = node.style.spaceBeforePt,
                        rtl = node.style.rtl,
                        runs = compiledRuns,
                        rotationDeg = node.rotationDeg,
                    )
                }
                is SlideGroupNode -> Unit // Already flattened
            }
        }

        return CompiledSlideSpec(
            title = scene.title,
            slide = slide,
            imgWidthPx = round(scene.canvas.width).toInt(),
            imgHeightPx = round(scene.canvas.height).toInt(),
            bgColorHex = normalizeHex(scene.background.colorHex, "FFFFFF"),
            bgAssetPath = bgAsset,
            items = compiledItems,
            warnings = warnings,
        )
    }

    private data class FlattenedNode(
        val node: SlideNode,
        val effectiveZ: Double,
        val order: Int,
    )

    private fun flattenNodes(
        nodes: List<SlideNode>,
        parentZ: Double,
        counter: IntArray = intArrayOf(0),
    ): List<FlattenedNode> {
        val out = mutableListOf<FlattenedNode>()
        for (node in nodes) {
            if (!node.visible) continue
            val effZ = parentZ + node.z
            if (node is SlideGroupNode) {
                out += flattenNodes(node.children, effZ, counter)
            } else {
                out += FlattenedNode(node, effZ, counter[0]++)
            }
        }
        return out
    }

    private fun validateBboxAgainstCanvas(box: SlideBboxPx, label: String, canvas: SlideCanvas): SlideBboxPx {
        val tol = 1.0
        if (box.width <= 0.0 || box.height <= 0.0) throw SlideSceneException("$label width/height must be positive")
        if (box.x < -tol || box.y < -tol || box.x + box.width > canvas.width + tol || box.y + box.height > canvas.height + tol) {
            throw SlideSceneException("$label lies outside canvas (${canvas.width}x${canvas.height}): $box")
        }
        val cx = max(0.0, box.x)
        val cy = max(0.0, box.y)
        val cw = min(box.width, canvas.width - cx).coerceAtLeast(1.0)
        val ch = min(box.height, canvas.height - cy).coerceAtLeast(1.0)
        return SlideBboxPx(cx, cy, cw, ch)
    }

    private fun pxToInches(box: SlideBboxPx, canvas: SlideCanvas, slide: SlideSizeInches): SlideBboxIn {
        val sx = slide.widthIn / canvas.width
        val sy = slide.heightIn / canvas.height
        return SlideBboxIn(
            x = round5(box.x * sx),
            y = round5(box.y * sy),
            width = round5(box.width * sx),
            height = round5(box.height * sy),
        )
    }

    private fun fontPtForStyle(style: SlideTextStyle, canvas: SlideCanvas, slide: SlideSizeInches): Double? {
        style.fontSizePt?.let { if (it > 0.0) return it }
        style.fontSizePx?.let { if (it > 0.0) return it * (slide.heightIn / canvas.height) * 72.0 }
        return null
    }

    private fun textUnits(text: String): Double {
        var units = 0.0
        for (ch in text) {
            val code = ch.code
            units += when {
                ch.isWhitespace() -> 0.33
                code in 0x2E80..0x9FFF || code in 0xAC00..0xD7AF -> 1.0
                code in 0x0600..0x06FF -> 0.54
                ch.isUpperCase() -> 0.66
                ch.isLowerCase() || ch.isDigit() -> 0.56
                else -> 0.48
            }
        }
        return max(units, 0.5)
    }

    private fun estimatePt(text: String, boxIn: SlideBboxIn, minimum: Double = 5.0): Double {
        val lines = text.split('\n').ifEmpty { listOf("") }
        val widthPt = boxIn.width * 72.0
        val heightPt = boxIn.height * 72.0
        val byHeight = heightPt * 0.72 / max(1, lines.size)
        val byWidth = lines.minOf { widthPt * 0.94 / textUnits(it) }
        return round1(max(minimum, min(byHeight, byWidth)))
    }

    private fun requireFinite(v: Double, label: String): Double {
        if (!v.isFinite()) throw SlideSceneException("$label must be a finite number")
        return v
    }

    private fun requirePositiveFinite(v: Double, label: String): Double {
        if (!v.isFinite() || v <= 0.0) throw SlideSceneException("$label must be a positive finite number")
        return v
    }

    private fun round1(v: Double): Double = round(v * 10.0) / 10.0
    private fun round4(v: Double): Double = round(v * 10_000.0) / 10_000.0
    private fun round5(v: Double): Double = round(v * 100_000.0) / 100_000.0
}
