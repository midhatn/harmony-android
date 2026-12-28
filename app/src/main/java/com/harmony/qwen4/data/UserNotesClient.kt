// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.system.Os
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.TimeUnit

@Immutable
data class UserNoteEntry(
    val id: Long,
    val subject: String,
    val body: String,
    val tags: String = "",
    val updatedAtMs: Long = 0L,
)

@Immutable
data class UserNotesListResult(
    val notes: List<UserNoteEntry> = emptyList(),
    val fromEngine: Boolean = false,
    val totalCount: Int = notes.size,
    val journalBytes: Long = 0L,
    val error: String = "",
)

@Immutable
data class UserNotesQueryResult(
    val notes: List<UserNoteEntry> = emptyList(),
    val promptBlock: String = "",
    val fromEngine: Boolean = false,
    val error: String = "",
)

@Immutable
data class UserNoteMutationResult(
    val ok: Boolean,
    val id: Long = 0L,
    val fromEngine: Boolean = false,
    val scrubbedOnDisk: Boolean = false,
    val error: String = "",
)

/**
 * Low-level HTTP transport for local `:engine` `/v1/harmony/notes` endpoints so pure JVM tests
 * can mock engine responses and offline fallback behavior deterministically.
 */
interface UserNotesHttpTransport {
    suspend fun request(
        method: String,
        url: String,
        apiKey: String = "",
        jsonBody: String? = null,
    ): Pair<Int, String>?
}

class OkHttpUserNotesTransport(
    private val client: OkHttpClient = HarmonyApiClient.sharedBaseOkHttpClient.newBuilder()
        .connectTimeout(750, TimeUnit.MILLISECONDS)
        .readTimeout(2_000, TimeUnit.MILLISECONDS)
        .writeTimeout(1_500, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
) : UserNotesHttpTransport {

    override suspend fun request(
        method: String,
        url: String,
        apiKey: String,
        jsonBody: String?,
    ): Pair<Int, String>? = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        if (apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${apiKey.trim()}")
        }
        when (method.uppercase(Locale.ROOT)) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "POST" -> builder.post((jsonBody ?: "{}").toRequestBody(JSON_MEDIA_TYPE))
            "PUT" -> builder.put((jsonBody ?: "{}").toRequestBody(JSON_MEDIA_TYPE))
            else -> builder.get()
        }
        val call = client.newCall(builder.build())
        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { resp ->
                resp.code to HarmonyApiClient.readBoundedBodyString(resp, MAX_NOTES_BODY_BYTES).orEmpty()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            cancelHandle.dispose()
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_NOTES_BODY_BYTES: Int = 1024 * 1024
    }
}

/**
 * Pure JVM-testable app-private local fallback notes store with zero-byte overwrite scrubbing on
 * erase and bilingual EN+AR search (used cleanly whenever `:engine` is stopped or `/v1/harmony/notes`
 * is unavailable).
 */
class LocalScrubbingNotesStore(
    private val backingFile: File?,
) {
    private val lock = Any()
    private val notes = LinkedHashMap<Long, UserNoteEntry>()
    private var nextId: Long = 1L
    private var loaded: Boolean = false

    private fun parseNotesFile(target: File): Pair<List<UserNoteEntry>, Long>? {
        if (!target.isFile || target.length() <= 0L) return null
        return runCatching {
            val raw = target.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty() || raw.all { it == '\u0000' }) return@runCatching null
            val root = JSONObject(raw)
            val arr = root.optJSONArray("notes") ?: return@runCatching null
            var maxId = 0L
            val parsed = ArrayList<UserNoteEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optLong("id", 0L)
                if (id <= 0L) continue
                parsed += UserNoteEntry(
                    id = id,
                    subject = obj.optString("subject", ""),
                    body = obj.optString("body", ""),
                    tags = obj.optString("tags", ""),
                    updatedAtMs = obj.optLong("updated_at_ms", 0L),
                )
                if (id > maxId) maxId = id
            }
            parsed to (maxId + 1L).coerceAtLeast(1L)
        }.getOrNull()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val file = backingFile ?: return
        val tmp = File(file.parentFile, "${file.name}.tmp")
        val old = File(file.parentFile, "${file.name}.old")

        // Crash-safe recovery (#208): prefer primary backingFile if valid, else recover .tmp or .old!
        val primary = parseNotesFile(file)
        val recovered = primary ?: parseNotesFile(tmp)?.also {
            runCatching {
                if (file.exists()) {
                    scrubFileBytesOnDisk(file)
                    file.delete()
                }
                if (!tmp.renameTo(file)) {
                    file.writeBytes(tmp.readBytes())
                    scrubFileBytesOnDisk(tmp)
                    tmp.delete()
                }
                runCatching { Os.chmod(file.absolutePath, 384) }
            }
        } ?: parseNotesFile(old)?.also {
            runCatching {
                if (file.exists()) {
                    scrubFileBytesOnDisk(file)
                    file.delete()
                }
                old.renameTo(file)
                runCatching { Os.chmod(file.absolutePath, 384) }
            }
        }

        if (old.exists()) {
            scrubFileBytesOnDisk(old)
            runCatching { old.delete() }
        }
        if (tmp.exists() && primary != null) {
            scrubFileBytesOnDisk(tmp)
            runCatching { tmp.delete() }
        }

        if (recovered != null) {
            for (entry in recovered.first) {
                notes[entry.id] = entry
            }
            nextId = recovered.second
        }
    }

    private fun persistLocked(scrubBeforeRewrite: Boolean): Boolean {
        val file = backingFile ?: return true
        val tmp = File(file.parentFile, "${file.name}.tmp")
        val old = File(file.parentFile, "${file.name}.old")
        return runCatching {
            file.parentFile?.mkdirs()
            if (notes.isEmpty()) {
                for (f in listOf(file, tmp, old)) {
                    if (f.exists()) {
                        scrubFileBytesOnDisk(f)
                        f.delete()
                    }
                }
                return@runCatching true
            }
            val arr = JSONArray()
            for (note in notes.values) {
                arr.put(
                    JSONObject().apply {
                        put("id", note.id)
                        put("subject", note.subject)
                        put("body", note.body)
                        put("tags", note.tags)
                        put("updated_at_ms", note.updatedAtMs)
                    },
                )
            }
            val payload = JSONObject().put("notes", arr).toString().toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { fos ->
                fos.write(payload)
                fos.fd.sync()
            }
            runCatching { Os.chmod(tmp.absolutePath, 384) } // 0600 owner rw only

            // Move previous file aside BEFORE renaming tmp -> file, and scrub old bytes strictly
            // AFTER the new file is safely published on disk (eliminates crash-loss window #208).
            if (old.exists()) {
                scrubFileBytesOnDisk(old)
                old.delete()
            }
            val movedOldAside = if (scrubBeforeRewrite && file.isFile && file.length() > 0L) {
                file.renameTo(old)
            } else {
                false
            }
            var renamed = tmp.renameTo(file)
            if (!renamed && file.exists()) {
                if (!movedOldAside && file.renameTo(old)) {
                    renamed = tmp.renameTo(file)
                } else {
                    scrubFileBytesOnDisk(file)
                    file.delete()
                    renamed = tmp.renameTo(file)
                }
            }
            if (!renamed) {
                FileOutputStream(file).use { fos ->
                    fos.write(payload)
                    fos.fd.sync()
                }
                scrubFileBytesOnDisk(tmp)
                tmp.delete()
            }
            if (old.exists()) {
                scrubFileBytesOnDisk(old)
                old.delete()
            }
            if (tmp.exists()) {
                scrubFileBytesOnDisk(tmp)
                tmp.delete()
            }
            runCatching { Os.chmod(file.absolutePath, 384) }
            true
        }.getOrDefault(false)
    }

    fun clearAll() {
        synchronized(lock) {
            notes.clear()
            nextId = 1L
            loaded = true
            persistLocked(scrubBeforeRewrite = true)
        }
    }

    fun listAll(): List<UserNoteEntry> = synchronized(lock) {
        ensureLoadedLocked()
        notes.values.sortedByDescending { it.updatedAtMs }.toList()
    }

    fun add(subject: String, body: String, tags: String): UserNoteEntry = synchronized(lock) {
        ensureLoadedLocked()
        val id = nextId++
        val entry = UserNoteEntry(
            id = id,
            subject = subject.trim(),
            body = body.trim(),
            tags = tags.trim(),
            updatedAtMs = System.currentTimeMillis(),
        )
        notes[id] = entry
        persistLocked(scrubBeforeRewrite = false)
        entry
    }

    fun edit(id: Long, subject: String, body: String, tags: String): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        if (!notes.containsKey(id)) return false
        notes[id] = UserNoteEntry(
            id = id,
            subject = subject.trim(),
            body = body.trim(),
            tags = tags.trim(),
            updatedAtMs = System.currentTimeMillis(),
        )
        persistLocked(scrubBeforeRewrite = true)
        true
    }

    fun scrubErase(id: Long): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        if (notes.remove(id) == null) return false
        persistLocked(scrubBeforeRewrite = true)
    }

    fun searchBilingual(query: String, topK: Int = 24): List<UserNoteEntry> = synchronized(lock) {
        ensureLoadedLocked()
        val clean = query.trim()
        val all = notes.values.sortedByDescending { it.updatedAtMs }
        if (clean.isEmpty()) return all.take(topK.coerceAtLeast(1))
        val lower = clean.lowercase(Locale.ROOT)
        val normQuery = ArabicTextNormalizer.normalize(clean)
        val tokens = normQuery.split(Regex("\\s+")).filter { it.isNotBlank() }

        all.mapNotNull { note ->
            val combinedRaw = "${note.subject} ${note.body} ${note.tags}"
            val rawLower = combinedRaw.lowercase(Locale.ROOT)
            val normCombined = ArabicTextNormalizer.normalize(combinedRaw)
            var score = 0
            if (rawLower.contains(lower)) score += 10
            if (normQuery.isNotBlank() && normCombined.contains(normQuery)) score += 8
            if (tokens.isNotEmpty()) {
                val matchedTokens = tokens.count { tok -> normCombined.contains(tok) }
                if (matchedTokens == tokens.size) {
                    score += 6
                } else if (matchedTokens > 0) {
                    score += matchedTokens * 2
                }
            }
            if (score > 0) score to note else null
        }
            .sortedWith(compareByDescending<Pair<Int, UserNoteEntry>> { it.first }.thenByDescending { it.second.updatedAtMs })
            .take(topK.coerceAtLeast(1))
            .map { it.second }
    }

    fun journalSizeBytes(): Long = backingFile?.takeIf { it.isFile }?.length() ?: 0L

    companion object {
        /**
         * Overwrites the entire backing file on disk with `0x00` bytes and `fsync`s so erased
         * personal notes leave zero recoverable plaintext bytes in the app-private fallback file.
         */
        fun scrubFileBytesOnDisk(file: File) {
            if (!file.isFile) return
            runCatching {
                val len = file.length()
                if (len <= 0L) return
                val zeros = ByteArray(4096)
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(0L)
                    var remaining = len
                    while (remaining > 0L) {
                        val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                        raf.write(zeros, 0, chunk)
                        remaining -= chunk.toLong()
                    }
                    raf.fd.sync()
                }
            }
        }
    }
}

/**
 * Pure JVM-testable client for Harmony V8's editable bilingual personal memory (`/v1/harmony/notes`
 * backed by bare-metal `q4_notes_mem`, `filesDir/harmony_notes.q4n` mode `0600`) with seamless
 * zero-scrubbing local fallback whenever `:engine` is stopped or unreachable.
 */
class UserNotesClient(
    private val transport: UserNotesHttpTransport = OkHttpUserNotesTransport(),
    private val fallbackStore: LocalScrubbingNotesStore = LocalScrubbingNotesStore(null),
    private val baseUrlOverride: String? = null,
) {

    private fun rootUrl(port: Int): String =
        baseUrlOverride?.trimEnd('/') ?: "http://127.0.0.1:$port"

    /**
     * Migrates any offline notes saved in [LocalScrubbingNotesStore] while `:engine` was stopped
     * into `:engine`'s `/v1/harmony/notes` journal once `:engine` comes online, scrubbing each
     * migrated note from the local fallback file so offline notes never vanish (`#208`).
     */
    suspend fun syncOfflineFallbackToEngine(
        port: Int,
        apiKey: String = "",
    ): Int {
        val pending = fallbackStore.listAll()
        if (pending.isEmpty()) return 0
        var synced = 0
        for (note in pending.sortedBy { it.updatedAtMs }) {
            val payload = JSONObject().apply {
                put("subject", note.subject.take(MAX_SUBJECT_CHARS))
                put("body", note.body.take(MAX_BODY_CHARS))
                put("tags", note.tags.take(MAX_TAGS_CHARS))
            }.toString()
            val resp = transport.request(
                method = "POST",
                url = "${rootUrl(port)}/v1/harmony/notes",
                apiKey = apiKey,
                jsonBody = payload,
            ) ?: break
            if (resp.first in 200..299) {
                fallbackStore.scrubErase(note.id)
                synced++
            } else {
                break
            }
        }
        return synced
    }

    fun clearLocalFallback() {
        fallbackStore.clearAll()
    }

    suspend fun listNotes(
        port: Int,
        apiKey: String = "",
    ): UserNotesListResult {
        val resp = transport.request(
            method = "GET",
            url = "${rootUrl(port)}/v1/harmony/notes",
            apiKey = apiKey,
        )
        if (resp != null) {
            if (resp.first in 200..299) {
                val synced = syncOfflineFallbackToEngine(port, apiKey)
                val finalResp = if (synced > 0) {
                    transport.request(
                        method = "GET",
                        url = "${rootUrl(port)}/v1/harmony/notes",
                        apiKey = apiKey,
                    ) ?: resp
                } else {
                    resp
                }
                val parsed = parseNotesListJson(finalResp.second)
                if (parsed != null) return parsed
                return UserNotesListResult(
                    notes = emptyList(),
                    fromEngine = true,
                    error = "Malformed notes response from engine",
                )
            }
            if (!shouldFallbackToLocalStore(resp.first, resp.second, isSingleItemMutation = false)) {
                return UserNotesListResult(
                    notes = emptyList(),
                    fromEngine = true,
                    error = formatEngineHttpError(resp.first, resp.second),
                )
            }
        }
        val local = fallbackStore.listAll()
        return UserNotesListResult(
            notes = local,
            fromEngine = false,
            totalCount = local.size,
            journalBytes = fallbackStore.journalSizeBytes(),
        )
    }

    suspend fun addNote(
        port: Int,
        apiKey: String = "",
        subject: String,
        body: String,
        tags: String = "",
    ): UserNoteMutationResult {
        val cleanSub = subject.trim().take(MAX_SUBJECT_CHARS)
        val cleanBody = body.trim().take(MAX_BODY_CHARS)
        val cleanTags = tags.trim().take(MAX_TAGS_CHARS)
        if (cleanSub.isEmpty() && cleanBody.isEmpty()) {
            return UserNoteMutationResult(ok = false, error = "Note subject and body cannot both be empty")
        }
        val payload = JSONObject().apply {
            put("subject", cleanSub)
            put("body", cleanBody)
            put("tags", cleanTags)
        }.toString()
        val resp = transport.request(
            method = "POST",
            url = "${rootUrl(port)}/v1/harmony/notes",
            apiKey = apiKey,
            jsonBody = payload,
        )
        if (resp != null) {
            if (resp.first in 200..299) {
                val id = parseMutationId(resp.second)
                return UserNoteMutationResult(ok = true, id = id, fromEngine = true)
            }
            if (!shouldFallbackToLocalStore(resp.first, resp.second, isSingleItemMutation = false)) {
                return UserNoteMutationResult(
                    ok = false,
                    fromEngine = true,
                    scrubbedOnDisk = false,
                    error = formatEngineHttpError(resp.first, resp.second),
                )
            }
        }
        val created = fallbackStore.add(cleanSub, cleanBody, cleanTags)
        return UserNoteMutationResult(ok = true, id = created.id, fromEngine = false)
    }

    suspend fun editNote(
        port: Int,
        apiKey: String = "",
        id: Long,
        subject: String,
        body: String,
        tags: String = "",
    ): UserNoteMutationResult {
        if (id <= 0L) return UserNoteMutationResult(ok = false, error = "Invalid note ID")
        val cleanSub = subject.trim().take(MAX_SUBJECT_CHARS)
        val cleanBody = body.trim().take(MAX_BODY_CHARS)
        val cleanTags = tags.trim().take(MAX_TAGS_CHARS)
        if (cleanSub.isEmpty() && cleanBody.isEmpty()) {
            return UserNoteMutationResult(ok = false, error = "Note subject and body cannot both be empty")
        }
        val payload = JSONObject().apply {
            put("id", id)
            put("subject", cleanSub)
            put("body", cleanBody)
            put("tags", cleanTags)
        }.toString()
        val resp = transport.request(
            method = "PUT",
            url = "${rootUrl(port)}/v1/harmony/notes",
            apiKey = apiKey,
            jsonBody = payload,
        )
        if (resp != null) {
            if (resp.first in 200..299) {
                return UserNoteMutationResult(ok = true, id = id, fromEngine = true, scrubbedOnDisk = true)
            }
            if (!shouldFallbackToLocalStore(resp.first, resp.second, isSingleItemMutation = true)) {
                return UserNoteMutationResult(
                    ok = false,
                    id = id,
                    fromEngine = true,
                    scrubbedOnDisk = false,
                    error = formatEngineHttpError(resp.first, resp.second),
                )
            }
        }
        val edited = fallbackStore.edit(id, cleanSub, cleanBody, cleanTags)
        return UserNoteMutationResult(
            ok = edited,
            id = id,
            fromEngine = false,
            scrubbedOnDisk = edited,
            error = if (edited) "" else "Note not found",
        )
    }

    /**
     * Permanently scrub-erases note [id]: invokes `DELETE /v1/harmony/notes?id=<id>` on the live
     * `:engine` (which volatile-zeroes RAM and atomically rewrites the `0600` journal with zero
     * erased bytes remaining), or zero-overwrites and compacts the app-private fallback store
     * strictly when `:engine` is unreachable or unconfigured (`501`/`503`).
     */
    suspend fun eraseNotePermanently(
        port: Int,
        apiKey: String = "",
        id: Long,
    ): UserNoteMutationResult {
        if (id <= 0L) return UserNoteMutationResult(ok = false, error = "Invalid note ID")
        val resp = transport.request(
            method = "DELETE",
            url = "${rootUrl(port)}/v1/harmony/notes?id=$id",
            apiKey = apiKey,
        )
        if (resp != null) {
            if (resp.first in 200..299) {
                return UserNoteMutationResult(ok = true, id = id, fromEngine = true, scrubbedOnDisk = true)
            }
            if (!shouldFallbackToLocalStore(resp.first, resp.second, isSingleItemMutation = true)) {
                return UserNoteMutationResult(
                    ok = false,
                    id = id,
                    fromEngine = true,
                    scrubbedOnDisk = false,
                    error = formatEngineHttpError(resp.first, resp.second),
                )
            }
        }
        val erased = fallbackStore.scrubErase(id)
        return UserNoteMutationResult(
            ok = erased,
            id = id,
            fromEngine = false,
            scrubbedOnDisk = erased,
            error = if (erased) "" else "Note not found",
        )
    }

    suspend fun searchNotes(
        port: Int,
        apiKey: String = "",
        query: String,
        topK: Int = 20,
        maxBytes: Int = 2_048,
    ): UserNotesQueryResult {
        val clean = query.trim()
        if (clean.isEmpty()) {
            val all = listNotes(port, apiKey)
            return UserNotesQueryResult(notes = all.notes, fromEngine = all.fromEngine, error = all.error)
        }
        val payload = JSONObject().apply {
            put("query", clean)
            put("top_k", topK.coerceIn(1, 64))
            put("max_bytes", maxBytes.coerceIn(256, 8_192))
        }.toString()
        val resp = transport.request(
            method = "POST",
            url = "${rootUrl(port)}/v1/harmony/notes/query",
            apiKey = apiKey,
            jsonBody = payload,
        )
        if (resp != null) {
            if (resp.first in 200..299) {
                val parsed = parseNotesQueryJson(resp.second)
                if (parsed != null) return parsed
                return UserNotesQueryResult(
                    notes = emptyList(),
                    fromEngine = true,
                    error = "Malformed notes query response from engine",
                )
            }
            if (!shouldFallbackToLocalStore(resp.first, resp.second, isSingleItemMutation = false)) {
                return UserNotesQueryResult(
                    notes = emptyList(),
                    fromEngine = true,
                    error = formatEngineHttpError(resp.first, resp.second),
                )
            }
        }
        val hits = fallbackStore.searchBilingual(clean, topK = topK)
        return UserNotesQueryResult(
            notes = hits,
            promptBlock = formatUserNotesPromptBlock(hits, maxBytes = maxBytes),
            fromEngine = false,
        )
    }

    companion object {
        const val NOTES_DB_FILENAME: String = "harmony_notes.q4n"
        const val FALLBACK_NOTES_FILENAME: String = "harmony_notes_fallback.json"
        const val MAX_SUBJECT_CHARS: Int = 160
        const val MAX_BODY_CHARS: Int = 2_000
        const val MAX_TAGS_CHARS: Int = 160

        /**
         * Determines whether a non-2xx engine HTTP response indicates the notes feature/route is
         * genuinely absent or unconfigured (safe to fall back to [LocalScrubbingNotesStore]) vs an
         * authoritative engine failure (`400`/`401`/`403`/`404 note_not_found`/`413`/`500`/`507`)
         * which MUST fail closed to prevent split-brain between `:engine` and fallback disk files.
         */
        fun shouldFallbackToLocalStore(
            httpCode: Int,
            rawBody: String,
            isSingleItemMutation: Boolean,
        ): Boolean {
            if (httpCode == 501 || httpCode == 503) return true
            if (httpCode == 404 && !isSingleItemMutation) {
                val lower = rawBody.lowercase(Locale.ROOT)
                if (!lower.contains("note_not_found") && !lower.contains("not_found")) {
                    return true
                }
                // Engine returns {"error":{"code":"not_found"}} for unknown route on legacy v3.0.1
                // vs explicit note_not_found for an existing route; allow fallback only when route
                // itself is unknown (no "note" mention).
                return !lower.contains("note")
            }
            return false
        }

        private fun formatEngineHttpError(httpCode: Int, rawBody: String): String {
            val detail = runCatching {
                val root = JSONObject(rawBody)
                val errObj = root.optJSONObject("error")
                errObj?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: errObj?.optString("code")?.takeIf { it.isNotBlank() }
                    ?: root.optString("error").takeIf { it.isNotBlank() }
            }.getOrNull().orEmpty()
            return if (detail.isNotBlank()) "HTTP $httpCode: $detail" else "HTTP $httpCode"
        }

        fun parseNotesListJson(rawJson: String): UserNotesListResult? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val root = JSONObject(rawJson)
                val arr = root.optJSONArray("notes") ?: root.optJSONArray("items") ?: JSONArray()
                val items = parseNoteArray(arr)
                val statsObj = root.optJSONObject("stats")
                val statsLive = statsObj?.optInt("live_notes", -1)?.takeIf { it >= 0 }
                val totalCount = (statsLive ?: root.optInt("live_count", root.optInt("count", items.size)))
                    .coerceAtLeast(items.size)
                val statsBytes = statsObj?.optLong("journal_bytes", -1L)?.takeIf { it >= 0L }
                val journalBytes = (statsBytes ?: root.optLong("journal_bytes", 0L)).coerceAtLeast(0L)
                UserNotesListResult(
                    notes = items,
                    fromEngine = true,
                    totalCount = totalCount,
                    journalBytes = journalBytes,
                )
            }.getOrNull()
        }

        fun parseNotesQueryJson(rawJson: String): UserNotesQueryResult? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val root = JSONObject(rawJson)
                val arr = root.optJSONArray("hits") ?: root.optJSONArray("notes") ?: JSONArray()
                val items = parseNoteArray(arr)
                val block = root.optString("prompt_block", root.optString("context_block", "")).trim()
                UserNotesQueryResult(
                    notes = items,
                    promptBlock = block,
                    fromEngine = true,
                )
            }.getOrNull()
        }

        private fun parseNoteArray(arr: JSONArray): List<UserNoteEntry> {
            val out = ArrayList<UserNoteEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optLong("id", obj.optLong("note_id", 0L))
                if (id <= 0L) continue
                val rawMs = obj.optLong("updated_at_ms", obj.optLong("updated_at", -1L))
                val rawSec = obj.optLong("updated_sec", -1L)
                val updatedAtMs = when {
                    rawMs > 0L -> rawMs
                    rawSec > 0L -> rawSec * 1_000L
                    else -> 0L
                }
                out += UserNoteEntry(
                    id = id,
                    subject = obj.optString("subject", "").trim(),
                    body = obj.optString("body", obj.optString("text", "")).trim(),
                    tags = obj.optString("tags", "").trim(),
                    updatedAtMs = updatedAtMs,
                )
            }
            return out
        }

        private fun parseMutationId(rawJson: String): Long = runCatching {
            val obj = JSONObject(rawJson)
            obj.optLong("id", obj.optLong("note_id", 0L))
        }.getOrDefault(0L)

        fun formatUserNotesPromptBlock(notes: List<UserNoteEntry>, maxBytes: Int = 2_048): String {
            if (notes.isEmpty()) return ""
            val sb = StringBuilder("<user_notes>\n")
            val closing = "</user_notes>"
            for (note in notes) {
                val line = buildString {
                    append("- ")
                    if (note.subject.isNotBlank()) {
                        append(note.subject)
                        if (note.body.isNotBlank()) append(": ")
                    }
                    append(note.body)
                    if (note.tags.isNotBlank()) append(" [${note.tags}]")
                    append('\n')
                }
                val candidateBytes = (sb.toString() + line + closing).toByteArray(Charsets.UTF_8).size
                if (candidateBytes > maxBytes) break
                sb.append(line)
            }
            if (sb.length <= "<user_notes>\n".length) return ""
            sb.append(closing)
            return sb.toString()
        }
    }
}
