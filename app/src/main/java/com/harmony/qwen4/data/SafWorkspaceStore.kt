// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import java.net.URLDecoder
import java.util.Locale

data class SafWorkspaceInfo(
    val treeUriString: String = "",
    val displayName: String = "",
    val authority: String = "",
    val rootTreeDocId: String = "",
) {
    val isConfigured: Boolean
        get() = treeUriString.isNotBlank() && authority.isNotBlank() && rootTreeDocId.isNotBlank()
}

/**
 * Pure JVM-testable Storage Access Framework (`SAF`) URI containment & path-traversal guard.
 *
 * Allows the user to optionally pick ONE local folder via `Intent.ACTION_OPEN_DOCUMENT_TREE`
 * (zero `MANAGE_EXTERNAL_STORAGE`!) and enforces strict containment for Harmony agents & `@me` MCP:
 * - Rejects `file://`, `http://`, `https://`, `javascript:`, or non-`content://` URIs.
 * - Rejects `..`, `%2e%2e`, backslashes `\`, NUL bytes, leading `/` absolute paths, and authority mismatches.
 * - Verifies child document IDs stay strictly inside the persisted root tree document ID prefix.
 */
object SafPathSecurity {

    private val FORBIDDEN_RAW_PATTERNS = listOf("..", "\\", "\u0000")

    fun parseTreeUriMetadata(treeUriString: String): SafWorkspaceInfo? {
        val raw = treeUriString.trim()
        if (!raw.startsWith("content://", ignoreCase = true)) return null
        val afterScheme = raw.substring("content://".length)
        val slash = afterScheme.indexOf('/')
        if (slash <= 0) return null
        val authority = afterScheme.substring(0, slash).trim()
        val path = afterScheme.substring(slash)
        val treeMarker = "/tree/"
        val treeIdx = path.indexOf(treeMarker)
        if (treeIdx < 0) return null
        val encodedTreeId = path.substring(treeIdx + treeMarker.length).substringBefore('/')
        if (encodedTreeId.isBlank()) return null
        val decodedTreeId = decodeStrict(encodedTreeId) ?: return null
        if (containsTraversalOrUnsafe(decodedTreeId)) return null
        val display = decodedTreeId.substringAfterLast(':').substringAfterLast('/').ifBlank { decodedTreeId }
        return SafWorkspaceInfo(
            treeUriString = raw,
            displayName = display,
            authority = authority,
            rootTreeDocId = decodedTreeId,
        )
    }

    /**
     * Resolves a user/agent-supplied relative path strictly inside [workspace] and returns
     * the normalized child SAF document ID, or `null` on ANY traversal/escape attempt.
     */
    fun resolveSafeChildDocumentId(workspace: SafWorkspaceInfo, relativePath: String): String? {
        if (!workspace.isConfigured) return null
        val decoded = decodeMultiPass(relativePath) ?: return null
        val trimmed = decoded.trim()
        if (trimmed.isEmpty()) return workspace.rootTreeDocId
        if (trimmed.startsWith("/") || trimmed.startsWith("\\") || trimmed.contains(':')) return null
        if (containsTraversalOrUnsafe(trimmed)) return null

        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return workspace.rootTreeDocId
        for (seg in segments) {
            if (seg == "." || seg == ".." || seg.contains('\u0000') || seg.contains('\\')) {
                return null
            }
        }
        val base = workspace.rootTreeDocId.trimEnd('/')
        val sep = if (base.endsWith(":")) "" else "/"
        val candidate = base + sep + segments.joinToString("/")
        return candidate.takeIf { isDocumentIdContainedInRoot(workspace.rootTreeDocId, it) }
    }

    /**
     * Validates that a candidate `content://` document URI belongs strictly to [workspace]'s
     * authority and root tree document ID (rejecting arbitrary external URIs or sibling folders!).
     */
    fun isUriContainedInWorkspace(workspace: SafWorkspaceInfo, candidateUriString: String): Boolean {
        if (!workspace.isConfigured) return false
        val raw = candidateUriString.trim()
        if (!raw.startsWith("content://", ignoreCase = true)) return false
        val afterScheme = raw.substring("content://".length)
        val slash = afterScheme.indexOf('/')
        if (slash <= 0) return false
        val authority = afterScheme.substring(0, slash).trim()
        if (!authority.equals(workspace.authority, ignoreCase = true)) return false

        val path = afterScheme.substring(slash)
        val docMarker = "/document/"
        val treeMarker = "/tree/"
        val encodedDocId = when {
            path.contains(docMarker) -> path.substringAfter(docMarker).substringBefore('?')
            path.contains(treeMarker) -> path.substringAfter(treeMarker).substringBefore('?')
            else -> return false
        }
        val decodedDocId = decodeMultiPass(encodedDocId) ?: return false
        if (containsTraversalOrUnsafe(decodedDocId)) return false
        return isDocumentIdContainedInRoot(workspace.rootTreeDocId, decodedDocId)
    }

    fun isDocumentIdContainedInRoot(rootTreeDocId: String, candidateDocId: String): Boolean {
        val root = rootTreeDocId.trim().trimEnd('/')
        val cand = candidateDocId.trim().trimEnd('/')
        if (root.isEmpty() || cand.isEmpty()) return false
        if (containsTraversalOrUnsafe(cand)) return false
        if (cand == root) return true
        return if (root.endsWith(":")) {
            cand.startsWith(root)
        } else {
            cand.startsWith("$root/")
        }
    }

    private fun containsTraversalOrUnsafe(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        for (bad in FORBIDDEN_RAW_PATTERNS) {
            if (lower.contains(bad)) return true
        }
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c")) return true
        val parts = text.split('/', '\\')
        return parts.any { it == ".." || it == "." }
    }

    private fun decodeStrict(s: String): String? = runCatching {
        URLDecoder.decode(s, "UTF-8")
    }.getOrNull()

    private fun decodeMultiPass(raw: String): String? {
        var cur = raw
        repeat(2) {
            val next = decodeStrict(cur) ?: return null
            if (next == cur) return cur
            cur = next
        }
        return cur
    }
}

/**
 * Persists a single user-picked Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`) workspace
 * folder with persistable read/write URI permissions (ZERO `MANAGE_EXTERNAL_STORAGE`!).
 */
class SafWorkspaceStore(
    private val prefs: SharedPreferences,
    private val appContext: Context? = null,
) {
    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        appContext = context.applicationContext,
    )

    fun loadWorkspace(): SafWorkspaceInfo {
        val uriStr = prefs.getString(KEY_TREE_URI, "").orEmpty().trim()
        if (uriStr.isEmpty()) return SafWorkspaceInfo()
        return SafPathSecurity.parseTreeUriMetadata(uriStr) ?: SafWorkspaceInfo()
    }

    fun saveWorkspaceUri(treeUri: Uri): SafWorkspaceInfo? {
        val uriStr = treeUri.toString()
        val parsed = SafPathSecurity.parseTreeUriMetadata(uriStr) ?: return null
        val ctx = appContext
        if (ctx != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { ctx.contentResolver.takePersistableUriPermission(treeUri, flags) }
        }
        prefs.edit().putString(KEY_TREE_URI, parsed.treeUriString).apply()
        return parsed
    }

    fun clearWorkspace() {
        val prev = prefs.getString(KEY_TREE_URI, "").orEmpty()
        val ctx = appContext
        if (ctx != null && prev.isNotBlank()) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { ctx.contentResolver.releasePersistableUriPermission(Uri.parse(prev), flags) }
        }
        prefs.edit().remove(KEY_TREE_URI).apply()
    }

    companion object {
        const val PREFS_NAME = "harmony_saf_workspace"
        private const val KEY_TREE_URI = "workspace_tree_uri"

        fun buildOpenDocumentTreeIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, null as Uri?)
        }
    }
}
