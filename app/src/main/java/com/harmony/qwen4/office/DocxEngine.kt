// SPDX-License-Identifier: Apache-2.0
// Clean-room pure-Kotlin Word (.docx) OOXML engine inspired by iOfficeAI/OfficeCLI (Apache-2.0).
package com.harmony.qwen4.office

import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.IOException

data class DocxParagraphSpec(
    val text: String,
    val style: String = "Normal",
    val headingLevel: Int = 0,
    val isBullet: Boolean = false,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val rtl: Boolean? = null,
)

data class DocxTableSpec(
    val rows: List<List<String>>,
    val headerBold: Boolean = true,
    val rtl: Boolean? = null,
)

data class DocxParagraphInfo(
    val index: Int,
    val path: String,
    val style: String,
    val headingLevel: Int,
    val isListItem: Boolean,
    val isRtl: Boolean,
    val text: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("index", index)
        put("path", path)
        put("style", style)
        if (headingLevel > 0) put("heading_level", headingLevel)
        if (isListItem) put("is_list_item", true)
        if (isRtl) put("rtl", true)
        put("text", text)
    }
}

data class DocxTableInfo(
    val index: Int,
    val path: String,
    val rowCount: Int,
    val colCount: Int,
    val rows: List<List<String>>,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("index", index)
        put("path", path)
        put("row_count", rowCount)
        put("col_count", colCount)
        val rowsArr = JSONArray()
        for (r in rows) rowsArr.put(JSONArray(r))
        put("rows", rowsArr)
    }
}

data class DocxInspectResult(
    val fileName: String,
    val paragraphCount: Int,
    val tableCount: Int,
    val wordCount: Int,
    val charCount: Int,
    val hasArabicRtl: Boolean,
    val headings: List<DocxParagraphInfo>,
    val tables: List<DocxTableInfo>,
    val outlineText: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("file", fileName)
        put("format", "docx")
        put("paragraph_count", paragraphCount)
        put("table_count", tableCount)
        put("word_count", wordCount)
        put("char_count", charCount)
        put("has_arabic_rtl", hasArabicRtl)
        val hArr = JSONArray()
        for (h in headings) hArr.put(h.toJson())
        put("headings", hArr)
        val tArr = JSONArray()
        for (t in tables) {
            tArr.put(
                JSONObject()
                    .put("index", t.index)
                    .put("path", t.path)
                    .put("rows", t.rowCount)
                    .put("cols", t.colCount),
            )
        }
        put("tables", tArr)
        put("outline", outlineText)
    }
}

data class DocxSearchReplaceResult(
    val matchedCount: Int,
    val replacedCount: Int,
    val affectedPaths: List<String>,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("matched", matchedCount)
        put("replaced", replacedCount)
        put("affected_paths", JSONArray(affectedPaths))
    }
}

/**
 * Pure-Kotlin OOXML Word (`.docx`) engine supporting L1 inspection/reading/querying and L2
 * creation, structured-path editing (`/body/p[N]`, `/body/tbl[N]/tr[R]/tc[C]`), cross-run
 * search/replace, template `{{key}}` merge, and native Arabic RTL formatting.
 */
object DocxEngine {

    const val W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val XML_NS = "http://www.w3.org/XML/1998/namespace"
    private const val CT_WORD_PREFIX = "application/vnd.openxmlformats-officedocument.wordprocessingml."

    private val HEADING_STYLE_RE = Regex("(?i)^Heading\\s*([1-6])$")
    private val PARA_PATH_RE = Regex("^/(?:body/)?p\\[(\\d+)]$", RegexOption.IGNORE_CASE)
    private val TBL_PATH_RE = Regex("^/(?:body/)?tbl\\[(\\d+)]$", RegexOption.IGNORE_CASE)
    private val TBL_ROW_PATH_RE = Regex("^/(?:body/)?tbl\\[(\\d+)]/tr\\[(\\d+)]$", RegexOption.IGNORE_CASE)
    private val TBL_CELL_PATH_RE = Regex("^/(?:body/)?tbl\\[(\\d+)]/tr\\[(\\d+)]/tc\\[(\\d+)]$", RegexOption.IGNORE_CASE)
    private val WORD_SPLIT_RE = Regex("\\s+")

    // ---- L2 Create ----

    fun create(
        outFile: File,
        title: String = "",
        paragraphs: List<DocxParagraphSpec> = emptyList(),
        tables: List<DocxTableSpec> = emptyList(),
        rtl: Boolean? = null,
        creator: String = "Harmony Office",
    ): Long {
        val allTextSample = buildString {
            append(title)
            for (p in paragraphs) append(' ').append(p.text)
            for (t in tables) {
                for (r in t.rows) {
                    for (c in r) append(' ').append(c)
                }
            }
        }
        val docRtl = rtl ?: OfficePackageSecurity.containsArabicScript(allTextSample)

        val bodyXml = StringBuilder()
        if (title.isNotBlank()) {
            bodyXml.append(
                buildParagraphXml(
                    DocxParagraphSpec(
                        text = title,
                        style = "Title",
                        bold = true,
                        rtl = rtl ?: OfficePackageSecurity.containsArabicScript(title),
                    ),
                ),
            )
        }
        for (p in paragraphs) {
            val effectiveRtl = p.rtl ?: rtl ?: OfficePackageSecurity.containsArabicScript(p.text)
            bodyXml.append(buildParagraphXml(p.copy(rtl = effectiveRtl)))
        }
        for (t in tables) {
            bodyXml.append(buildTableXml(t.copy(rtl = t.rtl ?: rtl)))
        }
        if (title.isBlank() && paragraphs.isEmpty() && tables.isEmpty()) {
            bodyXml.append(buildParagraphXml(DocxParagraphSpec(text = "", rtl = docRtl)))
        }
        bodyXml.append("<w:sectPr>")
        bodyXml.append("<w:pgSz w:w=\"12240\" w:h=\"15840\"/>")
        bodyXml.append("<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/>")
        if (docRtl) bodyXml.append("<w:bidi/>")
        bodyXml.append("</w:sectPr>")

        val documentXml = OfficePackageSecurity.XML_DECL +
            "<w:document xmlns:w=\"$W_NS\" xmlns:r=\"${OfficePackageSecurity.DOC_REL_NS}\">" +
            "<w:body>$bodyXml</w:body></w:document>"

        val entries = linkedMapOf(
            "[Content_Types].xml" to buildContentTypesXml().toByteArray(Charsets.UTF_8),
            "_rels/.rels" to OfficePackageSecurity.relsXml(
                listOf(
                    Triple("rId1", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument", "word/document.xml"),
                    Triple("rId2", "http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties", "docProps/core.xml"),
                    Triple("rId3", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties", "docProps/app.xml"),
                ),
            ).toByteArray(Charsets.UTF_8),
            "word/_rels/document.xml.rels" to OfficePackageSecurity.relsXml(
                listOf(
                    Triple("rId1", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles", "styles.xml"),
                ),
            ).toByteArray(Charsets.UTF_8),
            "word/styles.xml" to buildStylesXml(docRtl).toByteArray(Charsets.UTF_8),
            "word/document.xml" to documentXml.toByteArray(Charsets.UTF_8),
            "docProps/core.xml" to OfficePackageSecurity.corePropsXml(title.ifBlank { outFile.nameWithoutExtension }, creator).toByteArray(Charsets.UTF_8),
            "docProps/app.xml" to buildAppPropsXml().toByteArray(Charsets.UTF_8),
        )
        return OfficePackageSecurity.writeZipAtomically(outFile, entries)
    }

    // ---- L1 Inspect, Read & Query ----

    fun inspect(file: File): DocxInspectResult {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val docBytes = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")?.value
            ?: throw IOException("DOCX archive '${file.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docBytes)
        val body = findBody(doc)

        val paragraphs = extractTopLevelParagraphs(body)
        val tables = extractTopLevelTables(body)
        val headings = paragraphs.filter { it.headingLevel > 0 || it.style.equals("Title", ignoreCase = true) }

        val allText = buildString {
            for (p in paragraphs) {
                if (p.text.isNotBlank()) append(p.text).append('\n')
            }
            for (t in tables) {
                for (r in t.rows) {
                    for (c in r) {
                        if (c.isNotBlank()) append(c).append(' ')
                    }
                    append('\n')
                }
            }
        }
        val words = allText.trim().takeIf { it.isNotEmpty() }?.split(WORD_SPLIT_RE)?.count { it.isNotEmpty() } ?: 0
        val hasRtl = paragraphs.any { it.isRtl } || OfficePackageSecurity.containsArabicScript(allText)

        val outline = buildString {
            appendLine("Document: ${file.name} (${paragraphs.size} paragraphs, ${tables.size} tables, $words words)")
            for (h in headings) {
                val indent = if (h.style.equals("Title", ignoreCase = true)) "" else "  ".repeat((h.headingLevel - 1).coerceAtLeast(0))
                appendLine("$indent${h.path} [${h.style}]: ${h.text}")
            }
            for (t in tables) {
                val preview = t.rows.firstOrNull()?.joinToString(" | ").orEmpty().take(80)
                appendLine("${t.path} [Table ${t.rowCount}x${t.colCount}]: $preview")
            }
        }.trimEnd()

        return DocxInspectResult(
            fileName = file.name,
            paragraphCount = paragraphs.size,
            tableCount = tables.size,
            wordCount = words,
            charCount = allText.length,
            hasArabicRtl = hasRtl,
            headings = headings,
            tables = tables,
            outlineText = outline,
        )
    }

    /**
     * Returns genuine document numeric statistics distinct from [inspect] outline.
     */
    fun stats(file: File): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val docBytes = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")?.value
            ?: throw IOException("DOCX archive '${file.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docBytes)
        val body = findBody(doc)

        val paragraphs = extractTopLevelParagraphs(body)
        val tables = extractTopLevelTables(body)
        val nonEmptyParas = paragraphs.count { it.text.isNotBlank() }
        val headingCount = paragraphs.count { it.headingLevel > 0 || it.style.equals("Title", ignoreCase = true) }
        val listItemCount = paragraphs.count { it.isListItem }
        val tableRowCount = tables.sumOf { it.rowCount }
        val tableCellCount = tables.sumOf { t -> t.rows.sumOf { it.size } }

        val allText = buildString {
            for (p in paragraphs) if (p.text.isNotBlank()) append(p.text).append('\n')
            for (t in tables) for (r in t.rows) {
                for (c in r) if (c.isNotBlank()) append(c).append(' ')
                append('\n')
            }
        }
        val words = allText.trim().takeIf { it.isNotEmpty() }?.split(WORD_SPLIT_RE)?.count { it.isNotEmpty() } ?: 0
        val avgWords = if (nonEmptyParas > 0) (words.toDouble() / nonEmptyParas.toDouble()) else 0.0
        val hasRtl = paragraphs.any { it.isRtl } || OfficePackageSecurity.containsArabicScript(allText)

        return JSONObject().apply {
            put("file", file.name)
            put("format", "docx")
            put("mode", "stats")
            put("paragraph_count", paragraphs.size)
            put("non_empty_paragraphs", nonEmptyParas)
            put("heading_count", headingCount)
            put("list_item_count", listItemCount)
            put("table_count", tables.size)
            put("table_row_count", tableRowCount)
            put("table_cell_count", tableCellCount)
            put("word_count", words)
            put("char_count", allText.length)
            put("avg_words_per_paragraph", String.format(java.util.Locale.US, "%.2f", avgWords).toDouble())
            put("has_arabic_rtl", hasRtl)
        }
    }

    fun read(
        file: File,
        path: String = "/",
        startParagraph: Int = 1,
        maxParagraphs: Int = 200,
    ): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val docBytes = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")?.value
            ?: throw IOException("DOCX archive '${file.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docBytes)
        val body = findBody(doc)
        val cleanPath = path.trim().ifBlank { "/" }

        if (cleanPath == "/" || cleanPath.equals("/body", ignoreCase = true)) {
            val allParas = extractTopLevelParagraphs(body)
            val allTables = extractTopLevelTables(body)
            val startIdx = (startParagraph.coerceAtLeast(1) - 1).coerceAtMost(allParas.size)
            val endIdx = (startIdx + maxParagraphs.coerceIn(1, 500)).coerceAtMost(allParas.size)
            val slice = allParas.subList(startIdx, endIdx)

            val pArr = JSONArray()
            for (p in slice) pArr.put(p.toJson())
            val tArr = JSONArray()
            for (t in allTables) tArr.put(t.toJson())

            val md = renderMarkdown(body)
            return JSONObject().apply {
                put("file", file.name)
                put("path", "/body")
                put("total_paragraphs", allParas.size)
                put("returned_paragraphs", slice.size)
                put("total_tables", allTables.size)
                put("paragraphs", pArr)
                put("tables", tArr)
                put("markdown", md)
            }
        }

        PARA_PATH_RE.matchEntire(cleanPath)?.let { m ->
            val targetIdx = m.groupValues[1].toInt()
            val paras = extractTopLevelParagraphs(body)
            val found = paras.getOrNull(targetIdx - 1)
                ?: throw IllegalArgumentException("Paragraph path '$cleanPath' out of range (1..${paras.size})")
            return found.toJson().put("file", file.name)
        }

        TBL_PATH_RE.matchEntire(cleanPath)?.let { m ->
            val tblIdx = m.groupValues[1].toInt()
            val tables = extractTopLevelTables(body)
            val found = tables.getOrNull(tblIdx - 1)
                ?: throw IllegalArgumentException("Table path '$cleanPath' out of range (1..${tables.size})")
            return found.toJson().put("file", file.name)
        }

        TBL_ROW_PATH_RE.matchEntire(cleanPath)?.let { m ->
            val tblIdx = m.groupValues[1].toInt()
            val rowIdx = m.groupValues[2].toInt()
            val tables = extractTopLevelTables(body)
            val tbl = tables.getOrNull(tblIdx - 1)
                ?: throw IllegalArgumentException("Table path '$cleanPath' out of range (1..${tables.size})")
            val row = tbl.rows.getOrNull(rowIdx - 1)
                ?: throw IllegalArgumentException("Row index $rowIdx out of range (1..${tbl.rows.size})")
            return JSONObject().apply {
                put("file", file.name)
                put("path", "/body/tbl[$tblIdx]/tr[$rowIdx]")
                put("cells", JSONArray(row))
            }
        }

        TBL_CELL_PATH_RE.matchEntire(cleanPath)?.let { m ->
            val tblIdx = m.groupValues[1].toInt()
            val rowIdx = m.groupValues[2].toInt()
            val cellIdx = m.groupValues[3].toInt()
            val tables = extractTopLevelTables(body)
            val tbl = tables.getOrNull(tblIdx - 1)
                ?: throw IllegalArgumentException("Table path '$cleanPath' out of range (1..${tables.size})")
            val row = tbl.rows.getOrNull(rowIdx - 1)
                ?: throw IllegalArgumentException("Row index $rowIdx out of range (1..${tbl.rows.size})")
            val cell = row.getOrNull(cellIdx - 1)
                ?: throw IllegalArgumentException("Cell index $cellIdx out of range (1..${row.size})")
            return JSONObject().apply {
                put("file", file.name)
                put("path", "/body/tbl[$tblIdx]/tr[$rowIdx]/tc[$cellIdx]")
                put("text", cell)
            }
        }

        throw IllegalArgumentException(
            "Unsupported DOCX path '$cleanPath'. Expected '/', '/body', '/body/p[N]', '/body/tbl[N]', '/body/tbl[N]/tr[R]', or '/body/tbl[N]/tr[R]/tc[C]'.",
        )
    }

    fun query(
        file: File,
        textContains: String = "",
        styleFilter: String = "",
    ): JSONArray {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val docBytes = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")?.value
            ?: throw IOException("DOCX archive '${file.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docBytes)
        val body = findBody(doc)
        val needle = textContains.trim()
        val styleNeed = styleFilter.trim()
        val hits = JSONArray()

        for (p in extractTopLevelParagraphs(body)) {
            val matchText = needle.isEmpty() || p.text.contains(needle, ignoreCase = true)
            val matchStyle = styleNeed.isEmpty() || p.style.equals(styleNeed, ignoreCase = true)
            if (matchText && matchStyle) {
                hits.put(p.toJson())
            }
        }
        if (styleNeed.isEmpty()) {
            for (t in extractTopLevelTables(body)) {
                t.rows.forEachIndexed { rIdx, row ->
                    row.forEachIndexed { cIdx, cellText ->
                        if (needle.isEmpty() || cellText.contains(needle, ignoreCase = true)) {
                            hits.put(
                                JSONObject()
                                    .put("path", "/body/tbl[${t.index}]/tr[${rIdx + 1}]/tc[${cIdx + 1}]")
                                    .put("type", "table_cell")
                                    .put("text", cellText),
                            )
                        }
                    }
                }
            }
        }
        return hits
    }

    // ---- L2 Edit Operations (preserving all other OOXML parts untouched) ----

    fun appendParagraph(
        file: File,
        spec: DocxParagraphSpec,
        insertIndex: Int? = null,
    ): String {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val docEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")
            ?: throw IOException("DOCX archive '${file.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docEntry.value)
        val body = findBody(doc)

        val newParaEl = createParagraphElement(doc, spec)
        val existingParas = directChildElements(body, W_NS, "p")
        val sectPr = directChildElements(body, W_NS, "sectPr").lastOrNull()

        val resultOneBasedIndex: Int
        if (insertIndex != null && insertIndex in 0 until existingParas.size) {
            body.insertBefore(newParaEl, existingParas[insertIndex])
            resultOneBasedIndex = insertIndex + 1
        } else if (sectPr != null) {
            body.insertBefore(newParaEl, sectPr)
            resultOneBasedIndex = existingParas.size + 1
        } else {
            body.appendChild(newParaEl)
            resultOneBasedIndex = existingParas.size + 1
        }

        entries[docEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
        OfficePackageSecurity.writeZipAtomically(file, entries)
        return "/body/p[$resultOneBasedIndex]"
    }

    fun appendTable(file: File, spec: DocxTableSpec): String {
        require(spec.rows.isNotEmpty()) { "Table must contain at least one row" }
        val entries = OfficePackageSecurity.readZipSafely(file)
        val docEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")
            ?: throw IOException("DOCX archive '${file.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docEntry.value)
        val body = findBody(doc)

        val existingTables = directChildElements(body, W_NS, "tbl")
        val newTblEl = createTableElement(doc, spec)
        val sectPr = directChildElements(body, W_NS, "sectPr").lastOrNull()
        if (sectPr != null) {
            body.insertBefore(newTblEl, sectPr)
        } else {
            body.appendChild(newTblEl)
        }
        entries[docEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
        OfficePackageSecurity.writeZipAtomically(file, entries)
        return "/body/tbl[${existingTables.size + 1}]"
    }

    fun setByPath(
        file: File,
        path: String,
        text: String,
        style: String? = null,
        bold: Boolean? = null,
        italic: Boolean? = null,
        rtl: Boolean? = null,
    ): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val docEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")
            ?: throw IOException("DOCX archive '${file.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docEntry.value)
        val body = findBody(doc)
        val cleanPath = path.trim()

        PARA_PATH_RE.matchEntire(cleanPath)?.let { m ->
            val idx = m.groupValues[1].toInt()
            val paras = directChildElements(body, W_NS, "p")
            val targetP = paras.getOrNull(idx - 1)
                ?: throw IllegalArgumentException("Paragraph path '$cleanPath' out of range (1..${paras.size})")
            replaceParagraphContent(doc, targetP, text, style, bold, italic, rtl)
            entries[docEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
            OfficePackageSecurity.writeZipAtomically(file, entries)
            return JSONObject().put("path", "/body/p[$idx]").put("updated", true).put("text", text)
        }

        TBL_CELL_PATH_RE.matchEntire(cleanPath)?.let { m ->
            val tblIdx = m.groupValues[1].toInt()
            val rowIdx = m.groupValues[2].toInt()
            val cellIdx = m.groupValues[3].toInt()
            val tbl = directChildElements(body, W_NS, "tbl").getOrNull(tblIdx - 1)
                ?: throw IllegalArgumentException("Table index $tblIdx out of range")
            val row = directChildElements(tbl, W_NS, "tr").getOrNull(rowIdx - 1)
                ?: throw IllegalArgumentException("Row index $rowIdx out of range")
            val tc = directChildElements(row, W_NS, "tc").getOrNull(cellIdx - 1)
                ?: throw IllegalArgumentException("Cell index $cellIdx out of range")
            val cellParas = directChildElements(tc, W_NS, "p")
            if (cellParas.isEmpty()) {
                tc.appendChild(
                    createParagraphElement(
                        doc,
                        DocxParagraphSpec(
                            text = text,
                            style = style ?: "Normal",
                            bold = bold == true,
                            italic = italic == true,
                            rtl = rtl,
                        ),
                    ),
                )
            } else {
                replaceParagraphContent(doc, cellParas[0], text, style, bold, italic, rtl)
                for (i in 1 until cellParas.size) {
                    tc.removeChild(cellParas[i])
                }
            }
            entries[docEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
            OfficePackageSecurity.writeZipAtomically(file, entries)
            return JSONObject()
                .put("path", "/body/tbl[$tblIdx]/tr[$rowIdx]/tc[$cellIdx]")
                .put("updated", true)
                .put("text", text)
        }

        throw IllegalArgumentException("setByPath supports '/body/p[N]' or '/body/tbl[N]/tr[R]/tc[C]', got '$cleanPath'")
    }

    fun removeByPath(file: File, path: String): Boolean {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val docEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")
            ?: throw IOException("DOCX archive '${file.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docEntry.value)
        val body = findBody(doc)
        val cleanPath = path.trim()

        PARA_PATH_RE.matchEntire(cleanPath)?.let { m ->
            val idx = m.groupValues[1].toInt()
            val paras = directChildElements(body, W_NS, "p")
            val target = paras.getOrNull(idx - 1)
                ?: throw IllegalArgumentException("Paragraph path '$cleanPath' out of range (1..${paras.size})")
            body.removeChild(target)
            entries[docEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
            OfficePackageSecurity.writeZipAtomically(file, entries)
            return true
        }

        TBL_PATH_RE.matchEntire(cleanPath)?.let { m ->
            val idx = m.groupValues[1].toInt()
            val tables = directChildElements(body, W_NS, "tbl")
            val target = tables.getOrNull(idx - 1)
                ?: throw IllegalArgumentException("Table path '$cleanPath' out of range (1..${tables.size})")
            body.removeChild(target)
            entries[docEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
            OfficePackageSecurity.writeZipAtomically(file, entries)
            return true
        }

        TBL_ROW_PATH_RE.matchEntire(cleanPath)?.let { m ->
            val tblIdx = m.groupValues[1].toInt()
            val rowIdx = m.groupValues[2].toInt()
            val tbl = directChildElements(body, W_NS, "tbl").getOrNull(tblIdx - 1)
                ?: throw IllegalArgumentException("Table index $tblIdx out of range")
            val rows = directChildElements(tbl, W_NS, "tr")
            val target = rows.getOrNull(rowIdx - 1)
                ?: throw IllegalArgumentException("Row index $rowIdx out of range (1..${rows.size})")
            tbl.removeChild(target)
            entries[docEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
            OfficePackageSecurity.writeZipAtomically(file, entries)
            return true
        }

        throw IllegalArgumentException(
            "removeByPath supports '/body/p[N]', '/body/tbl[N]', or '/body/tbl[N]/tr[R]', got '$cleanPath'",
        )
    }

    /**
     * Cross-run aware search & replace across paragraphs and table cells (matching even when Word
     * splits a single word across multiple `<w:r><w:t>` runs).
     */
    fun searchReplace(
        file: File,
        find: String,
        replace: String,
        caseSensitive: Boolean = true,
        pathScope: String = "/",
    ): DocxSearchReplaceResult {
        require(find.isNotEmpty()) { "Search string 'find' must not be empty" }
        val entries = OfficePackageSecurity.readZipSafely(file)
        val docEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")
            ?: throw IOException("DOCX archive '${file.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docEntry.value)
        val body = findBody(doc)

        val result = applySearchReplaceInDom(doc, body, find, replace, caseSensitive, pathScope)
        if (result.replacedCount > 0) {
            entries[docEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
            OfficePackageSecurity.writeZipAtomically(file, entries)
        }
        return result
    }

    private val TEMPLATE_PLACEHOLDER_RE = Regex("\\{\\{([^{}]+)\\}\\}")

    /**
     * OfficeCLI-inspired template merge: clones [templateFile] to [outFile] and replaces all
     * `{{key}}` placeholders across paragraphs and table cells atomically in a single pass
     * (preventing second-order re-interpolation and exponential `2^N` expansion).
     */
    fun mergeTemplate(
        templateFile: File,
        outFile: File,
        variables: Map<String, String>,
    ): DocxSearchReplaceResult {
        val entries = OfficePackageSecurity.readZipSafely(templateFile)
        val docEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "word/document.xml")
            ?: throw IOException("Template '${templateFile.name}' is missing word/document.xml")
        val doc = OfficePackageSecurity.parseXmlDomSafe(docEntry.value)
        val body = findBody(doc)

        val normalizedVars = HashMap<String, String>(variables.size * 2)
        for ((k, v) in variables) {
            val cleanKey = k.trim()
            if (cleanKey.isNotEmpty()) {
                normalizedVars[cleanKey] = v
            }
        }
        val result = if (normalizedVars.isEmpty()) {
            DocxSearchReplaceResult(0, 0, emptyList())
        } else {
            applyTransformInDom(doc, body, pathScope = "/") { seg ->
                if (!seg.contains("{{")) {
                    0 to seg
                } else {
                    var count = 0
                    val updated = TEMPLATE_PLACEHOLDER_RE.replace(seg) { m ->
                        val key = m.groupValues[1].trim()
                        val replacement = normalizedVars[key]
                        if (replacement != null) {
                            count++
                            replacement
                        } else {
                            m.value
                        }
                    }
                    count to updated
                }
            }
        }
        entries[docEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
        OfficePackageSecurity.writeZipAtomically(outFile, entries)
        return result
    }

    // ---- Internal DOM & XML Builders ----

    private fun applySearchReplaceInDom(
        doc: Document,
        body: Element,
        find: String,
        replace: String,
        caseSensitive: Boolean,
        pathScope: String,
    ): DocxSearchReplaceResult {
        val ignoreCase = !caseSensitive
        return applyTransformInDom(doc, body, pathScope) { seg ->
            val cnt = countOccurrences(seg, find, ignoreCase)
            if (cnt > 0) cnt to seg.replace(find, replace, ignoreCase = ignoreCase) else 0 to seg
        }
    }

    private fun applyTransformInDom(
        doc: Document,
        body: Element,
        pathScope: String,
        transform: (String) -> Pair<Int, String>,
    ): DocxSearchReplaceResult {
        val cleanScope = pathScope.trim().ifBlank { "/" }
        val targetPairs = mutableListOf<Pair<String, Element>>()

        val topParas = directChildElements(body, W_NS, "p")
        val topTables = directChildElements(body, W_NS, "tbl")

        when {
            cleanScope == "/" || cleanScope.equals("/body", ignoreCase = true) -> {
                topParas.forEachIndexed { i, p -> targetPairs += "/body/p[${i + 1}]" to p }
                topTables.forEachIndexed { tIdx, tbl ->
                    directChildElements(tbl, W_NS, "tr").forEachIndexed { rIdx, tr ->
                        directChildElements(tr, W_NS, "tc").forEachIndexed { cIdx, tc ->
                            directChildElements(tc, W_NS, "p").forEach { p ->
                                targetPairs += "/body/tbl[${tIdx + 1}]/tr[${rIdx + 1}]/tc[${cIdx + 1}]" to p
                            }
                        }
                    }
                }
            }
            PARA_PATH_RE.matches(cleanScope) -> {
                val idx = PARA_PATH_RE.matchEntire(cleanScope)!!.groupValues[1].toInt()
                val p = topParas.getOrNull(idx - 1)
                    ?: throw IllegalArgumentException("Paragraph path '$cleanScope' out of range")
                targetPairs += "/body/p[$idx]" to p
            }
            TBL_CELL_PATH_RE.matches(cleanScope) -> {
                val m = TBL_CELL_PATH_RE.matchEntire(cleanScope)!!
                val tIdx = m.groupValues[1].toInt()
                val rIdx = m.groupValues[2].toInt()
                val cIdx = m.groupValues[3].toInt()
                val tc = directChildElements(
                    directChildElements(
                        topTables.getOrNull(tIdx - 1) ?: throw IllegalArgumentException("Table $tIdx out of range"),
                        W_NS,
                        "tr",
                    ).getOrNull(rIdx - 1) ?: throw IllegalArgumentException("Row $rIdx out of range"),
                    W_NS,
                    "tc",
                ).getOrNull(cIdx - 1) ?: throw IllegalArgumentException("Cell $cIdx out of range")
                directChildElements(tc, W_NS, "p").forEach { p ->
                    targetPairs += "/body/tbl[$tIdx]/tr[$rIdx]/tc[$cIdx]" to p
                }
            }
            else -> throw IllegalArgumentException("Unsupported search scope '$cleanScope'")
        }

        var matched = 0
        val affected = LinkedHashSet<String>()
        for ((pPath, pEl) in targetPairs) {
            val paraMatched = transformInContainer(
                doc = doc,
                container = pEl,
                transform = transform,
            )
            if (paraMatched > 0) {
                matched += paraMatched
                affected += pPath
            }
        }
        return DocxSearchReplaceResult(matched, matched, affected.toList())
    }

    private fun countOccurrences(haystack: String, needle: String, ignoreCase: Boolean): Int {
        if (needle.isEmpty() || haystack.isEmpty()) return 0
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

    /**
     * Partitions [container]'s direct element children into contiguous plain-text `<w:r>` segments
     * split at every non-text / preserved node (`<w:hyperlink>`, bookmarks, runs containing
     * `<w:drawing>`/`<w:pict>`/`<w:object>`/fields, etc.) so search/replace and template merge never
     * reorder text across media/hyperlinks and never match phantom strings spanning intervening elements.
     */
    private fun transformInContainer(
        doc: Document,
        container: Element,
        transform: (String) -> Pair<Int, String>,
    ): Int {
        var totalMatched = 0
        val children = mutableListOf<Element>()
        var c = container.firstChild
        while (c != null) {
            if (c is Element) children += c
            c = c.nextSibling
        }

        val currentPlainRuns = mutableListOf<Element>()
        fun flushPlainRuns() {
            if (currentPlainRuns.isEmpty()) return
            val segText = extractRunsText(currentPlainRuns)
            val (segCount, updated) = transform(segText)
            if (segCount > 0) {
                totalMatched += segCount
                replacePlainRunSegmentPreservingStyle(doc, container, currentPlainRuns, updated)
            }
            currentPlainRuns.clear()
        }

        for (child in children) {
            val isWordEl = child.namespaceURI == W_NS
            if (isWordEl && child.localName == "r" && !hasPreservedNonTextRunChild(child)) {
                currentPlainRuns += child
            } else {
                flushPlainRuns()
                if (isWordEl && child.localName == "r") {
                    totalMatched += transformInPreservedRun(doc, child, transform)
                } else if (isWordEl && child.localName == "hyperlink") {
                    totalMatched += transformInContainer(doc, child, transform)
                }
            }
        }
        flushPlainRuns()
        return totalMatched
    }

    private fun extractRunsText(runs: List<Element>): String {
        val sb = StringBuilder()
        for (runEl in runs) {
            var c = runEl.firstChild
            while (c != null) {
                if (c is Element && c.namespaceURI == W_NS) {
                    when (c.localName) {
                        "t" -> sb.append(c.textContent.orEmpty())
                        "tab" -> sb.append('\t')
                        "br", "cr" -> sb.append('\n')
                    }
                }
                c = c.nextSibling
            }
        }
        return sb.toString()
    }

    private fun hasPreservedNonTextRunChild(runEl: Element): Boolean {
        var c = runEl.firstChild
        while (c != null) {
            if (c is Element) {
                val isTextualOrRpr = c.namespaceURI == W_NS &&
                    c.localName in setOf("rPr", "t", "tab", "br", "cr")
                if (!isTextualOrRpr) return true
            }
            c = c.nextSibling
        }
        return false
    }

    private fun replacePlainRunSegmentPreservingStyle(
        doc: Document,
        container: Element,
        segmentRuns: List<Element>,
        newText: String,
    ) {
        if (segmentRuns.isEmpty()) return
        val firstRun = segmentRuns.first()
        val existingRPr = segmentRuns.firstNotNullOfOrNull { firstDirectChild(it, W_NS, "rPr")?.cloneNode(true) }
        val newRun = doc.createElementNS(W_NS, "w:r")
        if (existingRPr != null) {
            newRun.appendChild(existingRPr)
        }
        appendLinesToRun(doc, newRun, newText)
        container.insertBefore(newRun, firstRun)
        for (oldRun in segmentRuns) {
            if (oldRun.parentNode === container) {
                container.removeChild(oldRun)
            }
        }
    }

    /**
     * Replaces contiguous `<w:t>`/`<w:tab>`/`<w:br>`/`<w:cr>` child segments inside a mixed run
     * containing embedded media/fields (`<w:drawing>`, `<w:pict>`, `<w:object>`, etc.) in place
     * without disturbing non-text children or matching across them.
     */
    private fun transformInPreservedRun(
        doc: Document,
        runEl: Element,
        transform: (String) -> Pair<Int, String>,
    ): Int {
        var totalMatched = 0
        val children = mutableListOf<Element>()
        var c = runEl.firstChild
        while (c != null) {
            if (c is Element) children += c
            c = c.nextSibling
        }

        val currentTextNodes = mutableListOf<Element>()
        fun flushTextNodes() {
            if (currentTextNodes.isEmpty()) return
            val sb = StringBuilder()
            for (el in currentTextNodes) {
                when (el.localName) {
                    "t" -> sb.append(el.textContent.orEmpty())
                    "tab" -> sb.append('\t')
                    "br", "cr" -> sb.append('\n')
                }
            }
            val segText = sb.toString()
            val (segCount, updated) = transform(segText)
            if (segCount > 0) {
                totalMatched += segCount
                val anchor = currentTextNodes.first()
                insertLinesBefore(doc, runEl, anchor, updated)
                for (oldEl in currentTextNodes) {
                    if (oldEl.parentNode === runEl) runEl.removeChild(oldEl)
                }
            }
            currentTextNodes.clear()
        }

        for (child in children) {
            if (child.namespaceURI == W_NS && child.localName in setOf("t", "tab", "br", "cr")) {
                currentTextNodes += child
            } else {
                flushTextNodes()
            }
        }
        flushTextNodes()
        return totalMatched
    }

    private fun insertLinesBefore(doc: Document, parent: Element, anchor: Node, rawText: String) {
        val clean = OfficePackageSecurity.stripIllegalXmlChars(rawText).replace("\r\n", "\n").replace('\r', '\n')
        val lines = clean.split('\n')
        lines.forEachIndexed { idx, line ->
            if (idx > 0) parent.insertBefore(doc.createElementNS(W_NS, "w:br"), anchor)
            val tEl = doc.createElementNS(W_NS, "w:t")
            tEl.setAttributeNS(XML_NS, "xml:space", "preserve")
            tEl.appendChild(doc.createTextNode(line))
            parent.insertBefore(tEl, anchor)
        }
    }

    private fun replaceParagraphContent(
        doc: Document,
        pEl: Element,
        newText: String,
        style: String?,
        bold: Boolean?,
        italic: Boolean?,
        rtl: Boolean?,
    ) {
        val effectiveRtl = rtl ?: OfficePackageSecurity.containsArabicScript(newText)
        var pPr = firstDirectChild(pEl, W_NS, "pPr")
        if (pPr == null && (style != null || effectiveRtl)) {
            pPr = doc.createElementNS(W_NS, "w:pPr")
            pEl.insertBefore(pPr, pEl.firstChild)
        }
        if (pPr != null && style != null) {
            val cleanStyle = OfficePackageSecurity.stripIllegalXmlChars(style).trim()
            if (cleanStyle.isNotEmpty()) {
                val existingStyle = firstDirectChild(pPr, W_NS, "pStyle")
                val styleEl = existingStyle ?: doc.createElementNS(W_NS, "w:pStyle").also { pPr.insertBefore(it, pPr.firstChild) }
                styleEl.setAttributeNS(W_NS, "w:val", cleanStyle)
            }
        }
        if (pPr != null) {
            if (effectiveRtl) {
                if (firstDirectChild(pPr, W_NS, "bidi") == null) {
                    pPr.appendChild(doc.createElementNS(W_NS, "w:bidi"))
                }
                if (firstDirectChild(pPr, W_NS, "jc") == null) {
                    val jc = doc.createElementNS(W_NS, "w:jc")
                    jc.setAttributeNS(W_NS, "w:val", "right")
                    pPr.appendChild(jc)
                }
            } else {
                firstDirectChild(pPr, W_NS, "bidi")?.let { pPr.removeChild(it) }
                firstDirectChild(pPr, W_NS, "jc")?.let { jcEl ->
                    if (getWordAttr(jcEl, "val").equals("right", ignoreCase = true)) {
                        pPr.removeChild(jcEl)
                    }
                }
            }
        }

        val existingRPr = if (bold == null && italic == null) {
            directChildElements(pEl, W_NS, "r").firstOrNull()?.let { firstDirectChild(it, W_NS, "rPr")?.cloneNode(true) }
        } else {
            null
        }
        val toRemove = mutableListOf<Node>()
        var child = pEl.firstChild
        while (child != null) {
            if (child is Element && !(child.namespaceURI == W_NS && child.localName == "pPr")) {
                toRemove += child
            }
            child = child.nextSibling
        }
        for (n in toRemove) pEl.removeChild(n)

        val runEl = doc.createElementNS(W_NS, "w:r")
        if (existingRPr != null) {
            val clonedRPr = existingRPr as? Element
            if (clonedRPr != null) {
                if (effectiveRtl) {
                    if (firstDirectChild(clonedRPr, W_NS, "rtl") == null) {
                        clonedRPr.appendChild(doc.createElementNS(W_NS, "w:rtl"))
                    }
                    if (firstDirectChild(clonedRPr, W_NS, "lang") == null) {
                        val lang = doc.createElementNS(W_NS, "w:lang")
                        lang.setAttributeNS(W_NS, "w:bidi", "ar-SA")
                        clonedRPr.appendChild(lang)
                    }
                } else {
                    firstDirectChild(clonedRPr, W_NS, "rtl")?.let { clonedRPr.removeChild(it) }
                }
            }
            runEl.appendChild(existingRPr)
        } else if (bold == true || italic == true || effectiveRtl) {
            val rPr = doc.createElementNS(W_NS, "w:rPr")
            if (bold == true) {
                rPr.appendChild(doc.createElementNS(W_NS, "w:b"))
                rPr.appendChild(doc.createElementNS(W_NS, "w:bCs"))
            }
            if (italic == true) {
                rPr.appendChild(doc.createElementNS(W_NS, "w:i"))
                rPr.appendChild(doc.createElementNS(W_NS, "w:iCs"))
            }
            if (effectiveRtl) {
                rPr.appendChild(doc.createElementNS(W_NS, "w:rtl"))
                val lang = doc.createElementNS(W_NS, "w:lang")
                lang.setAttributeNS(W_NS, "w:bidi", "ar-SA")
                rPr.appendChild(lang)
            }
            runEl.appendChild(rPr)
        }
        appendLinesToRun(doc, runEl, newText)
        pEl.appendChild(runEl)
    }

    private fun appendLinesToRun(doc: Document, runEl: Element, rawText: String) {
        val clean = OfficePackageSecurity.stripIllegalXmlChars(rawText).replace("\r\n", "\n").replace('\r', '\n')
        val lines = clean.split('\n')
        lines.forEachIndexed { idx, line ->
            if (idx > 0) runEl.appendChild(doc.createElementNS(W_NS, "w:br"))
            val tEl = doc.createElementNS(W_NS, "w:t")
            tEl.setAttributeNS(XML_NS, "xml:space", "preserve")
            tEl.appendChild(doc.createTextNode(line))
            runEl.appendChild(tEl)
        }
    }

    private fun createParagraphElement(doc: Document, spec: DocxParagraphSpec): Element {
        val effectiveStyle = when {
            spec.headingLevel in 1..6 -> "Heading${spec.headingLevel}"
            spec.style.isNotBlank() && spec.style != "Normal" -> spec.style
            spec.isBullet -> "ListParagraph"
            else -> "Normal"
        }
        val effectiveRtl = spec.rtl ?: OfficePackageSecurity.containsArabicScript(spec.text)
        val pEl = doc.createElementNS(W_NS, "w:p")

        val cleanEffectiveStyle = OfficePackageSecurity.stripIllegalXmlChars(effectiveStyle).trim().ifEmpty { "Normal" }
        val pPr = doc.createElementNS(W_NS, "w:pPr")
        if (cleanEffectiveStyle != "Normal") {
            val ps = doc.createElementNS(W_NS, "w:pStyle")
            ps.setAttributeNS(W_NS, "w:val", cleanEffectiveStyle)
            pPr.appendChild(ps)
        }
        if (effectiveRtl) {
            pPr.appendChild(doc.createElementNS(W_NS, "w:bidi"))
            val jc = doc.createElementNS(W_NS, "w:jc")
            jc.setAttributeNS(W_NS, "w:val", "right")
            pPr.appendChild(jc)
        }
        if (pPr.hasChildNodes()) pEl.appendChild(pPr)

        val displayText = if (spec.isBullet && !spec.text.startsWith("• ") && !spec.text.startsWith("- ")) {
            "• ${spec.text}"
        } else {
            spec.text
        }
        val rEl = doc.createElementNS(W_NS, "w:r")
        if (spec.bold || spec.italic || effectiveRtl) {
            val rPr = doc.createElementNS(W_NS, "w:rPr")
            if (spec.bold) {
                rPr.appendChild(doc.createElementNS(W_NS, "w:b"))
                rPr.appendChild(doc.createElementNS(W_NS, "w:bCs"))
            }
            if (spec.italic) {
                rPr.appendChild(doc.createElementNS(W_NS, "w:i"))
                rPr.appendChild(doc.createElementNS(W_NS, "w:iCs"))
            }
            if (effectiveRtl) {
                rPr.appendChild(doc.createElementNS(W_NS, "w:rtl"))
                val lang = doc.createElementNS(W_NS, "w:lang")
                lang.setAttributeNS(W_NS, "w:bidi", "ar-SA")
                rPr.appendChild(lang)
            }
            rEl.appendChild(rPr)
        }
        appendLinesToRun(doc, rEl, displayText)
        pEl.appendChild(rEl)
        return pEl
    }

    private fun createTableElement(doc: Document, spec: DocxTableSpec): Element {
        val colCount = spec.rows.maxOfOrNull { it.size }?.coerceAtLeast(1) ?: 1
        val colWidthTwips = (9360 / colCount).coerceAtLeast(1080)
        val tableRtl = spec.rtl ?: spec.rows.any { row -> row.any { OfficePackageSecurity.containsArabicScript(it) } }

        val tblEl = doc.createElementNS(W_NS, "w:tbl")
        val tblPr = doc.createElementNS(W_NS, "w:tblPr")
        val tblW = doc.createElementNS(W_NS, "w:tblW")
        tblW.setAttributeNS(W_NS, "w:w", "5000")
        tblW.setAttributeNS(W_NS, "w:type", "pct")
        tblPr.appendChild(tblW)
        if (tableRtl) {
            tblPr.appendChild(doc.createElementNS(W_NS, "w:bidiVisual"))
        }
        val borders = doc.createElementNS(W_NS, "w:tblBorders")
        for (edge in listOf("top", "left", "bottom", "right", "insideH", "insideV")) {
            val b = doc.createElementNS(W_NS, "w:$edge")
            b.setAttributeNS(W_NS, "w:val", "single")
            b.setAttributeNS(W_NS, "w:sz", "4")
            b.setAttributeNS(W_NS, "w:space", "0")
            b.setAttributeNS(W_NS, "w:color", "CBD5E1")
            borders.appendChild(b)
        }
        tblPr.appendChild(borders)
        tblEl.appendChild(tblPr)

        val tblGrid = doc.createElementNS(W_NS, "w:tblGrid")
        for (c in 0 until colCount) {
            val gc = doc.createElementNS(W_NS, "w:gridCol")
            gc.setAttributeNS(W_NS, "w:w", colWidthTwips.toString())
            tblGrid.appendChild(gc)
        }
        tblEl.appendChild(tblGrid)

        spec.rows.forEachIndexed { rIdx, rowVals ->
            val trEl = doc.createElementNS(W_NS, "w:tr")
            for (cIdx in 0 until colCount) {
                val cellText = rowVals.getOrElse(cIdx) { "" }
                val tcEl = doc.createElementNS(W_NS, "w:tc")
                val tcPr = doc.createElementNS(W_NS, "w:tcPr")
                val tcW = doc.createElementNS(W_NS, "w:tcW")
                tcW.setAttributeNS(W_NS, "w:w", colWidthTwips.toString())
                tcW.setAttributeNS(W_NS, "w:type", "dxa")
                tcPr.appendChild(tcW)
                if (rIdx == 0 && spec.headerBold) {
                    val shd = doc.createElementNS(W_NS, "w:shd")
                    shd.setAttributeNS(W_NS, "w:val", "clear")
                    shd.setAttributeNS(W_NS, "w:color", "auto")
                    shd.setAttributeNS(W_NS, "w:fill", "F1F5F9")
                    tcPr.appendChild(shd)
                }
                tcEl.appendChild(tcPr)
                val cellRtl = resolveTableCellRtl(spec.rtl, tableRtl, cellText)
                tcEl.appendChild(
                    createParagraphElement(
                        doc,
                        DocxParagraphSpec(
                            text = cellText,
                            bold = (rIdx == 0 && spec.headerBold),
                            rtl = cellRtl,
                        ),
                    ),
                )
                trEl.appendChild(tcEl)
            }
            tblEl.appendChild(trEl)
        }
        return tblEl
    }

    private fun buildParagraphXml(spec: DocxParagraphSpec): String {
        val effectiveStyle = when {
            spec.headingLevel in 1..6 -> "Heading${spec.headingLevel}"
            spec.style.isNotBlank() && spec.style != "Normal" -> spec.style
            spec.isBullet -> "ListParagraph"
            else -> "Normal"
        }
        val effectiveRtl = spec.rtl ?: OfficePackageSecurity.containsArabicScript(spec.text)
        val displayText = if (spec.isBullet && !spec.text.startsWith("• ") && !spec.text.startsWith("- ")) {
            "• ${spec.text}"
        } else {
            spec.text
        }
        val sb = StringBuilder()
        sb.append("<w:p>")
        if (effectiveStyle != "Normal" || effectiveRtl) {
            sb.append("<w:pPr>")
            if (effectiveStyle != "Normal") {
                sb.append("<w:pStyle w:val=\"").append(OfficePackageSecurity.escapeXml(effectiveStyle)).append("\"/>")
            }
            if (effectiveRtl) {
                sb.append("<w:bidi/><w:jc w:val=\"right\"/>")
            }
            sb.append("</w:pPr>")
        }
        sb.append("<w:r>")
        if (spec.bold || spec.italic || effectiveRtl) {
            sb.append("<w:rPr>")
            if (spec.bold) sb.append("<w:b/><w:bCs/>")
            if (spec.italic) sb.append("<w:i/><w:iCs/>")
            if (effectiveRtl) sb.append("<w:rtl/><w:lang w:bidi=\"ar-SA\"/>")
            sb.append("</w:rPr>")
        }
        val lines = displayText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        lines.forEachIndexed { idx, line ->
            if (idx > 0) sb.append("<w:br/>")
            sb.append("<w:t xml:space=\"preserve\">").append(OfficePackageSecurity.escapeXml(line)).append("</w:t>")
        }
        sb.append("</w:r></w:p>")
        return sb.toString()
    }

    private fun buildTableXml(spec: DocxTableSpec): String {
        if (spec.rows.isEmpty()) return ""
        val colCount = spec.rows.maxOf { it.size }.coerceAtLeast(1)
        val colWidthTwips = (9360 / colCount).coerceAtLeast(1080)
        val tableRtl = spec.rtl ?: spec.rows.any { row -> row.any { OfficePackageSecurity.containsArabicScript(it) } }
        val sb = StringBuilder()
        sb.append("<w:tbl><w:tblPr><w:tblW w:w=\"5000\" w:type=\"pct\"/>")
        if (tableRtl) sb.append("<w:bidiVisual/>")
        sb.append("<w:tblBorders>")
        for (edge in listOf("top", "left", "bottom", "right", "insideH", "insideV")) {
            sb.append("<w:$edge w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"CBD5E1\"/>")
        }
        sb.append("</w:tblBorders></w:tblPr><w:tblGrid>")
        repeat(colCount) { sb.append("<w:gridCol w:w=\"$colWidthTwips\"/>") }
        sb.append("</w:tblGrid>")
        spec.rows.forEachIndexed { rIdx, rowVals ->
            sb.append("<w:tr>")
            for (cIdx in 0 until colCount) {
                val cellText = rowVals.getOrElse(cIdx) { "" }
                sb.append("<w:tc><w:tcPr><w:tcW w:w=\"$colWidthTwips\" w:type=\"dxa\"/>")
                if (rIdx == 0 && spec.headerBold) {
                    sb.append("<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"F1F5F9\"/>")
                }
                sb.append("</w:tcPr>")
                val cellRtl = resolveTableCellRtl(spec.rtl, tableRtl, cellText)
                sb.append(
                    buildParagraphXml(
                        DocxParagraphSpec(
                            text = cellText,
                            bold = (rIdx == 0 && spec.headerBold),
                            rtl = cellRtl,
                        ),
                    ),
                )
                sb.append("</w:tc>")
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl>")
        return sb.toString()
    }

    private fun buildContentTypesXml(): String =
        OfficePackageSecurity.XML_DECL +
            "<Types xmlns=\"${OfficePackageSecurity.CT_NS}\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Override PartName=\"/word/document.xml\" ContentType=\"${CT_WORD_PREFIX}document.main+xml\"/>" +
            "<Override PartName=\"/word/styles.xml\" ContentType=\"${CT_WORD_PREFIX}styles+xml\"/>" +
            "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>" +
            "<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>" +
            "</Types>"

    private fun resolveTableCellRtl(explicitTableRtl: Boolean?, inferredTableRtl: Boolean, cellText: String): Boolean {
        if (explicitTableRtl != null) return explicitTableRtl
        if (OfficePackageSecurity.containsArabicScript(cellText)) return true
        if (cellText.any { it in 'A'..'Z' || it in 'a'..'z' }) return false
        return inferredTableRtl
    }

    private fun buildStylesXml(docRtl: Boolean): String {
        // Keep docDefaults bidi-neutral so pure-English paragraphs in mixed EN+AR documents never
        // inherit document-wide <w:bidi/>/<w:rtl/>; RTL paragraphs declare explicit <w:bidi/>+<w:rtl/>.
        val listIndentAttr = if (docRtl) "w:right=\"360\"" else "w:left=\"360\""
        return OfficePackageSecurity.XML_DECL +
            "<w:styles xmlns:w=\"$W_NS\">" +
            "<w:docDefaults>" +
            "<w:rPrDefault><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:cs=\"Arial\"/>" +
            "<w:sz w:val=\"22\"/><w:szCs w:val=\"22\"/><w:lang w:val=\"en-US\" w:bidi=\"ar-SA\"/></w:rPr></w:rPrDefault>" +
            "<w:pPrDefault><w:pPr><w:spacing w:after=\"120\" w:line=\"276\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault>" +
            "</w:docDefaults>" +
            "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"Title\"><w:name w:val=\"Title\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:pPr><w:spacing w:after=\"240\"/></w:pPr><w:rPr><w:b/><w:bCs/><w:color w:val=\"0F172A\"/><w:sz w:val=\"44\"/><w:szCs w:val=\"44\"/></w:rPr></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:pPr><w:keepNext/><w:spacing w:before=\"240\" w:after=\"120\"/></w:pPr><w:rPr><w:b/><w:bCs/><w:color w:val=\"1E3A8A\"/><w:sz w:val=\"32\"/><w:szCs w:val=\"32\"/></w:rPr></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"Heading2\"><w:name w:val=\"heading 2\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:pPr><w:keepNext/><w:spacing w:before=\"200\" w:after=\"80\"/></w:pPr><w:rPr><w:b/><w:bCs/><w:color w:val=\"1E40AF\"/><w:sz w:val=\"26\"/><w:szCs w:val=\"26\"/></w:rPr></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"Heading3\"><w:name w:val=\"heading 3\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:pPr><w:keepNext/><w:spacing w:before=\"160\" w:after=\"60\"/></w:pPr><w:rPr><w:b/><w:bCs/><w:color w:val=\"334155\"/><w:sz w:val=\"24\"/><w:szCs w:val=\"24\"/></w:rPr></w:style>" +
            "<w:style w:type=\"paragraph\" w:styleId=\"ListParagraph\"><w:name w:val=\"List Paragraph\"/><w:basedOn w:val=\"Normal\"/>" +
            "<w:pPr><w:ind $listIndentAttr/><w:spacing w:after=\"80\"/></w:pPr></w:style>" +
            "</w:styles>"
    }

    private fun buildAppPropsXml(): String =
        OfficePackageSecurity.XML_DECL +
            "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\">" +
            "<Application>Harmony Office Engine</Application>" +
            "</Properties>"

    private fun findBody(doc: Document): Element {
        val bodies = doc.getElementsByTagNameNS(W_NS, "body")
        if (bodies.length > 0) return bodies.item(0) as Element
        throw IOException("word/document.xml does not contain a <w:body> element")
    }

    private fun extractTopLevelParagraphs(body: Element): List<DocxParagraphInfo> {
        val out = ArrayList<DocxParagraphInfo>()
        val paras = directChildElements(body, W_NS, "p")
        paras.forEachIndexed { idx, pEl ->
            val pPr = firstDirectChild(pEl, W_NS, "pPr")
            val style = pPr?.let { firstDirectChild(it, W_NS, "pStyle") }?.let { getWordAttr(it, "val") }
                ?.ifBlank { "Normal" } ?: "Normal"
            val headingLevel = HEADING_STYLE_RE.matchEntire(style)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val isList = (pPr != null && firstDirectChild(pPr, W_NS, "numPr") != null) ||
                style.equals("ListParagraph", ignoreCase = true)
            val isRtl = (pPr != null && firstDirectChild(pPr, W_NS, "bidi") != null)
            val text = extractParagraphText(pEl)
            out += DocxParagraphInfo(
                index = idx + 1,
                path = "/body/p[${idx + 1}]",
                style = style,
                headingLevel = headingLevel,
                isListItem = isList,
                isRtl = isRtl || OfficePackageSecurity.containsArabicScript(text),
                text = text,
            )
        }
        return out
    }

    private fun extractTopLevelTables(body: Element): List<DocxTableInfo> {
        val out = ArrayList<DocxTableInfo>()
        val tables = directChildElements(body, W_NS, "tbl")
        tables.forEachIndexed { tIdx, tblEl ->
            val rows = ArrayList<List<String>>()
            for (trEl in directChildElements(tblEl, W_NS, "tr")) {
                val cells = ArrayList<String>()
                for (tcEl in directChildElements(trEl, W_NS, "tc")) {
                    val cellText = directChildElements(tcEl, W_NS, "p")
                        .map { extractParagraphText(it) }
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")
                    cells += cellText
                }
                rows += cells
            }
            val maxCols = rows.maxOfOrNull { it.size } ?: 0
            out += DocxTableInfo(
                index = tIdx + 1,
                path = "/body/tbl[${tIdx + 1}]",
                rowCount = rows.size,
                colCount = maxCols,
                rows = rows,
            )
        }
        return out
    }

    private fun extractParagraphText(pEl: Element): String {
        val sb = StringBuilder()
        fun walk(node: Node) {
            if (node is Element && node.namespaceURI == W_NS) {
                when (node.localName) {
                    "t" -> sb.append(node.textContent.orEmpty())
                    "tab" -> sb.append('\t')
                    "br", "cr" -> sb.append('\n')
                    "pPr", "rPr", "delText" -> return
                }
            }
            var c = node.firstChild
            while (c != null) {
                walk(c)
                c = c.nextSibling
            }
        }
        walk(pEl)
        return sb.toString()
    }

    private fun renderMarkdown(body: Element): String {
        val blocks = ArrayList<String>()
        var child = body.firstChild
        while (child != null) {
            if (child is Element && child.namespaceURI == W_NS) {
                when (child.localName) {
                    "p" -> {
                        val pPr = firstDirectChild(child, W_NS, "pPr")
                        val style = pPr?.let { firstDirectChild(it, W_NS, "pStyle") }?.let { getWordAttr(it, "val") }.orEmpty()
                        val lvl = when {
                            style.equals("Title", ignoreCase = true) -> 1
                            else -> HEADING_STYLE_RE.matchEntire(style)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        }
                        val txt = extractParagraphText(child).trim()
                        if (txt.isNotEmpty()) {
                            blocks += if (lvl in 1..6) "${"#".repeat(lvl)} $txt" else txt
                        }
                    }
                    "tbl" -> {
                        val rows = directChildElements(child, W_NS, "tr").map { tr ->
                            directChildElements(tr, W_NS, "tc").map { tc ->
                                directChildElements(tc, W_NS, "p")
                                    .joinToString(" ") { extractParagraphText(it).trim() }
                                    .replace("|", "\\|")
                                    .trim()
                            }
                        }
                        if (rows.isNotEmpty()) {
                            val cols = rows.maxOf { it.size }.coerceAtLeast(1)
                            val sb = StringBuilder()
                            sb.appendLine((0 until cols).joinToString(" | ", "| ", " |") { rows[0].getOrElse(it) { "" } })
                            sb.appendLine((0 until cols).joinToString(" | ", "| ", " |") { "---" })
                            for (r in 1 until rows.size) {
                                sb.appendLine((0 until cols).joinToString(" | ", "| ", " |") { rows[r].getOrElse(it) { "" } })
                            }
                            blocks += sb.toString().trimEnd()
                        }
                    }
                }
            }
            child = child.nextSibling
        }
        return blocks.joinToString("\n\n").trim()
    }

    private fun directChildElements(parent: Element, ns: String, localName: String): List<Element> {
        val out = ArrayList<Element>()
        var c = parent.firstChild
        while (c != null) {
            if (c is Element && c.namespaceURI == ns && c.localName == localName) {
                out += c
            }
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

    private fun getWordAttr(el: Element, localName: String): String {
        val nsVal = el.getAttributeNS(W_NS, localName)
        if (!nsVal.isNullOrEmpty()) return nsVal
        return el.getAttribute(localName).orEmpty()
    }
}
