// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * Two-Zone `Q4PC` L0 Prefix-Cache & 30-Layer GDN Safe Memory Prompt Composer:
 *
 * - **Zone A — Frozen Session Core (`<= 180` tokens):**
 *   Includes active pinned items + top standing `RULE`/`CORRECTION`/`PREFERENCE` items
 *   sorted strictly deterministically by `(pinned DESC, created_at ASC, id ASC)` — NEVER
 *   by mutable `last_used_at` or `use_count`! Snapshotted ONCE into `conversations.memory_snapshot`
 *   at chat creation/compaction so `Q4PC` L0 prefix hit rate stays 100% across turns.
 *
 * - **Zone B — Session-Deduplicated Per-Turn Recall (`<= 200` tokens, max `4` items):**
 *   Retrieved per turn via FTS5+BM25 excluding items already present in Zone A or injected
 *   on earlier turns of this chat. Stored silently in `messages.recalled_context` (hidden
 *   from UI bubbles & Markdown exports, sent verbatim on the wire and in `POST /api/prewarm`
 *   so Turn `t+1` keeps 100% byte-identical KV + 30L GDN prefix reuse).
 */
object MemoryPromptComposer {

    const val MAX_ZONE_A_TOKENS = 180
    const val MAX_ZONE_A_ITEMS = 15
    const val MAX_ZONE_B_TOKENS = 200
    const val MAX_ZONE_B_ITEMS = 4
    const val ZONE_A_MIN_CONFIDENCE = 0.70

    data class ZoneASnapshot(
        val text: String,
        val includedIds: Set<String>,
        val estimatedTokens: Int,
    )

    data class ZoneBRecall(
        val blockText: String,
        val includedIds: List<String>,
        val estimatedTokens: Int,
    )

    /**
     * Builds the deterministic frozen Zone A session snapshot (`<= 180` tokens).
     * Sorting strictly by `(pinned DESC, createdAtMs ASC, id ASC)` guarantees identical
     * byte-for-byte prefixes across turns and chats (zero Q4PC L0 cache churn).
     */
    fun buildSessionCoreSnapshot(
        activeMemories: List<MemoryItem>,
        maxTokens: Int = MAX_ZONE_A_TOKENS,
        maxItems: Int = MAX_ZONE_A_ITEMS,
    ): ZoneASnapshot {
        val eligible = activeMemories
            .filter { m ->
                m.active && (
                    m.pinned || (
                        m.confidence >= ZONE_A_MIN_CONFIDENCE &&
                            (m.category == MemoryCategory.RULE ||
                                m.category == MemoryCategory.CORRECTION ||
                                m.category == MemoryCategory.PREFERENCE)
                        )
                    )
            }
            .sortedWith(
                compareByDescending<MemoryItem> { it.pinned }
                    .thenBy { it.createdAtMs }
                    .thenBy { it.id },
            )

        if (eligible.isEmpty()) {
            return ZoneASnapshot(text = "", includedIds = emptySet(), estimatedTokens = 0)
        }

        val header = "Standing user rules & preferences:"
        val lines = mutableListOf(header)
        val includedIds = LinkedHashSet<String>()
        var usedTokens = ContextMeter.estimateTokens(header) + 2

        for (item in eligible) {
            if (includedIds.size >= maxItems) break
            val line = formatZoneALine(item)
            val lineTok = ContextMeter.estimateTokens(line) + 1
            if (includedIds.isNotEmpty() && usedTokens + lineTok > maxTokens) break
            if (includedIds.isEmpty() && usedTokens + lineTok > maxTokens) {
                val truncated = line.take((maxTokens - usedTokens).coerceAtLeast(16) * 3)
                lines += truncated
                includedIds += item.id
                usedTokens += ContextMeter.estimateTokens(truncated) + 1
                break
            }
            lines += line
            includedIds += item.id
            usedTokens += lineTok
        }

        if (includedIds.isEmpty()) {
            return ZoneASnapshot(text = "", includedIds = emptySet(), estimatedTokens = 0)
        }
        val joined = lines.joinToString("\n")
        return ZoneASnapshot(
            text = joined,
            includedIds = includedIds,
            estimatedTokens = ContextMeter.estimateTokens(joined),
        )
    }

    /**
     * Extracts normalized memory bullet contents already injected in Zone A (`memorySnapshot`)
     * and earlier turns' Zone B (`recalledContexts`) so no memory is ever duplicated in one chat.
     */
    fun collectAlreadyInjectedNormalizedBullets(
        memorySnapshot: String,
        priorRecalledContexts: List<String>,
    ): Set<String> {
        val seen = HashSet<String>()
        fun absorb(block: String) {
            if (block.isBlank()) return
            for (rawLine in block.lines()) {
                val trimmed = rawLine.trim()
                if (!trimmed.startsWith("- ")) continue
                val body = trimmed
                    .removePrefix("- ")
                    .replace(Regex("^\\[[A-Za-z]+\\]\\s*"), "")
                    .trim()
                val norm = ArabicTextNormalizer.normalize(body)
                if (norm.isNotEmpty()) seen += norm
            }
        }
        absorb(memorySnapshot)
        val memTagRe = Regex("(?s)<memory_context>([\\s\\S]*?)</memory_context>")
        for (rc in priorRecalledContexts) {
            val matches = memTagRe.findAll(rc).toList()
            if (matches.isNotEmpty()) {
                for (m in matches) absorb(m.groupValues[1])
            } else if (!rc.contains("<attached_file") && !rc.contains("<document_chunks")) {
                absorb(rc)
            }
        }
        return seen
    }

    /**
     * Builds the compact `<memory_context>...</memory_context>` Zone B prefix (`<= 200` tokens,
     * max `4` items) injected silently on the wire for the current turn only.
     */
    fun buildTurnRecalledContext(
        candidates: List<ScoredMemory>,
        maxTokens: Int = MAX_ZONE_B_TOKENS,
        maxItems: Int = MAX_ZONE_B_ITEMS,
    ): ZoneBRecall {
        if (candidates.isEmpty() || maxItems <= 0) {
            return ZoneBRecall(blockText = "", includedIds = emptyList(), estimatedTokens = 0)
        }

        val openTag = "<memory_context>\nRelevant remembered context:"
        val closeTag = "</memory_context>"
        var usedTokens = ContextMeter.estimateTokens(openTag) + ContextMeter.estimateTokens(closeTag) + 4
        val lines = mutableListOf(openTag)
        val includedIds = ArrayList<String>(maxItems)

        for (cand in candidates) {
            if (includedIds.size >= maxItems) break
            val line = "- ${cand.item.content.trim()}"
            val tok = ContextMeter.estimateTokens(line) + 1
            if (usedTokens + tok > maxTokens) {
                if (includedIds.isEmpty()) {
                    val budgetChars = ((maxTokens - usedTokens).coerceAtLeast(16)) * 3
                    lines += "- ${cand.item.content.trim().take(budgetChars)}"
                    includedIds += cand.item.id
                    usedTokens += ContextMeter.estimateTokens(lines.last()) + 1
                }
                break
            }
            lines += line
            includedIds += cand.item.id
            usedTokens += tok
        }

        if (includedIds.isEmpty()) {
            return ZoneBRecall(blockText = "", includedIds = emptyList(), estimatedTokens = 0)
        }
        lines += closeTag
        val block = lines.joinToString("\n")
        return ZoneBRecall(
            blockText = block,
            includedIds = includedIds,
            estimatedTokens = ContextMeter.estimateTokens(block),
        )
    }

    private fun formatZoneALine(item: MemoryItem): String {
        val tag = when (item.category) {
            MemoryCategory.RULE -> "Rule"
            MemoryCategory.CORRECTION -> "Correction"
            MemoryCategory.PREFERENCE -> "Preference"
            MemoryCategory.FACT -> "Fact"
        }
        return "- [$tag] ${item.content.trim()}"
    }
}
