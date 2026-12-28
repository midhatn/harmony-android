// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import kotlin.math.ln

/**
 * Origin modality of a local Log-Structured Context (`LSC`) entry.
 */
enum class LscSourceKind(val wire: String) {
    CHAT_TURN("chat_turn"),
    WARAQA_OCR("waraqa_ocr"),
    AUDIO_TRANSCRIPT("audio_transcript"),
    WORKFLOW_NOTE("workflow_note");

    companion object {
        fun fromWire(raw: String?): LscSourceKind =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: CHAT_TURN
    }
}

@Immutable
data class LscRecord(
    val id: String,
    val source: LscSourceKind,
    val conversationId: String,
    val text: String,
    val timestampMs: Long,
)

@Immutable
data class LscSearchHit(
    val record: LscRecord,
    val score: Double,
    val bm25Score: Double,
    val trigramScore: Double,
)

data class LscLoadStats(
    val validRecords: Int,
    val truncatedCorruptBytes: Long,
)

/**
 * `V2.1-3` On-Device Log-Structured Context (`LSC`) + `FusedSearch` (`100%` offline, zero cloud calls).
 *
 * Storage layout (`harmony_lsc.log`, backup-excluded app-private storage):
 * - Append-only binary framed records: `[magic="LSC1" (4B), payloadLen (uint32 LE), crc32 (uint32 LE), payloadUtf8Json]`.
 * - **Deterministic Corruption Recovery:** On [loadOrRecover], sequentially verifies magic, bounds,
 *   and `CRC32` of every record; if abrupt power loss or partial write corrupted the tail, truncates
 *   strictly to the last verified byte offset without losing prior valid context!
 * - **Bilingual EN/AR `FusedSearch`:** Combines BM25 lexical scoring (with Arabic orthographic
 *   normalization: Alef variants, Ta Marbuta, Alef Maqsura, Tashkeel folding) + bilingual character
 *   trigram overlap for morphological recall across chat turns, Waraqa OCR scans, and offline audio
 *   transcripts.
 * - **Complete Privacy Wipe:** [wipeAll] deletes the log file and resets all in-memory indexes
 *   (wired into `HarmonyViewModel.clearAllLocalChatsAndMedia()`).
 */
class LocalLscFusedSearch(
    private val logFile: File,
) {
    private val lock = Any()
    private var loaded: Boolean = false
    private val records = mutableListOf<LscRecord>()
    private val docTermFreqs = mutableListOf<Map<String, Int>>()
    private val docTrigrams = mutableListOf<Set<String>>()
    private val docFreq = mutableMapOf<String, Int>()
    private var totalTokenCount: Long = 0L

    val recordCount: Int
        get() = synchronized(lock) {
            ensureLoadedLocked()
            records.size
        }

    fun loadOrRecover(): LscLoadStats = synchronized(lock) {
        loadOrRecoverLocked()
    }

    private fun ensureLoadedLocked() {
        if (!loaded) {
            loadOrRecoverLocked()
        }
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray, length: Int): Boolean {
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n <= 0) return false
            off += n
        }
        return true
    }

    private fun loadOrRecoverLocked(): LscLoadStats {
        clearInMemoryLocked()
        loaded = true
        if (!logFile.isFile || logFile.length() == 0L) {
            return LscLoadStats(validRecords = 0, truncatedCorruptBytes = 0L)
        }
        val fileLen = logFile.length()
        var lastValidOffset = 0L
        val headerBuf = ByteArray(FRAME_HEADER_BYTES)
        runCatching {
            java.io.BufferedInputStream(java.io.FileInputStream(logFile), 32_768).use { bis ->
                while (lastValidOffset + FRAME_HEADER_BYTES <= fileLen) {
                    if (!readFully(bis, headerBuf, FRAME_HEADER_BYTES)) break
                    if (headerBuf[0] != MAGIC_BYTES[0] ||
                        headerBuf[1] != MAGIC_BYTES[1] ||
                        headerBuf[2] != MAGIC_BYTES[2] ||
                        headerBuf[3] != MAGIC_BYTES[3]
                    ) {
                        break
                    }
                    val headerBb = ByteBuffer.wrap(headerBuf, 4, 8).order(ByteOrder.LITTLE_ENDIAN)
                    val payloadLen = headerBb.int
                    val expectedCrc = headerBb.int.toLong() and 0xFFFFFFFFL
                    if (payloadLen <= 0 || payloadLen > MAX_RECORD_PAYLOAD_BYTES) break
                    if (lastValidOffset + FRAME_HEADER_BYTES + payloadLen.toLong() > fileLen) break

                    val payloadBuf = ByteArray(payloadLen)
                    if (!readFully(bis, payloadBuf, payloadLen)) break

                    val actualCrc = computeCrc32(payloadBuf, 0, payloadLen)
                    if (actualCrc != expectedCrc) break

                    val jsonStr = String(payloadBuf, 0, payloadLen, Charsets.UTF_8)
                    val rec = parseRecordJson(jsonStr) ?: break
                    indexRecordLocked(rec)
                    lastValidOffset += FRAME_HEADER_BYTES.toLong() + payloadLen.toLong()
                }
            }
        }

        val corruptTailBytes = (fileLen - lastValidOffset).coerceAtLeast(0L)
        if (corruptTailBytes > 0L) {
            runCatching {
                RandomAccessFile(logFile, "rw").use { raf ->
                    raf.setLength(lastValidOffset)
                    raf.fd.sync()
                }
            }
        }
        if (records.size > MAX_RETAINED_RECORDS) {
            compactToRetentionLimitLocked()
        }
        return LscLoadStats(
            validRecords = records.size,
            truncatedCorruptBytes = corruptTailBytes,
        )
    }

    fun append(
        id: String,
        source: LscSourceKind,
        conversationId: String,
        text: String,
        timestampMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return synchronized(lock) {
            ensureLoadedLocked()
            val rec = LscRecord(
                id = id.ifBlank { "lsc_${timestampMs}_${records.size}" },
                source = source,
                conversationId = conversationId,
                text = trimmed.take(MAX_STORED_TEXT_CHARS),
                timestampMs = timestampMs,
            )
            val frameBytes = encodeFrame(rec) ?: return@synchronized false
            val ok = runCatching {
                logFile.parentFile?.mkdirs()
                FileOutputStream(logFile, true).use { fos ->
                    fos.write(frameBytes)
                    fos.fd.sync()
                }
                indexRecordLocked(rec)
                true
            }.getOrDefault(false)
            if (ok && records.size > MAX_RETAINED_RECORDS) {
                compactToRetentionLimitLocked()
            }
            ok
        }
    }

    /**
     * Permanently removes all LSC records belonging to [conversationId] from both memory and
     * `harmony_lsc.log` (atomic rewrite + fsync), preventing deleted chats from resurfacing in search.
     */
    fun deleteByConversationId(conversationId: String): Int {
        val target = conversationId.trim()
        if (target.isEmpty()) return 0
        return synchronized(lock) {
            ensureLoadedLocked()
            val before = records.size
            val kept = records.filterNot { it.conversationId == target }
            val removed = before - kept.size
            if (removed > 0) {
                rebuildAndPersistLocked(kept)
            }
            removed
        }
    }

    /** Alias for [deleteByConversationId]. */
    fun deleteConversation(conversationId: String): Int = deleteByConversationId(conversationId)

    /**
     * Removes superseded LSC records for [conversationId] at or after [minTimestampMs] (e.g., on
     * Edit & Resend or Regenerate) and atomically compacts `harmony_lsc.log`.
     */
    fun deleteRecordsFromTimestamp(conversationId: String, minTimestampMs: Long): Int {
        val target = conversationId.trim()
        if (target.isEmpty()) return 0
        return synchronized(lock) {
            ensureLoadedLocked()
            val before = records.size
            val kept = records.filterNot { it.conversationId == target && it.timestampMs >= minTimestampMs }
            val removed = before - kept.size
            if (removed > 0) {
                rebuildAndPersistLocked(kept)
            }
            removed
        }
    }

    /**
     * Removes specific LSC records by ID and atomically compacts `harmony_lsc.log`.
     */
    fun deleteByIds(recordIds: Set<String>): Int {
        if (recordIds.isEmpty()) return 0
        return synchronized(lock) {
            ensureLoadedLocked()
            val before = records.size
            val kept = records.filterNot { it.id in recordIds }
            val removed = before - kept.size
            if (removed > 0) {
                rebuildAndPersistLocked(kept)
            }
            removed
        }
    }

    /**
     * Fused BM25 lexical + bilingual EN/AR per-token character-trigram search over all local LSC entries.
     */
    fun search(
        query: String,
        limit: Int = 8,
        sourceFilter: Set<LscSourceKind>? = null,
        validConversationIds: Set<String>? = null,
    ): List<LscSearchHit> {
        val normQuery = normalizeForBilingualSearch(query)
        if (normQuery.isEmpty()) return emptyList()
        val queryTokens = tokenizeNormalized(normQuery)
        val queryTrigrams = extractCharTrigrams(normQuery)
        if (queryTokens.isEmpty() && queryTrigrams.isEmpty()) return emptyList()

        return synchronized(lock) {
            ensureLoadedLocked()
            val nDocs = records.size
            if (nDocs == 0) return@synchronized emptyList()
            val avgDocLen = (totalTokenCount.toDouble() / nDocs.toDouble()).coerceAtLeast(1.0)
            val hits = ArrayList<LscSearchHit>()

            for (idx in records.indices) {
                val rec = records[idx]
                if (sourceFilter != null && rec.source !in sourceFilter) continue
                if (validConversationIds != null && rec.conversationId.isNotEmpty() && rec.conversationId !in validConversationIds) {
                    continue
                }

                val tfMap = docTermFreqs[idx]
                val docLen = tfMap.values.sum().toDouble().coerceAtLeast(1.0)
                var bm25 = 0.0
                for (qTok in queryTokens) {
                    val tf = tfMap[qTok]?.toDouble() ?: continue
                    val df = (docFreq[qTok] ?: 0).toDouble()
                    val idf = ln(1.0 + (nDocs - df + 0.5) / (df + 0.5))
                    val denom = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (docLen / avgDocLen))
                    bm25 += idf * ((tf * (BM25_K1 + 1.0)) / denom)
                }

                val docTris = docTrigrams[idx]
                var overlap = 0
                val triScore = if (queryTrigrams.isNotEmpty() && docTris.isNotEmpty()) {
                    for (t in queryTrigrams) {
                        if (t in docTris) overlap++
                    }
                    overlap.toDouble() / queryTrigrams.size.toDouble()
                } else {
                    0.0
                }

                // Prevent single accidental 3-char substring matches (e.g. "ith" in "with" matching "github"):
                // when bm25 == 0, require >= MIN_TRIGRAM_ONLY_THRESHOLD AND >= 2 overlapping trigrams
                // whenever the query has at least 2 trigrams.
                val minOverlapRequired = if (queryTrigrams.size >= 2) 2 else 1
                if (bm25 <= 0.0 && (triScore < MIN_TRIGRAM_ONLY_THRESHOLD || overlap < minOverlapRequired)) {
                    continue
                }
                val fused = bm25 * 0.72 + triScore * 3.2
                hits += LscSearchHit(
                    record = rec,
                    score = fused,
                    bm25Score = bm25,
                    trigramScore = triScore,
                )
            }

            hits.sortWith(
                compareByDescending<LscSearchHit> { it.score }
                    .thenByDescending { it.record.timestampMs },
            )
            hits.take(limit.coerceIn(1, 50))
        }
    }

    /**
     * Permanently wipes the on-disk CRC32 log and clears all in-memory search indexes.
     */
    fun wipeAll() {
        synchronized(lock) {
            clearInMemoryLocked()
            loaded = true
            runCatching { if (logFile.exists()) logFile.delete() }
        }
    }

    private fun compactToRetentionLimitLocked() {
        val kept = records.takeLast(MAX_RETAINED_RECORDS)
        rebuildAndPersistLocked(kept)
    }

    private fun rebuildAndPersistLocked(kept: List<LscRecord>) {
        clearInMemoryLocked()
        for (rec in kept) {
            indexRecordLocked(rec)
        }
        if (kept.isEmpty()) {
            runCatching { if (logFile.exists()) logFile.delete() }
            return
        }
        val tmpFile = File(logFile.parentFile ?: File("."), "${logFile.name}.${UUID.randomUUID()}.tmp")
        try {
            logFile.parentFile?.mkdirs()
            FileOutputStream(tmpFile, false).use { fos ->
                for (rec in kept) {
                    val frame = encodeFrame(rec) ?: continue
                    fos.write(frame)
                }
                fos.fd.sync()
            }
            if (!tmpFile.renameTo(logFile)) {
                // Windows/cross-FS fallback: stream-copy in 32 KiB chunks instead of readBytes() (#208)
                java.io.FileInputStream(tmpFile).use { fis ->
                    FileOutputStream(logFile, false).use { fos ->
                        fis.copyTo(fos, bufferSize = 32_768)
                        fos.fd.sync()
                    }
                }
            }
        } catch (_: Throwable) {
            // Preserve in-memory consistency even if disk compaction encounters I/O error
        } finally {
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
        }
    }

    private fun encodeFrame(rec: LscRecord): ByteArray? {
        val payloadBytes = serializeRecordJson(rec).toByteArray(Charsets.UTF_8)
        if (payloadBytes.size > MAX_RECORD_PAYLOAD_BYTES) return null
        val crc = computeCrc32(payloadBytes, 0, payloadBytes.size)
        val frame = ByteBuffer.allocate(FRAME_HEADER_BYTES + payloadBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        frame.put(MAGIC_BYTES)
        frame.putInt(payloadBytes.size)
        frame.putInt(crc.toInt())
        frame.put(payloadBytes)
        return frame.array()
    }

    private fun clearInMemoryLocked() {
        records.clear()
        docTermFreqs.clear()
        docTrigrams.clear()
        docFreq.clear()
        totalTokenCount = 0L
    }

    private fun indexRecordLocked(rec: LscRecord) {
        val norm = normalizeForBilingualSearch(rec.text)
        val tokens = tokenizeNormalized(norm)
        val tf = HashMap<String, Int>(tokens.size)
        for (tok in tokens) {
            tf[tok] = (tf[tok] ?: 0) + 1
        }
        for (uniqueTok in tf.keys) {
            docFreq[uniqueTok] = (docFreq[uniqueTok] ?: 0) + 1
        }
        records += rec
        docTermFreqs += tf
        docTrigrams += extractCharTrigrams(norm)
        totalTokenCount += tokens.size.toLong()
    }

    companion object {
        private val MAGIC_BYTES = byteArrayOf('L'.code.toByte(), 'S'.code.toByte(), 'C'.code.toByte(), '1'.code.toByte())
        private const val FRAME_HEADER_BYTES = 12
        private const val MAX_RECORD_PAYLOAD_BYTES = 512 * 1024
        private const val MAX_STORED_TEXT_CHARS = 16_000
        private const val MAX_RETAINED_RECORDS = 4_000
        private const val BM25_K1 = 1.5
        private const val BM25_B = 0.75
        private const val MIN_TRIGRAM_ONLY_THRESHOLD = 0.55

        private val ARABIC_DIACRITICS_RE = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u0640]")
        private val NON_WORD_RE = Regex("[^\\p{L}\\p{Nd}\\s]+")
        private val SPACE_RE = Regex("\\s+")

        fun normalizeForBilingualSearch(raw: String): String {
            if (raw.isBlank()) return ""
            var s = ARABIC_DIACRITICS_RE.replace(raw, "")
            // Standard Arabic orthographic folding for high-recall bilingual lexical search
            s = s
                .replace('\u0623', '\u0627') // أ -> ا
                .replace('\u0625', '\u0627') // إ -> ا
                .replace('\u0622', '\u0627') // آ -> ا
                .replace('\u0629', '\u0647') // ة -> ه
                .replace('\u0649', '\u064A') // ى -> ي
                .replace('\u0660', '0').replace('\u0661', '1').replace('\u0662', '2')
                .replace('\u0663', '3').replace('\u0664', '4').replace('\u0665', '5')
                .replace('\u0666', '6').replace('\u0667', '7').replace('\u0668', '8')
                .replace('\u0669', '9')
                .lowercase(Locale.ROOT)
            s = NON_WORD_RE.replace(s, " ")
            return SPACE_RE.replace(s, " ").trim()
        }

        fun tokenizeNormalized(normalized: String): List<String> =
            if (normalized.isEmpty()) emptyList() else normalized.split(' ').filter { it.length >= 2 }

        /**
         * Extracts character trigrams strictly per whitespace-delimited token (never gluing
         * separate words together across spaces, preventing cross-word false-positive floods).
         */
        fun extractCharTrigrams(normalized: String): Set<String> {
            if (normalized.isBlank()) return emptySet()
            val tokens = normalized.split(' ').filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return emptySet()
            val set = HashSet<String>()
            for (tok in tokens) {
                if (tok.length < 3) {
                    if (tok.length >= 2) set += tok
                } else {
                    for (i in 0..(tok.length - 3)) {
                        set += tok.substring(i, i + 3)
                    }
                }
            }
            return set
        }

        private fun computeCrc32(bytes: ByteArray, offset: Int, length: Int): Long {
            val crc = CRC32()
            crc.update(bytes, offset, length)
            return crc.value
        }

        private fun serializeRecordJson(rec: LscRecord): String =
            JSONObject().apply {
                put("id", rec.id)
                put("source", rec.source.wire)
                put("conversation_id", rec.conversationId)
                put("text", rec.text)
                put("timestamp_ms", rec.timestampMs)
            }.toString()

        private fun parseRecordJson(raw: String): LscRecord? = runCatching {
            val obj = JSONObject(raw)
            val text = obj.optString("text", "")
            if (text.isBlank()) return@runCatching null
            LscRecord(
                id = obj.optString("id", ""),
                source = LscSourceKind.fromWire(obj.optString("source", "")),
                conversationId = obj.optString("conversation_id", ""),
                text = text,
                timestampMs = obj.optLong("timestamp_ms", 0L),
            )
        }.getOrNull()
    }
}
