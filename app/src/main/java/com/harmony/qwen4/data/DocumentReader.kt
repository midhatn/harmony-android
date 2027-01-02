// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.graphics.pdf.RenderParams
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.Immutable
import com.harmony.qwen4.ocr.WaraqaDocumentResult
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.ocr.WaraqaPageProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

enum class DocumentKind(val label: String) {
    PDF("PDF"),
    MARKDOWN("Markdown"),
    HTML("HTML"),
    DOCX("DOCX"),
    XLSX("XLSX"),
    PPTX("PPTX"),
    ODT("ODT"),
    EPUB("EPUB"),
    CSV("CSV"),
    CODE("Code"),
    TEXT("Text"),
}

@Immutable
data class AttachedDocument(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String,
    val kind: DocumentKind,
    val badgeText: String,
    val extractedText: String,
    val estimatedTokens: Int,
    val pageOrSectionCount: Int = 1,
    val wordCount: Int = 0,
    val scannedPageImages: List<MediaAttachment> = emptyList(),
    val isLargeDocument: Boolean = false,
    val warningNote: String = "",
    val stagedOfficePath: String = "",
)

/**
 * Zero-dependency universal on-device file reader running strictly on `Dispatchers.IO`:
 * - Text / Markdown / Code / JSON / YAML / XML / CSV / TSV / Logs (`<= 2 MiB` cap, UTF-8/UTF-16 BOM
 *   + `windows-1256` Arabic fallback, binary NUL/control-byte rejection, CSV->GFM table, fenced code)
 * - HTML / HTM / XHTML via [HtmlToMarkdown]
 * - Office & Ebooks (`.docx`, `.xlsx`, `.pptx`, `.odt`, `.epub`) via [OfficeDocumentExtractor]
 * - PDF:
 *   - Tier 1 (Android 15/16 API 35+): OS-native `PdfRenderer.Page.getTextContents()`
 *   - Tier 2 (Android 12–14 API 31–34 w/ `SdkExtensions >= 13`): OS-native `PdfRendererPreV.Page.getTextContents()`
 *   - Arabic Presentation Forms-A/B normalized via `Normalizer.Form.NFKC`
 *   - Tier 3 automatic Scanned-Page Qwen4 Vision fallback (`< 40` non-ws chars/page -> render white
 *     `1024px` bitmap -> up to 4 scanned pages attached as `MediaAttachment` images for Qwen4 27L ViT!)
 *   - Non-seekable SAF streams copied to bounded `<= 25 MiB` `cacheDir/doc_tmp/` and deleted in `finally {}`
 */
object DocumentReader {

    const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    const val MAX_BINARY_FILE_BYTES = 25L * 1024L * 1024L
    const val SMALL_DOC_MAX_TOKENS = 3_000
    const val SCANNED_PAGE_MIN_CHARS = 40
    const val MAX_SCANNED_VISION_PAGES = 4
    const val SCANNED_PAGE_MAX_DIM = 1024
    const val MAX_PDF_TEXT_PAGES = 500
    const val MAX_CSV_ROWS = 1_000

    private const val DOC_TMP_DIR = "doc_tmp"
    private const val STALE_TMP_AGE_MS = 10L * 60L * 1000L

    private val CODE_EXTENSIONS: Map<String, String> = mapOf(
        "kt" to "kotlin",
        "kts" to "kotlin",
        "java" to "java",
        "py" to "python",
        "c" to "c",
        "h" to "c",
        "cc" to "cpp",
        "cpp" to "cpp",
        "hpp" to "cpp",
        "rs" to "rust",
        "go" to "go",
        "js" to "javascript",
        "mjs" to "javascript",
        "ts" to "typescript",
        "tsx" to "tsx",
        "jsx" to "jsx",
        "json" to "json",
        "jsonl" to "json",
        "yaml" to "yaml",
        "yml" to "yaml",
        "toml" to "toml",
        "xml" to "xml",
        "sql" to "sql",
        "sh" to "bash",
        "bash" to "bash",
        "ps1" to "powershell",
        "css" to "css",
        "scss" to "scss",
        "rb" to "ruby",
        "php" to "php",
        "swift" to "swift",
        "dart" to "dart",
        "gradle" to "groovy",
        "ini" to "ini",
        "cfg" to "ini",
        "properties" to "properties",
        "dockerfile" to "dockerfile",
    )

    private val WINDOWS_1256: Charset = runCatching { Charset.forName("windows-1256") }.getOrDefault(Charsets.ISO_8859_1)

    suspend fun readFromUri(
        context: Context,
        uri: Uri,
        mimeHint: String = "",
        onOcrProgress: ((WaraqaPageProgress) -> Unit)? = null,
        isArabic: Boolean = false,
    ): Result<AttachedDocument> = withContext(Dispatchers.IO) {
        try {
            val cr = context.contentResolver
            val displayName = resolveDisplayName(context, uri)
            val resolvedMime = (mimeHint.ifBlank { cr.getType(uri).orEmpty() }).lowercase()
            val kind = detectDocumentKind(displayName, resolvedMime)

            val doc = when (kind) {
                DocumentKind.PDF -> readPdfFromUri(context, uri, displayName, onOcrProgress, isArabic = isArabic)
                DocumentKind.DOCX -> readOfficeFromUri(context, uri, displayName, kind, OfficeDocumentExtractor.Format.DOCX, isArabic = isArabic)
                DocumentKind.XLSX -> readOfficeFromUri(context, uri, displayName, kind, OfficeDocumentExtractor.Format.XLSX, isArabic = isArabic)
                DocumentKind.PPTX -> readOfficeFromUri(context, uri, displayName, kind, OfficeDocumentExtractor.Format.PPTX, isArabic = isArabic)
                DocumentKind.ODT -> readOfficeFromUri(context, uri, displayName, kind, OfficeDocumentExtractor.Format.ODT, isArabic = isArabic)
                DocumentKind.EPUB -> readOfficeFromUri(context, uri, displayName, kind, OfficeDocumentExtractor.Format.EPUB, isArabic = isArabic)
                else -> {
                    val raw = cr.openInputStream(uri)?.use { readBoundedBytes(it, MAX_TEXT_BYTES + 1) }
                        ?: return@withContext Result.failure(IllegalStateException("Unable to open file"))
                    val truncated = raw.size > MAX_TEXT_BYTES
                    val slice = if (truncated) {
                        trimTruncatedBytesToCharBoundary(raw.copyOf(MAX_TEXT_BYTES))
                    } else {
                        raw
                    }
                    parseTextBytes(
                        displayName = displayName,
                        bytes = slice,
                        kind = kind,
                        truncated = truncated,
                        isArabic = isArabic,
                    )
                }
            }
            Result.success(doc)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun detectDocumentKind(fileName: String, mimeType: String = ""): DocumentKind {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val mime = mimeType.lowercase()
        return when {
            ext == "pdf" || mime == "application/pdf" -> DocumentKind.PDF
            ext == "docx" || mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> DocumentKind.DOCX
            ext == "xlsx" || mime == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> DocumentKind.XLSX
            ext == "pptx" || mime == "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> DocumentKind.PPTX
            ext == "odt" || mime == "application/vnd.oasis.opendocument.text" -> DocumentKind.ODT
            ext == "epub" || mime == "application/epub+zip" -> DocumentKind.EPUB
            ext == "html" || ext == "htm" || ext == "xhtml" || mime == "text/html" || mime == "application/xhtml+xml" -> DocumentKind.HTML
            ext == "md" || ext == "markdown" || mime == "text/markdown" -> DocumentKind.MARKDOWN
            ext == "csv" || ext == "tsv" || mime == "text/csv" || mime == "text/tab-separated-values" -> DocumentKind.CSV
            ext in CODE_EXTENSIONS || mime == "application/json" || mime == "application/xml" || mime == "text/xml" -> DocumentKind.CODE
            else -> DocumentKind.TEXT
        }
    }

    /**
     * Backtracks a truncated byte prefix cleanly to a valid UTF-8 (or UTF-16 BOM) codepoint
     * boundary so slicing a `> 2 MiB` file never splits a multi-byte Arabic/emoji sequence
     * (`0xD8`/`0xD9` lead byte) and triggers bogus Windows-1256 full-file mojibake.
     */
    fun trimTruncatedBytesToCharBoundary(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return bytes
        val isUtf16LeBom = bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()
        val isUtf16BeBom = bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()
        if (isUtf16LeBom || isUtf16BeBom) {
            var end = bytes.size and 1.inv() // enforce even byte count
            if (end >= 4) {
                val unit = if (isUtf16LeBom) {
                    ((bytes[end - 1].toInt() and 0xFF) shl 8) or (bytes[end - 2].toInt() and 0xFF)
                } else {
                    ((bytes[end - 2].toInt() and 0xFF) shl 8) or (bytes[end - 1].toInt() and 0xFF)
                }
                if (unit in 0xD800..0xDBFF) {
                    end -= 2 // drop dangling high surrogate
                }
            }
            return if (end == bytes.size) bytes else bytes.copyOf(end.coerceAtLeast(2))
        }

        // UTF-8 boundary check: walk backwards across at most 3 continuation bytes (10xxxxxx)
        var idx = bytes.size - 1
        var contCount = 0
        while (idx >= 0 && contCount < 3 && (bytes[idx].toInt() and 0xC0) == 0x80) {
            idx--
            contCount++
        }
        if (idx < 0) return bytes
        val lead = bytes[idx].toInt() and 0xFF
        val expectedLen = when (lead) {
            in 0xC2..0xDF -> 2
            in 0xE0..0xEF -> 3
            in 0xF0..0xF4 -> 4
            else -> 1
        }
        val presentLen = bytes.size - idx
        if (expectedLen > 1 && presentLen < expectedLen) {
            return bytes.copyOf(idx)
        }
        return bytes
    }

    /**
     * Pure JVM-testable parser for text, Markdown, HTML, CSV/TSV, JSON/code, and log files.
     */
    fun parseTextBytes(
        displayName: String,
        bytes: ByteArray,
        kind: DocumentKind = detectDocumentKind(displayName),
        truncated: Boolean = false,
        isArabic: Boolean = false,
    ): AttachedDocument {
        val safeBytes = if (truncated) trimTruncatedBytesToCharBoundary(bytes) else bytes
        if (safeBytes.isEmpty()) {
            throw IllegalArgumentException("File \"$displayName\" is empty")
        }
        if (isLikelyBinary(safeBytes)) {
            throw IllegalArgumentException("Unsupported binary file \"$displayName\"")
        }
        val decoded = decodeTextWithFallback(safeBytes).replace("\r\n", "\n").replace('\r', '\n')
        val ext = displayName.substringAfterLast('.', "").lowercase()

        var sectionCount = 1
        var badgeOverride: String? = null
        var csvWarning = ""
        val formatted = when (kind) {
            DocumentKind.HTML -> HtmlToMarkdown.convert(decoded)
            DocumentKind.CSV -> {
                val delimiter = if (ext == "tsv") '\t' else ','
                val csvRes = csvToMarkdownTableDetailed(decoded, delimiter = delimiter, maxRows = MAX_CSV_ROWS)
                sectionCount = csvRes.rowCount
                if (csvRes.truncated) {
                    csvWarning = if (isArabic) {
                        "تم اقتصار ملف \u2066CSV\u2069 الكبير على \u2066${csvRes.rowCount}\u2069 من \u2066${csvRes.totalRowsSeen}\u2069 صفاً."
                    } else {
                        "Large CSV capped at ${csvRes.rowCount} of ${csvRes.totalRowsSeen} rows."
                    }
                }
                badgeOverride = if (isArabic) {
                    val unit = when {
                        csvRes.rowCount == 1 -> "صف واحد"
                        csvRes.rowCount == 2 -> "صفان"
                        csvRes.rowCount in 3..10 -> "\u2066${csvRes.rowCount}\u2069 صفوف"
                        else -> "\u2066${csvRes.rowCount}\u2069 صف"
                    }
                    "\u2066CSV\u2069 · $unit"
                } else {
                    "CSV · ${csvRes.rowCount} ${if (csvRes.rowCount == 1) "row" else "rows"}"
                }
                csvRes.markdown
            }
            DocumentKind.CODE -> {
                val lang = CODE_EXTENSIONS[ext] ?: ""
                "```$lang\n${decoded.trimEnd()}\n```"
            }
            DocumentKind.MARKDOWN, DocumentKind.TEXT -> decoded.trim()
            else -> decoded.trim()
        }

        if (formatted.isBlank()) {
            throw IllegalArgumentException("No readable text found in \"$displayName\"")
        }
        val words = countWords(formatted)
        val tokens = ContextMeter.estimateTokens(formatted)
        val badge = badgeOverride ?: buildBadgeText(kind.label, wordCount = words, isArabic = isArabic)
        val warnings = ArrayList<String>(2)
        if (truncated) {
            warnings += if (isArabic) {
                "تم اقتصار النص عند حد \u20662 MiB\u2069."
            } else {
                "Truncated at 2 MiB text limit."
            }
        }
        if (csvWarning.isNotEmpty()) warnings += csvWarning
        return AttachedDocument(
            displayName = displayName,
            kind = kind,
            badgeText = badge,
            extractedText = formatted,
            estimatedTokens = tokens,
            pageOrSectionCount = sectionCount,
            wordCount = words,
            isLargeDocument = tokens > SMALL_DOC_MAX_TOKENS,
            warningNote = warnings.joinToString(" "),
        )
    }

    /**
     * Detects UTF-8 BOM, UTF-16LE/BE BOM, strict UTF-8, and falls back to `windows-1256`
     * (standard legacy Arabic Windows codepage) when input bytes are not valid UTF-8.
     */
    fun decodeTextWithFallback(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        val utf8Result = runCatching {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()
        if (utf8Result != null) return utf8Result
        return String(bytes, WINDOWS_1256)
    }

    /**
     * Rejects binary files (`NUL` byte present or `> 10%` non-whitespace control bytes in the
     * first 8 KiB), while allowing UTF-16 BOM text files cleanly.
     */
    fun isLikelyBinary(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val hasUtf16Bom = bytes.size >= 2 && (
            (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
            )
        if (hasUtf16Bom) return false
        val probeLen = minOf(bytes.size, 8192)
        var controlCount = 0
        for (i in 0 until probeLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) return true
            if (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D && b != 0x0C) {
                controlCount++
            }
        }
        return (controlCount.toDouble() / probeLen.toDouble()) > 0.10
    }

    private val ARABIC_CHAR_RE = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")
    private val REVERSED_RATE_UNIT_RE = Regex(
        "\\b(s|sec|ms|us|ns|min|h|hr|d|yr|px|f|pt)/([A-Za-z]{2,12})\\s+(\\d+(?:[.,]\\d+)?)\\b",
    )
    private val REVERSED_AR_HYPHEN_CODE_RE = Regex(
        "([\\u0600-\\u06FF]+)\\s*(?::\\s*)?(\\d+)-(?=\\s|$|[.،؛,!؟)])",
    )
    private val LEADING_AR_PERIOD_RE = Regex("^\\.([\\u0600-\\u06FF][^\\n]*[^\\n.!؟:])$")

    /**
     * Normalizes Arabic Presentation Forms-A/B (`U+FB50..U+FEFF`, often emitted by PDFs) into
     * canonical logical Arabic Unicode using `Normalizer.Form.NFKC`.
     */
    fun normalizeArabicPresentationForms(raw: String): String {
        if (raw.isEmpty()) return ""
        return Normalizer.normalize(raw, Normalizer.Form.NFKC)
    }

    /**
     * Cleans Android `PdfRenderer` / PDFium extracted page text without harming already-logical Arabic:
     * 1. Normalizes `\r\n` / `\r` line endings to `\n`.
     * 2. Normalizes Arabic Presentation Forms via NFKC.
     * 3. Repairs 100%-unambiguous visually-inverted Arabic Lam-Alef ligatures (`األ`->`الأ`,
     *    `اإل`->`الإ`, `اآل`->`الآ`, `اال`->`الا` — double-Alef prefixes cannot occur in logical Arabic).
     * 4. Repairs PDFium visual-order mixed BiDi reversals on Arabic-containing lines (e.g.
     *    `s/tok 42.5` -> `42.5 tok/s`, `جاما : 1000-` -> `جاما-1000`, leading RTL period `.النص` -> `النص.`,
     *    and mirrored trailing `(` on parenthesized mixed lines).
     */
    fun normalizePdfExtractedText(raw: String): String {
        if (raw.isEmpty()) return ""
        val lf = raw.replace("\r\n", "\n").replace('\r', '\n')
        val nfkc = normalizeArabicPresentationForms(lf)
        if (!ARABIC_CHAR_RE.containsMatchIn(nfkc)) return nfkc

        val lamAlefFixed = nfkc
            .replace("\u0627\u0623\u0644", "\u0627\u0644\u0623") // األ -> الأ
            .replace("\u0627\u0625\u0644", "\u0627\u0644\u0625") // اإل -> الإ
            .replace("\u0627\u0622\u0644", "\u0627\u0644\u0622") // اآل -> الآ
            .replace("\u0627\u0627\u0644", "\u0627\u0644\u0627") // اال -> الا

        val lines = lamAlefFixed.split('\n')
        val fixedLines = ArrayList<String>(lines.size)
        for (line in lines) {
            if (!ARABIC_CHAR_RE.containsMatchIn(line)) {
                fixedLines += line
                continue
            }
            var cur = REVERSED_RATE_UNIT_RE.replace(line) { m ->
                "${m.groupValues[3]} ${m.groupValues[2]}/${m.groupValues[1]}"
            }
            cur = REVERSED_AR_HYPHEN_CODE_RE.replace(cur) { m ->
                "${m.groupValues[1]}-${m.groupValues[2]}"
            }
            val leadDot = LEADING_AR_PERIOD_RE.matchEntire(cur)
            if (leadDot != null) {
                cur = "${leadDot.groupValues[1]}."
            }
            // Repair PDFium mirrored trailing '(' when an Arabic mixed line opened with '(' and never closed with ')'
            if (cur.endsWith("(") && cur.count { it == '(' } == 2 && cur.count { it == ')' } == 0) {
                cur = cur.dropLast(1) + ")"
            }
            fixedLines += cur
        }
        return fixedLines.joinToString("\n")
    }

    data class CsvTableResult(
        val markdown: String,
        val rowCount: Int,
        val truncated: Boolean,
        val totalRowsSeen: Int,
    )

    /**
     * Parses CSV/TSV into a clean GFM Markdown table (quote-aware, capped at `maxRows`) and
     * reports whether additional non-empty rows were truncated alongside total row count.
     */
    fun csvToMarkdownTableDetailed(
        raw: String,
        delimiter: Char = ',',
        maxRows: Int = MAX_CSV_ROWS,
    ): CsvTableResult {
        val safeMaxRows = maxRows.coerceAtLeast(1)
        val parsedRows = ArrayList<List<String>>()
        val row = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        val len = raw.length
        var totalNonEmptyRows = 0
        var truncated = false

        while (i < len) {
            val ch = raw[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && raw[i + 1] == '"') {
                        if (parsedRows.size < safeMaxRows) cell.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else if (parsedRows.size < safeMaxRows) {
                    cell.append(if (ch == '\n' || ch == '\r') ' ' else ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    delimiter -> {
                        if (parsedRows.size < safeMaxRows) {
                            row += cell.toString().trim().replace("|", "\\|")
                            cell.setLength(0)
                        }
                    }
                    '\n', '\r' -> {
                        if (ch == '\r' && i + 1 < len && raw[i + 1] == '\n') i++
                        if (parsedRows.size < safeMaxRows) {
                            row += cell.toString().trim().replace("|", "\\|")
                            cell.setLength(0)
                            if (row.any { it.isNotEmpty() }) {
                                parsedRows += row.toList()
                                totalNonEmptyRows++
                            }
                            row.clear()
                        } else {
                            if (cell.isNotBlank()) {
                                totalNonEmptyRows++
                                truncated = true
                            }
                            cell.setLength(0)
                        }
                    }
                    else -> {
                        if (parsedRows.size < safeMaxRows) {
                            cell.append(ch)
                        } else if (!ch.isWhitespace() && cell.isEmpty()) {
                            cell.append('x') // lightweight non-empty sentinel for remaining row count
                        }
                    }
                }
            }
            i++
        }
        if (parsedRows.size < safeMaxRows && (cell.isNotEmpty() || row.isNotEmpty())) {
            row += cell.toString().trim().replace("|", "\\|")
            if (row.any { it.isNotEmpty() }) {
                parsedRows += row.toList()
                totalNonEmptyRows++
            }
        } else if (parsedRows.size >= safeMaxRows && cell.isNotBlank()) {
            totalNonEmptyRows++
            truncated = true
        }
        if (parsedRows.isEmpty()) return CsvTableResult("", 0, truncated = false, totalRowsSeen = 0)
        val colCount = parsedRows.maxOf { it.size }.coerceIn(1, 32)
        val sb = StringBuilder()
        fun fmt(r: List<String>): String = (0 until colCount).joinToString(" | ", "| ", " |") { c ->
            r.getOrElse(c) { "" }
        }
        sb.appendLine(fmt(parsedRows[0]))
        sb.appendLine((0 until colCount).joinToString(" | ", "| ", " |") { "---" })
        for (rIdx in 1 until parsedRows.size) {
            sb.appendLine(fmt(parsedRows[rIdx]))
        }
        return CsvTableResult(
            markdown = sb.toString().trimEnd(),
            rowCount = parsedRows.size,
            truncated = truncated,
            totalRowsSeen = totalNonEmptyRows,
        )
    }

    /**
     * Parses CSV/TSV into a clean GFM Markdown table (quote-aware, capped at `maxRows`).
     */
    fun csvToMarkdownTable(
        raw: String,
        delimiter: Char = ',',
        maxRows: Int = MAX_CSV_ROWS,
    ): Pair<String, Int> {
        val res = csvToMarkdownTableDetailed(raw, delimiter = delimiter, maxRows = maxRows)
        return Pair(res.markdown, res.rowCount)
    }

    fun countWords(text: String): Int {
        if (text.isBlank()) return 0
        var count = 0
        var inWord = false
        for (ch in text) {
            if (ch.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                count++
                inWord = true
            }
        }
        return count
    }

    fun formatWordCount(words: Int, isArabic: Boolean = false): String = if (isArabic) {
        when {
            words >= 1000 -> "\u2066${String.format(Locale.US, "%.1fK", words / 1000.0)}\u2069 كلمة"
            words == 1 -> "كلمة واحدة"
            words == 2 -> "كلمتان"
            words in 3..10 -> "\u2066$words\u2069 كلمات"
            else -> "\u2066$words\u2069 كلمة"
        }
    } else {
        when {
            words >= 1000 -> String.format(Locale.US, "%.1fK words", words / 1000.0)
            words == 1 -> "1 word"
            else -> "$words words"
        }
    }

    fun buildBadgeText(
        formatLabel: String,
        pageCount: Int = 0,
        scannedCount: Int = 0,
        wordCount: Int = 0,
        sectionCount: Int = 0,
        sectionUnit: String = "",
        isArabic: Boolean = false,
    ): String {
        if (!isArabic) {
            return when {
                formatLabel == "PDF" && scannedCount > 0 && wordCount < 40 ->
                    "PDF · $scannedCount scanned ${if (scannedCount == 1) "page" else "pages"} (Vision)"
                formatLabel == "PDF" && pageCount > 0 && scannedCount > 0 ->
                    "PDF · $pageCount ${if (pageCount == 1) "page" else "pages"} ($scannedCount Vision)"
                formatLabel == "PDF" && pageCount > 0 ->
                    "PDF · $pageCount ${if (pageCount == 1) "page" else "pages"}"
                sectionUnit in setOf("slide", "slides", "sheet", "sheets", "chapter", "chapters") && sectionCount > 0 ->
                    "$formatLabel · $sectionCount $sectionUnit"
                else -> "$formatLabel · ${formatWordCount(wordCount, isArabic = false)}"
            }
        }
        val localizedFormat = when (formatLabel) {
            "Text" -> "نص"
            "Code" -> "كود"
            else -> "\u2066$formatLabel\u2069"
        }
        fun arPages(n: Int): String = when {
            n == 1 -> "صفحة واحدة"
            n == 2 -> "صفحتان"
            n in 3..10 -> "\u2066$n\u2069 صفحات"
            else -> "\u2066$n\u2069 صفحة"
        }
        return when {
            formatLabel == "PDF" && scannedCount > 0 && wordCount < 40 ->
                "$localizedFormat · ${arPages(scannedCount)} ممسوحة (رؤية)"
            formatLabel == "PDF" && pageCount > 0 && scannedCount > 0 ->
                "$localizedFormat · ${arPages(pageCount)} (\u2066$scannedCount\u2069 رؤية)"
            formatLabel == "PDF" && pageCount > 0 ->
                "$localizedFormat · ${arPages(pageCount)}"
            sectionUnit in setOf("slide", "slides") && sectionCount > 0 -> {
                val u = if (sectionCount == 1) "شريحة واحدة" else if (sectionCount == 2) "شريحتان" else if (sectionCount in 3..10) "\u2066$sectionCount\u2069 شرائح" else "\u2066$sectionCount\u2069 شريحة"
                "$localizedFormat · $u"
            }
            sectionUnit in setOf("sheet", "sheets") && sectionCount > 0 -> {
                val u = if (sectionCount == 1) "ورقة واحدة" else if (sectionCount == 2) "ورقتان" else if (sectionCount in 3..10) "\u2066$sectionCount\u2069 أوراق" else "\u2066$sectionCount\u2069 ورقة"
                "$localizedFormat · $u"
            }
            sectionUnit in setOf("chapter", "chapters") && sectionCount > 0 -> {
                val u = if (sectionCount == 1) "فصل واحد" else if (sectionCount == 2) "فصلان" else if (sectionCount in 3..10) "\u2066$sectionCount\u2069 فصول" else "\u2066$sectionCount\u2069 فصل"
                "$localizedFormat · $u"
            }
            else -> "$localizedFormat · ${formatWordCount(wordCount, isArabic = true)}"
        }
    }

    private fun readOfficeFromUri(
        context: Context,
        uri: Uri,
        displayName: String,
        kind: DocumentKind,
        format: OfficeDocumentExtractor.Format,
        isArabic: Boolean = false,
    ): AttachedDocument {
        val result = context.contentResolver.openInputStream(uri)?.use { stream ->
            OfficeDocumentExtractor.extract(stream, format)
        } ?: throw IllegalStateException("Unable to open $displayName")

        if (result.markdown.isBlank()) {
            throw IllegalArgumentException("No readable text found in \"$displayName\"")
        }
        val words = countWords(result.markdown)
        val tokens = ContextMeter.estimateTokens(result.markdown)
        val badge = buildBadgeText(
            formatLabel = result.formatLabel,
            wordCount = words,
            sectionCount = result.sectionCount,
            sectionUnit = result.sectionUnit,
            isArabic = isArabic,
        )
        return AttachedDocument(
            displayName = displayName,
            kind = kind,
            badgeText = badge,
            extractedText = result.markdown,
            estimatedTokens = tokens,
            pageOrSectionCount = result.sectionCount,
            wordCount = words,
            isLargeDocument = tokens > SMALL_DOC_MAX_TOKENS,
            warningNote = if (result.truncated) {
                if (isArabic) {
                    "تم اقتصار جدول البيانات الكبير على \u2066${OfficeDocumentExtractor.MAX_XLSX_ROWS_PER_SHEET}\u2069 صف لكل ورقة."
                } else {
                    "Large spreadsheet capped at ${OfficeDocumentExtractor.MAX_XLSX_ROWS_PER_SHEET} rows per sheet."
                }
            } else {
                ""
            },
        )
    }

    /**
     * Pure JVM-testable assembler deciding whether a PDF's OS-extracted text is sparse
     * (`< 30` non-whitespace chars/page) and promoting offline Waraqa OCR output when available,
     * deferring Vision page image rendering strictly until AFTER Waraqa OCR fails or is unavailable.
     */
    fun assemblePdfDocument(
        displayName: String,
        totalPages: Int,
        extractedPageBlocks: List<String>,
        extractedNonWsChars: Int,
        scannedCount: Int,
        scannedImages: List<MediaAttachment>,
        runOfflineWaraqaOcr: (() -> WaraqaDocumentResult?)? = null,
        isArabic: Boolean = false,
        renderFallbackScannedImages: (() -> List<MediaAttachment>)? = null,
    ): AttachedDocument {
        val safeTotalPages = totalPages.coerceAtLeast(1)
        val shouldTryWaraqa = WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(
            nonWhitespaceChars = extractedNonWsChars,
            pageCount = safeTotalPages,
        )
        if (shouldTryWaraqa && runOfflineWaraqaOcr != null) {
            val ocrRes = runOfflineWaraqaOcr()
            if (ocrRes != null && ocrRes.isSuccess && ocrRes.markdown.isNotBlank()) {
                val ocrText = ocrRes.markdown.trim()
                val ocrWords = countWords(ocrText)
                val ocrTokens = ContextMeter.estimateTokens(ocrText)
                val badge = WaraqaOcrSessionManager.formatScannedPdfOcrBadge(
                    pageCount = ocrRes.processedPages.coerceAtLeast(1),
                    elapsedMs = ocrRes.totalElapsedMs,
                    isArabic = isArabic,
                )
                val warning = if (ocrRes.truncatedByPageCap) {
                    if (isArabic) {
                        "عالجت ورقة \u2066OCR\u2069 أول \u2066${ocrRes.processedPages}\u2069 من \u2066${ocrRes.totalPdfPages}\u2069 صفحة ممسوحة محلياً."
                    } else {
                        "Waraqa OCR processed first ${ocrRes.processedPages} of ${ocrRes.totalPdfPages} scanned pages offline."
                    }
                } else {
                    ""
                }
                return AttachedDocument(
                    displayName = displayName,
                    kind = DocumentKind.PDF,
                    badgeText = badge,
                    extractedText = ocrText,
                    estimatedTokens = ocrTokens,
                    pageOrSectionCount = safeTotalPages,
                    wordCount = ocrWords,
                    scannedPageImages = emptyList(),
                    isLargeDocument = ocrTokens > SMALL_DOC_MAX_TOKENS,
                    warningNote = warning,
                )
            }
        }

        val resolvedScannedImages = if (scannedImages.isNotEmpty()) {
            scannedImages
        } else {
            renderFallbackScannedImages?.invoke().orEmpty()
        }
        val combinedText = extractedPageBlocks.joinToString("\n\n").trim()
        if (combinedText.isEmpty() && resolvedScannedImages.isEmpty()) {
            throw IllegalArgumentException("Could not read pages from \"$displayName\"")
        }
        val words = countWords(combinedText)
        val tokens = ContextMeter.estimateTokens(combinedText)
        val badge = buildBadgeText(
            formatLabel = DocumentKind.PDF.label,
            pageCount = safeTotalPages,
            scannedCount = resolvedScannedImages.size.takeIf { scannedCount > 0 } ?: 0,
            wordCount = words,
            isArabic = isArabic,
        )
        val warning = when {
            scannedCount > MAX_SCANNED_VISION_PAGES ->
                if (isArabic) {
                    "تم إرفاق أول \u2066$MAX_SCANNED_VISION_PAGES\u2069 من \u2066$scannedCount\u2069 صفحة ممسوحة للرؤية."
                } else {
                    "Attached first $MAX_SCANNED_VISION_PAGES of $scannedCount scanned pages for Vision."
                }
            totalPages > MAX_PDF_TEXT_PAGES ->
                if (isArabic) {
                    "تمت فهرسة أول \u2066$MAX_PDF_TEXT_PAGES\u2069 من \u2066$totalPages\u2069 صفحة."
                } else {
                    "Indexed first $MAX_PDF_TEXT_PAGES of $totalPages pages."
                }
            else -> ""
        }
        return AttachedDocument(
            displayName = displayName,
            kind = DocumentKind.PDF,
            badgeText = badge,
            extractedText = combinedText,
            estimatedTokens = tokens,
            pageOrSectionCount = safeTotalPages,
            wordCount = words,
            scannedPageImages = resolvedScannedImages,
            isLargeDocument = tokens > SMALL_DOC_MAX_TOKENS,
            warningNote = warning,
        )
    }

    private suspend fun readPdfFromUri(
        context: Context,
        uri: Uri,
        displayName: String,
        onOcrProgress: ((WaraqaPageProgress) -> Unit)? = null,
        isArabic: Boolean = false,
    ): AttachedDocument {
        val tmpDir = File(context.cacheDir, DOC_TMP_DIR).apply { mkdirs() }
        pruneStaleTmpFiles(tmpDir)
        val tmpFile = File(tmpDir, "pdf_${UUID.randomUUID()}.pdf")
        try {
            // Bounded <= 25 MiB copy from SAF/Drive stream into cacheDir/doc_tmp/, guaranteed deleted in finally{}
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmpFile).use { out ->
                    val buf = ByteArray(16384)
                    var copied = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        copied += n.toLong()
                        if (copied > MAX_BINARY_FILE_BYTES) {
                            throw IllegalArgumentException("PDF exceeds the 25 MiB on-device limit")
                        }
                        out.write(buf, 0, n)
                    }
                    out.fd.sync()
                }
            } ?: throw IllegalStateException("Unable to read PDF stream")

            if (!tmpFile.isFile || tmpFile.length() < 5L) {
                throw IllegalArgumentException("PDF file is empty or unreadable")
            }

            val pfd = ParcelFileDescriptor.open(tmpFile, ParcelFileDescriptor.MODE_READ_ONLY)
            pfd.use { fd ->
                return extractPdfFromPfd(context, fd, displayName, onOcrProgress, isArabic = isArabic)
            }
        } catch (se: SecurityException) {
            throw IllegalStateException("Unable to access PDF (permission denied): ${se.message ?: "SecurityException"}")
        } finally {
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
            runCatching { pruneStaleTmpFiles(tmpDir) }
        }
    }

    private suspend fun extractPdfFromPfd(
        context: Context,
        pfd: ParcelFileDescriptor,
        displayName: String,
        onOcrProgress: ((WaraqaPageProgress) -> Unit)? = null,
        isArabic: Boolean = false,
    ): AttachedDocument {
        val pageBlocks = ArrayList<String>()
        val scannedPageIndices = ArrayList<Int>(MAX_SCANNED_VISION_PAGES)
        var totalPages = 0
        var scannedCount = 0
        var extractedNonWsChars = 0

        // Pass 1 (Text-only scan — ZERO eager 1024px bitmap renders!):
        // PdfRenderer / PdfRendererPreV takes ownership of the dup'd FD; narrow SecurityException strictly
        // to PdfRenderer construction so SAF access errors aren't mislabeled as password-protected (#93).
        try {
            if (Build.VERSION.SDK_INT >= 35) {
                // Tier 1: Android 15/16 native PdfRenderer.Page.getTextContents()
                pfd.dup().use { renderFd ->
                    runCatching { Os.lseek(renderFd.fileDescriptor, 0L, OsConstants.SEEK_SET) }
                    PdfRenderer(renderFd).use { renderer ->
                        totalPages = renderer.pageCount
                        val limit = minOf(totalPages, MAX_PDF_TEXT_PAGES)
                        for (i in 0 until limit) {
                            renderer.openPage(i).use { page ->
                                val rawText = runCatching {
                                    page.textContents.joinToString("\n") { it.text }
                                }.getOrDefault("")
                                val cleanText = normalizePdfExtractedText(rawText).trim()
                                val nonWsLen = cleanText.count { !it.isWhitespace() }
                                extractedNonWsChars += nonWsLen
                                if (nonWsLen >= SCANNED_PAGE_MIN_CHARS) {
                                    pageBlocks += "[Page ${i + 1}]\n$cleanText"
                                } else {
                                    scannedCount++
                                    if (scannedPageIndices.size < MAX_SCANNED_VISION_PAGES) {
                                        scannedPageIndices += i
                                    }
                                    if (cleanText.isNotEmpty()) {
                                        pageBlocks += "[Page ${i + 1}]\n$cleanText"
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13
            ) {
                // Tier 2: Android 12–14 with Play System Update SdkExtensions(S) >= 13 -> PdfRendererPreV
                pfd.dup().use { renderFd ->
                    runCatching { Os.lseek(renderFd.fileDescriptor, 0L, OsConstants.SEEK_SET) }
                    PdfRendererPreV(renderFd).use { renderer ->
                        totalPages = renderer.pageCount
                        val limit = minOf(totalPages, MAX_PDF_TEXT_PAGES)
                        for (i in 0 until limit) {
                            renderer.openPage(i).use { page ->
                                val rawText = runCatching {
                                    page.textContents.joinToString("\n") { it.text }
                                }.getOrDefault("")
                                val cleanText = normalizePdfExtractedText(rawText).trim()
                                val nonWsLen = cleanText.count { !it.isWhitespace() }
                                extractedNonWsChars += nonWsLen
                                if (nonWsLen >= SCANNED_PAGE_MIN_CHARS) {
                                    pageBlocks += "[Page ${i + 1}]\n$cleanText"
                                } else {
                                    scannedCount++
                                    if (scannedPageIndices.size < MAX_SCANNED_VISION_PAGES) {
                                        scannedPageIndices += i
                                    }
                                    if (cleanText.isNotEmpty()) {
                                        pageBlocks += "[Page ${i + 1}]\n$cleanText"
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // Tier 3: Unpatched Android 12–14 -> count pages first, try Waraqa OCR before Vision bitmaps
                pfd.dup().use { renderFd ->
                    runCatching { Os.lseek(renderFd.fileDescriptor, 0L, OsConstants.SEEK_SET) }
                    PdfRenderer(renderFd).use { renderer ->
                        totalPages = renderer.pageCount
                        scannedCount = totalPages
                        val limit = minOf(totalPages, MAX_SCANNED_VISION_PAGES)
                        for (i in 0 until limit) {
                            scannedPageIndices += i
                        }
                    }
                }
            }
        } catch (_: SecurityException) {
            throw IllegalStateException("This PDF is password-protected and cannot be opened.")
        }

        // Pass 2: Day-One Waraqa offline CPU OCR BEFORE rendering any 1024px Vision bitmaps!
        // Saves ~16.3 MiB Native heap & ~450 ms whenever Waraqa OCR succeeds.
        val shouldTryWaraqa = WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(extractedNonWsChars, totalPages)
        val waraqaResult: WaraqaDocumentResult? = if (shouldTryWaraqa && WaraqaOcrService.isAvailable(context)) {
            try {
                pfd.dup().use { ocrFd ->
                    runCatching { Os.lseek(ocrFd.fileDescriptor, 0L, OsConstants.SEEK_SET) }
                    WaraqaOcrService.recognizePdf(
                        context = context,
                        pfd = ocrFd,
                        maxPages = WaraqaOcrService.DEFAULT_MAX_PDF_PAGES,
                        autoOrient = true,
                        onPageProgress = onOcrProgress,
                    )
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        val waraqaSucceeded = waraqaResult != null && waraqaResult.isSuccess && waraqaResult.markdown.isNotBlank()

        // Pass 3 (Deferred Vision fallback): render <= 4 scanned pages ONLY if Waraqa OCR did not succeed.
        val scannedImages = if (!waraqaSucceeded && scannedPageIndices.isNotEmpty()) {
            renderDeferredScannedPdfPages(pfd, scannedPageIndices, displayName)
        } else {
            emptyList()
        }

        return assemblePdfDocument(
            displayName = displayName,
            totalPages = totalPages,
            extractedPageBlocks = pageBlocks,
            extractedNonWsChars = extractedNonWsChars,
            scannedCount = scannedCount,
            scannedImages = scannedImages,
            runOfflineWaraqaOcr = { waraqaResult },
            isArabic = isArabic,
        )
    }

    private suspend fun renderDeferredScannedPdfPages(
        pfd: ParcelFileDescriptor,
        pageIndices: List<Int>,
        displayName: String,
    ): List<MediaAttachment> {
        val out = ArrayList<MediaAttachment>(pageIndices.size)
        if (Build.VERSION.SDK_INT >= 35 ||
            !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13)
        ) {
            pfd.dup().use { renderFd ->
                runCatching { Os.lseek(renderFd.fileDescriptor, 0L, OsConstants.SEEK_SET) }
                PdfRenderer(renderFd).use { renderer ->
                    for (idx in pageIndices) {
                        if (idx !in 0 until renderer.pageCount) continue
                        renderer.openPage(idx).use { page ->
                            renderPdfPageToAttachment(
                                width = page.width,
                                height = page.height,
                                label = "$displayName · p.${idx + 1}",
                            ) { bmp ->
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            }?.let { out += it }
                        }
                    }
                }
            }
        } else {
            val renderParams = RenderParams.Builder(RenderParams.RENDER_MODE_FOR_DISPLAY).build()
            pfd.dup().use { renderFd ->
                runCatching { Os.lseek(renderFd.fileDescriptor, 0L, OsConstants.SEEK_SET) }
                PdfRendererPreV(renderFd).use { renderer ->
                    for (idx in pageIndices) {
                        if (idx !in 0 until renderer.pageCount) continue
                        renderer.openPage(idx).use { page ->
                            renderPdfPageToAttachment(
                                width = page.width,
                                height = page.height,
                                label = "$displayName · p.${idx + 1}",
                            ) { bmp ->
                                page.render(bmp, null, null, renderParams)
                            }?.let { out += it }
                        }
                    }
                }
            }
        }
        return out
    }

    private suspend fun renderPdfPageToAttachment(
        width: Int,
        height: Int,
        label: String,
        renderInto: (Bitmap) -> Unit,
    ): MediaAttachment? {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val scale = SCANNED_PAGE_MAX_DIM.toFloat() / maxOf(safeW, safeH).toFloat()
        val targetW = (safeW * scale).toInt().coerceIn(64, SCANNED_PAGE_MAX_DIM)
        val targetH = (safeH * scale).toInt().coerceIn(64, SCANNED_PAGE_MAX_DIM)
        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bmp).drawColor(Color.WHITE)
            renderInto(bmp)
            MediaEncoder.encodeBitmap(bmp, label = label, maxDim = SCANNED_PAGE_MAX_DIM).getOrNull()
        } finally {
            bmp.recycle()
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)?.trim()
                        if (!name.isNullOrEmpty()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.trim()?.ifBlank { "document.txt" } ?: "document.txt"
    }

    private fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val toRead = minOf(buf.size, maxBytes - total)
            val n = stream.read(buf, 0, toRead)
            if (n <= 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return baos.toByteArray()
    }

    private fun pruneStaleTmpFiles(dir: File, nowMs: Long = System.currentTimeMillis()) {
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (nowMs - f.lastModified()) > STALE_TMP_AGE_MS) {
                runCatching { f.delete() }
            }
        }
    }
}
