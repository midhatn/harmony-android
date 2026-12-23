// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import java.util.UUID
import kotlin.math.ln

data class DocumentChunk(
    val id: String = UUID.randomUUID().toString(),
    val convId: String,
    val docId: String,
    val docName: String,
    val chunkIndex: Int,
    val sectionLabel: String,
    val text: String,
    val normalizedText: String,
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class ScoredDocumentChunk(
    val chunk: DocumentChunk,
    val score: Double,
)

/**
 * Storage abstraction shared between persistent SQLite FTS5 (`ChatHistoryStore`, `DB_VERSION = 5`)
 * in Normal Chat and strictly RAM-only [InMemoryDocumentChunkIndex] in Temporary/Incognito Chat.
 */
interface DocumentChunkStoreBackend {
    fun insertDocumentChunks(chunks: List<DocumentChunk>)
    fun listDocumentChunks(convId: String, limit: Int = 500): List<DocumentChunk>
    fun searchDocumentChunks(convId: String, ftsQuery: String, rawQuery: String, limit: Int = 12): List<ScoredDocumentChunk>
    fun hasDocumentChunks(convId: String): Boolean
    fun deleteDocumentChunksForConversation(convId: String)
    fun clearAllDocumentChunks()
}

/**
 * Strictly RAM-only bilingual EN+Arabic BM25 document chunk index used in Temporary / Incognito Chat
 * (`<= 2 MiB` hard memory cap, **zero** bytes ever written to SQLite or disk!).
 */
class InMemoryDocumentChunkIndex(
    private val maxRamBytes: Int = MAX_RAM_BYTES,
) : DocumentChunkStoreBackend {

    private val lock = Any()
    private val byConv = LinkedHashMap<String, MutableList<DocumentChunk>>()
    private var estimatedBytes: Int = 0

    override fun insertDocumentChunks(chunks: List<DocumentChunk>) {
        if (chunks.isEmpty()) return
        synchronized(lock) {
            for (c in chunks) {
                val entryBytes = estimateChunkBytes(c)
                if (estimatedBytes + entryBytes > maxRamBytes) break
                val list = byConv.getOrPut(c.convId) { ArrayList() }
                list += c
                estimatedBytes += entryBytes
            }
        }
    }

    override fun listDocumentChunks(convId: String, limit: Int): List<DocumentChunk> = synchronized(lock) {
        byConv[convId]?.take(limit.coerceAtLeast(1)).orEmpty()
    }

    override fun hasDocumentChunks(convId: String): Boolean = synchronized(lock) {
        !byConv[convId].isNullOrEmpty()
    }

    override fun searchDocumentChunks(
        convId: String,
        ftsQuery: String,
        rawQuery: String,
        limit: Int,
    ): List<ScoredDocumentChunk> {
        val docs = synchronized(lock) { byConv[convId]?.toList().orEmpty() }
        if (docs.isEmpty()) return emptyList()

        val queryTokens = ArabicTextNormalizer.tokenize(rawQuery)
        if (queryTokens.isEmpty()) {
            return docs.take(limit).mapIndexed { i, c -> ScoredDocumentChunk(c, 1.0 / (i + 1)) }
        }

        // True Okapi BM25 over bilingual normalized tokens + Arabic proclitic stems
        val k1 = 1.5
        val b = 0.75
        val nDocs = docs.size.toDouble()
        val docTokenLists = docs.map { ArabicTextNormalizer.tokenize(it.text) }
        val avgDl = docTokenLists.sumOf { it.size }.toDouble() / nDocs.coerceAtLeast(1.0)

        val df = HashMap<String, Int>()
        for (toks in docTokenLists) {
            val uniq = toks.toSet()
            for (t in uniq) {
                df[t] = (df[t] ?: 0) + 1
            }
        }

        val scored = ArrayList<ScoredDocumentChunk>(docs.size)
        for (i in docs.indices) {
            val toks = docTokenLists[i]
            val dl = toks.size.toDouble().coerceAtLeast(1.0)
            val tfMap = HashMap<String, Int>()
            for (t in toks) tfMap[t] = (tfMap[t] ?: 0) + 1

            var bm25 = 0.0
            for (qt in queryTokens) {
                val tf = (tfMap[qt] ?: 0).toDouble()
                if (tf <= 0.0) continue
                val nq = (df[qt] ?: 0).toDouble()
                val idf = ln(((nDocs - nq + 0.5) / (nq + 0.5)) + 1.0).coerceAtLeast(0.05)
                bm25 += idf * ((tf * (k1 + 1.0)) / (tf + k1 * (1.0 - b + b * (dl / avgDl))))
            }
            if (bm25 > 0.0) {
                scored += ScoredDocumentChunk(docs[i], bm25)
            }
        }

        return scored
            .sortedWith(compareByDescending<ScoredDocumentChunk> { it.score }.thenBy { it.chunk.chunkIndex })
            .take(limit.coerceIn(1, 50))
    }

    override fun deleteDocumentChunksForConversation(convId: String) {
        synchronized(lock) {
            val removed = byConv.remove(convId) ?: return
            for (c in removed) {
                estimatedBytes = (estimatedBytes - estimateChunkBytes(c)).coerceAtLeast(0)
            }
        }
    }

    override fun clearAllDocumentChunks() {
        synchronized(lock) {
            byConv.clear()
            estimatedBytes = 0
        }
    }

    fun currentEstimatedBytes(): Int = synchronized(lock) { estimatedBytes }

    private fun estimateChunkBytes(c: DocumentChunk): Int =
        (c.text.length + c.normalizedText.length + c.docName.length + c.sectionLabel.length) * 2 + 128

    companion object {
        const val MAX_RAM_BYTES = 2 * 1024 * 1024
    }
}

/**
 * Page/section-aware overlapping document chunker (`~350` tok / `1,400` chars, `150`-char overlap)
 * preserving `[Page N]`, `[Slide N]`, `[Sheet X]`, and Markdown heading markers.
 */
object DocumentChunker {

    const val CHUNK_TARGET_CHARS = 1_400
    const val CHUNK_OVERLAP_CHARS = 150
    const val MAX_OUTLINE_TOKENS = 300

    private val SECTION_MARKER_RE = Regex("^(?:\\[(?:Page|Slide|Sheet)[^\\]]+\\]|#{1,3}\\s+.+)$")

    fun chunkDocument(
        convId: String,
        doc: AttachedDocument,
        targetChars: Int = CHUNK_TARGET_CHARS,
        overlapChars: Int = CHUNK_OVERLAP_CHARS,
        nowMs: Long = System.currentTimeMillis(),
    ): List<DocumentChunk> {
        val text = doc.extractedText.trim()
        if (text.isEmpty()) return emptyList()

        val paragraphs = text.split(Regex("\\n{2,}")).map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = ArrayList<DocumentChunk>()
        val curBuf = StringBuilder()
        var curSection = "Section 1"
        var chunkIdx = 0

        fun flushCurrent() {
            val body = curBuf.toString().trim()
            if (body.isEmpty()) return
            val labeled = if (body.startsWith("[") || body.startsWith("#")) body else "[$curSection]\n$body"
            chunks += DocumentChunk(
                id = "${doc.id.take(8)}_$chunkIdx",
                convId = convId,
                docId = doc.id,
                docName = doc.displayName,
                chunkIndex = chunkIdx++,
                sectionLabel = curSection,
                text = labeled,
                normalizedText = ArabicTextNormalizer.buildIndexDocument(labeled),
                createdAtMs = nowMs,
            )
            val tail = if (body.length > overlapChars) body.takeLast(overlapChars).trimStart() else ""
            curBuf.setLength(0)
            if (tail.isNotEmpty()) {
                curBuf.append(tail)
            }
        }

        for (para in paragraphs) {
            val firstLine = para.lineSequence().firstOrNull()?.trim().orEmpty()
            if (SECTION_MARKER_RE.matches(firstLine)) {
                curSection = firstLine.removePrefix("[").removeSuffix("]").replace(Regex("^#+\\s*"), "").trim().take(64)
            }

            if (para.length > targetChars) {
                if (curBuf.isNotEmpty()) flushCurrent()
                var pos = 0
                val step = (targetChars - overlapChars).coerceAtLeast(200)
                while (pos < para.length) {
                    val end = minOf(para.length, pos + targetChars)
                    val slice = para.substring(pos, end).trim()
                    if (slice.isNotEmpty()) {
                        curBuf.setLength(0)
                        curBuf.append(slice)
                        flushCurrent()
                        curBuf.setLength(0)
                    }
                    if (end >= para.length) break
                    pos += step
                }
                continue
            }

            if (curBuf.isNotEmpty() && curBuf.length + para.length + 2 > targetChars) {
                flushCurrent()
            }
            if (curBuf.isNotEmpty()) curBuf.append("\n\n")
            curBuf.append(para)
        }

        if (curBuf.isNotBlank()) {
            val body = curBuf.toString().trim()
            val alreadyTailOnly = chunks.isNotEmpty() && body.length <= overlapChars + 8
            if (!alreadyTailOnly) {
                val labeled = if (body.startsWith("[") || body.startsWith("#")) body else "[$curSection]\n$body"
                chunks += DocumentChunk(
                    id = "${doc.id.take(8)}_$chunkIdx",
                    convId = convId,
                    docId = doc.id,
                    docName = doc.displayName,
                    chunkIndex = chunkIdx,
                    sectionLabel = curSection,
                    text = labeled,
                    normalizedText = ArabicTextNormalizer.buildIndexDocument(labeled),
                    createdAtMs = nowMs,
                )
            }
        }
        return chunks
    }

    fun buildDocumentOutline(doc: AttachedDocument, chunks: List<DocumentChunk>): String {
        val sections = chunks.map { it.sectionLabel }.distinct().take(16)
        val raw = buildString {
            append("Document: \"${doc.displayName}\" (${doc.badgeText}, ${chunks.size} indexed sections)")
            if (sections.isNotEmpty()) {
                append("\nOutline: ")
                append(sections.joinToString(" · "))
            }
        }
        val maxChars = MAX_OUTLINE_TOKENS * 4
        return if (raw.length > maxChars) raw.take(maxChars) + "…" else raw
    }
}

/**
 * Composes silent wire-only `<attached_file>` & `<document_chunks>` blocks (hidden from UI bubbles,
 * Markdown exports, and `WebResearchEngine` queries) with session-deduplicated chunk tracking for
 * `100%` `Q4PC` + 30L GDN KV prefix reuse across follow-up turns.
 */
object DocumentPromptComposer {

    const val SMALL_DOC_MAX_TOKENS = DocumentReader.SMALL_DOC_MAX_TOKENS
    const val INITIAL_CHUNKS_MAX_TOKENS = 1_800
    const val INITIAL_MAX_CHUNKS = 5
    const val FOLLOWUP_CHUNKS_MAX_TOKENS = 1_000
    const val FOLLOWUP_MAX_CHUNKS = 3

    private val DOC_CHUNK_IDS_RE = Regex("<document_chunks\\b[^>]*\\bids=\"([^\"]+)\"")
    private val MEMORY_BLOCK_RE = Regex("(?s)<memory_context>[\\s\\S]*?</memory_context>")
    private val ATTACHED_FILE_BLOCK_RE = Regex("(?s)<attached_file\\b[^>]*>[\\s\\S]*?</attached_file>")
    private val DOC_CHUNKS_BLOCK_RE = Regex("(?s)<document_chunks\\b[^>]*>[\\s\\S]*?</document_chunks>")
    private val EMBEDDED_BOUNDARY_TAG_RE = Regex(
        "</?(?:attached_file|document_chunks|memory_context)\\b[^>]*>",
        RegexOption.IGNORE_CASE,
    )
    private val SUMMARY_INTENT_RE = Regex("(?i)\\b(summarize|summary|overview|key points|tl;?dr|main ideas)\\b|لخص|لخّص|ملخص|أهم النقاط|نظرة عامة")

    /**
     * Neutralizes literal `<attached_file>`, `</attached_file>`, `<document_chunks>`,
     * `</document_chunks>`, `<memory_context>`, and `</memory_context>` tags inside untrusted
     * document payloads so they can NEVER prematurely close the wrapper block and leak private
     * attached document text into outgoing web-search queries.
     */
    fun sanitizeEmbeddedDocumentTags(raw: String): String =
        EMBEDDED_BOUNDARY_TAG_RE.replace(raw, "[filtered_doc_tag]")

    private fun sanitizeAttrValue(raw: String): String =
        raw.replace(Regex("""["'<>\r\n]"""), "'").trim()

    fun buildSmallDocumentBlock(doc: AttachedDocument): String {
        val safeName = sanitizeAttrValue(doc.displayName)
        val safeBody = sanitizeEmbeddedDocumentTags(doc.extractedText.trim())
        return buildString {
            appendLine("<attached_file name=\"$safeName\" type=\"${doc.kind.label}\" pages=\"${doc.pageOrSectionCount}\">")
            appendLine(safeBody)
            append("</attached_file>")
        }
    }

    fun selectAndBuildLargeDocumentBlock(
        doc: AttachedDocument,
        allChunks: List<DocumentChunk>,
        backend: DocumentChunkStoreBackend,
        convId: String,
        userPrompt: String,
        alreadyInjectedIds: Set<String>,
        isInitialAttach: Boolean,
    ): String {
        val maxTokens = if (isInitialAttach) INITIAL_CHUNKS_MAX_TOKENS else FOLLOWUP_CHUNKS_MAX_TOKENS
        val maxChunks = if (isInitialAttach) INITIAL_MAX_CHUNKS else FOLLOWUP_MAX_CHUNKS

        val selected = selectChunks(
            allChunks = allChunks,
            backend = backend,
            convId = convId,
            userPrompt = userPrompt,
            alreadyInjectedIds = alreadyInjectedIds,
            maxChunks = maxChunks,
            isInitialAttach = isInitialAttach,
        )
        if (selected.isEmpty() && !isInitialAttach) return ""

        val outline = if (isInitialAttach) DocumentChunker.buildDocumentOutline(doc, allChunks) else ""
        return formatChunksBlock(
            docName = doc.displayName,
            outline = outline,
            chunks = selected,
            maxTokens = maxTokens,
        )
    }

    fun retrieveFollowUpChunksBlock(
        backend: DocumentChunkStoreBackend,
        convId: String,
        userPrompt: String,
        alreadyInjectedIds: Set<String>,
        maxChunks: Int = FOLLOWUP_MAX_CHUNKS,
        maxTokens: Int = FOLLOWUP_CHUNKS_MAX_TOKENS,
    ): String {
        if (userPrompt.isBlank() || !backend.hasDocumentChunks(convId)) return ""
        val ftsQuery = ArabicTextNormalizer.buildFtsOrQuery(userPrompt)
        val hits = backend.searchDocumentChunks(convId, ftsQuery, userPrompt, limit = maxChunks + alreadyInjectedIds.size + 4)
            .map { it.chunk }
            .filter { it.id !in alreadyInjectedIds }
            .take(maxChunks)
        if (hits.isEmpty()) return ""
        val docName = hits.first().docName
        return formatChunksBlock(docName = docName, outline = "", chunks = hits, maxTokens = maxTokens)
    }

    fun collectAlreadyInjectedChunkIds(priorRecalledContexts: List<String>): Set<String> {
        val ids = LinkedHashSet<String>()
        for (rc in priorRecalledContexts) {
            if (rc.isBlank()) continue
            for (m in DOC_CHUNK_IDS_RE.findAll(rc)) {
                m.groupValues[1].split(',').forEach { id ->
                    val clean = id.trim()
                    if (clean.isNotEmpty()) ids += clean
                }
            }
        }
        return ids
    }

    /**
     * Ensures Temporary / Incognito Chat strips any `<memory_context>` while preserving silent
     * RAM-only `<attached_file>` / `<document_chunks>` blocks for the active conversation.
     */
    fun stripMemoryContextForIncognito(recalledContext: String): String {
        if (recalledContext.isBlank()) return ""
        return MEMORY_BLOCK_RE.replace(recalledContext, "").trim()
    }

    /**
     * Guarantees attached document text can NEVER leak into `WebResearchEngine` search queries.
     */
    fun stripDocumentTagsForWebQuery(prompt: String): String {
        if (prompt.isBlank()) return ""
        val noFiles = ATTACHED_FILE_BLOCK_RE.replace(prompt, "")
        val noChunks = DOC_CHUNKS_BLOCK_RE.replace(noFiles, "")
        return MEMORY_BLOCK_RE.replace(noChunks, "").trim()
    }

    private fun selectChunks(
        allChunks: List<DocumentChunk>,
        backend: DocumentChunkStoreBackend,
        convId: String,
        userPrompt: String,
        alreadyInjectedIds: Set<String>,
        maxChunks: Int,
        isInitialAttach: Boolean,
    ): List<DocumentChunk> {
        val freshAll = allChunks.filter { it.id !in alreadyInjectedIds }
        if (freshAll.isEmpty()) return emptyList()

        if (isInitialAttach && (userPrompt.isBlank() || SUMMARY_INTENT_RE.containsMatchIn(userPrompt))) {
            // Evenly spaced representative chunks + intro for Summarize / overview requests
            if (freshAll.size <= maxChunks) return freshAll
            val chosen = ArrayList<DocumentChunk>(maxChunks)
            chosen += freshAll.first()
            val step = (freshAll.size - 1).toDouble() / (maxChunks - 1).coerceAtLeast(1).toDouble()
            for (k in 1 until maxChunks) {
                val idx = (k * step).toInt().coerceIn(0, freshAll.lastIndex)
                val cand = freshAll[idx]
                if (chosen.none { it.id == cand.id }) chosen += cand
            }
            return chosen
        }

        val ftsQuery = ArabicTextNormalizer.buildFtsOrQuery(userPrompt)
        val ranked = backend.searchDocumentChunks(convId, ftsQuery, userPrompt, limit = maxChunks + alreadyInjectedIds.size + 4)
            .map { it.chunk }
            .filter { it.id !in alreadyInjectedIds }
            .take(maxChunks)
        return if (ranked.isNotEmpty()) ranked else if (isInitialAttach) freshAll.take(maxChunks) else emptyList()
    }

    private fun formatChunksBlock(
        docName: String,
        outline: String,
        chunks: List<DocumentChunk>,
        maxTokens: Int,
    ): String {
        val included = ArrayList<DocumentChunk>(chunks.size)
        var usedTokens = ContextMeter.estimateTokens(outline) + 20
        for (c in chunks) {
            val tok = ContextMeter.estimateTokens(c.text) + 4
            if (included.isNotEmpty() && usedTokens + tok > maxTokens) break
            included += c
            usedTokens += tok
        }
        val idsAttr = included.joinToString(",") { sanitizeAttrValue(it.id) }
        val safeName = sanitizeAttrValue(docName)
        return buildString {
            appendLine("<document_chunks name=\"$safeName\" ids=\"$idsAttr\">")
            if (outline.isNotBlank()) {
                appendLine(sanitizeEmbeddedDocumentTags(outline))
                appendLine()
            }
            included.forEachIndexed { i, c ->
                if (i > 0) appendLine()
                appendLine(sanitizeEmbeddedDocumentTags(c.text.trim()))
            }
            append("</document_chunks>")
        }
    }
}
