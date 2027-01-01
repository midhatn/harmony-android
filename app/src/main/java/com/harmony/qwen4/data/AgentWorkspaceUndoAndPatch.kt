// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

/**
 * Match precision tier reported by [FuzzyEditPatch.apply].
 */
enum class EditPatchMatchTier {
    EXACT,
    NORMALIZED_EOL,
    INDENT_TOLERANT,
}

data class EditPatchResult(
    val applied: Boolean,
    val updatedText: String,
    val matchTier: EditPatchMatchTier? = null,
    val matchCount: Int = 0,
    val matchedStartLine: Int = -1,
    val matchedEndLine: Int = -1,
    val error: String = "",
)

/**
 * Clean-room indentation-tolerant surgical text patcher for on-device agent file edits.
 *
 * Cascades strictly in order of precision so quantized local models do not fail edits over
 * CRLF/LF differences or 2-space indentation drift, while still failing closed on ambiguous
 * multi-matches (unless [replaceAll] is explicitly requested):
 * 1. Exact substring match (`EXACT`)
 * 2. Line-ending normalized match (`NORMALIZED_EOL`), preserving the file's dominant EOL style
 * 3. Whole-line trimmed match (`INDENT_TOLERANT`) with automatic relative re-indentation of every
 *    non-blank replacement line, leaving all untouched lines byte-for-byte intact.
 */
object FuzzyEditPatch {

    fun apply(
        original: String,
        search: String,
        replace: String,
        replaceAll: Boolean = false,
    ): EditPatchResult {
        if (search.isEmpty()) {
            return EditPatchResult(
                applied = false,
                updatedText = original,
                error = "Search block must not be empty.",
            )
        }

        // Tier 1: Exact substring match
        val exactIndices = findAllExactOccurrences(original, search)
        if (exactIndices.isNotEmpty()) {
            if (exactIndices.size > 1 && !replaceAll) {
                return EditPatchResult(
                    applied = false,
                    updatedText = original,
                    matchCount = exactIndices.size,
                    error = "Ambiguous exact match (${exactIndices.size} occurrences). Include more surrounding lines or enable replaceAll.",
                )
            }
            val firstIdx = exactIndices.first()
            val startLine = countNewlinesBefore(original, firstIdx) + 1
            val endLine = startLine + countNewlinesIn(search)
            val updated = if (replaceAll) {
                original.replace(search, replace)
            } else {
                buildString(original.length - search.length + replace.length) {
                    append(original, 0, firstIdx)
                    append(replace)
                    append(original, firstIdx + search.length, original.length)
                }
            }
            return EditPatchResult(
                applied = true,
                updatedText = updated,
                matchTier = EditPatchMatchTier.EXACT,
                matchCount = if (replaceAll) exactIndices.size else 1,
                matchedStartLine = startLine,
                matchedEndLine = endLine,
            )
        }

        val dominantEol = detectDominantEol(original)
        val normOriginal = normalizeToLf(original)
        val normSearch = normalizeToLf(search)
        val normReplace = normalizeToLf(replace)

        // Tier 2: EOL-normalized exact match (CRLF / CR vs LF)
        val normIndices = findAllExactOccurrences(normOriginal, normSearch)
        if (normIndices.isNotEmpty()) {
            if (normIndices.size > 1 && !replaceAll) {
                return EditPatchResult(
                    applied = false,
                    updatedText = original,
                    matchCount = normIndices.size,
                    error = "Ambiguous EOL-normalized match (${normIndices.size} occurrences). Include more surrounding lines.",
                )
            }
            val firstIdx = normIndices.first()
            val startLine = countNewlinesBefore(normOriginal, firstIdx) + 1
            val endLine = startLine + countNewlinesIn(normSearch)
            val replacedLf = if (replaceAll) {
                normOriginal.replace(normSearch, normReplace)
            } else {
                buildString(normOriginal.length - normSearch.length + normReplace.length) {
                    append(normOriginal, 0, firstIdx)
                    append(normReplace)
                    append(normOriginal, firstIdx + normSearch.length, normOriginal.length)
                }
            }
            return EditPatchResult(
                applied = true,
                updatedText = restoreEol(replacedLf, dominantEol),
                matchTier = EditPatchMatchTier.NORMALIZED_EOL,
                matchCount = if (replaceAll) normIndices.size else 1,
                matchedStartLine = startLine,
                matchedEndLine = endLine,
            )
        }

        // Tier 3: Indentation-tolerant whole-line match with relative re-indentation
        return applyIndentTolerant(
            original = original,
            normOriginal = normOriginal,
            normSearch = normSearch,
            normReplace = normReplace,
            dominantEol = dominantEol,
            replaceAll = replaceAll,
        )
    }

    private fun applyIndentTolerant(
        original: String,
        normOriginal: String,
        normSearch: String,
        normReplace: String,
        dominantEol: String,
        replaceAll: Boolean,
    ): EditPatchResult {
        val origLines = splitPreservingLines(normOriginal)
        val searchLines = splitPreservingLines(normSearch)
        if (searchLines.isEmpty() || searchLines.all { it.isBlank() }) {
            return EditPatchResult(
                applied = false,
                updatedText = original,
                error = "Search block not found (blank-only search cannot use indentation-tolerant match).",
            )
        }

        val searchTrimmed = searchLines.map { it.trim() }
        val matchStarts = mutableListOf<Int>()
        val window = searchTrimmed.size
        var i = 0
        while (i + window <= origLines.size) {
            var allMatch = true
            for (k in 0 until window) {
                if (origLines[i + k].trim() != searchTrimmed[k]) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) {
                matchStarts += i
                // When replaceAll=false, advance by 1 so overlapping identical-line matches are caught
                // as ambiguous fail-closed; when replaceAll=true, advance by window for non-overlapping edits.
                i += if (replaceAll) window else 1
            } else {
                i++
            }
        }

        if (matchStarts.isEmpty()) {
            return EditPatchResult(
                applied = false,
                updatedText = original,
                error = "Search block not found in target file.",
            )
        }
        if (matchStarts.size > 1 && !replaceAll) {
            return EditPatchResult(
                applied = false,
                updatedText = original,
                matchCount = matchStarts.size,
                error = "Ambiguous indentation-tolerant match (${matchStarts.size} occurrences). Include more surrounding context.",
            )
        }

        val replaceLinesRaw = splitPreservingLines(normReplace)
        val searchBaseIndent = commonNonBlankIndent(searchLines)
        val targets = if (replaceAll) matchStarts else listOf(matchStarts.first())

        val outLines = ArrayList<String>(origLines.size + replaceLinesRaw.size)
        var cursor = 0
        for (start in targets) {
            while (cursor < start) {
                outLines += origLines[cursor++]
            }
            val matchedOrigSlice = origLines.subList(start, start + window)
            val origBaseIndent = commonNonBlankIndent(matchedOrigSlice)
            val reindentedReplace = reindentLines(
                lines = replaceLinesRaw,
                fromBaseIndent = searchBaseIndent,
                toBaseIndent = origBaseIndent,
            )
            // Preserve empty replacement (pure deletion) cleanly
            if (!(normReplace.isEmpty() && replaceLinesRaw.size == 1 && replaceLinesRaw[0].isEmpty())) {
                outLines.addAll(reindentedReplace)
            }
            cursor = start + window
        }
        while (cursor < origLines.size) {
            outLines += origLines[cursor++]
        }

        val joinedLf = outLines.joinToString("\n")
        val finalLf = if (normOriginal.endsWith("\n") && !joinedLf.endsWith("\n") && joinedLf.isNotEmpty()) {
            "$joinedLf\n"
        } else {
            joinedLf
        }
        val firstStart = targets.first()
        return EditPatchResult(
            applied = true,
            updatedText = restoreEol(finalLf, dominantEol),
            matchTier = EditPatchMatchTier.INDENT_TOLERANT,
            matchCount = targets.size,
            matchedStartLine = firstStart + 1,
            matchedEndLine = firstStart + window,
        )
    }

    private fun commonNonBlankIndent(lines: List<String>): String {
        val indents = lines.filter { it.isNotBlank() }.map { leadingWhitespace(it) }
        if (indents.isEmpty()) return ""
        return indents.minByOrNull { it.length }.orEmpty()
    }

    private fun leadingWhitespace(line: String): String {
        var idx = 0
        while (idx < line.length && (line[idx] == ' ' || line[idx] == '\t')) idx++
        return line.substring(0, idx)
    }

    private fun reindentLines(
        lines: List<String>,
        fromBaseIndent: String,
        toBaseIndent: String,
    ): List<String> {
        return lines.map { line ->
            if (line.isBlank()) {
                ""
            } else {
                val stripped = if (fromBaseIndent.isNotEmpty() && line.startsWith(fromBaseIndent)) {
                    line.removePrefix(fromBaseIndent)
                } else {
                    val curIndent = leadingWhitespace(line)
                    val dropLen = minOf(curIndent.length, fromBaseIndent.length)
                    line.substring(dropLen)
                }
                toBaseIndent + stripped
            }
        }
    }

    private fun findAllExactOccurrences(haystack: String, needle: String): List<Int> {
        val out = mutableListOf<Int>()
        var idx = haystack.indexOf(needle, 0)
        while (idx >= 0) {
            out += idx
            idx = haystack.indexOf(needle, idx + needle.length)
        }
        return out
    }

    private fun detectDominantEol(text: String): String {
        var crlf = 0
        var lfOnly = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') {
                crlf++
                i += 2
                continue
            } else if (ch == '\n') {
                lfOnly++
            }
            i++
        }
        return if (crlf > lfOnly) "\r\n" else "\n"
    }

    private fun normalizeToLf(text: String): String =
        text.replace("\r\n", "\n").replace('\r', '\n')

    private fun restoreEol(lfText: String, dominantEol: String): String =
        if (dominantEol == "\r\n") lfText.replace("\n", "\r\n") else lfText

    private fun splitPreservingLines(lfText: String): List<String> {
        if (lfText.isEmpty()) return listOf("")
        val trimmedTrailingNl = if (lfText.endsWith("\n")) lfText.dropLast(1) else lfText
        return trimmedTrailingNl.split('\n')
    }

    private fun countNewlinesBefore(text: String, exclusiveIndex: Int): Int {
        var count = 0
        val limit = exclusiveIndex.coerceIn(0, text.length)
        for (i in 0 until limit) {
            if (text[i] == '\n') count++
        }
        return count
    }

    private fun countNewlinesIn(text: String): Int {
        var count = 0
        for (i in text.indices) {
            if (text[i] == '\n') count++
        }
        return count
    }
}

enum class UndoMutationKind(val wire: String) {
    CREATE("create"),
    MODIFY("modify"),
    DELETE("delete"),
    MOVE("move");

    companion object {
        fun fromWire(raw: String): UndoMutationKind =
            entries.firstOrNull { it.wire.equals(raw.trim(), ignoreCase = true) } ?: MODIFY
    }
}

data class AgentUndoEntry(
    val id: String,
    val batchId: String,
    val timestampMs: Long,
    val kind: UndoMutationKind,
    val workspaceTreeUri: String,
    val relativePath: String,
    val previousRelativePath: String = "",
    val mimeType: String = "application/octet-stream",
    val hadPreviousBytes: Boolean = false,
    val snapshotFilename: String = "",
    val summary: String = "",
)

data class AgentUndoRollbackResult(
    val success: Boolean,
    val batchId: String,
    val restoredPaths: List<String>,
    val errors: List<String> = emptyList(),
)

/**
 * Pure-JVM callback interface decoupling [AgentWorkspaceUndoStore] rollback logic from Android's
 * `DocumentsContract` / `ContentResolver` so rollback semantics are exhaustively unit-tested on JVM.
 */
interface WorkspaceUndoApplicator {
    fun writeFileBytes(relativePath: String, mimeType: String, bytes: ByteArray): Boolean
    fun deleteFile(relativePath: String): Boolean
    fun moveFile(fromRelativePath: String, toRelativePath: String): Boolean
}

/**
 * Clean-room atomic file undo stack persisted strictly in app-private storage (`<filesDir>/agent-undo`),
 * completely invisible to agent workspace tools, workspace-root fenced via [SafPathSecurity], and
 * bounded at [maxSteps] (`20` steps) with per-snapshot byte cap (`4 MiB`).
 *
 * Supports single-file mutations (`CREATE`, `MODIFY`, `DELETE`, `MOVE`) and multi-file atomic
 * folder/refactor batches sharing a `batchId`, rolling back in strict reverse chronological order.
 */
class AgentWorkspaceUndoStore(
    private val undoRootDir: File,
    private val maxSteps: Int = MAX_UNDO_STEPS,
    private val maxSnapshotBytes: Int = MAX_SNAPSHOT_BYTES,
) {
    private val lock = Any()
    private val indexFile: File = File(undoRootDir, INDEX_FILENAME)
    private val snapshotsDir: File = File(undoRootDir, SNAPSHOTS_SUBDIR)

    fun newBatchId(): String = "batch_${UUID.randomUUID().toString().replace("-", "").take(12)}"

    /**
     * Records a pre-mutation snapshot for [relativePath] inside [workspace].
     * Strictly rejects any path escaping [workspace] via [SafPathSecurity.resolveSafeChildDocumentId],
     * rejects oversized snapshots (`> maxSnapshotBytes`) fail-closed, writes snapshot & index atomically,
     * and prunes evicted entries past [maxSteps].
     */
    fun recordMutation(
        workspace: SafWorkspaceInfo,
        kind: UndoMutationKind,
        relativePath: String,
        previousBytes: ByteArray? = null,
        previousRelativePath: String = "",
        mimeType: String = "application/octet-stream",
        batchId: String = newBatchId(),
        summary: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): AgentUndoEntry? = synchronized(lock) {
        if (!workspace.isConfigured) return null
        val normPath = normalizeSafeRelativePath(workspace, relativePath) ?: return null
        val normPrevPath = if (kind == UndoMutationKind.MOVE) {
            normalizeSafeRelativePath(workspace, previousRelativePath) ?: return null
        } else {
            ""
        }
        if (previousBytes != null && previousBytes.size > maxSnapshotBytes) {
            return null
        }

        undoRootDir.mkdirs()
        snapshotsDir.mkdirs()

        val entryId = "undo_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        var snapName = ""
        if (previousBytes != null) {
            snapName = "$entryId.bin"
            val snapFile = File(snapshotsDir, snapName)
            if (!writeBytesAtomically(snapFile, previousBytes)) {
                return null
            }
        }

        val entry = AgentUndoEntry(
            id = entryId,
            batchId = batchId.ifBlank { newBatchId() },
            timestampMs = nowMs,
            kind = kind,
            workspaceTreeUri = workspace.treeUriString,
            relativePath = normPath,
            previousRelativePath = normPrevPath,
            mimeType = mimeType.ifBlank { "application/octet-stream" },
            hadPreviousBytes = previousBytes != null,
            snapshotFilename = snapName,
            summary = summary.ifBlank { "${kind.wire} $normPath" },
        )

        val entries = loadEntriesLocked().toMutableList()
        entries += entry
        val pruned = pruneToMaxStepsLocked(entries)
        if (!saveEntriesLocked(pruned)) {
            if (snapName.isNotEmpty()) runCatching { File(snapshotsDir, snapName).delete() }
            return null
        }
        entry
    }

    fun listEntries(workspaceTreeUri: String? = null): List<AgentUndoEntry> = synchronized(lock) {
        val all = loadEntriesLocked()
        if (workspaceTreeUri.isNullOrBlank()) all else all.filter { it.workspaceTreeUri == workspaceTreeUri }
    }

    fun hasUndoForWorkspace(workspaceTreeUri: String): Boolean = synchronized(lock) {
        workspaceTreeUri.isNotBlank() && loadEntriesLocked().any { it.workspaceTreeUri == workspaceTreeUri }
    }

    fun peekLatestSummary(workspaceTreeUri: String): String = synchronized(lock) {
        if (workspaceTreeUri.isBlank()) return ""
        val matching = loadEntriesLocked().filter { it.workspaceTreeUri == workspaceTreeUri }
        val latest = matching.lastOrNull() ?: return ""
        val batchCount = matching.count { it.batchId == latest.batchId }
        if (batchCount > 1) "${latest.summary} (+${batchCount - 1})" else latest.summary
    }

    fun readSnapshotBytes(entry: AgentUndoEntry): ByteArray? = synchronized(lock) {
        if (!entry.hadPreviousBytes || entry.snapshotFilename.isBlank()) return null
        val snap = resolveSafeSnapshotFile(entry.snapshotFilename) ?: return null
        if (!snap.isFile) return null
        runCatching { snap.readBytes() }.getOrNull()
    }

    /**
     * Rolls back the most recent `batchId` belonging to [workspace] in reverse chronological order.
     * Pops rolled-back entries and deletes their snapshot blobs only when every entry in the batch
     * succeeded (so a failed SAF I/O leaves the snapshot intact for retry).
     */
    fun undoLastBatch(
        workspace: SafWorkspaceInfo,
        applicator: WorkspaceUndoApplicator,
    ): AgentUndoRollbackResult = synchronized(lock) {
        if (!workspace.isConfigured) {
            return AgentUndoRollbackResult(false, "", emptyList(), listOf("Workspace not configured."))
        }
        val all = loadEntriesLocked().toMutableList()
        val lastIdx = all.indexOfLast { it.workspaceTreeUri == workspace.treeUriString }
        if (lastIdx < 0) {
            return AgentUndoRollbackResult(false, "", emptyList(), listOf("Nothing to undo for this workspace."))
        }
        val targetBatchId = all[lastIdx].batchId
        val batchEntries = all.filter {
            it.workspaceTreeUri == workspace.treeUriString && it.batchId == targetBatchId
        }

        val restored = mutableListOf<String>()
        val errors = mutableListOf<String>()

        // Apply rollback strictly in reverse order of mutation
        for (entry in batchEntries.asReversed()) {
            // Re-verify path confinement before touching workspace
            if (SafPathSecurity.resolveSafeChildDocumentId(workspace, entry.relativePath) == null) {
                errors += "Rejected unsafe undo path: ${entry.relativePath}"
                continue
            }
            val ok = when (entry.kind) {
                UndoMutationKind.CREATE -> applicator.deleteFile(entry.relativePath)
                UndoMutationKind.MODIFY, UndoMutationKind.DELETE -> {
                    val bytes = readSnapshotBytes(entry)
                    if (bytes == null) {
                        errors += "Missing snapshot bytes for ${entry.relativePath}"
                        false
                    } else {
                        applicator.writeFileBytes(entry.relativePath, entry.mimeType, bytes)
                    }
                }
                UndoMutationKind.MOVE -> {
                    if (SafPathSecurity.resolveSafeChildDocumentId(workspace, entry.previousRelativePath) == null) {
                        errors += "Rejected unsafe previous move path: ${entry.previousRelativePath}"
                        false
                    } else {
                        val movedBack = applicator.moveFile(entry.relativePath, entry.previousRelativePath)
                        if (!movedBack) {
                            false
                        } else if (entry.hadPreviousBytes) {
                            val overwritten = readSnapshotBytes(entry)
                            if (overwritten == null) {
                                errors += "Missing overwritten snapshot bytes for ${entry.relativePath}"
                                false
                            } else {
                                val restoredTarget = applicator.writeFileBytes(
                                    entry.relativePath,
                                    entry.mimeType,
                                    overwritten,
                                )
                                if (!restoredTarget) {
                                    errors += "Failed restoring overwritten target ${entry.relativePath}"
                                }
                                restoredTarget
                            }
                        } else {
                            true
                        }
                    }
                }
            }
            if (ok) {
                restored += entry.relativePath
            } else if (errors.none { it.contains(entry.relativePath) }) {
                errors += "Failed restoring ${entry.relativePath}"
            }
        }

        if (errors.isEmpty()) {
            val batchIdsToRemove = batchEntries.map { it.id }.toSet()
            all.removeAll { it.id in batchIdsToRemove }
            saveEntriesLocked(all)
            for (e in batchEntries) {
                deleteSnapshotLocked(e.snapshotFilename)
            }
            AgentUndoRollbackResult(
                success = true,
                batchId = targetBatchId,
                restoredPaths = restored,
            )
        } else {
            AgentUndoRollbackResult(
                success = false,
                batchId = targetBatchId,
                restoredPaths = restored,
                errors = errors,
            )
        }
    }

    fun clearForWorkspace(workspaceTreeUri: String) {
        synchronized(lock) {
            if (workspaceTreeUri.isBlank()) return
            val all = loadEntriesLocked().toMutableList()
            val toRemove = all.filter { it.workspaceTreeUri == workspaceTreeUri }
            if (toRemove.isEmpty()) return
            all.removeAll { it.workspaceTreeUri == workspaceTreeUri }
            saveEntriesLocked(all)
            for (e in toRemove) {
                deleteSnapshotLocked(e.snapshotFilename)
            }
        }
    }

    fun clearAll() = synchronized(lock) {
        runCatching {
            if (undoRootDir.isDirectory) {
                undoRootDir.walkBottomUp().forEach { f ->
                    if (f != undoRootDir) runCatching { f.delete() }
                }
            }
        }
    }

    private fun normalizeSafeRelativePath(workspace: SafWorkspaceInfo, rawPath: String): String? {
        if (SafPathSecurity.resolveSafeChildDocumentId(workspace, rawPath) == null) return null
        val clean = rawPath.trim().trimStart('/').trimEnd('/')
        if (clean.isEmpty()) return null
        return clean
    }

    private fun resolveSafeSnapshotFile(filename: String): File? {
        if (filename.isBlank() || filename.contains('/') || filename.contains('\\') || filename.contains("..")) {
            return null
        }
        val f = File(snapshotsDir, filename)
        val canonDir = runCatching { snapshotsDir.canonicalFile }.getOrNull() ?: return null
        val canonFile = runCatching { f.canonicalFile }.getOrNull() ?: return null
        return if (canonFile.path.startsWith("${canonDir.path}${File.separator}")) canonFile else null
    }

    private fun deleteSnapshotLocked(filename: String) {
        if (filename.isBlank()) return
        resolveSafeSnapshotFile(filename)?.let { runCatching { if (it.isFile) it.delete() } }
    }

    private fun pruneToMaxStepsLocked(entries: MutableList<AgentUndoEntry>): List<AgentUndoEntry> {
        val cap = maxSteps.coerceAtLeast(1)
        // Count distinct batches (oldest batch evicted first so multi-file batches stay atomic)
        while (true) {
            val distinctBatches = entries.map { it.batchId }.distinct()
            if (distinctBatches.size <= cap) break
            val oldestBatch = distinctBatches.first()
            val evicted = entries.filter { it.batchId == oldestBatch }
            entries.removeAll { it.batchId == oldestBatch }
            for (e in evicted) {
                deleteSnapshotLocked(e.snapshotFilename)
            }
        }
        return entries
    }

    private fun loadEntriesLocked(): List<AgentUndoEntry> {
        if (!indexFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "").trim()
                    val batchId = o.optString("batch_id", "").trim()
                    val treeUri = o.optString("workspace_tree_uri", "").trim()
                    val relPath = o.optString("relative_path", "").trim()
                    if (id.isEmpty() || batchId.isEmpty() || treeUri.isEmpty() || relPath.isEmpty()) continue
                    add(
                        AgentUndoEntry(
                            id = id,
                            batchId = batchId,
                            timestampMs = o.optLong("timestamp_ms", 0L),
                            kind = UndoMutationKind.fromWire(o.optString("kind", "modify")),
                            workspaceTreeUri = treeUri,
                            relativePath = relPath,
                            previousRelativePath = o.optString("previous_relative_path", ""),
                            mimeType = o.optString("mime_type", "application/octet-stream"),
                            hadPreviousBytes = o.optBoolean("had_previous_bytes", false),
                            snapshotFilename = o.optString("snapshot_filename", ""),
                            summary = o.optString("summary", ""),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveEntriesLocked(entries: List<AgentUndoEntry>): Boolean {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("batch_id", e.batchId)
                    put("timestamp_ms", e.timestampMs)
                    put("kind", e.kind.wire)
                    put("workspace_tree_uri", e.workspaceTreeUri)
                    put("relative_path", e.relativePath)
                    put("previous_relative_path", e.previousRelativePath)
                    put("mime_type", e.mimeType)
                    put("had_previous_bytes", e.hadPreviousBytes)
                    put("snapshot_filename", e.snapshotFilename)
                    put("summary", e.summary)
                },
            )
        }
        return writeBytesAtomically(indexFile, arr.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray): Boolean {
        return runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    runCatching { tmp.delete() }
                }
                true
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }.getOrDefault(false)
    }

    companion object {
        const val UNDO_DIR_NAME: String = "agent-undo"
        const val INDEX_FILENAME: String = "undo_index.json"
        const val SNAPSHOTS_SUBDIR: String = "snapshots"
        const val MAX_UNDO_STEPS: Int = 20
        const val MAX_SNAPSHOT_BYTES: Int = 4 * 1024 * 1024 // 4 MiB per file snapshot

        fun defaultForContext(context: Context): AgentWorkspaceUndoStore =
            AgentWorkspaceUndoStore(File(context.applicationContext.filesDir, UNDO_DIR_NAME))
    }
}

/**
 * Android Storage Access Framework (`DocumentsContract`) file patch & rollback bridge backed by
 * [SafPathSecurity], [FuzzyEditPatch], and [AgentWorkspaceUndoStore] (`+0` permissions!).
 */
object SafWorkspaceFileOps {

    fun buildContainedChildDocUri(workspace: SafWorkspaceInfo, relativePath: String): Uri? {
        val childDocId = SafPathSecurity.resolveSafeChildDocumentId(workspace, relativePath) ?: return null
        val treeUri = Uri.parse(workspace.treeUriString)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
        return docUri.takeIf { SafPathSecurity.isUriContainedInWorkspace(workspace, it.toString()) }
    }

    /**
     * Reads up to [maxBytes] from [input], failing closed (`null`) if the stream exceeds [maxBytes]
     * so huge SAF files can never trigger OOM before the 4 MiB undo cap check.
     */
    internal fun readBoundedBytesOrNull(input: java.io.InputStream, maxBytes: Int): ByteArray? {
        if (maxBytes < 0) return null
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 65_536).coerceAtLeast(1024))
        val buf = ByteArray(16_384)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun applyFuzzyPatchToSafFile(
        context: Context,
        workspace: SafWorkspaceInfo,
        relativePath: String,
        search: String,
        replace: String,
        undoStore: AgentWorkspaceUndoStore,
        replaceAll: Boolean = false,
        mimeType: String = "text/plain",
        batchId: String = undoStore.newBatchId(),
    ): EditPatchResult {
        val docUri = buildContainedChildDocUri(workspace, relativePath)
            ?: return EditPatchResult(false, "", error = "Rejected unsafe workspace path: $relativePath")
        val resolver = context.contentResolver
        var exceededCap = false
        val originalBytes = runCatching {
            resolver.openInputStream(docUri)?.use { inp ->
                readBoundedBytesOrNull(inp, AgentWorkspaceUndoStore.MAX_SNAPSHOT_BYTES).also {
                    if (it == null) exceededCap = true
                }
            }
        }.getOrNull() ?: return EditPatchResult(
            false,
            "",
            error = if (exceededCap) {
                "Workspace file exceeds 4 MiB undo snapshot cap: $relativePath"
            } else {
                "Could not read workspace file: $relativePath"
            },
        )

        val originalText = String(originalBytes, Charsets.UTF_8)
        val patch = FuzzyEditPatch.apply(
            original = originalText,
            search = search,
            replace = replace,
            replaceAll = replaceAll,
        )
        if (!patch.applied) return patch

        val snapshotEntry = undoStore.recordMutation(
            workspace = workspace,
            kind = UndoMutationKind.MODIFY,
            relativePath = relativePath,
            previousBytes = originalBytes,
            mimeType = mimeType,
            batchId = batchId,
            summary = "Patched $relativePath (${patch.matchTier?.name?.lowercase(Locale.ROOT) ?: "edit"})",
        ) ?: return EditPatchResult(
            applied = false,
            updatedText = originalText,
            error = "Could not persist pre-edit undo snapshot for $relativePath (file may exceed 4 MiB undo cap).",
        )

        val wrote = runCatching {
            resolver.openOutputStream(docUri, "wt")?.use { out ->
                out.write(patch.updatedText.toByteArray(Charsets.UTF_8))
                out.flush()
            } != null
        }.getOrDefault(false)

        if (!wrote) {
            return EditPatchResult(
                applied = false,
                updatedText = originalText,
                error = "Failed writing patched content to $relativePath (snapshot ${snapshotEntry.id} preserved).",
            )
        }
        return patch
    }

    /**
     * Pure JVM-testable bounded move helper (#243.8): opens the source stream FIRST (never creating
     * an empty destination when source is missing), reads at most [maxBytes] to prevent OOM on huge
     * files, writes the destination, and deletes the source only after the write succeeds.
     */
    internal fun moveBoundedViaOps(
        openSource: () -> java.io.InputStream?,
        writeDest: (ByteArray) -> Boolean,
        deleteSource: () -> Boolean,
        maxBytes: Int = AgentWorkspaceUndoStore.MAX_SNAPSHOT_BYTES,
    ): Boolean {
        val bytes = runCatching {
            openSource()?.use { inp -> readBoundedBytesOrNull(inp, maxBytes) }
        }.getOrNull() ?: return false
        if (!writeDest(bytes)) return false
        return deleteSource()
    }

    fun undoLastBatchInSafWorkspace(
        context: Context,
        workspace: SafWorkspaceInfo,
        undoStore: AgentWorkspaceUndoStore,
    ): AgentUndoRollbackResult {
        val resolver = context.contentResolver
        val applicator = object : WorkspaceUndoApplicator {
            override fun writeFileBytes(relativePath: String, mimeType: String, bytes: ByteArray): Boolean {
                val targetUri = buildContainedChildDocUri(workspace, relativePath) ?: return false
                val wroteExisting = runCatching {
                    resolver.openOutputStream(targetUri, "wt")?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } != null
                }.getOrDefault(false)
                if (wroteExisting) return true

                // Re-create deleted file in its parent directory strictly inside the SAF tree
                val clean = relativePath.trim().trimStart('/').trimEnd('/')
                val parentRel = if (clean.contains('/')) clean.substringBeforeLast('/') else ""
                val displayName = clean.substringAfterLast('/')
                val parentUri = buildContainedChildDocUri(workspace, parentRel) ?: return false
                return runCatching {
                    val created = DocumentsContract.createDocument(resolver, parentUri, mimeType, displayName)
                        ?: return@runCatching false
                    if (!SafPathSecurity.isUriContainedInWorkspace(workspace, created.toString())) return@runCatching false
                    resolver.openOutputStream(created, "wt")?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } != null
                }.getOrDefault(false)
            }

            override fun deleteFile(relativePath: String): Boolean {
                val targetUri = buildContainedChildDocUri(workspace, relativePath) ?: return false
                return runCatching { DocumentsContract.deleteDocument(resolver, targetUri) }.getOrDefault(false)
            }

            override fun moveFile(fromRelativePath: String, toRelativePath: String): Boolean {
                val srcUri = buildContainedChildDocUri(workspace, fromRelativePath) ?: return false
                return moveBoundedViaOps(
                    openSource = { resolver.openInputStream(srcUri) },
                    writeDest = { bytes -> writeFileBytes(toRelativePath, "application/octet-stream", bytes) },
                    deleteSource = { deleteFile(fromRelativePath) },
                    maxBytes = AgentWorkspaceUndoStore.MAX_SNAPSHOT_BYTES,
                )
            }
        }
        return undoStore.undoLastBatch(workspace, applicator)
    }
}
