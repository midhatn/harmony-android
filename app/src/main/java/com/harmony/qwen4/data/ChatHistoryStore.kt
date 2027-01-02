// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import android.os.Build
import android.system.Os
import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.ln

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
    val generatedImageRefs: List<String> = emptyList(),
    val generatedImageAspect: String = "1:1",
    val harmonizedArabicText: String = "",
    val harmonizedArabicPresetWire: String = "",
    val officeArtifactPaths: List<String> = emptyList(),
    val interrupted: Boolean = false,
)

/**
 * Pro-grade zero-bloat local Android `SQLiteOpenHelper` chat history store (`DB_VERSION = 7`):
 * - WAL mode + `PRAGMA synchronous=NORMAL`, `temp_store=MEMORY`, `cache_size=-8192`
 * - FTS5 (when compiled in) or external-content FTS4 (`content="messages"`, O(log N) `docid` deletes,
 *   zero `*_fts_content` text duplication) + safe LIKE fallback
 * - `> 512 KiB` app-private gzip overflow files (`files/overflow/<msg_id>_<col>.txt.gz`, `0600`) +
 *   `SQLiteBlobTooBigException` `SUBSTR` chunk recovery so no row can ever brick a conversation
 * - Full persistence of generated image refs, Arabic typography metadata, and office artifact paths
 * - O(1) incremental message upserts + windowed pagination (`loadRecentMessages` / `loadMessagesBefore`)
 */
class ChatHistoryStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    MemoryStoreBackend,
    DocumentChunkStoreBackend {

    private val overflowDir: File = File(context.applicationContext.filesDir, OVERFLOW_DIR_NAME)

    @Volatile
    private var fts5SupportedCached: Boolean? = null

    @Volatile
    private var ftsReady: Boolean = true

    @Volatile
    private var messagesFtsExternal: Boolean = false

    @Volatile
    private var memoryFtsMode: Int = MEM_FTS_5 // 5 = FTS5, 4 = FTS4, 0 = LIKE fallback

    @Volatile
    private var memoriesFtsExternal: Boolean = false

    @Volatile
    private var docChunksFtsMode: Int = MEM_FTS_5 // 5 = FTS5, 4 = FTS4, 0 = LIKE fallback

    @Volatile
    private var docChunksFtsExternal: Boolean = false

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
                recalled_context TEXT NOT NULL DEFAULT '',
                generated_media_json TEXT NOT NULL DEFAULT '',
                est_tokens INTEGER NOT NULL DEFAULT 0,
                interrupted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL(IDX_MESSAGES_CONV_SEQ)
        db.execSQL(IDX_MESSAGES_CONV_CREATED)
        db.execSQL(IDX_MESSAGES_MEDIA_REFS)
        db.execSQL(IDX_MESSAGES_GENERATED_MEDIA)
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
            val msgSql = tableSqlByName["messages_fts"]
            val memSql = tableSqlByName["memories_fts"]
            val docSql = tableSqlByName["doc_chunks_fts"]
            ftsReady = detectFtsModeFromTableSql(msgSql) != MEM_FTS_NONE
            messagesFtsExternal = isExternalContentFtsSql(msgSql)
            memoryFtsMode = detectFtsModeFromTableSql(memSql)
            memoriesFtsExternal = isExternalContentFtsSql(memSql)
            docChunksFtsMode = detectFtsModeFromTableSql(docSql)
            docChunksFtsExternal = isExternalContentFtsSql(docSql)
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
                repopulateMessagesFts(db)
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
        if (oldVersion < 7) {
            addColumnIfMissing(db, "messages", "generated_media_json", "TEXT NOT NULL DEFAULT ''")
            // Upgrade idx_messages_media_refs to a covering partial index + add covering idx_messages_generated_media
            runCatching { db.execSQL("DROP INDEX IF EXISTS idx_messages_media_refs") }
            db.execSQL(IDX_MESSAGES_MEDIA_REFS)
            db.execSQL(IDX_MESSAGES_GENERATED_MEDIA)
            // Migrate legacy content-duplicating FTS4 tables to zero-bloat external-content FTS4
            upgradeLegacyFts4TablesToExternalContent(db)
        }
        if (oldVersion < 8) {
            // [P0-1] Re-normalize stored memories & doc_chunks with underscore-free "grx" trigrams
            // and rebuild FTS4/FTS5 virtual tables so Android SQLite unicode61 never splits trigrams.
            reindexNormalizedTextAndFtsForGrx(db)
        }
        if (oldVersion < 9) {
            addColumnIfMissing(db, "messages", "est_tokens", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "messages", "interrupted", "INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun reindexNormalizedTextAndFtsForGrx(db: SQLiteDatabase) {
        val sqlByName = HashMap<String, String>()
        runCatching {
            db.rawQuery(
                "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name IN ('memories_fts', 'doc_chunks_fts')",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    sqlByName[name] = c.getString(1) ?: ""
                }
            }
        }
        val memSql = sqlByName["memories_fts"]
        val docSql = sqlByName["doc_chunks_fts"]
        memoryFtsMode = detectFtsModeFromTableSql(memSql)
        memoriesFtsExternal = isExternalContentFtsSql(memSql)
        docChunksFtsMode = detectFtsModeFromTableSql(docSql)
        docChunksFtsExternal = isExternalContentFtsSql(docSql)

        // 1. Recompute normalized_text for doc_chunks
        runCatching {
            val updates = ArrayList<Pair<String, String>>()
            db.rawQuery("SELECT id, text FROM doc_chunks", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val text = c.getString(1) ?: ""
                    updates += id to ArabicTextNormalizer.buildIndexDocument(text)
                }
            }
            if (updates.isNotEmpty()) {
                val stmt = db.compileStatement("UPDATE doc_chunks SET normalized_text = ? WHERE id = ?")
                try {
                    for ((id, norm) in updates) {
                        stmt.clearBindings()
                        stmt.bindString(1, norm)
                        stmt.bindString(2, id)
                        stmt.executeUpdateDelete()
                    }
                } finally {
                    runCatching { stmt.close() }
                }
            }
            if (docChunksFtsMode != MEM_FTS_NONE) {
                if (docChunksFtsExternal) {
                    db.execSQL("INSERT INTO doc_chunks_fts(doc_chunks_fts) VALUES('rebuild')")
                } else {
                    db.execSQL("DELETE FROM doc_chunks_fts")
                    db.execSQL(
                        "INSERT INTO doc_chunks_fts(chunk_id, conv_id, normalized_text) " +
                            "SELECT id, conv_id, normalized_text FROM doc_chunks WHERE normalized_text != ''",
                    )
                }
            }
        }

        // 2. Recompute normalized_text for memories
        runCatching {
            val updates = ArrayList<Pair<String, String>>()
            db.rawQuery("SELECT id, content FROM memories", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val content = c.getString(1) ?: ""
                    updates += id to ArabicTextNormalizer.buildIndexDocument(content)
                }
            }
            if (updates.isNotEmpty()) {
                val stmt = db.compileStatement("UPDATE memories SET normalized_text = ? WHERE id = ?")
                try {
                    for ((id, norm) in updates) {
                        stmt.clearBindings()
                        stmt.bindString(1, norm)
                        stmt.bindString(2, id)
                        stmt.executeUpdateDelete()
                    }
                } finally {
                    runCatching { stmt.close() }
                }
            }
            if (memoryFtsMode != MEM_FTS_NONE) {
                if (memoriesFtsExternal) {
                    db.execSQL("INSERT INTO memories_fts(memories_fts) VALUES('rebuild')")
                    db.execSQL(
                        "DELETE FROM memories_fts WHERE docid IN (" +
                            "SELECT rowid FROM memories WHERE active = 0 OR normalized_text = ''" +
                            ")",
                    )
                } else {
                    db.execSQL("DELETE FROM memories_fts")
                    db.execSQL(
                        "INSERT INTO memories_fts(mem_id, category, normalized_text) " +
                            "SELECT id, category, normalized_text FROM memories WHERE active = 1 AND normalized_text != ''",
                    )
                }
            }
        }
    }

    private fun repopulateMessagesFts(db: SQLiteDatabase) {
        runCatching {
            if (messagesFtsExternal) {
                db.execSQL("INSERT INTO messages_fts(messages_fts) VALUES('rebuild')")
                // Remove redacted or overflow-sentinel rows so external-content FTS matches active searchable messages
                db.execSQL(
                    "DELETE FROM messages_fts WHERE docid IN (" +
                        "SELECT rowid FROM messages WHERE redacted != 0 OR content = '' OR content LIKE '$OVERFLOW_SENTINEL_PREFIX%'" +
                        ")",
                )
            } else {
                db.execSQL("DELETE FROM messages_fts")
                db.execSQL(
                    "INSERT INTO messages_fts(msg_id, conv_id, content) " +
                        "SELECT id, conv_id, content FROM messages " +
                        "WHERE redacted = 0 AND content != '' AND content NOT LIKE '$OVERFLOW_SENTINEL_PREFIX%'",
                )
            }
        }.onFailure {
            ftsReady = false
        }
    }

    private fun upgradeLegacyFts4TablesToExternalContent(db: SQLiteDatabase) {
        val sqlByName = HashMap<String, String>()
        runCatching {
            db.rawQuery(
                "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name IN ('messages_fts', 'memories_fts', 'doc_chunks_fts')",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    sqlByName[name] = c.getString(1) ?: ""
                }
            }
        }
        val msgSql = sqlByName["messages_fts"]
        if (detectFtsModeFromTableSql(msgSql) == MEM_FTS_4 && !isExternalContentFtsSql(msgSql)) {
            runCatching {
                db.execSQL("DROP TABLE IF EXISTS messages_fts")
                ftsReady = ensureFtsTable(db)
                if (ftsReady && messagesFtsExternal) {
                    db.execSQL(
                        "INSERT INTO messages_fts(docid, content) " +
                            "SELECT rowid, content FROM messages " +
                            "WHERE redacted = 0 AND content != '' AND content NOT LIKE '$OVERFLOW_SENTINEL_PREFIX%'",
                    )
                }
            }.onFailure {
                ftsReady = false
            }
        }
        val memSql = sqlByName["memories_fts"]
        if (detectFtsModeFromTableSql(memSql) == MEM_FTS_4 && !isExternalContentFtsSql(memSql)) {
            runCatching {
                db.execSQL("DROP TABLE IF EXISTS memories_fts")
                memoryFtsMode = ensureMemoriesFtsTable(db)
                if (memoryFtsMode == MEM_FTS_4 && memoriesFtsExternal) {
                    db.execSQL(
                        "INSERT INTO memories_fts(docid, normalized_text) " +
                            "SELECT rowid, normalized_text FROM memories WHERE active = 1 AND normalized_text != ''",
                    )
                }
            }.onFailure {
                memoryFtsMode = MEM_FTS_NONE
            }
        }
        val docSql = sqlByName["doc_chunks_fts"]
        if (detectFtsModeFromTableSql(docSql) == MEM_FTS_4 && !isExternalContentFtsSql(docSql)) {
            runCatching {
                db.execSQL("DROP TABLE IF EXISTS doc_chunks_fts")
                docChunksFtsMode = ensureDocChunksFtsTable(db)
                if (docChunksFtsMode == MEM_FTS_4 && docChunksFtsExternal) {
                    db.execSQL(
                        "INSERT INTO doc_chunks_fts(docid, normalized_text) " +
                            "SELECT rowid, normalized_text FROM doc_chunks WHERE normalized_text != ''",
                    )
                }
            }.onFailure {
                docChunksFtsMode = MEM_FTS_NONE
            }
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
     * Deletes a single message row by ID (used to prune orphaned empty ghost assistant rows on load `[P1-3]`).
     */
    fun deleteMessageById(msgId: String) {
        if (msgId.isBlank()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (ftsReady) {
                runCatching {
                    if (messagesFtsExternal) {
                        val rowId = findIndexedMessageRowId(db, msgId)
                        if (rowId != null) {
                            db.execSQL("DELETE FROM messages_fts WHERE docid = ?", arrayOf<Any>(rowId))
                        }
                    } else {
                        db.delete("messages_fts", "msg_id = ?", arrayOf(msgId))
                    }
                }.onFailure { ftsReady = false }
            }
            db.delete("messages", "id = ?", arrayOf(msgId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        deleteOverflowFilesForMessage(overflowDir, msgId)
    }

    /**
     * Deletes messages at or after `fromSeq` (used on edit-resend / regenerate without rewriting older rows).
     */
    fun deleteMessagesFromSeq(convId: String, fromSeq: Int) {
        val db = writableDatabase
        val removedIds = ArrayList<String>()
        db.beginTransaction()
        try {
            db.rawQuery(
                "SELECT id FROM messages WHERE conv_id = ? AND seq >= ?",
                arrayOf(convId, fromSeq.toString()),
            ).use { c ->
                while (c.moveToNext()) c.getString(0)?.let { removedIds += it }
            }
            if (ftsReady) {
                runCatching {
                    if (messagesFtsExternal) {
                        db.execSQL(
                            "DELETE FROM messages_fts WHERE docid IN (" +
                                "SELECT rowid FROM messages WHERE conv_id = ? AND seq >= ? " +
                                "AND redacted = 0 AND content != '' AND content NOT LIKE '$OVERFLOW_SENTINEL_PREFIX%'" +
                                ")",
                            arrayOf<Any>(convId, fromSeq),
                        )
                    } else {
                        db.execSQL(
                            "DELETE FROM messages_fts WHERE msg_id IN (SELECT id FROM messages WHERE conv_id = ? AND seq >= ?)",
                            arrayOf<Any>(convId, fromSeq),
                        )
                    }
                }.onFailure { ftsReady = false }
            }
            db.delete("messages", "conv_id = ? AND seq >= ?", arrayOf(convId, fromSeq.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        for (id in removedIds) {
            deleteOverflowFilesForMessage(overflowDir, id)
        }
    }

    fun replaceConversationMessages(convId: String, messages: List<StoredMessage>) {
        val db = writableDatabase
        val oldIds = HashSet<String>()
        val normalized = messages.mapIndexed { idx, m ->
            val seq = if (m.seq >= 0) m.seq else idx
            m.copy(convId = convId, seq = seq)
        }
        val keptIds = normalized.mapTo(HashSet(normalized.size)) { it.id }
        db.beginTransaction()
        try {
            db.rawQuery("SELECT id FROM messages WHERE conv_id = ?", arrayOf(convId)).use { c ->
                while (c.moveToNext()) c.getString(0)?.let { oldIds += it }
            }
            if (ftsReady) {
                runCatching {
                    if (messagesFtsExternal) {
                        db.execSQL(
                            "DELETE FROM messages_fts WHERE docid IN (" +
                                "SELECT rowid FROM messages WHERE conv_id = ? " +
                                "AND redacted = 0 AND content != '' AND content NOT LIKE '$OVERFLOW_SENTINEL_PREFIX%'" +
                                ")",
                            arrayOf<Any>(convId),
                        )
                    } else {
                        db.delete("messages_fts", "conv_id = ?", arrayOf(convId))
                    }
                }.onFailure { ftsReady = false }
            }
            db.delete("messages", "conv_id = ?", arrayOf(convId))
            upsertMessageBatchInTx(db, normalized)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        for (id in oldIds) {
            if (id !in keptIds) {
                deleteOverflowFilesForMessage(overflowDir, id)
            }
        }
    }

    @Immutable
    data class ConversationWindow(
        val summary: ConversationSummary?,
        val totalMessages: Int,
        val recentMessages: List<StoredMessage>,
        val fullContextTokens: Int = -1,
        val corruptRowsSkipped: Int = 0,
    )

    @Immutable
    data class GeneratedMediaMeta(
        val generatedImageRefs: List<String> = emptyList(),
        val generatedImageAspect: String = "1:1",
        val harmonizedArabicText: String = "",
        val harmonizedArabicPresetWire: String = "",
        val officeArtifactPaths: List<String> = emptyList(),
    )

    /**
     * Loads conversation metadata, exact message count, and the latest `limit` messages inside a
     * single read-only WAL snapshot transaction for fast instant chat-history switching.
     * Catches [SQLiteBlobTooBigException] and recovers oversized legacy rows via `SUBSTR` slicing.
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

            val corruptCounter = IntArray(1)
            val recent = loadMessagesWithBlobRecovery(
                db = db,
                fullQuerySql = """
                    SELECT $MSG_COLUMNS
                    FROM messages
                    WHERE conv_id = ?
                    ORDER BY seq DESC
                    LIMIT ?
                """.trimIndent(),
                idFallbackSql = """
                    SELECT id
                    FROM messages
                    WHERE conv_id = ?
                    ORDER BY seq DESC
                    LIMIT ?
                """.trimIndent(),
                args = arrayOf(convId, bounded.toString()),
                reverseOrder = true,
                initialCapacity = minOf(bounded, total.coerceAtLeast(1)),
                corruptCounter = corruptCounter,
            )
            val compSummary = summary?.compactedSummary.orEmpty()
            val compUpTo = summary?.compactedUpToSeq ?: -1
            val fullTokens = if (total > recent.size) {
                computeConversationTokenCountInDb(db, convId, compSummary, compUpTo)
            } else {
                computeStoredMessagesTokenCount(recent, compSummary, compUpTo)
            }
            return ConversationWindow(
                summary = summary,
                totalMessages = total,
                recentMessages = recent,
                fullContextTokens = fullTokens,
                corruptRowsSkipped = corruptCounter[0],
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

    /**
     * Computes true full-conversation uncompacted token count directly from SQLite (`[P0-2]`),
     * independent of UI pagination (`DEFAULT_PAGE_SIZE = 60`). Uses O(1)-column `est_tokens` for
     * v8 rows and accurately falls back to full content estimation for legacy / externally inserted
     * rows where `est_tokens == 0`.
     */
    fun computeConversationTokenCount(
        convId: String,
        compactedSummary: String = "",
        compactedUpToSeq: Int = -1,
    ): Int {
        val db = readableDatabase
        return computeConversationTokenCountInDb(db, convId, compactedSummary, compactedUpToSeq)
    }

    private fun computeConversationTokenCountInDb(
        db: SQLiteDatabase,
        convId: String,
        compactedSummary: String,
        compactedUpToSeq: Int,
    ): Int {
        val hasCompaction = compactedSummary.isNotBlank() && compactedUpToSeq >= 0
        val minSeqExclusive = if (hasCompaction) compactedUpToSeq else -1
        val summaryTokens = if (hasCompaction) ContextMeter.estimateTokens(compactedSummary) + 16 else 0

        // Check if an uncompacted non-redacted turn already carries authoritative server usage
        if (!hasCompaction) {
            var lastUsageSeq = -1
            var lastUsageTotal = 0
            runCatching {
                db.rawQuery(
                    """
                    SELECT seq, prompt_tokens, completion_tokens
                    FROM messages
                    WHERE conv_id = ? AND seq > ? AND (prompt_tokens > 0 OR completion_tokens > 0)
                    ORDER BY seq DESC
                    LIMIT 1
                    """.trimIndent(),
                    arrayOf(convId, minSeqExclusive.toString()),
                ).use { c ->
                    if (c.moveToFirst()) {
                        lastUsageSeq = c.getInt(0)
                        lastUsageTotal = (c.getInt(1) + c.getInt(2)).coerceAtLeast(0)
                    }
                }
            }
            if (lastUsageSeq >= 0 && lastUsageTotal > 0) {
                val tailExtra = sumTokensInDbAfterSeq(db, convId, lastUsageSeq, includeOverhead = false)
                return (lastUsageTotal + tailExtra).coerceAtLeast(0)
            }
        }

        val rowsTotal = sumTokensInDbAfterSeq(db, convId, minSeqExclusive, includeOverhead = true)
        return (summaryTokens + rowsTotal).coerceAtLeast(0)
    }

    private fun sumTokensInDbAfterSeq(
        db: SQLiteDatabase,
        convId: String,
        minSeqExclusive: Int,
        includeOverhead: Boolean,
    ): Int {
        var total = 0L
        var missingEstCount = 0
        runCatching {
            db.rawQuery(
                """
                SELECT COALESCE(SUM(CASE WHEN est_tokens > 0 THEN est_tokens ELSE 0 END), 0),
                       SUM(CASE WHEN est_tokens <= 0 THEN 1 ELSE 0 END),
                       SUM(CASE WHEN est_tokens > 0 THEN 1 ELSE 0 END)
                FROM messages
                WHERE conv_id = ? AND seq > ?
                """.trimIndent(),
                arrayOf(convId, minSeqExclusive.toString()),
            ).use { c ->
                if (c.moveToFirst()) {
                    val precomputedSum = c.getLong(0)
                    missingEstCount = c.getInt(1)
                    val precomputedCount = c.getInt(2)
                    total += if (includeOverhead) precomputedSum else (precomputedSum - precomputedCount * 4L).coerceAtLeast(0L)
                }
            }
        }
        if (missingEstCount > 0) {
            // Legacy v7 / externally inserted rows where est_tokens == 0: compute exact token counts safely!
            val legacyRows = loadMessagesWithBlobRecovery(
                db = db,
                fullQuerySql = """
                    SELECT $MSG_COLUMNS
                    FROM messages
                    WHERE conv_id = ? AND seq > ? AND est_tokens <= 0
                    ORDER BY seq ASC
                """.trimIndent(),
                idFallbackSql = """
                    SELECT id
                    FROM messages
                    WHERE conv_id = ? AND seq > ? AND est_tokens <= 0
                    ORDER BY seq ASC
                """.trimIndent(),
                args = arrayOf(convId, minSeqExclusive.toString()),
                reverseOrder = false,
                initialCapacity = missingEstCount.coerceAtMost(512),
            )
            for (m in legacyRows) {
                total += ContextMeter.estimateTokens(m.content) +
                    ContextMeter.estimateTokens(m.reasoning) +
                    if (includeOverhead) 4 else 0
            }
        }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(0)
    }

    /**
     * Fetches the full prompt history window from SQLite bounded by [maxPromptTokens] (`[P0-2]`):
     * never arbitrarily truncated at the 60-message UI pagination ceiling! Walks newest-to-oldest
     * in batches until `maxPromptTokens` (plus headroom for extractive fallback summary) is covered,
     * then returns messages in ascending `seq` order.
     */
    fun loadPromptWindowMessages(
        convId: String,
        compactedUpToSeq: Int = -1,
        maxPromptTokens: Int,
        maxRows: Int = 512,
    ): List<StoredMessage> {
        val db = readableDatabase
        val minSeqExclusive = if (compactedUpToSeq >= 0) compactedUpToSeq else -1
        val targetTokens = if (maxPromptTokens == Int.MAX_VALUE || maxPromptTokens <= 0) {
            Int.MAX_VALUE
        } else {
            (maxPromptTokens.toLong() + 1024L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        val rowCap = maxRows.coerceIn(1, 2000)
        val batchSize = 64
        val collectedDesc = ArrayList<StoredMessage>(minOf(rowCap, 128))
        var cursorBeforeSeq = Int.MAX_VALUE
        var accTokens = 0L

        while (collectedDesc.size < rowCap) {
            val remainingRows = (rowCap - collectedDesc.size).coerceAtMost(batchSize)
            val batch = loadMessagesWithBlobRecovery(
                db = db,
                fullQuerySql = """
                    SELECT $MSG_COLUMNS
                    FROM messages
                    WHERE conv_id = ? AND seq > ? AND seq < ? AND redacted = 0
                    ORDER BY seq DESC
                    LIMIT ?
                """.trimIndent(),
                idFallbackSql = """
                    SELECT id
                    FROM messages
                    WHERE conv_id = ? AND seq > ? AND seq < ? AND redacted = 0
                    ORDER BY seq DESC
                    LIMIT ?
                """.trimIndent(),
                args = arrayOf(convId, minSeqExclusive.toString(), cursorBeforeSeq.toString(), remainingRows.toString()),
                reverseOrder = false,
                initialCapacity = remainingRows,
            )
            if (batch.isEmpty()) break
            for (m in batch) {
                collectedDesc += m
                accTokens += ContextMeter.estimateTokens(m.content) + ContextMeter.estimateTokens(m.recalledContext) + 6L
                cursorBeforeSeq = minOf(cursorBeforeSeq, m.seq)
                if (targetTokens != Int.MAX_VALUE && accTokens >= targetTokens && collectedDesc.size >= 2) {
                    break
                }
            }
            if (batch.size < remainingRows) break
            if (targetTokens != Int.MAX_VALUE && accTokens >= targetTokens) break
        }
        collectedDesc.reverse()
        return collectedDesc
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
        return loadMessagesWithBlobRecovery(
            db = db,
            fullQuerySql = """
                SELECT $MSG_COLUMNS
                FROM messages
                WHERE conv_id = ?
                ORDER BY seq DESC
                LIMIT ?
            """.trimIndent(),
            idFallbackSql = """
                SELECT id
                FROM messages
                WHERE conv_id = ?
                ORDER BY seq DESC
                LIMIT ?
            """.trimIndent(),
            args = arrayOf(convId, bounded.toString()),
            reverseOrder = true,
            initialCapacity = bounded,
        )
    }

    /**
     * Loads up to `limit` earlier messages strictly preceding `beforeSeq`, returned in ascending `seq` order.
     */
    fun loadMessagesBefore(convId: String, beforeSeq: Int, limit: Int = DEFAULT_PAGE_SIZE): List<StoredMessage> {
        val db = readableDatabase
        val bounded = limit.coerceIn(1, 500)
        return loadMessagesWithBlobRecovery(
            db = db,
            fullQuerySql = """
                SELECT $MSG_COLUMNS
                FROM messages
                WHERE conv_id = ? AND seq < ?
                ORDER BY seq DESC
                LIMIT ?
            """.trimIndent(),
            idFallbackSql = """
                SELECT id
                FROM messages
                WHERE conv_id = ? AND seq < ?
                ORDER BY seq DESC
                LIMIT ?
            """.trimIndent(),
            args = arrayOf(convId, beforeSeq.toString(), bounded.toString()),
            reverseOrder = true,
            initialCapacity = bounded,
        )
    }

    fun listConversations(searchQuery: String = ""): List<ConversationSummary> {
        val db = readableDatabase
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            val out = mutableListOf<ConversationSummary>()
            db.rawQuery(
                "SELECT $CONV_COLUMNS FROM conversations ORDER BY pinned DESC, updated_at DESC LIMIT 200",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    out += readConversationRow(c)
                }
            }
            return out
        }

        val ftsQuery = sanitizeFtsQuery(q)
        val like = "%$q%"
        if (ftsReady && ftsQuery.isNotEmpty()) {
            val ftsRows = runCatching {
                val ftsSubquery = if (messagesFtsExternal) {
                    "SELECT DISTINCT m.conv_id FROM messages_fts f JOIN messages m ON m.rowid = f.docid WHERE messages_fts MATCH ? AND m.redacted = 0"
                } else {
                    "SELECT DISTINCT conv_id FROM messages_fts WHERE messages_fts MATCH ?"
                }
                val rows = mutableListOf<ConversationSummary>()
                db.rawQuery(
                    """
                    SELECT $CONV_COLUMNS
                    FROM conversations c
                    WHERE c.title LIKE ?
                       OR c.id IN ($ftsSubquery)
                    ORDER BY c.pinned DESC, c.updated_at DESC
                    LIMIT 200
                    """.trimIndent(),
                    arrayOf(like, ftsQuery),
                ).use { c ->
                    while (c.moveToNext()) {
                        rows += readConversationRow(c)
                    }
                }
                rows
            }.onFailure {
                // Android SQLite executes FTS MATCH lazily on first moveToNext(); disable broken FTS
                // and fall back cleanly to LIKE search (#200).
                ftsReady = false
            }.getOrNull()
            if (ftsRows != null) {
                return ftsRows
            }
        }

        val out = mutableListOf<ConversationSummary>()
        queryConversationsWithLike(db, like).use { c ->
            while (c.moveToNext()) {
                out += readConversationRow(c)
            }
        }
        return out
    }

    fun loadMessages(convId: String): List<StoredMessage> {
        val db = readableDatabase
        return loadMessagesWithBlobRecovery(
            db = db,
            fullQuerySql = "SELECT $MSG_COLUMNS FROM messages WHERE conv_id = ? ORDER BY seq ASC",
            idFallbackSql = "SELECT id FROM messages WHERE conv_id = ? ORDER BY seq ASC",
            args = arrayOf(convId),
            reverseOrder = false,
            initialCapacity = 32,
        )
    }

    private fun loadMessagesWithBlobRecovery(
        db: SQLiteDatabase,
        fullQuerySql: String,
        idFallbackSql: String,
        args: Array<String>,
        reverseOrder: Boolean,
        initialCapacity: Int,
        corruptCounter: IntArray? = null,
    ): List<StoredMessage> {
        try {
            val out = ArrayList<StoredMessage>(initialCapacity.coerceAtLeast(1))
            db.rawQuery(fullQuerySql, args).use { c ->
                while (c.moveToNext()) {
                    out += readMessageRow(c)
                }
            }
            if (reverseOrder) out.reverse()
            return out
        } catch (t: Throwable) {
            if (!isBlobTooBigError(t)) throw t
            return loadMessagesByIdWithSubstrRecovery(db, idFallbackSql, args, reverseOrder, corruptCounter)
        }
    }

    private fun loadMessagesByIdWithSubstrRecovery(
        db: SQLiteDatabase,
        idQuerySql: String,
        args: Array<String>,
        reverseOrder: Boolean,
        corruptCounter: IntArray? = null,
    ): List<StoredMessage> {
        val ids = ArrayList<String>()
        db.rawQuery(idQuerySql, args).use { c ->
            while (c.moveToNext()) {
                c.getString(0)?.let { ids += it }
            }
        }
        val out = ArrayList<StoredMessage>(ids.size)
        for (id in ids) {
            val single = try {
                db.rawQuery("SELECT $MSG_COLUMNS FROM messages WHERE id = ? LIMIT 1", arrayOf(id)).use { c ->
                    if (c.moveToFirst()) readMessageRow(c) else null
                }
            } catch (t: Throwable) {
                if (isBlobTooBigError(t)) {
                    runCatching { readOversizedMessageRowBySubstr(db, id) }
                        .onFailure { if (corruptCounter != null) corruptCounter[0]++ }
                        .getOrNull()
                } else {
                    if (corruptCounter != null) {
                        corruptCounter[0]++
                        null
                    } else {
                        throw t
                    }
                }
            }
            if (single != null) {
                out += single
            }
        }
        if (reverseOrder) out.reverse()
        return out
    }

    /**
     * Column-sliced `SUBSTR` recovery for legacy `>= 2 MiB` SQLite rows that exceed Android's
     * `CursorWindow` ceiling (`[P0-2]`), guaranteeing no conversation can ever be permanently bricked.
     */
    private fun readOversizedMessageRowBySubstr(db: SQLiteDatabase, msgId: String): StoredMessage? {
        var convId = ""
        var seq = 0
        var role = "assistant"
        var thinkingMs = 0L
        var attachmentLabelsRaw = "[]"
        var mediaRefsRaw = "[]"
        var agentSummary = ""
        var ttftMs: Long? = null
        var tokPerSec: Double? = null
        var promptTokens = 0
        var completionTokens = 0
        var flagged = false
        var redacted = false
        var flagCategory = ""
        var createdAtMs = 0L
        var recalledContext = ""
        var generatedMediaRaw = ""
        var interrupted = false
        var contentLen = 0
        var reasoningLen = 0
        var toolCallsLen = 0
        var sourcesLen = 0

        val found = db.rawQuery(
            """
            SELECT conv_id, seq, role, thinking_ms, attachment_labels, media_refs_json,
                   agent_summary, ttft_ms, tok_per_sec, prompt_tokens, completion_tokens,
                   flagged, redacted, flag_category, created_at, recalled_context, generated_media_json,
                   interrupted,
                   LENGTH(content), LENGTH(reasoning), LENGTH(tool_calls_json), LENGTH(sources_json)
            FROM messages
            WHERE id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(msgId),
        ).use { c ->
            if (!c.moveToFirst()) return@use false
            convId = c.getString(0) ?: ""
            seq = c.getInt(1)
            role = c.getString(2) ?: "assistant"
            thinkingMs = c.getLong(3)
            attachmentLabelsRaw = c.getString(4) ?: "[]"
            mediaRefsRaw = c.getString(5) ?: "[]"
            agentSummary = c.getString(6) ?: ""
            ttftMs = if (c.isNull(7)) null else c.getLong(7)
            tokPerSec = if (c.isNull(8)) null else c.getDouble(8)
            promptTokens = c.getInt(9)
            completionTokens = c.getInt(10)
            flagged = c.getInt(11) != 0
            redacted = c.getInt(12) != 0
            flagCategory = c.getString(13) ?: ""
            createdAtMs = c.getLong(14)
            recalledContext = c.getString(15) ?: ""
            generatedMediaRaw = c.getString(16) ?: ""
            interrupted = c.getInt(17) != 0
            contentLen = c.getInt(18)
            reasoningLen = c.getInt(19)
            toolCallsLen = c.getInt(20)
            sourcesLen = c.getInt(21)
            true
        }
        if (!found) return null

        val contentRaw = readColumnBySubstrChunks(db, msgId, "content", contentLen)
        val reasoningRaw = readColumnBySubstrChunks(db, msgId, "reasoning", reasoningLen)
        val toolCallsRaw = readColumnBySubstrChunks(db, msgId, "tool_calls_json", toolCallsLen)
        val sourcesRaw = readColumnBySubstrChunks(db, msgId, "sources_json", sourcesLen)

        val genMeta = decodeGeneratedMediaJson(generatedMediaRaw)
        return StoredMessage(
            id = msgId,
            convId = convId,
            seq = seq,
            role = role,
            content = resolveOverflowColumn(overflowDir, contentRaw, ""),
            reasoning = resolveOverflowColumn(overflowDir, reasoningRaw, ""),
            thinkingMs = thinkingMs,
            toolCalls = decodeToolCallsJson(resolveOverflowColumn(overflowDir, toolCallsRaw, "[]")),
            attachmentLabels = decodeStringListJson(attachmentLabelsRaw),
            mediaRefs = decodeStringListJson(mediaRefsRaw),
            sources = decodeSourcesJson(resolveOverflowColumn(overflowDir, sourcesRaw, "[]")),
            agentSummary = agentSummary,
            ttftMs = ttftMs,
            tokPerSec = tokPerSec,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            flagged = flagged,
            redacted = redacted,
            flagCategory = flagCategory,
            createdAtMs = createdAtMs,
            recalledContext = recalledContext,
            generatedImageRefs = genMeta.generatedImageRefs,
            generatedImageAspect = genMeta.generatedImageAspect,
            harmonizedArabicText = genMeta.harmonizedArabicText,
            harmonizedArabicPresetWire = genMeta.harmonizedArabicPresetWire,
            officeArtifactPaths = genMeta.officeArtifactPaths,
            interrupted = interrupted,
        )
    }

    private fun readColumnBySubstrChunks(
        db: SQLiteDatabase,
        msgId: String,
        columnName: String,
        totalChars: Int,
    ): String {
        if (totalChars <= 0) return ""
        val capped = totalChars.coerceAtMost(MAX_RECOVERY_COLUMN_CHARS)
        val sb = StringBuilder(minOf(capped, 1024 * 1024))
        var offset = 1 // SQLite SUBSTR is 1-indexed
        while (offset <= capped) {
            val chunkLen = minOf(SUBSTR_RECOVERY_CHUNK_CHARS, capped - offset + 1)
            val piece = runCatching {
                db.rawQuery(
                    "SELECT SUBSTR($columnName, ?, ?) FROM messages WHERE id = ? LIMIT 1",
                    arrayOf(offset.toString(), chunkLen.toString(), msgId),
                ).use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" }
            }.getOrDefault("")
            if (piece.isEmpty()) break
            sb.append(piece)
            offset += chunkLen
        }
        return sb.toString()
    }

    fun deleteConversation(convId: String) {
        val db = writableDatabase
        val removedMsgIds = ArrayList<String>()
        db.beginTransaction()
        try {
            db.rawQuery("SELECT id FROM messages WHERE conv_id = ?", arrayOf(convId)).use { c ->
                while (c.moveToNext()) c.getString(0)?.let { removedMsgIds += it }
            }
            if (ftsReady) {
                runCatching {
                    if (messagesFtsExternal) {
                        db.execSQL(
                            "DELETE FROM messages_fts WHERE docid IN (" +
                                "SELECT rowid FROM messages WHERE conv_id = ? " +
                                "AND redacted = 0 AND content != '' AND content NOT LIKE '$OVERFLOW_SENTINEL_PREFIX%'" +
                                ")",
                            arrayOf<Any>(convId),
                        )
                    } else {
                        db.delete("messages_fts", "conv_id = ?", arrayOf(convId))
                    }
                }
            }
            if (docChunksFtsMode != MEM_FTS_NONE) {
                runCatching {
                    if (docChunksFtsExternal) {
                        db.execSQL(
                            "DELETE FROM doc_chunks_fts WHERE docid IN (" +
                                "SELECT rowid FROM doc_chunks WHERE conv_id = ? AND normalized_text != ''" +
                                ")",
                            arrayOf<Any>(convId),
                        )
                    } else {
                        db.delete("doc_chunks_fts", "conv_id = ?", arrayOf(convId))
                    }
                }
            }
            runCatching { db.delete("doc_chunks", "conv_id = ?", arrayOf(convId)) }
            db.delete("messages", "conv_id = ?", arrayOf(convId))
            db.delete("conversations", "id = ?", arrayOf(convId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        for (id in removedMsgIds) {
            deleteOverflowFilesForMessage(overflowDir, id)
        }
        runCatching { onConversationDeleted?.invoke(convId) }
    }

    /**
     * Permanently deletes all local conversations, messages, overflow files, and FTS search entries
     * (in-app user data deletion control for Play Data Safety compliance).
     */
    fun clearAllConversations() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            runCatching { db.delete("doc_chunks", null, null) }
            db.delete("messages", null, null)
            db.delete("conversations", null, null)
            if (ftsReady) {
                runCatching {
                    if (messagesFtsExternal) {
                        db.execSQL("INSERT INTO messages_fts(messages_fts) VALUES('rebuild')")
                    } else {
                        db.delete("messages_fts", null, null)
                    }
                }
            }
            if (docChunksFtsMode != MEM_FTS_NONE) {
                runCatching {
                    if (docChunksFtsExternal) {
                        db.execSQL("INSERT INTO doc_chunks_fts(doc_chunks_fts) VALUES('rebuild')")
                    } else {
                        db.delete("doc_chunks_fts", null, null)
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        clearAllOverflowFiles(overflowDir)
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
                upsertDocChunkInTx(db, c.copy(convId = summary.id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Collects every persisted disk media filename (both user attachments AND generated images)
     * currently referenced by any stored message so `MediaCache.pruneUnusedMedia` NEVER deletes
     * generated PNGs (`[P0-1]`).
     *
     * Fails closed by throwing [IllegalStateException] if ANY persisted JSON row is corrupt so
     * callers NEVER prune valid uncorrupted media files due to a parse failure (#318).
     */
    fun listAllReferencedMediaRefs(): Set<String> {
        val db = readableDatabase
        val refs = HashSet<String>()
        db.rawQuery(
            "SELECT media_refs_json, generated_media_json FROM messages " +
                "WHERE media_refs_json != '[]' OR generated_media_json != ''",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val rawMedia = c.getString(0)
                if (!rawMedia.isNullOrEmpty() && rawMedia != "[]") {
                    val decoded = decodeStringListJsonOrNull(rawMedia)
                        ?: throw IllegalStateException("Corrupt media_refs_json row detected; aborting media GC fail-closed")
                    refs += decoded
                }
                val rawGen = c.getString(1)
                if (!rawGen.isNullOrEmpty()) {
                    val decodedGen = decodeGeneratedMediaJsonOrNull(rawGen)
                        ?: throw IllegalStateException("Corrupt generated_media_json row detected; aborting media GC fail-closed")
                    refs += decodedGen.generatedImageRefs
                }
            }
        }
        return refs
    }

    /**
     * Fail-closed wrapper around [listAllReferencedMediaRefs] returning `null` if any stored
     * media JSON column is corrupt or unreadable (#318).
     */
    fun listAllReferencedMediaRefsOrNull(): Set<String>? = runCatching {
        listAllReferencedMediaRefs()
    }.getOrNull()

    private fun upsertMessageBatchInTx(db: SQLiteDatabase, messages: List<StoredMessage>) {
        if (messages.isEmpty()) return
        val msgStmt: SQLiteStatement = db.compileStatement(SQL_UPSERT_MESSAGE)
        val ftsDelStmt: SQLiteStatement? = if (ftsReady) {
            runCatching {
                db.compileStatement(
                    if (messagesFtsExternal) {
                        "DELETE FROM messages_fts WHERE docid = ?"
                    } else {
                        "DELETE FROM messages_fts WHERE msg_id = ?"
                    },
                )
            }.getOrNull()
        } else {
            null
        }
        val ftsInsStmt: SQLiteStatement? = if (ftsReady && ftsDelStmt != null) {
            runCatching {
                db.compileStatement(
                    if (messagesFtsExternal) {
                        "INSERT INTO messages_fts(docid, content) VALUES(?, ?)"
                    } else {
                        "INSERT INTO messages_fts(msg_id, conv_id, content) VALUES(?, ?, ?)"
                    },
                )
            }.getOrNull()
        } else {
            null
        }
        try {
            for (m in messages) {
                val prepared = prepareMessageColumnsForStorage(
                    overflowDir = overflowDir,
                    msgId = m.id,
                    content = m.content,
                    reasoning = m.reasoning,
                    toolCallsJson = encodeToolCallsJson(m.toolCalls),
                    sourcesJson = encodeSourcesJson(m.sources),
                )
                if (ftsReady && ftsDelStmt != null && messagesFtsExternal) {
                    val oldRowId = findIndexedMessageRowId(db, m.id)
                    if (oldRowId != null) {
                        runCatching {
                            ftsDelStmt.clearBindings()
                            ftsDelStmt.bindLong(1, oldRowId)
                            ftsDelStmt.executeUpdateDelete()
                        }.onFailure {
                            ftsReady = false
                        }
                    }
                }
                val newRowId = bindAndExecuteMessageUpsert(msgStmt, m, prepared)
                if (ftsReady && ftsDelStmt != null && ftsInsStmt != null) {
                    runCatching {
                        if (!messagesFtsExternal) {
                            ftsDelStmt.clearBindings()
                            ftsDelStmt.bindString(1, m.id)
                            ftsDelStmt.executeUpdateDelete()
                        }
                        if (!m.redacted && prepared.content.isNotBlank() && !isOverflowSentinel(prepared.content)) {
                            ftsInsStmt.clearBindings()
                            if (messagesFtsExternal) {
                                ftsInsStmt.bindLong(1, newRowId)
                                ftsInsStmt.bindString(2, prepared.content)
                            } else {
                                ftsInsStmt.bindString(1, m.id)
                                ftsInsStmt.bindString(2, m.convId)
                                ftsInsStmt.bindString(3, prepared.content)
                            }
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

    private fun findIndexedMessageRowId(db: SQLiteDatabase, msgId: String): Long? {
        return runCatching {
            db.rawQuery(
                "SELECT rowid, redacted, SUBSTR(content, 1, 32), LENGTH(TRIM(content)) FROM messages WHERE id = ? LIMIT 1",
                arrayOf(msgId),
            ).use { c ->
                if (!c.moveToFirst()) return@use null
                val rowId = c.getLong(0)
                val redacted = c.getInt(1) != 0
                val prefix = c.getString(2) ?: ""
                val trimmedLen = c.getInt(3)
                if (!redacted && trimmedLen > 0 && !isOverflowSentinel(prefix)) rowId else null
            }
        }.getOrNull()
    }

    private fun bindAndExecuteMessageUpsert(
        stmt: SQLiteStatement,
        m: StoredMessage,
        prepared: PreparedMessageColumns,
    ): Long {
        stmt.clearBindings()
        stmt.bindString(1, m.id)
        stmt.bindString(2, m.convId)
        stmt.bindLong(3, m.seq.toLong())
        stmt.bindString(4, m.role)
        stmt.bindString(5, prepared.content)
        stmt.bindString(6, prepared.reasoning)
        stmt.bindLong(7, m.thinkingMs)
        stmt.bindString(8, prepared.toolCallsJson)
        stmt.bindString(9, encodeStringListJson(m.attachmentLabels))
        stmt.bindString(10, encodeStringListJson(m.mediaRefs))
        stmt.bindString(11, prepared.sourcesJson)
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
        stmt.bindString(
            22,
            encodeGeneratedMediaJson(
                GeneratedMediaMeta(
                    generatedImageRefs = m.generatedImageRefs,
                    generatedImageAspect = m.generatedImageAspect,
                    harmonizedArabicText = m.harmonizedArabicText,
                    harmonizedArabicPresetWire = m.harmonizedArabicPresetWire,
                    officeArtifactPaths = m.officeArtifactPaths,
                ),
            ),
        )
        stmt.bindLong(23, estimateStoredMessageTokens(m).toLong())
        stmt.bindLong(24, if (m.interrupted) 1L else 0L)
        return stmt.executeInsert()
    }

    private fun upsertMessageInTx(db: SQLiteDatabase, m: StoredMessage) {
        val prepared = prepareMessageColumnsForStorage(
            overflowDir = overflowDir,
            msgId = m.id,
            content = m.content,
            reasoning = m.reasoning,
            toolCallsJson = encodeToolCallsJson(m.toolCalls),
            sourcesJson = encodeSourcesJson(m.sources),
        )
        if (ftsReady && messagesFtsExternal) {
            val oldRowId = findIndexedMessageRowId(db, m.id)
            if (oldRowId != null) {
                runCatching {
                    db.execSQL("DELETE FROM messages_fts WHERE docid = ?", arrayOf<Any>(oldRowId))
                }.onFailure {
                    ftsReady = false
                }
            }
        }
        val cv = ContentValues().apply {
            put("id", m.id)
            put("conv_id", m.convId)
            put("seq", m.seq)
            put("role", m.role)
            put("content", prepared.content)
            put("reasoning", prepared.reasoning)
            put("thinking_ms", m.thinkingMs)
            put("tool_calls_json", prepared.toolCallsJson)
            put("attachment_labels", encodeStringListJson(m.attachmentLabels))
            put("media_refs_json", encodeStringListJson(m.mediaRefs))
            put("sources_json", prepared.sourcesJson)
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
            put(
                "generated_media_json",
                encodeGeneratedMediaJson(
                    GeneratedMediaMeta(
                        generatedImageRefs = m.generatedImageRefs,
                        generatedImageAspect = m.generatedImageAspect,
                        harmonizedArabicText = m.harmonizedArabicText,
                        harmonizedArabicPresetWire = m.harmonizedArabicPresetWire,
                        officeArtifactPaths = m.officeArtifactPaths,
                    ),
                ),
            )
            put("est_tokens", estimateStoredMessageTokens(m))
            put("interrupted", if (m.interrupted) 1 else 0)
        }
        val newRowId = db.insertWithOnConflict("messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        if (ftsReady) {
            runCatching {
                if (!messagesFtsExternal) {
                    db.delete("messages_fts", "msg_id = ?", arrayOf(m.id))
                }
                if (!m.redacted && prepared.content.isNotBlank() && !isOverflowSentinel(prepared.content)) {
                    if (messagesFtsExternal) {
                        db.execSQL(
                            "INSERT INTO messages_fts(docid, content) VALUES(?, ?)",
                            arrayOf<Any>(newRowId, prepared.content),
                        )
                    } else {
                        val ftsCv = ContentValues().apply {
                            put("msg_id", m.id)
                            put("conv_id", m.convId)
                            put("content", prepared.content)
                        }
                        db.insert("messages_fts", null, ftsCv)
                    }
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

    private fun readMessageRow(c: Cursor): StoredMessage {
        val contentRaw = c.getString(4) ?: ""
        val reasoningRaw = c.getString(5) ?: ""
        val toolCallsRaw = c.getString(7) ?: "[]"
        val sourcesRaw = c.getString(10) ?: "[]"
        val generatedMeta = decodeGeneratedMediaJson(if (c.columnCount > 21) c.getString(21) ?: "" else "")
        val interruptedFlag = if (c.columnCount > 22) c.getInt(22) != 0 else false
        return StoredMessage(
            id = c.getString(0),
            convId = c.getString(1),
            seq = c.getInt(2),
            role = c.getString(3),
            content = resolveOverflowColumn(overflowDir, contentRaw, ""),
            reasoning = resolveOverflowColumn(overflowDir, reasoningRaw, ""),
            thinkingMs = c.getLong(6),
            toolCalls = decodeToolCallsJson(resolveOverflowColumn(overflowDir, toolCallsRaw, "[]")),
            attachmentLabels = decodeStringListJson(c.getString(8) ?: "[]"),
            mediaRefs = decodeStringListJson(c.getString(9) ?: "[]"),
            sources = decodeSourcesJson(resolveOverflowColumn(overflowDir, sourcesRaw, "[]")),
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
            generatedImageRefs = generatedMeta.generatedImageRefs,
            generatedImageAspect = generatedMeta.generatedImageAspect,
            harmonizedArabicText = generatedMeta.harmonizedArabicText,
            harmonizedArabicPresetWire = generatedMeta.harmonizedArabicPresetWire,
            officeArtifactPaths = generatedMeta.officeArtifactPaths,
            interrupted = interruptedFlag,
        )
    }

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
            if (fts5Diag) {
                memoriesFtsExternal = false
                return MEM_FTS_5
            }

            val fts5Plain = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(mem_id UNINDEXED, category UNINDEXED, normalized_text)",
                )
                true
            }.getOrDefault(false)
            if (fts5Plain) {
                memoriesFtsExternal = false
                return MEM_FTS_5
            }
        }

        val fts4Uni = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts4(" +
                    "content=\"memories\", normalized_text, tokenize=unicode61)",
            )
            true
        }.getOrDefault(false)
        if (fts4Uni) {
            memoriesFtsExternal = true
            return MEM_FTS_4
        }

        val fts4Ok = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts4(content=\"memories\", normalized_text)",
            )
            true
        }.getOrDefault(false)
        memoriesFtsExternal = fts4Ok
        return if (fts4Ok) MEM_FTS_4 else MEM_FTS_NONE
    }

    override fun upsertMemory(item: MemoryItem) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // If an active row with a different ID shares this content_hash, clean its FTS row
            // before CONFLICT_REPLACE removes it on the unique partial index idx_memories_active_hash.
            if (item.active && memoryFtsMode != MEM_FTS_NONE) {
                if (memoriesFtsExternal) {
                    db.rawQuery(
                        "SELECT rowid FROM memories WHERE active = 1 AND content_hash = ? AND id != ? AND normalized_text != ''",
                        arrayOf(item.contentHash, item.id),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val displacedRowId = c.getLong(0)
                            runCatching { db.execSQL("DELETE FROM memories_fts WHERE docid = ?", arrayOf<Any>(displacedRowId)) }
                        }
                    }
                } else {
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
            }
            if (memoryFtsMode != MEM_FTS_NONE && memoriesFtsExternal) {
                val oldRowId = findIndexedMemoryRowId(db, item.id)
                if (oldRowId != null) {
                    runCatching { db.execSQL("DELETE FROM memories_fts WHERE docid = ?", arrayOf<Any>(oldRowId)) }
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
            val newRowId = db.insertWithOnConflict("memories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            syncMemoryFtsInTx(db, item, newRowId = newRowId, deleteExistingExternalFirst = false)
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
                val joinClause = if (memoriesFtsExternal) {
                    "JOIN memories m ON m.rowid = f.docid"
                } else {
                    "JOIN memories m ON m.id = f.mem_id"
                }
                val scored = ArrayList<Pair<MemoryItem, Double>>()
                val matchInfoOk = runCatching {
                    db.rawQuery(
                        """
                        SELECT $MEM_COLUMNS_PREFIXED, matchinfo(memories_fts, 'pcx')
                        FROM memories_fts f
                        $joinClause
                        WHERE m.active = 1 AND memories_fts MATCH ?
                        """.trimIndent(),
                        arrayOf(ftsQuery),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val item = readMemoryRow(c)
                            val rel = scoreFts4MatchInfoPcx(c.getBlob(14))
                            scored += item to rel
                        }
                    }
                    true
                }.getOrDefault(false)
                if (matchInfoOk) {
                    scored.sortedWith(
                        compareByDescending<Pair<MemoryItem, Double>> { it.second }
                            .thenByDescending { it.first.pinned }
                            .thenByDescending { it.first.updatedAtMs },
                    )
                        .take(bounded)
                        .mapIndexed { idx, (item, rel) ->
                            val score = if (rel > 0.0) -rel else -(1.0 / (idx + 1))
                            FtsMemoryHit(item = item, bm25Raw = score)
                        }
                } else {
                    val out = ArrayList<FtsMemoryHit>(bounded)
                    db.rawQuery(
                        """
                        SELECT $MEM_COLUMNS_PREFIXED
                        FROM memories_fts f
                        $joinClause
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
                }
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
            if (memoryFtsMode != MEM_FTS_NONE) {
                runCatching {
                    if (memoriesFtsExternal) {
                        db.execSQL(
                            "DELETE FROM memories_fts WHERE docid IN (" +
                                "SELECT rowid FROM memories WHERE id = ? AND active = 1 AND normalized_text != ''" +
                                ")",
                            arrayOf<Any>(id),
                        )
                    } else {
                        db.delete("memories_fts", "mem_id = ?", arrayOf(id))
                    }
                }
            }
            val cv = ContentValues().apply {
                put("active", 0)
                put("superseded_by", supersededBy)
                put("updated_at", nowMs)
            }
            db.update("memories", cv, "id = ?", arrayOf(id))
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
                    syncMemoryFtsInTx(db, activeConflict, deleteExistingExternalFirst = true)
                } else {
                    val wasAlreadyActive = existing.active
                    if (memoriesFtsExternal && wasAlreadyActive) {
                        findIndexedMemoryRowId(db, id)?.let { oldRowId ->
                            runCatching { db.execSQL("DELETE FROM memories_fts WHERE docid = ?", arrayOf<Any>(oldRowId)) }
                        }
                    }
                    val cv = ContentValues().apply {
                        put("active", 1)
                        put("superseded_by", "")
                        put("updated_at", nowMs)
                    }
                    db.update("memories", cv, "id = ?", arrayOf(id))
                    syncMemoryFtsInTx(
                        db,
                        existing.copy(active = true, supersededBy = "", updatedAtMs = nowMs),
                        deleteExistingExternalFirst = false,
                    )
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
                runCatching {
                    if (memoriesFtsExternal) {
                        db.execSQL(
                            "DELETE FROM memories_fts WHERE docid IN (" +
                                "SELECT rowid FROM memories WHERE id = ? AND active = 1 AND normalized_text != ''" +
                                ")",
                            arrayOf<Any>(id),
                        )
                    } else {
                        db.delete("memories_fts", "mem_id = ?", arrayOf(id))
                    }
                }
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
            db.delete("memories", null, null)
            if (memoryFtsMode != MEM_FTS_NONE) {
                runCatching {
                    if (memoriesFtsExternal) {
                        db.execSQL("INSERT INTO memories_fts(memories_fts) VALUES('rebuild')")
                    } else {
                        db.delete("memories_fts", null, null)
                    }
                }
            }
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
        val victims = ArrayList<Pair<String, Long>>(overflow)
        db.rawQuery(
            "SELECT id, rowid FROM memories WHERE active = 1 AND pinned = 0 ORDER BY last_used_at ASC, use_count ASC, created_at ASC LIMIT ?",
            arrayOf(overflow.toString()),
        ).use { c ->
            while (c.moveToNext()) victims += (c.getString(0) to c.getLong(1))
        }
        if (victims.isEmpty()) return
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val updateStmt = db.compileStatement(
                "UPDATE memories SET active = 0, superseded_by = ?, updated_at = ? WHERE id = ?",
            )
            val ftsDelStmt = if (memoryFtsMode != MEM_FTS_NONE) {
                runCatching {
                    db.compileStatement(
                        if (memoriesFtsExternal) {
                            "DELETE FROM memories_fts WHERE docid = ?"
                        } else {
                            "DELETE FROM memories_fts WHERE mem_id = ?"
                        },
                    )
                }.getOrNull()
            } else {
                null
            }
            try {
                for ((vid, vRowId) in victims) {
                    if (ftsDelStmt != null) {
                        runCatching {
                            ftsDelStmt.clearBindings()
                            if (memoriesFtsExternal) {
                                ftsDelStmt.bindLong(1, vRowId)
                            } else {
                                ftsDelStmt.bindString(1, vid)
                            }
                            ftsDelStmt.executeUpdateDelete()
                        }
                    }
                    updateStmt.clearBindings()
                    updateStmt.bindString(1, "cap_prune")
                    updateStmt.bindLong(2, now)
                    updateStmt.bindString(3, vid)
                    updateStmt.executeUpdateDelete()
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

    private fun findIndexedMemoryRowId(db: SQLiteDatabase, memId: String): Long? {
        return runCatching {
            db.rawQuery(
                "SELECT rowid, active, normalized_text FROM memories WHERE id = ? LIMIT 1",
                arrayOf(memId),
            ).use { c ->
                if (!c.moveToFirst()) return@use null
                val rowId = c.getLong(0)
                val active = c.getInt(1) != 0
                val norm = c.getString(2) ?: ""
                if (active && norm.isNotBlank()) rowId else null
            }
        }.getOrNull()
    }

    private fun syncMemoryFtsInTx(
        db: SQLiteDatabase,
        item: MemoryItem,
        newRowId: Long? = null,
        deleteExistingExternalFirst: Boolean = true,
    ) {
        if (memoryFtsMode == MEM_FTS_NONE) return
        runCatching {
            if (memoriesFtsExternal) {
                val resolvedRowId = newRowId ?: db.rawQuery(
                    "SELECT rowid FROM memories WHERE id = ? LIMIT 1",
                    arrayOf(item.id),
                ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
                if (resolvedRowId < 0L) return@runCatching
                if (deleteExistingExternalFirst) {
                    db.execSQL("DELETE FROM memories_fts WHERE docid = ?", arrayOf<Any>(resolvedRowId))
                }
                if (item.active && item.normalizedText.isNotBlank()) {
                    db.execSQL(
                        "INSERT INTO memories_fts(docid, normalized_text) VALUES(?, ?)",
                        arrayOf<Any>(resolvedRowId, item.normalizedText),
                    )
                }
            } else {
                db.delete("memories_fts", "mem_id = ?", arrayOf(item.id))
                if (item.active && item.normalizedText.isNotBlank()) {
                    val ftsCv = ContentValues().apply {
                        put("mem_id", item.id)
                        put("category", item.category.wire)
                        put("normalized_text", item.normalizedText)
                    }
                    db.insert("memories_fts", null, ftsCv)
                }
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
            if (fts5Diag) {
                docChunksFtsExternal = false
                return MEM_FTS_5
            }

            val fts5Plain = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS doc_chunks_fts USING fts5(" +
                        "chunk_id UNINDEXED, conv_id UNINDEXED, normalized_text)",
                )
                true
            }.getOrDefault(false)
            if (fts5Plain) {
                docChunksFtsExternal = false
                return MEM_FTS_5
            }
        }

        val fts4Uni = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS doc_chunks_fts USING fts4(" +
                    "content=\"doc_chunks\", normalized_text, tokenize=unicode61)",
            )
            true
        }.getOrDefault(false)
        if (fts4Uni) {
            docChunksFtsExternal = true
            return MEM_FTS_4
        }

        val fts4Ok = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS doc_chunks_fts USING fts4(content=\"doc_chunks\", normalized_text)",
            )
            true
        }.getOrDefault(false)
        docChunksFtsExternal = fts4Ok
        return if (fts4Ok) MEM_FTS_4 else MEM_FTS_NONE
    }

    private fun upsertDocChunkInTx(db: SQLiteDatabase, c: DocumentChunk) {
        if (docChunksFtsMode != MEM_FTS_NONE && docChunksFtsExternal) {
            val oldRowId = runCatching {
                db.rawQuery(
                    "SELECT rowid, normalized_text FROM doc_chunks WHERE id = ? LIMIT 1",
                    arrayOf(c.id),
                ).use { cur ->
                    if (cur.moveToFirst() && !(cur.getString(1).isNullOrBlank())) cur.getLong(0) else null
                }
            }.getOrNull()
            if (oldRowId != null) {
                runCatching { db.execSQL("DELETE FROM doc_chunks_fts WHERE docid = ?", arrayOf<Any>(oldRowId)) }
            }
        }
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
        val newRowId = db.insertWithOnConflict("doc_chunks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        if (docChunksFtsMode != MEM_FTS_NONE) {
            runCatching {
                if (docChunksFtsExternal) {
                    if (c.normalizedText.isNotBlank()) {
                        db.execSQL(
                            "INSERT INTO doc_chunks_fts(docid, normalized_text) VALUES(?, ?)",
                            arrayOf<Any>(newRowId, c.normalizedText),
                        )
                    }
                } else {
                    db.delete("doc_chunks_fts", "chunk_id = ?", arrayOf(c.id))
                    val ftsCv = ContentValues().apply {
                        put("chunk_id", c.id)
                        put("conv_id", c.convId)
                        put("normalized_text", c.normalizedText)
                    }
                    db.insert("doc_chunks_fts", null, ftsCv)
                }
            }.onFailure {
                docChunksFtsMode = MEM_FTS_NONE
            }
        }
    }

    override fun insertDocumentChunks(chunks: List<DocumentChunk>) {
        if (chunks.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (c in chunks) {
                upsertDocChunkInTx(db, c)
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
            arrayOf(convId, limit.coerceIn(1, 2_500).toString()),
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
            val fts5Cap = maxOf(bounded * 6, 64).coerceAtMost(256)
            val hits = runCatching {
                val out = ArrayList<ScoredDocumentChunk>(fts5Cap)
                db.rawQuery(
                    """
                    SELECT $DOC_CHUNK_COLUMNS_PREFIXED, bm25(doc_chunks_fts) AS rank_score
                    FROM doc_chunks_fts f
                    JOIN doc_chunks d ON d.id = f.chunk_id
                    WHERE d.conv_id = ? AND doc_chunks_fts MATCH ?
                    ORDER BY rank_score ASC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(convId, ftsQuery, fts5Cap.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        out += ScoredDocumentChunk(chunk = readDocChunkRow(c), score = -c.getDouble(9))
                    }
                }
                DocumentChunkDiversifier.diversify(out, bounded)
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
                val joinClause = if (docChunksFtsExternal) {
                    "JOIN doc_chunks d ON d.rowid = f.docid"
                } else {
                    "JOIN doc_chunks d ON d.id = f.chunk_id"
                }
                val candidateCap = maxOf(bounded * 4, 32)
                // Phase 1: score ALL matching FTS4 rows via compact matchinfo('pcx') without loading chunk text!
                val rankedRowIds = ArrayList<Pair<Long, Double>>()
                val matchInfoOk = runCatching {
                    db.rawQuery(
                        """
                        SELECT d.rowid, matchinfo(doc_chunks_fts, 'pcx')
                        FROM doc_chunks_fts f
                        $joinClause
                        WHERE d.conv_id = ? AND doc_chunks_fts MATCH ?
                        """.trimIndent(),
                        arrayOf(convId, ftsQuery),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val rowId = c.getLong(0)
                            val rel = scoreFts4MatchInfoPcx(c.getBlob(1))
                            rankedRowIds += rowId to rel
                        }
                    }
                    true
                }.getOrDefault(false)

                if (matchInfoOk && rankedRowIds.isNotEmpty()) {
                    val topPairs = rankedRowIds
                        .sortedByDescending { it.second }
                        .take(candidateCap)
                    val scoreByRowId = HashMap<Long, Double>(topPairs.size * 2)
                    val placeholders = StringBuilder(topPairs.size * 2)
                    val rowIdArgs = Array(topPairs.size) { idx ->
                        val (rid, sc) = topPairs[idx]
                        scoreByRowId[rid] = sc
                        if (idx > 0) placeholders.append(',')
                        placeholders.append('?')
                        rid.toString()
                    }
                    val fetched = ArrayList<Pair<DocumentChunk, Double>>(topPairs.size)
                    db.rawQuery(
                        "SELECT rowid, $DOC_CHUNK_COLUMNS FROM doc_chunks WHERE rowid IN ($placeholders)",
                        rowIdArgs,
                    ).use { c ->
                        while (c.moveToNext()) {
                            val rid = c.getLong(0)
                            val chunk = DocumentChunk(
                                id = c.getString(1),
                                convId = c.getString(2) ?: "",
                                docId = c.getString(3) ?: "",
                                docName = c.getString(4) ?: "",
                                chunkIndex = c.getInt(5),
                                sectionLabel = c.getString(6) ?: "",
                                text = c.getString(7) ?: "",
                                normalizedText = c.getString(8) ?: "",
                                createdAtMs = c.getLong(9),
                            )
                            fetched += chunk to (scoreByRowId[rid] ?: 0.0)
                        }
                    }
                    val bm25ById = InMemoryDocumentChunkIndex.scoreChunksBm25(
                        docs = fetched.map { it.first },
                        rawQuery = rawQuery,
                        limit = fetched.size.coerceAtLeast(1),
                        diversifyAcrossDocs = false,
                    ).associate { it.chunk.id to it.score }
                    val ranked = fetched
                        .map { (chunk, ftsScore) ->
                            val combined = ftsScore + (bm25ById[chunk.id] ?: 0.0)
                            ScoredDocumentChunk(chunk = chunk, score = combined)
                        }
                        .sortedWith(compareByDescending<ScoredDocumentChunk> { it.score }.thenBy { it.chunk.chunkIndex })
                    DocumentChunkDiversifier.diversify(ranked, bounded)
                } else {
                    // Fallback when matchinfo() is unavailable: fetch wider candidate pool & rank by BM25
                    val candidates = ArrayList<DocumentChunk>()
                    val wideCap = maxOf(bounded * 16, 128)
                    db.rawQuery(
                        """
                        SELECT $DOC_CHUNK_COLUMNS_PREFIXED
                        FROM doc_chunks_fts f
                        $joinClause
                        WHERE d.conv_id = ? AND doc_chunks_fts MATCH ?
                        LIMIT ?
                        """.trimIndent(),
                        arrayOf(convId, ftsQuery, wideCap.toString()),
                    ).use { c ->
                        while (c.moveToNext()) candidates += readDocChunkRow(c)
                    }
                    if (candidates.isEmpty()) emptyList()
                    else {
                        val bm25 = InMemoryDocumentChunkIndex.scoreChunksBm25(candidates, rawQuery, bounded)
                        if (bm25.isNotEmpty()) bm25
                        else candidates.take(bounded).mapIndexed { i, ch -> ScoredDocumentChunk(ch, 1.0 / (i + 1)) }
                    }
                }
            }.getOrNull()
            if (hits != null && hits.isNotEmpty()) return hits
        }

        // Fast bilingual BM25 fallback when FTS unavailable or query contains rare terms (covers up to 2,000 chunks!)
        val all = listDocumentChunks(convId, limit = 2_000)
        if (all.isEmpty()) return emptyList()
        val bm25Fallback = InMemoryDocumentChunkIndex.scoreChunksBm25(all, rawQuery, bounded)
        if (bm25Fallback.isNotEmpty()) return bm25Fallback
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
                runCatching {
                    if (docChunksFtsExternal) {
                        db.execSQL(
                            "DELETE FROM doc_chunks_fts WHERE docid IN (" +
                                "SELECT rowid FROM doc_chunks WHERE conv_id = ? AND normalized_text != ''" +
                                ")",
                            arrayOf<Any>(convId),
                        )
                    } else {
                        db.delete("doc_chunks_fts", "conv_id = ?", arrayOf(convId))
                    }
                }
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
            db.delete("doc_chunks", null, null)
            if (docChunksFtsMode != MEM_FTS_NONE) {
                runCatching {
                    if (docChunksFtsExternal) {
                        db.execSQL("INSERT INTO doc_chunks_fts(doc_chunks_fts) VALUES('rebuild')")
                    } else {
                        db.delete("doc_chunks_fts", null, null)
                    }
                }
            }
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
            if (fts5Diag) {
                messagesFtsExternal = false
                return true
            }

            val fts5Ok = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(msg_id UNINDEXED, conv_id UNINDEXED, content)",
                )
                true
            }.getOrDefault(false)
            if (fts5Ok) {
                messagesFtsExternal = false
                return true
            }
        }
        val fts4Uni = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts4(content=\"messages\", content, tokenize=unicode61)",
            )
            true
        }.getOrDefault(false)
        if (fts4Uni) {
            messagesFtsExternal = true
            return true
        }
        val fts4Fallback = runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts4(content=\"messages\", content)",
            )
            true
        }.getOrDefault(false)
        messagesFtsExternal = fts4Fallback
        return fts4Fallback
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
        const val DB_VERSION = 9
        const val DEFAULT_PAGE_SIZE = 60

        /**
         * Pure JVM-testable relevance scorer for SQLite FTS4 `matchinfo(table, 'pcx')` binary blobs
         * (little-endian `uint32[]`: `[P, C, (hits_this_row, hits_all_rows, docs_with_hit) * P * C]`).
         * Computes IDF-weighted term-frequency saturation so rare exact identifiers (`LINE_0012000`,
         * `REC_450`, Arabic needles) ALWAYS rank above ubiquitous common tokens regardless of chunk_index.
         */
        internal fun scoreFts4MatchInfoPcx(blob: ByteArray?): Double {
            if (blob == null || blob.size < 8) return 0.0
            val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
            val phraseCount = buf.getInt(0)
            val colCount = buf.getInt(4)
            if (phraseCount <= 0 || colCount <= 0 || phraseCount > 256 || colCount > 32) return 0.0
            val requiredBytes = (2L + 3L * phraseCount.toLong() * colCount.toLong()) * 4L
            if (blob.size.toLong() < requiredBytes) return 0.0

            var score = 0.0
            for (p in 0 until phraseCount) {
                var hitsThisRow = 0L
                var maxDocsWithHit = 0L
                for (c in 0 until colCount) {
                    val baseIdx = 2 + 3 * (p * colCount + c)
                    val hRow = buf.getInt(baseIdx * 4).toLong() and 0xFFFFFFFFL
                    val dHit = buf.getInt((baseIdx + 2) * 4).toLong() and 0xFFFFFFFFL
                    hitsThisRow += hRow
                    if (dHit > maxDocsWithHit) maxDocsWithHit = dHit
                }
                if (hitsThisRow > 0L) {
                    val idf = ln(1.0 + 1_000.0 / (maxDocsWithHit.coerceAtLeast(1L).toDouble() + 0.5))
                    val tfSat = hitsThisRow.toDouble() / (hitsThisRow.toDouble() + 1.0)
                    score += idf * tfSat
                }
            }
            return score
        }

        fun estimateStoredMessageTokens(m: StoredMessage): Int =
            (ContextMeter.estimateTokens(m.content) + ContextMeter.estimateTokens(m.reasoning) + 4).coerceAtLeast(4)

        fun computeStoredMessagesTokenCount(
            messages: List<StoredMessage>,
            compactedSummary: String = "",
            compactedUpToSeq: Int = -1,
        ): Int {
            val hasCompaction = compactedSummary.isNotBlank() && compactedUpToSeq >= 0
            val activeWindow = if (hasCompaction) {
                messages.filter { it.seq > compactedUpToSeq }
            } else {
                messages
            }
            val summaryTokens = if (hasCompaction) ContextMeter.estimateTokens(compactedSummary) + 16 else 0
            val lastUsage = activeWindow.lastOrNull { it.promptTokens > 0 || it.completionTokens > 0 }
            if (lastUsage != null && !hasCompaction) {
                val tailIdx = activeWindow.indexOfLast { it.id == lastUsage.id }
                val extra = activeWindow.drop(tailIdx + 1).sumOf {
                    ContextMeter.estimateTokens(it.content) + ContextMeter.estimateTokens(it.reasoning)
                }
                return (lastUsage.promptTokens + lastUsage.completionTokens + extra).coerceAtLeast(0)
            }
            return summaryTokens + activeWindow.sumOf {
                ContextMeter.estimateTokens(it.content) + ContextMeter.estimateTokens(it.reasoning) + 4
            }
        }

        const val OVERFLOW_DIR_NAME = "overflow"
        const val OVERFLOW_INLINE_BYTE_LIMIT = 512 * 1024
        const val OVERFLOW_ROW_INLINE_BUDGET = 1024 * 1024
        const val OVERFLOW_SENTINEL_PREFIX = "__HARMONY_OVERFLOW_V1__:"
        internal const val SUBSTR_RECOVERY_CHUNK_CHARS = 262_144
        internal const val MAX_RECOVERY_COLUMN_CHARS = 8 * 1024 * 1024
        internal const val MAX_OVERFLOW_DECOMPRESS_BYTES = 32 * 1024 * 1024

        private val OVERFLOW_COLUMNS = listOf("content", "reasoning", "tool_calls_json", "sources_json")
        private val SAFE_OVERFLOW_FILENAME_RE = Regex("^[A-Za-z0-9._-]{1,120}\\.txt\\.gz$")
        private val EXTERNAL_CONTENT_FTS_RE = Regex("""\bcontent\s*=\s*["']?[A-Za-z_][A-Za-z0-9_]*["']?""", RegexOption.IGNORE_CASE)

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
            "CREATE INDEX IF NOT EXISTS idx_messages_media_refs ON messages(media_refs_json) WHERE media_refs_json != '[]'"
        internal const val IDX_MESSAGES_GENERATED_MEDIA =
            "CREATE INDEX IF NOT EXISTS idx_messages_generated_media ON messages(generated_media_json) WHERE generated_media_json != ''"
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
            IDX_MESSAGES_GENERATED_MEDIA,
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
                "flag_category, created_at, recalled_context, generated_media_json, est_tokens, interrupted" +
                ") VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

        internal const val MEM_FTS_5 = 5
        internal const val MEM_FTS_4 = 4
        internal const val MEM_FTS_NONE = 0

        private val USING_FTS5_RE = Regex("\\busing\\s+fts5\\b", RegexOption.IGNORE_CASE)
        private val USING_FTS4_RE = Regex("\\busing\\s+fts4\\b", RegexOption.IGNORE_CASE)
        private val USING_FTS3_RE = Regex("\\busing\\s+fts3\\b", RegexOption.IGNORE_CASE)

        internal data class PreparedMessageColumns(
            val content: String,
            val reasoning: String,
            val toolCallsJson: String,
            val sourcesJson: String,
        )

        internal fun isExternalContentFtsSql(tableSql: String?): Boolean {
            if (tableSql.isNullOrBlank()) return false
            return EXTERNAL_CONTENT_FTS_RE.containsMatchIn(tableSql)
        }

        internal fun isBlobTooBigError(err: Throwable): Boolean {
            var cur: Throwable? = err
            while (cur != null) {
                if (cur is SQLiteBlobTooBigException) return true
                val msg = cur.message.orEmpty()
                if (msg.contains("CursorWindow", ignoreCase = true) || msg.contains("Row too big", ignoreCase = true)) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }

        internal fun isOverflowSentinel(value: String): Boolean =
            value.startsWith(OVERFLOW_SENTINEL_PREFIX)

        internal fun sanitizeOverflowMsgId(msgId: String): String {
            val cleaned = msgId.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.').take(64)
            return if (cleaned.isNotEmpty()) cleaned else sha256Hex16(msgId.toByteArray(Charsets.UTF_8))
        }

        internal fun overflowFilename(msgId: String, colName: String): String =
            "${sanitizeOverflowMsgId(msgId)}_${colName}.txt.gz"

        private fun utf8ByteLengthFast(value: String): Int {
            // Fast path: 16-bit char can expand to at most 3 UTF-8 bytes; avoid allocation for short strings
            var bytes = 0
            var i = 0
            val n = value.length
            while (i < n) {
                val c = value[i].code
                when {
                    c <= 0x7F -> bytes += 1
                    c <= 0x7FF -> bytes += 2
                    c in 0xD800..0xDBFF && i + 1 < n && value[i + 1].code in 0xDC00..0xDFFF -> {
                        bytes += 4
                        i++
                    }
                    else -> bytes += 3
                }
                i++
            }
            return bytes
        }

        internal const val OVERFLOW_LITERAL_ESCAPE_PREFIX = "__harmony_literal_esc__:"
        private val OVERFLOW_SHA16_HEX_RE = Regex("^[0-9a-f]{16}$")

        internal fun spillColumnIfOversized(
            overflowDir: File,
            msgId: String,
            colName: String,
            value: String,
            byteLimit: Int = OVERFLOW_INLINE_BYTE_LIMIT,
        ): String {
            // Never return literal user/model strings matching OVERFLOW_SENTINEL_PREFIX verbatim,
            // which would be misinterpreted as overflow pointers on reload (#242.8).
            val rawByteLen = if (value.length * 3 <= byteLimit) value.length else utf8ByteLengthFast(value)
            if (rawByteLen > byteLimit) {
                return writeOverflowColumnFile(overflowDir, msgId, colName, value) ?: value
            }
            val needsLiteralEscape = value.startsWith(OVERFLOW_SENTINEL_PREFIX) ||
                value.startsWith(OVERFLOW_LITERAL_ESCAPE_PREFIX)
            if (needsLiteralEscape) {
                val escaped = "$OVERFLOW_LITERAL_ESCAPE_PREFIX$value"
                val escapedByteLen = if (escaped.length * 3 <= byteLimit) escaped.length else utf8ByteLengthFast(escaped)
                if (escapedByteLen > byteLimit) {
                    return writeOverflowColumnFile(overflowDir, msgId, colName, value) ?: escaped
                }
                val stale = File(overflowDir, overflowFilename(msgId, colName))
                if (stale.isFile) runCatching { stale.delete() }
                return escaped
            }
            val stale = File(overflowDir, overflowFilename(msgId, colName))
            if (stale.isFile) runCatching { stale.delete() }
            return value
        }

        internal fun prepareMessageColumnsForStorage(
            overflowDir: File,
            msgId: String,
            content: String,
            reasoning: String,
            toolCallsJson: String,
            sourcesJson: String,
            columnByteLimit: Int = OVERFLOW_INLINE_BYTE_LIMIT,
            rowBudgetBytes: Int = OVERFLOW_ROW_INLINE_BUDGET,
        ): PreparedMessageColumns {
            var c = spillColumnIfOversized(overflowDir, msgId, "content", content, columnByteLimit)
            var r = spillColumnIfOversized(overflowDir, msgId, "reasoning", reasoning, columnByteLimit)
            var tc = spillColumnIfOversized(overflowDir, msgId, "tool_calls_json", toolCallsJson, columnByteLimit)
            var src = spillColumnIfOversized(overflowDir, msgId, "sources_json", sourcesJson, columnByteLimit)

            // Guard against 4 large-but-under-512KiB columns summing past CursorWindow's 2 MiB row limit
            val approxCombined = (c.length + r.length + tc.length + src.length) * 3
            if (approxCombined > rowBudgetBytes) {
                val entries = arrayOf(
                    "content" to c,
                    "reasoning" to r,
                    "tool_calls_json" to tc,
                    "sources_json" to src,
                )
                val sizes = IntArray(4) { idx -> utf8ByteLengthFast(entries[idx].second) }
                var total = sizes.sum()
                while (total > rowBudgetBytes) {
                    var maxIdx = -1
                    var maxSize = 0
                    for (i in 0 until 4) {
                        if (!isOverflowSentinel(entries[i].second) && sizes[i] > maxSize) {
                            maxSize = sizes[i]
                            maxIdx = i
                        }
                    }
                    if (maxIdx < 0 || maxSize <= 1024) break
                    val (colName, storedCandidate) = entries[maxIdx]
                    val rawVal = if (storedCandidate.startsWith(OVERFLOW_LITERAL_ESCAPE_PREFIX)) {
                        storedCandidate.removePrefix(OVERFLOW_LITERAL_ESCAPE_PREFIX)
                    } else {
                        storedCandidate
                    }
                    val sentinel = writeOverflowColumnFile(overflowDir, msgId, colName, rawVal) ?: break
                    entries[maxIdx] = colName to sentinel
                    total -= sizes[maxIdx]
                    sizes[maxIdx] = sentinel.length
                    total += sizes[maxIdx]
                }
                c = entries[0].second
                r = entries[1].second
                tc = entries[2].second
                src = entries[3].second
            }

            return PreparedMessageColumns(
                content = c,
                reasoning = r,
                toolCallsJson = tc,
                sourcesJson = src,
            )
        }

        private fun writeOverflowColumnFile(
            overflowDir: File,
            msgId: String,
            colName: String,
            value: String,
        ): String? {
            return runCatching {
                if (!overflowDir.isDirectory) {
                    overflowDir.mkdirs()
                }
                val rawBytes = value.toByteArray(Charsets.UTF_8)
                val sha16 = sha256Hex16(rawBytes)
                val filename = overflowFilename(msgId, colName)
                val target = File(overflowDir, filename)
                val tmp = File(overflowDir, "$filename.${UUID.randomUUID()}.tmp")
                try {
                    FileOutputStream(tmp).use { fos ->
                        val gz = GZIPOutputStream(fos)
                        gz.write(rawBytes)
                        gz.finish()
                        fos.flush()
                        fos.fd.sync()
                    }
                    setFileMode0600(tmp)
                    if (!tmp.renameTo(target)) {
                        FileOutputStream(target).use { fos ->
                            val gz = GZIPOutputStream(fos)
                            gz.write(rawBytes)
                            gz.finish()
                            fos.flush()
                            fos.fd.sync()
                        }
                        runCatching { tmp.delete() }
                    }
                    setFileMode0600(target)
                } catch (t: Throwable) {
                    runCatching { tmp.delete() }
                    throw t
                }
                "$OVERFLOW_SENTINEL_PREFIX$filename:$sha16"
            }.getOrNull()
        }

        internal fun resolveOverflowColumn(
            overflowDir: File,
            storedValue: String,
            fallbackOnMissing: String = "",
        ): String {
            if (storedValue.startsWith(OVERFLOW_LITERAL_ESCAPE_PREFIX)) {
                return storedValue.removePrefix(OVERFLOW_LITERAL_ESCAPE_PREFIX)
            }
            if (!isOverflowSentinel(storedValue)) return storedValue
            val payload = storedValue.removePrefix(OVERFLOW_SENTINEL_PREFIX)
            val colonIdx = payload.indexOf(':')
            if (colonIdx <= 0) {
                runCatching { android.util.Log.w("ChatHistoryStore", "Rejected overflow sentinel missing mandatory :sha16") }
                return fallbackOnMissing
            }
            val filename = payload.substring(0, colonIdx)
            val expectedSha16 = payload.substring(colonIdx + 1).trim().lowercase()
            if (!SAFE_OVERFLOW_FILENAME_RE.matches(filename) || !OVERFLOW_SHA16_HEX_RE.matches(expectedSha16)) {
                runCatching { android.util.Log.w("ChatHistoryStore", "Rejected malformed overflow sentinel") }
                return fallbackOnMissing
            }
            val file = File(overflowDir, filename)
            if (!file.isFile || file.length() <= 0L) {
                runCatching { android.util.Log.w("ChatHistoryStore", "Overflow file missing or empty: $filename") }
                return fallbackOnMissing
            }
            return try {
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var totalRead = 0
                FileInputStream(file).use { fis ->
                    GZIPInputStream(fis).use { gz ->
                        while (true) {
                            val n = gz.read(buf)
                            if (n <= 0) break
                            totalRead += n
                            if (totalRead > MAX_OVERFLOW_DECOMPRESS_BYTES) {
                                error("Overflow file exceeds safe decompressed cap")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
                val bytes = out.toByteArray()
                if (sha256Hex16(bytes) != expectedSha16) {
                    runCatching { android.util.Log.w("ChatHistoryStore", "Overflow SHA-256 mismatch for $filename") }
                    return fallbackOnMissing
                }
                String(bytes, Charsets.UTF_8)
            } catch (t: Throwable) {
                runCatching { android.util.Log.w("ChatHistoryStore", "Failed reading overflow file $filename: ${t.message}") }
                fallbackOnMissing
            }
        }

        internal fun deleteOverflowFilesForMessage(overflowDir: File, msgId: String): Int {
            if (!overflowDir.isDirectory) return 0
            var removed = 0
            for (col in OVERFLOW_COLUMNS) {
                val f = File(overflowDir, overflowFilename(msgId, col))
                if (f.isFile && runCatching { f.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
            return removed
        }

        internal fun clearAllOverflowFiles(overflowDir: File): Int {
            if (!overflowDir.isDirectory) return 0
            var removed = 0
            overflowDir.listFiles()?.forEach { f ->
                if (f.isFile && runCatching { f.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
            return removed
        }

        private fun setFileMode0600(file: File) {
            runCatching {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
                file.setExecutable(false, false)
            }
            runCatching {
                Os.chmod(file.absolutePath, 384) // 0600 octal
            }
        }

        private fun sha256Hex16(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = "0123456789abcdef"
            val sb = StringBuilder(16)
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xFF
                sb.append(hex[b ushr 4])
                sb.append(hex[b and 0x0F])
            }
            return sb.toString()
        }

        fun encodeGeneratedMediaJson(meta: GeneratedMediaMeta): String {
            val cleanRefs = meta.generatedImageRefs.filter { it.isNotBlank() && !MediaCache.isIncognitoMediaRef(it) }
            val cleanOffice = meta.officeArtifactPaths.filter { it.isNotBlank() }
            val cleanAspect = meta.generatedImageAspect.trim().ifBlank { "1:1" }
            val cleanArText = meta.harmonizedArabicText
            val cleanArPreset = meta.harmonizedArabicPresetWire
            if (
                cleanRefs.isEmpty() &&
                cleanOffice.isEmpty() &&
                cleanArText.isBlank() &&
                cleanArPreset.isBlank() &&
                cleanAspect == "1:1"
            ) {
                return ""
            }
            return JSONObject().apply {
                if (cleanRefs.isNotEmpty()) put("refs", JSONArray(cleanRefs))
                if (cleanAspect != "1:1") put("aspect", cleanAspect)
                if (cleanArText.isNotBlank()) put("ar_text", cleanArText)
                if (cleanArPreset.isNotBlank()) put("ar_preset", cleanArPreset)
                if (cleanOffice.isNotEmpty()) put("office_paths", JSONArray(cleanOffice))
            }.toString()
        }

        /**
         * Strict JSON parser returning `null` on malformed/corrupt `generated_media_json` so
         * fail-closed media GC can abort instead of deleting uncorrupted images on disk (#318).
         */
        fun decodeGeneratedMediaJsonOrNull(raw: String): GeneratedMediaMeta? {
            if (raw.isBlank()) return GeneratedMediaMeta()
            return try {
                val obj = JSONObject(raw)
                val refs = obj.optJSONArray("refs")?.let { arr ->
                    List(arr.length()) { i -> arr.optString(i, "") }.filter { it.isNotBlank() }
                }.orEmpty()
                val officePaths = obj.optJSONArray("office_paths")?.let { arr ->
                    List(arr.length()) { i -> arr.optString(i, "") }.filter { it.isNotBlank() }
                }.orEmpty()
                GeneratedMediaMeta(
                    generatedImageRefs = refs,
                    generatedImageAspect = obj.optString("aspect", "1:1").ifBlank { "1:1" },
                    harmonizedArabicText = obj.optString("ar_text", ""),
                    harmonizedArabicPresetWire = obj.optString("ar_preset", ""),
                    officeArtifactPaths = officePaths,
                )
            } catch (_: Throwable) {
                null
            }
        }

        fun decodeGeneratedMediaJson(raw: String): GeneratedMediaMeta =
            decodeGeneratedMediaJsonOrNull(raw) ?: GeneratedMediaMeta()

        /**
         * Pure JVM-testable fail-closed media reference collector (#318): returns `null` if ANY
         * persisted `media_refs_json` or `generated_media_json` row fails strict JSON decoding so
         * callers skip `MediaCache.pruneUnusedMedia` rather than deleting referenced files.
         */
        fun collectReferencedMediaRefsFailClosed(
            mediaRefsJsonRows: Iterable<String>,
            generatedMediaJsonRows: Iterable<String>,
        ): Set<String>? {
            val refs = HashSet<String>()
            for (raw in mediaRefsJsonRows) {
                val decoded = decodeStringListJsonOrNull(raw) ?: return null
                refs += decoded
            }
            for (raw in generatedMediaJsonRows) {
                val decoded = decodeGeneratedMediaJsonOrNull(raw) ?: return null
                refs += decoded.generatedImageRefs
            }
            return refs
        }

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
                "created_at, recalled_context, generated_media_json, interrupted"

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

        /**
         * Strict JSON array parser returning `null` on malformed/corrupt `media_refs_json` so
         * fail-closed media GC can abort instead of deleting referenced images (#318).
         */
        fun decodeStringListJsonOrNull(raw: String): List<String>? {
            if (raw.isBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                List(arr.length()) { i -> arr.optString(i, "") }.filter { it.isNotBlank() }
            } catch (_: Throwable) {
                null
            }
        }

        fun decodeStringListJson(raw: String): List<String> =
            decodeStringListJsonOrNull(raw) ?: emptyList()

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
