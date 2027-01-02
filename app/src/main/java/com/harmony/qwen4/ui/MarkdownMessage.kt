// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import com.harmony.qwen4.arabic.ArabicProsodyEngine
import com.harmony.qwen4.arabic.BaytProsodyResult
import com.harmony.qwen4.arabic.BrokenSide
import com.harmony.qwen4.arabic.LocalTashkeelRenderState
import com.harmony.qwen4.arabic.PoetryCouplet
import com.harmony.qwen4.arabic.ProsodyVerdict
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * Pure-Kotlin incremental Markdown block AST so completed blocks stay referentially
 * equal during streaming and only the live tail block recomposes.
 */
@Immutable
sealed interface MdBlock {
    @Immutable
    data class Heading(val level: Int, val text: String) : MdBlock
    @Immutable
    data class CodeBlock(val lang: String, val code: String, val closed: Boolean) : MdBlock
    @Immutable
    data class BulletList(val items: List<String>) : MdBlock
    @Immutable
    data class NumberedList(val items: List<Pair<String, String>>) : MdBlock
    @Immutable
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock
    @Immutable
    data class Quote(val text: String) : MdBlock
    @Immutable
    data class Paragraph(
        val text: String,
        val isHorizontalRule: Boolean = false,
        val isDisplayMath: Boolean = false,
    ) : MdBlock
    @Immutable
    data class PoetryBlock(
        val couplets: List<PoetryCouplet>,
        val rawText: String,
        val closed: Boolean = true,
    ) : MdBlock
}

object MarkdownParser {
    const val PARSED_CACHE_MAX_SIZE = 64

    private val HEADING_RE = Regex("^(#{1,4})\\s+(.+)$")
    private val BULLET_RE = Regex("^[-*•]\\s+(.+)$")
    private val NUMBERED_RE = Regex("^(\\d+\\.)\\s+(.+)$")
    private val TABLE_SEP_RE = Regex("^\\|?(\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?$")
    private val HR_RE = Regex("^([-*_])(?:\\s*\\1){2,}$")

    // Bounded 64-entry LRU cache for completed messages so 144 Hz scrolling does zero re-parsing.
    private val parsedCacheLock = Any()
    private val parsedCache = object : LinkedHashMap<String, List<MdBlock>>(PARSED_CACHE_MAX_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MdBlock>>?): Boolean =
            size > PARSED_CACHE_MAX_SIZE
    }

    fun getCachedOrNull(raw: String): List<MdBlock>? {
        if (raw.isEmpty()) return emptyList()
        synchronized(parsedCacheLock) {
            return parsedCache[raw]
        }
    }

    fun parseCached(raw: String): List<MdBlock> {
        if (raw.isEmpty()) return emptyList()
        synchronized(parsedCacheLock) {
            parsedCache[raw]?.let { return it }
        }
        val parsed = parse(raw)
        synchronized(parsedCacheLock) {
            parsedCache[raw] = parsed
        }
        return parsed
    }

    /**
     * Pre-parses a batch of completed message texts off the Main thread (e.g. on `Dispatchers.Default`
     * during conversation load `[P1-1]`) so Frame 1 hits [getCachedOrNull] in O(1) with 0 ms Main stall.
     */
    fun preparseBatch(texts: List<String>, maxItems: Int = 8) {
        if (texts.isEmpty()) return
        val slice = if (texts.size <= maxItems) texts else texts.takeLast(maxItems)
        for (raw in slice) {
            if (raw.isBlank()) continue
            if (getCachedOrNull(raw) == null) {
                parseCached(raw)
            }
        }
    }

    fun clearParsedCache() {
        synchronized(parsedCacheLock) {
            parsedCache.clear()
        }
    }

    fun parse(raw: String): List<MdBlock> {
        if (raw.isEmpty()) return emptyList()
        val lines = raw.lines()
        val blocks = mutableListOf<MdBlock>()
        var i = 0
        val n = lines.size

        while (i < n) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                i++
                continue
            }

            // 1. Fenced code block (```lang ... ```)
            if (trimmed.startsWith("```")) {
                val lang = trimmed.removePrefix("```").trim()
                val codeBuf = StringBuilder()
                i++
                var closed = false
                while (i < n) {
                    if (lines[i].trimStart().startsWith("```")) {
                        closed = true
                        i++
                        break
                    }
                    if (codeBuf.isNotEmpty()) codeBuf.append('\n')
                    codeBuf.append(lines[i])
                    i++
                }
                val rawFenceBody = codeBuf.toString()
                if (ArabicProsodyEngine.isPoetryFenceLanguage(lang)) {
                    blocks += MdBlock.PoetryBlock(
                        couplets = ArabicProsodyEngine.parseFencedPoetryLines(rawFenceBody),
                        rawText = rawFenceBody,
                        closed = closed,
                    )
                } else {
                    blocks += MdBlock.CodeBlock(lang = lang, code = rawFenceBody, closed = closed)
                }
                continue
            }

            // 2. Headings (# .. ####)
            val heading = HEADING_RE.matchEntire(trimmed)
            if (heading != null) {
                blocks += MdBlock.Heading(level = heading.groupValues[1].length, text = heading.groupValues[2].trim())
                i++
                continue
            }

            // 2b. Thematic horizontal rule (---, ***, ___) — kept inside MdBlock.Paragraph(isHorizontalRule=true) so external exhaustive when(MdBlock) stays binary/source compatible!
            if (HR_RE.matches(trimmed)) {
                blocks += MdBlock.Paragraph(text = "", isHorizontalRule = true)
                i++
                continue
            }

            // 2c. Standalone display LaTeX math block ($$...$$ or \[...\]) — kept inside
            // MdBlock.Paragraph(isDisplayMath=true) for binary/source compatibility!
            // Lines with trailing prose after a same-line closer (e.g. "$$x = 0.05$$ هي تكلفة الكرة.")
            // fall through to normal paragraph parsing so inline math formats without dropping text.
            val displayKind = classifyDisplayMathLine(trimmed)
            if (displayKind != DisplayMathLineKind.NONE) {
                val isDollar = trimmed.startsWith("$$")
                val openDelim = if (isDollar) "$$" else "\\["
                val closeDelim = if (isDollar) "$$" else "\\]"
                val afterOpen = trimmed.removePrefix(openDelim)
                if (displayKind == DisplayMathLineKind.SINGLE_LINE_STANDALONE) {
                    val sameLineClose = afterOpen.indexOf(closeDelim)
                    val inner = afterOpen.substring(0, sameLineClose).trim()
                    if (inner.isNotEmpty()) {
                        blocks += MdBlock.Paragraph(text = inner, isDisplayMath = true)
                    }
                    i++
                    continue
                }
                val mathBuf = StringBuilder()
                if (afterOpen.isNotBlank()) mathBuf.append(afterOpen.trim())
                var trailingAfterClose = ""
                i++
                while (i < n) {
                    val curLine = lines[i].trim()
                    val closePos = curLine.indexOf(closeDelim)
                    if (closePos >= 0) {
                        val beforeClose = curLine.substring(0, closePos).trim()
                        if (beforeClose.isNotEmpty()) {
                            if (mathBuf.isNotEmpty()) mathBuf.append('\n')
                            mathBuf.append(beforeClose)
                        }
                        trailingAfterClose = curLine.substring(closePos + closeDelim.length).trim()
                        i++
                        break
                    }
                    if (curLine.isNotEmpty()) {
                        if (mathBuf.isNotEmpty()) mathBuf.append('\n')
                        mathBuf.append(curLine)
                    }
                    i++
                }
                val body = mathBuf.toString().trim()
                if (body.isNotEmpty()) {
                    blocks += MdBlock.Paragraph(text = body, isDisplayMath = true)
                }
                if (trailingAfterClose.isNotEmpty()) {
                    blocks += MdBlock.Paragraph(text = trailingAfterClose)
                }
                continue
            }

            // 3. GFM Pipe Table (header row + separator row)
            if (trimmed.contains("|") && i + 1 < n && TABLE_SEP_RE.matches(lines[i + 1].trim())) {
                val headers = splitTableRow(trimmed)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < n && lines[i].trim().contains("|") && lines[i].trim().isNotEmpty()) {
                    rows += splitTableRow(lines[i].trim())
                    i++
                }
                blocks += MdBlock.Table(headers = headers, rows = rows)
                continue
            }

            // 4. Blockquote (> ...)
            if (trimmed.startsWith(">")) {
                val qBuf = StringBuilder()
                while (i < n && lines[i].trim().startsWith(">")) {
                    if (qBuf.isNotEmpty()) qBuf.append('\n')
                    qBuf.append(lines[i].trim().removePrefix(">").trimStart())
                    i++
                }
                blocks += MdBlock.Quote(qBuf.toString())
                continue
            }

            // 5. Bullet list (- / * / •)
            if (BULLET_RE.matches(trimmed)) {
                val items = mutableListOf<String>()
                while (i < n) {
                    val m = BULLET_RE.matchEntire(lines[i].trim()) ?: break
                    items += m.groupValues[1]
                    i++
                }
                blocks += MdBlock.BulletList(items)
                continue
            }

            // 6. Numbered list (1. ...)
            if (NUMBERED_RE.matches(trimmed)) {
                val items = mutableListOf<Pair<String, String>>()
                while (i < n) {
                    val m = NUMBERED_RE.matchEntire(lines[i].trim()) ?: break
                    items += m.groupValues[1] to m.groupValues[2]
                    i++
                }
                blocks += MdBlock.NumberedList(items)
                continue
            }

            // 6b. Unfenced Classical Arabic Poetry couplets (صدر   عجز / صدر ... عجز / صدر *** عجز)
            val unfencedPoetry = if (containsArabicChar(trimmed)) {
                ArabicProsodyEngine.matchUnfencedPoetryRun(lines, i)
            } else {
                null
            }
            if (unfencedPoetry != null) {
                val (couplets, endIdx) = unfencedPoetry
                val rawPoetry = lines.subList(i, endIdx).joinToString("\n")
                blocks += MdBlock.PoetryBlock(couplets = couplets, rawText = rawPoetry, closed = true)
                i = endIdx
                continue
            }

            // 7. Paragraph (coalesce contiguous plain lines until blank or structural block)
            val pBuf = StringBuilder()
            while (i < n) {
                val cur = lines[i]
                val ct = cur.trim()
                if (
                    ct.isEmpty() ||
                    ct.startsWith("```") ||
                    classifyDisplayMathLine(ct) != DisplayMathLineKind.NONE ||
                    ct.startsWith(">") ||
                    HR_RE.matches(ct) ||
                    HEADING_RE.matches(ct) ||
                    BULLET_RE.matches(ct) ||
                    NUMBERED_RE.matches(ct) ||
                    (ct.contains("|") && i + 1 < n && TABLE_SEP_RE.matches(lines[i + 1].trim())) ||
                    (pBuf.isNotEmpty() && containsArabicChar(ct) && ArabicProsodyEngine.matchUnfencedPoetryRun(lines, i) != null)
                ) {
                    break
                }
                if (pBuf.isNotEmpty()) pBuf.append('\n')
                pBuf.append(cur)
                i++
            }
            if (pBuf.isNotEmpty()) {
                blocks += MdBlock.Paragraph(pBuf.toString())
            } else {
                i++
            }
        }
        return blocks
    }

    /**
     * Single-pass GFM table row splitter that respects backslash-escaped pipes (`\|` -> `|`)
     * and pipes inside inline backtick code spans (`` `a | b` ``).
     */
    internal fun splitTableRow(row: String): List<String> {
        var s = row.trim()
        if (s.startsWith("|")) {
            s = s.substring(1)
        }
        // Only strip a trailing unescaped pipe
        if (s.endsWith("|")) {
            var backslashes = 0
            var idx = s.length - 2
            while (idx >= 0 && s[idx] == '\\') {
                backslashes++
                idx--
            }
            if (backslashes % 2 == 0) {
                s = s.dropLast(1)
            }
        }
        val cells = mutableListOf<String>()
        val buf = StringBuilder()
        var inCode = false
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length && s[i + 1] == '|') {
                buf.append('|')
                i += 2
                continue
            }
            if (ch == '`') {
                inCode = !inCode
                buf.append(ch)
                i++
                continue
            }
            if (ch == '|' && !inCode) {
                cells += buf.toString().trim()
                buf.setLength(0)
                i++
                continue
            }
            buf.append(ch)
            i++
        }
        cells += buf.toString().trim()
        return cells
    }

    /**
     * Suppresses dangling unclosed trailing `**`, `__`, `*`, `~~`, or `` ` `` markers on the active
     * streaming tail so bold/code styling never flickers mid-token (zero per-call Regex allocations).
     */
    fun stripDanglingInlineMarkers(text: String): String {
        var out = text
        if (out.endsWith("**")) {
            if (countNonOverlappingPairs(out, '*') % 2 == 1) out = out.dropLast(2)
        } else if (out.endsWith("__")) {
            if (countNonOverlappingPairs(out, '_') % 2 == 1) out = out.dropLast(2)
        } else if (out.endsWith("~~")) {
            if (countNonOverlappingPairs(out, '~') % 2 == 1) out = out.dropLast(2)
        } else if (out.endsWith("*") && !out.endsWith("**")) {
            val singleCount = out.count { it == '*' }
            if (singleCount % 2 == 1) out = out.dropLast(1)
        } else if (out.endsWith("`")) {
            val tickCount = out.count { it == '`' }
            if (tickCount % 2 == 1) out = out.dropLast(1)
        }
        return out
    }

    /**
     * Mid-word streaming Markdown anti-flash stabilizer (O(N), zero Regex allocations):
     * - Strips empty trailing openers (`"Hello **"` -> `"Hello "`, `"Inline `"` -> `"Inline "`)
     *   via [stripDanglingInlineMarkers].
     * - For an active unclosed inline span mid-token (e.g. `"Hello **wor"`, `"Hello **wor*"`,
     *   `"Old ~~pri"`, `` "Run `adb dev" ``, `"Hello *ita"`), auto-closes the matching delimiter
     *   cleanly on the live streaming tail so raw `**` / `~~` / `` ` `` / `*` markers never flash
     *   and font weight never jumps when the closing delimiter arrives on the next token.
     * - Respects inline code spans (never auto-closes `**` inside `` `a ** b` ``), math expressions
     *   (`"2 * 3 = 6"`), and snake_case identifiers (`"foo__bar"`).
     */
    fun stabilizeStreamingInlineMarkdown(text: String): String {
        if (text.isEmpty()) return text
        var out = stripDanglingInlineMarkers(text)
        if (out.isEmpty()) return out

        // Single pass scanning closed inline code spans first and tracking active unclosed spans
        // outside inline code.
        var inCode = false
        var codeOpenIdx = -1
        var boldOpenIdx = -1
        var strikeOpenIdx = -1
        var italicOpenIdx = -1
        var closedItalicAtIdx = -1

        var i = 0
        val n = out.length
        while (i < n) {
            val ch = out[i]
            if (ch == '`') {
                if (inCode) {
                    inCode = false
                    codeOpenIdx = -1
                } else {
                    inCode = true
                    codeOpenIdx = i
                }
                i++
                continue
            }
            if (inCode) {
                i++
                continue
            }
            if (ch == '*' && i + 1 < n && out[i + 1] == '*') {
                if (boldOpenIdx >= 0) {
                    boldOpenIdx = -1
                } else if (i + 2 < n && !out[i + 2].isWhitespace()) {
                    boldOpenIdx = i
                }
                i += 2
                continue
            }
            if (ch == '~' && i + 1 < n && out[i + 1] == '~') {
                if (strikeOpenIdx >= 0) {
                    strikeOpenIdx = -1
                } else if (i + 2 < n && !out[i + 2].isWhitespace()) {
                    strikeOpenIdx = i
                }
                i += 2
                continue
            }
            if (ch == '*') {
                if (italicOpenIdx >= 0) {
                    if (i > italicOpenIdx + 1 && !out[i - 1].isWhitespace()) {
                        italicOpenIdx = -1
                        closedItalicAtIdx = i
                    }
                } else if (i + 1 < n && !out[i + 1].isWhitespace()) {
                    // Require word boundary before '*' so "2*3" / "a*b" is never treated as italic
                    val prevOk = i == 0 || out[i - 1].isWhitespace() || out[i - 1] in "([{\"'"
                    if (prevOk) italicOpenIdx = i
                }
                i++
                continue
            }
            i++
        }

        // 1. Unclosed inline code `code_in_progress -> auto-close cleanly before closing outer spans
        if (inCode && codeOpenIdx >= 0) {
            out = if (codeOpenIdx < out.length - 1) "$out`" else out.dropLast(1)
        }

        // 2. Half-arrived closing delimiter for active **bold* or ~~strike~ -> normalize before auto-close
        //    Do NOT strip '*' when it closed a nested *italic* span inside active **bold** (e.g. "Hello **a *b*").
        val lastCharWasClosedItalic = closedItalicAtIdx == out.lastIndex
        if (boldOpenIdx >= 0 &&
            !lastCharWasClosedItalic &&
            out.endsWith("*") &&
            !out.endsWith("**") &&
            out.length > boldOpenIdx + 3
        ) {
            out = out.dropLast(1)
        }
        if (strikeOpenIdx >= 0 && out.endsWith("~") && !out.endsWith("~~") && out.length > strikeOpenIdx + 3) {
            out = out.dropLast(1)
        }

        // 3. Auto-close active inner spans in LIFO order so nested styling stays balanced
        val openSpans = mutableListOf<Pair<Int, String>>()
        if (boldOpenIdx >= 0 && boldOpenIdx + 2 < out.length) openSpans += boldOpenIdx to "**"
        if (strikeOpenIdx >= 0 && strikeOpenIdx + 2 < out.length) openSpans += strikeOpenIdx to "~~"
        if (italicOpenIdx >= 0 && italicOpenIdx + 1 < out.length && !out.last().isWhitespace()) {
            openSpans += italicOpenIdx to "*"
        }
        if (openSpans.isEmpty()) return out

        openSpans.sortByDescending { it.first }
        val sb = StringBuilder(out.length + 6)
        sb.append(out)
        for ((_, closer) in openSpans) {
            sb.append(closer)
        }
        return sb.toString()
    }

    internal enum class DisplayMathLineKind {
        NONE,
        SINGLE_LINE_STANDALONE,
        OPEN_MULTILINE,
    }

    internal fun classifyDisplayMathLine(trimmed: String): DisplayMathLineKind {
        val isDollar = trimmed.startsWith("$$")
        val isBracket = !isDollar && trimmed.startsWith("\\[")
        if (!isDollar && !isBracket) return DisplayMathLineKind.NONE
        val openDelim = if (isDollar) "$$" else "\\["
        val closeDelim = if (isDollar) "$$" else "\\]"
        val afterOpen = trimmed.removePrefix(openDelim)
        val firstClose = afterOpen.indexOf(closeDelim)
        return when {
            firstClose < 0 -> DisplayMathLineKind.OPEN_MULTILINE
            afterOpen.substring(firstClose + closeDelim.length).isBlank() -> DisplayMathLineKind.SINGLE_LINE_STANDALONE
            else -> DisplayMathLineKind.NONE
        }
    }

    private fun containsArabicChar(text: String): Boolean {
        for (i in 0 until text.length) {
            val c = text[i].code
            if (c in 0x0600..0x06FF) return true
        }
        return false
    }

    private fun countNonOverlappingPairs(text: String, ch: Char): Int {
        var count = 0
        var i = 0
        val lastPairStart = text.length - 2
        while (i <= lastPairStart) {
            if (text[i] == ch && text[i + 1] == ch) {
                count++
                i += 2
            } else {
                i++
            }
        }
        return count
    }
}

/**
 * Pure block-windowing & lazy slicing helpers (`[P1-1]`) preventing `128K` multi-block turns from
 * stalling Compose's Main thread for seconds during initial cold render.
 */
object MarkdownBlockWindowing {
    const val LARGE_MESSAGE_ASYNC_PARSE_CHARS = 2_048
    const val INITIAL_SYNC_BLOCKS_CAP = 12
    const val INCREMENTAL_BLOCKS_PER_FRAME = 8
    const val LAZY_FEED_FLATTEN_CHARS = 2_048
    const val LAZY_FEED_BLOCKS_PER_SLICE = 4

    fun shouldDeferParseOffMain(text: String, isStreaming: Boolean): Boolean =
        !isStreaming && text.length >= LARGE_MESSAGE_ASYNC_PARSE_CHARS && MarkdownParser.getCachedOrNull(text) == null

    fun shouldFlattenInLazyFeed(text: String, isStreaming: Boolean): Boolean =
        !isStreaming && text.length >= LAZY_FEED_FLATTEN_CHARS

    fun computeVisibleBlockCount(
        totalBlocks: Int,
        revealedBlocks: Int,
        isStreaming: Boolean,
    ): Int {
        if (totalBlocks <= 0) return 0
        if (isStreaming || totalBlocks <= INITIAL_SYNC_BLOCKS_CAP) return totalBlocks
        return revealedBlocks.coerceIn(INITIAL_SYNC_BLOCKS_CAP, totalBlocks)
    }

    fun sliceBlocks(
        blocks: List<MdBlock>,
        maxBlocksPerSlice: Int = LAZY_FEED_BLOCKS_PER_SLICE,
    ): List<List<MdBlock>> {
        if (blocks.isEmpty()) return emptyList()
        val cap = maxBlocksPerSlice.coerceAtLeast(1)
        if (blocks.size <= cap) return listOf(blocks)
        val out = ArrayList<List<MdBlock>>((blocks.size + cap - 1) / cap)
        var i = 0
        while (i < blocks.size) {
            val end = minOf(i + cap, blocks.size)
            out += blocks.subList(i, end)
            i = end
        }
        return out
    }
}

@Immutable
data class StableMdBlockList(
    val items: List<MdBlock> = emptyList(),
)

@Immutable
data class IncrementalMdSnapshot(
    val stableBlocks: StableMdBlockList = StableMdBlockList(),
    val tailBlocks: StableMdBlockList = StableMdBlockList(),
) {
    val totalCount: Int
        get() = stableBlocks.items.size + tailBlocks.items.size

    val isEmpty: Boolean
        get() = stableBlocks.items.isEmpty() && tailBlocks.items.isEmpty()
}

/**
 * Stateful O(tail) incremental Markdown block parser for 120 Hz live streaming:
 *
 * - Commits completed Markdown blocks into [stableBlocks] at hermetic block boundaries (blank
 *   lines outside fenced code blocks and closed ```` ``` ```` fences terminated by `\n`).
 * - Reuses exact referentially identical (`===`) [MdBlock] instances AND a referentially stable
 *   [StableMdBlockList] wrapper for all completed blocks so Compose skips recomposing the entire
 *   committed prefix in O(1) while only the active streaming tail recomposes!
 * - Structurally equivalent to [MarkdownParser.parse] on every prefix; transparently resets if the
 *   input string is edited or truncated non-monotonically.
 */
class IncrementalMarkdownParser {
    private var lastRaw: String = ""
    private var lastResult: List<MdBlock> = emptyList()
    private var lastSplit: IncrementalMdSnapshot = IncrementalMdSnapshot()
    private var stablePrefixEnd: Int = 0
    private val stableBlocks = ArrayList<MdBlock>()
    private var stableWrapper: StableMdBlockList = StableMdBlockList()

    val stableBlockCount: Int
        get() = stableBlocks.size

    val stablePrefixLength: Int
        get() = stablePrefixEnd

    fun reset() {
        lastRaw = ""
        lastResult = emptyList()
        lastSplit = IncrementalMdSnapshot()
        stablePrefixEnd = 0
        stableBlocks.clear()
        stableWrapper = StableMdBlockList()
    }

    /**
     * Parses [raw] incrementally into an `@Immutable` [IncrementalMdSnapshot] splitting the
     * frozen [IncrementalMdSnapshot.stableBlocks] prefix (referentially `===` across streaming
     * frames until a new block commits!) from the live [IncrementalMdSnapshot.tailBlocks] suffix.
     */
    fun parseIncrementalSplit(raw: String): IncrementalMdSnapshot {
        if (raw.isEmpty()) {
            reset()
            return lastSplit
        }
        if (raw == lastRaw && !lastSplit.isEmpty) {
            return lastSplit
        }
        var stableChanged = false
        if (stablePrefixEnd > 0 && !matchesStablePrefix(raw)) {
            stablePrefixEnd = 0
            stableBlocks.clear()
            stableWrapper = StableMdBlockList()
            stableChanged = true
        }

        val nextStableEnd = findSafeCommitEnd(raw, stablePrefixEnd)
        if (nextStableEnd > stablePrefixEnd) {
            val newlyCommitted = MarkdownParser.parse(raw.substring(stablePrefixEnd, nextStableEnd))
            if (newlyCommitted.isNotEmpty()) {
                stableBlocks.addAll(newlyCommitted)
                stableChanged = true
            }
            stablePrefixEnd = nextStableEnd
        }
        if (stableChanged) {
            stableWrapper = if (stableBlocks.isEmpty()) {
                StableMdBlockList()
            } else {
                StableMdBlockList(ArrayList(stableBlocks))
            }
        }

        val tailList = if (stablePrefixEnd < raw.length) {
            MarkdownParser.parse(raw.substring(stablePrefixEnd))
        } else {
            emptyList()
        }
        val tailWrapper = if (tailList.isEmpty()) StableMdBlockList() else StableMdBlockList(tailList)
        val split = IncrementalMdSnapshot(
            stableBlocks = stableWrapper,
            tailBlocks = tailWrapper,
        )
        lastRaw = raw
        lastSplit = split
        lastResult = when {
            stableWrapper.items.isEmpty() -> tailList
            tailList.isEmpty() -> stableWrapper.items
            else -> ArrayList<MdBlock>(stableWrapper.items.size + tailList.size).apply {
                addAll(stableWrapper.items)
                addAll(tailList)
            }
        }
        return split
    }

    fun parseIncremental(raw: String): List<MdBlock> {
        if (raw.isEmpty()) {
            reset()
            return emptyList()
        }
        if (raw == lastRaw && lastResult.isNotEmpty()) {
            return lastResult
        }
        parseIncrementalSplit(raw)
        return lastResult
    }

    private fun matchesStablePrefix(raw: String): Boolean {
        val prefixLen = stablePrefixEnd
        if (raw.length < prefixLen || lastRaw.length < prefixLen) return false
        // Exact prefix comparison guarantees interior edits inside committed blocks always re-parse (#303).
        return raw.regionMatches(0, lastRaw, 0, prefixLen)
    }

    private fun findSafeCommitEnd(raw: String, fromOffset: Int): Int {
        var pos = fromOffset
        val n = raw.length
        var inCodeFence = false
        var inDisplayMathDollar = false
        var inDisplayMathBracket = false
        var inGfmTable = false
        var prevLineHadPipe = false
        var lastSafeEnd = fromOffset

        while (pos < n) {
            val nl = raw.indexOf('\n', pos)
            if (nl < 0) break
            var lineEnd = nl
            if (lineEnd > pos && raw[lineEnd - 1] == '\r') {
                lineEnd--
            }
            // Do not commit across standalone '\r' inside a line (let full parser handle rare CR-only splits)
            var hasBareCr = false
            for (k in pos until lineEnd) {
                if (raw[k] == '\r') {
                    hasBareCr = true
                    break
                }
            }
            if (hasBareCr) break

            var start = pos
            while (start < lineEnd && raw[start].isWhitespace()) start++
            var trimEnd = lineEnd
            while (trimEnd > start && raw[trimEnd - 1].isWhitespace()) trimEnd--
            val isBlank = start >= trimEnd
            val trimLen = trimEnd - start
            val startsWithFence = !isBlank &&
                trimLen >= 3 &&
                raw[start] == '`' &&
                raw[start + 1] == '`' &&
                raw[start + 2] == '`'

            if (inCodeFence) {
                if (startsWithFence) {
                    inCodeFence = false
                    prevLineHadPipe = false
                    lastSafeEnd = nl + 1
                }
            } else if (inDisplayMathDollar) {
                if (!isBlank && raw.substring(start, trimEnd).contains("$$")) {
                    inDisplayMathDollar = false
                    prevLineHadPipe = false
                    lastSafeEnd = nl + 1
                }
            } else if (inDisplayMathBracket) {
                if (!isBlank && raw.substring(start, trimEnd).contains("\\]")) {
                    inDisplayMathBracket = false
                    prevLineHadPipe = false
                    lastSafeEnd = nl + 1
                }
            } else {
                var hasPipe = false
                if (!isBlank) {
                    for (k in start until trimEnd) {
                        if (raw[k] == '|') {
                            hasPipe = true
                            break
                        }
                    }
                }
                if (inGfmTable) {
                    if (isBlank) {
                        inGfmTable = false
                        prevLineHadPipe = false
                        lastSafeEnd = nl + 1
                        pos = nl + 1
                        continue
                    } else if (hasPipe) {
                        // Still inside the active GFM table: a table cell starting with ```code``` must NOT open a code fence!
                        pos = nl + 1
                        continue
                    } else {
                        inGfmTable = false
                    }
                }
                if (startsWithFence) {
                    inCodeFence = true
                    prevLineHadPipe = false
                } else if (!isBlank && trimLen >= 2 && (
                        (raw[start] == '$' && raw[start + 1] == '$') ||
                            (raw[start] == '\\' && raw[start + 1] == '[')
                        )
                ) {
                    val trimmedLine = raw.substring(start, trimEnd)
                    when (MarkdownParser.classifyDisplayMathLine(trimmedLine)) {
                        MarkdownParser.DisplayMathLineKind.SINGLE_LINE_STANDALONE -> {
                            prevLineHadPipe = false
                            lastSafeEnd = nl + 1
                        }
                        MarkdownParser.DisplayMathLineKind.OPEN_MULTILINE -> {
                            if (trimmedLine.startsWith("$$")) {
                                inDisplayMathDollar = true
                            } else {
                                inDisplayMathBracket = true
                            }
                            prevLineHadPipe = false
                        }
                        MarkdownParser.DisplayMathLineKind.NONE -> {
                            prevLineHadPipe = hasPipe
                        }
                    }
                } else if (isBlank) {
                    prevLineHadPipe = false
                    lastSafeEnd = nl + 1
                } else if (prevLineHadPipe && hasPipe && TABLE_SEP_RE.matches(raw.substring(start, trimEnd))) {
                    inGfmTable = true
                    prevLineHadPipe = false
                } else {
                    prevLineHadPipe = hasPipe
                }
            }
            pos = nl + 1
        }
        return lastSafeEnd
    }

    companion object {
        private val TABLE_SEP_RE = Regex("^\\|?(\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?$")
    }
}

private const val UNICODE_LRI: Char = '\u2066'
private const val UNICODE_RLI: Char = '\u2067'
private const val UNICODE_PDI: Char = '\u2069'
private val INLINE_MATH_EXPR_RE = Regex("""\d+(?:[.,]\d+)?(?:\s*[+\-−×÷*/=<>^±≈≤≥]\s*\d+(?:[.,]\d+)?)+""")
private val MATH_OPERATOR_RE = Regex("""[+\-−×÷*/=<>^±≈≤≥\\]""")
// General Unicode currency symbol (\p{Sc}: $, €, £, ¥, ₹, ₩, ₺, ...) + European digits (optional leading sign),
// plus standalone signed European numbers (+15%, -3.14, ±0.5). Zero hardcoded currency literals; postfix currencies
// like "10,000 ﷼" stay untouched because digits precede the currency symbol.
private val PREFIX_CURRENCY_NUM_RE = Regex("""[+\-−±]?\p{Sc}\s?[0-9]+(?:[.,][0-9]+)*%?""")
private val SIGNED_NUM_RE = Regex("""[+\-−±][0-9]+(?:[.,][0-9]+)*%?""")

private fun containsRtlDirectionChar(text: CharSequence): Boolean {
    var i = 0
    val n = text.length
    while (i < n) {
        val cp = Character.codePointAt(text, i)
        val dir = Character.getDirectionality(cp)
        if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
            dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
        ) {
            return true
        }
        i += Character.charCount(cp)
    }
    return false
}

/**
 * Pure-Kotlin linear LaTeX-to-Unicode math formatter stripping raw `$$...$$`, `\[...\]`,
 * `\(...\)`, and `$...$` delimiters and converting standard operators, fractions, roots, Greek
 * letters, and super/subscripts cleanly without any external rendering engine.
 */
internal object LatexMathFormatter {
    private val LATEX_COMMANDS: List<Pair<String, String>> = listOf(
        "\\leftrightarrow" to "↔",
        "\\Leftrightarrow" to "⇔",
        "\\rightarrow" to "→",
        "\\Rightarrow" to "⇒",
        "\\leftarrow" to "←",
        "\\Leftarrow" to "⇐",
        "\\subseteq" to "⊆",
        "\\therefore" to "∴",
        "\\because" to "∵",
        "\\varepsilon" to "ε",
        "\\epsilon" to "ε",
        "\\partial" to "∂",
        "\\approx" to "≈",
        "\\forall" to "∀",
        "\\exists" to "∃",
        "\\subset" to "⊂",
        "\\lambda" to "λ",
        "\\Lambda" to "Λ",
        "\\varphi" to "φ",
        "\\degree" to "°",
        "\\times" to "×",
        "\\equiv" to "≡",
        "\\infty" to "∞",
        "\\nabla" to "∇",
        "\\notin" to "∉",
        "\\alpha" to "α",
        "\\gamma" to "γ",
        "\\delta" to "δ",
        "\\Delta" to "Δ",
        "\\theta" to "θ",
        "\\Theta" to "Θ",
        "\\sigma" to "σ",
        "\\Sigma" to "Σ",
        "\\omega" to "ω",
        "\\Omega" to "Ω",
        "\\ldots" to "…",
        "\\cdots" to "…",
        "\\qquad" to "  ",
        "\\cdot" to "·",
        "\\prod" to "∏",
        "\\beta" to "β",
        "\\circ" to "∘",
        "\\dots" to "…",
        "\\quad" to " ",
        "\\div" to "÷",
        "\\neq" to "≠",
        "\\leq" to "≤",
        "\\geq" to "≥",
        "\\sum" to "∑",
        "\\int" to "∫",
        "\\cup" to "∪",
        "\\cap" to "∩",
        "\\rho" to "ρ",
        "\\tau" to "τ",
        "\\phi" to "φ",
        "\\pm" to "±",
        "\\mp" to "∓",
        "\\ne" to "≠",
        "\\le" to "≤",
        "\\ge" to "≥",
        "\\to" to "→",
        "\\in" to "∈",
        "\\mu" to "μ",
        "\\pi" to "π",
        "\\Pi" to "Π",
    )

    private val SUPERSCRIPTS: Map<Char, Char> = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴',
        '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '+' to '⁺', '-' to '⁻', 'n' to 'ⁿ', 'i' to 'ⁱ',
    )

    private val SUBSCRIPTS: Map<Char, Char> = mapOf(
        '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄',
        '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
        '+' to '₊', '-' to '₋', 'i' to 'ᵢ', 'n' to 'ₙ',
    )

    private val TEXT_CMD_RE = Regex("""\\(?:text|mathrm|mathbf|mathit|operatorname)\{([^{}]*)\}""")
    private val SPACE_CMD_RE = Regex("""\\[,;:!]""")
    private val LEFT_RIGHT_RE = Regex("""\\(?:left|right)\b\s*""")

    fun formatToUnicode(rawLatex: String): String {
        var s = rawLatex.trim()
        if (s.startsWith("$$") && s.endsWith("$$") && s.length >= 4) {
            s = s.substring(2, s.length - 2).trim()
        } else if (s.startsWith("\\[") && s.endsWith("\\]") && s.length >= 4) {
            s = s.substring(2, s.length - 2).trim()
        } else if (s.startsWith("\\(") && s.endsWith("\\)") && s.length >= 4) {
            s = s.substring(2, s.length - 2).trim()
        } else if (s.startsWith("$") && s.endsWith("$") && s.length >= 2) {
            s = s.substring(1, s.length - 1).trim()
        }
        if (s.isEmpty()) return ""

        // Unwrap \text{...}, \mathrm{...}, \left / \right, and escaped punctuation
        s = TEXT_CMD_RE.replace(s) { it.groupValues[1] }
        s = LEFT_RIGHT_RE.replace(s, "")
        s = SPACE_CMD_RE.replace(s, " ")
        s = s.replace("\\%", "%").replace("\\$", "$").replace("\\{", "{").replace("\\}", "}")

        // Expand \frac{num}{den} and \sqrt{x} safely (bounded passes for nested braces)
        s = expandFractionsAndRoots(s)

        // Replace LaTeX command names with Unicode glyphs (boundary-checked so \in doesn't eat \infty)
        for ((cmd, glyph) in LATEX_COMMANDS) {
            s = replaceLatexCommand(s, cmd, glyph)
        }

        // Convert ^{...} / ^x and _{...} / _x to Unicode superscripts/subscripts where representable
        s = convertScripts(s, '^', SUPERSCRIPTS)
        s = convertScripts(s, '_', SUBSCRIPTS)

        return s.replace(Regex("[ \\t]{2,}"), " ").trim()
    }

    private fun replaceLatexCommand(src: String, cmd: String, glyph: String): String {
        if (!src.contains(cmd)) return src
        val sb = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            val pos = src.indexOf(cmd, i)
            if (pos < 0) {
                sb.append(src, i, n)
                break
            }
            val after = pos + cmd.length
            val nextIsLetter = after < n && src[after].isLetter()
            if (nextIsLetter) {
                sb.append(src, i, after)
                i = after
            } else {
                sb.append(src, i, pos)
                sb.append(glyph)
                i = after
                if (i < n && src[i] == ' ' && i + 1 < n && src[i + 1].isLetterOrDigit()) {
                    sb.append(' ')
                    i++
                }
            }
        }
        return sb.toString()
    }

    private fun readBalancedGroup(src: String, openBraceIdx: Int): Pair<String, Int>? {
        if (openBraceIdx >= src.length || src[openBraceIdx] != '{') return null
        var depth = 0
        var i = openBraceIdx
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return src.substring(openBraceIdx + 1, i) to (i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    private fun expandFractionsAndRoots(input: String): String {
        var cur = input
        repeat(4) {
            var changed = false
            val out = StringBuilder(cur.length)
            var i = 0
            while (i < cur.length) {
                if (cur.startsWith("\\frac", i)) {
                    var p = i + 5
                    while (p < cur.length && cur[p].isWhitespace()) p++
                    val numGroup = readBalancedGroup(cur, p)
                    if (numGroup != null) {
                        var p2 = numGroup.second
                        while (p2 < cur.length && cur[p2].isWhitespace()) p2++
                        val denGroup = readBalancedGroup(cur, p2)
                        if (denGroup != null) {
                            val num = numGroup.first.trim()
                            val den = denGroup.first.trim()
                            val simpleNum = num.none { it.isWhitespace() || it == '+' || it == '-' }
                            val simpleDen = den.none { it.isWhitespace() || it == '+' || it == '-' }
                            out.append(if (simpleNum) num else "($num)")
                            out.append(if (simpleNum && simpleDen) "/" else " / ")
                            out.append(if (simpleDen) den else "($den)")
                            i = denGroup.second
                            changed = true
                            continue
                        }
                    }
                } else if (cur.startsWith("\\sqrt", i)) {
                    var p = i + 5
                    while (p < cur.length && cur[p].isWhitespace()) p++
                    val argGroup = readBalancedGroup(cur, p)
                    if (argGroup != null) {
                        val inner = argGroup.first.trim()
                        val simple = inner.length <= 2 && inner.all { it.isLetterOrDigit() }
                        out.append('√')
                        out.append(if (simple) inner else "($inner)")
                        i = argGroup.second
                        changed = true
                        continue
                    }
                }
                out.append(cur[i])
                i++
            }
            cur = out.toString()
            if (!changed) return cur
        }
        return cur
    }

    private fun convertScripts(src: String, marker: Char, map: Map<Char, Char>): String {
        if (!src.contains(marker)) return src
        val sb = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            if (src[i] == marker && i + 1 < n) {
                if (src[i + 1] == '{') {
                    val grp = readBalancedGroup(src, i + 1)
                    if (grp != null) {
                        val inner = grp.first.trim()
                        if (inner.isNotEmpty() && inner.all { it in map }) {
                            for (ch in inner) sb.append(map[ch])
                            i = grp.second
                            continue
                        }
                    }
                } else if (src[i + 1] in map) {
                    sb.append(map[src[i + 1]])
                    i += 2
                    continue
                }
            }
            sb.append(src[i])
            i++
        }
        return sb.toString()
    }
}

/**
 * Unicode UAX #9 first-strong BiDi character direction detector so bilingual chats render Arabic
 * headings/paragraphs/bullets/quotes RTL and English blocks LTR regardless of the outer app UI locale.
 */
internal fun isRtlContent(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val dir = Character.getDirectionality(cp)
        when (dir) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_EMBEDDING,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_OVERRIDE,
            -> return true
            Character.DIRECTIONALITY_LEFT_TO_RIGHT,
            Character.DIRECTIONALITY_LEFT_TO_RIGHT_EMBEDDING,
            Character.DIRECTIONALITY_LEFT_TO_RIGHT_OVERRIDE,
            -> return false
        }
        i += Character.charCount(cp)
    }
    return false
}

/**
 * Wraps inline Arabic `#` / `//` comments inside LTR code lines with Unicode RLI..PDI isolates
 * so mixed Arabic + embedded Latin identifier comments read naturally without scrambling.
 */
internal fun isolateArabicCommentsInCode(code: String): String {
    if (code.none { Character.getDirectionality(it) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC }) {
        return code
    }
    return code.lines().joinToString("\n") { line ->
        val commentIdx = findLineCommentStart(line)
        if (commentIdx < 0) {
            line
        } else {
            val commentPart = line.substring(commentIdx)
            val hasArabic = commentPart.any {
                Character.getDirectionality(it) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
            }
            if (!hasArabic) {
                line
            } else {
                val prefix = line.substring(0, commentIdx)
                val markerLen = if (commentPart.startsWith("//")) 2 else 1
                val marker = commentPart.substring(0, markerLen)
                val body = commentPart.substring(markerLen)
                "$prefix$marker$UNICODE_RLI$body$UNICODE_PDI"
            }
        }
    }
}

private fun findLineCommentStart(line: String): Int {
    var inSingle = false
    var inDouble = false
    var escaped = false
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        if (escaped) {
            escaped = false
            i++
            continue
        }
        if (ch == '\\' && (inSingle || inDouble)) {
            escaped = true
            i++
            continue
        }
        if (ch == '\'' && !inDouble) {
            inSingle = !inSingle
        } else if (ch == '"' && !inSingle) {
            inDouble = !inDouble
        } else if (!inSingle && !inDouble) {
            if (ch == '#') return i
            if (ch == '/' && i + 1 < line.length && line[i + 1] == '/') return i
        }
        i++
    }
    return -1
}

fun buildInlineMarkdown(
    raw: String,
    inlineCodeBg: Color,
    inlineCodeFg: Color,
    isStreamingTail: Boolean = false,
    inRtlContext: Boolean = false,
): AnnotatedString {
    val src = if (isStreamingTail) MarkdownParser.stabilizeStreamingInlineMarkdown(raw) else raw
    val isolateRtlTokens = inRtlContext || containsRtlDirectionChar(src)
    return buildAnnotatedString {
        appendInlineMarkdownSpan(
            src = src,
            inlineCodeBg = inlineCodeBg,
            inlineCodeFg = inlineCodeFg,
            depth = 0,
            isolateRtlTokens = isolateRtlTokens,
        )
    }
}

private fun AnnotatedString.Builder.appendInlineMarkdownSpan(
    src: String,
    inlineCodeBg: Color,
    inlineCodeFg: Color,
    depth: Int,
    isolateRtlTokens: Boolean,
) {
    var i = 0
    val n = src.length
    while (i < n) {
        // Inline code: `code` — isolated strictly LTR via Unicode LRI/PDI so equations/JSON/punctuation never mirror in Arabic RTL
        if (src[i] == '`') {
            val end = src.indexOf('`', i + 1)
            if (end > i + 1) {
                val startOut = length
                append(UNICODE_LRI)
                append(src.substring(i + 1, end))
                append(UNICODE_PDI)
                addStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = inlineCodeBg,
                        color = inlineCodeFg,
                        fontSize = 13.sp,
                    ),
                    startOut,
                    length,
                )
                i = end + 1
                continue
            }
        }
        // Inline LaTeX math delimiters \( ... \) or \[ ... \] — strip delimiters, format Unicode math, isolate strictly LTR
        if (src[i] == '\\' && i + 1 < n && (src[i + 1] == '(' || src[i + 1] == '[')) {
            val closeToken = if (src[i + 1] == '(') "\\)" else "\\]"
            val end = src.indexOf(closeToken, i + 2)
            if (end > i + 2) {
                val formatted = LatexMathFormatter.formatToUnicode(src.substring(i + 2, end))
                if (formatted.isNotEmpty()) {
                    append(UNICODE_LRI)
                    append(formatted)
                    append(UNICODE_PDI)
                }
                i = end + 2
                continue
            }
        }
        // Inline $$...$$ math span — strip delimiters, format Unicode math, isolate strictly LTR
        if (src[i] == '$' && i + 1 < n && src[i + 1] == '$') {
            val end = src.indexOf("$$", i + 2)
            if (end > i + 2) {
                val formatted = LatexMathFormatter.formatToUnicode(src.substring(i + 2, end))
                if (formatted.isNotEmpty()) {
                    append(UNICODE_LRI)
                    append(formatted)
                    append(UNICODE_PDI)
                }
                i = end + 2
                continue
            }
        }
        // Inline $...$ math span (must contain math operator, no edge whitespace, closing '$' NOT
        // immediately followed by a digit so currency ranges like "$10-$20" or "$0.05 - ($1.05)" stay untouched)
        if (src[i] == '$' && i + 1 < n && !src[i + 1].isWhitespace() && src[i + 1] != '$') {
            val end = src.indexOf('$', i + 1)
            val followedByDigit = end >= 0 && end + 1 < n && src[end + 1].isDigit()
            if (end > i + 1 && !src[end - 1].isWhitespace() && !followedByDigit) {
                val inner = src.substring(i + 1, end)
                val lastCh = inner.last()
                val endsWithTrailingOp = lastCh == '+' || lastCh == '-' || lastCh == '/' || lastCh == '*' || lastCh == '('
                val hasNonTextRtl = containsRtlDirectionChar(inner) && !inner.contains("\\text{")
                if (!inner.contains('\n') && !endsWithTrailingOp && !hasNonTextRtl && MATH_OPERATOR_RE.containsMatchIn(inner)) {
                    val formatted = LatexMathFormatter.formatToUnicode(inner)
                    if (formatted.isNotEmpty()) {
                        append(UNICODE_LRI)
                        append(formatted)
                        append(UNICODE_PDI)
                    }
                    i = end + 1
                    continue
                }
            }
        }
        // Inline link: [label](url) -> render styled label cleanly without leaking raw brackets/URL syntax
        if (src[i] == '[') {
            val closeBracket = src.indexOf(']', i + 1)
            if (closeBracket > i + 1 && closeBracket + 1 < n && src[closeBracket + 1] == '(') {
                val closeParen = src.indexOf(')', closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    val labelText = src.substring(i + 1, closeBracket)
                    val urlText = src.substring(closeBracket + 2, closeParen).trim()
                    if (urlText.startsWith("http://") || urlText.startsWith("https://") || urlText.startsWith("mailto:")) {
                        val startOut = length
                        if (depth < 2) {
                            appendInlineMarkdownSpan(labelText, inlineCodeBg, inlineCodeFg, depth + 1, isolateRtlTokens)
                        } else {
                            append(labelText)
                        }
                        addStyle(
                            SpanStyle(
                                color = inlineCodeFg,
                                textDecoration = TextDecoration.Underline,
                            ),
                            startOut,
                            length,
                        )
                        i = closeParen + 1
                        continue
                    }
                }
            }
        }
        // Strikethrough: ~~text~~
        if (i + 1 < n && src[i] == '~' && src[i + 1] == '~') {
            val end = src.indexOf("~~", i + 2)
            if (end > i + 2) {
                val startOut = length
                val inner = src.substring(i + 2, end)
                if (depth < 2) {
                    appendInlineMarkdownSpan(inner, inlineCodeBg, inlineCodeFg, depth + 1, isolateRtlTokens)
                } else {
                    append(isolateBareMathEquationsLtr(inner, isolateRtlTokens))
                }
                addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), startOut, length)
                i = end + 2
                continue
            }
        }
        // Bold: **text** (recursively parses nested `code` and *italic* spans!)
        if (i + 1 < n && src[i] == '*' && src[i + 1] == '*') {
            var end = src.indexOf("**", i + 2)
            // When nested *italic* closes directly before **bold** closes ("**a *b***"),
            // match the outer "**" so inner "*b*" stays balanced without a stray trailing "*".
            if (end > i + 2 && end + 2 < n && src[end + 2] == '*') {
                end += 1
            }
            if (end > i + 2) {
                val startOut = length
                val boldInner = src.substring(i + 2, end)
                if (depth < 2) {
                    appendInlineMarkdownSpan(boldInner, inlineCodeBg, inlineCodeFg, depth + 1, isolateRtlTokens)
                } else {
                    append(isolateBareMathEquationsLtr(boldInner, isolateRtlTokens))
                }
                addStyle(SpanStyle(fontWeight = FontWeight.Bold), startOut, length)
                i = end + 2
                continue
            }
        }
        // Italic: *text* (only if not whitespace after opening *)
        if (src[i] == '*' && i + 1 < n && !src[i + 1].isWhitespace() && src[i + 1] != '*') {
            val end = src.indexOf('*', i + 1)
            if (end > i + 1 && !src[end - 1].isWhitespace()) {
                val startOut = length
                val italicInner = src.substring(i + 1, end)
                if (depth < 2) {
                    appendInlineMarkdownSpan(italicInner, inlineCodeBg, inlineCodeFg, depth + 1, isolateRtlTokens)
                } else {
                    append(isolateBareMathEquationsLtr(italicInner, isolateRtlTokens))
                }
                addStyle(SpanStyle(fontStyle = FontStyle.Italic), startOut, length)
                i = end + 1
                continue
            }
        }
        // General Unicode prefix currency (\p{Sc}: $, €, £, ¥, ₹, ...) or signed European numbers
        // (+15%, -3.14, -$5) inside RTL prose — isolate strictly LTR so currency/sign stays on LEFT!
        if (isolateRtlTokens) {
            val ch = src[i]
            val prevIsBoundary = i == 0 || !src[i - 1].isLetterOrDigit()
            val isCurrencyStart = Character.getType(ch) == Character.CURRENCY_SYMBOL.toInt()
            val isSignStart = prevIsBoundary && (ch == '+' || ch == '-' || ch == '−' || ch == '±')
            if (isCurrencyStart || isSignStart) {
                val curMatch = PREFIX_CURRENCY_NUM_RE.matchAt(src, i)
                if (curMatch != null) {
                    append(UNICODE_LRI)
                    append(curMatch.value)
                    append(UNICODE_PDI)
                    i = curMatch.range.last + 1
                    continue
                }
                if (isSignStart) {
                    val signMatch = SIGNED_NUM_RE.matchAt(src, i)
                    if (signMatch != null) {
                        append(UNICODE_LRI)
                        append(signMatch.value)
                        append(UNICODE_PDI)
                        i = signMatch.range.last + 1
                        continue
                    }
                }
            }
        }
        // Bare arithmetic equation (e.g. "17 × 23 = 391") inside RTL prose — isolate strictly LTR
        // while respecting letter boundaries so identifiers like "Qwen4-35B" stay intact!
        if (src[i].isDigit() && (i == 0 || !src[i - 1].isLetter())) {
            val mathMatch = INLINE_MATH_EXPR_RE.matchAt(src, i)
            if (mathMatch != null) {
                val endPos = mathMatch.range.last + 1
                if (endPos >= n || !src[endPos].isLetter()) {
                    append(UNICODE_LRI)
                    append(mathMatch.value)
                    append(UNICODE_PDI)
                    i = endPos
                    continue
                }
            }
        }
        append(src[i])
        i++
    }
}

private fun isolateBareMathEquationsLtr(text: String, isolateRtlTokens: Boolean = false): String {
    val sb = StringBuilder(text.length + 16)
    var i = 0
    val n = text.length
    while (i < n) {
        if (isolateRtlTokens) {
            val ch = text[i]
            val prevIsBoundary = i == 0 || !text[i - 1].isLetterOrDigit()
            val isCurrencyStart = Character.getType(ch) == Character.CURRENCY_SYMBOL.toInt()
            val isSignStart = prevIsBoundary && (ch == '+' || ch == '-' || ch == '−' || ch == '±')
            if (isCurrencyStart || isSignStart) {
                val curMatch = PREFIX_CURRENCY_NUM_RE.matchAt(text, i)
                if (curMatch != null) {
                    sb.append(UNICODE_LRI).append(curMatch.value).append(UNICODE_PDI)
                    i = curMatch.range.last + 1
                    continue
                }
                if (isSignStart) {
                    val signMatch = SIGNED_NUM_RE.matchAt(text, i)
                    if (signMatch != null) {
                        sb.append(UNICODE_LRI).append(signMatch.value).append(UNICODE_PDI)
                        i = signMatch.range.last + 1
                        continue
                    }
                }
            }
        }
        if (text[i].isDigit() && (i == 0 || !text[i - 1].isLetter())) {
            val mathMatch = INLINE_MATH_EXPR_RE.matchAt(text, i)
            if (mathMatch != null) {
                val endPos = mathMatch.range.last + 1
                if (endPos >= n || !text[endPos].isLetter()) {
                    sb.append(UNICODE_LRI).append(mathMatch.value).append(UNICODE_PDI)
                    i = endPos
                    continue
                }
            }
        }
        sb.append(text[i])
        i++
    }
    return sb.toString()
}

/**
 * Draw-phase 500 ms slow-blink cursor dot (2 Hz toggle via `graphicsLayer`, ZERO 120 Hz
 * CircularProgressIndicator spinners competing with Hexagon LPDDR5X/CPU decode!).
 */
@Composable
fun SlowBlinkCursorDot(
    color: Color = MaterialTheme.colorScheme.primary,
    modifier: Modifier = Modifier,
) {
    var visible by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500L)
            visible = !visible
        }
    }
    Box(
        modifier = modifier
            .size(8.dp)
            .graphicsLayer { alpha = if (visible) 1f else 0.18f }
            .clip(CircleShape)
            .background(color),
    )
}

/**
 * Draw-phase 1 Hz calm streaming artifact indicator (replaces continuous 60/120 Hz indeterminate
 * `LinearProgressIndicator` so streaming artifact cards never burn main-thread choreographer frames).
 */
@Composable
private fun CalmStreamingArtifactBar(
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    modifier: Modifier = Modifier,
) {
    var pulseHigh by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            pulseHigh = !pulseHigh
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(2.5.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(trackColor),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.42f)
                .fillMaxHeight()
                .graphicsLayer { alpha = if (pulseHigh) 0.90f else 0.32f }
                .clip(RoundedCornerShape(2.dp))
                .background(color),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MarkdownMessageBody(
    text: String,
    isStreaming: Boolean,
    onCopyCode: (String) -> Unit,
    onPreviewArtifact: ((WebArtifact) -> Unit)? = null,
    onShareArtifact: ((WebArtifact) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tableSplitter = remember { IncrementalStreamingTableSplitter() }
    val split = remember(text, isStreaming) {
        tableSplitter.splitForStreaming(text, isStreaming)
    }
    val incrementalParser = remember { IncrementalMarkdownParser() }
    val committed = split.committedMarkdown

    // [P0-3] Gate completed-message LRU cache lookup & async produceState strictly on !isStreaming:
    // keeps completedLookupKey == "" across every 41.6 Hz streaming frame so live streaming incurs
    // 0 synchronized LRU hash lookups and 0 wasted Main-thread coroutine spawns/cancellations!
    val completedLookupKey = if (isStreaming) "" else committed
    val cachedNow = remember(completedLookupKey) {
        if (completedLookupKey.isEmpty()) null else MarkdownParser.getCachedOrNull(completedLookupKey)
    }
    val deferParse = !isStreaming &&
        completedLookupKey.length >= MarkdownBlockWindowing.LARGE_MESSAGE_ASYNC_PARSE_CHARS &&
        cachedNow == null
    // Key produced blocks to the exact completed string so slot reuse / edit / post-stream
    // Quran canonicalization NEVER renders stale parsed blocks from an earlier message (#204).
    val asyncParsedPair by produceState<Pair<String, List<MdBlock>>?>(
        initialValue = cachedNow?.let { completedLookupKey to it },
        key1 = completedLookupKey,
        key2 = isStreaming,
    ) {
        if (!isStreaming && completedLookupKey.isNotEmpty()) {
            val hit = MarkdownParser.getCachedOrNull(completedLookupKey)
            if (hit != null) {
                value = completedLookupKey to hit
            } else if (value?.first != completedLookupKey) {
                value = null
                val parsed = withContext(Dispatchers.Default) {
                    MarkdownParser.parseCached(completedLookupKey)
                }
                value = completedLookupKey to parsed
            }
        }
    }

    if (isStreaming) {
        val streamingSplit = remember(committed) {
            incrementalParser.parseIncrementalSplit(committed)
        }
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (streamingSplit.stableBlocks.items.isNotEmpty()) {
                // O(1) Compose skip: stableBlocks keeps exact === identity until a new block commits!
                StableMarkdownBlocksSection(
                    stableBlocks = streamingSplit.stableBlocks,
                    onCopyCode = onCopyCode,
                    onPreviewArtifact = onPreviewArtifact,
                    onShareArtifact = onShareArtifact,
                )
            }
            if (streamingSplit.tailBlocks.items.isNotEmpty()) {
                MarkdownBlocksSliceBody(
                    blocks = streamingSplit.tailBlocks.items,
                    blockIndexOffset = streamingSplit.stableBlocks.items.size,
                    totalBlockCount = streamingSplit.totalCount,
                    isStreaming = true,
                    trailingTableLine = split.trailingTableLine,
                    showStreamingCursor = false,
                    onCopyCode = onCopyCode,
                    onPreviewArtifact = onPreviewArtifact,
                    onShareArtifact = onShareArtifact,
                )
            }
            SlowBlinkCursorDot(modifier = Modifier.padding(top = 2.dp))
        }
        return
    }

    val matchedAsyncBlocks = asyncParsedPair?.takeIf { it.first == completedLookupKey }?.second
    val blocks: List<MdBlock>? = remember(completedLookupKey, cachedNow, matchedAsyncBlocks, deferParse) {
        incrementalParser.reset()
        cachedNow ?: matchedAsyncBlocks ?: if (!deferParse) MarkdownParser.parseCached(completedLookupKey) else null
    }
    if (blocks == null) {
        // 1-frame lightweight preview while Dispatchers.Default parses a huge uncached message ([P1-1])
        val previewSnippet = remember(completedLookupKey) { completedLookupKey.take(600) }
        val previewDir = remember(previewSnippet) {
            if (isRtlContent(previewSnippet)) LayoutDirection.Rtl else LayoutDirection.Ltr
        }
        CompositionLocalProvider(LocalLayoutDirection provides previewDir) {
            Text(
                text = previewSnippet,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                modifier = modifier.fillMaxWidth(),
            )
        }
        return
    }
    val blockArtifacts = remember(blocks) {
        ArtifactExtractor.mapBlocksToArtifacts(blocks)
    }
    // Frame-paced progressive reveal for huge unflattened completed messages so Frame 1 never
    // measures dozens of Markdown blocks synchronously on the Main thread ([P1-1]).
    var revealedBlocks by remember(completedLookupKey) {
        mutableIntStateOf(
            if (blocks.size <= MarkdownBlockWindowing.INITIAL_SYNC_BLOCKS_CAP) {
                blocks.size
            } else {
                MarkdownBlockWindowing.INITIAL_SYNC_BLOCKS_CAP
            },
        )
    }
    LaunchedEffect(completedLookupKey, blocks.size) {
        if (revealedBlocks < blocks.size) {
            var cur = revealedBlocks
            while (cur < blocks.size) {
                withFrameNanos { }
                cur = (cur + MarkdownBlockWindowing.INCREMENTAL_BLOCKS_PER_FRAME).coerceAtMost(blocks.size)
                revealedBlocks = cur
            }
        }
    }
    val visibleCount = MarkdownBlockWindowing.computeVisibleBlockCount(
        totalBlocks = blocks.size,
        revealedBlocks = revealedBlocks,
        isStreaming = false,
    )
    val visibleSlice = if (visibleCount >= blocks.size) blocks else blocks.subList(0, visibleCount)

    MarkdownBlocksSliceBody(
        blocks = visibleSlice,
        blockIndexOffset = 0,
        totalBlockCount = blocks.size,
        blockArtifacts = blockArtifacts,
        isStreaming = false,
        trailingTableLine = "",
        onCopyCode = onCopyCode,
        onPreviewArtifact = onPreviewArtifact,
        onShareArtifact = onShareArtifact,
        modifier = modifier,
    )
}

/**
 * Skippable `@Immutable`-backed container for frozen committed Markdown blocks above the active
 * streaming tail (`[P0-3]`): Compose skips the entire completed prefix in O(1) while the tail grows.
 */
@Composable
private fun StableMarkdownBlocksSection(
    stableBlocks: StableMdBlockList,
    onCopyCode: (String) -> Unit,
    onPreviewArtifact: ((WebArtifact) -> Unit)?,
    onShareArtifact: ((WebArtifact) -> Unit)?,
) {
    MarkdownBlocksSliceBody(
        blocks = stableBlocks.items,
        blockIndexOffset = 0,
        totalBlockCount = stableBlocks.items.size,
        isStreaming = false,
        trailingTableLine = "",
        showStreamingCursor = false,
        onCopyCode = onCopyCode,
        onPreviewArtifact = onPreviewArtifact,
        onShareArtifact = onShareArtifact,
    )
}

/**
 * Renders a pre-parsed slice of [MdBlock]s (`[P1-1]`), shared by both [MarkdownMessageBody] and
 * `ChatScreen`'s flattened `LazyColumn` block-slice items so `128K` multi-block turns only compose
 * the blocks visible inside the viewport!
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MarkdownBlocksSliceBody(
    blocks: List<MdBlock>,
    blockIndexOffset: Int = 0,
    totalBlockCount: Int = blocks.size,
    blockArtifacts: Map<Int, WebArtifact> = emptyMap(),
    isStreaming: Boolean = false,
    trailingTableLine: String = "",
    showStreamingCursor: Boolean = isStreaming,
    onCopyCode: (String) -> Unit,
    onPreviewArtifact: ((WebArtifact) -> Unit)? = null,
    onShareArtifact: ((WebArtifact) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalHarmonyDarkTheme.current
    val inlineBg = MaterialTheme.colorScheme.surfaceVariant
    val inlineFg = MaterialTheme.colorScheme.primary
    val codeBg = if (isDark) Color(0xFF060608) else Color(0xFFF1F5F9)
    val codeFg = if (isDark) Color(0xFFE2E8F0) else Color(0xFF0F172A)
    val codeLangFg = if (isDark) Color(0xFF94A3B8) else Color(0xFF475569)
    val tableBg = if (isDark) Color(0xFF08080A) else Color(0xFFF8FAFC)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        blocks.forEachIndexed { localIdx, block ->
            val idx = blockIndexOffset + localIdx
            val isTail = isStreaming && idx == totalBlockCount - 1
            key(idx) {
                when (block) {
                    is MdBlock.Heading -> {
                        MdHeadingBlock(
                            block = block,
                            inlineBg = inlineBg,
                            inlineFg = inlineFg,
                            isTail = isTail,
                        )
                    }

                    is MdBlock.CodeBlock -> {
                        MdCodeBlock(
                            block = block,
                            idx = idx,
                            isTail = isTail,
                            isDark = isDark,
                            codeBg = codeBg,
                            codeFg = codeFg,
                            codeLangFg = codeLangFg,
                            precomputedArtifact = blockArtifacts[idx],
                            onCopyCode = onCopyCode,
                            onPreviewArtifact = onPreviewArtifact,
                            onShareArtifact = onShareArtifact,
                        )
                    }
                    is MdBlock.BulletList -> {
                        MdBulletListBlock(
                            block = block,
                            inlineBg = inlineBg,
                            inlineFg = inlineFg,
                            isTail = isTail,
                        )
                    }

                    is MdBlock.NumberedList -> {
                        MdNumberedListBlock(
                            block = block,
                            inlineBg = inlineBg,
                            inlineFg = inlineFg,
                            isTail = isTail,
                        )
                    }

                    is MdBlock.Table -> {
                        val stableTableData = remember(block) {
                            ImmutableMarkdownTableData.from(block.headers, block.rows)
                        }
                        ZeroTwitchMarkdownTable(
                            tableData = stableTableData,
                            tableBg = tableBg,
                            inlineCodeBg = inlineBg,
                            inlineCodeFg = inlineFg,
                            trailingLine = if (isTail) trailingTableLine else "",
                        )
                    }

                    is MdBlock.Quote -> {
                        MdQuoteBlock(
                            block = block,
                            inlineBg = inlineBg,
                            inlineFg = inlineFg,
                            isTail = isTail,
                        )
                    }

                    is MdBlock.Paragraph -> {
                        MdParagraphBlock(
                            block = block,
                            inlineBg = inlineBg,
                            inlineFg = inlineFg,
                            isTail = isTail,
                        )
                    }

                    is MdBlock.PoetryBlock -> {
                        MdArabicPoetryBlock(
                            block = block,
                            isTail = isTail,
                            isDark = isDark,
                            onCopyPoem = onCopyCode,
                        )
                    }
                }
            }
        }
        if (showStreamingCursor) {
            SlowBlinkCursorDot(modifier = Modifier.padding(top = 2.dp))
        }
    }
}

/**
 * Skippable `@Composable` code / artifact / unified-diff block (`[P0-3]`): extracted out of
 * [MarkdownBlocksSliceBody]'s loop so completed code blocks skip recomposition cleanly under
 * Compose Strong Skipping during 41.6 Hz streaming.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MdCodeBlock(
    block: MdBlock.CodeBlock,
    idx: Int,
    isTail: Boolean,
    isDark: Boolean,
    codeBg: Color,
    codeFg: Color,
    codeLangFg: Color,
    precomputedArtifact: WebArtifact?,
    onCopyCode: (String) -> Unit,
    onPreviewArtifact: ((WebArtifact) -> Unit)?,
    onShareArtifact: ((WebArtifact) -> Unit)?,
) {
    val strings = LocalAppStrings.current
    val isPreviewableBlock = onPreviewArtifact != null && ArtifactExtractor.isPreviewableLanguage(block.lang)
    val streamingArtifact = isPreviewableBlock && isTail && !block.closed
    val resolvedArtifact = if (isPreviewableBlock && !streamingArtifact) {
        precomputedArtifact ?: remember(block.lang, block.code) {
            ArtifactExtractor.fromSingleCodeBlock(block.lang, block.code)
        }
    } else {
        null
    }

    if (streamingArtifact) {
        val (normLang, fileHint) = ArtifactExtractor.parseFenceHeader(block.lang)
        val buildingLabel = fileHint.ifBlank { normLang.uppercase().ifBlank { "HTML" } }
        val lineCount = block.code.count { it == '\n' } + 1
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = CircleShape,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Default.Description,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "${strings.artifactBuildingPrefix} $buildingLabel…",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        Text(
                            text = strings.linesCountLabel(lineCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                CalmStreamingArtifactBar()
            }
        }
    } else if (resolvedArtifact != null && onPreviewArtifact != null) {
        // Claude Artifacts / Gemini Canvas collapsed tappable card (zero raw HTML wall!)
        var showInlineCode by remember(idx, block.code.hashCode()) { mutableStateOf(false) }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.42f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(onClickLabel = strings.openPreviewLabel) { onPreviewArtifact(resolvedArtifact) },
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 11.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primary,
                            shape = CircleShape,
                            modifier = Modifier.size(34.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (resolvedArtifact.supportsRichPreview) {
                                        Icons.Default.PlayArrow
                                    } else {
                                        Icons.Default.Description
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = strings.localizedArtifactTitle(resolvedArtifact.title, resolvedArtifact.kind),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                    shape = RoundedCornerShape(6.dp),
                                ) {
                                    Text(
                                        text = resolvedArtifact.formatBadge,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            Text(
                                text = "${resolvedArtifact.resolvedFileName} · ${strings.artifactTapToPreview}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primary,
                            shape = RoundedCornerShape(10.dp),
                            onClick = { onPreviewArtifact(resolvedArtifact) },
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = strings.previewPillLabel,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        if (onShareArtifact != null) {
                            Surface(
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                onClick = { onShareArtifact(resolvedArtifact) },
                                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Share,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        text = strings.artifactShareLabel,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                        Surface(
                            color = if (showInlineCode) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(
                                1.dp,
                                if (showInlineCode) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outline
                                },
                            ),
                            onClick = { showInlineCode = !showInlineCode },
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    Icons.Default.Code,
                                    contentDescription = null,
                                    tint = if (showInlineCode) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = strings.codeTabLabel,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (showInlineCode) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
            if (showInlineCode) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Surface(
                        color = codeBg,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp)),
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = resolvedArtifact.resolvedFileName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = codeLangFg,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { onCopyCode(block.code) }) {
                                    Icon(
                                        Icons.Default.ContentCopy,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(strings.copyLabel, fontSize = 11.sp)
                                }
                            }
                            val inlineScroll = rememberScrollState()
                            val displayCode = remember(block.code) { isolateArabicCommentsInCode(block.code) }
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(inlineScroll),
                                ) {
                                    Text(
                                        text = displayCode,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        style = TextStyle(textDirection = TextDirection.Ltr),
                                        softWrap = false,
                                        color = codeFg,
                                    )
                                }
                                if (inlineScroll.canScrollForward) {
                                    Box(
                                        modifier = Modifier
                                            .matchParentSize()
                                            .drawBehind {
                                                val fadeW = 24.dp.toPx().coerceAtMost(size.width)
                                                val startX = size.width - fadeW
                                                drawRect(
                                                    brush = Brush.horizontalGradient(
                                                        colors = listOf(Color.Transparent, codeBg),
                                                        startX = startX,
                                                        endX = size.width,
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
            }
        }
    } else {
        // Standard non-artifact code blocks ALWAYS render strictly LTR even inside Arabic RTL layout
        var wrapCode by remember(idx, block.code.hashCode()) { mutableStateOf(false) }
        val codeScroll = rememberScrollState()
        val isUnifiedDiff = remember(block.lang, block.code) {
            DiffBlockClassifier.isDiffBlock(block.lang, block.code)
        }
        val diffStats = remember(isUnifiedDiff, block.code) {
            if (isUnifiedDiff) DiffBlockClassifier.computeDiffStats(block.code) else null
        }
        val displayCode = remember(block.code) { isolateArabicCommentsInCode(block.code) }
        val diffLines = remember(isUnifiedDiff, displayCode) {
            if (isUnifiedDiff) displayCode.lines() else emptyList()
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Surface(
                color = codeBg,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp)),
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = block.lang.ifBlank { if (isUnifiedDiff) "diff" else "code" },
                            style = MaterialTheme.typography.labelSmall,
                            color = codeLangFg,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (diffStats != null && (diffStats.first > 0 || diffStats.second > 0)) {
                            val addColors = DiffBlockClassifier.colorsFor(DiffLineKind.ADDED, isDark)
                            val remColors = DiffBlockClassifier.colorsFor(DiffLineKind.REMOVED, isDark)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    color = addColors.background,
                                    shape = RoundedCornerShape(6.dp),
                                ) {
                                    Text(
                                        text = "+${diffStats.first}",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = addColors.foreground,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                    )
                                }
                                Surface(
                                    color = remColors.background,
                                    shape = RoundedCornerShape(6.dp),
                                ) {
                                    Text(
                                        text = "−${diffStats.second}",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = remColors.foreground,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        TextButton(onClick = { wrapCode = !wrapCode }) {
                            Text(
                                text = if (wrapCode) {
                                    if (strings.isArabic) "تمرير" else "Scroll"
                                } else {
                                    if (strings.isArabic) "التفاف" else "Wrap"
                                },
                                fontSize = 11.sp,
                            )
                        }
                        TextButton(onClick = { onCopyCode(block.code) }) {
                            Icon(
                                Icons.Default.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(strings.copyLabel, fontSize = 11.sp)
                        }
                    }
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (wrapCode) Modifier else Modifier.horizontalScroll(codeScroll),
                                ),
                        ) {
                            if (isUnifiedDiff && diffLines.isNotEmpty()) {
                                Column(
                                    modifier = if (wrapCode) {
                                        Modifier.fillMaxWidth()
                                    } else {
                                        Modifier.width(IntrinsicSize.Max)
                                    },
                                ) {
                                    diffLines.forEach { rawLine ->
                                        val kind = DiffBlockClassifier.classifyLine(rawLine)
                                        val tint = DiffBlockClassifier.colorsFor(kind, isDark)
                                        Text(
                                            text = rawLine.ifEmpty { " " },
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            lineHeight = 18.sp,
                                            fontWeight = if (kind == DiffLineKind.HUNK_HEADER) FontWeight.SemiBold else FontWeight.Normal,
                                            style = TextStyle(textDirection = TextDirection.Ltr),
                                            softWrap = wrapCode,
                                            color = tint.foreground,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(tint.background)
                                                .padding(horizontal = 4.dp, vertical = 0.5.dp),
                                        )
                                    }
                                }
                            } else {
                                Text(
                                    text = displayCode,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    style = TextStyle(textDirection = TextDirection.Ltr),
                                    softWrap = wrapCode,
                                    color = codeFg,
                                )
                            }
                        }
                        if (!wrapCode && codeScroll.canScrollForward) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .drawBehind {
                                        val fadeW = 28.dp.toPx().coerceAtMost(size.width)
                                        val startX = size.width - fadeW
                                        drawRect(
                                            brush = Brush.horizontalGradient(
                                                colors = listOf(Color.Transparent, codeBg),
                                                startX = startX,
                                                endX = size.width,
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
    }
}

@Composable
private fun MdHeadingBlock(
    block: MdBlock.Heading,
    inlineBg: Color,
    inlineFg: Color,
    isTail: Boolean,
) {
    val style = when (block.level) {
        1 -> MaterialTheme.typography.titleMedium
        2 -> MaterialTheme.typography.titleSmall
        else -> MaterialTheme.typography.labelLarge
    }
    val tashkeelState = LocalTashkeelRenderState.current
    val resolvedStyle = remember(style, block.text, tashkeelState) {
        TashkeelKitabEngine.resolveTextStyle(
            baseStyle = style.copy(textDirection = TextDirection.Content),
            text = block.text,
            state = tashkeelState,
        )
    }
    val blockDir = remember(block.text) {
        if (isRtlContent(block.text)) LayoutDirection.Rtl else LayoutDirection.Ltr
    }
    val annotated = remember(block.text, inlineBg, inlineFg, isTail) {
        buildInlineMarkdown(block.text, inlineBg, inlineFg, isTail)
    }
    CompositionLocalProvider(LocalLayoutDirection provides blockDir) {
        Text(
            text = annotated,
            style = resolvedStyle,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { heading() },
        )
    }
}

@Composable
private fun MdBulletListBlock(
    block: MdBlock.BulletList,
    inlineBg: Color,
    inlineFg: Color,
    isTail: Boolean,
) {
    val tashkeelState = LocalTashkeelRenderState.current
    val baseBodyStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        block.items.forEachIndexed { itemIdx, item ->
            val itemTail = isTail && itemIdx == block.items.lastIndex
            val itemDir = remember(item) {
                if (isRtlContent(item)) LayoutDirection.Rtl else LayoutDirection.Ltr
            }
            val annotated = remember(item, inlineBg, inlineFg, itemTail) {
                buildInlineMarkdown(item, inlineBg, inlineFg, itemTail)
            }
            val itemStyle = remember(baseBodyStyle, item, tashkeelState) {
                TashkeelKitabEngine.resolveTextStyle(baseBodyStyle, item, tashkeelState)
            }
            CompositionLocalProvider(LocalLayoutDirection provides itemDir) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "•",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(
                        text = annotated,
                        style = itemStyle,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MdNumberedListBlock(
    block: MdBlock.NumberedList,
    inlineBg: Color,
    inlineFg: Color,
    isTail: Boolean,
) {
    val tashkeelState = LocalTashkeelRenderState.current
    val baseBodyStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        block.items.forEachIndexed { itemIdx, (num, item) ->
            val itemTail = isTail && itemIdx == block.items.lastIndex
            val itemDir = remember(item) {
                if (isRtlContent(item)) LayoutDirection.Rtl else LayoutDirection.Ltr
            }
            val annotated = remember(item, inlineBg, inlineFg, itemTail) {
                buildInlineMarkdown(item, inlineBg, inlineFg, itemTail)
            }
            val itemStyle = remember(baseBodyStyle, item, tashkeelState) {
                TashkeelKitabEngine.resolveTextStyle(baseBodyStyle, item, tashkeelState)
            }
            CompositionLocalProvider(LocalLayoutDirection provides itemDir) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = num,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(
                        text = annotated,
                        style = itemStyle,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MdQuoteBlock(
    block: MdBlock.Quote,
    inlineBg: Color,
    inlineFg: Color,
    isTail: Boolean,
) {
    val tashkeelState = LocalTashkeelRenderState.current
    val baseQuoteStyle = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content)
    val quoteStyle = remember(baseQuoteStyle, block.text, tashkeelState) {
        TashkeelKitabEngine.resolveTextStyle(baseQuoteStyle, block.text, tashkeelState)
    }
    val quoteDir = remember(block.text) {
        if (isRtlContent(block.text)) LayoutDirection.Rtl else LayoutDirection.Ltr
    }
    val annotated = remember(block.text, inlineBg, inlineFg, isTail) {
        buildInlineMarkdown(block.text, inlineBg, inlineFg, isTail)
    }
    CompositionLocalProvider(LocalLayoutDirection provides quoteDir) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .heightIn(min = 20.dp)
                    .background(MaterialTheme.colorScheme.primary),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = annotated,
                style = quoteStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun MdParagraphBlock(
    block: MdBlock.Paragraph,
    inlineBg: Color,
    inlineFg: Color,
    isTail: Boolean,
) {
    if (block.isHorizontalRule) {
        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        )
    } else if (block.isDisplayMath) {
        val formattedFormula = remember(block.text) {
            LatexMathFormatter.formatToUnicode(block.text)
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = "$UNICODE_LRI$formattedFormula$UNICODE_PDI",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = FontFamily.Serif,
                            fontWeight = FontWeight.Medium,
                            textDirection = TextDirection.Ltr,
                            textAlign = TextAlign.Center,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    } else {
        val tashkeelState = LocalTashkeelRenderState.current
        val baseParaStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content)
        val paraStyle = remember(baseParaStyle, block.text, tashkeelState) {
            TashkeelKitabEngine.resolveTextStyle(baseParaStyle, block.text, tashkeelState)
        }
        val paraDir = remember(block.text) {
            if (isRtlContent(block.text)) LayoutDirection.Rtl else LayoutDirection.Ltr
        }
        val annotated = remember(block.text, inlineBg, inlineFg, isTail) {
            buildInlineMarkdown(block.text, inlineBg, inlineFg, isTail)
        }
        CompositionLocalProvider(LocalLayoutDirection provides paraDir) {
            Text(
                text = annotated,
                style = paraStyle,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private const val MAX_POETRY_UI_ANALYSIS_COUPLETS: Int = 128

private val PoetryLineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
)

/**
 * Responsive Classical Arabic Poetry (`صدر وعجز`) renderer backed by [ArabicProsodyEngine]:
 * - Always lays out RTL (`صدر` right, `عجز` left) using [FasilaSansArabic], `1.75.em` lineHeight,
 *   and `letterSpacing = TextUnit.Unspecified` so connected Arabic glyphs & stacked Tashkeel never clip.
 * - Side-by-side RTL two-column `صدر` | `❖` | `عجز` on wide viewports (`>= 460.dp`, `fontScale <= 1.3f`)
 *   and graceful stepped right/left couplets on narrow phones and `200%` font scale.
 * - Renders AMOLED-Dark & Light M3 emerald meter pills + crimson wavy underline & `مكسور` pill
 *   strictly when diacritized (`tashkeelRatio >= 0.25f`), with full TalkBack semantics and clean copy-paste.
 */
@Composable
private fun MdArabicPoetryBlock(
    block: MdBlock.PoetryBlock,
    isTail: Boolean,
    isDark: Boolean,
    onCopyPoem: (String) -> Unit,
) {
    if (block.couplets.isEmpty()) return
    val strings = LocalAppStrings.current
    val fontScale = LocalDensity.current.fontScale

    // Avoid flashing transient broken-meter diagnostics on an actively streaming incomplete final bayt,
    // and strictly bound Main-Thread prosody analysis to 128 couplets.
    val analyzableCouplets = remember(block.couplets, isTail) {
        if (isTail) {
            if (block.couplets.size > 1) {
                block.couplets.dropLast(1).take(MAX_POETRY_UI_ANALYSIS_COUPLETS)
            } else {
                emptyList()
            }
        } else {
            block.couplets.take(MAX_POETRY_UI_ANALYSIS_COUPLETS)
        }
    }
    val analysis = remember(analyzableCouplets) {
        if (analyzableCouplets.isEmpty()) null else ArabicProsodyEngine.analyzePoem(analyzableCouplets)
    }

    val dominantMeter = analysis?.dominantMeter
    val brokenCount = analysis?.brokenCount ?: 0
    val cardBg = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val cardBorder = when {
        brokenCount > 0 -> MaterialTheme.colorScheme.error.copy(alpha = if (isDark) 0.45f else 0.35f)
        dominantMeter != null -> MaterialTheme.colorScheme.secondary.copy(alpha = if (isDark) 0.38f else 0.32f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    val verseStyle = MaterialTheme.typography.bodyLarge.copy(
        fontFamily = FasilaSansArabic,
        lineHeight = 1.75.em,
        letterSpacing = TextUnit.Unspecified,
        textDirection = TextDirection.Rtl,
        lineHeightStyle = PoetryLineHeightStyle,
    )
    val errorWaveColor = MaterialTheme.colorScheme.error.copy(alpha = 0.88f)
    val headerA11y = strings.poetryHeaderContentDescription(
        arabicMeterName = dominantMeter?.arabicName,
        englishMeterName = dominantMeter?.englishName,
        brokenCount = brokenCount,
        totalCount = block.couplets.size,
    )

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Surface(
            color = cardBg,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, cardBorder),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Header: M3 emerald meter pill + optional crimson مكسور pill + clean 48dp Copy action
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .semantics(mergeDescendants = true) {
                                contentDescription = headerA11y
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (dominantMeter != null) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    text = strings.poetryMeterPillLabel(
                                        arabicMeterName = dominantMeter.arabicName,
                                        englishMeterName = dominantMeter.englishName,
                                    ),
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = FasilaSansArabic,
                                        letterSpacing = TextUnit.Unspecified,
                                    ),
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                )
                            }
                        } else if (brokenCount == 0) {
                            Text(
                                text = strings.poetryCardDefaultTitle,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = FasilaSansArabic,
                                    letterSpacing = TextUnit.Unspecified,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (brokenCount > 0) {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    text = strings.poetryBrokenPillLabel,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = FasilaSansArabic,
                                        letterSpacing = TextUnit.Unspecified,
                                    ),
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = { onCopyPoem(block.rawText) },
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = strings.poetryCopyPoemDesc,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))

                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val useTwoColumn = maxWidth >= 460.dp && fontScale <= 1.3f
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(if (useTwoColumn) 8.dp else 10.dp),
                    ) {
                        block.couplets.forEachIndexed { idx, couplet ->
                            val baytResult: BaytProsodyResult? = analysis?.couplets?.getOrNull(idx)
                            val isBroken = baytResult?.verdict == ProsodyVerdict.BROKEN
                            val sadrBroken = isBroken && (
                                baytResult.brokenSide == BrokenSide.SADR ||
                                    baytResult.brokenSide == BrokenSide.BOTH ||
                                    baytResult.brokenSide == BrokenSide.MISMATCH
                                )
                            val ajuzBroken = isBroken && (
                                baytResult.brokenSide == BrokenSide.AJUZ ||
                                    baytResult.brokenSide == BrokenSide.BOTH ||
                                    baytResult.brokenSide == BrokenSide.MISMATCH
                                )
                            val coupletDesc = strings.poetryCoupletContentDescription(
                                baytIndex = idx + 1,
                                sadr = couplet.sadr,
                                ajuz = couplet.ajuz,
                                brokenSideWire = if (isBroken) baytResult.brokenSide?.wireValue else null,
                            )

                            if (useTwoColumn && couplet.ajuz.isNotBlank()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .semantics(mergeDescendants = true) {
                                            contentDescription = coupletDesc
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    PoetryHemistichText(
                                        text = couplet.sadr,
                                        style = verseStyle,
                                        textAlign = TextAlign.Center,
                                        isBroken = sadrBroken,
                                        waveColor = errorWaveColor,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "❖",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f),
                                    )
                                    PoetryHemistichText(
                                        text = couplet.ajuz,
                                        style = verseStyle,
                                        textAlign = TextAlign.Center,
                                        isBroken = ajuzBroken,
                                        waveColor = errorWaveColor,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            } else {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .semantics(mergeDescendants = true) {
                                            contentDescription = coupletDesc
                                        },
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    PoetryHemistichText(
                                        text = couplet.sadr,
                                        style = verseStyle,
                                        textAlign = TextAlign.Start,
                                        isBroken = sadrBroken,
                                        waveColor = errorWaveColor,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = if (couplet.ajuz.isNotBlank()) 18.dp else 0.dp),
                                    )
                                    if (couplet.ajuz.isNotBlank()) {
                                        PoetryHemistichText(
                                            text = couplet.ajuz,
                                            style = verseStyle,
                                            textAlign = TextAlign.End,
                                            isBroken = ajuzBroken,
                                            waveColor = errorWaveColor,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 18.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal data class PoetryLineMetrics(
    val left: Float,
    val right: Float,
    val bottom: Float,
)

internal data class PoetryWaveSegment(
    val startX: Float,
    val endX: Float,
    val baselineY: Float,
)

/**
 * Computes wavy broken-meter underline segments strictly spanning each line's actual rendered
 * glyph bounds (`[left, right]`) — NEVER trailing empty whitespace — with clean vertical
 * clearance below lower Arabic kasra/tanween diacritics and descenders (`[P1-5]`).
 */
internal fun computePoetryWaveSegments(
    lines: List<PoetryLineMetrics>,
    bottomClearancePx: Float,
    ampPx: Float,
    strokeWidthPx: Float,
    maxHeightPx: Float,
): List<PoetryWaveSegment> {
    if (lines.isEmpty()) return emptyList()
    val halfStroke = strokeWidthPx * 0.5f
    val maxY = (maxHeightPx - ampPx - halfStroke).coerceAtLeast(ampPx + halfStroke)
    val result = ArrayList<PoetryWaveSegment>(lines.size)
    lines.forEachIndexed { idx, line ->
        val startX = minOf(line.left, line.right).coerceAtLeast(0f)
        val endX = maxOf(line.left, line.right)
        if (endX - startX > 1f) {
            val isLastLine = idx == lines.lastIndex
            val rawY = if (isLastLine) {
                line.bottom + bottomClearancePx + ampPx
            } else {
                // Keep wrapped upper-line waves cleanly below diacritics without touching the next line
                line.bottom - ampPx - halfStroke
            }
            result += PoetryWaveSegment(
                startX = startX,
                endX = endX,
                baselineY = rawY.coerceIn(ampPx + halfStroke, maxY),
            )
        }
    }
    return result
}

@Composable
private fun PoetryHemistichText(
    text: String,
    style: TextStyle,
    textAlign: TextAlign,
    isBroken: Boolean,
    waveColor: Color,
    modifier: Modifier = Modifier,
) {
    var textLayout by remember(text, style, textAlign) { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        text = text,
        style = style,
        textAlign = textAlign,
        color = MaterialTheme.colorScheme.onSurface,
        onTextLayout = { textLayout = it },
        modifier = modifier.then(
            if (isBroken) {
                Modifier
                    .drawBehind {
                        val layout = textLayout ?: return@drawBehind
                        val amp = 1.5.dp.toPx()
                        val wavelength = 7.dp.toPx().coerceAtLeast(4f)
                        val strokeW = 1.4.dp.toPx()
                        val clearance = 2.5.dp.toPx()
                        val lineMetrics = List(layout.lineCount) { i ->
                            PoetryLineMetrics(
                                left = layout.getLineLeft(i).coerceIn(0f, size.width),
                                right = layout.getLineRight(i).coerceIn(0f, size.width),
                                bottom = layout.getLineBottom(i),
                            )
                        }
                        val segments = computePoetryWaveSegments(
                            lines = lineMetrics,
                            bottomClearancePx = clearance,
                            ampPx = amp,
                            strokeWidthPx = strokeW,
                            maxHeightPx = size.height,
                        )
                        val step = 2f
                        for (seg in segments) {
                            val path = Path()
                            var x = seg.startX
                            var first = true
                            while (x <= seg.endX) {
                                val y = seg.baselineY + amp * sin((2.0 * PI * (x - seg.startX)) / wavelength).toFloat()
                                if (first) {
                                    path.moveTo(x, y)
                                    first = false
                                } else {
                                    path.lineTo(x, y)
                                }
                                x += step
                            }
                            if (x - step < seg.endX) {
                                val yEnd = seg.baselineY + amp * sin((2.0 * PI * (seg.endX - seg.startX)) / wavelength).toFloat()
                                path.lineTo(seg.endX, yEnd)
                            }
                            drawPath(
                                path = path,
                                color = waveColor,
                                style = Stroke(width = strokeW, cap = StrokeCap.Round),
                            )
                        }
                    }
                    .padding(bottom = 8.dp)
            } else {
                Modifier
            },
        ),
    )
}
