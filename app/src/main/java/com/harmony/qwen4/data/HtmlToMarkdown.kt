// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * Pure-Kotlin offline HTML / HTM / XHTML -> Markdown converter (zero external deps, zero WebView):
 * - Strips `<script>`, `<style>`, `<noscript>`, `<svg>`, `<nav>`, `<header>`, `<footer>`, `<aside>`,
 *   and HTML comments.
 * - Preserves headings (`h1`..`h6`), tables (GFM Markdown tables), ordered & unordered lists,
 *   fenced `<pre><code>` blocks, blockquotes, safe `http(s)/mailto` links, and Arabic RTL prose.
 * - Reuses [WebResearchEngine.decodeHtmlEntities] for HTML entity decoding.
 */
object HtmlToMarkdown {

    const val DEFAULT_MAX_CHARS = 512_000

    private val UNCLOSED_TRAILING_BLOCK_RE = Regex(
        "(?is)(?:<!--|<script\\b[^>]*>|<style\\b[^>]*>|<noscript\\b[^>]*>|<svg\\b[^>]*>)[\\s\\S]*$",
    )
    private val TRAILING_TRUNCATED_TAG_RE = Regex("(?s)<[^<>\\n]*$")
    private val CODE_CLASS_LANG_RE = Regex("(?i)class\\s*=\\s*[\"'][^\"']*(?:language-|lang-)([a-z0-9_+#.-]+)[^\"']*[\"']")
    private val HREF_ATTR_RE = Regex("(?is)\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))")
    private val INNERMOST_TABLE_RE = Regex("(?is)<table\\b[^>]*>((?:(?!<table\\b)[\\s\\S])*?)</table>")
    private val INNERMOST_LIST_RE = Regex("(?is)<(ol|ul)\\b[^>]*>((?:(?!<(?:ol|ul)\\b)[\\s\\S])*?)</\\1>")
    // Matches <br>, <br/>, <br />, <br  / >, and attributed <br clear="all" /> (olmocr#488)
    private val BR_RE = Regex("(?i)<br\\b[^>]*>")
    private val HR_RE = Regex("(?i)<hr\\b[^>]*>")
    private val BLOCK_BREAK_RE = Regex("(?i)</?(?:p|div|section|article|main|figure|figcaption|dl|dt|dd)\\b[^>]*>")
    private val ANY_TAG_RE = Regex("(?s)<[^>]+>")
    private val MULTI_SPACE_RE = Regex("[ \\t\\x0B\\f]+")
    private val MULTI_NL_RE = Regex("\\n{3,}")

    private val STRIP_BLOCK_TAGS = listOf("script", "style", "noscript", "svg", "nav", "header", "footer", "aside")

    /**
     * ASCII-only lowercasing preserving strict 1:1 UTF-16 code-unit length and index parity
     * with [src] (immune to Unicode length-expanding letters such as Turkish `İ` `U+0130`).
     */
    private fun lowercaseAsciiSameLength(src: String): String {
        val n = src.length
        var needsCopy = false
        for (i in 0 until n) {
            if (src[i] in 'A'..'Z') {
                needsCopy = true
                break
            }
        }
        if (!needsCopy) return src
        val chars = CharArray(n)
        for (i in 0 until n) {
            val c = src[i]
            chars[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
        }
        return String(chars)
    }

    /**
     * Linear O(N) tag-pair scanner/replacer: avoids quadratic `[\\s\\S]*?</tag>` regex backtracking
     * when inputs contain tens of thousands of unclosed opening tags (`<b id=k>` with no `</b>`).
     * Immediately breaks as soon as no closing tag remains in the suffix.
     */
    private fun replaceTagPairsLinear(
        input: String,
        tagNames: Set<String>,
        closeTagNames: Set<String> = tagNames,
        requireMatchingTagName: Boolean = false,
        transform: (tagName: String, openAttrs: String, inner: String) -> String,
    ): String {
        if (input.isEmpty() || !input.contains('<')) return input
        val lower = lowercaseAsciiSameLength(input)
        // Fast O(N) check: ensure at least one closing tag exists before allocating output buffer
        var maxClosePos = -1
        for (cTag in closeTagNames) {
            val idx = lower.lastIndexOf("</$cTag")
            if (idx > maxClosePos) maxClosePos = idx
        }
        if (maxClosePos < 0) return input

        val sb = StringBuilder(input.length)
        val len = input.length
        val exhaustedCloseTags = if (requireMatchingTagName) HashSet<String>() else null
        var pos = 0
        while (pos < len) {
            if (pos > maxClosePos) {
                sb.append(input, pos, len)
                break
            }
            val lt = lower.indexOf('<', pos)
            if (lt < 0 || lt > maxClosePos) {
                sb.append(input, pos, len)
                break
            }
            val matchedTag = matchOpenTagAt(lower, lt, tagNames)
            if (matchedTag == null) {
                sb.append(input, pos, lt + 1)
                pos = lt + 1
                continue
            }
            val openEnd = input.indexOf('>', lt + 1 + matchedTag.length)
            if (openEnd < 0 || openEnd > maxClosePos) {
                sb.append(input, pos, len)
                break
            }
            if (exhaustedCloseTags != null && matchedTag in exhaustedCloseTags) {
                sb.append(input, pos, openEnd + 1)
                pos = openEnd + 1
                continue
            }
            val openAttrs = input.substring(lt + 1 + matchedTag.length, openEnd)
            val expectedCloses = if (requireMatchingTagName) setOf(matchedTag) else closeTagNames
            val closeSpan = findNextCloseTag(lower, openEnd + 1, expectedCloses)
            if (closeSpan == null) {
                if (exhaustedCloseTags != null) {
                    // Remember that no </matchedTag> exists anywhere in the suffix so subsequent
                    // repeated unclosed <matchedTag> tags skip in O(1) instead of rescanning to EOF.
                    exhaustedCloseTags += matchedTag
                    if (exhaustedCloseTags.size >= tagNames.size) {
                        sb.append(input, pos, len)
                        break
                    }
                    sb.append(input, pos, openEnd + 1)
                    pos = openEnd + 1
                    continue
                } else {
                    // No closing tag remains anywhere in the suffix — stop immediately in O(1)!
                    sb.append(input, pos, len)
                    break
                }
            }
            sb.append(input, pos, lt)
            val inner = input.substring(openEnd + 1, closeSpan.first)
            sb.append(transform(matchedTag, openAttrs, inner))
            pos = closeSpan.second
        }
        return sb.toString()
    }

    private fun matchOpenTagAt(lower: String, lt: Int, tagNames: Set<String>): String? {
        val len = lower.length
        val start = lt + 1
        if (start >= len) return null
        val c0 = lower[start]
        if (c0 !in 'a'..'z') return null
        var end = start + 1
        while (end < len && (lower[end] in 'a'..'z' || lower[end] in '0'..'9')) end++
        val name = lower.substring(start, end)
        if (name !in tagNames) return null
        if (end >= len) return null
        val after = lower[end]
        return if (after == '>' || after == '/' || after.isWhitespace()) name else null
    }

    private fun findNextCloseTag(lower: String, fromIndex: Int, closeTagNames: Set<String>): Pair<Int, Int>? {
        val len = lower.length
        var search = fromIndex
        while (search < len) {
            val idx = lower.indexOf("</", search)
            if (idx < 0) return null
            val nameStart = idx + 2
            var nameEnd = nameStart
            while (nameEnd < len && (lower[nameEnd] in 'a'..'z' || lower[nameEnd] in '0'..'9')) nameEnd++
            if (nameEnd > nameStart) {
                val name = lower.substring(nameStart, nameEnd)
                if (name in closeTagNames) {
                    var gt = nameEnd
                    while (gt < len && lower[gt].isWhitespace()) gt++
                    if (gt < len && lower[gt] == '>') {
                        return idx to (gt + 1)
                    }
                }
            }
            search = idx + 2
        }
        return null
    }

    private fun stripCommentsLinear(input: String): String {
        if (!input.contains("<!--")) return input
        val sb = StringBuilder(input.length)
        var pos = 0
        val len = input.length
        while (pos < len) {
            val start = input.indexOf("<!--", pos)
            if (start < 0) {
                sb.append(input, pos, len)
                break
            }
            val end = input.indexOf("-->", start + 4)
            if (end < 0) {
                sb.append(input, pos, len)
                break
            }
            sb.append(input, pos, start)
            sb.append('\n')
            pos = end + 3
        }
        return sb.toString()
    }

    private fun stripBlocksLinear(input: String): String {
        var work = stripCommentsLinear(input)
        for (tag in STRIP_BLOCK_TAGS) {
            work = replaceTagPairsLinear(work, setOf(tag)) { _, _, _ -> "\n" }
        }
        return work
    }

    private fun replaceBoundedInnermost(
        input: String,
        closeSuffixes: List<String>,
        pattern: Regex,
        maxIters: Int,
        transform: (MatchResult) -> CharSequence,
    ): String {
        var work = input
        var iter = 0
        while (iter < maxIters) {
            val lower = lowercaseAsciiSameLength(work)
            var lastCloseStart = -1
            for (c in closeSuffixes) {
                val idx = lower.lastIndexOf(c)
                if (idx > lastCloseStart) lastCloseStart = idx
            }
            if (lastCloseStart < 0) break
            val closeEnd = work.indexOf('>', lastCloseStart)
            if (closeEnd < 0) break
            val head = work.substring(0, closeEnd + 1)
            if (!pattern.containsMatchIn(head)) break
            iter++
            val replacedHead = pattern.replace(head, transform)
            work = replacedHead + work.substring(closeEnd + 1)
        }
        return work
    }

    fun convert(html: String, maxChars: Int = DEFAULT_MAX_CHARS): String {
        if (html.isBlank()) return ""
        val safeMaxChars = maxChars.coerceAtLeast(1)
        val maxRawLen = (safeMaxChars.toLong() * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val bounded = if (html.length > maxRawLen) html.substring(0, maxRawLen) else html

        // Strip scripts/styles/svgs/comments (including unclosed trailing blocks on truncation) BEFORE reading <title> (#120)
        var work = stripBlocksLinear(bounded)
        work = UNCLOSED_TRAILING_BLOCK_RE.replace(work, "\n")
        work = TRAILING_TRUNCATED_TAG_RE.replace(work, "")

        var pageTitle: String? = null
        work = replaceTagPairsLinear(work, setOf("title")) { _, _, inner ->
            if (pageTitle == null) {
                pageTitle = collapseInline(decodeEntities(ANY_TAG_RE.replace(BR_RE.replace(inner, " "), "")))
                    .takeIf { it.isNotBlank() }
            }
            "\n"
        }

        // Stash preformatted blocks, inline code, and tables so decoded `<generics>` / comparisons
        // are NEVER stripped by ANY_TAG_RE and NEVER double-decoded (#120)!
        val placeholders = LinkedHashMap<String, String>()
        var placeholderSeq = 0
        fun stashBlock(block: String): String {
            val token = "\u0007HARMONY_MD_BLK_${placeholderSeq++}\u0007"
            placeholders[token] = block
            return "\n\n$token\n\n"
        }

        fun stashInline(inlineMd: String): String {
            val token = "\u0007HARMONY_MD_INL_${placeholderSeq++}\u0007"
            placeholders[token] = inlineMd
            return token
        }

        // 1. Protect <pre> blocks using unique placeholders so whitespace & code stay verbatim
        work = replaceTagPairsLinear(work, setOf("pre")) { _, _, inner ->
            val lang = CODE_CLASS_LANG_RE.find(inner)?.groupValues?.get(1).orEmpty()
            val codeText = decodeEntities(ANY_TAG_RE.replace(inner, ""))
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .trim('\n')
            if (codeText.isBlank()) "" else stashBlock("```$lang\n$codeText\n```")
        }

        // 1b. Protect inline <code> spans BEFORE ANY_TAG_RE and final entity decoding
        work = replaceTagPairsLinear(work, setOf("code")) { _, _, inner ->
            val code = collapseInline(decodeEntities(ANY_TAG_RE.replace(inner, "")))
            if (code.isBlank()) "" else stashInline("`$code`")
        }

        // 2. Convert HTML tables innermost-first so nested tables never truncate outer tables (#120)
        work = replaceBoundedInnermost(
            input = work,
            closeSuffixes = listOf("</table"),
            pattern = INNERMOST_TABLE_RE,
            maxIters = 32,
        ) { m ->
            val tableMd = convertTable(m.groupValues[1])
            if (tableMd.isBlank()) "\n" else stashBlock(tableMd)
        }

        // 3. Headings h1..h6 (do NOT decode entities yet — wait until after ANY_TAG_RE!)
        var hasH1 = false
        work = replaceTagPairsLinear(
            input = work,
            tagNames = setOf("h1", "h2", "h3", "h4", "h5", "h6"),
            requireMatchingTagName = true,
        ) { tag, _, inner ->
            val level = tag.substring(1).toIntOrNull()?.coerceIn(1, 6) ?: 2
            if (level == 1) hasH1 = true
            val headingText = collapseInline(stripTagsOnly(inner))
            if (headingText.isBlank()) "\n" else "\n\n${"#".repeat(level)} $headingText\n\n"
        }

        // 4. Ordered & unordered lists innermost-first to preserve nested list indentation (#120)
        work = replaceBoundedInnermost(
            input = work,
            closeSuffixes = listOf("</ol", "</ul"),
            pattern = INNERMOST_LIST_RE,
            maxIters = 32,
        ) { m ->
            val isOrdered = m.groupValues[1].equals("ol", ignoreCase = true)
            var idx = 1
            val items = ArrayList<String>()
            replaceTagPairsLinear(m.groupValues[2], setOf("li")) { _, _, liInner ->
                val rawInner = convertInlinePreservingEntities(liInner)
                val nestedLines = rawInner
                    .replace("\r\n", "\n")
                    .replace('\r', '\n')
                    .lines()
                    .map { it.trimEnd() }
                    .filter { it.isNotBlank() }
                if (nestedLines.isNotEmpty()) {
                    val head = collapseInline(stripTagsOnly(nestedLines.first()))
                    val prefix = if (isOrdered) "${idx++}. " else "- "
                    val tailLines = nestedLines.drop(1).map { line -> "  $line" }
                    if (!(head.isBlank() && tailLines.isEmpty())) {
                        items += if (tailLines.isEmpty()) {
                            "$prefix$head"
                        } else {
                            "$prefix$head\n${tailLines.joinToString("\n")}"
                        }
                    }
                }
                ""
            }
            if (items.isEmpty()) "\n" else "\n${items.joinToString("\n")}\n"
        }
        // Orphan <li> tags outside <ul>/<ol>
        work = replaceTagPairsLinear(work, setOf("li")) { _, _, inner ->
            val text = collapseInline(stripTagsOnly(convertInlinePreservingEntities(inner)))
            if (text.isBlank()) "\n" else "\n- $text\n"
        }

        // 5. Blockquotes (preserve entities until single decode after ANY_TAG_RE)
        work = replaceTagPairsLinear(work, setOf("blockquote")) { _, _, innerRaw ->
            val inner = convertInlinePreservingEntities(innerRaw)
            val clean = ANY_TAG_RE.replace(BR_RE.replace(inner, "\n"), "")
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (clean.isEmpty()) "\n" else "\n\n${clean.joinToString("\n") { "> $it" }}\n\n"
        }

        // 6. Inline formatting & safe links (entities stay encoded until AFTER ANY_TAG_RE!)
        work = convertInlinePreservingEntities(work)
        work = HR_RE.replace(work, "\n\n---\n\n")
        work = BR_RE.replace(work, "\n")
        work = BLOCK_BREAK_RE.replace(work, "\n\n")
        work = ANY_TAG_RE.replace(work, "")
        // Single-pass HTML entity decode strictly AFTER tag removal so decoded `<...>` is preserved verbatim
        work = decodeEntities(work)

        // Normalize whitespace line-by-line (while placeholders still protect pre/tables/inline code)
        val normalized = work
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .map { line ->
                if (line.contains("\u0007HARMONY_MD_BLK_")) {
                    line.trim()
                } else {
                    val indent = line.takeWhile { it == ' ' }
                    val trimmed = MULTI_SPACE_RE.replace(line.trim(), " ")
                    if (trimmed.startsWith("- ") || trimmed.matches(Regex("^\\d+\\.\\s+.*"))) {
                        "$indent$trimmed"
                    } else {
                        trimmed
                    }
                }
            }
            .joinToString("\n")

        var restored = MULTI_NL_RE.replace(normalized, "\n\n").trim()
        // Restore in reverse insertion order so nested placeholders (e.g. inline code inside tables) resolve cleanly
        for ((token, block) in placeholders.entries.toList().asReversed()) {
            restored = restored.replace(token, block)
        }
        restored = MULTI_NL_RE.replace(restored, "\n\n").trim()

        if (!hasH1 && !pageTitle.isNullOrBlank()) {
            restored = if (restored.isBlank()) "# $pageTitle" else "# $pageTitle\n\n$restored"
        }

        return if (restored.length > safeMaxChars) restored.substring(0, safeMaxChars).trimEnd() else restored
    }

    private fun convertInlinePreservingEntities(fragment: String): String {
        var s = replaceTagPairsLinear(fragment, setOf("a")) { _, openAttrs, inner ->
            val hrefMatch = HREF_ATTR_RE.find(openAttrs)
            val href = if (hrefMatch != null) {
                (hrefMatch.groupValues[1].ifEmpty { hrefMatch.groupValues[2].ifEmpty { hrefMatch.groupValues[3] } }).trim()
            } else {
                ""
            }
            val label = collapseInline(stripTagsOnly(inner))
            val safeHref = if (href.isNotEmpty()) sanitizeHref(href) else null
            when {
                label.isBlank() -> ""
                safeHref != null && safeHref != label -> "[$label]($safeHref)"
                else -> label
            }
        }
        s = replaceTagPairsLinear(s, setOf("strong", "b")) { _, _, inner ->
            val text = collapseInline(stripTagsOnly(inner))
            if (text.isBlank()) "" else "**$text**"
        }
        s = replaceTagPairsLinear(s, setOf("em", "i")) { _, _, inner ->
            val text = collapseInline(stripTagsOnly(inner))
            if (text.isBlank()) "" else "*$text*"
        }
        return s
    }

    /**
     * Escapes unescaped `|` characters for GFM table cells while preserving already-escaped `\|`
     * sequences cleanly (counting preceding backslashes so `a \| b` stays `a \| b` instead of
     * turning into unescaped `a \\| b`, while `a \\| b` becomes `a \\\| b`) (`olmocr#494`).
     */
    internal fun escapeMarkdownTablePipes(cell: String): String {
        if (!cell.contains('|')) return cell
        val sb = StringBuilder(cell.length + 4)
        var backslashes = 0
        for (i in 0 until cell.length) {
            val ch = cell[i]
            if (ch == '\\') {
                backslashes++
                sb.append(ch)
            } else if (ch == '|') {
                if (backslashes % 2 == 0) {
                    sb.append('\\')
                }
                sb.append('|')
                backslashes = 0
            } else {
                backslashes = 0
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun convertTable(tableHtml: String): String {
        val rows = ArrayList<List<String>>()
        replaceTagPairsLinear(tableHtml, setOf("tr")) { _, _, trInner ->
            if (rows.size < 500) {
                val cells = ArrayList<String>()
                replaceTagPairsLinear(trInner, setOf("th", "td")) { _, _, cellInner ->
                    cells += escapeMarkdownTablePipes(collapseInline(decodeEntities(stripTagsOnly(cellInner))))
                    ""
                }
                if (cells.isNotEmpty() && cells.any { it.isNotBlank() }) {
                    rows += cells
                }
            }
            ""
        }
        if (rows.isEmpty()) return ""
        val colCount = rows.maxOf { it.size }.coerceIn(1, 32)
        val sb = StringBuilder()
        fun padRow(r: List<String>): String = (0 until colCount).joinToString(" | ", "| ", " |") { i ->
            r.getOrElse(i) { "" }
        }
        sb.appendLine(padRow(rows[0]))
        sb.appendLine((0 until colCount).joinToString(" | ", "| ", " |") { "---" })
        for (i in 1 until rows.size) {
            sb.appendLine(padRow(rows[i]))
        }
        return sb.toString().trimEnd()
    }

    private fun sanitizeHref(raw: String): String? {
        val trimmed = decodeEntities(raw).trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(java.util.Locale.ROOT)
        return if (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:")) {
            trimmed
        } else {
            null
        }
    }

    private fun stripTagsOnly(raw: String): String =
        ANY_TAG_RE.replace(BR_RE.replace(raw, " "), "")

    private fun collapseInline(raw: String): String =
        MULTI_SPACE_RE.replace(raw.replace('\r', ' ').replace('\n', ' '), " ").trim()

    fun decodeEntities(raw: String): String = WebResearchEngine.decodeHtmlEntities(raw)
}
