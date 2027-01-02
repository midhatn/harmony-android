// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Splits a live streaming Markdown message cleanly at the last committed newline whenever a
 * GFM pipe table is active at the tail so committed table rows keep stable layout & intrinsic
 * height while the incomplete trailing line renders separately with zero vertical jitter.
 */
@Immutable
data class StreamingMarkdownSplit(
    val committedMarkdown: String,
    val trailingTableLine: String,
    val hasActiveTable: Boolean,
)

object StreamingTableSplitter {

    private val TABLE_SEP_RE = Regex("^\\|?(\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?$")

    /**
     * Splits [raw] into committed Markdown blocks + an isolated incomplete trailing table row
     * when [isStreaming] is `true` and the active tail is inside an unterminated GFM table.
     */
    fun splitForStreaming(raw: String, isStreaming: Boolean): StreamingMarkdownSplit {
        if (!isStreaming || raw.isEmpty()) {
            return StreamingMarkdownSplit(
                committedMarkdown = raw,
                trailingTableLine = "",
                hasActiveTable = containsCommittedTable(raw),
            )
        }
        // If text already ends on a newline, all rows are committed cleanly.
        if (raw.endsWith('\n')) {
            return StreamingMarkdownSplit(
                committedMarkdown = raw,
                trailingTableLine = "",
                hasActiveTable = isTailInsideGfmTable(raw),
            )
        }
        val lastNl = raw.lastIndexOf('\n')
        if (lastNl < 0) {
            return StreamingMarkdownSplit(
                committedMarkdown = raw,
                trailingTableLine = "",
                hasActiveTable = false,
            )
        }
        val committed = raw.substring(0, lastNl + 1)
        val tail = raw.substring(lastNl + 1)
        val tailTrim = tail.trim()
        val activeTable = isTailInsideGfmTable(committed)
        val looksLikeStreamingTableRow = activeTable && (
            tailTrim.startsWith('|') ||
                tailTrim.contains('|')
            )
        return if (looksLikeStreamingTableRow) {
            StreamingMarkdownSplit(
                committedMarkdown = committed,
                trailingTableLine = tail,
                hasActiveTable = true,
            )
        } else {
            StreamingMarkdownSplit(
                committedMarkdown = raw,
                trailingTableLine = "",
                hasActiveTable = activeTable,
            )
        }
    }

    /**
     * Returns `true` if [text] ends inside an unclosed triple-backtick code fence, matching
     * [MarkdownParser.parse] (including ignoring ` ``` ` inside active GFM table rows).
     */
    internal fun hasUnclosedCodeFence(text: String): Boolean {
        if (text.length < 3 || !text.contains("```")) return false
        var inCodeFence = false
        var inGfmTable = false
        var prevLineHadPipe = false
        var pos = 0
        val n = text.length
        while (pos < n) {
            val nl = text.indexOf('\n', pos)
            val rawEnd = if (nl < 0) n else nl
            var lineEnd = rawEnd
            if (lineEnd > pos && text[lineEnd - 1] == '\r') lineEnd--
            var start = pos
            while (start < lineEnd && text[start].isWhitespace()) start++
            var trimEnd = lineEnd
            while (trimEnd > start && text[trimEnd - 1].isWhitespace()) trimEnd--
            val isBlank = start >= trimEnd
            val startsWithFence = !isBlank &&
                (trimEnd - start) >= 3 &&
                text[start] == '`' &&
                text[start + 1] == '`' &&
                text[start + 2] == '`'

            if (inCodeFence) {
                if (startsWithFence) {
                    inCodeFence = false
                    prevLineHadPipe = false
                }
            } else {
                var hasPipe = false
                if (!isBlank) {
                    for (k in start until trimEnd) {
                        if (text[k] == '|') {
                            hasPipe = true
                            break
                        }
                    }
                }
                if (inGfmTable) {
                    if (isBlank) {
                        inGfmTable = false
                        prevLineHadPipe = false
                        if (nl < 0) break
                        pos = nl + 1
                        continue
                    } else if (hasPipe) {
                        if (nl < 0) break
                        pos = nl + 1
                        continue
                    } else {
                        inGfmTable = false
                    }
                }
                if (startsWithFence) {
                    inCodeFence = true
                    prevLineHadPipe = false
                } else if (isBlank) {
                    prevLineHadPipe = false
                } else if (prevLineHadPipe && hasPipe && TABLE_SEP_RE.matches(text.substring(start, trimEnd))) {
                    inGfmTable = true
                    prevLineHadPipe = false
                } else {
                    prevLineHadPipe = hasPipe
                }
            }
            if (nl < 0) break
            pos = nl + 1
        }
        return inCodeFence
    }

    /**
     * Returns `true` if the final non-empty block of [committedText] is an open GFM table
     * (header + separator row already committed, optionally followed by pipe rows, with no
     * intervening blank line, non-pipe paragraph line, or unclosed triple-backtick code fence).
     *
     * Scans backward directly over line offsets (`O(table_tail)` with zero full-string `lines()`
     * allocation on every 120 Hz streaming frame!).
     */
    fun isTailInsideGfmTable(committedText: String): Boolean {
        val len = committedText.length
        if (len == 0 || !committedText.contains('|')) return false
        if (hasUnclosedCodeFence(committedText)) return false

        // Strip a single trailing newline (\n or \r\n) produced by committed lines
        var end = len
        if (end > 0 && committedText[end - 1] == '\n') {
            end--
            if (end > 0 && committedText[end - 1] == '\r') end--
        } else if (end > 0 && committedText[end - 1] == '\r') {
            end--
        }
        if (end <= 0) return false

        fun readPrevLineRange(lineEndExclusive: Int): Pair<Int, Int> {
            val nl = committedText.lastIndexOf('\n', lineEndExclusive - 1)
            val cr = committedText.lastIndexOf('\r', lineEndExclusive - 1)
            val sep = maxOf(nl, cr)
            val start = sep + 1
            return start to lineEndExclusive
        }

        fun prevLineEndBefore(lineStart: Int): Int {
            if (lineStart <= 0) return -1
            var prev = lineStart - 1
            if (prev > 0 && committedText[prev] == '\n' && committedText[prev - 1] == '\r') {
                prev--
            }
            return prev
        }

        // First non-empty line check: a blank line closes the table cleanly
        var (curStart, curEnd) = readPrevLineRange(end)
        var curTrimmed = committedText.substring(curStart, curEnd).trim()
        if (curTrimmed.isEmpty()) return false

        // Walk backward over contiguous pipe rows until we find the GFM separator + header
        while (true) {
            if (curTrimmed.isEmpty()) return false
            if (TABLE_SEP_RE.matches(curTrimmed)) {
                val hdrEnd = prevLineEndBefore(curStart)
                if (hdrEnd <= 0) return false
                val (hdrStart, hdrStop) = readPrevLineRange(hdrEnd)
                return committedText.substring(hdrStart, hdrStop).trim().contains('|')
            }
            if (!curTrimmed.contains('|')) return false
            val nextEnd = prevLineEndBefore(curStart)
            if (nextEnd <= 0) return false
            val range = readPrevLineRange(nextEnd)
            curStart = range.first
            curEnd = range.second
            curTrimmed = committedText.substring(curStart, curEnd).trim()
        }
    }

    private fun containsCommittedTable(text: String): Boolean {
        if (!text.contains('|')) return false
        val lines = text.lines()
        var inCodeFence = false
        for (i in 0 until lines.size - 1) {
            val cur = lines[i].trim()
            if (cur.startsWith("```")) {
                inCodeFence = !inCodeFence
                continue
            }
            if (!inCodeFence && cur.contains('|') && TABLE_SEP_RE.matches(lines[i + 1].trim())) {
                return true
            }
        }
        return false
    }
}

/**
 * Stateful O(|new chars|) streaming GFM table splitter that tracks [openFenceCount],
 * active GFM table state, and prior pipe line incrementally across monotonically growing
 * streaming prefixes — eliminating O(N) `0..N` scans in [StreamingTableSplitter.hasUnclosedCodeFence]
 * on every 41.6 Hz streaming flush (`[P0-7]`).
 */
class IncrementalStreamingTableSplitter {
    private var lastRaw: String = ""
    private var processedOffset: Int = 0
    private var _openFenceCount: Int = 0
    private var inGfmTable: Boolean = false
    private var prevLineHadPipe: Boolean = false

    val openFenceCount: Int
        get() = _openFenceCount

    val processedPrefixLength: Int
        get() = processedOffset

    fun reset() {
        lastRaw = ""
        processedOffset = 0
        _openFenceCount = 0
        inGfmTable = false
        prevLineHadPipe = false
    }

    fun splitForStreaming(raw: String, isStreaming: Boolean): StreamingMarkdownSplit {
        if (!isStreaming || raw.isEmpty()) {
            reset()
            return StreamingTableSplitter.splitForStreaming(raw, isStreaming)
        }
        if (processedOffset > 0 && !isMonotonicPrefixExtension(raw)) {
            reset()
        }

        val lastNl = raw.lastIndexOf('\n')
        if (lastNl < 0) {
            lastRaw = raw
            return StreamingMarkdownSplit(
                committedMarkdown = raw,
                trailingTableLine = "",
                hasActiveTable = false,
            )
        }

        val committedEnd = lastNl + 1
        if (committedEnd > processedOffset) {
            advanceLines(raw, processedOffset, committedEnd)
            processedOffset = committedEnd
        }
        lastRaw = raw

        val activeTable = _openFenceCount == 0 && inGfmTable
        if (committedEnd == raw.length) {
            return StreamingMarkdownSplit(
                committedMarkdown = raw,
                trailingTableLine = "",
                hasActiveTable = activeTable,
            )
        }

        val tail = raw.substring(committedEnd)
        val tailTrim = tail.trim()
        val looksLikeStreamingTableRow = activeTable && (
            tailTrim.startsWith('|') || tailTrim.contains('|')
            )
        return if (looksLikeStreamingTableRow) {
            StreamingMarkdownSplit(
                committedMarkdown = raw.substring(0, committedEnd),
                trailingTableLine = tail,
                hasActiveTable = true,
            )
        } else {
            StreamingMarkdownSplit(
                committedMarkdown = raw,
                trailingTableLine = "",
                hasActiveTable = activeTable,
            )
        }
    }

    private fun isMonotonicPrefixExtension(raw: String): Boolean {
        val prefixLen = processedOffset
        if (raw.length < prefixLen || lastRaw.length < prefixLen) return false
        if (raw.length <= lastRaw.length) {
            return raw.regionMatches(0, lastRaw, 0, prefixLen)
        }
        // O(1) 8-point anchor check for monotonically growing streaming strings
        if (raw[0] != lastRaw[0] || raw[prefixLen - 1] != lastRaw[prefixLen - 1]) return false
        val step = (prefixLen / 8).coerceAtLeast(1)
        var idx = step
        while (idx < prefixLen) {
            if (raw[idx] != lastRaw[idx]) return false
            idx += step
        }
        return true
    }

    private fun advanceLines(text: String, fromOffset: Int, endOffsetExclusive: Int) {
        var pos = fromOffset
        while (pos < endOffsetExclusive) {
            val nl = text.indexOf('\n', pos)
            val rawEnd = if (nl < 0 || nl >= endOffsetExclusive) endOffsetExclusive else nl
            var lineEnd = rawEnd
            if (lineEnd > pos && text[lineEnd - 1] == '\r') lineEnd--
            var start = pos
            while (start < lineEnd && text[start].isWhitespace()) start++
            var trimEnd = lineEnd
            while (trimEnd > start && text[trimEnd - 1].isWhitespace()) trimEnd--
            val isBlank = start >= trimEnd
            val startsWithFence = !isBlank &&
                (trimEnd - start) >= 3 &&
                text[start] == '`' &&
                text[start + 1] == '`' &&
                text[start + 2] == '`'

            if (_openFenceCount > 0) {
                if (startsWithFence) {
                    _openFenceCount = 0
                    prevLineHadPipe = false
                }
            } else {
                var hasPipe = false
                if (!isBlank) {
                    for (k in start until trimEnd) {
                        if (text[k] == '|') {
                            hasPipe = true
                            break
                        }
                    }
                }
                if (inGfmTable) {
                    if (isBlank) {
                        inGfmTable = false
                        prevLineHadPipe = false
                        if (nl < 0 || nl >= endOffsetExclusive) break
                        pos = nl + 1
                        continue
                    } else if (hasPipe) {
                        if (nl < 0 || nl >= endOffsetExclusive) break
                        pos = nl + 1
                        continue
                    } else {
                        inGfmTable = false
                    }
                }
                if (startsWithFence) {
                    _openFenceCount = 1
                    prevLineHadPipe = false
                } else if (isBlank) {
                    prevLineHadPipe = false
                } else if (prevLineHadPipe && hasPipe && TABLE_SEP_RE.matches(text.substring(start, trimEnd))) {
                    inGfmTable = true
                    prevLineHadPipe = false
                } else {
                    prevLineHadPipe = hasPipe
                }
            }
            if (nl < 0 || nl >= endOffsetExclusive) break
            pos = nl + 1
        }
    }

    companion object {
        private val TABLE_SEP_RE = Regex("^\\|?(\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?$")
    }
}

/**
 * Compose-stable immutable table row & data holders so [ZeroTwitchMarkdownTable] carries zero
 * `unstable List<...>` parameters and participates cleanly in Compose structural skipping (`[P0-7]`).
 */
@Immutable
data class ImmutableTableRow(
    val cells: List<String>,
)

@Immutable
data class ImmutableMarkdownTableData(
    val headers: List<String>,
    val rows: List<ImmutableTableRow>,
) {
    val colCount: Int
        get() = maxOf(headers.size, rows.maxOfOrNull { it.cells.size } ?: 0).coerceAtLeast(1)

    companion object {
        fun from(headers: List<String>, rows: List<List<String>>): ImmutableMarkdownTableData =
            ImmutableMarkdownTableData(
                headers = headers,
                rows = rows.map { ImmutableTableRow(it) },
            )
    }
}

/**
 * Pure JVM-testable dynamic column-width solver so narrow columns (like 1-digit line numbers)
 * don't waste `120.dp` and clip trailing Arabic/code columns off-screen on phone viewports.
 */
internal fun computeTableColumnWidthsDp(
    headers: List<String>,
    rows: List<List<String>>,
    colCount: Int,
    fontScale: Float = 1.0f,
): List<Int> {
    val safeCols = colCount.coerceAtLeast(1)
    val scale = fontScale.coerceIn(1.0f, 1.6f)
    fun visibleLen(raw: String): Int =
        raw.replace("**", "").replace("__", "").replace("`", "").replace("~~", "").trim().length
    return List(safeCols) { c ->
        val maxChars = maxOf(
            visibleLen(headers.getOrElse(c) { "" }),
            rows.maxOfOrNull { r -> visibleLen(r.getOrElse(c) { "" }) } ?: 0,
        )
        val base = when {
            maxChars <= 6 -> 64
            maxChars <= 12 -> 96
            maxChars <= 20 -> 128
            maxChars <= 32 -> 164
            else -> 204
        }
        if (scale <= 1.01f) base else (base * scale).toInt()
    }
}

/**
 * Detects whether a GFM table is predominantly Arabic/RTL so Arabic tables always lay out Column 1
 * on the RIGHT edge and start horizontal scrolling from the right even when the app UI is English.
 */
internal fun isArabicDominantTable(
    headers: List<String>,
    rows: List<List<String>>,
): Boolean {
    var arabicLetters = 0
    var latinLetters = 0
    var firstHeaderRtl: Boolean? = null
    fun tally(cell: String, checkFirst: Boolean) {
        if (checkFirst && firstHeaderRtl == null && cell.isNotBlank()) {
            var i = 0
            while (i < cell.length) {
                val cp = Character.codePointAt(cell, i)
                when (Character.getDirectionality(cp)) {
                    Character.DIRECTIONALITY_RIGHT_TO_LEFT,
                    Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
                    -> {
                        firstHeaderRtl = true
                        break
                    }
                    Character.DIRECTIONALITY_LEFT_TO_RIGHT -> {
                        firstHeaderRtl = false
                        break
                    }
                }
                i += Character.charCount(cp)
            }
        }
        var i = 0
        while (i < cell.length) {
            val cp = Character.codePointAt(cell, i)
            if (Character.getDirectionality(cp) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC &&
                Character.isLetter(cp)
            ) {
                arabicLetters++
            } else if (cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code) {
                latinLetters++
            }
            i += Character.charCount(cp)
        }
    }
    for (h in headers) tally(h, checkFirst = true)
    for (r in rows.take(8)) {
        for (c in r) tally(c, checkFirst = false)
    }
    if (arabicLetters == 0) return false
    return (firstHeaderRtl == true && arabicLetters >= 2) || arabicLetters >= latinLetters
}

internal fun resolveTableLayoutDirection(
    headers: List<String>,
    rows: List<List<String>>,
    outerDirection: LayoutDirection,
): LayoutDirection {
    if (isArabicDominantTable(headers, rows)) return LayoutDirection.Rtl
    val hasAnyLatin = headers.any { it.any { c -> c in 'A'..'Z' || c in 'a'..'z' } } ||
        rows.take(8).any { r -> r.any { it.any { c -> c in 'A'..'Z' || c in 'a'..'z' } } }
    val hasAnyArabic = headers.any {
        it.any { c -> Character.getDirectionality(c) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC }
    } || rows.take(8).any { r ->
        r.any { it.any { c -> Character.getDirectionality(c) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC } }
    }
    if (hasAnyLatin && !hasAnyArabic) return LayoutDirection.Ltr
    return outerDirection
}

/**
 * Stable, zero-twitch GFM table renderer with `@Immutable` [ImmutableMarkdownTableData] parameters
 * (fully Compose-skippable!), parsed inline Markdown (`**bold**`, `*italic*`, `` `code` ``),
 * dynamic column widths, explicit-width header & row dividers, and horizontal scroll edge affordance.
 */
@Composable
fun ZeroTwitchMarkdownTable(
    tableData: ImmutableMarkdownTableData,
    tableBg: Color,
    trailingLine: String = "",
    modifier: Modifier = Modifier,
    inlineCodeBg: Color = MaterialTheme.colorScheme.surfaceVariant,
    inlineCodeFg: Color = MaterialTheme.colorScheme.primary,
) {
    val headers = tableData.headers
    val rows = tableData.rows
    val colCount = tableData.colCount
    val fontScale = LocalDensity.current.fontScale
    val outerDir = LocalLayoutDirection.current
    val tableDir = remember(tableData, outerDir) {
        resolveTableLayoutDirection(headers, rows.map { it.cells }, outerDir)
    }
    val colWidthsDp = remember(tableData, colCount, fontScale) {
        computeTableColumnWidthsDp(headers, rows.map { it.cells }, colCount, fontScale)
    }
    val colSpacingDp = 12
    val totalTableWidth: Dp = remember(colWidthsDp, colCount) {
        (colWidthsDp.sum() + colSpacingDp * (colCount - 1).coerceAtLeast(0)).dp
    }
    val scrollState = rememberScrollState()

    CompositionLocalProvider(LocalLayoutDirection provides tableDir) {
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        Surface(
            color = tableBg,
            shape = RoundedCornerShape(10.dp),
            modifier = modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .horizontalScroll(scrollState)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(colSpacingDp.dp),
                        modifier = Modifier.heightIn(min = 24.dp),
                    ) {
                        for (c in 0 until colCount) {
                            val cellText = headers.getOrElse(c) { "" }
                            val annotatedHeader = remember(cellText, inlineCodeBg, inlineCodeFg, isRtl) {
                                buildInlineMarkdown(cellText, inlineCodeBg, inlineCodeFg, inRtlContext = isRtl)
                            }
                            Text(
                                text = annotatedHeader,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    textDirection = TextDirection.Content,
                                    textAlign = TextAlign.Start,
                                ),
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.width(colWidthsDp[c].dp),
                            )
                        }
                    }
                    // Explicit totalTableWidth prevents 0px collapse inside horizontalScroll!
                    Spacer(
                        Modifier
                            .width(totalTableWidth)
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.outline),
                    )
                    rows.forEachIndexed { rowIdx, rowHolder ->
                        key(rowIdx) {
                            val row = rowHolder.cells
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(colSpacingDp.dp),
                                modifier = Modifier.heightIn(min = 22.dp),
                            ) {
                                for (c in 0 until colCount) {
                                    val cell = row.getOrElse(c) { "" }
                                    val annotatedCell = remember(cell, inlineCodeBg, inlineCodeFg, isRtl) {
                                        buildInlineMarkdown(cell, inlineCodeBg, inlineCodeFg, inRtlContext = isRtl)
                                    }
                                    Text(
                                        text = annotatedCell,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            textDirection = TextDirection.Content,
                                            textAlign = TextAlign.Start,
                                        ),
                                        modifier = Modifier.width(colWidthsDp[c].dp),
                                    )
                                }
                            }
                            if (rowIdx < rows.lastIndex) {
                                Spacer(
                                    Modifier
                                        .width(totalTableWidth)
                                        .height(0.5.dp)
                                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                                )
                            }
                        }
                    }
                    if (trailingLine.isNotBlank()) {
                        val tailCells = remember(trailingLine) {
                            MarkdownParser.splitTableRow(trailingLine)
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(colSpacingDp.dp),
                            modifier = Modifier
                                .heightIn(min = 22.dp)
                                .padding(top = 2.dp),
                        ) {
                            for (c in 0 until colCount) {
                                val cell = tailCells.getOrElse(c) { "" }
                                Text(
                                    text = buildInlineMarkdown(
                                        raw = cell,
                                        inlineCodeBg = inlineCodeBg,
                                        inlineCodeFg = inlineCodeFg,
                                        isStreamingTail = true,
                                        inRtlContext = isRtl,
                                    ),
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        textDirection = TextDirection.Content,
                                        textAlign = TextAlign.Start,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(colWidthsDp[c].dp),
                                )
                            }
                        }
                    }
                }
                if (scrollState.canScrollForward) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .drawBehind {
                                val fadeW = 24.dp.toPx().coerceAtMost(size.width)
                                val startX = if (isRtl) 0f else (size.width - fadeW)
                                val colors = if (isRtl) {
                                    listOf(tableBg.copy(alpha = 0.92f), Color.Transparent)
                                } else {
                                    listOf(Color.Transparent, tableBg.copy(alpha = 0.92f))
                                }
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = colors,
                                        startX = startX,
                                        endX = startX + fadeW,
                                    ),
                                    topLeft = Offset(startX, 0f),
                                    size = Size(fadeW, size.height),
                                )
                            },
                    )
                }
            }
        }
    }
}

/**
 * Compatibility overload forwarding into the `@Immutable`-parameter [ZeroTwitchMarkdownTable].
 */
@Composable
fun ZeroTwitchMarkdownTable(
    headers: List<String>,
    rows: List<List<String>>,
    tableBg: Color,
    trailingLine: String = "",
    modifier: Modifier = Modifier,
    inlineCodeBg: Color = MaterialTheme.colorScheme.surfaceVariant,
    inlineCodeFg: Color = MaterialTheme.colorScheme.primary,
) {
    val stableData = remember(headers, rows) {
        ImmutableMarkdownTableData.from(headers, rows)
    }
    ZeroTwitchMarkdownTable(
        tableData = stableData,
        tableBg = tableBg,
        trailingLine = trailingLine,
        modifier = modifier,
        inlineCodeBg = inlineCodeBg,
        inlineCodeFg = inlineCodeFg,
    )
}
