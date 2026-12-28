// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Faithfully ported from inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — image-to-editable-ppt/scripts/pptx_native.py).
package com.harmony.qwen4.studio

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class PptxCompileReport(
    val pptxBytes: ByteArray,
    val partCount: Int,
    val mediaCount: Int,
    val textBoxCount: Int,
    val nativeShapeCount: Int,
    val pictureCount: Int,
    val imageFilledShapeCount: Int,
    val hasImageBackground: Boolean,
    val warnings: List<String>,
)

/**
 * Zero-dependency pure-Kotlin OOXML `.pptx` ZIP compiler (`java.util.zip.ZipOutputStream`).
 *
 * 1:1 faithful port of `inclusionAI/ling-cookbook`'s `pptx_native.py` with first-class Arabic RTL
 * support: detects Arabic runs (`[\u0600-\u06FF]`) and emits DrawingML `<a:pPr algn="r" rtl="1">`
 * + `lang="ar-SA"` + `<a:cs typeface="Arial"/>`, explicit `fit="none"` point sizes, multi-run
 * rich text, explicit `<a:br>` line breaks, rotation, opacity, borders, rounded corners, and exact
 * aspect-ratio preservation.
 */
object NativePptxCompiler {

    const val A_NS = "http://schemas.openxmlformats.org/drawingml/2006/main"
    const val R_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    const val P_NS = "http://schemas.openxmlformats.org/presentationml/2006/main"
    const val REL_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val XML_DECL = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
    private const val CT_PRES_PREFIX = "application/vnd.openxmlformats-officedocument.presentationml."
    private val ARABIC_RE = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")

    fun containsArabicScript(text: String): Boolean = ARABIC_RE.containsMatchIn(text)

    fun compileSceneToBytes(
        scene: SlideSceneDocument,
        assetBytesByRelPath: Map<String, ByteArray> = emptyMap(),
        caseDir: File? = null,
        strictReview: Boolean = false,
    ): PptxCompileReport {
        val spec = SlideSceneDom.compileToSpec(
            scene = scene,
            caseDir = caseDir,
            requireFilesExist = caseDir != null && assetBytesByRelPath.isEmpty(),
            strictReview = strictReview,
        )
        return compileSpecToBytes(spec, assetBytesByRelPath, caseDir)
    }

    fun compileSceneToFile(
        scene: SlideSceneDocument,
        outFile: File,
        assetBytesByRelPath: Map<String, ByteArray> = emptyMap(),
        caseDir: File? = null,
        strictReview: Boolean = false,
    ): PptxCompileReport {
        val report = compileSceneToBytes(scene, assetBytesByRelPath, caseDir, strictReview)
        outFile.parentFile?.mkdirs()
        outFile.writeBytes(report.pptxBytes)
        return report
    }

    fun compileSpecToBytes(
        spec: CompiledSlideSpec,
        assetBytesByRelPath: Map<String, ByteArray> = emptyMap(),
        caseDir: File? = null,
    ): PptxCompileReport {
        val cx = SlideSceneDom.inchesToEmu(spec.slide.widthIn)
        val cy = SlideSceneDom.inchesToEmu(spec.slide.heightIn)

        val mediaParts = linkedMapOf<String, ByteArray>()
        val ridByPath = linkedMapOf<String, String>()
        val slideRels = mutableListOf(
            Triple("rId1", relType("slideLayout"), "../slideLayouts/slideLayout1.xml"),
        )
        var nextRid = 2

        fun registerImage(relPath: String): String? {
            val safeRelPath = runCatching {
                SlideSceneDom.validateSafeRelativeAssetPath(relPath, "media asset", caseDir = caseDir)
            }.getOrNull() ?: return null
            ridByPath[safeRelPath]?.let { return it }
            val bytes = assetBytesByRelPath[safeRelPath]
                ?: assetBytesByRelPath[relPath]
                ?: caseDir?.let { dir -> File(dir, safeRelPath).takeIf { it.isFile }?.readBytes() }
                ?: return null
            val sniffedExt = sniffSupportedImageExt(bytes) ?: return null
            val mediaName = "image${nextRid - 1}.$sniffedExt"
            mediaParts["ppt/media/$mediaName"] = bytes
            val rid = "rId$nextRid"
            slideRels += Triple(rid, relType("image"), "../media/$mediaName")
            ridByPath[safeRelPath] = rid
            nextRid++
            return rid
        }

        val bgRid = spec.bgAssetPath?.let { registerImage(it) }
        val bgXml = if (bgRid != null) {
            "<p:bg><p:bgPr><a:blipFill><a:blip r:embed=\"$bgRid\"/><a:stretch><a:fillRect/></a:stretch></a:blipFill><a:effectLst/></p:bgPr></p:bg>"
        } else {
            "<p:bg><p:bgPr><a:solidFill><a:srgbClr val=\"${SlideSceneDom.normalizeHex(spec.bgColorHex, "FFFFFF")}\"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>"
        }

        val shapeXmlList = mutableListOf<String>()
        var sid = 2
        var textBoxes = 0
        var nativeShapes = 0
        var pictures = 0
        var imageFilledShapes = 0

        for (item in spec.items) {
            when (item) {
                is CompiledImageItem -> {
                    val rid = registerImage(item.assetPath) ?: continue
                    val safeShape = SlideSceneDom.normalizeShapePreset(item.shape)
                    if (safeShape != null) {
                        shapeXmlList += buildShapePicFillXml(sid, item.role, item.boxIn, rid, item.rectRadiusIn, safeShape, item.rotationDeg)
                        imageFilledShapes++
                    } else {
                        shapeXmlList += buildPicXml(sid, item.role, item.boxIn, rid, item.rotationDeg)
                        pictures++
                    }
                    sid++
                }
                is CompiledShapeItem -> {
                    shapeXmlList += buildSolidShapeXml(sid, item)
                    nativeShapes++
                    sid++
                }
                is CompiledTextItem -> {
                    shapeXmlList += buildTextShapeXml(sid, item)
                    textBoxes++
                    sid++
                }
            }
        }

        val slideXml = XML_DECL +
            "<p:sld xmlns:a=\"$A_NS\" xmlns:r=\"$R_NS\" xmlns:p=\"$P_NS\"><p:cSld>$bgXml" +
            "<p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>" +
            shapeXmlList.joinToString("") +
            "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"

        val presentationXml = XML_DECL +
            "<p:presentation xmlns:a=\"$A_NS\" xmlns:r=\"$R_NS\" xmlns:p=\"$P_NS\" saveSubsetFonts=\"1\">" +
            "<p:sldMasterIdLst><p:sldMasterId id=\"2147483648\" r:id=\"rId1\"/></p:sldMasterIdLst>" +
            "<p:sldIdLst><p:sldId id=\"256\" r:id=\"rId2\"/></p:sldIdLst>" +
            "<p:sldSz cx=\"$cx\" cy=\"$cy\"/><p:notesSz cx=\"6858000\" cy=\"9144000\"/>" +
            "<p:defaultTextStyle>${lvl1Xml(18.0)}</p:defaultTextStyle></p:presentation>"

        val xmlParts = linkedMapOf(
            "[Content_Types].xml" to (
                XML_DECL +
                    "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                    "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                    "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                    "<Default Extension=\"png\" ContentType=\"image/png\"/>" +
                    "<Default Extension=\"jpg\" ContentType=\"image/jpeg\"/>" +
                    "<Default Extension=\"jpeg\" ContentType=\"image/jpeg\"/>" +
                    "<Override PartName=\"/ppt/presentation.xml\" ContentType=\"${CT_PRES_PREFIX}presentation.main+xml\"/>" +
                    "<Override PartName=\"/ppt/slides/slide1.xml\" ContentType=\"${CT_PRES_PREFIX}slide+xml\"/>" +
                    "<Override PartName=\"/ppt/slideLayouts/slideLayout1.xml\" ContentType=\"${CT_PRES_PREFIX}slideLayout+xml\"/>" +
                    "<Override PartName=\"/ppt/slideMasters/slideMaster1.xml\" ContentType=\"${CT_PRES_PREFIX}slideMaster+xml\"/>" +
                    "<Override PartName=\"/ppt/theme/theme1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.theme+xml\"/>" +
                    "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>" +
                    "<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>" +
                    "</Types>"
                ),
            "_rels/.rels" to relsXml(
                listOf(
                    Triple("rId1", relType("officeDocument"), "ppt/presentation.xml"),
                    Triple("rId2", "http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties", "docProps/core.xml"),
                    Triple("rId3", relType("extended-properties"), "docProps/app.xml"),
                ),
            ),
            "ppt/presentation.xml" to presentationXml,
            "ppt/_rels/presentation.xml.rels" to relsXml(
                listOf(
                    Triple("rId1", relType("slideMaster"), "slideMasters/slideMaster1.xml"),
                    Triple("rId2", relType("slide"), "slides/slide1.xml"),
                    Triple("rId3", relType("theme"), "theme/theme1.xml"),
                ),
            ),
            "ppt/slideMasters/slideMaster1.xml" to XML_DECL + SLIDE_MASTER_XML,
            "ppt/slideMasters/_rels/slideMaster1.xml.rels" to relsXml(
                listOf(
                    Triple("rId1", relType("slideLayout"), "../slideLayouts/slideLayout1.xml"),
                    Triple("rId2", relType("theme"), "../theme/theme1.xml"),
                ),
            ),
            "ppt/slideLayouts/slideLayout1.xml" to XML_DECL + SLIDE_LAYOUT_XML,
            "ppt/slideLayouts/_rels/slideLayout1.xml.rels" to relsXml(
                listOf(Triple("rId1", relType("slideMaster"), "../slideMasters/slideMaster1.xml")),
            ),
            "ppt/slides/slide1.xml" to slideXml,
            "ppt/slides/_rels/slide1.xml.rels" to relsXml(slideRels),
            "ppt/theme/theme1.xml" to XML_DECL + THEME_XML,
            "docProps/core.xml" to (
                XML_DECL +
                    "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" " +
                    "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:dcterms=\"http://purl.org/dc/terms/\" " +
                    "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">" +
                    "<dcterms:created xsi:type=\"dcterms:W3CDTF\">2026-01-01T00:00:00Z</dcterms:created>" +
                    "<dc:creator>Harmony Creative Studio</dc:creator><cp:lastModifiedBy>Harmony Creative Studio</cp:lastModifiedBy>" +
                    "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">2026-01-01T00:00:00Z</dcterms:modified>" +
                    "<dc:title>${escXml(spec.title)}</dc:title></cp:coreProperties>"
                ),
            "docProps/app.xml" to (
                XML_DECL +
                    "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\">" +
                    "<Application>Microsoft Office PowerPoint</Application><Slides>1</Slides></Properties>"
                ),
        )

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((partName, xmlContent) in xmlParts) {
                zos.putNextEntry(ZipEntry(partName))
                zos.write(xmlContent.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            for ((mediaPath, bytes) in mediaParts) {
                zos.putNextEntry(ZipEntry(mediaPath))
                zos.write(bytes)
                zos.closeEntry()
            }
        }

        return PptxCompileReport(
            pptxBytes = baos.toByteArray(),
            partCount = xmlParts.size + mediaParts.size,
            mediaCount = mediaParts.size,
            textBoxCount = textBoxes,
            nativeShapeCount = nativeShapes,
            pictureCount = pictures,
            imageFilledShapeCount = imageFilledShapes,
            hasImageBackground = bgRid != null,
            warnings = spec.warnings,
        )
    }

    private fun buildTextShapeXml(sid: Int, item: CompiledTextItem): String {
        val anchor = mapAnchor(item.valign)
        val autofit = if (item.fit.equals("shrink", ignoreCase = true)) "<a:normAutofit/>" else ""
        val margins = (item.marginIn + listOf(0.0, 0.0, 0.0, 0.0)).take(4)
        val lIns = SlideSceneDom.inchesToEmu(margins[0])
        val tIns = SlideSceneDom.inchesToEmu(margins[1])
        val rIns = SlideSceneDom.inchesToEmu(margins[2])
        val bIns = SlideSceneDom.inchesToEmu(margins[3])
        val hasArabic = item.rtl ?: containsArabicScript(item.text)
        val rawAlign = item.align.lowercase(Locale.ROOT)
        val algn = when {
            hasArabic && (rawAlign == "l" || rawAlign == "left") -> "r"
            else -> mapAlign(rawAlign)
        }
        val rtlAttr = if (hasArabic) " rtl=\"1\"" else ""
        val langAttr = if (hasArabic) "ar-SA" else "en-US"
        val altLangAttr = if (hasArabic) "en-US" else "ar-SA"

        val baseRun = item.runs.firstOrNull()
        val basePt = baseRun?.pt ?: item.pt
        val baseColor = baseRun?.colorHex ?: item.colorHex
        val baseFont = baseRun?.fontFace ?: item.fontFace
        val baseFontEa = baseRun?.fontFaceEa ?: item.fontFaceEa

        val ppr = StringBuilder("<a:pPr algn=\"$algn\"$rtlAttr>")
        if (item.lineHeightPct > 0.0) {
            ppr.append("<a:lnSpc><a:spcPct val=\"${(item.lineHeightPct * 1000.0).roundToInt()}\"/></a:lnSpc>")
        }
        if (item.spaceBeforePt > 0.0) {
            ppr.append("<a:spcBef><a:spcPts val=\"${(item.spaceBeforePt * 100.0).roundToInt()}\"/></a:spcBef>")
        }
        ppr.append("<a:buNone/>")
        ppr.append("<a:defRPr lang=\"$langAttr\" altLang=\"$altLangAttr\" sz=\"${sz100(basePt)}\">")
        ppr.append("<a:solidFill><a:srgbClr val=\"${SlideSceneDom.normalizeHex(baseColor)}\"/></a:solidFill>")
        ppr.append("<a:latin typeface=\"${escXml(baseFont)}\"/><a:ea typeface=\"${escXml(baseFontEa)}\"/>")
        ppr.append("<a:cs typeface=\"${escXml(baseFont)}\"/></a:defRPr></a:pPr>")

        val runsXml = StringBuilder()
        for (run in item.runs) {
            val runArabic = hasArabic || containsArabicScript(run.text)
            val runLang = if (runArabic) "ar-SA" else "en-US"
            val runAlt = if (runArabic) "en-US" else "ar-SA"
            val rpr = buildRprXml(run.pt, run.colorHex, run.bold, run.italic, run.fontFace, run.fontFaceEa, runLang, runAlt)
            val lines = run.text.split('\n')
            for ((idx, part) in lines.withIndex()) {
                if (idx > 0) runsXml.append("<a:br>$rpr</a:br>")
                val preserve = if (part.firstOrNull()?.isWhitespace() == true || part.lastOrNull()?.isWhitespace() == true) {
                    " xml:space=\"preserve\""
                } else {
                    ""
                }
                runsXml.append("<a:r>$rpr<a:t$preserve>${escXml(part)}</a:t></a:r>")
            }
        }
        val endPara = "<a:endParaRPr lang=\"$langAttr\" altLang=\"$altLangAttr\" sz=\"${sz100(basePt)}\"/>"
        val paraXml = "<a:p>$ppr$runsXml$endPara</a:p>"

        return "<p:sp><p:nvSpPr><p:cNvPr id=\"$sid\" name=\"${escXml(item.role)}\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr>" +
            "<p:spPr>${xfrmXml(item.boxIn, item.rotationDeg)}<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>" +
            "<p:txBody><a:bodyPr wrap=\"square\" lIns=\"$lIns\" tIns=\"$tIns\" rIns=\"$rIns\" bIns=\"$bIns\" anchor=\"$anchor\">$autofit</a:bodyPr>" +
            "<a:lstStyle/>$paraXml</p:txBody></p:sp>"
    }

    private fun buildRprXml(
        pt: Double,
        colorHex: String,
        bold: Boolean,
        italic: Boolean,
        fontFace: String,
        fontFaceEa: String,
        lang: String,
        altLang: String,
    ): String =
        "<a:rPr lang=\"$lang\" altLang=\"$altLang\" sz=\"${sz100(pt)}\" b=\"${if (bold) 1 else 0}\" i=\"${if (italic) 1 else 0}\" dirty=\"0\">" +
            "<a:solidFill><a:srgbClr val=\"${SlideSceneDom.normalizeHex(colorHex)}\"/></a:solidFill>" +
            "<a:latin typeface=\"${escXml(fontFace)}\"/><a:ea typeface=\"${escXml(fontFaceEa)}\"/>" +
            "<a:cs typeface=\"${escXml(fontFace)}\"/></a:rPr>"

    private fun buildPicXml(sid: Int, name: String, box: SlideBboxIn, rid: String, rotationDeg: Double): String =
        "<p:pic><p:nvPicPr><p:cNvPr id=\"$sid\" name=\"${escXml(name)}\"/>" +
            "<p:cNvPicPr><a:picLocks noChangeAspect=\"1\"/></p:cNvPicPr><p:nvPr/></p:nvPicPr>" +
            "<p:blipFill><a:blip r:embed=\"$rid\"/><a:stretch><a:fillRect/></a:stretch></p:blipFill>" +
            "<p:spPr>${xfrmXml(box, rotationDeg)}<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr></p:pic>"

    private fun buildShapePicFillXml(
        sid: Int,
        name: String,
        box: SlideBboxIn,
        rid: String,
        radiusIn: Double,
        prst: String,
        rotationDeg: Double,
    ): String {
        val av = if (prst == "roundRect") "<a:gd name=\"adj\" fmla=\"val ${radiusAdj(radiusIn, box.width, box.height)}\"/>" else ""
        return "<p:sp><p:nvSpPr><p:cNvPr id=\"$sid\" name=\"${escXml(name)}\"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>" +
            "<p:spPr>${xfrmXml(box, rotationDeg)}<a:prstGeom prst=\"${escXml(prst)}\"><a:avLst>$av</a:avLst></a:prstGeom>" +
            "<a:blipFill rotWithShape=\"1\"><a:blip r:embed=\"$rid\"/><a:stretch><a:fillRect/></a:stretch></a:blipFill></p:spPr>" +
            "<p:txBody><a:bodyPr rtlCol=\"0\" anchor=\"ctr\"/><a:lstStyle/><a:p><a:endParaRPr lang=\"en-US\"/></a:p></p:txBody></p:sp>"
    }

    private fun buildSolidShapeXml(sid: Int, item: CompiledShapeItem): String {
        val av = if (item.shape == "roundRect") {
            "<a:gd name=\"adj\" fmla=\"val ${radiusAdj(item.rectRadiusIn, item.boxIn.width, item.boxIn.height)}\"/>"
        } else {
            ""
        }
        val fill = if (item.fillHex != null) {
            "<a:solidFill>${srgbXml(item.fillHex, item.opacity)}</a:solidFill>"
        } else {
            "<a:noFill/>"
        }
        val ln = if (item.borderHex != null && item.borderWidthPt > 0.0) {
            val wEmu = (item.borderWidthPt * 12_700.0).roundToLong()
            "<a:ln w=\"$wEmu\"><a:solidFill>${srgbXml(item.borderHex, item.borderOpacity)}</a:solidFill><a:prstDash val=\"solid\"/></a:ln>"
        } else {
            "<a:ln><a:noFill/></a:ln>"
        }
        return "<p:sp><p:nvSpPr><p:cNvPr id=\"$sid\" name=\"${escXml(item.role)}\"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>" +
            "<p:spPr>${xfrmXml(item.boxIn, item.rotationDeg)}<a:prstGeom prst=\"${escXml(item.shape)}\"><a:avLst>$av</a:avLst></a:prstGeom>$fill$ln</p:spPr>" +
            "<p:txBody><a:bodyPr rtlCol=\"0\" anchor=\"ctr\"/><a:lstStyle/><a:p><a:endParaRPr lang=\"en-US\"/></a:p></p:txBody></p:sp>"
    }

    private fun xfrmXml(box: SlideBboxIn, rotationDeg: Double): String {
        val rotAttr = if (rotationDeg != 0.0) " rot=\"${(rotationDeg * 60_000.0).roundToLong()}\"" else ""
        return "<a:xfrm$rotAttr><a:off x=\"${SlideSceneDom.inchesToEmu(box.x)}\" y=\"${SlideSceneDom.inchesToEmu(box.y)}\"/>" +
            "<a:ext cx=\"${SlideSceneDom.inchesToEmu(box.width)}\" cy=\"${SlideSceneDom.inchesToEmu(box.height)}\"/></a:xfrm>"
    }

    private fun srgbXml(hex: String, opacity: Double): String {
        val op = opacity.coerceIn(0.0, 1.0)
        val alpha = if (op >= 0.9999) "" else "<a:alpha val=\"${(op * 100_000.0).roundToInt()}\"/>"
        return "<a:srgbClr val=\"${SlideSceneDom.normalizeHex(hex)}\">$alpha</a:srgbClr>"
    }

    private fun radiusAdj(radiusIn: Double, wIn: Double, hIn: Double): Int {
        val cx = wIn * SlideSceneDom.EMU_PER_INCH
        val cy = hIn * SlideSceneDom.EMU_PER_INCH
        val denom = max(1.0, min(cx, cy))
        return ((radiusIn * SlideSceneDom.EMU_PER_INCH / denom) * 100_000.0).roundToInt().coerceIn(0, 50_000)
    }

    private fun sz100(pt: Double): Int = (pt * 100.0).roundToInt().coerceAtLeast(100)

    private fun mapAlign(raw: String): String = when (raw.lowercase(Locale.ROOT)) {
        "c", "ctr", "center" -> "ctr"
        "r", "right" -> "r"
        else -> "l"
    }

    private fun mapAnchor(raw: String): String = when (raw.lowercase(Locale.ROOT)) {
        "c", "ctr", "middle", "center" -> "ctr"
        "b", "bottom" -> "b"
        else -> "t"
    }

    internal fun sniffSupportedImageExt(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) {
            return "png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }
        return null
    }

    internal fun escXml(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (ch in s) {
            val code = ch.code
            // Strip XML 1.0 illegal control characters (allow only 0x09 TAB, 0x0A LF, 0x0D CR, >= 0x20, exclude 0xFFFE/0xFFFF)
            if ((code < 0x20 && code != 0x09 && code != 0x0A && code != 0x0D) ||
                code == 0xFFFE ||
                code == 0xFFFF
            ) {
                continue
            }
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun relType(suffix: String): String =
        "http://schemas.openxmlformats.org/officeDocument/2006/relationships/$suffix"

    private fun relsXml(entries: List<Triple<String, String, String>>): String =
        XML_DECL + "<Relationships xmlns=\"$REL_NS\">" +
            entries.joinToString("") { (id, type, target) ->
                "<Relationship Id=\"$id\" Type=\"$type\" Target=\"$target\"/>"
            } + "</Relationships>"

    private fun lvl1Xml(szPt: Double): String =
        "<a:lvl1pPr algn=\"l\" defTabSz=\"914400\" rtl=\"0\" eaLnBrk=\"1\" latinLnBrk=\"0\" hangingPunct=\"1\">" +
            "<a:defRPr sz=\"${sz100(szPt)}\"><a:solidFill><a:schemeClr val=\"tx1\"/></a:solidFill>" +
            "<a:latin typeface=\"+mj-lt\"/><a:ea typeface=\"+mj-ea\"/><a:cs typeface=\"+mj-cs\"/></a:defRPr></a:lvl1pPr>"

    private val THEME_XML =
        "<a:theme xmlns:a=\"$A_NS\" name=\"Office Theme\"><a:themeElements>" +
            "<a:clrScheme name=\"Office\"><a:dk1><a:sysClr val=\"windowText\" lastClr=\"000000\"/></a:dk1>" +
            "<a:lt1><a:sysClr val=\"window\" lastClr=\"FFFFFF\"/></a:lt1><a:dk2><a:srgbClr val=\"44546A\"/></a:dk2>" +
            "<a:lt2><a:srgbClr val=\"E7E6E6\"/></a:lt2><a:accent1><a:srgbClr val=\"4472C4\"/></a:accent1>" +
            "<a:accent2><a:srgbClr val=\"ED7D31\"/></a:accent2><a:accent3><a:srgbClr val=\"A5A5A5\"/></a:accent3>" +
            "<a:accent4><a:srgbClr val=\"FFC000\"/></a:accent4><a:accent5><a:srgbClr val=\"5B9BD5\"/></a:accent5>" +
            "<a:accent6><a:srgbClr val=\"70AD47\"/></a:accent6><a:hlink><a:srgbClr val=\"0563C1\"/></a:hlink>" +
            "<a:folHlink><a:srgbClr val=\"954F72\"/></a:folHlink></a:clrScheme>" +
            "<a:fontScheme name=\"Office\"><a:majorFont><a:latin typeface=\"Calibri Light\"/><a:ea typeface=\"\"/><a:cs typeface=\"\"/></a:majorFont>" +
            "<a:minorFont><a:latin typeface=\"Calibri\"/><a:ea typeface=\"\"/><a:cs typeface=\"\"/></a:minorFont></a:fontScheme>" +
            "<a:fmtScheme name=\"Office\">" +
            "<a:fillStyleLst><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:fillStyleLst>" +
            "<a:lnStyleLst><a:ln w=\"6350\" cap=\"flat\" cmpd=\"sng\" algn=\"ctr\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:prstDash val=\"solid\"/><a:miter lim=\"800000\"/></a:ln>" +
            "<a:ln w=\"12700\" cap=\"flat\" cmpd=\"sng\" algn=\"ctr\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:prstDash val=\"solid\"/><a:miter lim=\"800000\"/></a:ln>" +
            "<a:ln w=\"19050\" cap=\"flat\" cmpd=\"sng\" algn=\"ctr\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:prstDash val=\"solid\"/><a:miter lim=\"800000\"/></a:ln></a:lnStyleLst>" +
            "<a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst>" +
            "<a:bgFillStyleLst><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:bgFillStyleLst>" +
            "</a:fmtScheme></a:themeElements><a:objectDefaults/><a:extraClrSchemeLst/></a:theme>"

    private val SLIDE_MASTER_XML =
        "<p:sldMaster xmlns:a=\"$A_NS\" xmlns:r=\"$R_NS\" xmlns:p=\"$P_NS\"><p:cSld>" +
            "<p:bg><p:bgPr><a:solidFill><a:srgbClr val=\"FFFFFF\"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>" +
            "<p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>" +
            "</p:spTree></p:cSld>" +
            "<p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" accent3=\"accent3\" " +
            "accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/>" +
            "<p:sldLayoutIdLst><p:sldLayoutId id=\"2147483649\" r:id=\"rId1\"/></p:sldLayoutIdLst>" +
            "<p:txStyles><p:titleStyle>${lvl1Xml(44.0)}</p:titleStyle><p:bodyStyle>${lvl1Xml(24.0)}</p:bodyStyle>" +
            "<p:otherStyle>${lvl1Xml(18.0)}</p:otherStyle></p:txStyles></p:sldMaster>"

    private val SLIDE_LAYOUT_XML =
        "<p:sldLayout xmlns:a=\"$A_NS\" xmlns:r=\"$R_NS\" xmlns:p=\"$P_NS\" type=\"blank\" preserve=\"1\">" +
            "<p:cSld name=\"Blank\"><p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>" +
            "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>"
}
