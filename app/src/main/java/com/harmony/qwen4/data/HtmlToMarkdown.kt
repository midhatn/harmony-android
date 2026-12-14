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
    private val TITLE_RE = Regex("(?is)<title\\b[^>]*>([\\s\\S]*?)</title>")
    private val PRE_RE = Regex("(?is)<pre\\b[^>]*>([\\s\\S]*?)</pre>")
    private val CODE_CLASS_LANG_RE = Regex("(?i)class\\s*=\\s*[\"'][^\"']*(?:language-|lang-)([a-z0-9_+#.-]+)[^\"']*[\"']")
    private val TABLE_RE = Regex("(?is)<table\\b[^>]*>([\\s\\S]*?)</table>")
    private val TR_RE = Regex("(?is)<tr\\b[^>]*>([\\s\\S]*?)</tr>")
    private val CELL_RE = Regex("(?is)<(t[hd])\\b[^>]*>([\\s\\S]*?)</t[hd]>")
    private val HEADING_RE = Regex("(?is)<h([1-6])\\b[^>]*>([\\s\\S]*?)</h\\1>")
    private val BLOCKQUOTE_RE = Regex("(?is)<blockquote\\b[^>]*>([\\s\\S]*?)</blockquote>")
    private val OL_RE = Regex("(?is)<ol\\b[^>]*>([\\s\\S]*?)</ol>")
    private val UL_RE = Regex("(?is)<ul\\b[^>]*>([\\s\\S]*?)</ul>")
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
        val bounded = if (html.length > maxChars * 2) html.substring(0, maxChars * 2) else html

        val pageTitle = TITLE_RE.find(bounded)?.groupValues?.get(1)
            ?.let { collapseInline(stripTagsAndDecode(it)) }
            ?.takeIf { it.isNotBlank() }

        var work = STRIP_BLOCKS_RE.replace(bounded, "\n")

        // 1. Protect <pre> blocks using unique placeholders so whitespace & code stay verbatim
        val placeholders = LinkedHashMap<String, String>()
        var placeholderSeq = 0
        fun stash(block: String): String {
            val token = "\u0007HARMONY_MD_BLK_${placeholderSeq++}\u0007"
            placeholders[token] = block
            return "\n\n$token\n\n"
        }

        work = PRE_RE.replace(work) { m ->
            val inner = m.groupValues[1]
            val lang = CODE_CLASS_LANG_RE.find(inner)?.groupValues?.get(1).orEmpty()
            val codeText = decodeEntities(ANY_TAG_RE.replace(inner, ""))
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .trim('\n')
            if (codeText.isBlank()) "" else stash("```$lang\n$codeText\n```")
        }

        // 2. Convert HTML tables to GFM Markdown tables and stash them cleanly
        work = TABLE_RE.replace(work) { m ->
            val tableMd = convertTable(m.groupValues[1])
            if (tableMd.isBlank()) "\n" else stash(tableMd)
        }

        // 3. Headings h1..h6
        var hasH1 = false
        work = HEADING_RE.replace(work) { m ->
            val level = m.groupValues[1].toIntOrNull()?.coerceIn(1, 6) ?: 2
            if (level == 1) hasH1 = true
            val headingText = collapseInline(stripTagsAndDecode(m.groupValues[2]))
            if (headingText.isBlank()) "\n" else "\n\n${"#".repeat(level)} $headingText\n\n"
        }

        // 4. Ordered & unordered lists
        work = OL_RE.replace(work) { m ->
            var idx = 1
            val items = LI_RE.findAll(m.groupValues[1]).mapNotNull { li ->
                val text = collapseInline(convertInline(li.groupValues[1]))
                if (text.isBlank()) null else "${idx++}. $text"
            }.toList()
            if (items.isEmpty()) "\n" else "\n\n${items.joinToString("\n")}\n\n"
        }
        work = UL_RE.replace(work) { m ->
            val items = LI_RE.findAll(m.groupValues[1]).mapNotNull { li ->
                val text = collapseInline(convertInline(li.groupValues[1]))
                if (text.isBlank()) null else "- $text"
            }.toList()
            if (items.isEmpty()) "\n" else "\n\n${items.joinToString("\n")}\n\n"
        }
        // Orphan <li> tags outside <ul>/<ol>
        work = LI_RE.replace(work) { m ->
            val text = collapseInline(convertInline(m.groupValues[1]))
            if (text.isBlank()) "\n" else "\n- $text\n"
        }

        // 5. Blockquotes
        work = BLOCKQUOTE_RE.replace(work) { m ->
            val inner = convertInline(m.groupValues[1])
            val clean = decodeEntities(ANY_TAG_RE.replace(BR_RE.replace(inner, "\n"), ""))
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (clean.isEmpty()) "\n" else "\n\n${clean.joinToString("\n") { "> $it" }}\n\n"
        }

        // 6. Inline formatting & safe links
        work = convertInline(work)
        work = HR_RE.replace(work, "\n\n---\n\n")
        work = BR_RE.replace(work, "\n")
        work = BLOCK_BREAK_RE.replace(work, "\n\n")
        work = ANY_TAG_RE.replace(work, "")
        work = decodeEntities(work)

        // Normalize whitespace line-by-line (while placeholders still protect pre/tables)
        val normalized = work
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .map { line ->
                if (line.contains("\u0007HARMONY_MD_BLK_")) {
                    line.trim()
                } else {
                    MULTI_SPACE_RE.replace(line, " ").trim()
                }
            }
            .joinToString("\n")

        var restored = MULTI_NL_RE.replace(normalized, "\n\n").trim()
        for ((token, block) in placeholders) {
            restored = restored.replace(token, block)
        }
        restored = MULTI_NL_RE.replace(restored, "\n\n").trim()

        if (!hasH1 && !pageTitle.isNullOrBlank()) {
            restored = if (restored.isBlank()) "# $pageTitle" else "# $pageTitle\n\n$restored"
        }

        return if (restored.length > maxChars) restored.substring(0, maxChars).trimEnd() else restored
    }

    private fun convertInline(fragment: String): String {
        var s = INLINE_CODE_RE.replace(fragment) { m ->
            val code = collapseInline(decodeEntities(ANY_TAG_RE.replace(m.groupValues[1], "")))
            if (code.isBlank()) "" else "`$code`"
        }
        s = LINK_RE.replace(s) { m ->
            val href = (m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }).trim()
            val label = collapseInline(stripTagsAndDecode(m.groupValues[4]))
            val safeHref = sanitizeHref(href)
            when {
                label.isBlank() -> ""
                safeHref != null && safeHref != label -> "[$label]($safeHref)"
                else -> label
            }
        }
        s = STRONG_RE.replace(s) { m ->
            val inner = collapseInline(stripTagsAndDecode(m.groupValues[1]))
            if (inner.isBlank()) "" else "**$inner**"
        }
        s = EM_RE.replace(s) { m ->
            val inner = collapseInline(stripTagsAndDecode(m.groupValues[1]))
            if (inner.isBlank()) "" else "*$inner*"
        }
        return s
    }

    private fun convertTable(tableHtml: String): String {
        val rows = ArrayList<List<String>>()
        for (trMatch in TR_RE.findAll(tableHtml)) {
            val cells = CELL_RE.findAll(trMatch.groupValues[1]).map { cm ->
                collapseInline(stripTagsAndDecode(cm.groupValues[2])).replace("|", "\\|")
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
        val lower = trimmed.lowercase()
        return if (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:")) {
            trimmed
        } else {
            null
        }
    }

    private fun stripTagsAndDecode(raw: String): String =
        decodeEntities(ANY_TAG_RE.replace(BR_RE.replace(raw, " "), ""))

    private fun collapseInline(raw: String): String =
        MULTI_SPACE_RE.replace(raw.replace('\r', ' ').replace('\n', ' '), " ").trim()

    fun decodeEntities(raw: String): String {
        if (raw.isEmpty() || !raw.contains('&')) return raw
        val extra = raw
            .replace("&ldquo;", "\"")
            .replace("&rdquo;", "\"")
            .replace("&lsquo;", "'")
            .replace("&rsquo;", "'")
            .replace("&copy;", "©")
            .replace("&reg;", "®")
            .replace("&trade;", "™")
            .replace("&rarr;", "→")
            .replace("&larr;", "←")
        return WebResearchEngine.decodeHtmlEntities(extra)
    }
}
