// SPDX-License-Identifier: Apache-2.0
// Clean-room pure-Kotlin Excel (.xlsx) OOXML engine inspired by iOfficeAI/OfficeCLI (Apache-2.0).
package com.harmony.qwen4.office

import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.TreeMap
import kotlin.math.abs

data class XlsxSheetInput(
    val name: String,
    val rows: List<List<Any?>> = emptyList(),
    val headerBold: Boolean = true,
    val rtl: Boolean? = null,
)

data class XlsxCellRecord(
    val row: Int, // 1-based
    val col: Int, // 0-based
    val value: String,
    val type: String, // "string" | "number" | "boolean" | "formula" | "empty"
    val formula: String? = null,
    val styleIndex: Int? = null,
) {
    val ref: String get() = "${XlsxEngine.indexToColumnLetters(col)}$row"

    fun toJson(): JSONObject = JSONObject().apply {
        put("ref", ref)
        put("row", row)
        put("col", col + 1)
        put("type", type)
        put("value", value)
        if (!formula.isNullOrBlank()) put("formula", "=$formula")
    }
}

data class XlsxCellRange(
    val startRow: Int,
    val startCol: Int,
    val endRow: Int,
    val endCol: Int,
)

/**
 * Pure-Kotlin OOXML Excel (`.xlsx`) engine supporting L1 inspection/range-read/CSV/Markdown/query
 * and L2 workbook creation, cell updates, row appends, sheet addition, search/replace, basic
 * formula auto-evaluation (`SUM`, `AVERAGE`, `MIN`, `MAX`, `COUNT`, `COUNTA`, arithmetic), and
 * native Arabic RTL worksheet views.
 */
object XlsxEngine {

    const val SS_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    const val MAX_EXCEL_ROW: Int = 1_048_576
    const val MAX_EXCEL_COL: Int = 16_383 // Column XFD (0-based)
    const val MAX_READ_RANGE_COLS: Int = 128
    const val MAX_READ_RANGE_CELLS: Int = 50_000
    private const val CT_SS_PREFIX = "application/vnd.openxmlformats-officedocument.spreadsheetml."
    private const val XML_NS = "http://www.w3.org/XML/1998/namespace"

    private val CELL_REF_RE = Regex("^\\$?([A-Za-z]{1,3})\\$?(\\d+)$")
    private val SHEET_NUM_RE = Regex("^xl/worksheets/sheet(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
    private val FUNC_RANGE_RE = Regex("^([A-Za-z]+)\\(([^)]+)\\)$")
    private val BINARY_EXPR_RE = Regex("^([A-Za-z]{1,3}\\d+|[-+]?\\d+(?:\\.\\d+)?)\\s*([+\\-*/])\\s*([A-Za-z]{1,3}\\d+|[-+]?\\d+(?:\\.\\d+)?)$")
    private val NUMERIC_RE = Regex("^[-+]?(?:\\d+(?:\\.\\d+)?|\\.\\d+)(?:[eE][-+]?\\d+)?$")

    // ---- A1 Address Utilities ----

    fun columnLettersToIndex(letters: String): Int {
        var col = 0
        for (ch in letters.uppercase(Locale.ROOT)) {
            if (ch !in 'A'..'Z') throw IllegalArgumentException("Invalid column letters: '$letters'")
            col = col * 26 + (ch - 'A' + 1)
        }
        return (col - 1).coerceAtLeast(0)
    }

    fun indexToColumnLetters(index: Int): String {
        require(index >= 0) { "Column index must be >= 0, got $index" }
        var n = index + 1
        val sb = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.append(('A'.code + rem).toChar())
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }

    /** Parses an A1 cell reference into `(row1Based, col0Based)`, enforcing strict Excel limits (`1..1,048,576`, `A..XFD`). */
    fun parseCellRef(rawRef: String): Pair<Int, Int>? {
        val m = CELL_REF_RE.matchEntire(rawRef.trim()) ?: return null
        val col = columnLettersToIndex(m.groupValues[1])
        if (col !in 0..MAX_EXCEL_COL) return null
        val row = m.groupValues[2].toIntOrNull()?.takeIf { it in 1..MAX_EXCEL_ROW } ?: return null
        return row to col
    }

    /** Parses `A1`, `A1:D10`, `Sheet1!A1:D10`, or `/Sheet1/A1:D10` into `(optionalSheetName, range)`. */
    fun parseSheetAndRange(raw: String): Pair<String?, XlsxCellRange?> {
        val s = raw.trim()
        if (s.isEmpty() || s == "/") return null to null

        var sheetPart: String? = null
        var rangePart = s
        if (s.startsWith("/")) {
            val parts = s.trimStart('/').split('/').filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null to null
            sheetPart = parts[0]
            rangePart = parts.getOrNull(1).orEmpty()
        } else if ('!' in s) {
            sheetPart = s.substringBefore('!').trim().trim('\'')
            rangePart = s.substringAfter('!').trim()
        }

        if (rangePart.isEmpty()) return sheetPart to null
        val range = parseRangeOnly(rangePart)
            ?: throw IllegalArgumentException("Invalid Excel range '$raw' (expected e.g. A1 or A1:D10)")
        return sheetPart to range
    }

    fun parseRangeOnly(rangeStr: String): XlsxCellRange? {
        val clean = rangeStr.trim()
        if (clean.isEmpty()) return null
        val colon = clean.indexOf(':')
        return if (colon < 0) {
            val (r, c) = parseCellRef(clean) ?: return null
            XlsxCellRange(r, c, r, c)
        } else {
            val (r1, c1) = parseCellRef(clean.substring(0, colon)) ?: return null
            val (r2, c2) = parseCellRef(clean.substring(colon + 1)) ?: return null
            XlsxCellRange(
                startRow = minOf(r1, r2),
                startCol = minOf(c1, c2),
                endRow = maxOf(r1, r2),
                endCol = maxOf(c1, c2),
            )
        }
    }

    fun sanitizeSheetName(raw: String, fallback: String = "Sheet1"): String {
        val cleaned = raw.replace(Regex("[\\\\/*?:\\[\\]]"), " ").trim().take(31)
        return cleaned.ifBlank { fallback }
    }

    // ---- L2 Create ----

    fun create(
        outFile: File,
        sheets: List<XlsxSheetInput> = listOf(XlsxSheetInput("Sheet1")),
        rtl: Boolean? = null,
        creator: String = "Harmony Office",
    ): Long {
        val effectiveSheets = if (sheets.isEmpty()) listOf(XlsxSheetInput("Sheet1")) else sheets
        val usedNames = HashSet<String>()
        val normalizedSheets = effectiveSheets.mapIndexed { idx, s ->
            var base = sanitizeSheetName(s.name, "Sheet${idx + 1}")
            var candidate = base
            var suffix = 2
            while (!usedNames.add(candidate.lowercase(Locale.ROOT))) {
                candidate = "${base.take(28)}_$suffix"
                suffix++
            }
            s.copy(name = candidate)
        }

        val sharedStrings = ArrayList<String>()
        val sharedIndex = HashMap<String, Int>()
        fun internString(v: String): Int = sharedIndex.getOrPut(v) {
            val id = sharedStrings.size
            sharedStrings += v
            id
        }

        val entries = LinkedHashMap<String, ByteArray>()
        val sheetRelEntries = mutableListOf<Triple<String, String, String>>()
        val workbookSheetsXml = StringBuilder()
        val sheetOverrides = StringBuilder()

        normalizedSheets.forEachIndexed { idx, sheet ->
            val sheetNum = idx + 1
            val rId = "rId$sheetNum"
            val sheetPart = "xl/worksheets/sheet$sheetNum.xml"
            sheetRelEntries += Triple(
                rId,
                "http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet",
                "worksheets/sheet$sheetNum.xml",
            )
            workbookSheetsXml.append("<sheet name=\"")
                .append(OfficePackageSecurity.escapeXml(sheet.name))
                .append("\" sheetId=\"").append(sheetNum)
                .append("\" r:id=\"").append(rId).append("\"/>")
            sheetOverrides.append("<Override PartName=\"/xl/worksheets/sheet")
                .append(sheetNum)
                .append(".xml\" ContentType=\"${CT_SS_PREFIX}worksheet+xml\"/>")

            val grid = TreeMap<Int, TreeMap<Int, XlsxCellRecord>>()
            val sampleText = StringBuilder(sheet.name)
            sheet.rows.forEachIndexed { rIdx, rowVals ->
                val rowNum = rIdx + 1
                val rowMap = grid.getOrPut(rowNum) { TreeMap() }
                rowVals.forEachIndexed { cIdx, rawVal ->
                    if (rawVal != null) {
                        val sVal = rawVal.toString()
                        sampleText.append(' ').append(sVal)
                        val rec = classifyCellInput(
                            row = rowNum,
                            col = cIdx,
                            rawVal = rawVal,
                            styleIndex = if (rIdx == 0 && sheet.headerBold) 1 else null,
                        )
                        if (rec != null) rowMap[cIdx] = rec
                    }
                }
            }
            evaluateAllFormulasInGrid(grid)
            val sheetRtl = sheet.rtl ?: rtl ?: OfficePackageSecurity.containsArabicScript(sampleText.toString())
            val wsXml = buildWorksheetXml(
                grid = grid,
                internString = ::internString,
                isRtl = sheetRtl,
                tabSelected = (idx == 0),
            )
            entries[sheetPart] = wsXml.toByteArray(Charsets.UTF_8)
        }

        val stylesRelId = "rId${normalizedSheets.size + 1}"
        val ssRelId = "rId${normalizedSheets.size + 2}"
        sheetRelEntries += Triple(
            stylesRelId,
            "http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles",
            "styles.xml",
        )
        sheetRelEntries += Triple(
            ssRelId,
            "http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings",
            "sharedStrings.xml",
        )

        val contentTypesXml = OfficePackageSecurity.XML_DECL +
            "<Types xmlns=\"${OfficePackageSecurity.CT_NS}\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Override PartName=\"/xl/workbook.xml\" ContentType=\"${CT_SS_PREFIX}sheet.main+xml\"/>" +
            "<Override PartName=\"/xl/styles.xml\" ContentType=\"${CT_SS_PREFIX}styles+xml\"/>" +
            "<Override PartName=\"/xl/sharedStrings.xml\" ContentType=\"${CT_SS_PREFIX}sharedStrings+xml\"/>" +
            sheetOverrides.toString() +
            "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>" +
            "<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>" +
            "</Types>"

        val workbookXml = OfficePackageSecurity.XML_DECL +
            "<workbook xmlns=\"$SS_NS\" xmlns:r=\"${OfficePackageSecurity.DOC_REL_NS}\">" +
            "<sheets>$workbookSheetsXml</sheets></workbook>"

        val orderedEntries = LinkedHashMap<String, ByteArray>()
        orderedEntries["[Content_Types].xml"] = contentTypesXml.toByteArray(Charsets.UTF_8)
        orderedEntries["_rels/.rels"] = OfficePackageSecurity.relsXml(
            listOf(
                Triple("rId1", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument", "xl/workbook.xml"),
                Triple("rId2", "http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties", "docProps/core.xml"),
                Triple("rId3", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties", "docProps/app.xml"),
            ),
        ).toByteArray(Charsets.UTF_8)
        orderedEntries["xl/workbook.xml"] = workbookXml.toByteArray(Charsets.UTF_8)
        orderedEntries["xl/_rels/workbook.xml.rels"] = OfficePackageSecurity.relsXml(sheetRelEntries).toByteArray(Charsets.UTF_8)
        orderedEntries["xl/styles.xml"] = buildMinimalStylesXml().toByteArray(Charsets.UTF_8)
        orderedEntries["xl/sharedStrings.xml"] = buildSharedStringsXml(sharedStrings).toByteArray(Charsets.UTF_8)
        orderedEntries.putAll(entries)
        orderedEntries["docProps/core.xml"] = OfficePackageSecurity.corePropsXml(outFile.nameWithoutExtension, creator).toByteArray(Charsets.UTF_8)
        orderedEntries["docProps/app.xml"] = buildAppPropsXml(normalizedSheets.map { it.name }).toByteArray(Charsets.UTF_8)

        return OfficePackageSecurity.writeZipAtomically(outFile, orderedEntries)
    }

    // ---- L1 Inspect, Read & Query ----

    private data class ResolvedSheet(
        val index: Int, // 1-based
        val name: String,
        val partPath: String,
        val bytes: ByteArray,
    )

    fun inspect(file: File): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val sharedStrings = readSharedStrings(entries)
        val sheets = resolveOrderedSheets(entries)

        val sheetsArr = JSONArray()
        val outlineSb = StringBuilder()
        outlineSb.appendLine("Workbook: ${file.name} (${sheets.size} ${if (sheets.size == 1) "sheet" else "sheets"})")

        for (sh in sheets) {
            val parsed = parseWorksheetGrid(sh.bytes, sharedStrings)
            val dim = computeDimension(parsed.grid)
            val rowCount = parsed.grid.keys.maxOrNull() ?: 0
            val colCount = parsed.grid.values.flatMap { it.keys }.maxOrNull()?.plus(1) ?: 0
            val cellCount = parsed.grid.values.sumOf { it.size }
            val formulaCount = parsed.grid.values.sumOf { r -> r.values.count { !it.formula.isNullOrBlank() } }
            sheetsArr.put(
                JSONObject().apply {
                    put("index", sh.index)
                    put("name", sh.name)
                    put("path", "/${sh.name}")
                    put("dimension", dim)
                    put("rows", rowCount)
                    put("cols", colCount)
                    put("cells", cellCount)
                    put("formulas", formulaCount)
                    put("rtl", parsed.isRtl)
                },
            )
            outlineSb.appendLine("  /${sh.name} [$dim]: $rowCount rows x $colCount cols ($cellCount cells, $formulaCount formulas)")
        }

        return JSONObject().apply {
            put("file", file.name)
            put("format", "xlsx")
            put("sheet_count", sheets.size)
            put("sheets", sheetsArr)
            put("outline", outlineSb.toString().trimEnd())
        }
    }

    fun readRange(
        file: File,
        sheetSelector: String? = null,
        rangeA1: String? = null,
        maxRows: Int = 200,
        maxCols: Int = MAX_READ_RANGE_COLS,
    ): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val sharedStrings = readSharedStrings(entries)
        val sheets = resolveOrderedSheets(entries)
        if (sheets.isEmpty()) throw IOException("XLSX workbook '${file.name}' contains no worksheets")

        val (parsedSheetFromRange, parsedRange) = if (!rangeA1.isNullOrBlank()) {
            parseSheetAndRange(rangeA1)
        } else {
            null to null
        }
        val effectiveSheetSelector = sheetSelector?.takeIf { it.isNotBlank() } ?: parsedSheetFromRange
        val targetSheet = selectSheet(sheets, effectiveSheetSelector)
        val parsed = parseWorksheetGrid(targetSheet.bytes, sharedStrings)

        val maxRowInSheet = parsed.grid.keys.maxOrNull() ?: 0
        val maxColInSheet = parsed.grid.values.flatMap { it.keys }.maxOrNull() ?: -1

        val safeMaxRows = maxRows.coerceIn(1, 500)
        val safeMaxCols = maxCols.coerceIn(1, MAX_READ_RANGE_COLS)
        val startRow = parsedRange?.startRow ?: (parsed.grid.keys.minOrNull() ?: 1)
        val startCol = parsedRange?.startCol ?: 0
        val rawEndCol = parsedRange?.endCol ?: maxColInSheet.coerceAtLeast(startCol)
        val endCol = minOf(rawEndCol, startCol + safeMaxCols - 1)
        val colSpan = (endCol - startCol + 1).coerceAtLeast(1)
        val maxRowsByCellBudget = (MAX_READ_RANGE_CELLS / colSpan).coerceAtLeast(1)
        val effectiveMaxRows = minOf(safeMaxRows, maxRowsByCellBudget)
        val rawEndRow = parsedRange?.endRow ?: maxRowInSheet
        val endRow = minOf(rawEndRow, startRow + effectiveMaxRows - 1)
        val truncated = (rawEndCol > endCol) || (rawEndRow > endRow)

        val rowsMatrix = ArrayList<List<String>>()
        val cellsArr = JSONArray()
        val rowsJson = JSONArray()

        if (maxRowInSheet > 0 && maxColInSheet >= 0 && startRow <= endRow && startCol <= endCol) {
            for (r in startRow..endRow) {
                val rowMap = parsed.grid[r]
                if (parsedRange == null && rowMap.isNullOrEmpty()) continue
                val rowList = ArrayList<String>(endCol - startCol + 1)
                val rowJsonArr = JSONArray()
                for (c in startCol..endCol) {
                    val cell = rowMap?.get(c)
                    val v = cell?.value.orEmpty()
                    rowList += v
                    rowJsonArr.put(v)
                    if (cell != null) cellsArr.put(cell.toJson())
                }
                rowsMatrix += rowList
                rowsJson.put(rowJsonArr)
            }
        }

        val csv = formatCsv(rowsMatrix)
        val md = formatMarkdownTable(rowsMatrix)
        val effectiveDim = if (startRow <= endRow && startCol <= endCol && maxRowInSheet > 0) {
            "${indexToColumnLetters(startCol)}$startRow:${indexToColumnLetters(endCol)}$endRow"
        } else {
            "A1"
        }

        return JSONObject().apply {
            put("file", file.name)
            put("sheet", targetSheet.name)
            put("path", "/${targetSheet.name}/$effectiveDim")
            put("dimension", computeDimension(parsed.grid))
            put("row_count", rowsMatrix.size)
            put("col_count", if (rowsMatrix.isEmpty()) 0 else colSpan)
            if (truncated) put("truncated", true)
            put("rows", rowsJson)
            put("cells", cellsArr)
            put("csv", csv)
            put("markdown", md)
        }
    }

    fun query(
        file: File,
        textContains: String,
        sheetSelector: String? = null,
    ): JSONArray {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val sharedStrings = readSharedStrings(entries)
        val sheets = resolveOrderedSheets(entries)
        val targetSheets = if (!sheetSelector.isNullOrBlank()) {
            listOf(selectSheet(sheets, sheetSelector))
        } else {
            sheets
        }
        val needle = textContains.trim()
        val hits = JSONArray()
        for (sh in targetSheets) {
            val parsed = parseWorksheetGrid(sh.bytes, sharedStrings)
            for ((_, rowMap) in parsed.grid) {
                for ((_, cell) in rowMap) {
                    val matchVal = needle.isEmpty() || cell.value.contains(needle, ignoreCase = true)
                    val matchFormula = !cell.formula.isNullOrBlank() && cell.formula.contains(needle, ignoreCase = true)
                    if (matchVal || matchFormula) {
                        hits.put(
                            cell.toJson()
                                .put("sheet", sh.name)
                                .put("path", "/${sh.name}/${cell.ref}"),
                        )
                    }
                }
            }
        }
        return hits
    }

    // ---- L2 Edit Operations ----

    fun setCells(
        file: File,
        sheetSelector: String? = null,
        cells: Map<String, Any?>,
    ): JSONObject {
        require(cells.isNotEmpty()) { "cells map must not be empty" }
        val entries = OfficePackageSecurity.readZipSafely(file)
        val sharedStrings = readSharedStrings(entries).toMutableList()
        val sheets = resolveOrderedSheets(entries)
        val targetSheet = selectSheet(sheets, sheetSelector)
        val parsed = parseWorksheetGrid(targetSheet.bytes, sharedStrings)

        val updatedRefs = mutableListOf<String>()
        for ((rawKey, rawVal) in cells) {
            val cleanRef = rawKey.substringAfterLast('!').substringAfterLast('/').trim()
            val (r, c) = parseCellRef(cleanRef)
                ?: throw IllegalArgumentException("Invalid cell reference '$rawKey'")
            val rowMap = parsed.grid.getOrPut(r) { TreeMap() }
            if (rawVal == null || rawVal == JSONObject.NULL) {
                rowMap.remove(c)
                if (rowMap.isEmpty()) parsed.grid.remove(r)
            } else {
                val existingStyle = rowMap[c]?.styleIndex
                val rec = classifyCellInput(r, c, rawVal, styleIndex = existingStyle)
                if (rec == null) {
                    rowMap.remove(c)
                } else {
                    rowMap[c] = rec
                }
            }
            updatedRefs += "${indexToColumnLetters(c)}$r"
        }

        evaluateAllFormulasInGrid(parsed.grid)
        val hasArabic = parsed.grid.values.any { rm -> rm.values.any { OfficePackageSecurity.containsArabicScript(it.value) } }
        writeUpdatedWorksheetAndSharedStrings(
            entries = entries,
            sheetPartPath = targetSheet.partPath,
            grid = parsed.grid,
            sharedStrings = sharedStrings,
            isRtl = parsed.isRtl || hasArabic,
            tabSelected = parsed.tabSelected,
        )
        OfficePackageSecurity.writeZipAtomically(file, entries)

        val resultCells = JSONObject()
        for (ref in updatedRefs) {
            val (r, c) = parseCellRef(ref)!!
            resultCells.put(ref, parsed.grid[r]?.get(c)?.value ?: "")
        }
        return JSONObject().apply {
            put("file", file.name)
            put("sheet", targetSheet.name)
            put("updated_count", updatedRefs.size)
            put("dimension", computeDimension(parsed.grid))
            put("cells", resultCells)
        }
    }

    fun appendRows(
        file: File,
        sheetSelector: String? = null,
        rows: List<List<Any?>>,
    ): JSONObject {
        require(rows.isNotEmpty()) { "rows list must not be empty" }
        val entries = OfficePackageSecurity.readZipSafely(file)
        val sharedStrings = readSharedStrings(entries).toMutableList()
        val sheets = resolveOrderedSheets(entries)
        val targetSheet = selectSheet(sheets, sheetSelector)
        val parsed = parseWorksheetGrid(targetSheet.bytes, sharedStrings)

        val startRow = (parsed.grid.keys.maxOrNull() ?: 0) + 1
        rows.forEachIndexed { offset, rowVals ->
            val r = startRow + offset
            val rowMap = parsed.grid.getOrPut(r) { TreeMap() }
            rowVals.forEachIndexed { c, rawVal ->
                val rec = classifyCellInput(r, c, rawVal, styleIndex = null)
                if (rec != null) rowMap[c] = rec
            }
        }
        evaluateAllFormulasInGrid(parsed.grid)
        val hasArabic = parsed.grid.values.any { rm -> rm.values.any { OfficePackageSecurity.containsArabicScript(it.value) } }
        writeUpdatedWorksheetAndSharedStrings(
            entries = entries,
            sheetPartPath = targetSheet.partPath,
            grid = parsed.grid,
            sharedStrings = sharedStrings,
            isRtl = parsed.isRtl || hasArabic,
            tabSelected = parsed.tabSelected,
        )
        OfficePackageSecurity.writeZipAtomically(file, entries)
        return JSONObject().apply {
            put("file", file.name)
            put("sheet", targetSheet.name)
            put("appended_rows", rows.size)
            put("start_row", startRow)
            put("end_row", startRow + rows.size - 1)
            put("dimension", computeDimension(parsed.grid))
        }
    }

    fun addSheet(
        file: File,
        sheetInput: XlsxSheetInput,
    ): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val sharedStrings = readSharedStrings(entries).toMutableList()
        val existingSheets = resolveOrderedSheets(entries)
        val existingNamesLower = existingSheets.map { it.name.lowercase(Locale.ROOT) }.toSet()

        val cleanName = sanitizeSheetName(sheetInput.name, "Sheet${existingSheets.size + 1}")
        if (cleanName.lowercase(Locale.ROOT) in existingNamesLower) {
            throw IllegalArgumentException("Worksheet '$cleanName' already exists in '${file.name}'")
        }

        // Determine next numeric sheet filename
        val maxSheetNum = entries.keys.mapNotNull { SHEET_NUM_RE.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: existingSheets.size
        val nextNum = maxSheetNum + 1
        val newPartPath = "xl/worksheets/sheet$nextNum.xml"
        val relTarget = "worksheets/sheet$nextNum.xml"

        // Build new worksheet grid
        val grid = TreeMap<Int, TreeMap<Int, XlsxCellRecord>>()
        val sampleText = StringBuilder(cleanName)
        sheetInput.rows.forEachIndexed { rIdx, rowVals ->
            val r = rIdx + 1
            val rowMap = grid.getOrPut(r) { TreeMap() }
            rowVals.forEachIndexed { cIdx, rawVal ->
                if (rawVal != null) {
                    sampleText.append(' ').append(rawVal.toString())
                    val rec = classifyCellInput(r, cIdx, rawVal, styleIndex = if (rIdx == 0 && sheetInput.headerBold) 1 else null)
                    if (rec != null) rowMap[cIdx] = rec
                }
            }
        }
        evaluateAllFormulasInGrid(grid)
        val sheetRtl = sheetInput.rtl ?: OfficePackageSecurity.containsArabicScript(sampleText.toString())

        // Register relationship in xl/_rels/workbook.xml.rels
        val wbRelsEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "xl/_rels/workbook.xml.rels")
        val wbRelsDoc = if (wbRelsEntry != null) {
            OfficePackageSecurity.parseXmlDomSafe(wbRelsEntry.value)
        } else {
            OfficePackageSecurity.parseXmlDomSafe(
                (OfficePackageSecurity.XML_DECL + "<Relationships xmlns=\"${OfficePackageSecurity.REL_NS}\"/>").toByteArray(Charsets.UTF_8),
            )
        }
        val newRelId = allocateNextRelId(wbRelsDoc)
        val relEl = wbRelsDoc.createElementNS(OfficePackageSecurity.REL_NS, "Relationship")
        relEl.setAttribute("Id", newRelId)
        relEl.setAttribute("Type", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet")
        relEl.setAttribute("Target", relTarget)
        wbRelsDoc.documentElement.appendChild(relEl)
        entries[wbRelsEntry?.key ?: "xl/_rels/workbook.xml.rels"] = OfficePackageSecurity.serializeXmlDom(wbRelsDoc)

        // Register <sheet> in xl/workbook.xml
        val wbEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "xl/workbook.xml")
            ?: throw IOException("XLSX workbook '${file.name}' is missing xl/workbook.xml")
        val wbDoc = OfficePackageSecurity.parseXmlDomSafe(wbEntry.value)
        val sheetsEl = wbDoc.getElementsByTagNameNS(SS_NS, "sheets").let {
            if (it.length > 0) it.item(0) as Element
            else wbDoc.createElementNS(SS_NS, "sheets").also { el -> wbDoc.documentElement.appendChild(el) }
        }
        var maxSheetId = 0
        val existingSheetEls = sheetsEl.getElementsByTagNameNS(SS_NS, "sheet")
        for (i in 0 until existingSheetEls.length) {
            val sid = (existingSheetEls.item(i) as? Element)?.getAttribute("sheetId")?.toIntOrNull() ?: 0
            if (sid > maxSheetId) maxSheetId = sid
        }
        val newSheetEl = wbDoc.createElementNS(SS_NS, "sheet")
        newSheetEl.setAttribute("name", cleanName)
        newSheetEl.setAttribute("sheetId", (maxSheetId + 1).toString())
        newSheetEl.setAttributeNS(OfficePackageSecurity.DOC_REL_NS, "r:id", newRelId)
        sheetsEl.appendChild(newSheetEl)
        entries[wbEntry.key] = OfficePackageSecurity.serializeXmlDom(wbDoc)

        // Register Override in [Content_Types].xml
        ensureContentTypeOverride(entries, "/$newPartPath", "${CT_SS_PREFIX}worksheet+xml")

        // Write worksheet & updated sharedStrings
        writeUpdatedWorksheetAndSharedStrings(
            entries = entries,
            sheetPartPath = newPartPath,
            grid = grid,
            sharedStrings = sharedStrings,
            isRtl = sheetRtl,
            tabSelected = false,
        )
        OfficePackageSecurity.writeZipAtomically(file, entries)
        return JSONObject().apply {
            put("file", file.name)
            put("sheet", cleanName)
            put("path", "/$cleanName")
            put("sheet_index", existingSheets.size + 1)
            put("dimension", computeDimension(grid))
        }
    }

    fun searchReplace(
        file: File,
        find: String,
        replace: String,
        sheetSelector: String? = null,
        caseSensitive: Boolean = true,
    ): JSONObject {
        require(find.isNotEmpty()) { "Search string 'find' must not be empty" }
        val entries = OfficePackageSecurity.readZipSafely(file)
        val sharedStrings = readSharedStrings(entries).toMutableList()
        val sheets = resolveOrderedSheets(entries)
        val targets = if (!sheetSelector.isNullOrBlank()) {
            listOf(selectSheet(sheets, sheetSelector))
        } else {
            sheets
        }

        var matched = 0
        val affected = mutableListOf<String>()
        var anyModified = false

        for (sh in targets) {
            val parsed = parseWorksheetGrid(sh.bytes, sharedStrings)
            var sheetChanged = false
            for ((r, rowMap) in parsed.grid) {
                for ((c, cell) in rowMap.entries.toList()) {
                    if (cell.type == "string" && cell.value.contains(find, ignoreCase = !caseSensitive)) {
                        val cnt = countOccurrences(cell.value, find, ignoreCase = !caseSensitive)
                        if (cnt > 0) {
                            matched += cnt
                            val newVal = cell.value.replace(find, replace, ignoreCase = !caseSensitive)
                            rowMap[c] = cell.copy(value = newVal)
                            affected += "/${sh.name}/${cell.ref}"
                            sheetChanged = true
                        }
                    }
                }
            }
            if (sheetChanged) {
                anyModified = true
                writeUpdatedWorksheetAndSharedStrings(
                    entries = entries,
                    sheetPartPath = sh.partPath,
                    grid = parsed.grid,
                    sharedStrings = sharedStrings,
                    isRtl = parsed.isRtl,
                    tabSelected = parsed.tabSelected,
                )
            }
        }
        if (anyModified) {
            OfficePackageSecurity.writeZipAtomically(file, entries)
        }
        return JSONObject().apply {
            put("file", file.name)
            put("matched", matched)
            put("replaced", matched)
            put("affected_paths", JSONArray(affected))
        }
    }

    // ---- Internal Formula Evaluator (lightweight OfficeCLI-style calc on write) ----

    internal fun evaluateAllFormulasInGrid(grid: TreeMap<Int, TreeMap<Int, XlsxCellRecord>>) {
        // Fixed-point evaluation (up to 8 passes) handles multi-hop formula chains cleanly
        for (pass in 0 until 8) {
            var anyChanged = false
            for ((_, rowMap) in grid) {
                for ((c, cell) in rowMap.entries.toList()) {
                    val f = cell.formula?.trim() ?: continue
                    val computed = evaluateFormulaExpr(f, grid)
                    if (computed != null) {
                        val nextVal = formatNumber(computed)
                        if (nextVal != cell.value) {
                            rowMap[c] = cell.copy(value = nextVal)
                            anyChanged = true
                        }
                    }
                }
            }
            if (!anyChanged) break
        }
    }

    private fun evaluateFormulaExpr(
        expr: String,
        grid: TreeMap<Int, TreeMap<Int, XlsxCellRecord>>,
    ): Double? {
        val clean = expr.trim().removePrefix("=").trim()
        if (clean.isEmpty()) return null

        FUNC_RANGE_RE.matchEntire(clean)?.let { m ->
            val fn = m.groupValues[1].uppercase(Locale.ROOT)
            val argStr = m.groupValues[2].trim()
            val args = argStr.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val numbers = mutableListOf<Double>()
            var nonEmptyCount = 0
            for (arg in args) {
                val range = parseRangeOnly(arg)
                if (range != null) {
                    // Sparse TreeMap.subMap iteration evaluates 17B-cell ranges (e.g. B1:XFD1048576) in O(populated_cells)
                    for ((_, rowMap) in grid.subMap(range.startRow, true, range.endRow, true)) {
                        for ((_, cell) in rowMap.subMap(range.startCol, true, range.endCol, true)) {
                            if (cell.value.isNotEmpty()) nonEmptyCount++
                            cell.value.toDoubleOrNull()?.let { numbers += it }
                        }
                    }
                } else {
                    arg.toDoubleOrNull()?.let {
                        numbers += it
                        nonEmptyCount++
                    }
                }
            }
            return when (fn) {
                "SUM" -> numbers.sum()
                "AVERAGE", "AVG" -> if (numbers.isEmpty()) 0.0 else numbers.sum() / numbers.size.toDouble()
                "MIN" -> numbers.minOrNull() ?: 0.0
                "MAX" -> numbers.maxOrNull() ?: 0.0
                "COUNT" -> numbers.size.toDouble()
                "COUNTA" -> nonEmptyCount.toDouble()
                else -> null
            }
        }

        BINARY_EXPR_RE.matchEntire(clean)?.let { m ->
            val left = resolveOperandNumber(m.groupValues[1], grid) ?: return null
            val op = m.groupValues[2]
            val right = resolveOperandNumber(m.groupValues[3], grid) ?: return null
            return when (op) {
                "+" -> left + right
                "-" -> left - right
                "*" -> left * right
                "/" -> if (abs(right) < 1e-12) null else left / right
                else -> null
            }
        }

        return resolveOperandNumber(clean, grid)
    }

    private fun resolveOperandNumber(token: String, grid: TreeMap<Int, TreeMap<Int, XlsxCellRecord>>): Double? {
        token.toDoubleOrNull()?.let { return it }
        val (r, c) = parseCellRef(token) ?: return null
        return grid[r]?.get(c)?.value?.toDoubleOrNull()
    }

    private fun formatNumber(d: Double): String {
        if (!d.isFinite()) return "0"
        val asLong = d.toLong()
        return if (d == asLong.toDouble() && abs(d) < 1e15) {
            asLong.toString()
        } else {
            String.format(Locale.US, "%.6f", d).trimEnd('0').trimEnd('.')
        }
    }

    // ---- Internal XML Parsing & Writing ----

    private data class ParsedWorksheet(
        val grid: TreeMap<Int, TreeMap<Int, XlsxCellRecord>>,
        val isRtl: Boolean,
        val tabSelected: Boolean,
    )

    private fun classifyCellInput(
        row: Int,
        col: Int,
        rawVal: Any?,
        styleIndex: Int?,
    ): XlsxCellRecord? {
        if (rawVal == null || rawVal == JSONObject.NULL) return null
        return when (rawVal) {
            is Boolean -> XlsxCellRecord(row, col, if (rawVal) "TRUE" else "FALSE", "boolean", styleIndex = styleIndex)
            is Number -> XlsxCellRecord(row, col, formatNumber(rawVal.toDouble()), "number", styleIndex = styleIndex)
            else -> {
                val s = rawVal.toString()
                when {
                    s.startsWith("=") && s.length > 1 ->
                        XlsxCellRecord(row, col, "", "formula", formula = s.substring(1).trim(), styleIndex = styleIndex)
                    s.equals("true", ignoreCase = true) || s.equals("false", ignoreCase = true) ->
                        XlsxCellRecord(row, col, s.uppercase(Locale.ROOT), "boolean", styleIndex = styleIndex)
                    NUMERIC_RE.matches(s.trim()) && !(s.trim().length > 1 && s.trim().startsWith("0") && !s.trim().startsWith("0.")) ->
                        XlsxCellRecord(row, col, s.trim(), "number", styleIndex = styleIndex)
                    else ->
                        XlsxCellRecord(row, col, s, "string", styleIndex = styleIndex)
                }
            }
        }
    }

    private fun writeUpdatedWorksheetAndSharedStrings(
        entries: LinkedHashMap<String, ByteArray>,
        sheetPartPath: String,
        grid: TreeMap<Int, TreeMap<Int, XlsxCellRecord>>,
        sharedStrings: MutableList<String>,
        isRtl: Boolean,
        tabSelected: Boolean,
    ) {
        val ssIndex = HashMap<String, Int>(sharedStrings.size * 2)
        sharedStrings.forEachIndexed { i, s -> ssIndex.putIfAbsent(s, i) }
        fun intern(v: String): Int = ssIndex.getOrPut(v) {
            val id = sharedStrings.size
            sharedStrings += v
            id
        }

        val wsXml = buildWorksheetXml(
            grid = grid,
            internString = ::intern,
            isRtl = isRtl,
            tabSelected = tabSelected,
        )
        entries[sheetPartPath] = wsXml.toByteArray(Charsets.UTF_8)

        val ssKey = OfficePackageSecurity.findEntryIgnoreCase(entries, "xl/sharedStrings.xml")?.key
            ?: "xl/sharedStrings.xml"
        entries[ssKey] = buildSharedStringsXml(sharedStrings).toByteArray(Charsets.UTF_8)
        ensureContentTypeOverride(entries, "/$ssKey", "${CT_SS_PREFIX}sharedStrings+xml")
        ensureWorkbookSharedStringsRel(entries)
    }

    private fun ensureWorkbookSharedStringsRel(entries: LinkedHashMap<String, ByteArray>) {
        val relsEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "xl/_rels/workbook.xml.rels") ?: return
        val doc = OfficePackageSecurity.parseXmlDomSafe(relsEntry.value)
        val rels = doc.getElementsByTagNameNS(OfficePackageSecurity.REL_NS, "Relationship")
        for (i in 0 until rels.length) {
            val el = rels.item(i) as? Element ?: continue
            if (el.getAttribute("Type").endsWith("/sharedStrings")) return
        }
        val rId = allocateNextRelId(doc)
        val newRel = doc.createElementNS(OfficePackageSecurity.REL_NS, "Relationship")
        newRel.setAttribute("Id", rId)
        newRel.setAttribute("Type", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings")
        newRel.setAttribute("Target", "sharedStrings.xml")
        doc.documentElement.appendChild(newRel)
        entries[relsEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
    }

    private fun ensureContentTypeOverride(
        entries: LinkedHashMap<String, ByteArray>,
        partNameWithSlash: String,
        contentType: String,
    ) {
        val ctEntry = OfficePackageSecurity.findEntryIgnoreCase(entries, "[Content_Types].xml") ?: return
        val doc = OfficePackageSecurity.parseXmlDomSafe(ctEntry.value)
        val overrides = doc.getElementsByTagNameNS(OfficePackageSecurity.CT_NS, "Override")
        for (i in 0 until overrides.length) {
            val el = overrides.item(i) as? Element ?: continue
            if (el.getAttribute("PartName").equals(partNameWithSlash, ignoreCase = true)) return
        }
        val ov = doc.createElementNS(OfficePackageSecurity.CT_NS, "Override")
        ov.setAttribute("PartName", partNameWithSlash)
        ov.setAttribute("ContentType", contentType)
        doc.documentElement.appendChild(ov)
        entries[ctEntry.key] = OfficePackageSecurity.serializeXmlDom(doc)
    }

    private fun allocateNextRelId(relsDoc: Document): String {
        val nodes = relsDoc.getElementsByTagNameNS(OfficePackageSecurity.REL_NS, "Relationship")
        var maxId = 0
        for (i in 0 until nodes.length) {
            val id = (nodes.item(i) as? Element)?.getAttribute("Id").orEmpty()
            val num = id.removePrefix("rId").toIntOrNull() ?: 0
            if (num > maxId) maxId = num
        }
        return "rId${maxId + 1}"
    }

    private fun readSharedStrings(entries: Map<String, ByteArray>): List<String> {
        val ssBytes = OfficePackageSecurity.findEntryIgnoreCase(entries, "xl/sharedStrings.xml")?.value
            ?: return emptyList()
        val doc = OfficePackageSecurity.parseXmlDomSafe(ssBytes)
        val sis = doc.getElementsByTagNameNS(SS_NS, "si")
        val out = ArrayList<String>(sis.length)
        for (i in 0 until sis.length) {
            val si = sis.item(i) as? Element ?: continue
            val tNodes = si.getElementsByTagNameNS(SS_NS, "t")
            val sb = StringBuilder()
            for (j in 0 until tNodes.length) {
                sb.append(tNodes.item(j).textContent.orEmpty())
            }
            out += sb.toString()
        }
        return out
    }

    private fun resolveOrderedSheets(entries: Map<String, ByteArray>): List<ResolvedSheet> {
        val relTargets = LinkedHashMap<String, String>()
        OfficePackageSecurity.findEntryIgnoreCase(entries, "xl/_rels/workbook.xml.rels")?.let { relsEntry ->
            val doc = OfficePackageSecurity.parseXmlDomSafe(relsEntry.value)
            val rels = doc.getElementsByTagNameNS(OfficePackageSecurity.REL_NS, "Relationship")
            for (i in 0 until rels.length) {
                val el = rels.item(i) as? Element ?: continue
                val id = el.getAttribute("Id")
                val target = el.getAttribute("Target")
                if (id.isNotBlank() && target.isNotBlank()) {
                    relTargets[id] = OfficePackageSecurity.resolveRelationshipTarget(relsEntry.key, target)
                }
            }
        }

        val wbDefs = mutableListOf<Pair<String, String?>>()
        OfficePackageSecurity.findEntryIgnoreCase(entries, "xl/workbook.xml")?.let { wbEntry ->
            val doc = OfficePackageSecurity.parseXmlDomSafe(wbEntry.value)
            val sheetNodes = doc.getElementsByTagNameNS(SS_NS, "sheet")
            for (i in 0 until sheetNodes.length) {
                val el = sheetNodes.item(i) as? Element ?: continue
                val name = el.getAttribute("name").trim()
                val rId = el.getAttributeNS(OfficePackageSecurity.DOC_REL_NS, "id")
                    .ifBlank { el.getAttribute("r:id") }
                    .trim()
                if (name.isNotEmpty()) {
                    wbDefs += name to relTargets[rId]
                }
            }
        }

        val byLowerPath = entries.entries.associateBy { it.key.lowercase(Locale.ROOT) }
        val result = ArrayList<ResolvedSheet>()
        val usedLower = HashSet<String>()

        for ((name, resolvedPath) in wbDefs) {
            val lower = resolvedPath?.lowercase(Locale.ROOT) ?: continue
            val found = byLowerPath[lower] ?: continue
            if (usedLower.add(lower)) {
                result += ResolvedSheet(result.size + 1, name, found.key, found.value)
            }
        }
        // Fallback for numeric sheets without rels
        val numericRemaining = entries.entries
            .mapNotNull { e ->
                val m = SHEET_NUM_RE.matchEntire(e.key) ?: return@mapNotNull null
                val num = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                Triple(num, e.key, e.value)
            }
            .sortedBy { it.first }
        numericRemaining.forEachIndexed { idx, (num, key, bytes) ->
            if (usedLower.add(key.lowercase(Locale.ROOT))) {
                val fallbackName = wbDefs.getOrNull(idx)?.first ?: "Sheet$num"
                result += ResolvedSheet(result.size + 1, fallbackName, key, bytes)
            }
        }
        return result
    }

    private fun selectSheet(sheets: List<ResolvedSheet>, selector: String?): ResolvedSheet {
        val s = selector?.trim().orEmpty()
        if (s.isEmpty()) return sheets.first()
        sheets.firstOrNull { it.name.equals(s, ignoreCase = true) }?.let { return it }
        val idxNum = s.removePrefix("sheet[").removeSuffix("]").toIntOrNull()
        if (idxNum != null && idxNum in 1..sheets.size) {
            return sheets[idxNum - 1]
        }
        throw IllegalArgumentException(
            "Worksheet '$s' not found. Available sheets: ${sheets.joinToString(", ") { it.name }}",
        )
    }

    private fun parseWorksheetGrid(sheetBytes: ByteArray, sharedStrings: List<String>): ParsedWorksheet {
        val doc = OfficePackageSecurity.parseXmlDomSafe(sheetBytes)
        var isRtl = false
        var tabSelected = false
        val views = doc.getElementsByTagNameNS(SS_NS, "sheetView")
        if (views.length > 0) {
            val v = views.item(0) as Element
            isRtl = v.getAttribute("rightToLeft") in setOf("1", "true")
            tabSelected = v.getAttribute("tabSelected") in setOf("1", "true")
        }

        val grid = TreeMap<Int, TreeMap<Int, XlsxCellRecord>>()
        val rowNodes = doc.getElementsByTagNameNS(SS_NS, "row")
        for (i in 0 until rowNodes.length) {
            val rowEl = rowNodes.item(i) as? Element ?: continue
            val rowAttr = rowEl.getAttribute("r").toIntOrNull() ?: (i + 1)
            var nextCol = 0
            var child = rowEl.firstChild
            while (child != null) {
                if (child is Element && child.namespaceURI == SS_NS && child.localName == "c") {
                    val refAttr = child.getAttribute("r")
                    val parsedRef = parseCellRef(refAttr)
                    val rowNum = parsedRef?.first ?: rowAttr
                    val colIdx = parsedRef?.second ?: nextCol
                    nextCol = colIdx + 1

                    val tAttr = child.getAttribute("t")
                    val sAttr = child.getAttribute("s").toIntOrNull()
                    val formulaText = firstChildText(child, SS_NS, "f")
                    val vText = firstChildText(child, SS_NS, "v")

                    val (decodedValue, cellType) = when {
                        !formulaText.isNullOrEmpty() -> {
                            val cached = when (tAttr) {
                                "b" -> if (vText == "1") "TRUE" else "FALSE"
                                else -> vText.orEmpty()
                            }
                            cached to "formula"
                        }
                        tAttr == "s" -> {
                            val ssIdx = vText?.trim()?.toIntOrNull()
                            val str = if (ssIdx != null) sharedStrings.getOrElse(ssIdx) { "" } else ""
                            str to "string"
                        }
                        tAttr == "inlineStr" -> {
                            val sb = StringBuilder()
                            val tEls = child.getElementsByTagNameNS(SS_NS, "t")
                            for (k in 0 until tEls.length) sb.append(tEls.item(k).textContent.orEmpty())
                            sb.toString() to "string"
                        }
                        tAttr == "str" -> vText.orEmpty() to "string"
                        tAttr == "b" -> (if (vText?.trim() == "1") "TRUE" else "FALSE") to "boolean"
                        tAttr == "e" -> vText.orEmpty() to "error"
                        !vText.isNullOrEmpty() -> vText.trim() to "number"
                        else -> "" to "empty"
                    }

                    if (cellType != "empty" || !formulaText.isNullOrEmpty()) {
                        grid.getOrPut(rowNum) { TreeMap() }[colIdx] = XlsxCellRecord(
                            row = rowNum,
                            col = colIdx,
                            value = decodedValue,
                            type = cellType,
                            formula = formulaText?.trim(),
                            styleIndex = sAttr,
                        )
                    }
                }
                child = child.nextSibling
            }
        }
        return ParsedWorksheet(grid = grid, isRtl = isRtl, tabSelected = tabSelected)
    }

    private fun firstChildText(parent: Element, ns: String, localName: String): String? {
        var c = parent.firstChild
        while (c != null) {
            if (c is Element && c.namespaceURI == ns && c.localName == localName) {
                return c.textContent
            }
            c = c.nextSibling
        }
        return null
    }

    private fun computeDimension(grid: TreeMap<Int, TreeMap<Int, XlsxCellRecord>>): String {
        if (grid.isEmpty()) return "A1"
        val minRow = grid.firstKey()
        val maxRow = grid.lastKey()
        var minCol = Int.MAX_VALUE
        var maxCol = -1
        for (rm in grid.values) {
            if (rm.isNotEmpty()) {
                if (rm.firstKey() < minCol) minCol = rm.firstKey()
                if (rm.lastKey() > maxCol) maxCol = rm.lastKey()
            }
        }
        if (maxCol < 0) return "A1"
        val start = "${indexToColumnLetters(minCol)}$minRow"
        val end = "${indexToColumnLetters(maxCol)}$maxRow"
        return if (start == end) start else "$start:$end"
    }

    private fun buildWorksheetXml(
        grid: TreeMap<Int, TreeMap<Int, XlsxCellRecord>>,
        internString: (String) -> Int,
        isRtl: Boolean,
        tabSelected: Boolean,
    ): String {
        val dim = computeDimension(grid)
        val sb = StringBuilder()
        sb.append(OfficePackageSecurity.XML_DECL)
        sb.append("<worksheet xmlns=\"$SS_NS\">")
        sb.append("<dimension ref=\"$dim\"/>")
        sb.append("<sheetViews><sheetView")
        if (tabSelected) sb.append(" tabSelected=\"1\"")
        if (isRtl) sb.append(" rightToLeft=\"1\"")
        sb.append(" workbookViewId=\"0\"/></sheetViews>")
        sb.append("<sheetFormatPr defaultRowHeight=\"15\"/>")
        sb.append("<sheetData>")

        for ((rowNum, rowMap) in grid) {
            if (rowMap.isEmpty()) continue
            sb.append("<row r=\"").append(rowNum).append("\">")
            for ((_, cell) in rowMap) {
                val styleAttr = cell.styleIndex?.let { " s=\"$it\"" }.orEmpty()
                when {
                    !cell.formula.isNullOrBlank() -> {
                        val trimmedVal = cell.value.trim()
                        val (typeAttr, serializedVal) = when {
                            trimmedVal.isEmpty() -> "" to ""
                            trimmedVal.equals("TRUE", ignoreCase = true) -> " t=\"b\"" to "1"
                            trimmedVal.equals("FALSE", ignoreCase = true) -> " t=\"b\"" to "0"
                            trimmedVal.startsWith("#") && trimmedVal.length <= 16 -> " t=\"e\"" to trimmedVal
                            NUMERIC_RE.matches(trimmedVal) -> "" to trimmedVal
                            else -> " t=\"str\"" to cell.value
                        }
                        sb.append("<c r=\"").append(cell.ref).append("\"").append(typeAttr).append(styleAttr).append(">")
                        sb.append("<f>").append(OfficePackageSecurity.escapeXml(cell.formula)).append("</f>")
                        if (serializedVal.isNotEmpty()) {
                            sb.append("<v>").append(OfficePackageSecurity.escapeXml(serializedVal)).append("</v>")
                        }
                        sb.append("</c>")
                    }
                    cell.type == "number" -> {
                        sb.append("<c r=\"").append(cell.ref).append("\"").append(styleAttr).append(">")
                        sb.append("<v>").append(OfficePackageSecurity.escapeXml(cell.value)).append("</v></c>")
                    }
                    cell.type == "boolean" -> {
                        val bVal = if (cell.value.equals("TRUE", ignoreCase = true) || cell.value == "1") "1" else "0"
                        sb.append("<c r=\"").append(cell.ref).append("\" t=\"b\"").append(styleAttr).append(">")
                        sb.append("<v>").append(bVal).append("</v></c>")
                    }
                    else -> {
                        val idx = internString(cell.value)
                        sb.append("<c r=\"").append(cell.ref).append("\" t=\"s\"").append(styleAttr).append(">")
                        sb.append("<v>").append(idx).append("</v></c>")
                    }
                }
            }
            sb.append("</row>")
        }
        sb.append("</sheetData></worksheet>")
        return sb.toString()
    }

    private fun buildSharedStringsXml(sharedStrings: List<String>): String {
        val sb = StringBuilder()
        sb.append(OfficePackageSecurity.XML_DECL)
        sb.append("<sst xmlns=\"$SS_NS\" count=\"${sharedStrings.size}\" uniqueCount=\"${sharedStrings.size}\">")
        for (s in sharedStrings) {
            sb.append("<si><t xml:space=\"preserve\">")
                .append(OfficePackageSecurity.escapeXml(s))
                .append("</t></si>")
        }
        sb.append("</sst>")
        return sb.toString()
    }

    private fun buildMinimalStylesXml(): String =
        OfficePackageSecurity.XML_DECL +
            "<styleSheet xmlns=\"$SS_NS\">" +
            "<fonts count=\"2\">" +
            "<font><sz val=\"11\"/><name val=\"Calibri\"/></font>" +
            "<font><b/><sz val=\"11\"/><name val=\"Calibri\"/></font>" +
            "</fonts>" +
            "<fills count=\"2\">" +
            "<fill><patternFill patternType=\"none\"/></fill>" +
            "<fill><patternFill patternType=\"gray125\"/></fill>" +
            "</fills>" +
            "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>" +
            "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>" +
            "<cellXfs count=\"2\">" +
            "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>" +
            "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyFont=\"1\"/>" +
            "</cellXfs>" +
            "</styleSheet>"

    private fun buildAppPropsXml(sheetNames: List<String>): String {
        val titlesXml = sheetNames.joinToString("") {
            "<vt:lpstr>${OfficePackageSecurity.escapeXml(it)}</vt:lpstr>"
        }
        return OfficePackageSecurity.XML_DECL +
            "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\" " +
            "xmlns:vt=\"http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes\">" +
            "<Application>Harmony Office Engine</Application>" +
            "<TitlesOfParts><vt:vector size=\"${sheetNames.size}\" baseType=\"lpstr\">$titlesXml</vt:vector></TitlesOfParts>" +
            "</Properties>"
    }

    private fun formatCsv(rows: List<List<String>>): String {
        if (rows.isEmpty()) return ""
        return rows.joinToString("\n") { row ->
            row.joinToString(",") { cell ->
                if (cell.contains(',') || cell.contains('"') || cell.contains('\n') || cell.contains('\r')) {
                    "\"${cell.replace("\"", "\"\"")}\""
                } else {
                    cell
                }
            }
        }
    }

    private fun formatMarkdownTable(rows: List<List<String>>): String {
        if (rows.isEmpty()) return ""
        val cols = rows.maxOf { it.size }.coerceAtLeast(1)
        val sb = StringBuilder()
        fun fmt(r: List<String>) = (0 until cols).joinToString(" | ", "| ", " |") {
            r.getOrElse(it) { "" }.replace("|", "\\|").replace("\n", " ")
        }
        sb.appendLine(fmt(rows[0]))
        sb.appendLine((0 until cols).joinToString(" | ", "| ", " |") { "---" })
        for (i in 1 until rows.size) {
            sb.appendLine(fmt(rows[i]))
        }
        return sb.toString().trimEnd()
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
}
