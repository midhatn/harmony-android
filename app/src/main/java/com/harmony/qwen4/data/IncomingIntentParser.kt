// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import java.util.Locale

sealed interface ParsedIncomingEntry {
    data class ProcessText(val promptText: String, val readOnly: Boolean) : ParsedIncomingEntry
    data class SharedText(val text: String, val subject: String = "") : ParsedIncomingEntry
    data class SharedMediaUris(
        val mimeType: String,
        val uriStrings: List<String>,
        val companionText: String = "",
        val companionSubject: String = "",
    ) : ParsedIncomingEntry
    data class AssistEntry(
        val queryText: String = "",
        val assistPackage: String = "",
        val launchVoice: Boolean = false,
    ) : ParsedIncomingEntry
    data object Ignored : ParsedIncomingEntry
}

/**
 * Pure JVM-testable zero-permission Android entrypoint parser & sanitizer for:
 * - `ACTION_PROCESS_TEXT` ("Ask Harmony" in any app's native Copy/Paste selection menu)
 * - `ACTION_SEND` / `ACTION_SEND_MULTIPLE` (Android ShareSheet text, links, photos, documents)
 */
object IncomingIntentParser {
    const val MAX_TEXT_CHARS: Int = 32_768
    const val MAX_MULTI_SHARE_ITEMS: Int = 8

    private val DANGEROUS_CONTROL_RE = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F\\u202A-\\u202E\\u2066-\\u2069]")

    fun sanitizeIncomingText(raw: CharSequence?, maxChars: Int = MAX_TEXT_CHARS): String {
        if (raw.isNullOrEmpty()) return ""
        val cleaned = DANGEROUS_CONTROL_RE.replace(raw.toString(), "").trim()
        return if (cleaned.length <= maxChars) cleaned else cleaned.take(maxChars)
    }

    fun parse(
        action: String?,
        mimeType: String?,
        processText: CharSequence? = null,
        processTextReadOnly: Boolean = true,
        extraText: String? = null,
        extraSubject: String? = null,
        singleUriString: String? = null,
        multipleUriStrings: List<String> = emptyList(),
        assistPackage: String? = null,
        assistLaunchVoice: Boolean = false,
    ): ParsedIncomingEntry {
        val act = action?.trim().orEmpty()
        val mime = mimeType?.trim()?.lowercase(Locale.ROOT).orEmpty()

        return when (act) {
            "android.intent.action.ASSIST" -> {
                val cleanQuery = sanitizeIncomingText(extraText ?: processText, maxChars = MAX_TEXT_CHARS)
                val cleanPkg = sanitizeIncomingText(assistPackage, maxChars = 160)
                ParsedIncomingEntry.AssistEntry(
                    queryText = cleanQuery,
                    assistPackage = cleanPkg,
                    launchVoice = assistLaunchVoice && cleanQuery.isEmpty(),
                )
            }

            "android.intent.action.PROCESS_TEXT" -> {
                val clean = sanitizeIncomingText(processText)
                if (clean.isEmpty()) ParsedIncomingEntry.Ignored else ParsedIncomingEntry.ProcessText(clean, processTextReadOnly)
            }

            "android.intent.action.SEND" -> {
                val safeUri = sanitizeSafeShareUri(singleUriString)
                val cleanText = sanitizeIncomingText(extraText)
                val cleanSubject = sanitizeIncomingText(extraSubject, maxChars = 240)
                if (safeUri != null) {
                    // Always preserve EXTRA_STREAM attachments even for text/* shares alongside EXTRA_SUBJECT/EXTRA_TEXT (#135)
                    ParsedIncomingEntry.SharedMediaUris(
                        mimeType = mime.ifBlank { "application/octet-stream" },
                        uriStrings = listOf(safeUri),
                        companionText = cleanText,
                        companionSubject = cleanSubject,
                    )
                } else if (cleanText.isNotEmpty() || cleanSubject.isNotEmpty()) {
                    ParsedIncomingEntry.SharedText(cleanText, cleanSubject)
                } else {
                    ParsedIncomingEntry.Ignored
                }
            }

            "android.intent.action.SEND_MULTIPLE" -> {
                val safeUris = multipleUriStrings
                    .mapNotNull { sanitizeSafeShareUri(it) }
                    .distinct()
                    .take(MAX_MULTI_SHARE_ITEMS)
                val cleanText = sanitizeIncomingText(extraText)
                val cleanSubject = sanitizeIncomingText(extraSubject, maxChars = 240)
                if (safeUris.isNotEmpty()) {
                    ParsedIncomingEntry.SharedMediaUris(
                        mimeType = mime.ifBlank { "image/*" },
                        uriStrings = safeUris,
                        companionText = cleanText,
                        companionSubject = cleanSubject,
                    )
                } else if (cleanText.isNotEmpty() || cleanSubject.isNotEmpty()) {
                    ParsedIncomingEntry.SharedText(cleanText, cleanSubject)
                } else {
                    ParsedIncomingEntry.Ignored
                }
            }

            else -> ParsedIncomingEntry.Ignored
        }
    }

    fun sanitizeSafeShareUri(rawUri: String?): String? {
        val u = rawUri?.trim().orEmpty()
        if (u.isEmpty()) return null
        val lower = u.lowercase(Locale.ROOT)
        // Accept only Android ContentProvider URIs (never raw file:// traversal or javascript: URIs!)
        if (!lower.startsWith("content://")) return null
        if (u.contains('\u0000')) return null
        return u
    }
}
