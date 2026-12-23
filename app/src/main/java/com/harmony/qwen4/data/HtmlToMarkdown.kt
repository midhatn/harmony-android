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

    private val STRIP_BLOCKS_RE = Regex(
        "(?is)<!--[\\s\\S]*?-->|" +
            "<script\\b[^>]*>[\\s\\S]*?</script>|" +
            "<style\\b[^>]*>[\\s\\S]*?</style>|" +
            "<noscript\\b[^>]*>[\\s\\S]*?</noscript>|" +
            "<svg\\b[^>]*>[\\s\\S]*?</svg>|" +
            "<nav\\b[^>]*>[\\s\\S]*?</nav>|" +
            "<header\\b[^>]*>[\\s\\S]*?</header>|" +
            "<footer\\b[^>]*>[\\s\\S]*?</footer>|" +
            "<aside\\b[^>]*>[\\s\\S]*?</aside>",
    )
    private val UNCLOSED_TRAILING_BLOCK_RE = Regex(
        "(?is)(?:<!--|<script\\b[^>]*>|<style\\b[^>]*>|<noscript\\b[^>]*>|<svg\\b[^>]*>)[\\s\\S]*$",
    )
    private val TRAILING_TRUNCATED_TAG_RE = Regex("(?s)<[^<>\\n]*$")
    private val TITLE_RE = Regex("(?is)<title\\b[^>]*>([\\s\\S]*?)</title>")
    private val PRE_RE = Regex("(?is)<pre\\b[^>]*>([\\s\\S]*?)</pre>")
    private val CODE_CLASS_LANG_RE = Regex("(?i)class\\s*=\\s*[\"'][^\"']*(?:language-|lang-)([a-z0-9_+#.-]+)[^\"']*[\"']")
    private val INNERMOST_TABLE_RE = Regex("(?is)<table\\b[^>]*>((?:(?!<table\\b)[\\s\\S])*?)</table>")
    private val TR_RE = Regex("(?is)<tr\\b[^>]*>([\\s\\S]*?)</tr>")
    private val CELL_RE = Regex("(?is)<(t[hd])\\b[^>]*>([\\s\\S]*?)</t[hd]>")
    private val HEADING_RE = Regex("(?is)<h([1-6])\\b[^>]*>([\\s\\S]*?)</h\\1>")
    private val BLOCKQUOTE_RE = Regex("(?is)<blockquote\\b[^>]*>([\\s\\S]*?)</blockquote>")
    private val INNERMOST_LIST_RE = Regex("(?is)<(ol|ul)\\b[^>]*>((?:(?!<(?:ol|ul)\\b)[\\s\\S])*?)</\\1>")
    private val LI_RE = Regex("(?is)<li\\b[^>]*>([\\s\\S]*?)</li>")
    private val LINK_RE = Regex("(?is)<a\\b[^>]*href\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))[^>]*>([\\s\\S]*?)</a>")
    private val INLINE_CODE_RE = Regex("(?is)<code\\b[^>]*>([\\s\\S]*?)</code>")
    private val STRONG_RE = Regex("(?is)<(?:strong|b)\\b[^>]*>([\\s\\S]*?)</(?:strong|b)>")
    private val EM_RE = Regex("(?is)<(?:em|i)\\b[^>]*>([\\s\\S]*?)</(?:em|i)>")
    private val BR_RE = Regex("(?i)<br\\s*/?>")
    private val HR_RE = Regex("(?i)<hr\\s*/?>")
    private val BLOCK_BREAK_RE = Regex("(?i)</?(?:p|div|section|article|main|figure|figcaption|dl|dt|dd)\\b[^>]*>")
    private val ANY_TAG_RE = Regex("(?s)<[^>]+>")
    private val MULTI_SPACE_RE = Regex("[ \\t\\x0B\\f]+")
    private val MULTI_NL_RE = Regex("\\n{3,}")

    fun convert(html: String, maxChars: Int = DEFAULT_MAX_CHARS): String {
        if (html.isBlank()) return ""
        val safeMaxChars = maxChars.coerceAtLeast(1)
        val maxRawLen = (safeMaxChars.toLong() * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val bounded = if (html.length > maxRawLen) html.substring(0, maxRawLen) else html

        // Strip scripts/styles/svgs/comments (including unclosed trailing blocks on truncation) BEFORE reading <title> (#120)
        var work = STRIP_BLOCKS_RE.replace(bounded, "\n")
        work = UNCLOSED_TRAILING_BLOCK_RE.replace(work, "\n")
        work = TRAILING_TRUNCATED_TAG_RE.replace(work, "")

        val pageTitle = TITLE_RE.find(work)?.groupValues?.get(1)
            ?.let { collapseInline(decodeEntities(ANY_TAG_RE.replace(BR_RE.replace(it, " "), ""))) }
            ?.takeIf { it.isNotBlank() }
        work = TITLE_RE.replace(work, "\n")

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
        work = PRE_RE.replace(work) { m ->
            val inner = m.groupValues[1]
            val lang = CODE_CLASS_LANG_RE.find(inner)?.groupValues?.get(1).orEmpty()
            val codeText = decodeEntities(ANY_TAG_RE.replace(inner, ""))
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .trim('\n')
            if (codeText.isBlank()) "" else stashBlock("```$lang\n$codeText\n```")
        }

        // 1b. Protect inline <code> spans BEFORE ANY_TAG_RE and final entity decoding
        work = INLINE_CODE_RE.replace(work) { m ->
            val code = collapseInline(decodeEntities(ANY_TAG_RE.replace(m.groupValues[1], "")))
            if (code.isBlank()) "" else stashInline("`$code`")
        }

        // 2. Convert HTML tables innermost-first so nested tables never truncate outer tables (#120)
        var tableIter = 0
        while (tableIter < 32 && INNERMOST_TABLE_RE.containsMatchIn(work)) {
            tableIter++
            work = INNERMOST_TABLE_RE.replace(work) { m ->
                val tableMd = convertTable(m.groupValues[1])
                if (tableMd.isBlank()) "\n" else stashBlock(tableMd)
            }
        }

        // 3. Headings h1..h6 (do NOT decode entities yet — wait until after ANY_TAG_RE!)
        var hasH1 = false
        work = HEADING_RE.replace(work) { m ->
            val level = m.groupValues[1].toIntOrNull()?.coerceIn(1, 6) ?: 2
            if (level == 1) hasH1 = true
            val headingText = collapseInline(stripTagsOnly(m.groupValues[2]))
            if (headingText.isBlank()) "\n" else "\n\n${"#".repeat(level)} $headingText\n\n"
        }

        // 4. Ordered & unordered lists innermost-first to preserve nested list indentation (#120)
        var listIter = 0
        while (listIter < 32 && INNERMOST_LIST_RE.containsMatchIn(work)) {
            listIter++
            work = INNERMOST_LIST_RE.replace(work) { m ->
                val isOrdered = m.groupValues[1].equals("ol", ignoreCase = true)
                var idx = 1
                val items = LI_RE.findAll(m.groupValues[2]).mapNotNull { li ->
                    val rawInner = convertInlinePreservingEntities(li.groupValues[1])
                    val nestedLines = rawInner
                        .replace("\r\n", "\n")
                        .replace('\r', '\n')
                        .lines()
                        .map { it.trimEnd() }
                        .filter { it.isNotBlank() }
                    if (nestedLines.isEmpty()) return@mapNotNull null
                    val head = collapseInline(stripTagsOnly(nestedLines.first()))
                    val prefix = if (isOrdered) "${idx++}. " else "- "
                    val tailLines = nestedLines.drop(1).map { line -> "  $line" }
                    if (head.isBlank() && tailLines.isEmpty()) {
                        null
                    } else if (tailLines.isEmpty()) {
                        "$prefix$head"
                    } else {
                        "$prefix$head\n${tailLines.joinToString("\n")}"
                    }
                }.toList()
                if (items.isEmpty()) "\n" else "\n${items.joinToString("\n")}\n"
            }
        }
        // Orphan <li> tags outside <ul>/<ol>
        work = LI_RE.replace(work) { m ->
            val text = collapseInline(stripTagsOnly(convertInlinePreservingEntities(m.groupValues[1])))
            if (text.isBlank()) "\n" else "\n- $text\n"
        }

        // 5. Blockquotes (preserve entities until single decode after ANY_TAG_RE)
        work = BLOCKQUOTE_RE.replace(work) { m ->
            val inner = convertInlinePreservingEntities(m.groupValues[1])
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
        var s = LINK_RE.replace(fragment) { m ->
            val href = (m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }).trim()
            val label = collapseInline(stripTagsOnly(m.groupValues[4]))
            val safeHref = sanitizeHref(href)
            when {
                label.isBlank() -> ""
                safeHref != null && safeHref != label -> "[$label]($safeHref)"
                else -> label
            }
        }
        s = STRONG_RE.replace(s) { m ->
            val inner = collapseInline(stripTagsOnly(m.groupValues[1]))
            if (inner.isBlank()) "" else "**$inner**"
        }
        s = EM_RE.replace(s) { m ->
            val inner = collapseInline(stripTagsOnly(m.groupValues[1]))
            if (inner.isBlank()) "" else "*$inner*"
        }
        return s
    }

    private fun convertTable(tableHtml: String): String {
        val rows = ArrayList<List<String>>()
        for (trMatch in TR_RE.findAll(tableHtml)) {
            val cells = CELL_RE.findAll(trMatch.groupValues[1]).map { cm ->
                collapseInline(decodeEntities(stripTagsOnly(cm.groupValues[2]))).replace("|", "\\|")
            }.toList()
            if (cells.isNotEmpty() && cells.any { it.isNotBlank() }) {
                rows += cells
            }
            if (rows.size >= 500) break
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
