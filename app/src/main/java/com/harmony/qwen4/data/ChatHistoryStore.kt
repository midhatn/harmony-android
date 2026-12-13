// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ConversationSummary(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val modelProfile: String = "",
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
)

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
    val ttftMs: Long? = null,
    val tokPerSec: Double? = null,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val flagged: Boolean = false,
    val redacted: Boolean = false,
    val flagCategory: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * Zero-bloat local Android `SQLiteOpenHelper` chat history store (`conversations` + `messages`)
 * with auto-titling, search, date-grouped sections, and Markdown export — zero Room/KSP overhead.
 */
class ChatHistoryStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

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
                completion_tokens INTEGER NOT NULL DEFAULT 0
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
                ttft_ms INTEGER,
                tok_per_sec REAL,
                prompt_tokens INTEGER NOT NULL DEFAULT 0,
                completion_tokens INTEGER NOT NULL DEFAULT 0,
                flagged INTEGER NOT NULL DEFAULT 0,
                redacted INTEGER NOT NULL DEFAULT 0,
                flag_category TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_conv_seq ON messages(conv_id, seq)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_conv_updated ON conversations(updated_at DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 initial schema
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
        }
        db.insertWithOnConflict("conversations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun replaceConversationMessages(convId: String, messages: List<StoredMessage>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", "conv_id = ?", arrayOf(convId))
            messages.forEachIndexed { idx, m ->
                val cv = ContentValues().apply {
                    put("id", m.id)
                    put("conv_id", convId)
                    put("seq", idx)
                    put("role", m.role)
                    put("content", m.content)
                    put("reasoning", m.reasoning)
                    put("thinking_ms", m.thinkingMs)
                    put("tool_calls_json", encodeToolCallsJson(m.toolCalls))
                    put("attachment_labels", encodeStringListJson(m.attachmentLabels))
                    if (m.ttftMs != null) put("ttft_ms", m.ttftMs) else putNull("ttft_ms")
                    if (m.tokPerSec != null) put("tok_per_sec", m.tokPerSec) else putNull("tok_per_sec")
                    put("prompt_tokens", m.promptTokens)
                    put("completion_tokens", m.completionTokens)
                    put("flagged", if (m.flagged) 1 else 0)
                    put("redacted", if (m.redacted) 1 else 0)
                    put("flag_category", m.flagCategory)
                    put("created_at", m.createdAtMs)
                }
                db.insertWithOnConflict("messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun listConversations(searchQuery: String = ""): List<ConversationSummary> {
        val db = readableDatabase
        val q = searchQuery.trim()
        val cursor = if (q.isEmpty()) {
            db.rawQuery(
                "SELECT id, title, created_at, updated_at, model_profile, prompt_tokens, completion_tokens FROM conversations ORDER BY updated_at DESC LIMIT 200",
                null,
            )
        } else {
            val like = "%$q%"
            db.rawQuery(
                """
                SELECT DISTINCT c.id, c.title, c.created_at, c.updated_at, c.model_profile, c.prompt_tokens, c.completion_tokens
                FROM conversations c
                LEFT JOIN messages m ON m.conv_id = c.id
                WHERE c.title LIKE ? OR m.content LIKE ?
                ORDER BY c.updated_at DESC
                LIMIT 200
                """.trimIndent(),
                arrayOf(like, like),
            )
        }
        val out = mutableListOf<ConversationSummary>()
        cursor.use { c ->
            while (c.moveToNext()) {
                out += ConversationSummary(
                    id = c.getString(0),
                    title = c.getString(1),
                    createdAtMs = c.getLong(2),
                    updatedAtMs = c.getLong(3),
                    modelProfile = c.getString(4) ?: "",
                    promptTokens = c.getInt(5),
                    completionTokens = c.getInt(6),
                )
            }
        }
        return out
    }

    fun loadMessages(convId: String): List<StoredMessage> {
        val db = readableDatabase
        val cursor = db.rawQuery(
            """
            SELECT id, conv_id, seq, role, content, reasoning, thinking_ms,
                   tool_calls_json, attachment_labels, ttft_ms, tok_per_sec,
                   prompt_tokens, completion_tokens, flagged, redacted, flag_category, created_at
            FROM messages WHERE conv_id = ? ORDER BY seq ASC
            """.trimIndent(),
            arrayOf(convId),
        )
        val out = mutableListOf<StoredMessage>()
        cursor.use { c ->
            while (c.moveToNext()) {
                out += StoredMessage(
                    id = c.getString(0),
                    convId = c.getString(1),
                    seq = c.getInt(2),
                    role = c.getString(3),
                    content = c.getString(4) ?: "",
                    reasoning = c.getString(5) ?: "",
                    thinkingMs = c.getLong(6),
                    toolCalls = decodeToolCallsJson(c.getString(7) ?: "[]"),
                    attachmentLabels = decodeStringListJson(c.getString(8) ?: "[]"),
                    ttftMs = if (c.isNull(9)) null else c.getLong(9),
                    tokPerSec = if (c.isNull(10)) null else c.getDouble(10),
                    promptTokens = c.getInt(11),
                    completionTokens = c.getInt(12),
                    flagged = c.getInt(13) != 0,
                    redacted = c.getInt(14) != 0,
                    flagCategory = c.getString(15) ?: "",
                    createdAtMs = c.getLong(16),
                )
            }
        }
        return out
    }

    fun deleteConversation(convId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", "conv_id = ?", arrayOf(convId))
            db.delete("conversations", "id = ?", arrayOf(convId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        const val DB_NAME = "harmony_chat_history.db"
        const val DB_VERSION = 1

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
            val order = listOf("Today", "Yesterday", "Previous 7 Days", "Older")
            val grouped = conversations.groupBy { dateBucketLabel(it.updatedAtMs, nowMs) }
            return order.mapNotNull { label ->
                val list = grouped[label]
                if (list.isNullOrEmpty()) null else label to list
            }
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
                        val sec = String.format("%.1fs", m.thinkingMs / 1000.0)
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
