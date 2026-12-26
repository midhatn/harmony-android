// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.harmony.qwen4.data.IncomingIntentParser
import java.util.Locale

/**
 * Invisible `Theme.NoDisplay` task-isolating trampoline for external Android entrypoints
 * (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`, `ACTION_PROCESS_TEXT`, and `ACTION_VIEW` for
 * `harmony-mcp://pair`).
 *
 * By hosting these external intent-filters here instead of on [MainActivity], sharing from
 * messaging apps, browsers, or file managers never stacks a duplicate Harmony task inside the
 * sender's activity stack. All incoming URIs are filtered through [isSafeIncomingShareUri]
 * (including `;`-delimited multi-authority validation and `ClipData` fallback) and forwarded to
 * [MainActivity] with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_SINGLE_TOP | FLAG_ACTIVITY_CLEAR_TOP
 * | FLAG_GRANT_READ_URI_PERMISSION`.
 */
class ShareTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val incoming = intent ?: return
            val payload = normalizeIncomingIntent(incoming, packageName) ?: return
            val forward = buildForwardIntent(payload)
            try {
                startActivity(forward)
            } catch (_: SecurityException) {
                // Retry without cross-task URI grant/ClipData if the sender revoked read access early.
                val fallback = buildForwardIntent(payload, includeUriGrants = false)
                runCatching { startActivity(fallback) }
            }
        } finally {
            finish()
        }
    }

    private fun buildForwardIntent(
        payload: NormalizedSharePayload,
        includeUriGrants: Boolean = true,
    ): Intent = Intent(this, MainActivity::class.java).apply {
        action = payload.action
        flags = if (includeUriGrants) FORWARD_FLAGS else FORWARD_FLAGS_WITHOUT_URI_GRANT
        putExtra(EXTRA_FROM_SHARE_TRAMPOLINE, true)

        when (payload.action) {
            Intent.ACTION_VIEW -> {
                payload.deepLinkUri?.let { data = Uri.parse(it) }
            }
            Intent.ACTION_PROCESS_TEXT -> {
                type = payload.mimeType.ifBlank { "text/plain" }
                if (payload.processText.isNotEmpty()) {
                    putExtra(Intent.EXTRA_PROCESS_TEXT, payload.processText)
                }
                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, payload.processTextReadOnly)
            }
            Intent.ACTION_SEND -> {
                type = payload.mimeType.ifBlank { "*/*" }
                if (payload.extraText.isNotEmpty()) {
                    putExtra(Intent.EXTRA_TEXT, payload.extraText)
                }
                if (payload.extraSubject.isNotEmpty()) {
                    putExtra(Intent.EXTRA_SUBJECT, payload.extraSubject)
                }
                if (includeUriGrants && payload.safeContentUris.isNotEmpty()) {
                    val primaryUri = Uri.parse(payload.safeContentUris.first())
                    putExtra(Intent.EXTRA_STREAM, primaryUri)
                    clipData = buildUriClipData(payload.safeContentUris.take(1))
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                type = payload.mimeType.ifBlank { "*/*" }
                if (payload.extraText.isNotEmpty()) {
                    putExtra(Intent.EXTRA_TEXT, payload.extraText)
                }
                if (payload.extraSubject.isNotEmpty()) {
                    putExtra(Intent.EXTRA_SUBJECT, payload.extraSubject)
                }
                if (includeUriGrants && payload.safeContentUris.isNotEmpty()) {
                    val parsedUris = ArrayList(payload.safeContentUris.map { Uri.parse(it) })
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, parsedUris)
                    clipData = buildUriClipData(payload.safeContentUris)
                }
            }
        }
    }

    private fun buildUriClipData(uriStrings: List<String>): ClipData? {
        if (uriStrings.isEmpty()) return null
        val first = Uri.parse(uriStrings.first())
        val clip = ClipData.newRawUri("harmony_shared_uri", first)
        for (idx in 1 until uriStrings.size) {
            clip.addItem(ClipData.Item(Uri.parse(uriStrings[idx])))
        }
        return clip
    }

    @Suppress("DEPRECATION")
    private fun normalizeIncomingIntent(incoming: Intent, ownPackageName: String): NormalizedSharePayload? {
        val action = incoming.action
        val extraStreamSingle = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                incoming.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        }.getOrNull()?.toString()

        val extraStreamMultiple = if (action == Intent.ACTION_SEND_MULTIPLE) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    incoming.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                }
            }.getOrNull()?.mapNotNull { it?.toString() }.orEmpty()
        } else {
            emptyList()
        }

        val clipUris = mutableListOf<String>()
        val clipTexts = mutableListOf<String>()
        val clip = incoming.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                val item = clip.getItemAt(i) ?: continue
                item.uri?.toString()?.let { clipUris += it }
                item.text?.toString()?.takeIf { it.isNotBlank() }?.let { clipTexts += it }
            }
        }

        return resolveSharePayload(
            action = action,
            mimeType = incoming.type,
            extraText = runCatching { incoming.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull(),
            extraSubject = runCatching { incoming.getStringExtra(Intent.EXTRA_SUBJECT) }.getOrNull(),
            processText = runCatching { incoming.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) }.getOrNull(),
            processTextReadOnly = runCatching {
                incoming.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            }.getOrDefault(true),
            extraStreamSingle = extraStreamSingle,
            extraStreamMultiple = extraStreamMultiple,
            clipDataUris = clipUris,
            clipDataTexts = clipTexts,
            dataUri = incoming.dataString,
            ownPackageName = ownPackageName,
        )
    }

    /**
     * Pure JVM-testable normalized share/link payload prepared by [ShareTrampolineActivity]
     * before forwarding to [MainActivity].
     */
    data class NormalizedSharePayload(
        val action: String,
        val mimeType: String = "",
        val extraText: String = "",
        val extraSubject: String = "",
        val processText: String = "",
        val processTextReadOnly: Boolean = true,
        val safeContentUris: List<String> = emptyList(),
        val deepLinkUri: String? = null,
    )

    companion object {
        const val EXTRA_FROM_SHARE_TRAMPOLINE: String = "com.harmony.qwen4.extra.FROM_SHARE_TRAMPOLINE"

        const val FORWARD_FLAGS: Int =
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_GRANT_READ_URI_PERMISSION

        const val FORWARD_FLAGS_WITHOUT_URI_GRANT: Int =
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP

        /**
         * Hardened pure JVM-testable incoming share URI validator:
         * - Accepts strictly `content://` URIs (rejects `file://`, `javascript:`, `http://`, null bytes).
         * - Splits the authority on `;` so semicolon-separated multi-authority spoofing
         *   (e.g., `content://safe.pkg;com.harmony.qwen4.fileprovider/cache/a.png`) is rejected.
         * - Strips optional multi-user `userId@` prefixes on every authority segment and blocks
         *   any segment matching [ownPackageName], `[ownPackageName].fileprovider`, or `[ownPackageName].*`.
         */
        fun isSafeIncomingShareUri(uriString: String, ownPackageName: String): Boolean {
            val clean = uriString.trim()
            if (clean.isEmpty() || clean.contains('\u0000')) return false
            if (!clean.startsWith("content://", ignoreCase = true)) return false

            val afterScheme = clean.substring("content://".length)
            val rawAuthority = afterScheme
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
                .trim()
            if (rawAuthority.isEmpty()) return false

            // Reject semicolon-delimited (raw or percent-encoded) multi-authority injection attempts cleanly.
            if (rawAuthority.contains(';') || rawAuthority.contains("%3b", ignoreCase = true)) {
                return false
            }

            val own = ownPackageName.trim().lowercase(Locale.ROOT)
            val hostPart = rawAuthority.substringAfterLast('@').trim().lowercase(Locale.ROOT)
            if (hostPart.isEmpty()) return false
            if (hostPart.any { it.isWhitespace() || it == ':' || it == '\\' || it == '%' }) return false
            if (own.isNotEmpty() &&
                (hostPart == own || hostPart == "$own.fileprovider" || hostPart.startsWith("$own."))
            ) {
                return false
            }
            return true
        }

        /**
         * Validates that an incoming `ACTION_VIEW` URI targets Harmony's explicit pairing scheme
         * (`harmony-mcp://pair...`).
         */
        fun isAllowedMcpPairViewUri(uriString: String?): Boolean {
            val clean = uriString?.trim().orEmpty()
            if (clean.isEmpty() || clean.contains('\u0000')) return false
            val lower = clean.lowercase(Locale.ROOT)
            if (!lower.startsWith("harmony-mcp://")) return false
            val afterScheme = lower.substring("harmony-mcp://".length)
            val host = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            return host == "pair"
        }

        /**
         * Pure JVM-testable normalizer handling `EXTRA_STREAM` + `ClipData` fallback, `;`-authority
         * filtering, `ACTION_PROCESS_TEXT`, and `harmony-mcp://pair` `ACTION_VIEW` links.
         */
        fun resolveSharePayload(
            action: String?,
            mimeType: String?,
            extraText: String? = null,
            extraSubject: String? = null,
            processText: CharSequence? = null,
            processTextReadOnly: Boolean = true,
            extraStreamSingle: String? = null,
            extraStreamMultiple: List<String> = emptyList(),
            clipDataUris: List<String> = emptyList(),
            clipDataTexts: List<String> = emptyList(),
            dataUri: String? = null,
            ownPackageName: String = "com.harmony.qwen4",
        ): NormalizedSharePayload? {
            val act = action?.trim().orEmpty()
            val mime = mimeType?.trim().orEmpty()

            return when (act) {
                Intent.ACTION_VIEW -> {
                    val cleanUri = dataUri?.trim().orEmpty()
                    if (!isAllowedMcpPairViewUri(cleanUri)) return null
                    NormalizedSharePayload(
                        action = act,
                        deepLinkUri = cleanUri,
                    )
                }
                Intent.ACTION_PROCESS_TEXT -> {
                    val clean = IncomingIntentParser.sanitizeIncomingText(processText)
                    if (clean.isEmpty()) return null
                    NormalizedSharePayload(
                        action = act,
                        mimeType = mime.ifBlank { "text/plain" },
                        processText = clean,
                        processTextReadOnly = processTextReadOnly,
                    )
                }
                Intent.ACTION_SEND -> {
                    val candidateUris = buildList {
                        if (!extraStreamSingle.isNullOrBlank()) add(extraStreamSingle)
                        addAll(clipDataUris)
                    }
                    val safeUris = candidateUris
                        .map { it.trim() }
                        .filter { isSafeIncomingShareUri(it, ownPackageName) }
                        .distinct()
                        .take(1)

                    val resolvedText = IncomingIntentParser.sanitizeIncomingText(
                        extraText?.takeIf { it.isNotBlank() }
                            ?: clipDataTexts.firstOrNull { it.isNotBlank() },
                    )
                    val resolvedSubject = IncomingIntentParser.sanitizeIncomingText(extraSubject, maxChars = 240)
                    if (safeUris.isEmpty() && resolvedText.isEmpty() && resolvedSubject.isEmpty()) {
                        return null
                    }
                    NormalizedSharePayload(
                        action = act,
                        mimeType = mime,
                        extraText = resolvedText,
                        extraSubject = resolvedSubject,
                        safeContentUris = safeUris,
                    )
                }
                Intent.ACTION_SEND_MULTIPLE -> {
                    val candidateUris = buildList {
                        addAll(extraStreamMultiple)
                        addAll(clipDataUris)
                    }
                    val safeUris = candidateUris
                        .map { it.trim() }
                        .filter { isSafeIncomingShareUri(it, ownPackageName) }
                        .distinct()
                        .take(IncomingIntentParser.MAX_MULTI_SHARE_ITEMS)

                    val resolvedText = IncomingIntentParser.sanitizeIncomingText(
                        extraText?.takeIf { it.isNotBlank() }
                            ?: clipDataTexts.firstOrNull { it.isNotBlank() },
                    )
                    val resolvedSubject = IncomingIntentParser.sanitizeIncomingText(extraSubject, maxChars = 240)
                    if (safeUris.isEmpty() && resolvedText.isEmpty() && resolvedSubject.isEmpty()) {
                        return null
                    }
                    NormalizedSharePayload(
                        action = act,
                        mimeType = mime,
                        extraText = resolvedText,
                        extraSubject = resolvedSubject,
                        safeContentUris = safeUris,
                    )
                }
                else -> null
            }
        }
    }
}
