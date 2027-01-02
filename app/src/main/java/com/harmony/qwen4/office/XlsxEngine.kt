// SPDX-License-Identifier: Apache-2.0
// Clean-room pure-Kotlin Excel (.xlsx) OOXML engine inspired by iOfficeAI/OfficeCLI (Apache-2.0).
package com.harmony.qwen4.office

import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

data class XlsxSheetInput(
    val name: String,
    val rows: List<List<Any?>> = emptyList(),
    val headerBold: Boolean = true,
    val rtl: Boolean? = null,
    val allowFormulas: Boolean = true,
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
    const val MAX_FORMULA_LENGTH: Int = 512
    const val MAX_FORMULA_ARGS: Int = 64
    const val MAX_FORMULA_CELL_VISITS: Int = 250_000
    const val MAX_READ_RANGE_COLS: Int = 128
    const val MAX_READ_RANGE_CELLS: Int = 50_000
    const val MAX_READ_OUTPUT_CHARS: Int = 24_000
    const val FORMAT_MARKDOWN: String = "markdown"
    const val FORMAT_CSV: String = "csv"
    const val FORMAT_ROWS: String = "rows"
    const val FORMAT_CELLS: String = "cells"
    const val FORMAT_FULL: String = "full"
    private const val CT_SS_PREFIX = "application/vnd.openxmlformats-officedocument.spreadsheetml."
    private const val XML_NS = "http://www.w3.org/XML/1998/namespace"

    private val CELL_REF_RE = Regex("^\\$?([A-Za-z]{1,3})\\$?(\\d+)$")
    private val SHEET_NUM_RE = Regex("^xl/worksheets/sheet(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
    private val FUNC_CALL_RE = Regex("^([A-Za-z_][A-Za-z0-9_.]*)\\((.*)\\)$", RegexOption.DOT_MATCHES_ALL)
    private val ANY_FUNC_NAME_RE = Regex("([A-Za-z_][A-Za-z0-9_.]*)\\s*\\(")
    private val BINARY_EXPR_RE = Regex("^([A-Za-z]{1,3}\\d+|[-+]?\\d+(?:\\.\\d+)?)\\s*([+\\-*/])\\s*([A-Za-z]{1,3}\\d+|[-+]?\\d+(?:\\.\\d+)?)$")
    private val NUMERIC_RE = Regex("^[-+]?(?:\\d+(?:\\.\\d+)?|\\.\\d+)(?:[eE][-+]?\\d+)?$")
    private val SAFE_FORMULA_FUNCTIONS: Set<String> = setOf(
        "SUM", "AVERAGE", "AVG", "MIN", "MAX", "COUNT", "COUNTA", "COUNTIF", "SUMIF",
        "IF", "IFERROR", "AND", "OR", "NOT", "ABS", "ROUND", "ROUNDUP", "ROUNDDOWN",
        "FLOOR", "CEILING", "INT", "MOD", "SQRT", "POWER", "PRODUCT", "MEDIAN", "STDEV",
        "LEN", "LEFT", "RIGHT", "MID", "UPPER", "LOWER", "TRIM", "CONCAT", "CONCATENATE",
        "VLOOKUP", "INDEX", "MATCH",
    )
    private val DANGEROUS_DDE_RE = Regex("(?i)\\b(?:cmd|powershell|mshta|wscript|cscript|regsvr32|rundll32|msexcel|dde|exec|system|shell|hyperlink|webservice|importxml|importhtml|importdata|importfeed|importrange|filterxml|rtd|call|register)\\b")
    private val EXTERNAL_URL_SCHEME_RE = Regex("(?i)\\b(?:https?|ftp|file|smb|ldap|data|javascript|vbscript)\\s*:")

    /**
     * Checks whether a formula body (without leading `=`) is strictly safe for OOXML `<f>` emission:
     * blocks DDE pipes (`|`), external workbook / UNC / HTTP references (`[`, `]`, `\\`, `//`, URL schemes,
     * single-quoted path/bracket references), external command/network functions (`CMD`, `HYPERLINK`,
     * `WEBSERVICE`, `IMPORT*`, `RTD`, `CALL`, etc.), and any function outside [SAFE_FORMULA_FUNCTIONS].
     */
    fun isSafeFormulaExpression(formulaBody: String): Boolean {
        val body = formulaBody.trim()
        if (body.isEmpty() || body.length > MAX_FORMULA_LENGTH) return false
        // Strip double-quoted string literals so Arabic/English string labels inside =IF(...) are allowed
        val outsideQuotes = StringBuilder(body.length)
        var inDoubleQuote = false
        var inSingleQuote = false
        var i = 0
        while (i < body.length) {
            val ch = body[i]
            if (!inSingleQuote && ch == '"') {
                if (inDoubleQuote && i + 1 < body.length && body[i + 1] == '"') {
                    i += 2
                    continue
                }
                inDoubleQuote = !inDoubleQuote
            } else if (!inDoubleQuote) {
                if (ch == '\'') {
                    if (inSingleQuote && i + 1 < body.length && body[i + 1] == '\'') {
                        outsideQuotes.append("''")
                        i += 2
                        continue
                    }
                    inSingleQuote = !inSingleQuote
                    outsideQuotes.append(ch)
                } else {
                    if (inSingleQuote && (ch == '[' || ch == ']' || ch == '\\' || ch == '/' || ch == ':' || ch == '|')) {
                        return false
                    }
                    outsideQuotes.append(ch)
                }
            }
            i++
        }
        val unquoted = outsideQuotes.toString()
        if (unquoted.contains('|') || unquoted.contains('[') || unquoted.contains(']')) return false
        if (unquoted.contains("\\\\") || unquoted.contains("//")) return false
        if (EXTERNAL_URL_SCHEME_RE.containsMatchIn(unquoted)) return false
        if (DANGEROUS_DDE_RE.containsMatchIn(unquoted)) return false
        for (m in ANY_FUNC_NAME_RE.findAll(unquoted)) {
            val fn = m.groupValues[1].uppercase(Locale.ROOT)
            if (fn !in SAFE_FORMULA_FUNCTIONS) return false
        }
        return true
    }

    /**
     * Returns true when a raw cell string starts with a spreadsheet formula-injection trigger
     * (`=`, `+`, `-`, `@`, `\t`, `\r`) and is NOT a plain numeric value like `-42.5`.
     */
    fun isFormulaInjectionPrefix(raw: String): Boolean {
        if (raw.isEmpty()) return false
        val c0 = raw[0]
        if (c0 == '\t' || c0 == '\r' || c0 == '=' || c0 == '@') return true
        if (c0 == '+' || c0 == '-') {
            return !NUMERIC_RE.matches(raw.trim())
        }
        return false
    }

    /**
     * Neutralizes formula-injection prefixes (`=`, `+`, `-`, `@`, `\t`, `\r`) for untrusted CSV
     * export/import cells so desktop spreadsheet apps treat them strictly as literal text.
     */
    fun neutralizeFormulaInjection(raw: String): String =
        if (isFormulaInjectionPrefix(raw)) "'$raw" else raw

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
                            allowFormulas = sheet.allowFormulas,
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

    /**
     * Returns genuine workbook-wide & per-sheet numeric statistics distinct from [inspect] outline.
     */
    fun stats(file: File): JSONObject {
        val entries = OfficePackageSecurity.readZipSafely(file)
        val sharedStrings = readSharedStrings(entries)
        val sheets = resolveOrderedSheets(entries)

        var totalRows = 0
        var maxCols = 0
        var totalCells = 0
        var numericCells = 0
        var stringCells = 0
        var booleanCells = 0
        var formulaCells = 0
        var globalNumCount = 0
        var globalNumSum = 0.0
        var globalNumMin = Double.POSITIVE_INFINITY
        var globalNumMax = Double.NEGATIVE_INFINITY

        val perSheetStats = JSONArray()
        for (sh in sheets) {
            val parsed = parseWorksheetGrid(sh.bytes, sharedStrings)
            val rows = parsed.grid.keys.maxOrNull() ?: 0
            val cols = parsed.grid.values.flatMap { it.keys }.maxOrNull()?.plus(1) ?: 0
            var shCells = 0
            var shNumeric = 0
            var shString = 0
            var shBool = 0
            var shFormula = 0
            var shNumSum = 0.0
            var shNumMin = Double.POSITIVE_INFINITY
            var shNumMax = Double.NEGATIVE_INFINITY

            for (rowMap in parsed.grid.values) {
                for (cell in rowMap.values) {
                    shCells++
                    if (!cell.formula.isNullOrBlank()) shFormula++
                    when (cell.type) {
                        "number" -> shNumeric++
                        "boolean" -> shBool++
                        "string" -> shString++
                        "formula" -> {
                            if (cell.value.toDoubleOrNull() != null) shNumeric++
                            else if (cell.value.equals("TRUE", true) || cell.value.equals("FALSE", true)) shBool++
                            else if (cell.value.isNotEmpty()) shString++
                        }
                    }
                    val numVal = cell.value.toDoubleOrNull()
                    if (numVal != null && numVal.isFinite()) {
                        shNumSum += numVal
                        if (numVal < shNumMin) shNumMin = numVal
                        if (numVal > shNumMax) shNumMax = numVal
                        globalNumCount++
                        globalNumSum += numVal
                        if (numVal < globalNumMin) globalNumMin = numVal
                        if (numVal > globalNumMax) globalNumMax = numVal
                    }
                }
            }

            totalRows += rows
            if (cols > maxCols) maxCols = cols
            totalCells += shCells
            numericCells += shNumeric
            stringCells += shString
            booleanCells += shBool
            formulaCells += shFormula

            val shObj = JSONObject().apply {
                put("index", sh.index)
                put("name", sh.name)
                put("rows", rows)
                put("cols", cols)
                put("non_empty_cells", shCells)
                put("numeric_cells", shNumeric)
                put("string_cells", shString)
                put("boolean_cells", shBool)
                put("formula_cells", shFormula)
                if (shNumeric > 0 && shNumMin.isFinite() && shNumMax.isFinite()) {
                    put(
                        "numeric_summary",
                        JSONObject()
                            .put("count", shNumeric)
                            .put("min", formatNumber(shNumMin))
                            .put("max", formatNumber(shNumMax))
                            .put("sum", formatNumber(shNumSum))
                            .put("mean", formatNumber(shNumSum / shNumeric.toDouble())),
                    )
                }
            }
            perSheetStats.put(shObj)
        }

        return JSONObject().apply {
            put("file", file.name)
            put("format", "xlsx")
            put("mode", "stats")
            put("sheet_count", sheets.size)
            put("total_rows", totalRows)
            put("max_cols", maxCols)
            put("total_cells", totalCells)
            put("numeric_cells", numericCells)
            put("string_cells", stringCells)
            put("boolean_cells", booleanCells)
            put("formula_cells", formulaCells)
            if (globalNumCount > 0 && globalNumMin.isFinite() && globalNumMax.isFinite()) {
                put(
                    "numeric_summary",
                    JSONObject()
                        .put("count", globalNumCount)
                        .put("min", formatNumber(globalNumMin))
                        .put("max", formatNumber(globalNumMax))
                        .put("sum", formatNumber(globalNumSum))
                        .put("mean", formatNumber(globalNumSum / globalNumCount.toDouble())),
                )
            }
            put("per_sheet_stats", perSheetStats)
        }
    }

    fun readRange(
        file: File,
        sheetSelector: String? = null,
        rangeA1: String? = null,
        maxRows: Int = 200,
        maxCols: Int = MAX_READ_RANGE_COLS,
        format: String = FORMAT_MARKDOWN,
        maxOutputChars: Int = MAX_READ_OUTPUT_CHARS,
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

        val safeMaxRows = maxRows.coerceIn(1, 500)
        val safeMaxCols = maxCols.coerceIn(1, MAX_READ_RANGE_COLS)
        val safeOutputChars = maxOutputChars.coerceAtLeast(1_024)
        val requestedFormat = when (format.trim().lowercase(Locale.ROOT)) {
            FORMAT_CSV -> FORMAT_CSV
            FORMAT_ROWS -> FORMAT_ROWS
            FORMAT_CELLS -> FORMAT_CELLS
            FORMAT_FULL -> FORMAT_FULL
            else -> FORMAT_MARKDOWN
        }

        val parsed = parseWorksheetGrid(targetSheet.bytes, sharedStrings)
        val maxRowInSheet = parsed.grid.keys.maxOrNull() ?: 0
        val maxColInSheet = parsed.grid.values.flatMap { it.keys }.maxOrNull() ?: -1

        val startRow = (parsedRange?.startRow ?: (parsed.grid.keys.minOrNull() ?: 1)).coerceIn(1, MAX_EXCEL_ROW)
        val startCol = (parsedRange?.startCol ?: 0).coerceIn(0, MAX_EXCEL_COL)
        val rawEndCol = (parsedRange?.endCol ?: maxColInSheet.coerceAtLeast(startCol)).coerceIn(0, MAX_EXCEL_COL)
        val endCol = minOf(rawEndCol.toLong(), startCol.toLong() + safeMaxCols.toLong() - 1L)
            .coerceIn(0L, MAX_EXCEL_COL.toLong()).toInt()
        val colSpan = (endCol - startCol + 1).coerceAtLeast(1)
        val maxRowsByCellBudget = (MAX_READ_RANGE_CELLS / colSpan).coerceAtLeast(1)
        val effectiveMaxRows = minOf(safeMaxRows, maxRowsByCellBudget)
        val rawEndRow = (parsedRange?.endRow ?: maxRowInSheet).coerceIn(0, MAX_EXCEL_ROW)
        val plannedEndRow = minOf(rawEndRow.toLong(), startRow.toLong() + effectiveMaxRows.toLong() - 1L)
            .coerceIn(0L, MAX_EXCEL_ROW.toLong()).toInt()

        val rowsMatrix = ArrayList<List<String>>()
        val cellsArr = if (requestedFormat == FORMAT_CELLS || requestedFormat == FORMAT_FULL) JSONArray() else null
        val rowsJson = if (requestedFormat == FORMAT_ROWS || requestedFormat == FORMAT_FULL) JSONArray() else null
        val formulasObj = JSONObject()
        var lastEmittedRow = startRow - 1
        var outputBudgetTruncated = false
        var estChars = 0

        if (maxRowInSheet > 0 && maxColInSheet >= 0 && startRow <= plannedEndRow && startCol <= endCol) {
            for (r in startRow..plannedEndRow) {
                val rowMap = parsed.grid[r]
                if (parsedRange == null && rowMap.isNullOrEmpty()) continue
                val rowList = ArrayList<String>(colSpan)
                var rowEstChars = colSpan * 4 + 8
                for (c in startCol..endCol) {
                    val cell = rowMap?.get(c)
                    val v = cell?.value.orEmpty()
                    rowList += v
                    rowEstChars += v.length
                }
                if (requestedFormat != FORMAT_FULL && rowsMatrix.size >= 2 && estChars + rowEstChars > safeOutputChars) {
                    outputBudgetTruncated = true
                    break
                }
                rowsMatrix += rowList
                estChars += rowEstChars
                lastEmittedRow = r
                if (rowsJson != null) {
                    val rowJsonArr = JSONArray()
                    for (v in rowList) rowJsonArr.put(v)
                    rowsJson.put(rowJsonArr)
                }
                for (c in startCol..endCol) {
                    val cell = rowMap?.get(c) ?: continue
                    if (cellsArr != null) cellsArr.put(cell.toJson())
                    if (!cell.formula.isNullOrBlank()) {
                        formulasObj.put(cell.ref, "=${cell.formula}")
                    }
                }
            }
        }

        val effectiveEndRow = if (lastEmittedRow >= startRow) lastEmittedRow else startRow
        val hasMoreRows = (maxRowInSheet > 0 && lastEmittedRow >= startRow && lastEmittedRow < rawEndRow)
        val truncated = (rawEndCol > endCol) || (rawEndRow > plannedEndRow) || outputBudgetTruncated
        val effectiveDim = if (rowsMatrix.isNotEmpty() && startRow <= effectiveEndRow && startCol <= endCol) {
            "${indexToColumnLetters(startCol)}$startRow:${indexToColumnLetters(endCol)}$effectiveEndRow"
        } else {
            "A1"
        }

        return JSONObject().apply {
            put("file", file.name)
            put("sheet", targetSheet.name)
            put("path", "/${targetSheet.name}/$effectiveDim")
            put("format", requestedFormat)
            put("dimension", computeDimension(parsed.grid))
            put("start_row", if (rowsMatrix.isEmpty()) 0 else startRow)
            put("end_row", if (rowsMatrix.isEmpty()) 0 else effectiveEndRow)
            put("total_rows", maxRowInSheet)
            put("row_count", rowsMatrix.size)
            put("col_count", if (rowsMatrix.isEmpty()) 0 else colSpan)
            if (truncated) put("truncated", true)
            put("has_more", hasMoreRows)
            if (hasMoreRows) {
                val nextStart = (effectiveEndRow.toLong() + 1L).coerceAtMost(MAX_EXCEL_ROW.toLong()).toInt()
                val nextEnd = minOf(rawEndRow.toLong(), nextStart.toLong() + effectiveMaxRows.toLong() - 1L)
                    .coerceAtMost(MAX_EXCEL_ROW.toLong()).toInt()
                put("next_range", "${indexToColumnLetters(startCol)}$nextStart:${indexToColumnLetters(endCol)}$nextEnd")
            }
            when (requestedFormat) {
                FORMAT_MARKDOWN -> {
                    put("markdown", formatMarkdownTable(rowsMatrix))
                    if (formulasObj.length() > 0) put("formulas", formulasObj)
                }
                FORMAT_CSV -> {
                    put("csv", formatCsv(rowsMatrix))
                    if (formulasObj.length() > 0) put("formulas", formulasObj)
                }
                FORMAT_ROWS -> {
                    put("rows", rowsJson ?: JSONArray())
                    if (formulasObj.length() > 0) put("formulas", formulasObj)
                }
                FORMAT_CELLS -> {
                    put("cells", cellsArr ?: JSONArray())
                }
                FORMAT_FULL -> {
                    put("rows", rowsJson ?: JSONArray())
                    put("cells", cellsArr ?: JSONArray())
                    put("csv", formatCsv(rowsMatrix))
                    put("markdown", formatMarkdownTable(rowsMatrix))
                }
            }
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
        allowFormulas: Boolean = true,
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
                val rec = classifyCellInput(r, c, rawVal, styleIndex = existingStyle, allowFormulas = allowFormulas)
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
        allowFormulas: Boolean = true,
    ): JSONObject {
        require(rows.isNotEmpty()) { "rows list must not be empty" }
        val entries = OfficePackageSecurity.readZipSafely(file)
        val sharedStrings = readSharedStrings(entries).toMutableList()
        val sheets = resolveOrderedSheets(entries)
        val targetSheet = selectSheet(sheets, sheetSelector)
        val parsed = parseWorksheetGrid(targetSheet.bytes, sharedStrings)

        val maxExistingRow = parsed.grid.keys.maxOrNull()?.toLong() ?: 0L
        val startRowLong = maxExistingRow + 1L
        val endRowLong = startRowLong + rows.size.toLong() - 1L
        if (startRowLong > MAX_EXCEL_ROW.toLong() || endRowLong > MAX_EXCEL_ROW.toLong()) {
            throw IllegalArgumentException(
                "Cannot append ${rows.size} row(s) starting at row $startRowLong: exceeds Excel maximum row $MAX_EXCEL_ROW",
            )
        }
        val startRow = startRowLong.toInt()
        rows.forEachIndexed { offset, rowVals ->
            val r = startRow + offset
            val rowMap = parsed.grid.getOrPut(r) { TreeMap() }
            rowVals.forEachIndexed { c, rawVal ->
                if (c in 0..MAX_EXCEL_COL) {
                    val rec = classifyCellInput(r, c, rawVal, styleIndex = null, allowFormulas = allowFormulas)
                    if (rec != null) rowMap[c] = rec
                }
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
                    val rec = classifyCellInput(
                        r,
                        cIdx,
                        rawVal,
                        styleIndex = if (rIdx == 0 && sheetInput.headerBold) 1 else null,
                        allowFormulas = sheetInput.allowFormulas,
                    )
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
        val visitBudget = intArrayOf(MAX_FORMULA_CELL_VISITS)
        // Fixed-point evaluation (up to 8 passes) handles multi-hop formula chains cleanly
        for (pass in 0 until 8) {
            if (visitBudget[0] <= 0) break
            var anyChanged = false
            for ((_, rowMap) in grid) {
                if (visitBudget[0] <= 0) break
                for ((c, cell) in rowMap.entries.toList()) {
                    if (visitBudget[0] <= 0) break
                    val f = cell.formula?.trim() ?: continue
                    if (f.length > MAX_FORMULA_LENGTH) continue
                    val nextVal = evaluateFormulaValue(f, grid, depth = 0, visitBudget = visitBudget)
                    if (nextVal != null && nextVal != cell.value) {
                        rowMap[c] = cell.copy(value = nextVal)
                        anyChanged = true
                    }
                }
            }
            if (!anyChanged) break
        }
    }

    private fun splitTopLevelFormulaArgs(raw: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var parenDepth = 0
        var inQuote = false
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '"') {
                cur.append(ch)
                if (inQuote && i + 1 < raw.length && raw[i + 1] == '"') {
                    cur.append('"')
                    i += 2
                    continue
                }
                inQuote = !inQuote
            } else if (!inQuote) {
                when (ch) {
                    '(' -> {
                        parenDepth++
                        cur.append(ch)
                    }
                    ')' -> {
                        if (parenDepth > 0) parenDepth--
                        cur.append(ch)
                    }
                    ',' -> if (parenDepth == 0) {
                        out += cur.toString().trim()
                        cur.setLength(0)
                    } else {
                        cur.append(ch)
                    }
                    else -> cur.append(ch)
                }
            } else {
                cur.append(ch)
            }
            i++
        }
        val tail = cur.toString().trim()
        if (tail.isNotEmpty() || out.isNotEmpty()) out += tail
        return out
    }

    private fun unquoteStringLiteral(token: String): String? {
        val t = token.trim()
        if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length - 1).replace("\"\"", "\"")
        }
        return null
    }

    private fun findTopLevelComparison(expr: String): Triple<String, String, String>? {
        var parenDepth = 0
        var inQuote = false
        var i = 0
        while (i < expr.length) {
            val ch = expr[i]
            if (ch == '"') {
                if (inQuote && i + 1 < expr.length && expr[i + 1] == '"') {
                    i += 2
                    continue
                }
                inQuote = !inQuote
            } else if (!inQuote) {
                when (ch) {
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                    '>', '<', '=', '!' -> if (parenDepth == 0) {
                        val two = if (i + 1 < expr.length) expr.substring(i, i + 2) else ""
                        val op = when (two) {
                            ">=", "<=", "<>", "!=" -> two
                            else -> if (ch != '!') ch.toString() else ""
                        }
                        if (op.isNotEmpty()) {
                            val left = expr.substring(0, i).trim()
                            val right = expr.substring(i + op.length).trim()
                            if (left.isNotEmpty() && right.isNotEmpty()) {
                                return Triple(left, op, right)
                            }
                        }
                    }
                }
            }
            i++
        }
        return null
    }

    private fun evaluateCondition(
        condExpr: String,
        grid: TreeMap<Int, TreeMap<Int, XlsxCellRecord>>,
        depth: Int,
        visitBudget: IntArray,
    ): Boolean? {
        if (depth > 8 || visitBudget[0] <= 0) return null
        val clean = condExpr.trim()
        if (clean.isEmpty() || clean.length > MAX_FORMULA_LENGTH) return null

        // Handle AND(...), OR(...), NOT(...)
        FUNC_CALL_RE.matchEntire(clean)?.let { m ->
            val fn = m.groupValues[1].uppercase(Locale.ROOT)
            val args = splitTopLevelFormulaArgs(m.groupValues[2])
            if (args.size > MAX_FORMULA_ARGS) return null
            when (fn) {
                "AND" -> {
                    if (args.isEmpty()) return null
                    for (a in args) {
                        val r = evaluateCondition(a, grid, depth + 1, visitBudget) ?: return null
                        if (!r) return false
                    }
                    return true
                }
                "OR" -> {
                    if (args.isEmpty()) return null
                    for (a in args) {
                        val r = evaluateCondition(a, grid, depth + 1, visitBudget) ?: return null
                        if (r) return true
                    }
                    return false
                }
                "NOT" -> {
                    if (args.size != 1) return null
                    val r = evaluateCondition(args[0], grid, depth + 1, visitBudget) ?: return null
                    return !r
                }
            }
        }

        findTopLevelComparison(clean)?.let { (leftRaw, op, rightRaw) ->
            val leftVal = evaluateFormulaValue(leftRaw, grid, depth + 1, visitBudget) ?: return null
            val rightVal = evaluateFormulaValue(rightRaw, grid, depth + 1, visitBudget) ?: return null
            val leftNum = leftVal.toDoubleOrNull()
            val rightNum = rightVal.toDoubleOrNull()
            val cmp = if (leftNum != null && rightNum != null) {
                leftNum.compareTo(rightNum)
            } else {
                leftVal.compareTo(rightVal, ignoreCase = true)
            }
            return when (op) {
                "=" -> if (leftNum != null && rightNum != null) abs(leftNum - rightNum) < 1e-12 else leftVal.equals(rightVal, ignoreCase = true)
                "<>", "!=" -> if (leftNum != null && rightNum != null) abs(leftNum - rightNum) >= 1e-12 else !leftVal.equals(rightVal, ignoreCase = true)
                ">" -> cmp > 0
                ">=" -> cmp >= 0
                "<" -> cmp < 0
                "<=" -> cmp <= 0
                else -> null
            }
        }

        val evaluated = evaluateFormulaValue(clean, grid, depth + 1, visitBudget) ?: return null
        return when {
            evaluated.equals("TRUE", ignoreCase = true) -> true
            evaluated.equals("FALSE", ignoreCase = true) -> false
            else -> evaluated.toDoubleOrNull()?.let { abs(it) > 1e-12 }
        }
    }

    private fun evaluateFormulaValue(
        expr: String,
        grid: TreeMap<Int, TreeMap<Int, XlsxCellRecord>>,
        depth: Int = 0,
        visitBudget: IntArray = intArrayOf(MAX_FORMULA_CELL_VISITS),
    ): String? {
        if (depth > 8 || visitBudget[0] <= 0) return null
        val clean = expr.trim().removePrefix("=").trim()
        if (clean.isEmpty() || clean.length > MAX_FORMULA_LENGTH) return null

        unquoteStringLiteral(clean)?.let { return it }
        if (clean.equals("TRUE", ignoreCase = true)) return "TRUE"
        if (clean.equals("FALSE", ignoreCase = true)) return "FALSE"

        FUNC_CALL_RE.matchEntire(clean)?.let { m ->
            val fn = m.groupValues[1].uppercase(Locale.ROOT)
            val rawArgs = m.groupValues[2].trim()
            if (fn == "IF") {
                val args = splitTopLevelFormulaArgs(rawArgs)
                if (args.size !in 2..3) return null
                val cond = evaluateCondition(args[0], grid, depth + 1, visitBudget) ?: return null
                return if (cond) {
                    evaluateFormulaValue(args[1], grid, depth + 1, visitBudget)
                } else if (args.size == 3) {
                    evaluateFormulaValue(args[2], grid, depth + 1, visitBudget)
                } else {
                    "FALSE"
                }
            }
            if (fn == "AND" || fn == "OR" || fn == "NOT") {
                val res = evaluateCondition(clean, grid, depth + 1, visitBudget) ?: return null
                return if (res) "TRUE" else "FALSE"
            }
            if (fn == "ABS") {
                val args = splitTopLevelFormulaArgs(rawArgs)
                if (args.size != 1) return null
                val v = evaluateFormulaValue(args[0], grid, depth + 1, visitBudget)?.toDoubleOrNull() ?: return null
                return formatNumber(abs(v))
            }
            if (fn == "ROUND") {
                val args = splitTopLevelFormulaArgs(rawArgs)
                if (args.size !in 1..2) return null
                val v = evaluateFormulaValue(args[0], grid, depth + 1, visitBudget)?.toDoubleOrNull() ?: return null
                val digits = if (args.size == 2) {
                    evaluateFormulaValue(args[1], grid, depth + 1, visitBudget)?.toDoubleOrNull()?.toInt()?.coerceIn(-6, 10) ?: 0
                } else {
                    0
                }
                val factor = 10.0.pow(digits.toDouble())
                return formatNumber(round(v * factor) / factor)
            }
            if (fn == "SQRT") {
                val args = splitTopLevelFormulaArgs(rawArgs)
                if (args.size != 1) return null
                val v = evaluateFormulaValue(args[0], grid, depth + 1, visitBudget)?.toDoubleOrNull() ?: return null
                return if (v < 0.0) null else formatNumber(sqrt(v))
            }
            if (fn == "FLOOR" || fn == "CEILING") {
                val args = splitTopLevelFormulaArgs(rawArgs)
                if (args.size != 1) return null
                val v = evaluateFormulaValue(args[0], grid, depth + 1, visitBudget)?.toDoubleOrNull() ?: return null
                return formatNumber(if (fn == "FLOOR") floor(v) else ceil(v))
            }

            val args = splitTopLevelFormulaArgs(rawArgs).filter { it.isNotEmpty() }
            if (args.size > MAX_FORMULA_ARGS) return null
            var sum = 0.0
            var minVal = Double.POSITIVE_INFINITY
            var maxVal = Double.NEGATIVE_INFINITY
            var product = 1.0
            var numCount = 0
            var nonEmptyCount = 0
            fun accumulateNumber(d: Double) {
                sum += d
                if (d < minVal) minVal = d
                if (d > maxVal) maxVal = d
                product *= d
                numCount++
            }
            for (arg in args) {
                if (visitBudget[0] <= 0) return null
                val range = parseRangeOnly(arg)
                if (range != null) {
                    // Sparse TreeMap.subMap iteration evaluates 17B-cell ranges in O(populated_cells) with O(1) memory & visit budget
                    for ((_, rowMap) in grid.subMap(range.startRow, true, range.endRow, true)) {
                        for ((_, cell) in rowMap.subMap(range.startCol, true, range.endCol, true)) {
                            visitBudget[0] -= 1
                            if (visitBudget[0] < 0) return null
                            if (cell.value.isNotEmpty()) nonEmptyCount++
                            cell.value.toDoubleOrNull()?.let { accumulateNumber(it) }
                        }
                    }
                } else {
                    visitBudget[0] -= 1
                    if (visitBudget[0] < 0) return null
                    val vStr = evaluateFormulaValue(arg, grid, depth + 1, visitBudget)
                    if (!vStr.isNullOrEmpty()) nonEmptyCount++
                    vStr?.toDoubleOrNull()?.let { accumulateNumber(it) }
                }
            }
            val agg = when (fn) {
                "SUM" -> sum
                "AVERAGE", "AVG" -> if (numCount == 0) 0.0 else sum / numCount.toDouble()
                "MIN" -> if (numCount == 0) 0.0 else minVal
                "MAX" -> if (numCount == 0) 0.0 else maxVal
                "COUNT" -> numCount.toDouble()
                "COUNTA" -> nonEmptyCount.toDouble()
                "PRODUCT" -> if (numCount == 0) 0.0 else product
                else -> null
            }
            if (agg != null) return formatNumber(agg)
            return null
        }

        // Standalone comparison formula (e.g. B1>5 -> TRUE/FALSE)
        findTopLevelComparison(clean)?.let {
            val boolRes = evaluateCondition(clean, grid, depth + 1, visitBudget) ?: return null
            return if (boolRes) "TRUE" else "FALSE"
        }

        BINARY_EXPR_RE.matchEntire(clean)?.let { m ->
            visitBudget[0] -= 1
            if (visitBudget[0] < 0) return null
            val left = resolveOperandNumber(m.groupValues[1], grid) ?: return null
            val op = m.groupValues[2]
            val right = resolveOperandNumber(m.groupValues[3], grid) ?: return null
            val res = when (op) {
                "+" -> left + right
                "-" -> left - right
                "*" -> left * right
                "/" -> if (abs(right) < 1e-12) null else left / right
                else -> null
            } ?: return null
            return formatNumber(res)
        }

        clean.toDoubleOrNull()?.let { return formatNumber(it) }
        parseCellRef(clean)?.let { (r, c) ->
            visitBudget[0] -= 1
            if (visitBudget[0] < 0) return null
            return grid[r]?.get(c)?.value
        }
        return null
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
        allowFormulas: Boolean = true,
    ): XlsxCellRecord? {
        if (rawVal == null || rawVal == JSONObject.NULL) return null
        return when (rawVal) {
            is Boolean -> XlsxCellRecord(row, col, if (rawVal) "TRUE" else "FALSE", "boolean", styleIndex = styleIndex)
            is Number -> XlsxCellRecord(row, col, formatNumber(rawVal.toDouble()), "number", styleIndex = styleIndex)
            else -> {
                val s = rawVal.toString()
                val trimmed = s.trim()
                val startsWithTabOrCr = s.isNotEmpty() && (s[0] == '\t' || s[0] == '\r')
                when {
                    s.startsWith("=") && s.length > 1 -> {
                        val body = s.substring(1).trim()
                        if (allowFormulas && isSafeFormulaExpression(body)) {
                            XlsxCellRecord(row, col, "", "formula", formula = body, styleIndex = styleIndex)
                        } else {
                            // Neutralize untrusted / dangerous formula injection as harmless literal text (NO <f> XML tag!)
                            XlsxCellRecord(row, col, s, "string", formula = null, styleIndex = styleIndex)
                        }
                    }
                    startsWithTabOrCr || s.startsWith("@") ->
                        XlsxCellRecord(row, col, s, "string", formula = null, styleIndex = styleIndex)
                    s.equals("true", ignoreCase = true) || s.equals("false", ignoreCase = true) ->
                        XlsxCellRecord(row, col, s.uppercase(Locale.ROOT), "boolean", styleIndex = styleIndex)
                    NUMERIC_RE.matches(trimmed) && !(trimmed.length > 1 && trimmed.startsWith("0") && !trimmed.startsWith("0.")) ->
                        XlsxCellRecord(row, col, trimmed, "number", styleIndex = styleIndex)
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

    private fun saxLocalTag(localName: String?, qName: String?): String {
        val n = localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty()
        val colon = n.indexOf(':')
        return if (colon >= 0) n.substring(colon + 1) else n
    }

    private fun readSharedStrings(entries: Map<String, ByteArray>): List<String> {
        val ssBytes = OfficePackageSecurity.findEntryIgnoreCase(entries, "xl/sharedStrings.xml")?.value
            ?: return emptyList()
        val out = ArrayList<String>()
        var inSi = false
        var inT = false
        var rPhDepth = 0
        val cur = StringBuilder()
        OfficePackageSecurity.parseXmlSaxSafe(
            ssBytes,
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    when (saxLocalTag(localName, qName)) {
                        "si" -> {
                            inSi = true
                            rPhDepth = 0
                            cur.setLength(0)
                        }
                        "rPh" -> if (inSi) rPhDepth++
                        "t" -> if (inSi && rPhDepth == 0) inT = true
                    }
                }

                override fun characters(ch: CharArray?, start: Int, length: Int) {
                    if (inT && rPhDepth == 0 && ch != null && length > 0) cur.append(ch, start, length)
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    when (saxLocalTag(localName, qName)) {
                        "t" -> inT = false
                        "rPh" -> if (rPhDepth > 0) rPhDepth--
                        "si" -> {
                            out += cur.toString()
                            inSi = false
                            rPhDepth = 0
                        }
                    }
                }
            },
        )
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
        var isRtl = false
        var tabSelected = false
        val grid = TreeMap<Int, TreeMap<Int, XlsxCellRecord>>()

        var seenSheetView = false
        var rowCounter = 0
        var curRowAttr = 0
        var nextCol = 0
        var inCell = false
        var curRowNum = 0
        var curColIdx = 0
        var curTAttr = ""
        var curSAttr: Int? = null
        var inF = false
        var inV = false
        var inInlineT = false
        var hasFormulaTag = false
        val fBuf = StringBuilder()
        val vBuf = StringBuilder()
        val inlineBuf = StringBuilder()

        OfficePackageSecurity.parseXmlSaxSafe(
            sheetBytes,
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    when (saxLocalTag(localName, qName)) {
                        "sheetView" -> if (!seenSheetView && attributes != null) {
                            seenSheetView = true
                            val rtlVal = attributes.getValue("rightToLeft")
                            val tabVal = attributes.getValue("tabSelected")
                            isRtl = rtlVal == "1" || rtlVal.equals("true", ignoreCase = true)
                            tabSelected = tabVal == "1" || tabVal.equals("true", ignoreCase = true)
                        }
                        "row" -> {
                            rowCounter++
                            val rawRowAttr = attributes?.getValue("r")?.toIntOrNull()
                            curRowAttr = when {
                                rawRowAttr != null -> if (rawRowAttr in 1..MAX_EXCEL_ROW) rawRowAttr else -1
                                rowCounter in 1..MAX_EXCEL_ROW -> rowCounter
                                else -> -1
                            }
                            nextCol = 0
                        }
                        "c" -> {
                            inCell = true
                            val refAttr = attributes?.getValue("r").orEmpty()
                            val parsedRef = if (refAttr.isNotEmpty()) parseCellRef(refAttr) else null
                            curRowNum = parsedRef?.first ?: curRowAttr
                            curColIdx = parsedRef?.second ?: nextCol
                            nextCol = if (curColIdx in 0..MAX_EXCEL_COL) curColIdx + 1 else MAX_EXCEL_COL + 1
                            curTAttr = attributes?.getValue("t").orEmpty()
                            curSAttr = attributes?.getValue("s")?.toIntOrNull()
                            hasFormulaTag = false
                            fBuf.setLength(0)
                            vBuf.setLength(0)
                            inlineBuf.setLength(0)
                        }
                        "f" -> if (inCell) {
                            inF = true
                            hasFormulaTag = true
                        }
                        "v" -> if (inCell) inV = true
                        "t" -> if (inCell && curTAttr == "inlineStr") inInlineT = true
                    }
                }

                override fun characters(ch: CharArray?, start: Int, length: Int) {
                    if (!inCell || ch == null || length <= 0) return
                    if (inF) fBuf.append(ch, start, length)
                    else if (inV) vBuf.append(ch, start, length)
                    else if (inInlineT) inlineBuf.append(ch, start, length)
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    when (saxLocalTag(localName, qName)) {
                        "f" -> inF = false
                        "v" -> inV = false
                        "t" -> inInlineT = false
                        "c" -> {
                            if (!inCell) return
                            inCell = false
                            val formulaText = if (hasFormulaTag) fBuf.toString() else null
                            val vText = if (vBuf.isNotEmpty()) vBuf.toString() else null
                            val (decodedValue, cellType) = when {
                                !formulaText.isNullOrEmpty() -> {
                                    val cached = when (curTAttr) {
                                        "b" -> if (vText?.trim() == "1") "TRUE" else "FALSE"
                                        else -> vText.orEmpty()
                                    }
                                    cached to "formula"
                                }
                                curTAttr == "s" -> {
                                    val ssIdx = vText?.trim()?.toIntOrNull()
                                    val str = if (ssIdx != null) sharedStrings.getOrElse(ssIdx) { "" } else ""
                                    str to "string"
                                }
                                curTAttr == "inlineStr" -> inlineBuf.toString() to "string"
                                curTAttr == "str" -> vText.orEmpty() to "string"
                                curTAttr == "b" -> (if (vText?.trim() == "1") "TRUE" else "FALSE") to "boolean"
                                curTAttr == "e" -> vText.orEmpty() to "error"
                                !vText.isNullOrEmpty() -> vText.trim() to "number"
                                else -> "" to "empty"
                            }

                            if ((cellType != "empty" || !formulaText.isNullOrEmpty()) &&
                                curRowNum in 1..MAX_EXCEL_ROW &&
                                curColIdx in 0..MAX_EXCEL_COL
                            ) {
                                grid.getOrPut(curRowNum) { TreeMap() }[curColIdx] = XlsxCellRecord(
                                    row = curRowNum,
                                    col = curColIdx,
                                    value = decodedValue,
                                    type = cellType,
                                    formula = formulaText?.trim(),
                                    styleIndex = curSAttr,
                                )
                            }
                        }
                    }
                }
            },
        )
        return ParsedWorksheet(grid = grid, isRtl = isRtl, tabSelected = tabSelected)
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
            row.joinToString(",") { rawCell ->
                val cell = neutralizeFormulaInjection(rawCell)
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
