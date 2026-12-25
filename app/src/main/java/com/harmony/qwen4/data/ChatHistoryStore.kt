// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import android.os.Build
import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

@Immutable
data class ConversationSummary(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val modelProfile: String = "",
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val pinned: Boolean = false,
    val draftText: String = "",
    val compactedSummary: String = "",
    val compactedUpToSeq: Int = -1,
    val memorySnapshot: String = "",
)

@Immutable
data class StoredMessage(
    val id: String = UUID.randomUUID().toString(),
    val convId: String,
    val seq: Int,
    val role: String,
    val content: String = "",
    val reasoning: String = "",
    val thinkingMs: Long = 0L,
    val toolCalls: List<ToolCallRecord> = emptyList(),
    val attachmentLabels: List<String> = emptyList(),
    val mediaRefs: List<String> = emptyList(),
    val sources: List<WebSource> = emptyList(),
    val agentSummary: String = "",
    val ttftMs: Long? = null,
    val tokPerSec: Double? = null,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val flagged: Boolean = false,
    val redacted: Boolean = false,
    val flagCategory: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val recalledContext: String = "",
)

/**
 * Pro-grade zero-bloat local Android `SQLiteOpenHelper` chat history store (`DB_VERSION = 2`):
 * - WAL mode + `PRAGMA synchronous=NORMAL`, `temp_store=MEMORY`, `cache_size=-8192`
 * - FTS5 (with safe FTS4 / LIKE fallback) full-text search across titles & message bodies
 * - O(1) incremental message upserts + windowed pagination (`loadRecentMessages` / `loadMessagesBefore`)
 * - Pinning, renaming, per-conversation draft persistence, content-addressed media refs,
 *   and lossless in-place compaction metadata (`compacted_summary`, `compacted_up_to_seq`).
 */
class ChatHistoryStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    MemoryStoreBackend,
    DocumentChunkStoreBackend {

    @Volatile
    private var fts5SupportedCached: Boolean? = null

    @Volatile
    private var ftsReady: Boolean = true

    @Volatile
    private var memoryFtsMode: Int = MEM_FTS_5 // 5 = FTS5, 4 = FTS4, 0 = LIKE fallback

    @Volatile
    private var docChunksFtsMode: Int = MEM_FTS_5 // 5 = FTS5, 4 = FTS4, 0 = LIKE fallback

    @Volatile
    var onConversationDeleted: ((String) -> Unit)? = null

    @Volatile
    var onAllConversationsCleared: (() -> Unit)? = null

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.enableWriteAheadLogging() }
        for (pragma in STARTUP_PRAGMAS) {
            execPragmaSafe(db, pragma)
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS conversations (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                model_profile TEXT NOT NULL DEFAULT '',
                prompt_tokens INTEGER NOT NULL DEFAULT 0,
                completion_tokens INTEGER NOT NULL DEFAULT 0,
                pinned INTEGER NOT NULL DEFAULT 0,
                draft_text TEXT NOT NULL DEFAULT '',
                compacted_summary TEXT NOT NULL DEFAULT '',
                compacted_up_to_seq INTEGER NOT NULL DEFAULT -1,
                memory_snapshot TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS messages (
                id TEXT PRIMARY KEY,
                conv_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                reasoning TEXT NOT NULL DEFAULT '',
                thinking_ms INTEGER NOT NULL DEFAULT 0,
                tool_calls_json TEXT NOT NULL DEFAULT '[]',
                attachment_labels TEXT NOT NULL DEFAULT '[]',
                media_refs_json TEXT NOT NULL DEFAULT '[]',
                sources_json TEXT NOT NULL DEFAULT '[]',
                agent_summary TEXT NOT NULL DEFAULT '',
                ttft_ms INTEGER,
                tok_per_sec REAL,
                prompt_tokens INTEGER NOT NULL DEFAULT 0,
                completion_tokens INTEGER NOT NULL DEFAULT 0,
                flagged INTEGER NOT NULL DEFAULT 0,
                redacted INTEGER NOT NULL DEFAULT 0,
                flag_category TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                recalled_context TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
        db.execSQL(IDX_MESSAGES_CONV_SEQ)
        db.execSQL(IDX_MESSAGES_CONV_CREATED)
        db.execSQL(IDX_MESSAGES_MEDIA_REFS)
        db.execSQL(IDX_CONV_UPDATED)
        db.execSQL(IDX_CONV_PINNED_UPDATED)
        ftsReady = ensureFtsTable(db)
        ensureMemoriesSchema(db)
        ensureDocChunksSchema(db)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        val tableSqlByName = HashMap<String, String>()
        val inspected = runCatching {
            db.rawQuery(
                "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name IN ('messages_fts', 'memories_fts', 'doc_chunks_fts')",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val sql = c.getString(1) ?: ""
                    tableSqlByName[name] = sql
                }
            }
            true
        }.getOrDefault(false)
        if (inspected) {
            ftsReady = detectFtsModeFromTableSql(tableSqlByName["messages_fts"]) != MEM_FTS_NONE
            memoryFtsMode = detectFtsModeFromTableSql(tableSqlByName["memories_fts"])
            docChunksFtsMode = detectFtsModeFromTableSql(tableSqlByName["doc_chunks_fts"])
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            addColumnIfMissing(db, "conversations", "pinned", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "conversations", "draft_text", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "conversations", "compacted_summary", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "conversations", "compacted_up_to_seq", "INTEGER NOT NULL DEFAULT -1")
            addColumnIfMissing(db, "messages", "media_refs_json", "TEXT NOT NULL DEFAULT '[]'")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_conv_pinned_updated ON conversations(pinned DESC, updated_at DESC)")
            ftsReady = ensureFtsTable(db)
            if (ftsReady) {
                runCatching {
                    db.execSQL("DELETE FROM messages_fts")
                    db.execSQL(
                        "INSERT INTO messages_fts(msg_id, conv_id, content) SELECT id, conv_id, content FROM messages WHERE redacted = 0",
                    )
                }.onFailure {
                    ftsReady = false
                }
            }
        }
        if (oldVersion < 3) {
            addColumnIfMissing(db, "messages", "sources_json", "TEXT NOT NULL DEFAULT '[]'")
            addColumnIfMissing(db, "messages", "agent_summary", "TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 4) {
            addColumnIfMissing(db, "conversations", "memory_snapshot", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "messages", "recalled_context", "TEXT NOT NULL DEFAULT ''")
            ensureMemoriesSchema(db)
        }
        if (oldVersion < 5) {
            ensureDocChunksSchema(db)
        }
        if (oldVersion < 6) {
            db.execSQL(IDX_MESSAGES_CONV_CREATED)
            db.execSQL(IDX_MESSAGES_MEDIA_REFS)
            db.execSQL(IDX_DOC_CHUNKS_CONV_CREATED)
        }
    }

    fun upsertConversation(summary: ConversationSummary) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("id", summary.id)
            put("title", summary.title)
            put("created_at", summary.createdAtMs)
            put("updated_at", summary.updatedAtMs)
            put("model_profile", summary.modelProfile)
            put("prompt_tokens", summary.promptTokens)
            put("completion_tokens", summary.completionTokens)
            put("pinned", if (summary.pinned) 1 else 0)
            put("draft_text", summary.draftText)
            put("compacted_summary", summary.compactedSummary)
            put("compacted_up_to_seq", summary.compactedUpToSeq)
            put("memory_snapshot", summary.memorySnapshot)
        }
        db.insertWithOnConflict("conversations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Upserts conversation activity metadata without clobbering `pinned`, `draft_text`,
     * or in-place compaction state.
     */
    fun upsertConversationActivity(
        id: String,
        title: String,
        createdAtMs: Long,
        updatedAtMs: Long,
        modelProfile: String,
        promptTokens: Int,
        completionTokens: Int,
    ) {
        val db = writableDatabase
        db.execSQL(
            """
            INSERT INTO conversations(id, title, created_at, updated_at, model_profile, prompt_tokens, completion_tokens)
            VALUES(?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                title = excluded.title,
                updated_at = excluded.updated_at,
                model_profile = excluded.model_profile,
                prompt_tokens = excluded.prompt_tokens,
                completion_tokens = excluded.completion_tokens
            """.trimIndent(),
            arrayOf<Any>(id, title, createdAtMs, updatedAtMs, modelProfile, promptTokens, completionTokens),
        )
    }

    fun getConversation(convId: String): ConversationSummary? {
        val db = readableDatabase
        db.rawQuery(
            """
            SELECT $CONV_COLUMNS FROM conversations WHERE id = ? LIMIT 1
            """.trimIndent(),
            arrayOf(convId),
        ).use { c ->
            return if (c.moveToFirst()) readConversationRow(c) else null
        }
    }

    fun setConversationPinned(convId: String, pinned: Boolean) {
        val db = writableDatabase
        val cv = ContentValues().apply { put("pinned", if (pinned) 1 else 0) }
        db.update("conversations", cv, "id = ?", arrayOf(convId))
    }

    fun renameConversation(convId: String, title: String) {
        val cleaned = title.trim().ifBlank { "Chat" }
        val db = writableDatabase
        val cv = ContentValues().apply { put("title", cleaned) }
        db.update("conversations", cv, "id = ?", arrayOf(convId))
    }

    fun saveDraft(convId: String, draft: String) {
        if (convId.isBlank()) return
        val db = writableDatabase
        val cv = ContentValues().apply { put("draft_text", draft) }
        db.update("conversations", cv, "id = ?", arrayOf(convId))
    }

    fun saveCompaction(convId: String, summary: String, upToSeq: Int) {
        if (convId.isBlank()) return
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("compacted_summary", summary)
            put("compacted_up_to_seq", upToSeq)
        }
        db.update("conversations", cv, "id = ?", arrayOf(convId))
    }

    fun saveMemorySnapshot(convId: String, memorySnapshot: String) {
        if (convId.isBlank()) return
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("memory_snapshot", memorySnapshot)
        }
        db.update("conversations", cv, "id = ?", arrayOf(convId))
    }

    /**
     * O(1) incremental message upsert + FTS index sync (eliminates O(N) rewrite amplification).
     */
    fun upsertMessage(msg: StoredMessage) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            upsertMessageInTx(db, msg)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * O(k) batch incremental upsert for a small set of touched messages (e.g., user + assistant)
     * reusing compiled [SQLiteStatement] instances across all rows in the transaction.
     */
    fun upsertMessages(messages: List<StoredMessage>) {
        if (messages.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            upsertMessageBatchInTx(db, messages)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Deletes messages at or after `fromSeq` (used on edit-resend / regenerate without rewriting older rows).
     */
    fun deleteMessagesFromSeq(convId: String, fromSeq: Int) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (ftsReady) {
                runCatching {
                    db.execSQL(
                        "DELETE FROM messages_fts WHERE msg_id IN (SELECT id FROM messages WHERE conv_id = ? AND seq >= ?)",
                        arrayOf<Any>(convId, fromSeq),
                    )
                }.onFailure { ftsReady = false }
            }
            db.delete("messages", "conv_id = ? AND seq >= ?", arrayOf(convId, fromSeq.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun replaceConversationMessages(convId: String, messages: List<StoredMessage>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (ftsReady) {
                runCatching {
                    db.delete("messages_fts", "conv_id = ?", arrayOf(convId))
                }.onFailure { ftsReady = false }
            }
            db.delete("messages", "conv_id = ?", arrayOf(convId))
            val normalized = messages.mapIndexed { idx, m ->
                val seq = if (m.seq >= 0) m.seq else idx
                m.copy(convId = convId, seq = seq)
            }
            upsertMessageBatchInTx(db, normalized)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Immutable
    data class ConversationWindow(
        val summary: ConversationSummary?,
        val totalMessages: Int,
        val recentMessages: List<StoredMessage>,
    )

    /**
     * Loads conversation metadata, exact message count, and the latest `limit` messages inside a
     * single read-only WAL snapshot transaction for fast instant chat-history switching.
     */
    fun loadConversationWindow(convId: String, limit: Int = DEFAULT_PAGE_SIZE): ConversationWindow {
        val db = readableDatabase
        val bounded = limit.coerceIn(1, 500)
        fun runQueries(): ConversationWindow {
            val summary = db.rawQuery(
                "SELECT $CONV_COLUMNS FROM conversations WHERE id = ? LIMIT 1",
                arrayOf(convId),
            ).use { c -> if (c.moveToFirst()) readConversationRow(c) else null }

            val total = db.rawQuery(
                "SELECT COUNT(*) FROM messages WHERE conv_id = ?",
                arrayOf(convId),
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

            val recent = ArrayList<StoredMessage>(minOf(bounded, total.coerceAtLeast(1)))
            db.rawQuery(
                """
                SELECT $MSG_COLUMNS
                FROM messages
                WHERE conv_id = ?
                ORDER BY seq DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf(convId, bounded.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    recent += readMessageRow(c)
                }
            }
            recent.reverse()
            return ConversationWindow(
                summary = summary,
                totalMessages = total,
                recentMessages = recent,
            )
        }
        if (db.isReadOnly) {
            return runQueries()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            db.beginTransactionReadOnly()
            return try {
                val window = runQueries()
                db.setTransactionSuccessful()
                window
            } finally {
                db.endTransaction()
            }
        }
        // API 31-34 WAL mode: execute read queries directly on WAL's concurrent reader pool
        // without calling beginTransactionNonExclusive() (BEGIN IMMEDIATE RESERVED write lock).
        return runQueries()
    }

    fun countMessages(convId: String): Int {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM messages WHERE conv_id = ?", arrayOf(convId)).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /**
     * Loads the latest `limit` messages for a conversation in ascending `seq` order (< 5 ms even for 1,000+ rows).
     */
    fun loadRecentMessages(convId: String, limit: Int = DEFAULT_PAGE_SIZE): List<StoredMessage> {
        val db = readableDatabase
        val bounded = limit.coerceIn(1, 500)
        val cursor = db.rawQuery(
            """
            SELECT $MSG_COLUMNS
            FROM messages
            WHERE conv_id = ?
            ORDER BY seq DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(convId, bounded.toString()),
        )
        val out = ArrayList<StoredMessage>(bounded)
        cursor.use { c ->
            while (c.moveToNext()) {
                out += readMessageRow(c)
            }
        }
        out.reverse()
        return out
    }

    /**
     * Loads up to `limit` earlier messages strictly preceding `beforeSeq`, returned in ascending `seq` order.
     */
    fun loadMessagesBefore(convId: String, beforeSeq: Int, limit: Int = DEFAULT_PAGE_SIZE): List<StoredMessage> {
        val db = readableDatabase
        val bounded = limit.coerceIn(1, 500)
        val cursor = db.rawQuery(
            """
            SELECT $MSG_COLUMNS
            FROM messages
            WHERE conv_id = ? AND seq < ?
            ORDER BY seq DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(convId, beforeSeq.toString(), bounded.toString()),
        )
        val out = ArrayList<StoredMessage>(bounded)
        cursor.use { c ->
            while (c.moveToNext()) {
                out += readMessageRow(c)
            }
        }
        out.reverse()
        return out
    }

    fun listConversations(searchQuery: String = ""): List<ConversationSummary> {
        val db = readableDatabase
        val q = searchQuery.trim()
        val cursor: Cursor = if (q.isEmpty()) {
            db.rawQuery(
                "SELECT $CONV_COLUMNS FROM conversations ORDER BY pinned DESC, updated_at DESC LIMIT 200",
                null,
            )
        } else {
            val ftsQuery = sanitizeFtsQuery(q)
            val like = "%$q%"
            if (ftsReady && ftsQuery.isNotEmpty()) {
                runCatching {
                    db.rawQuery(
                        """
                        SELECT $CONV_COLUMNS
                        FROM conversations c
                        WHERE c.title LIKE ?
                           OR c.id IN (SELECT DISTINCT conv_id FROM messages_fts WHERE messages_fts MATCH ?)
                        ORDER BY c.pinned DESC, c.updated_at DESC
                        LIMIT 200
                        """.trimIndent(),
                        arrayOf(like, ftsQuery),
                    )
                }.getOrElse {
                    queryConversationsWithLike(db, like)
                }
            } else {
                queryConversationsWithLike(db, like)
            }
        }
        val out = mutableListOf<ConversationSummary>()
        cursor.use { c ->
            while (c.moveToNext()) {
                out += readConversationRow(c)
            }
        }
        return out
    }

    fun loadMessages(convId: String): List<StoredMessage> {
        val db = readableDatabase
        val cursor = db.rawQuery(
            """
            SELECT $MSG_COLUMNS
            FROM messages WHERE conv_id = ? ORDER BY seq ASC
            """.trimIndent(),
            arrayOf(convId),
        )
        val out = mutableListOf<StoredMessage>()
        cursor.use { c ->
            while (c.moveToNext()) {
                out += readMessageRow(c)
            }
        }
        return out
    }

    fun deleteConversation(convId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (ftsReady) {
                runCatching { db.delete("messages_fts", "conv_id = ?", arrayOf(convId)) }
            }
            if (docChunksFtsMode != MEM_FTS_NONE) {
                runCatching { db.delete("doc_chunks_fts", "conv_id = ?", arrayOf(convId)) }
            }
            runCatching { db.delete("doc_chunks", "conv_id = ?", arrayOf(convId)) }
            db.delete("messages", "conv_id = ?", arrayOf(convId))
            db.delete("conversations", "id = ?", arrayOf(convId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        runCatching { onConversationDeleted?.invoke(convId) }
    }

    /**
     * Permanently deletes all local conversations, messages, and FTS search entries
     * (in-app user data deletion control for Play Data Safety compliance).
     */
    fun clearAllConversations() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (ftsReady) {
                runCatching { db.delete("messages_fts", null, null) }
            }
            if (docChunksFtsMode != MEM_FTS_NONE) {
                runCatching { db.delete("doc_chunks_fts", null, null) }
            }
            runCatching { db.delete("doc_chunks", null, null) }
            db.delete("messages", null, null)
            db.delete("conversations", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        runCatching { onAllConversationsCleared?.invoke() }
    }

    /**
     * Restores a deleted conversation + all its messages (and optional RAG document chunks)
     * atomically (powers Drawer Undo Delete).
     */
    fun restoreConversationSnapshot(
        summary: ConversationSummary,
        messages: List<StoredMessage>,
        docChunks: List<DocumentChunk> = emptyList(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("id", summary.id)
                put("title", summary.title)
                put("created_at", summary.createdAtMs)
                put("updated_at", summary.updatedAtMs)
                put("model_profile", summary.modelProfile)
                put("prompt_tokens", summary.promptTokens)
                put("completion_tokens", summary.completionTokens)
                put("pinned", if (summary.pinned) 1 else 0)
                put("draft_text", summary.draftText)
                put("compacted_summary", summary.compactedSummary)
                put("compacted_up_to_seq", summary.compactedUpToSeq)
                put("memory_snapshot", summary.memorySnapshot)
            }
            db.insertWithOnConflict("conversations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            for (m in messages) {
                upsertMessageInTx(db, m.copy(convId = summary.id))
            }
            for (c in docChunks) {
                val chunkCv = ContentValues().apply {
                    put("id", c.id)
                    put("conv_id", summary.id)
                    put("doc_id", c.docId)
                    put("doc_name", c.docName)
                    put("chunk_index", c.chunkIndex)
                    put("section_label", c.sectionLabel)
                    put("text", c.text)
                    put("normalized_text", c.normalizedText)
                    put("created_at", c.createdAtMs)
                }
                db.insertWithOnConflict("doc_chunks", null, chunkCv, SQLiteDatabase.CONFLICT_REPLACE)
                if (docChunksFtsMode != MEM_FTS_NONE) {
                    runCatching {
                        db.delete("doc_chunks_fts", "chunk_id = ?", arrayOf(c.id))
                        val ftsCv = ContentValues().apply {
                            put("chunk_id", c.id)
                            put("conv_id", summary.id)
                            put("normalized_text", c.normalizedText)
                        }
                        db.insert("doc_chunks_fts", null, ftsCv)
                    }.onFailure {
                        docChunksFtsMode = MEM_FTS_NONE
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Collects every persisted disk media filename currently referenced by any stored message
     * so `MediaCache.pruneUnusedMedia` can safely garbage-collect orphaned images.
     */
    fun listAllReferencedMediaRefs(): Set<String> {
        val db = readableDatabase
        val refs = HashSet<String>()
        db.rawQuery("SELECT media_refs_json FROM messages WHERE media_refs_json != '[]'", null).use { c ->
            while (c.moveToNext()) {
                val raw = c.getString(0) ?: continue
                refs += decodeStringListJson(raw)
            }
        }
        return refs
    }

    private fun upsertMessageBatchInTx(db: SQLiteDatabase, messages: List<StoredMessage>) {
        if (messages.isEmpty()) return
        val msgStmt: SQLiteStatement = db.compileStatement(SQL_UPSERT_MESSAGE)
        val ftsDelStmt: SQLiteStatement? = if (ftsReady) {
            runCatching { db.compileStatement("DELETE FROM messages_fts WHERE msg_id = ?") }.getOrNull()
        } else {
            null
        }
        val ftsInsStmt: SQLiteStatement? = if (ftsReady && ftsDelStmt != null) {
            runCatching {
                db.compileStatement("INSERT INTO messages_fts(msg_id, conv_id, content) VALUES(?, ?, ?)")
            }.getOrNull()
        } else {
            null
        }
        try {
            for (m in messages) {
                bindAndExecuteMessageUpsert(msgStmt, m)
                if (ftsReady && ftsDelStmt != null && ftsInsStmt != null) {
                    runCatching {
                        ftsDelStmt.clearBindings()
                        ftsDelStmt.bindString(1, m.id)
                        ftsDelStmt.executeUpdateDelete()
                        if (!m.redacted && m.content.isNotBlank()) {
                            ftsInsStmt.clearBindings()
                            ftsInsStmt.bindString(1, m.id)
                            ftsInsStmt.bindString(2, m.convId)
                            ftsInsStmt.bindString(3, m.content)
                            ftsInsStmt.executeInsert()
                        }
                    }.onFailure {
                        ftsReady = false
                    }
                }
            }
        } finally {
            runCatching { msgStmt.close() }
            runCatching { ftsDelStmt?.close() }
            runCatching { ftsInsStmt?.close() }
        }
    }

    private fun bindAndExecuteMessageUpsert(stmt: SQLiteStatement, m: StoredMessage) {
        stmt.clearBindings()
        stmt.bindString(1, m.id)
        stmt.bindString(2, m.convId)
        stmt.bindLong(3, m.seq.toLong())
        stmt.bindString(4, m.role)
        stmt.bindString(5, m.content)
        stmt.bindString(6, m.reasoning)
        stmt.bindLong(7, m.thinkingMs)
        stmt.bindString(8, encodeToolCallsJson(m.toolCalls))
        stmt.bindString(9, encodeStringListJson(m.attachmentLabels))
        stmt.bindString(10, encodeStringListJson(m.mediaRefs))
        stmt.bindString(11, encodeSourcesJson(m.sources))
        stmt.bindString(12, m.agentSummary)
        if (m.ttftMs != null) stmt.bindLong(13, m.ttftMs) else stmt.bindNull(13)
        if (m.tokPerSec != null) stmt.bindDouble(14, m.tokPerSec) else stmt.bindNull(14)
        stmt.bindLong(15, m.promptTokens.toLong())
        stmt.bindLong(16, m.completionTokens.toLong())
        stmt.bindLong(17, if (m.flagged) 1L else 0L)
        stmt.bindLong(18, if (m.redacted) 1L else 0L)
        stmt.bindString(19, m.flagCategory)
        stmt.bindLong(20, m.createdAtMs)
        stmt.bindString(21, m.recalledContext)
        stmt.executeInsert()
    }

    private fun upsertMessageInTx(db: SQLiteDatabase, m: StoredMessage) {
        val cv = ContentValues().apply {
            put("id", m.id)
            put("conv_id", m.convId)
            put("seq", m.seq)
            put("role", m.role)
            put("content", m.content)
            put("reasoning", m.reasoning)
            put("thinking_ms", m.thinkingMs)
            put("tool_calls_json", encodeToolCallsJson(m.toolCalls))
            put("attachment_labels", encodeStringListJson(m.attachmentLabels))
            put("media_refs_json", encodeStringListJson(m.mediaRefs))
            put("sources_json", encodeSourcesJson(m.sources))
            put("agent_summary", m.agentSummary)
            if (m.ttftMs != null) put("ttft_ms", m.ttftMs) else putNull("ttft_ms")
            if (m.tokPerSec != null) put("tok_per_sec", m.tokPerSec) else putNull("tok_per_sec")
            put("prompt_tokens", m.promptTokens)
            put("completion_tokens", m.completionTokens)
            put("flagged", if (m.flagged) 1 else 0)
            put("redacted", if (m.redacted) 1 else 0)
            put("flag_category", m.flagCategory)
            put("created_at", m.createdAtMs)
            put("recalled_context", m.recalledContext)
        }
        db.insertWithOnConflict("messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        if (ftsReady) {
            runCatching {
                db.delete("messages_fts", "msg_id = ?", arrayOf(m.id))
                if (!m.redacted && m.content.isNotBlank()) {
                    val ftsCv = ContentValues().apply {
                        put("msg_id", m.id)
                        put("conv_id", m.convId)
                        put("content", m.content)
                    }
                    db.insert("messages_fts", null, ftsCv)
                }
            }.onFailure {
                ftsReady = false
            }
        }
    }

    private fun queryConversationsWithLike(db: SQLiteDatabase, like: String): Cursor =
        db.rawQuery(
            """
            SELECT DISTINCT c.id, c.title, c.created_at, c.updated_at, c.model_profile,
                            c.prompt_tokens, c.completion_tokens, c.pinned, c.draft_text,
                            c.compacted_summary, c.compacted_up_to_seq, c.memory_snapshot
            FROM conversations c
            LEFT JOIN messages m ON m.conv_id = c.id
            WHERE c.title LIKE ? OR (m.redacted = 0 AND m.content LIKE ?)
            ORDER BY c.pinned DESC, c.updated_at DESC
            LIMIT 200
            """.trimIndent(),
            arrayOf(like, like),
        )

    private fun readConversationRow(c: Cursor): ConversationSummary = ConversationSummary(
        id = c.getString(0),
        title = c.getString(1),
        createdAtMs = c.getLong(2),
        updatedAtMs = c.getLong(3),
        modelProfile = c.getString(4) ?: "",
        promptTokens = c.getInt(5),
        completionTokens = c.getInt(6),
        pinned = c.getInt(7) != 0,
        draftText = c.getString(8) ?: "",
        compactedSummary = c.getString(9) ?: "",
        compactedUpToSeq = c.getInt(10),
        memorySnapshot = c.getString(11) ?: "",
    )

    private fun readMessageRow(c: Cursor): StoredMessage = StoredMessage(
        id = c.getString(0),
        convId = c.getString(1),
        seq = c.getInt(2),
        role = c.getString(3),
        content = c.getString(4) ?: "",
        reasoning = c.getString(5) ?: "",
        thinkingMs = c.getLong(6),
        toolCalls = decodeToolCallsJson(c.getString(7) ?: "[]"),
        attachmentLabels = decodeStringListJson(c.getString(8) ?: "[]"),
        mediaRefs = decodeStringListJson(c.getString(9) ?: "[]"),
        sources = decodeSourcesJson(c.getString(10) ?: "[]"),
        agentSummary = c.getString(11) ?: "",
        ttftMs = if (c.isNull(12)) null else c.getLong(12),
        tokPerSec = if (c.isNull(13)) null else c.getDouble(13),
        promptTokens = c.getInt(14),
        completionTokens = c.getInt(15),
        flagged = c.getInt(16) != 0,
        redacted = c.getInt(17) != 0,
        flagCategory = c.getString(18) ?: "",
        createdAtMs = c.getLong(19),
        recalledContext = c.getString(20) ?: "",
    )

    // ---- On-Device Memory & Rules SQLite FTS5/FTS4 Store (`MemoryStoreBackend`) ----

    private fun ensureMemoriesSchema(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id TEXT PRIMARY KEY,
                category TEXT NOT NULL,
                content TEXT NOT NULL,
                normalized_text TEXT NOT NULL,
                content_hash TEXT NOT NULL,
                confidence REAL NOT NULL DEFAULT 0.85,
                pinned INTEGER NOT NULL DEFAULT 0,
                source_chat_id TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                last_used_at INTEGER NOT NULL,
                use_count INTEGER NOT NULL DEFAULT 0,
                active INTEGER NOT NULL DEFAULT 1,
                superseded_by TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_active_sort ON memories(active, pinned DESC, category, updated_at DESC)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_memories_active_hash ON memories(content_hash) WHERE active = 1")
        memoryFtsMode = ensureMemoriesFtsTable(db)
    }

    private fun isFts5Supported(db: SQLiteDatabase): Boolean {
        fts5SupportedCached?.let { return it }
        val supported = runCatching {
            val opts = ArrayList<String>()
            db.rawQuery("PRAGMA compile_options", null).use { c ->
                while (c.moveToNext()) {
                    val opt = c.getString(0)
                    if (!opt.isNullOrBlank()) opts += opt
                }
            }
            hasFts5CompileOption(opts)
        }.getOrDefault(false)
        fts5SupportedCached = supported
        return supported
    }

    private fun ensureMemoriesFtsTable(db: SQLiteDatabase): Int {
        if (isFts5Supported(db)) {
            val fts5Diag = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(" +
                        "mem_id UNINDEXED, category UNINDEXED, normalized_text, tokenize='unicode61 remove_diacritics 2')",
                )
                true
            }.getOrDefault(false)
            if (fts5Diag) return MEM_FTS_5

            val fts5Plain = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(mem_id UNINDEXED, category UNINDEXED, normalized_text)",
                )
                true
            }.getOrDefault(false)
            if (fts5Plain) return MEM_FTS_5
        }

        val fts4Uni = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts4(" +
                    "mem_id, category, normalized_text, notindexed=mem_id, notindexed=category, tokenize=unicode61)",
            )
            true
        }.getOrDefault(false)
        if (fts4Uni) return MEM_FTS_4

        val fts4Ok = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts4(" +
                    "mem_id, category, normalized_text, notindexed=mem_id, notindexed=category)",
            )
            true
        }.getOrDefault(false)
        return if (fts4Ok) MEM_FTS_4 else MEM_FTS_NONE
    }

    override fun upsertMemory(item: MemoryItem) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // If an active row with a different ID shares this content_hash, clean its FTS row
            // before CONFLICT_REPLACE removes it on the unique partial index idx_memories_active_hash.
            if (item.active && memoryFtsMode != MEM_FTS_NONE) {
                db.rawQuery(
                    "SELECT id FROM memories WHERE active = 1 AND content_hash = ? AND id != ?",
                    arrayOf(item.contentHash, item.id),
                ).use { c ->
                    while (c.moveToNext()) {
                        val displacedId = c.getString(0) ?: continue
                        runCatching { db.delete("memories_fts", "mem_id = ?", arrayOf(displacedId)) }
                    }
                }
            }
            val cv = ContentValues().apply {
                put("id", item.id)
                put("category", item.category.wire)
                put("content", item.content)
                put("normalized_text", item.normalizedText)
                put("content_hash", item.contentHash)
                put("confidence", item.confidence)
                put("pinned", if (item.pinned) 1 else 0)
                put("source_chat_id", item.sourceChatId)
                put("created_at", item.createdAtMs)
                put("updated_at", item.updatedAtMs)
                put("last_used_at", item.lastUsedAtMs)
                put("use_count", item.useCount)
                put("active", if (item.active) 1 else 0)
                put("superseded_by", item.supersededBy)
            }
            db.insertWithOnConflict("memories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            syncMemoryFtsInTx(db, item)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun getMemoryById(id: String): MemoryItem? {
        val db = readableDatabase
        db.rawQuery("SELECT $MEM_COLUMNS FROM memories WHERE id = ? LIMIT 1", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) readMemoryRow(c) else null
        }
    }

    override fun findActiveMemoryByHash(contentHash: String): MemoryItem? {
        val db = readableDatabase
        db.rawQuery(
            "SELECT $MEM_COLUMNS FROM memories WHERE active = 1 AND content_hash = ? LIMIT 1",
            arrayOf(contentHash),
        ).use { c ->
            return if (c.moveToFirst()) readMemoryRow(c) else null
        }
    }

    override fun listActiveMemories(limit: Int): List<MemoryItem> {
        val db = readableDatabase
        val bounded = limit.coerceIn(1, MemoryRepository.MAX_ACTIVE_MEMORIES)
        val out = ArrayList<MemoryItem>()
        db.rawQuery(
            "SELECT $MEM_COLUMNS FROM memories WHERE active = 1 ORDER BY pinned DESC, updated_at DESC, id ASC LIMIT ?",
            arrayOf(bounded.toString()),
        ).use { c ->
            while (c.moveToNext()) out += readMemoryRow(c)
        }
        return out
    }

    override fun searchMemoriesFts(ftsQuery: String, rawQuery: String, limit: Int): List<FtsMemoryHit> {
        val db = readableDatabase
        val bounded = limit.coerceIn(1, 50)
        if (memoryFtsMode == MEM_FTS_5 && ftsQuery.isNotBlank()) {
            var shouldDowngradeToFts4 = false
            val ftsHits = runCatching {
                val out = ArrayList<FtsMemoryHit>(bounded)
                db.rawQuery(
                    """
                    SELECT $MEM_COLUMNS_PREFIXED, bm25(memories_fts) AS rank_score
                    FROM memories_fts f
                    JOIN memories m ON m.id = f.mem_id
                    WHERE m.active = 1 AND memories_fts MATCH ?
                    ORDER BY rank_score ASC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(ftsQuery, bounded.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        out += FtsMemoryHit(item = readMemoryRow(c), bm25Raw = c.getDouble(14))
                    }
                }
                out
            }.onFailure { err ->
                if (isBm25UnsupportedError(err)) {
                    shouldDowngradeToFts4 = true
                }
            }.getOrNull()
            if (ftsHits != null) return ftsHits
            if (shouldDowngradeToFts4) {
                memoryFtsMode = MEM_FTS_4
            }
        }

        if (memoryFtsMode == MEM_FTS_4 && ftsQuery.isNotBlank()) {
            val fts4Hits = runCatching {
                val out = ArrayList<FtsMemoryHit>(bounded)
                db.rawQuery(
                    """
                    SELECT $MEM_COLUMNS_PREFIXED
                    FROM memories_fts f
                    JOIN memories m ON m.id = f.mem_id
                    WHERE m.active = 1 AND memories_fts MATCH ?
                    ORDER BY m.pinned DESC, m.updated_at DESC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(ftsQuery, bounded.toString()),
                ).use { c ->
                    var rank = 0
                    while (c.moveToNext()) {
                        rank++
                        out += FtsMemoryHit(item = readMemoryRow(c), bm25Raw = -(1.0 / rank))
                    }
                }
                out
            }.getOrNull()
            if (fts4Hits != null) return fts4Hits
        }

        // Safe LIKE fallback when FTS table is unavailable
        val tokens = ArabicTextNormalizer.tokenize(rawQuery).take(5)
        if (tokens.isEmpty()) return emptyList()
        val whereClause = tokens.joinToString(" OR ") { "normalized_text LIKE ?" }
        val args = tokens.map { "%$it%" }.toTypedArray() + bounded.toString()
        val out = ArrayList<FtsMemoryHit>(bounded)
        db.rawQuery(
            "SELECT $MEM_COLUMNS FROM memories WHERE active = 1 AND ($whereClause) ORDER BY pinned DESC, updated_at DESC LIMIT ?",
            args,
        ).use { c ->
            var rank = 0
            while (c.moveToNext()) {
                rank++
                out += FtsMemoryHit(item = readMemoryRow(c), bm25Raw = -(1.0 / rank))
            }
        }
        return out
    }

    override fun softInvalidateMemory(id: String, supersededBy: String, nowMs: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("active", 0)
                put("superseded_by", supersededBy)
                put("updated_at", nowMs)
            }
            db.update("memories", cv, "id = ?", arrayOf(id))
            if (memoryFtsMode != MEM_FTS_NONE) {
                runCatching { db.delete("memories_fts", "mem_id = ?", arrayOf(id)) }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun reactivateMemory(id: String, nowMs: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = getMemoryById(id)
            if (existing != null) {
                val activeConflict = findActiveMemoryByHash(existing.contentHash)
                if (activeConflict != null && activeConflict.id != existing.id) {
                    // Another active memory already holds this content_hash; avoid SQLiteConstraintException
                    // on idx_memories_active_hash while ensuring FTS stays synced with the active row.
                    syncMemoryFtsInTx(db, activeConflict)
                } else {
                    val cv = ContentValues().apply {
                        put("active", 1)
                        put("superseded_by", "")
                        put("updated_at", nowMs)
                    }
                    db.update("memories", cv, "id = ?", arrayOf(id))
                    syncMemoryFtsInTx(db, existing.copy(active = true, supersededBy = "", updatedAtMs = nowMs))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun markMemoriesUsed(ids: List<String>, nowMs: Long) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val stmt = db.compileStatement(
                "UPDATE memories SET use_count = use_count + 1, last_used_at = ? WHERE id = ? AND active = 1",
            )
            try {
                for (id in ids) {
                    stmt.clearBindings()
                    stmt.bindLong(1, nowMs)
                    stmt.bindString(2, id)
                    stmt.executeUpdateDelete()
                }
            } finally {
                runCatching { stmt.close() }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun deleteMemoryPermanently(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (memoryFtsMode != MEM_FTS_NONE) {
                runCatching { db.delete("memories_fts", "mem_id = ?", arrayOf(id)) }
            }
            db.delete("memories", "id = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun clearAllMemories() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (memoryFtsMode != MEM_FTS_NONE) {
                runCatching { db.delete("memories_fts", null, null) }
            }
            db.delete("memories", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun pruneActiveMemoriesToCap(maxActive: Int) {
        val db = writableDatabase
        val count = db.rawQuery("SELECT COUNT(*) FROM memories WHERE active = 1", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
        val overflow = count - maxActive
        if (overflow <= 0) return
        val victims = ArrayList<String>(overflow)
        db.rawQuery(
            "SELECT id FROM memories WHERE active = 1 AND pinned = 0 ORDER BY last_used_at ASC, use_count ASC, created_at ASC LIMIT ?",
            arrayOf(overflow.toString()),
        ).use { c ->
            while (c.moveToNext()) victims += c.getString(0)
        }
        if (victims.isEmpty()) return
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val updateStmt = db.compileStatement(
                "UPDATE memories SET active = 0, superseded_by = ?, updated_at = ? WHERE id = ?",
            )
            val ftsDelStmt = if (memoryFtsMode != MEM_FTS_NONE) {
                runCatching { db.compileStatement("DELETE FROM memories_fts WHERE mem_id = ?") }.getOrNull()
            } else {
                null
            }
            try {
                for (vid in victims) {
                    updateStmt.clearBindings()
                    updateStmt.bindString(1, "cap_prune")
                    updateStmt.bindLong(2, now)
                    updateStmt.bindString(3, vid)
                    updateStmt.executeUpdateDelete()
                    if (ftsDelStmt != null) {
                        runCatching {
                            ftsDelStmt.clearBindings()
                            ftsDelStmt.bindString(1, vid)
                            ftsDelStmt.executeUpdateDelete()
                        }
                    }
                }
            } finally {
                runCatching { updateStmt.close() }
                runCatching { ftsDelStmt?.close() }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun syncMemoryFtsInTx(db: SQLiteDatabase, item: MemoryItem) {
        if (memoryFtsMode == MEM_FTS_NONE) return
        runCatching {
            db.delete("memories_fts", "mem_id = ?", arrayOf(item.id))
            if (item.active && item.normalizedText.isNotBlank()) {
                val ftsCv = ContentValues().apply {
                    put("mem_id", item.id)
                    put("category", item.category.wire)
                    put("normalized_text", item.normalizedText)
                }
                db.insert("memories_fts", null, ftsCv)
            }
        }.onFailure {
            memoryFtsMode = MEM_FTS_NONE
        }
    }

    private fun readMemoryRow(c: Cursor): MemoryItem = MemoryItem(
        id = c.getString(0),
        category = MemoryCategory.fromWire(c.getString(1) ?: "FACT"),
        content = c.getString(2) ?: "",
        normalizedText = c.getString(3) ?: "",
        contentHash = c.getString(4) ?: "",
        confidence = c.getDouble(5),
        pinned = c.getInt(6) != 0,
        sourceChatId = c.getString(7) ?: "",
        createdAtMs = c.getLong(8),
        updatedAtMs = c.getLong(9),
        lastUsedAtMs = c.getLong(10),
        useCount = c.getInt(11),
        active = c.getInt(12) != 0,
        supersededBy = c.getString(13) ?: "",
    )

    // ---- On-Device Bilingual Large-Document Chunk Index (DB_VERSION = 5) ----

    private fun ensureDocChunksSchema(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS doc_chunks (
                id TEXT PRIMARY KEY,
                conv_id TEXT NOT NULL,
                doc_id TEXT NOT NULL,
                doc_name TEXT NOT NULL,
                chunk_index INTEGER NOT NULL,
                section_label TEXT NOT NULL DEFAULT '',
                text TEXT NOT NULL,
                normalized_text TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(IDX_DOC_CHUNKS_CONV)
        db.execSQL(IDX_DOC_CHUNKS_CONV_CREATED)
        docChunksFtsMode = ensureDocChunksFtsTable(db)
    }

    private fun ensureDocChunksFtsTable(db: SQLiteDatabase): Int {
        if (isFts5Supported(db)) {
            val fts5Diag = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS doc_chunks_fts USING fts5(" +
                        "chunk_id UNINDEXED, conv_id UNINDEXED, normalized_text, tokenize='unicode61 remove_diacritics 2')",
                )
                true
            }.getOrDefault(false)
            if (fts5Diag) return MEM_FTS_5

            val fts5Plain = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS doc_chunks_fts USING fts5(" +
                        "chunk_id UNINDEXED, conv_id UNINDEXED, normalized_text)",
                )
                true
            }.getOrDefault(false)
            if (fts5Plain) return MEM_FTS_5
        }

        val fts4Uni = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS doc_chunks_fts USING fts4(" +
                    "chunk_id, conv_id, normalized_text, notindexed=chunk_id, notindexed=conv_id, tokenize=unicode61)",
            )
            true
        }.getOrDefault(false)
        if (fts4Uni) return MEM_FTS_4

        val fts4Ok = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS doc_chunks_fts USING fts4(" +
                    "chunk_id, conv_id, normalized_text, notindexed=chunk_id, notindexed=conv_id)",
            )
            true
        }.getOrDefault(false)
        return if (fts4Ok) MEM_FTS_4 else MEM_FTS_NONE
    }

    override fun insertDocumentChunks(chunks: List<DocumentChunk>) {
        if (chunks.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (c in chunks) {
                val cv = ContentValues().apply {
                    put("id", c.id)
                    put("conv_id", c.convId)
                    put("doc_id", c.docId)
                    put("doc_name", c.docName)
                    put("chunk_index", c.chunkIndex)
                    put("section_label", c.sectionLabel)
                    put("text", c.text)
                    put("normalized_text", c.normalizedText)
                    put("created_at", c.createdAtMs)
                }
                db.insertWithOnConflict("doc_chunks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                if (docChunksFtsMode != MEM_FTS_NONE) {
                    runCatching {
                        db.delete("doc_chunks_fts", "chunk_id = ?", arrayOf(c.id))
                        val ftsCv = ContentValues().apply {
                            put("chunk_id", c.id)
                            put("conv_id", c.convId)
                            put("normalized_text", c.normalizedText)
                        }
                        db.insert("doc_chunks_fts", null, ftsCv)
                    }.onFailure {
                        docChunksFtsMode = MEM_FTS_NONE
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun listDocumentChunks(convId: String, limit: Int): List<DocumentChunk> {
        if (convId.isBlank()) return emptyList()
        val db = readableDatabase
        val out = ArrayList<DocumentChunk>()
        db.rawQuery(
            "SELECT $DOC_CHUNK_COLUMNS FROM doc_chunks WHERE conv_id = ? ORDER BY created_at ASC, chunk_index ASC LIMIT ?",
            arrayOf(convId, limit.coerceIn(1, 1000).toString()),
        ).use { c ->
            while (c.moveToNext()) out += readDocChunkRow(c)
        }
        return out
    }

    override fun hasDocumentChunks(convId: String): Boolean {
        if (convId.isBlank()) return false
        val db = readableDatabase
        return runCatching {
            db.rawQuery("SELECT 1 FROM doc_chunks WHERE conv_id = ? LIMIT 1", arrayOf(convId)).use { c ->
                c.moveToFirst()
            }
        }.getOrDefault(false)
    }

    override fun searchDocumentChunks(
        convId: String,
        ftsQuery: String,
        rawQuery: String,
        limit: Int,
    ): List<ScoredDocumentChunk> {
        if (convId.isBlank()) return emptyList()
        val db = readableDatabase
        val bounded = limit.coerceIn(1, 50)

        if (docChunksFtsMode == MEM_FTS_5 && ftsQuery.isNotBlank()) {
            var shouldDowngradeToFts4 = false
            val hits = runCatching {
                val out = ArrayList<ScoredDocumentChunk>(bounded)
                db.rawQuery(
                    """
                    SELECT $DOC_CHUNK_COLUMNS_PREFIXED, bm25(doc_chunks_fts) AS rank_score
                    FROM doc_chunks_fts f
                    JOIN doc_chunks d ON d.id = f.chunk_id
                    WHERE d.conv_id = ? AND doc_chunks_fts MATCH ?
                    ORDER BY rank_score ASC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(convId, ftsQuery, bounded.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        out += ScoredDocumentChunk(chunk = readDocChunkRow(c), score = -c.getDouble(9))
                    }
                }
                out
            }.onFailure { err ->
                if (isBm25UnsupportedError(err)) {
                    shouldDowngradeToFts4 = true
                }
            }.getOrNull()
            if (hits != null && hits.isNotEmpty()) return hits
            if (shouldDowngradeToFts4) {
                docChunksFtsMode = MEM_FTS_4
            }
        }

        if (docChunksFtsMode == MEM_FTS_4 && ftsQuery.isNotBlank()) {
            val hits = runCatching {
                val out = ArrayList<ScoredDocumentChunk>(bounded)
                db.rawQuery(
                    """
                    SELECT $DOC_CHUNK_COLUMNS_PREFIXED
                    FROM doc_chunks_fts f
                    JOIN doc_chunks d ON d.id = f.chunk_id
                    WHERE d.conv_id = ? AND doc_chunks_fts MATCH ?
                    ORDER BY d.chunk_index ASC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(convId, ftsQuery, bounded.toString()),
                ).use { c ->
                    var rank = 0
                    while (c.moveToNext()) {
                        out += ScoredDocumentChunk(chunk = readDocChunkRow(c), score = 1.0 / (++rank))
                    }
                }
                out
            }.getOrNull()
            if (hits != null && hits.isNotEmpty()) return hits
        }

        // Safe LIKE + bilingual Jaccard fallback when FTS unavailable or query contains rare terms
        val all = listDocumentChunks(convId, limit = 500)
        if (all.isEmpty()) return emptyList()
        val tokens = ArabicTextNormalizer.tokenize(rawQuery)
        if (tokens.isEmpty()) return all.take(bounded).mapIndexed { i, ch -> ScoredDocumentChunk(ch, 1.0 / (i + 1)) }
        return all.mapNotNull { ch ->
            val sim = ArabicTextNormalizer.jaccardSimilarity(rawQuery, ch.text)
            if (sim > 0.0) ScoredDocumentChunk(ch, sim) else null
        }.sortedByDescending { it.score }.take(bounded)
    }

    override fun deleteDocumentChunksForConversation(convId: String) {
        if (convId.isBlank()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (docChunksFtsMode != MEM_FTS_NONE) {
                runCatching { db.delete("doc_chunks_fts", "conv_id = ?", arrayOf(convId)) }
            }
            db.delete("doc_chunks", "conv_id = ?", arrayOf(convId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun clearAllDocumentChunks() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (docChunksFtsMode != MEM_FTS_NONE) {
                runCatching { db.delete("doc_chunks_fts", null, null) }
            }
            db.delete("doc_chunks", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun readDocChunkRow(c: Cursor): DocumentChunk = DocumentChunk(
        id = c.getString(0),
        convId = c.getString(1) ?: "",
        docId = c.getString(2) ?: "",
        docName = c.getString(3) ?: "",
        chunkIndex = c.getInt(4),
        sectionLabel = c.getString(5) ?: "",
        text = c.getString(6) ?: "",
        normalizedText = c.getString(7) ?: "",
        createdAtMs = c.getLong(8),
    )

    private fun ensureFtsTable(db: SQLiteDatabase): Boolean {
        if (isFts5Supported(db)) {
            val fts5Diag = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(msg_id UNINDEXED, conv_id UNINDEXED, content, tokenize='unicode61 remove_diacritics 2')",
                )
                true
            }.getOrDefault(false)
            if (fts5Diag) return true

            val fts5Ok = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(msg_id UNINDEXED, conv_id UNINDEXED, content)",
                )
                true
            }.getOrDefault(false)
            if (fts5Ok) return true
        }
        val fts4Uni = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts4(msg_id, conv_id, content, notindexed=msg_id, notindexed=conv_id, tokenize=unicode61)",
            )
            true
        }.getOrDefault(false)
        if (fts4Uni) return true
        return runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts4(msg_id, conv_id, content, notindexed=msg_id, notindexed=conv_id)",
            )
            true
        }.getOrDefault(false)
    }

    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, columnDef: String) {
        val existing = HashSet<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1)
                if (!name.isNullOrBlank()) existing += name
            }
        }
        if (column !in existing) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $columnDef")
        }
    }

    private fun execPragmaSafe(db: SQLiteDatabase, pragma: String) {
        runCatching {
            db.rawQuery(pragma, null).use { it.moveToFirst() }
        }
    }

    companion object {
        const val DB_NAME = "harmony_chat_history.db"
        const val DB_VERSION = 6
        const val DEFAULT_PAGE_SIZE = 60

        /**
         * High-throughput local SQLite WAL PRAGMAs applied in [onConfigure] right after
         * `enableWriteAheadLogging()`:
         * - `synchronous=NORMAL`: WAL-safe reduced fsync latency
         * - `temp_store=MEMORY`: keep FTS/sort temp B-trees strictly in RAM
         * - `cache_size=-8192`: 8 MiB SQLite page cache
         * - `mmap_size=33554432`: 32 MiB zero-copy memory-mapped reads
         * - `busy_timeout=5000`: avoids transient `SQLITE_BUSY` under concurrent IO coroutines
         * - `journal_size_limit=16777216`: bounds WAL file growth cleanly at 16 MiB
         */
        val STARTUP_PRAGMAS: List<String> = listOf(
            "PRAGMA synchronous=NORMAL",
            "PRAGMA temp_store=MEMORY",
            "PRAGMA cache_size=-8192",
            "PRAGMA mmap_size=33554432",
            "PRAGMA busy_timeout=5000",
            "PRAGMA journal_size_limit=16777216",
        )

        internal const val IDX_MESSAGES_CONV_SEQ =
            "CREATE INDEX IF NOT EXISTS idx_messages_conv_seq ON messages(conv_id, seq)"
        internal const val IDX_MESSAGES_CONV_CREATED =
            "CREATE INDEX IF NOT EXISTS idx_messages_conv_created ON messages(conv_id, created_at DESC)"
        internal const val IDX_MESSAGES_MEDIA_REFS =
            "CREATE INDEX IF NOT EXISTS idx_messages_media_refs ON messages(conv_id) WHERE media_refs_json != '[]'"
        internal const val IDX_CONV_UPDATED =
            "CREATE INDEX IF NOT EXISTS idx_conv_updated ON conversations(updated_at DESC)"
        internal const val IDX_CONV_PINNED_UPDATED =
            "CREATE INDEX IF NOT EXISTS idx_conv_pinned_updated ON conversations(pinned DESC, updated_at DESC)"
        internal const val IDX_DOC_CHUNKS_CONV =
            "CREATE INDEX IF NOT EXISTS idx_doc_chunks_conv ON doc_chunks(conv_id, doc_id, chunk_index)"
        internal const val IDX_DOC_CHUNKS_CONV_CREATED =
            "CREATE INDEX IF NOT EXISTS idx_doc_chunks_conv_created ON doc_chunks(conv_id, created_at ASC, chunk_index ASC)"

        val SCHEMA_INDEX_STATEMENTS: List<String> = listOf(
            IDX_MESSAGES_CONV_SEQ,
            IDX_MESSAGES_CONV_CREATED,
            IDX_MESSAGES_MEDIA_REFS,
            IDX_CONV_UPDATED,
            IDX_CONV_PINNED_UPDATED,
            IDX_DOC_CHUNKS_CONV,
            IDX_DOC_CHUNKS_CONV_CREATED,
        )

        private const val SQL_UPSERT_MESSAGE =
            "INSERT OR REPLACE INTO messages(" +
                "id, conv_id, seq, role, content, reasoning, thinking_ms, " +
                "tool_calls_json, attachment_labels, media_refs_json, sources_json, agent_summary, " +
                "ttft_ms, tok_per_sec, prompt_tokens, completion_tokens, flagged, redacted, " +
                "flag_category, created_at, recalled_context" +
                ") VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

        internal const val MEM_FTS_5 = 5
        internal const val MEM_FTS_4 = 4
        internal const val MEM_FTS_NONE = 0

        private val USING_FTS5_RE = Regex("\\busing\\s+fts5\\b", RegexOption.IGNORE_CASE)
        private val USING_FTS4_RE = Regex("\\busing\\s+fts4\\b", RegexOption.IGNORE_CASE)
        private val USING_FTS3_RE = Regex("\\busing\\s+fts3\\b", RegexOption.IGNORE_CASE)

        /**
         * Pure JVM-testable `PRAGMA compile_options` parser checking whether the active SQLite
         * library compiled in FTS5 (`ENABLE_FTS5`), avoiding repetitive `no such module: fts5` logs
         * on stock Android framework SQLite.
         */
        internal fun hasFts5CompileOption(compileOptions: Collection<String>): Boolean =
            compileOptions.any { opt ->
                val norm = opt.trim().uppercase()
                norm == "ENABLE_FTS5" || norm == "SQLITE_ENABLE_FTS5"
            }

        /**
         * Pure JVM-testable `sqlite_master.sql` inspector identifying whether an existing virtual
         * FTS table uses FTS5, FTS4 (or FTS3), or is absent.
         */
        internal fun detectFtsModeFromTableSql(tableSql: String?): Int {
            if (tableSql.isNullOrBlank()) return MEM_FTS_NONE
            return when {
                USING_FTS5_RE.containsMatchIn(tableSql) -> MEM_FTS_5
                USING_FTS4_RE.containsMatchIn(tableSql) -> MEM_FTS_4
                USING_FTS3_RE.containsMatchIn(tableSql) -> MEM_FTS_4
                else -> MEM_FTS_NONE
            }
        }

        internal fun isBm25UnsupportedError(err: Throwable): Boolean {
            val msg = err.message.orEmpty().lowercase()
            return msg.contains("bm25") ||
                msg.contains("no such function") ||
                msg.contains("unable to use function") ||
                msg.contains("fts5")
        }

        private const val CONV_COLUMNS =
            "id, title, created_at, updated_at, model_profile, prompt_tokens, completion_tokens, " +
                "pinned, draft_text, compacted_summary, compacted_up_to_seq, memory_snapshot"

        private const val MSG_COLUMNS =
            "id, conv_id, seq, role, content, reasoning, thinking_ms, " +
                "tool_calls_json, attachment_labels, media_refs_json, sources_json, agent_summary, " +
                "ttft_ms, tok_per_sec, prompt_tokens, completion_tokens, flagged, redacted, flag_category, " +
                "created_at, recalled_context"

        private const val MEM_COLUMNS =
            "id, category, content, normalized_text, content_hash, confidence, pinned, " +
                "source_chat_id, created_at, updated_at, last_used_at, use_count, active, superseded_by"

        private const val MEM_COLUMNS_PREFIXED =
            "m.id, m.category, m.content, m.normalized_text, m.content_hash, m.confidence, m.pinned, " +
                "m.source_chat_id, m.created_at, m.updated_at, m.last_used_at, m.use_count, m.active, m.superseded_by"

        private const val DOC_CHUNK_COLUMNS =
            "id, conv_id, doc_id, doc_name, chunk_index, section_label, text, normalized_text, created_at"

        private const val DOC_CHUNK_COLUMNS_PREFIXED =
            "d.id, d.conv_id, d.doc_id, d.doc_name, d.chunk_index, d.section_label, d.text, d.normalized_text, d.created_at"

        private val FTS_TOKEN_RE = Regex("[\\p{L}\\p{N}_]+")
        private val FTS_RESERVED = setOf("AND", "OR", "NOT", "NEAR")

        /**
         * Sanitizes arbitrary user input into a safe FTS5/FTS4 prefix query (`token1* token2*`)
         * immune to punctuation, unbalanced quotes, or boolean operator syntax errors.
         */
        fun sanitizeFtsQuery(raw: String): String {
            val tokens = FTS_TOKEN_RE.findAll(raw)
                .map { it.value }
                .filter { it.isNotEmpty() && it.uppercase() !in FTS_RESERVED }
                .take(8)
                .map { "$it*" }
                .toList()
            return tokens.joinToString(" ")
        }

        fun autoTitleFromPrompt(prompt: String, attachmentLabels: List<String> = emptyList()): String {
            val cleaned = prompt
                .replace('\n', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isNotEmpty()) {
                return if (cleaned.length <= 48) cleaned else cleaned.take(45).trimEnd() + "…"
            }
            if (attachmentLabels.isNotEmpty()) {
                return "Media: ${attachmentLabels.first()}"
            }
            return "New Chat"
        }

        fun dateBucketLabel(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
            val dayMs = 24L * 60L * 60L * 1000L
            val diff = (nowMs - timestampMs).coerceAtLeast(0L)
            return when {
                diff < dayMs -> "Today"
                diff < 2L * dayMs -> "Yesterday"
                diff < 7L * dayMs -> "Previous 7 Days"
                else -> "Older"
            }
        }

        fun groupByDateBucket(
            conversations: List<ConversationSummary>,
            nowMs: Long = System.currentTimeMillis(),
        ): List<Pair<String, List<ConversationSummary>>> {
            val pinned = conversations.filter { it.pinned }.sortedByDescending { it.updatedAtMs }
            val unpinned = conversations.filterNot { it.pinned }
            val order = listOf("Today", "Yesterday", "Previous 7 Days", "Older")
            val grouped = unpinned.groupBy { dateBucketLabel(it.updatedAtMs, nowMs) }
            val out = mutableListOf<Pair<String, List<ConversationSummary>>>()
            if (pinned.isNotEmpty()) {
                out += "Pinned" to pinned
            }
            for (label in order) {
                val list = grouped[label]
                if (!list.isNullOrEmpty()) {
                    out += label to list
                }
            }
            return out
        }

        fun encodeToolCallsJson(toolCalls: List<ToolCallRecord>): String {
            val arr = JSONArray()
            for (tc in toolCalls) {
                arr.put(
                    JSONObject().apply {
                        put("index", tc.index)
                        put("id", tc.id)
                        put("name", tc.name)
                        put("arguments", tc.arguments)
                    },
                )
            }
            return arr.toString()
        }

        fun decodeToolCallsJson(raw: String): List<ToolCallRecord> {
            return try {
                val arr = JSONArray(raw)
                List(arr.length()) { i ->
                    val o = arr.getJSONObject(i)
                    ToolCallRecord(
                        index = o.optInt("index", i),
                        id = o.optString("id", ""),
                        name = o.optString("name", ""),
                        arguments = o.optString("arguments", ""),
                    )
                }
            } catch (_: Throwable) {
                emptyList()
            }
        }

        fun encodeStringListJson(items: List<String>): String {
            val arr = JSONArray()
            items.forEach { arr.put(it) }
            return arr.toString()
        }

        fun decodeStringListJson(raw: String): List<String> {
            return try {
                val arr = JSONArray(raw)
                List(arr.length()) { i -> arr.optString(i, "") }.filter { it.isNotBlank() }
            } catch (_: Throwable) {
                emptyList()
            }
        }

        fun encodeSourcesJson(sources: List<WebSource>): String {
            val arr = JSONArray()
            for (s in sources) {
                arr.put(
                    JSONObject().apply {
                        put("index", s.index)
                        put("title", s.title)
                        put("url", s.url)
                        put("domain", s.domain)
                        put("snippet", s.snippet)
                        put("extracted_text", s.extractedText.take(1200))
                        if (s.provider.isNotBlank()) put("provider", s.provider)
                    },
                )
            }
            return arr.toString()
        }

        fun decodeSourcesJson(raw: String): List<WebSource> {
            return try {
                val arr = JSONArray(raw)
                List(arr.length()) { i ->
                    val o = arr.getJSONObject(i)
                    WebSource(
                        index = o.optInt("index", i + 1),
                        title = o.optString("title", ""),
                        url = o.optString("url", ""),
                        domain = o.optString("domain", ""),
                        snippet = o.optString("snippet", ""),
                        extractedText = o.optString("extracted_text", ""),
                        provider = o.optString("provider", ""),
                    )
                }.filter { it.url.isNotBlank() }
            } catch (_: Throwable) {
                emptyList()
            }
        }

        fun exportConversationMarkdown(
            title: String,
            modelProfile: String,
            messages: List<StoredMessage>,
        ): String {
            return buildString {
                appendLine("# ${title.ifBlank { "Harmony Chat" }}")
                if (modelProfile.isNotBlank()) {
                    appendLine("_Model: $modelProfile — Exported locally from Harmony: Chat with Qwen4_")
                }
                appendLine()
                for (m in messages) {
                    val speaker = if (m.role == "user") "## User" else "## Qwen4"
                    appendLine(speaker)
                    if (m.attachmentLabels.isNotEmpty()) {
                        appendLine("_Attachments: ${m.attachmentLabels.joinToString(", ")}_")
                        appendLine()
                    }
                    if (m.redacted) {
                        appendLine("_[Output flagged & hidden locally: ${m.flagCategory}]_")
                        appendLine()
                        continue
                    }
                    if (m.reasoning.isNotBlank()) {
                        val sec = String.format(Locale.US, "%.1fs", m.thinkingMs / 1000.0)
                        appendLine("<details><summary>Thought for $sec</summary>")
                        appendLine()
                        appendLine(m.reasoning)
                        appendLine()
                        appendLine("</details>")
                        appendLine()
                    }
                    if (m.toolCalls.isNotEmpty()) {
                        for (tc in m.toolCalls) {
                            appendLine("```json")
                            appendLine("// tool_call: ${tc.name}")
                            appendLine(ToolCallFormatter.formatSafe(tc.arguments).text)
                            appendLine("```")
                        }
                        appendLine()
                    }
                    appendLine(m.content)
                    appendLine()
                }
            }
        }
    }
}
