// SPDX-License-Identifier: Apache-2.0
// Clean-room pure-Kotlin PowerPoint (.pptx) OOXML engine inspired by iOfficeAI/OfficeCLI (Apache-2.0).
package com.harmony.qwen4.office

import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.IOException
import java.util.Locale

data class PptxSlideInput(
    val title: String,
    val bullets: List<String> = emptyList(),
    val body: String = "",
    val notes: String = "",
    val backgroundHex: String? = null,
    val rtl: Boolean? = null,
)

data class PptxShapeInfo(
    val index: Int,
    val id: Int,
    val name: String,
    val path: String,
    val text: String,
    val paragraphs: List<String>,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("index", index)
        put("id", id)
        put("name", name)
        put("path", path)
        put("text", text)
        put("paragraphs", JSONArray(paragraphs))
    }
}

/**
 * Pure-Kotlin OOXML PowerPoint (`.pptx`) engine supporting L1 inspection/slide-read/notes-read/query
 * and L2 multi-slide creation (16:9 widescreen, titles, bullets, speaker notes, Arabic RTL),
 * adding/updating/removing slides on existing decks, and cross-run search/replace.
 */
object PptxEngine {

    const val P_NS = "http://schemas.openxmlformats.org/presentationml/2006/main"
    const val A_NS = "http://schemas.openxmlformats.org/drawingml/2006/main"
    private const val CT_PRES_PREFIX = "application/vnd.openxmlformats-officedocument.presentationml."
    private const val REL_TYPE_SLIDE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide"
    private const val REL_TYPE_SLIDE_LAYOUT = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout"
    private const val REL_TYPE_SLIDE_MASTER = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster"
    private const val REL_TYPE_THEME = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme"
    private const val REL_TYPE_NOTES_SLIDE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide"
    private const val REL_TYPE_NOTES_MASTER = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesMaster"

    private const val DEFAULT_SLIDE_CX = 12192000L // 13.333 in (16:9)
    private const val DEFAULT_SLIDE_CY = 6858000L  // 7.5 in (16:9)
    private val SLIDE_NUM_RE = Regex("^ppt/slides/slide(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
    private val NOTES_NUM_RE = Regex("^ppt/notesSlides/notesSlide(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
    private val HEX_COLOR_RE = Regex("^[0-9A-Fa-f]{6}$")

    // ---- L2 Create ----

    fun create(
        outFile: File,
        title: String = "",
        slides: List<PptxSlideInput> = emptyList(),
        backgroundHex: String = "FFFFFF",
        titleColorHex: String = "0F172A",
        bodyColorHex: String = "334155",
        accentHex: String = "2563EB",
        rtl: Boolean? = null,
        creator: String = "Harmony Office",
    ): Long {
        val effectiveSlides = if (slides.isEmpty()) {
            listOf(PptxSlideInput(title = title.ifBlank { "Untitled Presentation" }))
        } else {
            slides
        }
        val bgDefault = normalizeHex(backgroundHex, "FFFFFF")
        val titleColor = normalizeHex(titleColorHex, "0F172A")
        val bodyColor = normalizeHex(bodyColorHex, "334155")
        val accentColor = normalizeHex(accentHex, "2563EB")
        val anyNotes = effectiveSlides.any { it.notes.isNotBlank() }

        val entries = LinkedHashMap<String, ByteArray>()
        val presRels = mutableListOf(
            Triple("rId1", REL_TYPE_SLIDE_MASTER, "slideMasters/slideMaster1.xml"),
            Triple("rId2", REL_TYPE_THEME, "theme/theme1.xml"),
        )
        var nextPresRid = 3
        if (anyNotes) {
            presRels += Triple("rId$nextPresRid", REL_TYPE_NOTES_MASTER, "notesMasters/notesMaster1.xml")
            nextPresRid++
        }

        val sldIdLstXml = StringBuilder()
        val ctOverrides = StringBuilder()

        effectiveSlides.forEachIndexed { idx, sInput ->
            val slideNum = idx + 1
            val sldId = 256 + idx
            val rId = "rId$nextPresRid"
            nextPresRid++
            presRels += Triple(rId, REL_TYPE_SLIDE, "slides/slide$slideNum.xml")
            sldIdLstXml.append("<p:sldId id=\"").append(sldId).append("\" r:id=\"").append(rId).append("\"/>")
            ctOverrides.append("<Override PartName=\"/ppt/slides/slide$slideNum.xml\" ContentType=\"${CT_PRES_PREFIX}slide+xml\"/>")

            val slideRels = mutableListOf(
                Triple("rId1", REL_TYPE_SLIDE_LAYOUT, "../slideLayouts/slideLayout1.xml"),
            )
            if (sInput.notes.isNotBlank()) {
                slideRels += Triple("rId2", REL_TYPE_NOTES_SLIDE, "../notesSlides/notesSlide$slideNum.xml")
                ctOverrides.append("<Override PartName=\"/ppt/notesSlides/notesSlide$slideNum.xml\" ContentType=\"${CT_PRES_PREFIX}notesSlide+xml\"/>")
                val notesRtl = sInput.rtl ?: rtl ?: OfficePackageSecurity.containsArabicScript(sInput.notes)
                entries["ppt/notesSlides/notesSlide$slideNum.xml"] =
                    buildNotesSlideXml(sInput.notes, notesRtl).toByteArray(Charsets.UTF_8)
                entries["ppt/notesSlides/_rels/notesSlide$slideNum.xml.rels"] = OfficePackageSecurity.relsXml(
                    listOf(
                        Triple("rId1", REL_TYPE_NOTES_MASTER, "../notesMasters/notesMaster1.xml"),
                        Triple("rId2", REL_TYPE_SLIDE, "../slides/slide$slideNum.xml"),
                    ),
                ).toByteArray(Charsets.UTF_8)
            }

            val slideXml = buildSlideXml(
                slide = sInput,
                defaultBgHex = bgDefault,
                titleColorHex = titleColor,
                bodyColorHex = bodyColor,
                accentHex = accentColor,
                defaultRtl = rtl,
            )
            entries["ppt/slides/slide$slideNum.xml"] = slideXml.toByteArray(Charsets.UTF_8)
            entries["ppt/slides/_rels/slide$slideNum.xml.rels"] = OfficePackageSecurity.relsXml(slideRels).toByteArray(Charsets.UTF_8)
        }

        if (anyNotes) {
            ctOverrides.append("<Override PartName=\"/ppt/notesMasters/notesMaster1.xml\" ContentType=\"${CT_PRES_PREFIX}notesMaster+xml\"/>")
            entries["ppt/notesMasters/notesMaster1.xml"] = (OfficePackageSecurity.XML_DECL + NOTES_MASTER_XML).toByteArray(Charsets.UTF_8)
            entries["ppt/notesMasters/_rels/notesMaster1.xml.rels"] = OfficePackageSecurity.relsXml(
                listOf(Triple("rId1", REL_TYPE_THEME, "../theme/theme1.xml")),
            ).toByteArray(Charsets.UTF_8)
        }

        val notesMasterLstXml = if (anyNotes) {
            "<p:notesMasterIdLst><p:notesMasterId r:id=\"rId3\"/></p:notesMasterIdLst>"
        } else {
            ""
        }

        val presentationXml = OfficePackageSecurity.XML_DECL +
            "<p:presentation xmlns:a=\"$A_NS\" xmlns:r=\"${OfficePackageSecurity.DOC_REL_NS}\" xmlns:p=\"$P_NS\" saveSubsetFonts=\"1\">" +
            "<p:sldMasterIdLst><p:sldMasterId id=\"2147483648\" r:id=\"rId1\"/></p:sldMasterIdLst>" +
            notesMasterLstXml +
            "<p:sldIdLst>$sldIdLstXml</p:sldIdLst>" +
            "<p:sldSz cx=\"$DEFAULT_SLIDE_CX\" cy=\"$DEFAULT_SLIDE_CY\"/>" +
            "<p:notesSz cx=\"6858000\" cy=\"9144000\"/>" +
            "</p:presentation>"

        val contentTypesXml = OfficePackageSecurity.XML_DECL +
            "<Types xmlns=\"${OfficePackageSecurity.CT_NS}\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Override PartName=\"/ppt/presentation.xml\" ContentType=\"${CT_PRES_PREFIX}presentation.main+xml\"/>" +
            "<Override PartName=\"/ppt/slideMasters/slideMaster1.xml\" ContentType=\"${CT_PRES_PREFIX}slideMaster+xml\"/>" +
            "<Override PartName=\"/ppt/slideLayouts/slideLayout1.xml\" ContentType=\"${CT_PRES_PREFIX}slideLayout+xml\"/>" +
            "<Override PartName=\"/ppt/theme/theme1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.theme+xml\"/>" +
            ctOverrides.toString() +
            "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>" +
            "<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>" +
            "</Types>"

        val ordered = LinkedHashMap<String, ByteArray>()
        ordered["[Content_Types].xml"] = contentTypesXml.toByteArray(Charsets.UTF_8)
        ordered["_rels/.rels"] = OfficePackageSecurity.relsXml(
            listOf(
                Triple("rId1", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument", "ppt/presentation.xml"),
                Triple("rId2", "http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties", "docProps/core.xml"),
                Triple("rId3", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties", "docProps/app.xml"),
            ),
        ).toByteArray(Charsets.UTF_8)
        ordered["ppt/presentation.xml"] = presentationXml.toByteArray(Charsets.UTF_8)
        ordered["ppt/_rels/presentation.xml.rels"] = OfficePackageSecurity.relsXml(presRels).toByteArray(Charsets.UTF_8)
        ordered["ppt/slideMasters/slideMaster1.xml"] = (OfficePackageSecurity.XML_DECL + SLIDE_MASTER_XML).toByteArray(Charsets.UTF_8)
        ordered["ppt/slideMasters/_rels/slideMaster1.xml.rels"] = OfficePackageSecurity.relsXml(
            listOf(
                Triple("rId1", REL_TYPE_SLIDE_LAYOUT, "../slideLayouts/slideLayout1.xml"),
                Triple("rId2", REL_TYPE_THEME, "../theme/theme1.xml"),
            ),
        ).toByteArray(Charsets.UTF_8)
        ordered["ppt/slideLayouts/slideLayout1.xml"] = (OfficePackageSecurity.XML_DECL + SLIDE_LAYOUT_XML).toByteArray(Charsets.UTF_8)
        ordered["ppt/slideLayouts/_rels/slideLayout1.xml.rels"] = OfficePackageSecurity.relsXml(
            listOf(Triple("rId1", REL_TYPE_SLIDE_MASTER, "../slideMasters/slideMaster1.xml")),
        ).toByteArray(Charsets.UTF_8)
        ordered["ppt/theme/theme1.xml"] = (OfficePackageSecurity.XML_DECL + THEME_XML).toByteArray(Charsets.UTF_8)
        ordered.putAll(entries)
        ordered["docProps/core.xml"] = OfficePackageSecurity.corePropsXml(
            title.ifBlank { effectiveSlides.first().title.ifBlank { outFile.nameWithoutExtension } },
            creator,
        ).toByteArray(Charsets.UTF_8)
        ordered["docProps/app.xml"] = (
            OfficePackageSecurity.XML_DECL +
                "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\">" +
                "<Application>Harmony Office Engine</Application><Slides>${effectiveSlides.size}</Slides></Properties>"
            ).toByteArray(Charsets.UTF_8)

        return OfficePackageSecurity.writeZipAtomically(outFile, ordered)
    }

    // ---- L1 Inspect, Read & Query ----

    private data class ResolvedSlide(
        val slideNumber: Int, // 1-based presentation order
        val partPath: String,
        val bytes: ByteArray,
        val notesPartPath: String?,
        val notesBytes: ByteArray?,
    )

    fun inspect(file: File): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val slides = resolveOrderedSlides(entries)
        val slidesArr = JSONArray()
        val outline = StringBuilder()
        outline.appendLine("Presentation: ${file.name} (${slides.size} ${if (slides.size == 1) "slide" else "slides"})")

        for (sl in slides) {
            val shapes = extractSlideShapes(sl.slideNumber, sl.bytes)
            val notesText = sl.notesBytes?.let { extractNotesText(it) }.orEmpty()
            val title = shapes.firstOrNull { it.text.isNotBlank() }?.paragraphs?.firstOrNull().orEmpty()
            slidesArr.put(
                JSONObject().apply {
                    put("slide", sl.slideNumber)
                    put("path", "/slide[${sl.slideNumber}]")
                    put("title", title)
                    put("shape_count", shapes.size)
                    put("has_notes", notesText.isNotBlank())
                    if (notesText.isNotBlank()) put("notes_preview", notesText.take(120))
                },
            )
            outline.appendLine("  /slide[${sl.slideNumber}]: ${title.ifBlank { "(untitled)" }} (${shapes.size} shapes${if (notesText.isNotBlank()) ", +notes" else ""})")
        }

        return JSONObject().apply {
            put("file", file.name)
            put("format", "pptx")
            put("slide_count", slides.size)
            put("slides", slidesArr)
            put("outline", outline.toString().trimEnd())
        }
    }

    /**
     * Returns genuine presentation numeric statistics distinct from [inspect] outline.
     */
    fun stats(file: File): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val slides = resolveOrderedSlides(entries)
        var totalShapes = 0
        var slidesWithNotes = 0
        var wordCount = 0
        var charCount = 0
        var notesWordCount = 0
        val wordSplit = Regex("\\s+")

        for (sl in slides) {
            val shapes = extractSlideShapes(sl.slideNumber, sl.bytes)
            totalShapes += shapes.size
            for (sh in shapes) {
                val t = sh.text.trim()
                if (t.isNotEmpty()) {
                    charCount += t.length
                    wordCount += t.split(wordSplit).count { it.isNotEmpty() }
                }
            }
            val notesText = sl.notesBytes?.let { extractNotesText(it) }.orEmpty().trim()
            if (notesText.isNotEmpty()) {
                slidesWithNotes++
                notesWordCount += notesText.split(wordSplit).count { it.isNotEmpty() }
            }
        }
        val avgWords = if (slides.isNotEmpty()) wordCount.toDouble() / slides.size.toDouble() else 0.0

        return JSONObject().apply {
            put("file", file.name)
            put("format", "pptx")
            put("mode", "stats")
            put("slide_count", slides.size)
            put("total_shapes", totalShapes)
            put("slides_with_notes", slidesWithNotes)
            put("word_count", wordCount)
            put("char_count", charCount)
            put("notes_word_count", notesWordCount)
            put("avg_words_per_slide", String.format(java.util.Locale.US, "%.2f", avgWords).toDouble())
        }
    }

    fun readSlide(file: File, slideNumber: Int): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val slides = resolveOrderedSlides(entries)
        val target = slides.getOrNull(slideNumber - 1)
            ?: throw IllegalArgumentException("Slide $slideNumber out of range (1..${slides.size})")
        return buildSlideReadJson(file.name, target)
    }

    fun readDeck(
        file: File,
        startSlide: Int = 1,
        endSlide: Int? = null,
    ): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val slides = resolveOrderedSlides(entries)
        val lo = startSlide.coerceAtLeast(1)
        val hi = (endSlide ?: slides.size).coerceAtMost(slides.size)

        val arr = JSONArray()
        val mdSb = StringBuilder()
        for (i in lo..hi) {
            val sl = slides[i - 1]
            val obj = buildSlideReadJson(file.name, sl)
            arr.put(obj)
            mdSb.appendLine("## Slide $i")
            val shapes = obj.getJSONArray("shapes")
            for (sIdx in 0 until shapes.length()) {
                val txt = shapes.getJSONObject(sIdx).optString("text", "").trim()
                if (txt.isNotEmpty()) mdSb.appendLine(txt)
            }
            val notes = obj.optString("notes", "").trim()
            if (notes.isNotEmpty()) {
                mdSb.appendLine("> Notes: $notes")
            }
            mdSb.appendLine()
        }

        return JSONObject().apply {
            put("file", file.name)
            put("format", "pptx")
            put("total_slides", slides.size)
            put("slides", arr)
            put("markdown", mdSb.toString().trim())
        }
    }

    fun query(file: File, textContains: String): JSONArray {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val slides = resolveOrderedSlides(entries)
        val needle = textContains.trim()
        val hits = JSONArray()
        for (sl in slides) {
            for (sh in extractSlideShapes(sl.slideNumber, sl.bytes)) {
                if (needle.isEmpty() || sh.text.contains(needle, ignoreCase = true)) {
                    hits.put(sh.toJson().put("slide", sl.slideNumber))
                }
            }
            val notes = sl.notesBytes?.let { extractNotesText(it) }.orEmpty()
            if (notes.isNotBlank() && (needle.isEmpty() || notes.contains(needle, ignoreCase = true))) {
                hits.put(
                    JSONObject()
                        .put("slide", sl.slideNumber)
                        .put("path", "/slide[${sl.slideNumber}]/notes")
                        .put("type", "notes")
                        .put("text", notes),
                )
            }
        }
        return hits
    }

    // ---- L2 Edit Operations ----

    fun addSlide(
        file: File,
        slide: PptxSlideInput,
        insertAfterSlide: Int? = null,
    ): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val presEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "ppt/presentation.xml")
            ?: throw IOException("PPTX archive '${file.name}' is missing ppt/presentation.xml")
        val presDoc = OfficePackageSecurity.parseXmlDomSafe(presEntry.value)

        val presRelsEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "ppt/_rels/presentation.xml.rels")
            ?: throw IOException("PPTX archive '${file.name}' is missing ppt/_rels/presentation.xml.rels")
        val presRelsDoc = OfficePackageSecurity.parseXmlDomSafe(presRelsEntry.value)

        val maxSlideFileNum = entries.keys.mapNotNull { SLIDE_NUM_RE.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: 0
        val newFileNum = maxSlideFileNum + 1
        val newSlidePath = "ppt/slides/slide$newFileNum.xml"
        val newSlideRelsPath = "ppt/slides/_rels/slide$newFileNum.xml.rels"

        // Inherit an existing slideLayout from the deck so relationships never break
        val layoutPart = entries.keys.firstOrNull {
            it.startsWith("ppt/slideLayouts/", ignoreCase = true) && it.endsWith(".xml", ignoreCase = true) && "/_rels/" !in it
        } ?: "ppt/slideLayouts/slideLayout1.xml"
        val layoutRelTarget = "../slideLayouts/${layoutPart.substringAfterLast('/')}"

        val slideRels = mutableListOf(Triple("rId1", REL_TYPE_SLIDE_LAYOUT, layoutRelTarget))
        if (slide.notes.isNotBlank()) {
            val notesPath = attachNewNotesPart(entries, presDoc, presRelsDoc, newSlidePath, slide.notes, slide.rtl)
            val notesRelTarget = "../notesSlides/${notesPath.substringAfterLast('/')}"
            slideRels += Triple("rId2", REL_TYPE_NOTES_SLIDE, notesRelTarget)
        }

        val slideXml = buildSlideXml(
            slide = slide,
            defaultBgHex = "FFFFFF",
            titleColorHex = "0F172A",
            bodyColorHex = "334155",
            accentHex = "2563EB",
            defaultRtl = slide.rtl,
        )
        entries[newSlidePath] = slideXml.toByteArray(Charsets.UTF_8)
        entries[newSlideRelsPath] = OfficePackageSecurity.relsXml(slideRels).toByteArray(Charsets.UTF_8)
        ensureContentTypeOverride(entries, "/$newSlidePath", "${CT_PRES_PREFIX}slide+xml")

        // Register relationship in ppt/_rels/presentation.xml.rels
        val newRelId = allocateNextRelId(presRelsDoc)
        val relEl = presRelsDoc.createElementNS(OfficePackageSecurity.REL_NS, "Relationship")
        relEl.setAttribute("Id", newRelId)
        relEl.setAttribute("Type", REL_TYPE_SLIDE)
        relEl.setAttribute("Target", "slides/slide$newFileNum.xml")
        presRelsDoc.documentElement.appendChild(relEl)
        entries[presRelsEntry.key] = OfficePackageSecurity.serializeXmlDom(presRelsDoc)

        // Insert into <p:sldIdLst>
        val sldIdLst = presDoc.getElementsByTagNameNS(P_NS, "sldIdLst").let {
            if (it.length > 0) it.item(0) as Element
            else presDoc.createElementNS(P_NS, "p:sldIdLst").also { el -> presDoc.documentElement.appendChild(el) }
        }
        val existingSldIds = directChildElements(sldIdLst, P_NS, "sldId")
        val maxSldId = existingSldIds.mapNotNull { it.getAttribute("id").toIntOrNull() }.maxOrNull() ?: 255
        val newSldIdEl = presDoc.createElementNS(P_NS, "p:sldId")
        newSldIdEl.setAttribute("id", (maxSldId + 1).toString())
        newSldIdEl.setAttributeNS(OfficePackageSecurity.DOC_REL_NS, "r:id", newRelId)

        val newOrderPos: Int
        if (insertAfterSlide != null && insertAfterSlide in 0 until existingSldIds.size) {
            sldIdLst.insertBefore(newSldIdEl, existingSldIds[insertAfterSlide])
            newOrderPos = insertAfterSlide + 1
        } else {
            sldIdLst.appendChild(newSldIdEl)
            newOrderPos = existingSldIds.size + 1
        }
        entries[presEntry.key] = OfficePackageSecurity.serializeXmlDom(presDoc)

        OfficePackageSecurity.writeZipAtomically(file, entries)
        return JSONObject().apply {
            put("file", file.name)
            put("slide", newOrderPos)
            put("path", "/slide[$newOrderPos]")
            put("total_slides", existingSldIds.size + 1)
            put("title", slide.title)
        }
    }

    fun updateSlide(
        file: File,
        slideNumber: Int,
        title: String? = null,
        bullets: List<String>? = null,
        shapeIndex: Int? = null,
        text: String? = null,
        notes: String? = null,
        rtl: Boolean? = null,
    ): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val slides = resolveOrderedSlides(entries)
        val target = slides.getOrNull(slideNumber - 1)
            ?: throw IllegalArgumentException("Slide $slideNumber out of range (1..${slides.size})")

        var slideModified = false
        val slideDoc = OfficePackageSecurity.parseXmlDomSafe(target.bytes)
        val textShapes = collectTextShapeElements(slideDoc)
        val spTextShapes = textShapes.filter { it.namespaceURI == P_NS && it.localName == "sp" }
        val fallbackTxShapes by lazy { collectAllTxBodyShapeElements(slideDoc) }

        if (shapeIndex != null && text != null) {
            val targetEl = textShapes.getOrNull(shapeIndex - 1)
                ?: throw IllegalArgumentException("Shape index $shapeIndex out of range (1..${textShapes.size})")
            val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            if (targetEl.namespaceURI == A_NS && targetEl.localName == "tbl") {
                replaceTableText(slideDoc, targetEl, lines, rtl = rtl)
            } else {
                replaceShapeParagraphs(slideDoc, targetEl, lines, isBullet = false, rtl = rtl)
            }
            slideModified = true
        } else {
            val resolvedTitleShape = spTextShapes.firstOrNull() ?: fallbackTxShapes.firstOrNull()
            fun resolveBodyShape(): Element? {
                spTextShapes.getOrNull(1)?.let { return it }
                val allTx = fallbackTxShapes
                val titleIdx = if (resolvedTitleShape != null) allTx.indexOfFirst { it === resolvedTitleShape } else -1
                if (titleIdx >= 0) {
                    allTx.getOrNull(titleIdx + 1)?.let { return it }
                }
                return allTx.getOrNull(1)?.takeIf { it !== resolvedTitleShape }
            }

            if (title != null) {
                val titleShape = resolvedTitleShape
                    ?: throw IllegalArgumentException("Slide $slideNumber has no editable text shapes")
                replaceShapeParagraphs(slideDoc, titleShape, listOf(title), isBullet = false, rtl = rtl)
                slideModified = true
            }
            if (bullets != null) {
                val bodyShape = resolveBodyShape()
                if (bodyShape != null) {
                    replaceShapeParagraphs(slideDoc, bodyShape, bullets, isBullet = true, rtl = rtl)
                } else {
                    // Add a new body text shape to spTree if slide only had a title shape
                    val spTree = slideDoc.getElementsByTagNameNS(P_NS, "spTree").item(0) as? Element
                    if (spTree != null) {
                        val bodyFragment = buildBodyShapeXml(
                            shapeId = allocateNextShapeId(slideDoc),
                            lines = bullets,
                            isBullets = true,
                            colorHex = "334155",
                            rtl = rtl,
                        )
                        val fragDoc = OfficePackageSecurity.parseXmlDomSafe(
                            (OfficePackageSecurity.XML_DECL + "<wrap xmlns:p=\"$P_NS\" xmlns:a=\"$A_NS\" xmlns:r=\"${OfficePackageSecurity.DOC_REL_NS}\">$bodyFragment</wrap>")
                                .toByteArray(Charsets.UTF_8),
                        )
                        val imported = slideDoc.importNode(fragDoc.documentElement.firstChild, true)
                        spTree.appendChild(imported)
                    }
                }
                slideModified = true
            }
            if (text != null && title == null && bullets == null) {
                val bodyOrFirst = resolveBodyShape() ?: resolvedTitleShape
                    ?: throw IllegalArgumentException("Slide $slideNumber has no editable text shapes")
                replaceShapeParagraphs(slideDoc, bodyOrFirst, text.split('\n'), isBullet = false, rtl = rtl)
                slideModified = true
            }
        }

        if (slideModified) {
            entries[target.partPath] = OfficePackageSecurity.serializeXmlDom(slideDoc)
        }

        if (notes != null) {
            if (target.notesPartPath != null && target.notesBytes != null) {
                val notesRtl = rtl ?: OfficePackageSecurity.containsArabicScript(notes)
                entries[target.notesPartPath] = buildNotesSlideXml(notes, notesRtl).toByteArray(Charsets.UTF_8)
            } else {
                val presEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "ppt/presentation.xml")
                    ?: throw IOException("Missing ppt/presentation.xml")
                val presRelsEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "ppt/_rels/presentation.xml.rels")
                    ?: throw IOException("Missing ppt/_rels/presentation.xml.rels")
                val presDoc = OfficePackageSecurity.parseXmlDomSafe(presEntry.value)
                val presRelsDoc = OfficePackageSecurity.parseXmlDomSafe(presRelsEntry.value)
                val notesPath = attachNewNotesPart(entries, presDoc, presRelsDoc, target.partPath, notes, rtl)
                entries[presEntry.key] = OfficePackageSecurity.serializeXmlDom(presDoc)
                entries[presRelsEntry.key] = OfficePackageSecurity.serializeXmlDom(presRelsDoc)

                // Link notesSlide from slide's .rels
                val slideRelsPath = relsPathForPart(target.partPath)
                val slideRelsEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, slideRelsPath)
                val slideRelsDoc = if (slideRelsEntry != null) {
                    OfficePackageSecurity.parseXmlDomSafe(slideRelsEntry.value)
                } else {
                    OfficePackageSecurity.parseXmlDomSafe(
                        (OfficePackageSecurity.XML_DECL + "<Relationships xmlns=\"${OfficePackageSecurity.REL_NS}\"/>").toByteArray(Charsets.UTF_8),
                    )
                }
                val rId = allocateNextRelId(slideRelsDoc)
                val rEl = slideRelsDoc.createElementNS(OfficePackageSecurity.REL_NS, "Relationship")
                rEl.setAttribute("Id", rId)
                rEl.setAttribute("Type", REL_TYPE_NOTES_SLIDE)
                rEl.setAttribute("Target", "../notesSlides/${notesPath.substringAfterLast('/')}")
                slideRelsDoc.documentElement.appendChild(rEl)
                entries[slideRelsEntry?.key ?: slideRelsPath] = OfficePackageSecurity.serializeXmlDom(slideRelsDoc)
            }
        }

        OfficePackageSecurity.writeZipAtomically(file, entries)
        return JSONObject().apply {
            put("file", file.name)
            put("slide", slideNumber)
            put("path", "/slide[$slideNumber]")
            put("updated", true)
        }
    }

    fun removeSlide(file: File, slideNumber: Int): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val slides = resolveOrderedSlides(entries)
        if (slides.size <= 1) {
            throw IllegalArgumentException("Cannot remove the only remaining slide in '${file.name}'")
        }
        val target = slides.getOrNull(slideNumber - 1)
            ?: throw IllegalArgumentException("Slide $slideNumber out of range (1..${slides.size})")

        val presEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "ppt/presentation.xml")
            ?: throw IOException("Missing ppt/presentation.xml")
        val presRelsEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "ppt/_rels/presentation.xml.rels")
            ?: throw IOException("Missing ppt/_rels/presentation.xml.rels")
        val presDoc = OfficePackageSecurity.parseXmlDomSafe(presEntry.value)
        val presRelsDoc = OfficePackageSecurity.parseXmlDomSafe(presRelsEntry.value)

        // Find matching rId in presentation.xml.rels
        var removedRid: String? = null
        val relNodes = presRelsDoc.getElementsByTagNameNS(OfficePackageSecurity.REL_NS, "Relationship")
        for (i in 0 until relNodes.length) {
            val el = relNodes.item(i) as? Element ?: continue
            val resolved = OfficePackageSecurity.resolveRelationshipTarget(presRelsEntry.key, el.getAttribute("Target"))
            if (resolved.equals(target.partPath, ignoreCase = true)) {
                removedRid = el.getAttribute("Id")
                el.parentNode.removeChild(el)
                break
            }
        }

        // Remove matching <p:sldId>
        val sldIdLst = presDoc.getElementsByTagNameNS(P_NS, "sldIdLst").item(0) as? Element
        if (sldIdLst != null && removedRid != null) {
            for (el in directChildElements(sldIdLst, P_NS, "sldId")) {
                val rid = el.getAttributeNS(OfficePackageSecurity.DOC_REL_NS, "id").ifBlank { el.getAttribute("r:id") }
                if (rid == removedRid) {
                    sldIdLst.removeChild(el)
                    break
                }
            }
        }

        entries[presEntry.key] = OfficePackageSecurity.serializeXmlDom(presDoc)
        entries[presRelsEntry.key] = OfficePackageSecurity.serializeXmlDom(presRelsDoc)
        removeEntryIgnoreCase(entries, target.partPath)
        removeEntryIgnoreCase(entries, relsPathForPart(target.partPath))
        removeContentTypeOverride(entries, "/${target.partPath}")
        if (target.notesPartPath != null) {
            removeEntryIgnoreCase(entries, target.notesPartPath)
            removeEntryIgnoreCase(entries, relsPathForPart(target.notesPartPath))
            removeContentTypeOverride(entries, "/${target.notesPartPath}")
        }

        OfficePackageSecurity.writeZipAtomically(file, entries)
        return JSONObject().apply {
            put("file", file.name)
            put("removed_slide", slideNumber)
            put("remaining_slides", slides.size - 1)
        }
    }

    fun searchReplace(
        file: File,
        find: String,
        replace: String,
        slideNumber: Int? = null,
        caseSensitive: Boolean = true,
    ): JSONObject {
        require(find.isNotEmpty()) { "Search string 'find' must not be empty" }
        val entries = OfficePackageSecurity.readZipSafely(file)
        val slides = resolveOrderedSlides(entries)
        val targets = if (slideNumber != null) {
            val sl = slides.getOrNull(slideNumber - 1)
                ?: throw IllegalArgumentException("Slide $slideNumber out of range (1..${slides.size})")
            listOf(sl)
        } else {
            slides
        }

        var matched = 0
        val affected = LinkedHashSet<String>()
        var anyModified = false

        for (sl in targets) {
            val sDoc = OfficePackageSecurity.parseXmlDomSafe(sl.bytes)
            val sCount = searchReplaceDrawingParagraphs(sDoc, find, replace, caseSensitive)
            if (sCount > 0) {
                matched += sCount
                affected += "/slide[${sl.slideNumber}]"
                entries[sl.partPath] = OfficePackageSecurity.serializeXmlDom(sDoc)
                anyModified = true
            }
            if (sl.notesPartPath != null && sl.notesBytes != null) {
                val nDoc = OfficePackageSecurity.parseXmlDomSafe(sl.notesBytes)
                val nCount = searchReplaceDrawingParagraphs(nDoc, find, replace, caseSensitive)
                if (nCount > 0) {
                    matched += nCount
                    affected += "/slide[${sl.slideNumber}]/notes"
                    entries[sl.notesPartPath] = OfficePackageSecurity.serializeXmlDom(nDoc)
                    anyModified = true
                }
            }
        }
        if (anyModified) {
            OfficePackageSecurity.writeZipAtomically(file, entries)
        }
        return JSONObject().apply {
            put("file", file.name)
            put("matched", matched)
            put("replaced", matched)
            put("affected_paths", JSONArray(affected.toList()))
        }
    }

    // ---- Internal Helpers ----

    private fun searchReplaceDrawingParagraphs(
        doc: Document,
        find: String,
        replace: String,
        caseSensitive: Boolean,
    ): Int {
        var total = 0
        val pNodes = doc.getElementsByTagNameNS(A_NS, "p")
        for (i in 0 until pNodes.length) {
            val pEl = pNodes.item(i) as? Element ?: continue
            val children = mutableListOf<Element>()
            var c = pEl.firstChild
            while (c != null) {
                if (c is Element) children += c
                c = c.nextSibling
            }
            // Partition contiguous <a:r>/<a:br> segments split at <a:fld> and other non-run nodes so
            // slide-number/date fields are preserved verbatim and newlines emit proper <a:br/> elements.
            val segNodes = mutableListOf<Element>()
            fun flushSeg() {
                if (segNodes.isEmpty()) return
                val sb = StringBuilder()
                for (el in segNodes) {
                    when (el.localName) {
                        "r" -> firstDirectChild(el, A_NS, "t")?.textContent?.let { sb.append(it) }
                        "br" -> sb.append('\n')
                    }
                }
                val segText = sb.toString()
                val cnt = countOccurrences(segText, find, ignoreCase = !caseSensitive)
                if (cnt > 0) {
                    total += cnt
                    val updated = OfficePackageSecurity.stripIllegalXmlChars(
                        segText.replace(find, replace, ignoreCase = !caseSensitive),
                    ).replace("\r\n", "\n").replace('\r', '\n')
                    val firstRPr = segNodes.firstNotNullOfOrNull {
                        if (it.localName == "r") firstDirectChild(it, A_NS, "rPr")?.cloneNode(true) else null
                    }
                    val anchor = segNodes.first()
                    val lines = updated.split('\n')
                    lines.forEachIndexed { lineIdx, line ->
                        if (lineIdx > 0) {
                            val brEl = doc.createElementNS(A_NS, "a:br")
                            if (firstRPr != null) brEl.appendChild(firstRPr.cloneNode(true))
                            pEl.insertBefore(brEl, anchor)
                        }
                        val rEl = doc.createElementNS(A_NS, "a:r")
                        if (firstRPr != null) rEl.appendChild(firstRPr.cloneNode(true))
                        val tEl = doc.createElementNS(A_NS, "a:t")
                        if (line.firstOrNull()?.isWhitespace() == true || line.lastOrNull()?.isWhitespace() == true) {
                            tEl.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
                        }
                        tEl.appendChild(doc.createTextNode(line))
                        rEl.appendChild(tEl)
                        pEl.insertBefore(rEl, anchor)
                    }
                    for (oldNode in segNodes) {
                        if (oldNode.parentNode === pEl) pEl.removeChild(oldNode)
                    }
                }
                segNodes.clear()
            }

            for (child in children) {
                if (child.namespaceURI == A_NS && (child.localName == "r" || child.localName == "br")) {
                    segNodes += child
                } else {
                    flushSeg()
                }
            }
            flushSeg()
        }
        return total
    }

    private fun allocateNextShapeId(slideDoc: Document): Int {
        var maxId = 1
        val nodes = slideDoc.getElementsByTagNameNS(P_NS, "cNvPr")
        for (i in 0 until nodes.length) {
            val id = (nodes.item(i) as? Element)?.getAttribute("id")?.toIntOrNull() ?: continue
            if (id > maxId) maxId = id
        }
        return maxId + 1
    }

    private fun replaceTableText(
        doc: Document,
        tblEl: Element,
        rowLines: List<String>,
        rtl: Boolean?,
    ) {
        val trs = directChildElements(tblEl, A_NS, "tr")
        for ((rIdx, tr) in trs.withIndex()) {
            val line = rowLines.getOrNull(rIdx) ?: break
            val cellTexts = line.split('|').map { it.trim() }
            val tcs = directChildElements(tr, A_NS, "tc")
            for ((cIdx, tc) in tcs.withIndex()) {
                val cellText = cellTexts.getOrNull(cIdx) ?: continue
                val txBody = firstDirectChild(tc, A_NS, "txBody") ?: continue
                val existingRPr = directChildElements(txBody, A_NS, "p").firstOrNull()
                    ?.let { directChildElements(it, A_NS, "r").firstOrNull() }
                    ?.let { firstDirectChild(it, A_NS, "rPr")?.cloneNode(true) }
                for (p in directChildElements(txBody, A_NS, "p")) txBody.removeChild(p)
                val lineRtl = rtl ?: OfficePackageSecurity.containsArabicScript(cellText)
                val pEl = doc.createElementNS(A_NS, "a:p")
                val pPr = doc.createElementNS(A_NS, "a:pPr")
                pPr.setAttribute("algn", if (lineRtl) "r" else "l")
                if (lineRtl) pPr.setAttribute("rtl", "1")
                pEl.appendChild(pPr)
                val rEl = doc.createElementNS(A_NS, "a:r")
                if (existingRPr != null) {
                    val cloned = existingRPr.cloneNode(true) as? Element
                    if (cloned != null) {
                        applyLanguageToDrawingRPr(doc, cloned, lineRtl)
                        rEl.appendChild(cloned)
                    } else {
                        rEl.appendChild(existingRPr.cloneNode(true))
                    }
                }
                val cleanCell = OfficePackageSecurity.stripIllegalXmlChars(cellText)
                val tEl = doc.createElementNS(A_NS, "a:t")
                if (cleanCell.firstOrNull()?.isWhitespace() == true || cleanCell.lastOrNull()?.isWhitespace() == true) {
                    tEl.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
                }
                tEl.appendChild(doc.createTextNode(cleanCell))
                rEl.appendChild(tEl)
                pEl.appendChild(rEl)
                txBody.appendChild(pEl)
            }
        }
    }

    private fun replaceShapeParagraphs(
        doc: Document,
        spEl: Element,
        lines: List<String>,
        isBullet: Boolean,
        rtl: Boolean?,
    ) {
        val txBody = firstDirectChild(spEl, P_NS, "txBody")
            ?: doc.createElementNS(P_NS, "p:txBody").also {
                it.appendChild(doc.createElementNS(A_NS, "a:bodyPr"))
                it.appendChild(doc.createElementNS(A_NS, "a:lstStyle"))
                spEl.appendChild(it)
            }
        val existingRPr = directChildElements(txBody, A_NS, "p").firstOrNull()
            ?.let { directChildElements(it, A_NS, "r").firstOrNull() }
            ?.let { firstDirectChild(it, A_NS, "rPr")?.cloneNode(true) }

        val oldPs = directChildElements(txBody, A_NS, "p")
        for (p in oldPs) txBody.removeChild(p)

        val effectiveLines = if (lines.isEmpty()) listOf("") else lines
        for (rawLine in effectiveLines) {
            val lineText = if (isBullet && rawLine.isNotBlank() && !rawLine.startsWith("• ")) "• $rawLine" else rawLine
            val lineRtl = rtl ?: OfficePackageSecurity.containsArabicScript(lineText)
            val pEl = doc.createElementNS(A_NS, "a:p")
            val pPr = doc.createElementNS(A_NS, "a:pPr")
            pPr.setAttribute("algn", if (lineRtl) "r" else "l")
            if (lineRtl) pPr.setAttribute("rtl", "1")
            pEl.appendChild(pPr)

            val rEl = doc.createElementNS(A_NS, "a:r")
            if (existingRPr != null) {
                val cloned = existingRPr.cloneNode(true) as? Element
                if (cloned != null) {
                    applyLanguageToDrawingRPr(doc, cloned, lineRtl)
                    rEl.appendChild(cloned)
                } else {
                    rEl.appendChild(existingRPr.cloneNode(true))
                }
            } else {
                val rPr = doc.createElementNS(A_NS, "a:rPr")
                rPr.setAttribute("lang", if (lineRtl) "ar-SA" else "en-US")
                rPr.setAttribute("sz", "2000")
                if (lineRtl) {
                    val cs = doc.createElementNS(A_NS, "a:cs")
                    cs.setAttribute("typeface", "Arial")
                    rPr.appendChild(cs)
                }
                rEl.appendChild(rPr)
            }
            val cleanLine = OfficePackageSecurity.stripIllegalXmlChars(lineText)
            val tEl = doc.createElementNS(A_NS, "a:t")
            if (cleanLine.firstOrNull()?.isWhitespace() == true || cleanLine.lastOrNull()?.isWhitespace() == true) {
                tEl.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
            }
            tEl.appendChild(doc.createTextNode(cleanLine))
            rEl.appendChild(tEl)
            pEl.appendChild(rEl)
            txBody.appendChild(pEl)
        }
    }

    private fun applyLanguageToDrawingRPr(doc: Document, rPr: Element, isRtl: Boolean) {
        rPr.setAttribute("lang", if (isRtl) "ar-SA" else "en-US")
        if (isRtl && firstDirectChild(rPr, A_NS, "cs") == null) {
            val cs = doc.createElementNS(A_NS, "a:cs")
            cs.setAttribute("typeface", "Arial")
            rPr.appendChild(cs)
        }
    }

    private fun attachNewNotesPart(
        entries: LinkedHashMap<String, ByteArray>,
        presDoc: Document,
        presRelsDoc: Document,
        slidePartPath: String,
        notesText: String,
        rtl: Boolean?,
    ): String {
        // Ensure notesMaster1 exists
        val notesMasterPath = "ppt/notesMasters/notesMaster1.xml"
        if (OfficePackageSecurity.findEntryIgnoreCase(entries, notesMasterPath) == null) {
            entries[notesMasterPath] = (OfficePackageSecurity.XML_DECL + NOTES_MASTER_XML).toByteArray(Charsets.UTF_8)
            val themePart = entries.keys.firstOrNull {
                it.startsWith("ppt/theme/", ignoreCase = true) && it.endsWith(".xml", ignoreCase = true)
            }
            val notesMasterRels = if (themePart != null) {
                listOf(Triple("rId1", REL_TYPE_THEME, "../theme/${themePart.substringAfterLast('/')}"))
            } else {
                emptyList()
            }
            entries["ppt/notesMasters/_rels/notesMaster1.xml.rels"] = OfficePackageSecurity.relsXml(
                notesMasterRels,
            ).toByteArray(Charsets.UTF_8)
            ensureContentTypeOverride(entries, "/$notesMasterPath", "${CT_PRES_PREFIX}notesMaster+xml")
            val nmRid = allocateNextRelId(presRelsDoc)
            val nmRel = presRelsDoc.createElementNS(OfficePackageSecurity.REL_NS, "Relationship")
            nmRel.setAttribute("Id", nmRid)
            nmRel.setAttribute("Type", REL_TYPE_NOTES_MASTER)
            nmRel.setAttribute("Target", "notesMasters/notesMaster1.xml")
            presRelsDoc.documentElement.appendChild(nmRel)

            if (presDoc.getElementsByTagNameNS(P_NS, "notesMasterIdLst").length == 0) {
                val nmLst = presDoc.createElementNS(P_NS, "p:notesMasterIdLst")
                val nmId = presDoc.createElementNS(P_NS, "p:notesMasterId")
                nmId.setAttributeNS(OfficePackageSecurity.DOC_REL_NS, "r:id", nmRid)
                nmLst.appendChild(nmId)
                val sldIdLst = presDoc.getElementsByTagNameNS(P_NS, "sldIdLst").item(0)
                if (sldIdLst != null) presDoc.documentElement.insertBefore(nmLst, sldIdLst)
                else presDoc.documentElement.appendChild(nmLst)
            }
        }

        val maxNotesNum = entries.keys.mapNotNull { NOTES_NUM_RE.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: 0
        val nextNum = maxNotesNum + 1
        val notesPath = "ppt/notesSlides/notesSlide$nextNum.xml"
        val notesRelsPath = "ppt/notesSlides/_rels/notesSlide$nextNum.xml.rels"
        val notesRtl = rtl ?: OfficePackageSecurity.containsArabicScript(notesText)
        entries[notesPath] = buildNotesSlideXml(notesText, notesRtl).toByteArray(Charsets.UTF_8)
        entries[notesRelsPath] = OfficePackageSecurity.relsXml(
            listOf(
                Triple("rId1", REL_TYPE_NOTES_MASTER, "../notesMasters/notesMaster1.xml"),
                Triple("rId2", REL_TYPE_SLIDE, "../slides/${slidePartPath.substringAfterLast('/')}"),
            ),
        ).toByteArray(Charsets.UTF_8)
        ensureContentTypeOverride(entries, "/$notesPath", "${CT_PRES_PREFIX}notesSlide+xml")
        return notesPath
    }

    private fun resolveOrderedSlides(entries: Map<String, ByteArray>): List<ResolvedSlide> {
        val byLower = entries.entries.associateBy { it.key.lowercase(Locale.ROOT) }
        val presRels = LinkedHashMap<String, String>()
        OfficePackageSecurity.findEntryIgnoreCase(entries, "ppt/_rels/presentation.xml.rels")?.let { relsEntry ->
            val doc = OfficePackageSecurity.parseXmlDomSafe(relsEntry.value)
            val nodes = doc.getElementsByTagNameNS(OfficePackageSecurity.REL_NS, "Relationship")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val id = el.getAttribute("Id")
                val target = el.getAttribute("Target")
                if (id.isNotBlank() && target.isNotBlank()) {
                    presRels[id] = OfficePackageSecurity.resolveRelationshipTarget(relsEntry.key, target)
                }
            }
        }

        val orderedPaths = ArrayList<String>()
        val used = HashSet<String>()
        OfficePackageSecurity.findEntryIgnoreCase(entries, "ppt/presentation.xml")?.let { presEntry ->
            val doc = OfficePackageSecurity.parseXmlDomSafe(presEntry.value)
            val sldIds = doc.getElementsByTagNameNS(P_NS, "sldId")
            for (i in 0 until sldIds.length) {
                val el = sldIds.item(i) as? Element ?: continue
                val rId = el.getAttributeNS(OfficePackageSecurity.DOC_REL_NS, "id").ifBlank { el.getAttribute("r:id") }
                val target = presRels[rId] ?: continue
                val found = byLower[target.lowercase(Locale.ROOT)] ?: continue
                if (used.add(found.key.lowercase(Locale.ROOT))) {
                    orderedPaths += found.key
                }
            }
        }

        // Append any numeric slide XML parts not referenced in sldIdLst
        entries.keys.mapNotNull { k ->
            val m = SLIDE_NUM_RE.matchEntire(k) ?: return@mapNotNull null
            val num = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            num to k
        }.sortedBy { it.first }.forEach { (_, k) ->
            if (used.add(k.lowercase(Locale.ROOT))) orderedPaths += k
        }

        return orderedPaths.mapIndexed { idx, slidePath ->
            val notesPair = findLinkedNotesSlide(entries, slidePath)
            ResolvedSlide(
                slideNumber = idx + 1,
                partPath = slidePath,
                bytes = entries.getValue(slidePath),
                notesPartPath = notesPair?.first,
                notesBytes = notesPair?.second,
            )
        }
    }

    private fun findLinkedNotesSlide(entries: Map<String, ByteArray>, slidePartPath: String): Pair<String, ByteArray>? {
        val relsPath = relsPathForPart(slidePartPath)
        val relsEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, relsPath) ?: return null
        val doc = OfficePackageSecurity.parseXmlDomSafe(relsEntry.value)
        val rels = doc.getElementsByTagNameNS(OfficePackageSecurity.REL_NS, "Relationship")
        for (i in 0 until rels.length) {
            val el = rels.item(i) as? Element ?: continue
            if (el.getAttribute("Type").endsWith("/notesSlide")) {
                val target = OfficePackageSecurity.resolveRelationshipTarget(relsEntry.key, el.getAttribute("Target"))
                val found = OfficePackageSecurity.findEntryIgnoreCase(entries, target)
                if (found != null) return found.key to found.value
            }
        }
        return null
    }

    private fun buildSlideReadJson(fileName: String, sl: ResolvedSlide): JSONObject {
        val shapes = extractSlideShapes(sl.slideNumber, sl.bytes)
        val notes = sl.notesBytes?.let { extractNotesText(it) }.orEmpty()
        val sArr = JSONArray()
        for (sh in shapes) sArr.put(sh.toJson())
        val title = shapes.firstOrNull { it.text.isNotBlank() }?.paragraphs?.firstOrNull().orEmpty()
        return JSONObject().apply {
            put("file", fileName)
            put("slide", sl.slideNumber)
            put("path", "/slide[${sl.slideNumber}]")
            put("title", title)
            put("shapes", sArr)
            put("notes", notes)
        }
    }

    private fun extractSlideShapes(slideNumber: Int, slideBytes: ByteArray): List<PptxShapeInfo> {
        val doc = OfficePackageSecurity.parseXmlDomSafe(slideBytes)
        val out = ArrayList<PptxShapeInfo>()
        var idx = 0
        val spNodes = doc.getElementsByTagNameNS(P_NS, "sp")
        for (i in 0 until spNodes.length) {
            val sp = spNodes.item(i) as? Element ?: continue
            val txBody = firstDirectChild(sp, P_NS, "txBody") ?: continue
            val paras = directChildElements(txBody, A_NS, "p")
                .map { extractDrawingParagraphText(it) }
                .filter { it.isNotEmpty() }
            if (paras.isEmpty()) continue
            idx++
            val cNvPr = sp.getElementsByTagNameNS(P_NS, "cNvPr").let { if (it.length > 0) it.item(0) as Element else null }
            val id = cNvPr?.getAttribute("id")?.toIntOrNull() ?: idx
            val name = cNvPr?.getAttribute("name")?.ifBlank { "Shape $idx" } ?: "Shape $idx"
            out += PptxShapeInfo(
                index = idx,
                id = id,
                name = name,
                path = "/slide[$slideNumber]/shape[$idx]",
                text = paras.joinToString("\n"),
                paragraphs = paras,
            )
        }
        // Also extract DrawingML tables (<a:tbl>) if present
        val tblNodes = doc.getElementsByTagNameNS(A_NS, "tbl")
        for (i in 0 until tblNodes.length) {
            val tbl = tblNodes.item(i) as? Element ?: continue
            val rowLines = directChildElements(tbl, A_NS, "tr").map { tr ->
                directChildElements(tr, A_NS, "tc").joinToString(" | ") { tc ->
                    val ps = tc.getElementsByTagNameNS(A_NS, "p")
                    (0 until ps.length).map { extractDrawingParagraphText(ps.item(it) as Element).trim() }
                        .filter { it.isNotEmpty() }.joinToString(" ")
                }
            }.filter { it.isNotBlank() }
            if (rowLines.isNotEmpty()) {
                idx++
                out += PptxShapeInfo(
                    index = idx,
                    id = 1000 + i,
                    name = "Table ${i + 1}",
                    path = "/slide[$slideNumber]/shape[$idx]",
                    text = rowLines.joinToString("\n"),
                    paragraphs = rowLines,
                )
            }
        }
        return out
    }

    /**
     * Collects text-bearing `<p:sp>` and `<a:tbl>` elements strictly aligned 1-to-1 with
     * [extractSlideShapes] (skipping empty shapes/tables so `updateSlide(shapeIndex = ...)`
     * targets the exact shape or table reported by `readSlide` / `inspect`).
     */
    private fun collectTextShapeElements(doc: Document): List<Element> {
        val out = ArrayList<Element>()
        val spNodes = doc.getElementsByTagNameNS(P_NS, "sp")
        for (i in 0 until spNodes.length) {
            val sp = spNodes.item(i) as? Element ?: continue
            val txBody = firstDirectChild(sp, P_NS, "txBody") ?: continue
            val hasText = directChildElements(txBody, A_NS, "p")
                .any { extractDrawingParagraphText(it).isNotEmpty() }
            if (hasText) {
                out += sp
            }
        }
        val tblNodes = doc.getElementsByTagNameNS(A_NS, "tbl")
        for (i in 0 until tblNodes.length) {
            val tbl = tblNodes.item(i) as? Element ?: continue
            val hasText = directChildElements(tbl, A_NS, "tr").any { tr ->
                directChildElements(tr, A_NS, "tc").any { tc ->
                    val ps = tc.getElementsByTagNameNS(A_NS, "p")
                    (0 until ps.length).any { extractDrawingParagraphText(ps.item(it) as Element).trim().isNotEmpty() }
                }
            }
            if (hasText) {
                out += tbl
            }
        }
        return out
    }

    private fun collectAllTxBodyShapeElements(doc: Document): List<Element> {
        val out = ArrayList<Element>()
        val spNodes = doc.getElementsByTagNameNS(P_NS, "sp")
        for (i in 0 until spNodes.length) {
            val sp = spNodes.item(i) as? Element ?: continue
            if (firstDirectChild(sp, P_NS, "txBody") != null) {
                out += sp
            }
        }
        return out
    }

    private fun removeEntryIgnoreCase(entries: MutableMap<String, ByteArray>, path: String) {
        val keys = entries.keys.filter { it.equals(path, ignoreCase = true) }
        for (k in keys) {
            entries.remove(k)
        }
    }

    private fun extractNotesText(notesBytes: ByteArray): String {
        val doc = OfficePackageSecurity.parseXmlDomSafe(notesBytes)
        val lines = ArrayList<String>()
        val spNodes = doc.getElementsByTagNameNS(P_NS, "sp")
        for (i in 0 until spNodes.length) {
            val sp = spNodes.item(i) as? Element ?: continue
            val ph = sp.getElementsByTagNameNS(P_NS, "ph").let { if (it.length > 0) it.item(0) as Element else null }
            val phType = ph?.getAttribute("type").orEmpty()
            if (phType == "sldImg" || phType == "sldNum") continue
            val txBody = firstDirectChild(sp, P_NS, "txBody") ?: continue
            for (p in directChildElements(txBody, A_NS, "p")) {
                val txt = extractDrawingParagraphText(p).trim()
                if (txt.isNotEmpty()) lines += txt
            }
        }
        return lines.joinToString("\n")
    }

    private fun extractDrawingParagraphText(pEl: Element): String {
        val sb = StringBuilder()
        var child = pEl.firstChild
        while (child != null) {
            if (child is Element && child.namespaceURI == A_NS) {
                when (child.localName) {
                    "r", "fld" -> {
                        val tEl = firstDirectChild(child, A_NS, "t")
                        if (tEl != null) sb.append(tEl.textContent.orEmpty())
                    }
                    "br" -> sb.append('\n')
                }
            }
            child = child.nextSibling
        }
        return sb.toString()
    }

    // ---- XML Builders ----

    private fun buildSlideXml(
        slide: PptxSlideInput,
        defaultBgHex: String,
        titleColorHex: String,
        bodyColorHex: String,
        accentHex: String,
        defaultRtl: Boolean?,
    ): String {
        val bgHex = normalizeHex(slide.backgroundHex ?: defaultBgHex, defaultBgHex)
        val titleRtl = slide.rtl ?: defaultRtl ?: OfficePackageSecurity.containsArabicScript(slide.title)
        val bodyLines = buildList {
            for (b in slide.bullets) if (b.isNotBlank()) add(b)
            if (slide.body.isNotBlank()) {
                for (l in slide.body.replace("\r\n", "\n").split('\n')) {
                    if (l.isNotBlank()) add(l)
                }
            }
        }
        val explicitBodyRtl = slide.rtl ?: defaultRtl
        val isBullets = slide.bullets.isNotEmpty()

        val accentBarXml = "<p:sp>" +
            "<p:nvSpPr><p:cNvPr id=\"2\" name=\"Accent Bar\"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>" +
            "<p:spPr><a:xfrm><a:off x=\"685800\" y=\"1390000\"/><a:ext cx=\"10820400\" cy=\"36000\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom>" +
            "<a:solidFill><a:srgbClr val=\"$accentHex\"/></a:solidFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>"

        val titleShapeXml = buildTitleShapeXml(
            shapeId = 3,
            title = slide.title,
            colorHex = titleColorHex,
            rtl = titleRtl,
        )
        val bodyShapeXml = if (bodyLines.isNotEmpty()) {
            buildBodyShapeXml(
                shapeId = 4,
                lines = bodyLines,
                isBullets = isBullets,
                colorHex = bodyColorHex,
                rtl = explicitBodyRtl,
            )
        } else {
            ""
        }

        return OfficePackageSecurity.XML_DECL +
            "<p:sld xmlns:a=\"$A_NS\" xmlns:r=\"${OfficePackageSecurity.DOC_REL_NS}\" xmlns:p=\"$P_NS\">" +
            "<p:cSld>" +
            "<p:bg><p:bgPr><a:solidFill><a:srgbClr val=\"$bgHex\"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>" +
            "<p:spTree>" +
            "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>" +
            accentBarXml + titleShapeXml + bodyShapeXml +
            "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"
    }

    private fun buildDrawingRunsXml(rawText: String, rPrXml: String): String {
        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val parts = normalized.split('\n')
        val sb = StringBuilder()
        parts.forEachIndexed { idx, part ->
            if (idx > 0) sb.append("<a:br>").append(rPrXml).append("</a:br>")
            val preserve = if (part.firstOrNull()?.isWhitespace() == true || part.lastOrNull()?.isWhitespace() == true) {
                " xml:space=\"preserve\""
            } else {
                ""
            }
            sb.append("<a:r>").append(rPrXml)
                .append("<a:t").append(preserve).append(">")
                .append(OfficePackageSecurity.escapeXml(part))
                .append("</a:t></a:r>")
        }
        return sb.toString()
    }

    private fun buildTitleShapeXml(shapeId: Int, title: String, colorHex: String, rtl: Boolean): String {
        val algn = if (rtl) "r" else "l"
        val rtlAttr = if (rtl) " rtl=\"1\"" else ""
        val lang = if (rtl) "ar-SA" else "en-US"
        val csFont = if (rtl) "<a:cs typeface=\"Arial\"/>" else ""
        val rPrXml = "<a:rPr lang=\"$lang\" sz=\"3200\" b=\"1\" dirty=\"0\">" +
            "<a:solidFill><a:srgbClr val=\"$colorHex\"/></a:solidFill>" +
            "<a:latin typeface=\"Calibri\"/>$csFont</a:rPr>"
        return "<p:sp>" +
            "<p:nvSpPr><p:cNvPr id=\"$shapeId\" name=\"Title\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr>" +
            "<p:spPr><a:xfrm><a:off x=\"685800\" y=\"457200\"/><a:ext cx=\"10820400\" cy=\"860000\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>" +
            "<p:txBody><a:bodyPr wrap=\"square\" anchor=\"ctr\"><a:normAutofit/></a:bodyPr><a:lstStyle/>" +
            "<a:p><a:pPr algn=\"$algn\"$rtlAttr/>" +
            buildDrawingRunsXml(title, rPrXml) +
            "</a:p></p:txBody></p:sp>"
    }

    private fun buildBodyShapeXml(
        shapeId: Int,
        lines: List<String>,
        isBullets: Boolean,
        colorHex: String,
        rtl: Boolean?,
    ): String {
        val parasXml = lines.joinToString("") { rawLine ->
            val lineRtl = rtl ?: OfficePackageSecurity.containsArabicScript(rawLine)
            val algn = if (lineRtl) "r" else "l"
            val rtlAttr = if (lineRtl) " rtl=\"1\"" else ""
            val lang = if (lineRtl) "ar-SA" else "en-US"
            val csFont = if (lineRtl) "<a:cs typeface=\"Arial\"/>" else ""
            val text = if (isBullets && !rawLine.startsWith("• ")) "• $rawLine" else rawLine
            val rPrXml = "<a:rPr lang=\"$lang\" sz=\"2000\" dirty=\"0\">" +
                "<a:solidFill><a:srgbClr val=\"$colorHex\"/></a:solidFill>" +
                "<a:latin typeface=\"Calibri\"/>$csFont</a:rPr>"
            "<a:p><a:pPr algn=\"$algn\"$rtlAttr><a:spcAft><a:spcPts val=\"1000\"/></a:spcAft></a:pPr>" +
                buildDrawingRunsXml(text, rPrXml) +
                "</a:p>"
        }
        return "<p:sp>" +
            "<p:nvSpPr><p:cNvPr id=\"$shapeId\" name=\"Content\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr>" +
            "<p:spPr><a:xfrm><a:off x=\"685800\" y=\"1650000\"/><a:ext cx=\"10820400\" cy=\"4650000\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>" +
            "<p:txBody><a:bodyPr wrap=\"square\" anchor=\"t\"><a:normAutofit/></a:bodyPr><a:lstStyle/>" +
            parasXml +
            "</p:txBody></p:sp>"
    }

    private fun buildNotesSlideXml(notes: String, rtl: Boolean): String {
        val algn = if (rtl) "r" else "l"
        val rtlAttr = if (rtl) " rtl=\"1\"" else ""
        val lang = if (rtl) "ar-SA" else "en-US"
        val paras = notes.replace("\r\n", "\n").split('\n').joinToString("") { line ->
            "<a:p><a:pPr algn=\"$algn\"$rtlAttr/><a:r><a:rPr lang=\"$lang\" sz=\"1200\"/>" +
                "<a:t>${OfficePackageSecurity.escapeXml(line)}</a:t></a:r></a:p>"
        }
        return OfficePackageSecurity.XML_DECL +
            "<p:notes xmlns:a=\"$A_NS\" xmlns:r=\"${OfficePackageSecurity.DOC_REL_NS}\" xmlns:p=\"$P_NS\">" +
            "<p:cSld><p:spTree>" +
            "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>" +
            "<p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"Notes Placeholder\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr>" +
            "<p:nvPr><p:ph type=\"body\" idx=\"1\"/></p:nvPr></p:nvSpPr><p:spPr/>" +
            "<p:txBody><a:bodyPr/><a:lstStyle/>$paras</p:txBody></p:sp>" +
            "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:notes>"
    }

    private fun ensureContentTypeOverride(entries: LinkedHashMap<String, ByteArray>, partName: String, contentType: String) {
        val ctEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "[Content_Types].xml") ?: return
        val doc = OfficePackageSecurity.parseXmlDomSafe(ctEntry.value)
        val nodes = doc.getElementsByTagNameNS(OfficePackageSecurity.CT_NS, "Override")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            if (el.getAttribute("PartName").equals(partName, ignoreCase = true)) return
        }
        val ov = doc.createElementNS(OfficePackageSecurity.CT_NS, "Override")
        ov.setAttribute("PartName", partName)
        ov.setAttribute("ContentType", contentType)
        doc.documentElement.appendChild(ov)
        entries[ctEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
    }

    private fun removeContentTypeOverride(entries: LinkedHashMap<String, ByteArray>, partName: String) {
        val ctEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "[Content_Types].xml") ?: return
        val doc = OfficePackageSecurity.parseXmlDomSafe(ctEntry.value)
        val nodes = doc.getElementsByTagNameNS(OfficePackageSecurity.CT_NS, "Override")
        for (i in nodes.length - 1 downTo 0) {
            val el = nodes.item(i) as? Element ?: continue
            if (el.getAttribute("PartName").equals(partName, ignoreCase = true)) {
                el.parentNode.removeChild(el)
            }
        }
        entries[ctEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
    }

    private fun allocateNextRelId(relsDoc: Document): String {
        val nodes = relsDoc.getElementsByTagNameNS(OfficePackageSecurity.REL_NS, "Relationship")
        var maxId = 0
        for (i in 0 until nodes.length) {
            val num = (nodes.item(i) as? Element)?.getAttribute("Id").orEmpty().removePrefix("rId").toIntOrNull() ?: 0
            if (num > maxId) maxId = num
        }
        return "rId${maxId + 1}"
    }

    private fun relsPathForPart(partPath: String): String {
        val dir = partPath.substringBeforeLast('/', "")
        val file = partPath.substringAfterLast('/')
        return if (dir.isEmpty()) "_rels/$file.rels" else "$dir/_rels/$file.rels"
    }

    private fun normalizeHex(raw: String, fallback: String): String {
        val clean = raw.trim().removePrefix("#")
        return if (HEX_COLOR_RE.matches(clean)) clean.uppercase(Locale.ROOT) else fallback
    }

    private fun directChildElements(parent: Element, ns: String, localName: String): List<Element> {
        val out = ArrayList<Element>()
        var c = parent.firstChild
        while (c != null) {
            if (c is Element && c.namespaceURI == ns && c.localName == localName) out += c
            c = c.nextSibling
        }
        return out
    }

    private fun firstDirectChild(parent: Element, ns: String, localName: String): Element? {
        var c = parent.firstChild
        while (c != null) {
            if (c is Element && c.namespaceURI == ns && c.localName == localName) return c
            c = c.nextSibling
        }
        return null
    }

    private fun countOccurrences(haystack: String, needle: String, ignoreCase: Boolean): Int {
        var idx = 0
        var count = 0
        while (true) {
            val found = haystack.indexOf(needle, startIndex = idx, ignoreCase = ignoreCase)
            if (found < 0) break
            count++
            idx = found + needle.length
        }
        return count
    }

    private const val SLIDE_MASTER_XML =
        "<p:sldMaster xmlns:a=\"$A_NS\" xmlns:r=\"${OfficePackageSecurity.DOC_REL_NS}\" xmlns:p=\"$P_NS\">" +
            "<p:cSld><p:bg><p:bgRef idx=\"1001\"><a:schemeClr val=\"bg1\"/></p:bgRef></p:bg>" +
            "<p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>" +
            "</p:spTree></p:cSld>" +
            "<p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" accent3=\"accent3\" accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/>" +
            "<p:sldLayoutIdLst><p:sldLayoutId id=\"2147483649\" r:id=\"rId1\"/></p:sldLayoutIdLst></p:sldMaster>"

    private const val SLIDE_LAYOUT_XML =
        "<p:sldLayout xmlns:a=\"$A_NS\" xmlns:r=\"${OfficePackageSecurity.DOC_REL_NS}\" xmlns:p=\"$P_NS\" type=\"blank\" preserve=\"1\">" +
            "<p:cSld name=\"Blank\"><p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>" +
            "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>"

    private const val NOTES_MASTER_XML =
        "<p:notesMaster xmlns:a=\"$A_NS\" xmlns:r=\"${OfficePackageSecurity.DOC_REL_NS}\" xmlns:p=\"$P_NS\">" +
            "<p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>" +
            "</p:spTree></p:cSld>" +
            "<p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" accent3=\"accent3\" accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/>" +
            "</p:notesMaster>"

    private const val THEME_XML =
        "<a:theme xmlns:a=\"$A_NS\" name=\"Harmony Office Theme\">" +
            "<a:themeElements>" +
            "<a:clrScheme name=\"Harmony\">" +
            "<a:dk1><a:srgbClr val=\"0F172A\"/></a:dk1><a:lt1><a:srgbClr val=\"FFFFFF\"/></a:lt1>" +
            "<a:dk2><a:srgbClr val=\"334155\"/></a:dk2><a:lt2><a:srgbClr val=\"F8FAFC\"/></a:lt2>" +
            "<a:accent1><a:srgbClr val=\"2563EB\"/></a:accent1><a:accent2><a:srgbClr val=\"0EA5E9\"/></a:accent2>" +
            "<a:accent3><a:srgbClr val=\"10B981\"/></a:accent3><a:accent4><a:srgbClr val=\"F59E0B\"/></a:accent4>" +
            "<a:accent5><a:srgbClr val=\"8B5CF6\"/></a:accent5><a:accent6><a:srgbClr val=\"EC4899\"/></a:accent6>" +
            "<a:hlink><a:srgbClr val=\"2563EB\"/></a:hlink><a:folHlink><a:srgbClr val=\"7C3AED\"/></a:folHlink>" +
            "</a:clrScheme>" +
            "<a:fontScheme name=\"Harmony\">" +
            "<a:majorFont><a:latin typeface=\"Calibri\"/><a:ea typeface=\"\"/><a:cs typeface=\"Arial\"/></a:majorFont>" +
            "<a:minorFont><a:latin typeface=\"Calibri\"/><a:ea typeface=\"\"/><a:cs typeface=\"Arial\"/></a:minorFont>" +
            "</a:fontScheme>" +
            "<a:fmtScheme name=\"Harmony\">" +
            "<a:fillStyleLst><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:fillStyleLst>" +
            "<a:lnStyleLst><a:ln w=\"9525\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:ln><a:ln w=\"25400\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:ln><a:ln w=\"38100\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:ln></a:lnStyleLst>" +
            "<a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst>" +
            "<a:bgFillStyleLst><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:bgFillStyleLst>" +
            "</a:fmtScheme></a:themeElements></a:theme>"
}
