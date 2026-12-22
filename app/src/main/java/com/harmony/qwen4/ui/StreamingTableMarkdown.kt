// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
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
                tailTrim.contains('|') ||
                tailTrim.isNotEmpty()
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
     * Returns `true` if the final non-empty block of [committedText] is an open GFM table
     * (header + separator row already committed, optionally followed by pipe rows, with no
     * intervening blank line or non-pipe paragraph line).
     */
    fun isTailInsideGfmTable(committedText: String): Boolean {
        if (committedText.isBlank()) return false
        val lines = committedText.lines()
        var idx = lines.lastIndex
        // Ignore a single trailing empty element produced by trailing '\n'
        if (idx >= 0 && lines[idx].isEmpty()) {
            idx--
        }
        // A blank line closes the table cleanly
        if (idx < 0 || lines[idx].trim().isEmpty()) return false

        // Walk backward over contiguous pipe rows until we find the GFM separator + header
        var foundSep = false
        while (idx >= 0) {
            val trimmed = lines[idx].trim()
            if (trimmed.isEmpty()) break
            if (TABLE_SEP_RE.matches(trimmed)) {
                foundSep = idx > 0 && lines[idx - 1].trim().contains('|')
                break
            }
            if (!trimmed.contains('|')) return false
            idx--
        }
        return foundSep
    }

    private fun containsCommittedTable(text: String): Boolean {
        val lines = text.lines()
        for (i in 0 until lines.size - 1) {
            if (lines[i].trim().contains('|') && TABLE_SEP_RE.matches(lines[i + 1].trim())) {
                return true
            }
        }
        return false
    }
}

/**
 * Stable, zero-twitch GFM table renderer using keyed rows, consistent column width (`120.dp`),
 * and optional isolated streaming tail row so streaming pipe tables never bounce scroll height.
 */
@Composable
fun ZeroTwitchMarkdownTable(
    headers: List<String>,
    rows: List<List<String>>,
    tableBg: Color,
    trailingLine: String = "",
    modifier: Modifier = Modifier,
) {
    val colCount = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
    Surface(
        color = tableBg,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp)),
    ) {
        Column(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.heightIn(min = 24.dp),
            ) {
                for (c in 0 until colCount) {
                    val cellText = headers.getOrElse(c) { "" }
                    Text(
                        text = cellText,
                        style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Content),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.width(120.dp),
                    )
                }
            }
            Spacer(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outline),
            )
            rows.forEachIndexed { rowIdx, row ->
                key(rowIdx) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.heightIn(min = 22.dp),
                    ) {
                        for (c in 0 until colCount) {
                            val cell = row.getOrElse(c) { "" }
                            Text(
                                text = cell,
                                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                                modifier = Modifier.width(120.dp),
                            )
                        }
                    }
                }
            }
            if (trailingLine.isNotBlank()) {
                Text(
                    text = trailingLine.trim(),
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .heightIn(min = 22.dp)
                        .padding(top = 2.dp),
                )
            }
        }
    }
}
