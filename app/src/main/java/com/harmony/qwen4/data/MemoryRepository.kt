// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.exp
import kotlin.math.ln

enum class MemoryCategory(val wire: String) {
    RULE("RULE"),
    PREFERENCE("PREFERENCE"),
    FACT("FACT"),
    CORRECTION("CORRECTION");

    companion object {
        fun fromWire(raw: String): MemoryCategory =
            entries.firstOrNull { it.wire.equals(raw.trim(), ignoreCase = true) } ?: FACT
    }
}

@Immutable
data class MemoryItem(
    val id: String = UUID.randomUUID().toString(),
    val category: MemoryCategory,
    val content: String,
    val normalizedText: String = ArabicTextNormalizer.buildIndexDocument(content),
    val contentHash: String = ArabicTextNormalizer.contentHash(category, content),
    val confidence: Double = 0.85,
    val pinned: Boolean = false,
    val sourceChatId: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
    val lastUsedAtMs: Long = createdAtMs,
    val useCount: Int = 0,
    val active: Boolean = true,
    val supersededBy: String = "",
)

data class FtsMemoryHit(
    val item: MemoryItem,
    val bm25Raw: Double,
)

data class ScoredMemory(
    val item: MemoryItem,
    val score: Double,
    val bm25Norm: Double,
    val jaccard: Double,
)

enum class MemoryMutationKind {
    ADDED,
    UPDATED,
    DELETED,
    NOOP,
}

data class MemoryMutationResult(
    val kind: MemoryMutationKind,
    val item: MemoryItem? = null,
    val supersededItem: MemoryItem? = null,
    val summary: String = "",
)

data class MemoryUndoToken(
    val kind: MemoryMutationKind,
    val createdId: String = "",
    val previousId: String = "",
    val summary: String = "",
    val unpinId: String = "",
)

/**
 * Storage abstraction implemented by [ChatHistoryStore] (SQLite FTS5/FTS4 on Android)
 * and [InMemoryMemoryStore] (pure JVM unit tests).
 */
interface MemoryStoreBackend {
    fun upsertMemory(item: MemoryItem)
    fun getMemoryById(id: String): MemoryItem?
    fun findActiveMemoryByHash(contentHash: String): MemoryItem?
    fun listActiveMemories(limit: Int = MemoryRepository.MAX_ACTIVE_MEMORIES): List<MemoryItem>
    fun searchMemoriesFts(ftsQuery: String, rawQuery: String, limit: Int = 20): List<FtsMemoryHit>
    fun softInvalidateMemory(id: String, supersededBy: String, nowMs: Long)
    fun reactivateMemory(id: String, nowMs: Long)
    fun markMemoriesUsed(ids: List<String>, nowMs: Long)
    fun deleteMemoryPermanently(id: String)
    fun clearAllMemories()
    fun pruneActiveMemoriesToCap(maxActive: Int)
}

/**
 * Pure JVM in-memory FTS/BM25 backend used by unit tests (and defensive fallback).
 */
class InMemoryMemoryStore : MemoryStoreBackend {
    private val lock = Any()
    private val rows = LinkedHashMap<String, MemoryItem>()

    override fun upsertMemory(item: MemoryItem) {
        synchronized(lock) {
            rows[item.id] = item
        }
    }

    override fun getMemoryById(id: String): MemoryItem? = synchronized(lock) { rows[id] }

    override fun findActiveMemoryByHash(contentHash: String): MemoryItem? = synchronized(lock) {
        rows.values.firstOrNull { it.active && it.contentHash == contentHash }
    }

    override fun listActiveMemories(limit: Int): List<MemoryItem> = synchronized(lock) {
        rows.values
            .filter { it.active }
            .sortedWith(
                compareByDescending<MemoryItem> { it.pinned }
                    .thenByDescending { it.updatedAtMs }
                    .thenBy { it.id },
            )
            .take(limit)
    }

    override fun searchMemoriesFts(ftsQuery: String, rawQuery: String, limit: Int): List<FtsMemoryHit> {
        val active = synchronized(lock) { rows.values.filter { it.active } }
        if (active.isEmpty()) return emptyList()
        val qTokens = ArabicTextNormalizer.tokenize(rawQuery)
        val qGrams = ArabicTextNormalizer.charTrigrams(rawQuery, maxGrams = 16)
            .map { "${ArabicTextNormalizer.TRIGRAM_PREFIX}$it" }
        val terms = (qTokens + qGrams).distinct()
        if (terms.isEmpty()) return emptyList()

        val docSets = active.associate { it.id to it.normalizedText.split(' ').filter { t -> t.isNotEmpty() }.toSet() }
        val nDocs = active.size.toDouble()
        val avgLen = active.map { docSets[it.id]?.size ?: 1 }.average().coerceAtLeast(1.0)
        val k1 = 1.2
        val b = 0.75

        val hits = ArrayList<FtsMemoryHit>()
        for (item in active) {
            val docTerms = docSets[item.id] ?: emptySet()
            var bm25 = 0.0
            for (term in terms) {
                val tf = if (term in docTerms || docTerms.any { it.startsWith(term) }) 1.0 else 0.0
                if (tf <= 0.0) continue
                val df = docSets.values.count { set -> term in set || set.any { it.startsWith(term) } }
                val idf = ln(((nDocs - df + 0.5) / (df + 0.5)) + 1.0).coerceAtLeast(0.1)
                val dl = docTerms.size.toDouble().coerceAtLeast(1.0)
                bm25 += idf * ((tf * (k1 + 1.0)) / (tf + k1 * (1.0 - b + b * dl / avgLen)))
            }
            if (bm25 > 0.0) {
                // Mirror SQLite FTS5 bm25() sign convention (more negative = stronger match)
                hits += FtsMemoryHit(item = item, bm25Raw = -bm25)
            }
        }
        return hits.sortedBy { it.bm25Raw }.take(limit)
    }

    override fun softInvalidateMemory(id: String, supersededBy: String, nowMs: Long) {
        synchronized(lock) {
            val cur = rows[id] ?: return
            rows[id] = cur.copy(active = false, supersededBy = supersededBy, updatedAtMs = nowMs)
        }
    }

    override fun reactivateMemory(id: String, nowMs: Long) {
        synchronized(lock) {
            val cur = rows[id] ?: return
            rows[id] = cur.copy(active = true, supersededBy = "", updatedAtMs = nowMs)
        }
    }

    override fun markMemoriesUsed(ids: List<String>, nowMs: Long) {
        synchronized(lock) {
            for (id in ids) {
                val cur = rows[id] ?: continue
                if (!cur.active) continue
                rows[id] = cur.copy(lastUsedAtMs = nowMs, useCount = cur.useCount + 1)
            }
        }
    }

    override fun deleteMemoryPermanently(id: String) {
        synchronized(lock) {
            rows.remove(id)
        }
    }

    override fun clearAllMemories() {
        synchronized(lock) {
            rows.clear()
        }
    }

    override fun pruneActiveMemoriesToCap(maxActive: Int) {
        synchronized(lock) {
            val active = rows.values.filter { it.active }
            if (active.size <= maxActive) return
            val overflow = active.size - maxActive
            val victims = active
                .filter { !it.pinned }
                .sortedWith(compareBy<MemoryItem> { it.lastUsedAtMs }.thenBy { it.useCount }.thenBy { it.createdAtMs })
                .take(overflow)
            for (v in victims) {
                rows[v.id] = v.copy(active = false, supersededBy = "cap_prune")
            }
        }
    }
}

/**
 * High-precision offline memory repository implementing:
 *  - FTS5 BM25 Top-20 retrieval + composite re-ranking (`0.55*bm25 + 0.15*jaccard + 0.15*recency_30d +
 *    0.10*log1p(use_count)/5 + 0.05*confidence + cat_boost(CORRECTION=+0.12, RULE=+0.08)`)
 *  - Exact `content_hash` -> `NOOP` deduplication
 *  - Normalized Jaccard `>= 0.68` -> soft-invalidation (`active=0`, `superseded_by=new_id`)
 *  - Instant 1-tap `undoLastMemoryMutation()`
 *  - Cap `MAX_ACTIVE_MEMORIES = 500` and portable JSON export.
 */
class MemoryRepository(private val store: MemoryStoreBackend) {

    private val repoLock = Any()

    @Volatile
    private var lastUndo: MemoryUndoToken? = null

    fun listActive(limit: Int = MAX_ACTIVE_MEMORIES): List<MemoryItem> = store.listActiveMemories(limit)

    fun lastUndoToken(): MemoryUndoToken? = synchronized(repoLock) { lastUndo }

    fun clearUndoToken() {
        synchronized(repoLock) {
            lastUndo = null
        }
    }

    fun retrieveRelevant(
        query: String,
        excludeIds: Set<String> = emptySet(),
        excludeNormalizedContents: Set<String> = emptySet(),
        limit: Int = DEFAULT_RECALL_LIMIT,
        nowMs: Long = System.currentTimeMillis(),
    ): List<ScoredMemory> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty() || limit <= 0) return emptyList()
        val ftsQuery = ArabicTextNormalizer.buildFtsOrQuery(cleanQuery)
        val rawHits = if (ftsQuery.isNotEmpty()) {
            store.searchMemoriesFts(ftsQuery = ftsQuery, rawQuery = cleanQuery, limit = FTS_CANDIDATE_LIMIT)
        } else {
            emptyList()
        }

        // Normalize SQLite FTS5 bm25() scores (negative: more negative = better) into [0, 1]
        val magnitudes = rawHits.map { kotlin.math.abs(it.bm25Raw) }
        val maxMag = magnitudes.maxOrNull()?.coerceAtLeast(1e-6) ?: 1.0
        val qTokens = ArabicTextNormalizer.tokenize(cleanQuery).toSet()

        val scored = ArrayList<ScoredMemory>(rawHits.size)
        for (hit in rawHits) {
            val item = hit.item
            if (!item.active || item.id in excludeIds) continue
            val normBody = ArabicTextNormalizer.normalize(item.content)
            if (normBody in excludeNormalizedContents) continue

            val mag = kotlin.math.abs(hit.bm25Raw)
            val bm25Norm = if (mag > 0.0) (mag / maxMag).coerceIn(0.0, 1.0) else 0.0
            val jaccard = ArabicTextNormalizer.jaccardSimilarity(cleanQuery, item.content)
            val hasLexicalOverlap = hasMeaningfulTokenOverlap(qTokens, item.content)
            if ((bm25Norm <= 0.0 && jaccard < 0.08) || (!hasLexicalOverlap && jaccard < 0.12)) continue

            val score = computeCompositeScore(
                bm25Norm = bm25Norm,
                jaccard = jaccard,
                item = item,
                nowMs = nowMs,
            )
            scored += ScoredMemory(item = item, score = score, bm25Norm = bm25Norm, jaccard = jaccard)
        }

        return scored
            .sortedWith(compareByDescending<ScoredMemory> { it.score }.thenBy { it.item.createdAtMs }.thenBy { it.item.id })
            .take(limit)
    }

    fun markUsed(ids: List<String>, nowMs: Long = System.currentTimeMillis()) {
        if (ids.isEmpty()) return
        store.markMemoriesUsed(ids, nowMs)
    }

    /**
     * Adds or supersedes a memory cleanly:
     *  - Exact `content_hash` already active -> `NOOP`
     *  - Existing active memory with Jaccard `>= 0.68` -> soft-invalidates old row (`active=0`, `superseded_by=new_id`)
     *  - Records undo token for instant 1-tap Undo!
     */
    fun addOrUpdateMemory(
        category: MemoryCategory,
        rawContent: String,
        confidence: Double = 0.90,
        pinned: Boolean = false,
        sourceChatId: String = "",
        explicitTargetId: String = "",
        nowMs: Long = System.currentTimeMillis(),
        recordUndo: Boolean = true,
    ): MemoryMutationResult = synchronized(repoLock) {
        val cleaned = rawContent.replace(Regex("\\s+"), " ").trim().take(MAX_MEMORY_CONTENT_CHARS)
        if (cleaned.length < 3) return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP)
        if (MemoryExtractor.containsSensitiveOrSecretContent(cleaned)) {
            return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP)
        }

        val hash = ArabicTextNormalizer.contentHash(category, cleaned)
        val exact = store.findActiveMemoryByHash(hash)
        if (exact != null) {
            if (pinned && !exact.pinned) {
                val updated = exact.copy(pinned = true, updatedAtMs = nowMs)
                store.upsertMemory(updated)
                if (recordUndo) {
                    lastUndo = MemoryUndoToken(
                        kind = MemoryMutationKind.UPDATED,
                        createdId = "",
                        previousId = "",
                        summary = cleaned.take(72),
                        unpinId = exact.id,
                    )
                }
                return@synchronized MemoryMutationResult(MemoryMutationKind.UPDATED, item = updated, summary = cleaned.take(72))
            }
            return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP, item = exact)
        }

        // Check explicit UPDATE target first, then top-3 FTS + same-category Jaccard >= 0.68
        var superseded: MemoryItem? = explicitTargetId.takeIf { it.isNotBlank() }?.let { tid ->
            store.getMemoryById(tid)?.takeIf { it.active }
        }
        if (superseded == null) {
            val ftsQuery = ArabicTextNormalizer.buildFtsOrQuery(cleaned)
            val candidates = LinkedHashMap<String, MemoryItem>()
            if (ftsQuery.isNotEmpty()) {
                store.searchMemoriesFts(ftsQuery, cleaned, limit = 5).forEach { candidates[it.item.id] = it.item }
            }
            // Also scan active items of same category if store is small (catches exact semantic edits)
            store.listActiveMemories(MAX_ACTIVE_MEMORIES).forEach { m ->
                if (m.category == category) candidates[m.id] = m
            }
            var bestSim = 0.0
            var bestItem: MemoryItem? = null
            for (cand in candidates.values) {
                if (!cand.active) continue
                val sim = ArabicTextNormalizer.jaccardSimilarity(cleaned, cand.content)
                if (sim >= JACCARD_SUPERSEDE_THRESHOLD && sim > bestSim) {
                    bestSim = sim
                    bestItem = cand
                }
            }
            superseded = bestItem
        }

        val newId = UUID.randomUUID().toString()
        val newItem = MemoryItem(
            id = newId,
            category = category,
            content = cleaned,
            normalizedText = ArabicTextNormalizer.buildIndexDocument(cleaned),
            contentHash = hash,
            confidence = confidence.coerceIn(0.0, 1.0),
            pinned = pinned || (superseded?.pinned == true),
            sourceChatId = sourceChatId.ifBlank { superseded?.sourceChatId.orEmpty() },
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            lastUsedAtMs = nowMs,
            useCount = superseded?.useCount ?: 0,
            active = true,
            supersededBy = "",
        )

        if (superseded != null) {
            store.softInvalidateMemory(superseded.id, supersededBy = newId, nowMs = nowMs)
        }
        store.upsertMemory(newItem)
        store.pruneActiveMemoriesToCap(MAX_ACTIVE_MEMORIES)

        val kind = if (superseded != null) MemoryMutationKind.UPDATED else MemoryMutationKind.ADDED
        if (recordUndo) {
            lastUndo = MemoryUndoToken(
                kind = kind,
                createdId = newId,
                previousId = superseded?.id.orEmpty(),
                summary = cleaned.take(72),
            )
        }
        MemoryMutationResult(
            kind = kind,
            item = newItem,
            supersededItem = superseded,
            summary = cleaned.take(72),
        )
    }

    fun editMemory(
        id: String,
        newContent: String,
        newCategory: MemoryCategory,
        newPinned: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): MemoryMutationResult = synchronized(repoLock) {
        val existing = store.getMemoryById(id)?.takeIf { it.active }
            ?: return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP)
        val cleaned = newContent.replace(Regex("\\s+"), " ").trim().take(MAX_MEMORY_CONTENT_CHARS)
        if (cleaned.length < 3) return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP)
        if (MemoryExtractor.containsSensitiveOrSecretContent(cleaned)) {
            return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP)
        }
        val hash = ArabicTextNormalizer.contentHash(newCategory, cleaned)
        val collision = store.findActiveMemoryByHash(hash)
        if (collision != null && collision.id != existing.id) {
            // Avoid colliding on unique active content_hash index and leaving ghost FTS orphans.
            store.softInvalidateMemory(existing.id, supersededBy = collision.id, nowMs = nowMs)
            val merged = collision.copy(
                pinned = collision.pinned || newPinned,
                updatedAtMs = nowMs,
            )
            store.upsertMemory(merged)
            return@synchronized MemoryMutationResult(MemoryMutationKind.UPDATED, item = merged, supersededItem = existing, summary = cleaned.take(72))
        }
        val updated = existing.copy(
            category = newCategory,
            content = cleaned,
            normalizedText = ArabicTextNormalizer.buildIndexDocument(cleaned),
            contentHash = hash,
            pinned = newPinned,
            updatedAtMs = nowMs,
        )
        store.upsertMemory(updated)
        MemoryMutationResult(MemoryMutationKind.UPDATED, item = updated, summary = cleaned.take(72))
    }

    fun setPinned(id: String, pinned: Boolean, nowMs: Long = System.currentTimeMillis()): MemoryItem? = synchronized(repoLock) {
        val existing = store.getMemoryById(id)?.takeIf { it.active } ?: return@synchronized null
        val updated = existing.copy(pinned = pinned, updatedAtMs = nowMs)
        store.upsertMemory(updated)
        updated
    }

    fun softDeleteMemory(
        id: String,
        reason: String = "user_delete",
        nowMs: Long = System.currentTimeMillis(),
        recordUndo: Boolean = true,
    ): MemoryMutationResult = synchronized(repoLock) {
        val existing = store.getMemoryById(id)?.takeIf { it.active }
            ?: return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP)
        store.softInvalidateMemory(existing.id, supersededBy = reason, nowMs = nowMs)
        if (recordUndo) {
            lastUndo = MemoryUndoToken(
                kind = MemoryMutationKind.DELETED,
                createdId = "",
                previousId = existing.id,
                summary = existing.content.take(72),
            )
        }
        MemoryMutationResult(
            kind = MemoryMutationKind.DELETED,
            supersededItem = existing,
            summary = existing.content.take(72),
        )
    }

    /**
     * Finds the strongest active memory matching a user "forget that ..." query and soft-deletes it.
     * Guards against incidental single-token overlap using absolute lexical coverage rather than
     * relying on self-normalized `bm25Norm` (#241.7).
     */
    fun forgetMatching(
        query: String,
        nowMs: Long = System.currentTimeMillis(),
    ): MemoryMutationResult = synchronized(repoLock) {
        val clean = query.trim()
        if (clean.length < 2) return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP)
        val hits = retrieveRelevant(query = clean, limit = 1, nowMs = nowMs)
        val best = hits.firstOrNull() ?: return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP)
        val qTokens = ArabicTextNormalizer.tokenize(clean).toSet()
        val matchedCount = countMeaningfulTokenOverlaps(qTokens, best.item.content)
        val queryCoverage = if (qTokens.isEmpty()) 0.0 else matchedCount.toDouble() / qTokens.size.toDouble()
        val strongLexicalMatch = (matchedCount >= 1 && queryCoverage >= 0.34) || best.jaccard >= 0.25
        if (!strongLexicalMatch) {
            return@synchronized MemoryMutationResult(MemoryMutationKind.NOOP)
        }
        softDeleteMemory(best.item.id, reason = "user_forget", nowMs = nowMs, recordUndo = true)
    }

    private fun countMeaningfulTokenOverlaps(queryTokens: Set<String>, itemContent: String): Int {
        if (queryTokens.isEmpty()) return 0
        val itemTokens = ArabicTextNormalizer.tokenize(itemContent).toSet()
        if (itemTokens.isEmpty()) return 0
        return queryTokens.count { qt ->
            qt in itemTokens ||
                (qt.length >= 4 && itemTokens.any { it.startsWith(qt) || (it.length >= 4 && qt.startsWith(it)) })
        }
    }

    private fun hasMeaningfulTokenOverlap(queryTokens: Set<String>, itemContent: String): Boolean =
        countMeaningfulTokenOverlaps(queryTokens, itemContent) > 0

    /**
     * Instant 1-tap Undo reversing the most recent `ADDED`, `UPDATED`, or `DELETED` mutation.
     */
    fun undoLastMemoryMutation(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(repoLock) {
        val token = lastUndo ?: return@synchronized false
        lastUndo = null
        when (token.kind) {
            MemoryMutationKind.ADDED -> {
                if (token.createdId.isBlank()) return@synchronized false
                store.softInvalidateMemory(token.createdId, supersededBy = "user_undo", nowMs = nowMs)
                true
            }
            MemoryMutationKind.UPDATED -> {
                if (token.unpinId.isNotBlank()) {
                    val existing = store.getMemoryById(token.unpinId)?.takeIf { it.active }
                        ?: return@synchronized false
                    store.upsertMemory(existing.copy(pinned = false, updatedAtMs = nowMs))
                    return@synchronized true
                }
                if (token.createdId.isNotBlank()) {
                    store.softInvalidateMemory(token.createdId, supersededBy = "user_undo", nowMs = nowMs)
                }
                if (token.previousId.isNotBlank()) {
                    store.reactivateMemory(token.previousId, nowMs = nowMs)
                }
                true
            }
            MemoryMutationKind.DELETED -> {
                if (token.previousId.isBlank()) return@synchronized false
                store.reactivateMemory(token.previousId, nowMs = nowMs)
                true
            }
            MemoryMutationKind.NOOP -> false
        }
    }

    fun clearAll() {
        synchronized(repoLock) {
            lastUndo = null
            store.clearAllMemories()
        }
    }

    fun exportActiveMemoriesJson(nowMs: Long = System.currentTimeMillis()): String {
        val items = store.listActiveMemories(MAX_ACTIVE_MEMORIES)
        val arr = JSONArray()
        for (m in items) {
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("category", m.category.wire)
                    put("content", m.content)
                    put("confidence", m.confidence)
                    put("pinned", m.pinned)
                    put("use_count", m.useCount)
                    put("created_at_ms", m.createdAtMs)
                    put("updated_at_ms", m.updatedAtMs)
                },
            )
        }
        return JSONObject().apply {
            put("schema_version", 1)
            put("exported_at_ms", nowMs)
            put("count", items.size)
            put("memories", arr)
        }.toString(2)
    }

    companion object {
        const val MAX_ACTIVE_MEMORIES = 500
        const val DEFAULT_RECALL_LIMIT = 4
        const val FTS_CANDIDATE_LIMIT = 20
        const val JACCARD_SUPERSEDE_THRESHOLD = 0.68
        const val MAX_MEMORY_CONTENT_CHARS = 240
        private const val MS_PER_DAY = 24.0 * 60.0 * 60.0 * 1000.0

        fun computeCompositeScore(
            bm25Norm: Double,
            jaccard: Double,
            item: MemoryItem,
            nowMs: Long = System.currentTimeMillis(),
        ): Double {
            val ageDays = ((nowMs - item.lastUsedAtMs).coerceAtLeast(0L)).toDouble() / MS_PER_DAY
            val recency30d = if (item.pinned) 1.0 else exp(-ageDays / 30.0)
            val freqNorm = (ln(1.0 + item.useCount.coerceAtLeast(0).toDouble()) / 5.0).coerceIn(0.0, 1.0)
            val conf = item.confidence.coerceIn(0.0, 1.0)
            val catBoost = when (item.category) {
                MemoryCategory.CORRECTION -> 0.12
                MemoryCategory.RULE -> 0.08
                MemoryCategory.PREFERENCE, MemoryCategory.FACT -> 0.0
            }
            return 0.55 * bm25Norm.coerceIn(0.0, 1.0) +
                0.15 * jaccard.coerceIn(0.0, 1.0) +
                0.15 * recency30d +
                0.10 * freqNorm +
                0.05 * conf +
                catBoost
        }
    }
}
