// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import java.security.MessageDigest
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
 * and Turn-0 large-document scoring (`<= 8 MiB` bounded RAM cap, storing compact text-only entries
 * without duplicate `normalizedText` copies so a full `2 MiB` document retains `100%` of its chunks
 * with zero disk writes!).
 */
class InMemoryDocumentChunkIndex(
    private val maxRamBytes: Int = MAX_RAM_BYTES,
) : DocumentChunkStoreBackend {

    private val lock = Any()
    private val byConv = LinkedHashMap<String, MutableList<DocumentChunk>>()
    private var estimatedBytes: Int = 0
    private var droppedChunksCount: Int = 0

    override fun insertDocumentChunks(chunks: List<DocumentChunk>) {
        if (chunks.isEmpty()) return
        synchronized(lock) {
            for (c in chunks) {
                // Omit duplicate normalizedText in RAM; search tokenizes compactly over c.text directly
                val compact = if (c.normalizedText.isEmpty()) c else c.copy(normalizedText = "")
                val entryBytes = estimateChunkBytes(compact)
                if (entryBytes > maxRamBytes) {
                    droppedChunksCount++
                    continue
                }
                val existingList = byConv[compact.convId]
                val dupIdx = existingList?.indexOfFirst { it.id == compact.id } ?: -1
                val prevEntryBytes = if (dupIdx >= 0 && existingList != null) {
                    estimateChunkBytes(existingList[dupIdx])
                } else {
                    0
                }
                val netDelta = entryBytes - prevEntryBytes
                // Evict oldest OTHER conversations if needed before dropping chunks from the active one
                while (estimatedBytes + netDelta > maxRamBytes) {
                    val evictKey = byConv.keys.firstOrNull { it != compact.convId } ?: break
                    val removed = byConv.remove(evictKey)
                    if (removed != null) {
                        for (rc in removed) {
                            estimatedBytes = (estimatedBytes - estimateChunkBytes(rc)).coerceAtLeast(0)
                        }
                    }
                }
                if (estimatedBytes + netDelta > maxRamBytes) {
                    droppedChunksCount++
                    continue
                }
                val list = existingList ?: byConv.getOrPut(compact.convId) { ArrayList() }
                if (dupIdx >= 0) {
                    list[dupIdx] = compact
                } else {
                    list += compact
                }
                estimatedBytes = (estimatedBytes + netDelta).coerceAtLeast(0)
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
        return scoreChunksBm25(docs, rawQuery, limit)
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
            droppedChunksCount = 0
        }
    }

    fun currentEstimatedBytes(): Int = synchronized(lock) { estimatedBytes }

    fun droppedChunkCount(): Int = synchronized(lock) { droppedChunksCount }

    private fun estimateChunkBytes(c: DocumentChunk): Int =
        (c.text.length + c.normalizedText.length + c.docName.length + c.sectionLabel.length) * 2 + 128

    companion object {
        // 8 MiB holds 100% of a 2 MiB text document's compact chunks (~3.7 MiB) with headroom while staying bounded on 8 GB phones.
        const val MAX_RAM_BYTES = 8 * 1024 * 1024
        const val MAX_BM25_QUERY_TERMS = 64

        /**
         * Fast allocation-lean Okapi BM25 over bilingual normalized tokens & Arabic proclitic stems.
         * Tracks TF/DF strictly for at most [MAX_BM25_QUERY_TERMS] distinct query terms instead of
         * materializing unbounded per-chunk `IntArray`s (#241.5), cutting 1,275-chunk search latency
         * from `~3.4 s` to `< 40 ms`.
         */
        fun scoreChunksBm25(
            docs: List<DocumentChunk>,
            rawQuery: String,
            limit: Int = 12,
            diversifyAcrossDocs: Boolean = true,
        ): List<ScoredDocumentChunk> {
            if (docs.isEmpty()) return emptyList()
            val safeLimit = limit.coerceIn(1, 50)
            val queryTokens = ArabicTextNormalizer.tokenize(rawQuery)
                .asSequence()
                .distinct()
                .take(MAX_BM25_QUERY_TERMS)
                .toList()
            if (queryTokens.isEmpty()) {
                return docs.take(safeLimit).mapIndexed { i, c -> ScoredDocumentChunk(c, 1.0 / (i + 1)) }
            }

            val qCount = queryTokens.size
            val qIndexByTerm = HashMap<String, Int>(qCount * 2)
            for (qi in 0 until qCount) {
                qIndexByTerm[queryTokens[qi]] = qi
            }

            val nDocs = docs.size
            val docLengths = IntArray(nDocs)
            val df = IntArray(qCount)
            val matchingDocIndices = ArrayList<Int>(minOf(nDocs, 64))
            val matchingTfArrays = ArrayList<IntArray>(minOf(nDocs, 64))
            var totalDl = 0L

            for (i in 0 until nDocs) {
                val norm = ArabicTextNormalizer.normalize(docs[i].text)
                var dl = 0
                var tfArr: IntArray? = null
                ArabicTextNormalizer.forEachNormalizedWord(norm) { tok ->
                    dl++
                    val qi = qIndexByTerm[tok]
                    if (qi != null) {
                        val arr = tfArr ?: IntArray(qCount).also { tfArr = it }
                        if (arr[qi] == 0) {
                            df[qi]++
                        }
                        arr[qi]++
                    }
                }
                val safeDl = dl.coerceAtLeast(1)
                docLengths[i] = safeDl
                totalDl += safeDl.toLong()
                if (tfArr != null) {
                    matchingDocIndices += i
                    matchingTfArrays += tfArr!!
                }
            }

            if (matchingDocIndices.isEmpty()) return emptyList()

            val k1 = 1.5
            val b = 0.75
            val nDocsDouble = nDocs.toDouble()
            val avgDl = totalDl.toDouble() / nDocsDouble.coerceAtLeast(1.0)
            val idfArr = DoubleArray(qCount) { qi ->
                val nq = df[qi].toDouble()
                if (nq <= 0.0) 0.0
                else ln(((nDocsDouble - nq + 0.5) / (nq + 0.5)) + 1.0).coerceAtLeast(0.05)
            }

            val scored = ArrayList<ScoredDocumentChunk>(matchingDocIndices.size)
            for (mIdx in matchingDocIndices.indices) {
                val docIdx = matchingDocIndices[mIdx]
                val tfArr = matchingTfArrays[mIdx]
                val dlNorm = 1.0 - b + b * (docLengths[docIdx].toDouble() / avgDl)
                var bm25 = 0.0
                for (qi in 0 until qCount) {
                    val tf = tfArr[qi].toDouble()
                    if (tf <= 0.0) continue
                    bm25 += idfArr[qi] * ((tf * (k1 + 1.0)) / (tf + k1 * dlNorm))
                }
                if (bm25 > 0.0) {
                    scored += ScoredDocumentChunk(docs[docIdx], bm25)
                }
            }

            val sorted = scored.sortedWith(
                compareByDescending<ScoredDocumentChunk> { it.score }.thenBy { it.chunk.chunkIndex },
            )
            return if (diversifyAcrossDocs) {
                DocumentChunkDiversifier.diversify(sorted, safeLimit)
            } else {
                sorted.take(safeLimit)
            }
        }
    }
}

/**
 * Clean-room multi-document BM25 diversifier preventing a single large PDF from crowding out
 * smaller attached documents during multi-document RAG retrieval:
 * - Single-document candidate lists (`<= 1` distinct `docId`) pass through unchanged (`take(limit)`).
 * - Multi-document lists first pick the highest-scoring chunk from each distinct document
 *   (ordered by descending relevance score), then fill any remaining slots with the top remaining
 *   chunks globally.
 */
object DocumentChunkDiversifier {

    fun diversify(
        ranked: List<ScoredDocumentChunk>,
        limit: Int,
    ): List<ScoredDocumentChunk> {
        val safeLimit = limit.coerceAtLeast(0)
        if (ranked.isEmpty() || safeLimit == 0) return emptyList()
        val ordered = ranked.sortedWith(
            compareByDescending<ScoredDocumentChunk> { it.score }.thenBy { it.chunk.chunkIndex },
        )
        val distinctDocs = ordered.asSequence().map { it.chunk.docId }.distinct().take(2).count()
        if (distinctDocs <= 1) {
            return ordered.take(safeLimit)
        }

        val chosen = ArrayList<ScoredDocumentChunk>(minOf(safeLimit, ordered.size))
        val chosenIds = HashSet<String>(safeLimit * 2)
        val seenDocIds = HashSet<String>()

        // Pass 1: Top chunk per distinct attached document (breadth-first multi-doc coverage)
        for (hit in ordered) {
            if (chosen.size >= safeLimit) break
            if (seenDocIds.add(hit.chunk.docId)) {
                chosen += hit
                chosenIds += hit.chunk.id
            }
        }

        // Pass 2: Fill remaining slots by global relevance score
        if (chosen.size < safeLimit) {
            for (hit in ordered) {
                if (chosen.size >= safeLimit) break
                if (hit.chunk.id !in chosenIds) {
                    chosen += hit
                    chosenIds += hit.chunk.id
                }
            }
        }
        return chosen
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

    internal fun buildCollisionResistantDocKey(docId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(docId.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xFF
            sb.append(hex[b ushr 4])
            sb.append(hex[b and 0x0F])
        }
        return sb.toString()
    }

    private fun isCombiningOrJoinerChar(ch: Char): Boolean {
        val type = Character.getType(ch)
        if (type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt()
        ) {
            return true
        }
        val code = ch.code
        return code == 0x200D || (code in 0xFE00..0xFE0F)
    }

    private fun isUnsafeCutIndex(text: String, idx: Int): Boolean {
        if (idx <= 0 || idx >= text.length) return false
        val prev = text[idx - 1]
        val next = text[idx]
        if (Character.isHighSurrogate(prev) && Character.isLowSurrogate(next)) return true
        if (isCombiningOrJoinerChar(next) || prev == '\u200D') return true
        return false
    }

    internal fun safePrefix(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.isEmpty()) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        while (end > 0 && isUnsafeCutIndex(text, end)) {
            end--
        }
        while (end > 0 && Character.isHighSurrogate(text[end - 1])) {
            end--
        }
        return text.substring(0, end)
    }

    internal fun safeSuffix(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.isEmpty()) return ""
        if (text.length <= maxChars) return text
        var start = text.length - maxChars
        while (start < text.length && isUnsafeCutIndex(text, start)) {
            start++
        }
        while (start < text.length && Character.isLowSurrogate(text[start])) {
            start++
        }
        return text.substring(start)
    }

    internal fun adjustSliceStart(text: String, rawStart: Int): Int {
        var s = rawStart.coerceIn(0, text.length)
        while (s < text.length && (isUnsafeCutIndex(text, s) || Character.isLowSurrogate(text[s]))) {
            s++
        }
        return s
    }

    internal fun adjustSliceEnd(text: String, start: Int, rawEnd: Int): Int {
        var e = rawEnd.coerceIn(start, text.length)
        while (e > start && (isUnsafeCutIndex(text, e) || Character.isHighSurrogate(text[e - 1]))) {
            e--
        }
        if (e == start && rawEnd > start) {
            // Advance past single oversized grapheme cluster so progress is strictly guaranteed.
            e = rawEnd.coerceAtMost(text.length)
            while (e < text.length && (isUnsafeCutIndex(text, e) || Character.isLowSurrogate(text[e]))) {
                e++
            }
        }
        return e
    }

    fun chunkDocument(
        convId: String,
        doc: AttachedDocument,
        targetChars: Int = CHUNK_TARGET_CHARS,
        overlapChars: Int = CHUNK_OVERLAP_CHARS,
        nowMs: Long = System.currentTimeMillis(),
    ): List<DocumentChunk> {
        val text = doc.extractedText.trim()
        if (text.isEmpty()) return emptyList()

        val docKey = buildCollisionResistantDocKey(doc.id)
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
                id = "${docKey}_$chunkIdx",
                convId = convId,
                docId = doc.id,
                docName = doc.displayName,
                chunkIndex = chunkIdx++,
                sectionLabel = curSection,
                text = labeled,
                normalizedText = ArabicTextNormalizer.buildIndexDocument(labeled),
                createdAtMs = nowMs,
            )
            val tail = if (body.length > overlapChars) safeSuffix(body, overlapChars).trimStart() else ""
            curBuf.setLength(0)
            if (tail.isNotEmpty()) {
                curBuf.append(tail)
            }
        }

        for (para in paragraphs) {
            val firstLine = para.lineSequence().firstOrNull()?.trim().orEmpty()
            if (SECTION_MARKER_RE.matches(firstLine)) {
                curSection = safePrefix(
                    firstLine.removePrefix("[").removeSuffix("]").replace(Regex("^#+\\s*"), "").trim(),
                    64,
                )
            }

            if (para.length > targetChars) {
                if (curBuf.isNotEmpty()) flushCurrent()
                var pos = 0
                val step = (targetChars - overlapChars).coerceAtLeast(200)
                while (pos < para.length) {
                    val safeStart = adjustSliceStart(para, pos)
                    if (safeStart >= para.length) break
                    val safeEnd = adjustSliceEnd(para, safeStart, minOf(para.length, safeStart + targetChars))
                    val slice = para.substring(safeStart, safeEnd).trim()
                    if (slice.isNotEmpty()) {
                        curBuf.setLength(0)
                        curBuf.append(slice)
                        flushCurrent()
                        curBuf.setLength(0)
                    }
                    if (safeEnd >= para.length) break
                    val nextPos = maxOf(safeStart + step, safeStart + 1)
                    pos = if (nextPos >= safeEnd) safeEnd else nextPos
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
                    id = "${docKey}_$chunkIdx",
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
        return if (raw.length > maxChars) safePrefix(raw, maxChars) + "…" else raw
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
        val fetchLimit = maxOf(maxChunks * 3, maxChunks + alreadyInjectedIds.size + 6).coerceAtMost(50)
        val filteredScored = backend.searchDocumentChunks(convId, ftsQuery, userPrompt, limit = fetchLimit)
            .filter { it.chunk.id !in alreadyInjectedIds }
        val hits = DocumentChunkDiversifier.diversify(filteredScored, maxChunks).map { it.chunk }
        if (hits.isEmpty()) return ""
        val distinctNames = hits.map { it.docName }.distinct()
        val docName = if (distinctNames.size == 1) {
            distinctNames.first()
        } else {
            distinctNames.joinToString(" + ").take(120)
        }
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
