// SPDX-License-Identifier: Apache-2.0
// Clean-room pure-Kotlin agent toolset extrapolated from iOfficeAI/OfficeCLI (Apache-2.0).
package com.harmony.qwen4.office

import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpToolExecutionOutcome
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID

data class OfficeTouchedFile(
    val file: File,
    val format: OfficeFormat,
    val operation: String,
    val sizeBytes: Long,
)

/**
 * Pure-Kotlin, 100% offline, zero-permission on-device Office document agent toolset extrapolated
 * from `iOfficeAI/OfficeCLI` (Apache-2.0) for `.docx`, `.xlsx`, and `.pptx`.
 *
 * Exposes 6 deterministic, token-compact tools for Qwen4 tool-calling:
 * - `office_list_files`
 * - `office_inspect` (`outline` | `stats` | `validate` | `query`)
 * - `office_read` (structured path / cell-range / slide + notes extraction)
 * - `office_create` (Word, Excel, PowerPoint with native Arabic RTL & valid OOXML packaging)
 * - `office_edit` (in-place DOM edits, template merge, and OfficeCLI-style atomic `batch` rollback)
 * - `office_search_replace` (cross-run aware find & replace)
 */
class OfficeDocumentToolset(
    private val workspaceDirProvider: () -> File,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onFileTouched: ((OfficeTouchedFile) -> Unit)? = null,
) {

    fun listWorkspaceFiles(): List<File> {
        val dir = workspaceDirProvider()
        if (!dir.isDirectory) return emptyList()
        val rootCanonical = runCatching { dir.canonicalPath }.getOrNull() ?: return emptyList()
        val rootPrefix = if (rootCanonical.endsWith(File.separator)) rootCanonical else "$rootCanonical${File.separator}"
        val collected = ArrayList<File>()
        fun walk(current: File, depth: Int) {
            if (depth > MAX_WORKSPACE_LIST_DEPTH) return
            val children = current.listFiles() ?: return
            for (child in children) {
                if (child.name.startsWith(".")) continue
                val childCanonical = runCatching { child.canonicalPath }.getOrNull() ?: continue
                if (!childCanonical.startsWith(rootPrefix)) continue
                if (child.isDirectory) {
                    if (depth < MAX_WORKSPACE_LIST_DEPTH) walk(child, depth + 1)
                } else if (child.isFile && OfficeFormat.fromFileName(child.name) != null) {
                    collected += child
                }
            }
        }
        walk(dir, depth = 0)
        return collected.sortedByDescending { it.lastModified() }
    }

    private fun workspaceRelativePath(file: File): String {
        val dir = workspaceDirProvider()
        return runCatching {
            val rel = file.canonicalFile.relativeTo(dir.canonicalFile).invariantSeparatorsPath
            rel.ifBlank { file.name }
        }.getOrDefault(file.name)
    }

    /**
     * Builds the OpenAI-compatible `tools` JSON array for the 6 built-in Office document tools.
     */
    fun buildOpenAiToolsJson(): JSONArray = JSONArray().apply {
        put(
            fnSchema(
                name = TOOL_LIST_FILES,
                description = "List .docx, .xlsx, .pptx, and .pdf documents available in Harmony's local offline workspace (including attached or generated files).",
                properties = JSONObject(),
                required = emptyList(),
            ),
        )
        put(
            fnSchema(
                name = TOOL_INSPECT,
                description = "Inspect a local .docx, .xlsx, .pptx, or .pdf file: outline/headings/sheets/slides/pages, stats, structural validation, or text/style query.",
                properties = JSONObject()
                    .put("file", strProp("Workspace filename (e.g., report.pdf, report.docx, budget.xlsx, deck.pptx)."))
                    .put("mode", enumProp("Inspection mode (default outline).", listOf("outline", "stats", "validate", "query")))
                    .put("query", strProp("Text query when mode=query."))
                    .put("style", strProp("Optional Word style filter (e.g., Heading1) when mode=query on .docx."))
                    .put("sheet", strProp("Optional worksheet name/index when mode=query on .xlsx.")),
                required = listOf("file"),
            ),
        )
        put(
            fnSchema(
                name = TOOL_READ,
                description = "Read structured content from a local .docx (by path like /body, /body/p[1], /body/tbl[1]/tr[1]/tc[1]), .xlsx (by sheet + A1 range, returning compact requested format: default markdown, or csv/rows/cells/full), .pptx (by slide number or full deck including speaker notes), or generated .pdf.",
                properties = JSONObject()
                    .put("file", strProp("Workspace filename (.docx, .xlsx, .pptx, .pdf)."))
                    .put("path", strProp("Optional DOCX path (/body, /body/p[N], /body/tbl[N], /body/tbl[N]/tr[R]/tc[C]) or Excel /Sheet1/A1:D10."))
                    .put("sheet", strProp("Optional Excel sheet name or 1-based index."))
                    .put("range", strProp("Optional Excel A1 range (e.g., A1:D20 or Sheet1!A1:C5)."))
                    .put("format", enumProp("Optional Excel output format (default markdown).", listOf("markdown", "csv", "rows", "cells", "full")))
                    .put("slide", intProp("Optional 1-based PowerPoint slide number (omit to read full deck)."))
                    .put("max_rows", intProp("Optional max Excel rows / Word paragraphs to return (default 100, max 200).")),
                required = listOf("file"),
            ),
        )
        put(
            fnSchema(
                name = TOOL_CREATE,
                description = "Create a new, standards-compliant, offline .pdf, .docx, .xlsx, or .pptx document in the local workspace (auto-supports Arabic RTL).",
                properties = JSONObject()
                    .put("file", strProp("Output filename ending in .pdf, .docx, .xlsx, or .pptx."))
                    .put("title", strProp("Document or presentation title."))
                    .put("rtl", boolProp("Optional explicit RTL direction (auto-detected automatically for Arabic text)."))
                    .put("allow_formulas", boolProp("Optional XLSX flag (default true with safe-formula allowlist; set false for untrusted CSV/data imports)."))
                    .put("paragraphs", arrProp("DOCX & PDF: array of strings or {text, style, heading_level, is_bullet, bold, italic, rtl} objects."))
                    .put("tables", arrProp("DOCX & PDF: array of {rows: [[...]], header_bold, rtl} objects or 2D row arrays."))
                    .put("sheets", arrProp("XLSX: array of {name, rows: [[...]], header_bold, rtl, allow_formulas} sheet objects (safe formulas start with '=')."))
                    .put("sheet_name", strProp("XLSX shorthand: single sheet name when using top-level 'rows'."))
                    .put("rows", arrProp("XLSX shorthand: 2D array of cell values/formulas for single-sheet creation."))
                    .put("slides", arrProp("PPTX: array of {title, bullets: [...], body, notes, background, rtl} slide objects."))
                    .put("background", strProp("PPTX optional 6-digit hex slide background color (e.g., FFFFFF or 1E293B).")),
                required = listOf("file"),
            ),
        )
        put(
            fnSchema(
                name = TOOL_EDIT,
                description = "Edit an existing .docx, .xlsx, or .pptx atomically. DOCX ops: append_paragraph, append_table, set_path, remove_path, merge_template. XLSX ops: set_cells, append_rows, add_sheet. PPTX ops: add_slide, update_slide, remove_slide. Supports atomic op='batch' with 'operations' array (rolls back completely if any op fails).",
                properties = JSONObject()
                    .put("file", strProp("Existing workspace filename (.docx, .xlsx, .pptx)."))
                    .put(
                        "op",
                        enumProp(
                            "Edit operation.",
                            listOf(
                                "append_paragraph",
                                "append_table",
                                "set_path",
                                "remove_path",
                                "merge_template",
                                "set_cells",
                                "append_rows",
                                "add_sheet",
                                "add_slide",
                                "update_slide",
                                "remove_slide",
                                "batch",
                            ),
                        ),
                    )
                    .put("path", strProp("DOCX element path (e.g., /body/p[2] or /body/tbl[1]/tr[2]/tc[1])."))
                    .put("text", strProp("Text for paragraph/cell/slide update."))
                    .put("style", strProp("Optional DOCX paragraph style (Normal, Title, Heading1..Heading3, ListParagraph)."))
                    .put("heading_level", intProp("Optional DOCX heading level 1..6."))
                    .put("is_bullet", boolProp("Optional DOCX bullet paragraph flag."))
                    .put("bold", boolProp("Optional bold formatting flag."))
                    .put("italic", boolProp("Optional italic formatting flag."))
                    .put("rtl", boolProp("Optional explicit RTL override."))
                    .put("index", intProp("Optional 0-based insert index (DOCX) or insert_after_slide (PPTX)."))
                    .put("sheet", strProp("XLSX target sheet name or 1-based index."))
                    .put("sheet_name", strProp("XLSX new sheet name for add_sheet."))
                    .put("cells", objProp("XLSX set_cells map, e.g. {\"A1\":\"Item\",\"B2\":150,\"B3\":\"=SUM(B2:B2)\"}."))
                    .put("rows", arrProp("2D array of rows for DOCX append_table or XLSX append_rows / add_sheet."))
                    .put("slide", intProp("1-based PPTX slide number for update_slide / remove_slide."))
                    .put("shape", intProp("Optional 1-based PPTX shape index for update_slide."))
                    .put("title", strProp("PPTX slide title."))
                    .put("bullets", arrProp("PPTX array of bullet strings."))
                    .put("body", strProp("PPTX slide body text."))
                    .put("notes", strProp("PPTX slide speaker notes."))
                    .put("output_file", strProp("DOCX merge_template output filename."))
                    .put("variables", objProp("DOCX merge_template key/value map replacing {{key}} placeholders."))
                    .put("operations", arrProp("Atomic batch array of edit op objects executed sequentially with rollback on failure.")),
                required = listOf("file", "op"),
            ),
        )
        put(
            fnSchema(
                name = TOOL_SEARCH_REPLACE,
                description = "Search and replace text cleanly across a local .docx (cross-run aware), .xlsx, or .pptx document.",
                properties = JSONObject()
                    .put("file", strProp("Existing workspace filename (.docx, .xlsx, .pptx)."))
                    .put("find", strProp("Text to find."))
                    .put("replace", strProp("Replacement text."))
                    .put("case_sensitive", boolProp("Case-sensitive match (default true)."))
                    .put("path", strProp("Optional DOCX scope path (default '/')."))
                    .put("sheet", strProp("Optional XLSX sheet scope."))
                    .put("slide", intProp("Optional PPTX 1-based slide scope.")),
                required = listOf("file", "find", "replace"),
            ),
        )
    }

    /**
     * Builds the compact Qwen4 `<tools>` system prompt section for native offline Office document
     * creation, inspection, reading, and editing.
     */
    fun buildQwenToolSystemPrompt(): String {
        val workspaceFiles = listWorkspaceFiles().map { workspaceRelativePath(it) }
        val schemas = buildOpenAiToolsJson()
        return buildString {
            appendLine("# Built-in Offline Office Document Tools (PDF .pdf / Word .docx / Excel .xlsx / PowerPoint .pptx)")
            appendLine("You have built-in 100% offline tools to create, inspect, read, edit, and search/replace PDF (.pdf), Word (.docx), Excel (.xlsx), and PowerPoint (.pptx) files locally on this device.")
            if (workspaceFiles.isNotEmpty()) {
                appendLine("Files currently in the local Office workspace: ${workspaceFiles.joinToString(", ") { "\"$it\"" }}.")
            }
            appendLine("To invoke a tool, emit a JSON block wrapped in <tool_call> and </tool_call> tags:")
            appendLine("""<tool_call>{"name": "office_create", "arguments": {"file": "report.pdf", "title": "Q4 Report", "paragraphs": ["Summary"]}}</tool_call>""")
            appendLine("Workflow: use `office_create` to build new .pdf/.docx/.xlsx/.pptx files cleanly (Arabic RTL is handled automatically); use `office_inspect` (outline/validate/query) and `office_read` before editing existing .docx/.xlsx/.pptx files; use `office_edit` or `office_search_replace` for atomic OOXML modifications.")
            appendLine("<tools>")
            appendLine(schemas.toString())
            append("</tools>")
        }
    }

    /**
     * Executes a parsed Qwen4/OpenAI tool call against Harmony's sandboxed local Office workspace.
     */
    fun execute(call: ParsedMcpToolCall): McpToolExecutionOutcome {
        val startedMs = clockMs()
        val toolName = call.rawName.trim().lowercase(Locale.ROOT)
        val args = call.arguments
        return try {
            val resultJson = when (toolName) {
                TOOL_LIST_FILES -> execListFiles()
                TOOL_INSPECT -> execInspect(args)
                TOOL_READ -> execRead(args)
                TOOL_CREATE -> execCreate(args)
                TOOL_EDIT -> execEdit(args)
                TOOL_SEARCH_REPLACE -> execSearchReplace(args)
                else -> throw IllegalArgumentException("Unknown Office tool '${call.rawName}'")
            }
            val ok = resultJson.optBoolean("ok", true)
            McpToolExecutionOutcome(
                callId = call.id,
                serverId = LOCAL_OFFICE_SERVER_ID,
                serverName = LOCAL_OFFICE_SERVER_NAME,
                serverHandle = McpServerStore.LOCAL_PHONE_HANDLE,
                toolName = toolName,
                allowed = true,
                decisionLabel = if (ok) "AUTO_ALLOW_LOCAL_OFFICE" else "LOCAL_OFFICE_ERROR",
                isError = !ok,
                textSummary = resultJson.toString(),
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        } catch (t: Throwable) {
            val errObj = JSONObject()
                .put("ok", false)
                .put("tool", toolName)
                .put("error", t.message ?: t.javaClass.simpleName)
            McpToolExecutionOutcome(
                callId = call.id,
                serverId = LOCAL_OFFICE_SERVER_ID,
                serverName = LOCAL_OFFICE_SERVER_NAME,
                serverHandle = McpServerStore.LOCAL_PHONE_HANDLE,
                toolName = toolName,
                allowed = true,
                decisionLabel = "LOCAL_OFFICE_ERROR",
                isError = true,
                textSummary = errObj.toString(),
                durationMs = (clockMs() - startedMs).coerceAtLeast(0L),
            )
        }
    }

    private fun ensureWorkspaceDir(): File = workspaceDirProvider().apply { mkdirs() }

    private fun resolveWorkspaceFile(fileName: String): Pair<File, OfficeFormat> {
        val ws = ensureWorkspaceDir()
        val f = OfficePackageSecurity.resolveSafeWorkspaceFile(ws, fileName)
        val fmt = OfficeFormat.fromFileName(f.name)
            ?: throw OfficeSecurityException("Unsupported Office file format: ${f.name}")
        return f to fmt
    }

    private fun execListFiles(): JSONObject {
        val files = listWorkspaceFiles()
        val arr = JSONArray()
        for (f in files) {
            val fmt = OfficeFormat.fromFileName(f.name) ?: continue
            arr.put(
                JSONObject()
                    .put("file", workspaceRelativePath(f))
                    .put("format", fmt.extension)
                    .put("mime_type", fmt.mimeType)
                    .put("size_bytes", f.length()),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("count", files.size)
            .put("files", arr)
    }

    private fun execInspect(args: JSONObject): JSONObject {
        val fileName = args.optString("file", "").trim()
        val (file, fmt) = resolveWorkspaceFile(fileName)
        if (!file.isFile) throw IllegalArgumentException("Office file '$fileName' does not exist in workspace")

        val mode = args.optString("mode", "outline").trim().lowercase(Locale.ROOT).ifBlank { "outline" }
        return when (mode) {
            "validate" -> OfficePackageSecurity.validateFile(file).toJson().put("file", file.name)
            "query" -> {
                val q = args.optString("query", "")
                val hits = when (fmt) {
                    OfficeFormat.DOCX -> DocxEngine.query(file, textContains = q, styleFilter = args.optString("style", ""))
                    OfficeFormat.XLSX -> XlsxEngine.query(file, textContains = q, sheetSelector = args.optString("sheet", "").ifBlank { null })
                    OfficeFormat.PPTX -> PptxEngine.query(file, textContains = q)
                    OfficeFormat.PDF -> PdfEngine.query(file, textContains = q)
                }
                JSONObject()
                    .put("ok", true)
                    .put("file", file.name)
                    .put("format", fmt.extension)
                    .put("query", q)
                    .put("match_count", hits.length())
                    .put("matches", hits)
            }
            "outline" -> {
                val res = when (fmt) {
                    OfficeFormat.DOCX -> DocxEngine.inspect(file).toJson()
                    OfficeFormat.XLSX -> XlsxEngine.inspect(file)
                    OfficeFormat.PPTX -> PptxEngine.inspect(file)
                    OfficeFormat.PDF -> PdfEngine.inspect(file)
                }
                res.put("ok", true).put("mode", "outline").put("size_bytes", file.length())
            }
            "stats" -> {
                val res = when (fmt) {
                    OfficeFormat.DOCX -> DocxEngine.stats(file)
                    OfficeFormat.XLSX -> XlsxEngine.stats(file)
                    OfficeFormat.PPTX -> PptxEngine.stats(file)
                    OfficeFormat.PDF -> PdfEngine.stats(file)
                }
                res.put("ok", true).put("mode", "stats").put("size_bytes", file.length())
            }
            else -> throw IllegalArgumentException("Unsupported inspect mode '$mode' (expected outline, stats, validate, or query)")
        }
    }

    private fun execRead(args: JSONObject): JSONObject {
        val fileName = args.optString("file", "").trim()
        val (file, fmt) = resolveWorkspaceFile(fileName)
        if (!file.isFile) throw IllegalArgumentException("Office file '$fileName' does not exist in workspace")

        val maxRows = args.optInt("max_rows", DEFAULT_TOOL_READ_ROWS).coerceIn(1, MAX_TOOL_READ_ROWS)
        val res = when (fmt) {
            OfficeFormat.DOCX -> DocxEngine.read(
                file = file,
                path = args.optString("path", "/").ifBlank { "/" },
                startParagraph = args.optInt("start_paragraph", 1).coerceAtLeast(1),
                maxParagraphs = maxRows,
            )
            OfficeFormat.XLSX -> XlsxEngine.readRange(
                file = file,
                sheetSelector = args.optString("sheet", "").ifBlank { null },
                rangeA1 = args.optString("range", "").ifBlank { args.optString("path", "").ifBlank { null } },
                maxRows = maxRows,
                format = args.optString("format", XlsxEngine.FORMAT_MARKDOWN).ifBlank { XlsxEngine.FORMAT_MARKDOWN },
            )
            OfficeFormat.PPTX -> {
                val slideNum = if (args.has("slide") && !args.isNull("slide")) args.optInt("slide", -1) else -1
                if (slideNum >= 1) {
                    PptxEngine.readSlide(file, slideNum)
                } else {
                    val start = args.optInt("start_slide", 1).coerceAtLeast(1)
                    val end = if (args.has("end_slide") && !args.isNull("end_slide")) args.optInt("end_slide") else null
                    PptxEngine.readDeck(file, startSlide = start, endSlide = end)
                }
            }
            OfficeFormat.PDF -> PdfEngine.read(file, maxLines = maxRows)
        }
        return res.put("ok", true)
    }

    private fun moveAtomically(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun execCreate(args: JSONObject): JSONObject {
        val rawFile = args.optString("file", "").trim()
        val (file, fmt) = resolveWorkspaceFile(rawFile)
        val rtl = if (args.has("rtl") && !args.isNull("rtl")) args.optBoolean("rtl") else null
        val title = args.optString("title", "")

        file.parentFile?.mkdirs()
        val tmpFile = File(file.parentFile, ".harmony-create-${UUID.randomUUID()}.${fmt.extension}")
        val bytesWritten = try {
            val written = when (fmt) {
                OfficeFormat.DOCX -> {
                    val paras = parseDocxParagraphSpecs(args.optJSONArray("paragraphs"))
                    val tables = parseDocxTableSpecs(args.optJSONArray("tables"))
                    DocxEngine.create(
                        outFile = tmpFile,
                        title = title,
                        paragraphs = paras,
                        tables = tables,
                        rtl = rtl,
                    )
                }
                OfficeFormat.XLSX -> {
                    val sheets = parseXlsxSheetInputs(args)
                    XlsxEngine.create(
                        outFile = tmpFile,
                        sheets = sheets,
                        rtl = rtl,
                    )
                }
                OfficeFormat.PPTX -> {
                    val slides = parsePptxSlideInputs(args.optJSONArray("slides"))
                    val bg = args.optString("background", "FFFFFF").ifBlank { "FFFFFF" }
                    PptxEngine.create(
                        outFile = tmpFile,
                        title = title,
                        slides = slides,
                        backgroundHex = bg,
                        rtl = rtl,
                    )
                }
                OfficeFormat.PDF -> {
                    val rawParas = parseDocxParagraphSpecs(args.optJSONArray("paragraphs"))
                    val paras = if (rawParas.isNotEmpty()) {
                        rawParas
                    } else {
                        val fallbackBody = args.optString("body", "")
                            .ifBlank { args.optString("content", "") }
                            .ifBlank { args.optString("text", "") }
                        fallbackBody.replace("\r\n", "\n").split("\n")
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .map { DocxParagraphSpec(text = it) }
                    }
                    val tables = parseDocxTableSpecs(args.optJSONArray("tables"))
                    PdfEngine.create(
                        outFile = tmpFile,
                        title = title,
                        paragraphs = paras,
                        tables = tables,
                        rtl = rtl,
                    )
                }
            }

            val validation = OfficePackageSecurity.validateFile(tmpFile)
            if (!validation.ok) {
                throw IllegalStateException("Generated ${fmt.label} failed structural validation: ${validation.errors.joinToString("; ")}")
            }
            moveAtomically(tmpFile, file)
            written
        } finally {
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
        }
        onFileTouched?.invoke(OfficeTouchedFile(file = file, format = fmt, operation = "create", sizeBytes = bytesWritten))

        return JSONObject()
            .put("ok", true)
            .put("file", workspaceRelativePath(file))
            .put("format", fmt.extension)
            .put("mime_type", fmt.mimeType)
            .put("size_bytes", bytesWritten)
            .put("validated", true)
    }

    private fun execEdit(args: JSONObject): JSONObject {
        val fileName = args.optString("file", "").trim()
        val (file, fmt) = resolveWorkspaceFile(fileName)
        if (!file.isFile) throw IllegalArgumentException("Office file '$fileName' does not exist in workspace")
        if (fmt == OfficeFormat.PDF) {
            throw IllegalArgumentException(
                "PDF files are export-only; create a new .pdf with office_create or edit a .docx file.",
            )
        }

        val op = args.optString("op", "").trim().lowercase(Locale.ROOT)
        if (op == "batch") {
            return execAtomicBatch(file, fmt, args.optJSONArray("operations") ?: JSONArray())
        }

        if (op == "merge_template") {
            val outName = args.optString("output_file", "").trim()
            val (outFile, outFmt) = resolveWorkspaceFile(outName)
            if (fmt != OfficeFormat.DOCX || outFmt != OfficeFormat.DOCX) {
                throw IllegalArgumentException("merge_template requires .docx template and output_file")
            }
            outFile.parentFile?.mkdirs()
            val tmpOut = File(outFile.parentFile, ".harmony-merge-${UUID.randomUUID()}.docx")
            val res = try {
                val varsObj = args.optJSONObject("variables") ?: JSONObject()
                val map = LinkedHashMap<String, String>()
                val keys = varsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = varsObj.opt(k)?.toString().orEmpty()
                }
                val mergeRes = DocxEngine.mergeTemplate(file, tmpOut, map).toJson().put("output_file", outFile.name)
                val validation = OfficePackageSecurity.validateFile(tmpOut)
                if (!validation.ok) {
                    throw IllegalStateException("Merged DOCX failed structural validation: ${validation.errors.joinToString("; ")}")
                }
                moveAtomically(tmpOut, outFile)
                mergeRes
            } finally {
                runCatching { if (tmpOut.exists()) tmpOut.delete() }
            }
            onFileTouched?.invoke(
                OfficeTouchedFile(
                    file = outFile,
                    format = fmt,
                    operation = op,
                    sizeBytes = outFile.length(),
                ),
            )
            return res.put("ok", true).put("op", op).put("validated", true)
        }

        if (file.length() > OfficePackageSecurity.MAX_COMPRESSED_BYTES) {
            throw OfficeSecurityException(
                "Office file '${file.name}' exceeds ${OfficePackageSecurity.MAX_COMPRESSED_BYTES / (1024L * 1024L)} MiB limit",
            )
        }
        val snapshotBytes = file.readBytes()
        val res = try {
            val stepRes = applySingleEditOp(file, fmt, op, args)
            val validation = OfficePackageSecurity.validateFile(file)
            if (!validation.ok) {
                OfficePackageSecurity.writeBytesAtomically(file, snapshotBytes)
                throw IllegalStateException(
                    "Post-edit OOXML validation failed (rolled back): ${validation.errors.joinToString("; ")}",
                )
            }
            stepRes
        } catch (t: Throwable) {
            runCatching { OfficePackageSecurity.writeBytesAtomically(file, snapshotBytes) }
            throw t
        }
        onFileTouched?.invoke(
            OfficeTouchedFile(
                file = file,
                format = fmt,
                operation = op,
                sizeBytes = file.length(),
            ),
        )
        return res.put("ok", true).put("op", op).put("validated", true)
    }

    /**
     * OfficeCLI-inspired atomic batch execution: snapshots the original document bytes before
     * running all operations; if ANY operation throws, restores the file byte-for-byte!
     */
    private fun execAtomicBatch(
        file: File,
        fmt: OfficeFormat,
        operations: JSONArray,
    ): JSONObject {
        if (operations.length() == 0) {
            throw IllegalArgumentException("Batch 'operations' array must not be empty")
        }
        if (operations.length() > MAX_BATCH_OPS) {
            throw IllegalArgumentException("Batch exceeds maximum $MAX_BATCH_OPS operations")
        }
        if (file.length() > OfficePackageSecurity.MAX_COMPRESSED_BYTES) {
            throw OfficeSecurityException(
                "Office file '${file.name}' exceeds ${OfficePackageSecurity.MAX_COMPRESSED_BYTES / (1024L * 1024L)} MiB limit",
            )
        }
        val snapshotBytes = file.readBytes()
        val results = JSONArray()
        for (i in 0 until operations.length()) {
            val item = operations.optJSONObject(i)
            if (item == null) {
                OfficePackageSecurity.writeBytesAtomically(file, snapshotBytes)
                return JSONObject()
                    .put("ok", false)
                    .put("file", file.name)
                    .put("atomic_rolled_back", true)
                    .put("failed_index", i)
                    .put("error", "Batch operation #$i must be a JSON object")
            }
            val subOp = item.optString("op", item.optString("command", "")).trim().lowercase(Locale.ROOT)
            try {
                if (subOp == "merge_template") {
                    throw IllegalArgumentException(
                        "merge_template cannot run inside atomic batch (writes a separate output_file); invoke office_edit op='merge_template' directly",
                    )
                }
                val stepRes = if (subOp == "search_replace") {
                    execSearchReplaceOnFile(file, fmt, item)
                } else {
                    applySingleEditOp(file, fmt, subOp, item)
                }
                results.put(stepRes.put("index", i).put("op", subOp).put("ok", true))
            } catch (t: Throwable) {
                OfficePackageSecurity.writeBytesAtomically(file, snapshotBytes)
                return JSONObject()
                    .put("ok", false)
                    .put("file", file.name)
                    .put("atomic_rolled_back", true)
                    .put("failed_index", i)
                    .put("failed_op", subOp)
                    .put("error", t.message ?: t.javaClass.simpleName)
            }
        }

        val validation = OfficePackageSecurity.validateFile(file)
        if (!validation.ok) {
            OfficePackageSecurity.writeBytesAtomically(file, snapshotBytes)
            return JSONObject()
                .put("ok", false)
                .put("file", file.name)
                .put("atomic_rolled_back", true)
                .put("error", "Post-batch OOXML validation failed: ${validation.errors.joinToString("; ")}")
        }
        onFileTouched?.invoke(OfficeTouchedFile(file = file, format = fmt, operation = "batch", sizeBytes = file.length()))
        return JSONObject()
            .put("ok", true)
            .put("file", file.name)
            .put("op", "batch")
            .put("succeeded", results.length())
            .put("atomic_rolled_back", false)
            .put("results", results)
    }

    private fun applySingleEditOp(
        file: File,
        fmt: OfficeFormat,
        op: String,
        args: JSONObject,
    ): JSONObject {
        val rtl = if (args.has("rtl") && !args.isNull("rtl")) args.optBoolean("rtl") else null
        return when (fmt) {
            OfficeFormat.DOCX -> when (op) {
                "append_paragraph" -> {
                    val spec = DocxParagraphSpec(
                        text = args.optString("text", ""),
                        style = args.optString("style", "Normal").ifBlank { "Normal" },
                        headingLevel = args.optInt("heading_level", 0),
                        isBullet = args.optBoolean("is_bullet", false),
                        bold = args.optBoolean("bold", false),
                        italic = args.optBoolean("italic", false),
                        rtl = rtl,
                    )
                    val insertIdx = if (args.has("index") && !args.isNull("index")) args.optInt("index") else null
                    val path = DocxEngine.appendParagraph(file, spec, insertIndex = insertIdx)
                    JSONObject().put("file", file.name).put("path", path)
                }
                "append_table" -> {
                    val rows = parseStringMatrix(args.optJSONArray("rows"))
                    val headerBold = args.optBoolean("header_bold", true)
                    val path = DocxEngine.appendTable(file, DocxTableSpec(rows = rows, headerBold = headerBold, rtl = rtl))
                    JSONObject().put("file", file.name).put("path", path).put("rows", rows.size)
                }
                "set_path" -> {
                    val path = args.optString("path", "").trim()
                    val text = args.optString("text", "")
                    val style = args.optString("style", "").ifBlank { null }
                    val bold = if (args.has("bold") && !args.isNull("bold")) args.optBoolean("bold") else null
                    val italic = if (args.has("italic") && !args.isNull("italic")) args.optBoolean("italic") else null
                    DocxEngine.setByPath(file, path, text, style, bold, italic, rtl)
                }
                "remove_path" -> {
                    val path = args.optString("path", "").trim()
                    val removed = DocxEngine.removeByPath(file, path)
                    JSONObject().put("file", file.name).put("path", path).put("removed", removed)
                }
                "merge_template" -> {
                    val outName = args.optString("output_file", "").trim()
                    val (outFile, outFmt) = resolveWorkspaceFile(outName)
                    if (outFmt != OfficeFormat.DOCX) {
                        throw IllegalArgumentException("merge_template output_file must end with .docx")
                    }
                    val varsObj = args.optJSONObject("variables") ?: JSONObject()
                    val map = LinkedHashMap<String, String>()
                    val keys = varsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        map[k] = varsObj.opt(k)?.toString().orEmpty()
                    }
                    DocxEngine.mergeTemplate(file, outFile, map).toJson().put("output_file", outFile.name)
                }
                else -> throw IllegalArgumentException("Unsupported DOCX edit op '$op'")
            }

            OfficeFormat.XLSX -> when (op) {
                "set_cells" -> {
                    val cellsObj = args.optJSONObject("cells")
                        ?: throw IllegalArgumentException("XLSX set_cells requires 'cells' JSON object")
                    val map = LinkedHashMap<String, Any?>()
                    val keys = cellsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        map[k] = if (cellsObj.isNull(k)) null else cellsObj.get(k)
                    }
                    XlsxEngine.setCells(
                        file = file,
                        sheetSelector = args.optString("sheet", "").ifBlank { null },
                        cells = map,
                        allowFormulas = args.optBoolean("allow_formulas", true),
                    )
                }
                "append_rows" -> {
                    val rows = parseAnyMatrix(args.optJSONArray("rows"))
                    XlsxEngine.appendRows(
                        file = file,
                        sheetSelector = args.optString("sheet", "").ifBlank { null },
                        rows = rows,
                        allowFormulas = args.optBoolean("allow_formulas", true),
                    )
                }
                "add_sheet" -> {
                    val name = args.optString("sheet_name", args.optString("sheet", "")).trim()
                    val rows = parseAnyMatrix(args.optJSONArray("rows"))
                    val headerBold = args.optBoolean("header_bold", true)
                    val allowFormulas = args.optBoolean("allow_formulas", true)
                    XlsxEngine.addSheet(
                        file,
                        XlsxSheetInput(
                            name = name,
                            rows = rows,
                            headerBold = headerBold,
                            rtl = rtl,
                            allowFormulas = allowFormulas,
                        ),
                    )
                }
                else -> throw IllegalArgumentException("Unsupported XLSX edit op '$op'")
            }

            OfficeFormat.PPTX -> when (op) {
                "add_slide" -> {
                    val slideInput = PptxSlideInput(
                        title = args.optString("title", ""),
                        bullets = parseStringList(args.optJSONArray("bullets")),
                        body = args.optString("body", ""),
                        notes = args.optString("notes", ""),
                        backgroundHex = args.optString("background", "").ifBlank { null },
                        rtl = rtl,
                    )
                    val afterSlide = if (args.has("index") && !args.isNull("index")) args.optInt("index") else null
                    PptxEngine.addSlide(file, slideInput, insertAfterSlide = afterSlide)
                }
                "update_slide" -> {
                    val slideNum = args.optInt("slide", -1)
                    if (slideNum < 1) throw IllegalArgumentException("PPTX update_slide requires 1-based 'slide'")
                    val title = if (args.has("title") && !args.isNull("title")) args.optString("title") else null
                    val bullets = if (args.has("bullets") && !args.isNull("bullets")) parseStringList(args.optJSONArray("bullets")) else null
                    val shapeIdx = if (args.has("shape") && !args.isNull("shape")) args.optInt("shape") else null
                    val text = if (args.has("text") && !args.isNull("text")) args.optString("text") else null
                    val notes = if (args.has("notes") && !args.isNull("notes")) args.optString("notes") else null
                    PptxEngine.updateSlide(file, slideNum, title, bullets, shapeIdx, text, notes, rtl)
                }
                "remove_slide" -> {
                    val slideNum = args.optInt("slide", -1)
                    if (slideNum < 1) throw IllegalArgumentException("PPTX remove_slide requires 1-based 'slide'")
                    PptxEngine.removeSlide(file, slideNum)
                }
                else -> throw IllegalArgumentException("Unsupported PPTX edit op '$op'")
            }

            OfficeFormat.PDF -> throw IllegalArgumentException(
                "PDF files are export-only; create a new .pdf with office_create or edit a .docx file.",
            )
        }
    }

    private fun execSearchReplace(args: JSONObject): JSONObject {
        val fileName = args.optString("file", "").trim()
        val (file, fmt) = resolveWorkspaceFile(fileName)
        if (!file.isFile) throw IllegalArgumentException("Office file '$fileName' does not exist in workspace")
        if (file.length() > OfficePackageSecurity.MAX_COMPRESSED_BYTES) {
            throw OfficeSecurityException(
                "Office file '${file.name}' exceeds ${OfficePackageSecurity.MAX_COMPRESSED_BYTES / (1024L * 1024L)} MiB limit",
            )
        }
        val snapshotBytes = file.readBytes()
        val res = try {
            val srRes = execSearchReplaceOnFile(file, fmt, args)
            if (srRes.optInt("replaced", 0) > 0) {
                val validation = OfficePackageSecurity.validateFile(file)
                if (!validation.ok) {
                    OfficePackageSecurity.writeBytesAtomically(file, snapshotBytes)
                    throw IllegalStateException(
                        "Post-search_replace OOXML validation failed (rolled back): ${validation.errors.joinToString("; ")}",
                    )
                }
            }
            srRes
        } catch (t: Throwable) {
            runCatching { OfficePackageSecurity.writeBytesAtomically(file, snapshotBytes) }
            throw t
        }
        if (res.optInt("replaced", 0) > 0) {
            onFileTouched?.invoke(
                OfficeTouchedFile(file = file, format = fmt, operation = "search_replace", sizeBytes = file.length()),
            )
        }
        return res.put("ok", true)
    }

    private fun execSearchReplaceOnFile(file: File, fmt: OfficeFormat, args: JSONObject): JSONObject {
        val find = args.optString("find", "")
        val replace = args.optString("replace", "")
        val caseSensitive = args.optBoolean("case_sensitive", true)
        return when (fmt) {
            OfficeFormat.DOCX -> DocxEngine.searchReplace(
                file = file,
                find = find,
                replace = replace,
                caseSensitive = caseSensitive,
                pathScope = args.optString("path", "/").ifBlank { "/" },
            ).toJson().put("file", file.name)
            OfficeFormat.XLSX -> XlsxEngine.searchReplace(
                file = file,
                find = find,
                replace = replace,
                sheetSelector = args.optString("sheet", "").ifBlank { null },
                caseSensitive = caseSensitive,
            )
            OfficeFormat.PPTX -> PptxEngine.searchReplace(
                file = file,
                find = find,
                replace = replace,
                slideNumber = if (args.has("slide") && !args.isNull("slide")) args.optInt("slide") else null,
                caseSensitive = caseSensitive,
            )
            OfficeFormat.PDF -> throw IllegalArgumentException(
                "PDF files are export-only; create a new .pdf with office_create or edit a .docx file.",
            )
        }
    }

    // ---- JSON Parsing Helpers ----

    private fun parseDocxParagraphSpecs(arr: JSONArray?): List<DocxParagraphSpec> {
        if (arr == null) return emptyList()
        val out = ArrayList<DocxParagraphSpec>(arr.length())
        for (i in 0 until arr.length()) {
            when (val item = arr.opt(i)) {
                is String -> out += DocxParagraphSpec(text = item)
                is JSONObject -> out += DocxParagraphSpec(
                    text = item.optString("text", ""),
                    style = item.optString("style", "Normal").ifBlank { "Normal" },
                    headingLevel = item.optInt("heading_level", 0),
                    isBullet = item.optBoolean("is_bullet", false),
                    bold = item.optBoolean("bold", false),
                    italic = item.optBoolean("italic", false),
                    rtl = if (item.has("rtl") && !item.isNull("rtl")) item.optBoolean("rtl") else null,
                )
            }
        }
        return out
    }

    private fun parseDocxTableSpecs(arr: JSONArray?): List<DocxTableSpec> {
        if (arr == null) return emptyList()
        val out = ArrayList<DocxTableSpec>(arr.length())
        for (i in 0 until arr.length()) {
            when (val item = arr.opt(i)) {
                is JSONObject -> {
                    val rows = parseStringMatrix(item.optJSONArray("rows"))
                    if (rows.isNotEmpty()) {
                        out += DocxTableSpec(
                            rows = rows,
                            headerBold = item.optBoolean("header_bold", true),
                            rtl = if (item.has("rtl") && !item.isNull("rtl")) item.optBoolean("rtl") else null,
                        )
                    }
                }
                is JSONArray -> {
                    val rows = parseStringMatrix(item)
                    if (rows.isNotEmpty()) out += DocxTableSpec(rows = rows)
                }
            }
        }
        return out
    }

    private fun parseXlsxSheetInputs(args: JSONObject): List<XlsxSheetInput> {
        val defaultAllowFormulas = args.optBoolean("allow_formulas", true)
        val sheetsArr = args.optJSONArray("sheets")
        if (sheetsArr != null && sheetsArr.length() > 0) {
            val out = ArrayList<XlsxSheetInput>(sheetsArr.length())
            for (i in 0 until sheetsArr.length()) {
                val obj = sheetsArr.optJSONObject(i) ?: continue
                out += XlsxSheetInput(
                    name = obj.optString("name", "Sheet${i + 1}"),
                    rows = parseAnyMatrix(obj.optJSONArray("rows")),
                    headerBold = obj.optBoolean("header_bold", true),
                    rtl = if (obj.has("rtl") && !obj.isNull("rtl")) obj.optBoolean("rtl") else null,
                    allowFormulas = obj.optBoolean("allow_formulas", defaultAllowFormulas),
                )
            }
            if (out.isNotEmpty()) return out
        }
        val singleName = args.optString("sheet_name", "Sheet1").ifBlank { "Sheet1" }
        val rows = parseAnyMatrix(args.optJSONArray("rows"))
        val rtl = if (args.has("rtl") && !args.isNull("rtl")) args.optBoolean("rtl") else null
        return listOf(XlsxSheetInput(name = singleName, rows = rows, rtl = rtl, allowFormulas = defaultAllowFormulas))
    }

    private fun parsePptxSlideInputs(arr: JSONArray?): List<PptxSlideInput> {
        if (arr == null) return emptyList()
        val out = ArrayList<PptxSlideInput>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            out += PptxSlideInput(
                title = obj.optString("title", ""),
                bullets = parseStringList(obj.optJSONArray("bullets")),
                body = obj.optString("body", ""),
                notes = obj.optString("notes", ""),
                backgroundHex = obj.optString("background", "").ifBlank { null },
                rtl = if (obj.has("rtl") && !obj.isNull("rtl")) obj.optBoolean("rtl") else null,
            )
        }
        return out
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            if (arr.isNull(i)) null else arr.opt(i)?.toString()
        }
    }

    private fun parseStringMatrix(arr: JSONArray?): List<List<String>> {
        if (arr == null) return emptyList()
        val out = ArrayList<List<String>>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: continue
            out += (0 until row.length()).map { j -> if (row.isNull(j)) "" else row.opt(j)?.toString().orEmpty() }
        }
        return out
    }

    private fun parseAnyMatrix(arr: JSONArray?): List<List<Any?>> {
        if (arr == null) return emptyList()
        val out = ArrayList<List<Any?>>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: continue
            out += (0 until row.length()).map { j -> if (row.isNull(j)) null else row.opt(j) }
        }
        return out
    }

    private fun fnSchema(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>,
    ): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", description)
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put("properties", properties)
                        .put("required", JSONArray(required)),
                ),
        )

    private fun strProp(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun intProp(desc: String) = JSONObject().put("type", "integer").put("description", desc)
    private fun boolProp(desc: String) = JSONObject().put("type", "boolean").put("description", desc)
    private fun arrProp(desc: String) = JSONObject().put("type", "array").put("description", desc)
    private fun objProp(desc: String) = JSONObject().put("type", "object").put("description", desc)
    private fun enumProp(desc: String, values: List<String>) = JSONObject()
        .put("type", "string")
        .put("enum", JSONArray(values))
        .put("description", desc)

    companion object {
        const val LOCAL_OFFICE_SERVER_ID = "harmony_office_local"
        const val LOCAL_OFFICE_SERVER_NAME = "Harmony Office"
        const val MAX_BATCH_OPS = 64
        const val MAX_WORKSPACE_LIST_DEPTH = 4
        const val DEFAULT_TOOL_READ_ROWS = 100
        const val MAX_TOOL_READ_ROWS = 200

        const val TOOL_LIST_FILES = "office_list_files"
        const val TOOL_INSPECT = "office_inspect"
        const val TOOL_READ = "office_read"
        const val TOOL_CREATE = "office_create"
        const val TOOL_EDIT = "office_edit"
        const val TOOL_SEARCH_REPLACE = "office_search_replace"

        val TOOL_NAMES: Set<String> = setOf(
            TOOL_LIST_FILES,
            TOOL_INSPECT,
            TOOL_READ,
            TOOL_CREATE,
            TOOL_EDIT,
            TOOL_SEARCH_REPLACE,
        )

        private val OFFICE_INTENT_KEYWORDS_RE = Regex(
            "(?i)(?:\\.(?:docx|xlsx|pptx)\\b|\\b(?:docx|xlsx|pptx|word\\s+doc(?:ument)?|word\\s+file|excel|spreadsheet|workbook|powerpoint|slide\\s*deck|presentation|slides)\\b|" +
                "\\b(?:create|generate|make|build|export|save|write|draft|produce|convert\\s+to)\\s+(?:a\\s+|an\\s+|me\\s+a\\s+|the\\s+)?(?:[\\w-]+\\s+){0,3}\\.?pdf\\b|" +
                "\\bpdf\\s+(?:file|document|report|summary|resume|cv|invoice|letter|contract|guide|brief)\\b|" +
                "وورد|إكسل|اكسل|إكسيل|باوربوينت|بوربوينت|جدول\\s+بيانات|عرض\\s+تقديمي|شرائح\\s+عرض|ملف\\s+(?:وورد|إكسل|اكسل|باوربوينت)|" +
                "(?:أنشئ|انشئ|اصنع|اعمل|اكتب|صدّر|صدر|حوّل\\s+إلى|حول\\s+الى|ولّد|ولد)\\s+(?:لي\\s+)?(?:ملف\\s+|مستند\\s+|تقرير\\s+)?(?:\\.?pdf|بي\\s*دي\\s*[إاأ]ف)|" +
                "(?:ملف|مستند)\\s+(?:\\.?pdf|بي\\s*دي\\s*[إاأ]ف))",
        )

        fun isOfficeTool(rawName: String?): Boolean {
            val clean = rawName?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return clean in TOOL_NAMES
        }

        /**
         * Determines whether the 6 compact built-in Office tools should be exposed on this turn so
         * non-Office casual chats preserve Harmony's `.q4pc` Sticky L0 prefix cache at 0 token cost.
         */
        fun shouldExposeToolsForTurn(
            userPrompt: String,
            attachedOfficeFileNames: List<String> = emptyList(),
            workspaceHasOfficeFiles: Boolean = false,
        ): Boolean {
            if (attachedOfficeFileNames.any { OfficeFormat.fromFileName(it)?.isEditableOoxml == true }) return true
            if (workspaceHasOfficeFiles) return true
            return OFFICE_INTENT_KEYWORDS_RE.containsMatchIn(userPrompt)
        }

        /**
         * Safely stages an attached Office file stream (`.docx` / `.xlsx` / `.pptx`) into the
         * sandboxed local [workspaceDir] with strict compressed size cap and sanitized filename.
         */
        fun stageInputStreamIntoWorkspace(
            workspaceDir: File,
            displayName: String,
            input: InputStream,
            maxBytes: Long = OfficePackageSecurity.MAX_COMPRESSED_BYTES,
        ): File {
            val fmt = OfficeFormat.fromFileName(displayName)
                ?: throw OfficeSecurityException("Unsupported Office attachment: $displayName")
            val rawStem = displayName.substringAfterLast('/').substringAfterLast('\\')
                .substringBeforeLast('.', "document")
                .replace(Regex("[^\\p{L}\\p{N}._-]+"), "_")
                .trim('_', '.')
                .take(48)
                .ifBlank { "document" }
            val safeName = "$rawStem.${fmt.extension}"

            val baos = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n.toLong()
                if (total > maxBytes) {
                    throw OfficeSecurityException(
                        "Attached Office file exceeds ${maxBytes / (1024L * 1024L)} MiB limit",
                    )
                }
                baos.write(buf, 0, n)
            }
            val bytes = baos.toByteArray()
            if (bytes.isEmpty()) {
                throw OfficeSecurityException("Attached Office file '$displayName' is empty")
            }
            // Enforce full package security validation (PK magic header, ZIP-bomb, zip-slip, required
            // OOXML parts, UTF-8/16/32 XXE pre-scan, XML nesting depth cap & relationship integrity)
            // before writing a single byte into the workspace!
            val validation = OfficePackageSecurity.validatePackage(bytes, expectedFormat = fmt)
            if (!validation.ok) {
                throw OfficeSecurityException(
                    "Rejected invalid or unsafe ${fmt.label} attachment '$displayName': " +
                        (validation.errors.firstOrNull() ?: "package validation failed"),
                )
            }

            workspaceDir.mkdirs()
            var candidateName = safeName
            var target = OfficePackageSecurity.resolveSafeWorkspaceFile(workspaceDir, candidateName)
            if (target.exists()) {
                var resolvedUnique: File? = null
                val baseStem = rawStem.take(40).ifBlank { "document" }
                for (suffix in 2..999) {
                    val altName = "${baseStem}_$suffix.${fmt.extension}"
                    val altFile = OfficePackageSecurity.resolveSafeWorkspaceFile(workspaceDir, altName)
                    if (!altFile.exists()) {
                        resolvedUnique = altFile
                        break
                    }
                }
                target = resolvedUnique ?: OfficePackageSecurity.resolveSafeWorkspaceFile(
                    workspaceDir,
                    "${rawStem.take(36).ifBlank { "document" }}_${UUID.randomUUID().toString().take(8)}.${fmt.extension}",
                )
            }
            OfficePackageSecurity.writeBytesAtomically(target, bytes)
            return target
        }
    }
}
