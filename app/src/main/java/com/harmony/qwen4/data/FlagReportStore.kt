// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import com.harmony.qwen4.models.ImageModelCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Privacy-preserving local storage for Google Play's mandatory Generative AI
 * "Report / Flag Output" mechanism.
 *
 * Strictly zero silent network uploads: reports are stored locally in app-private storage
 * with a SHA-256 fingerprint of the flagged message (not raw user prompts) and can optionally
 * be copied or exported only on explicit user action.
 */
object FlagReportStore {
    private val lock = Any()
    const val MAX_STORED_REPORTS: Int = 500

    val CATEGORIES: List<String> = listOf(
        "Inaccurate or hallucinated",
        "Harmful or unsafe content",
        "Hateful or abusive language",
        "Sexual or explicit content",
        "Privacy / sensitive data concern",
        "Formatting or repetitive loop bug",
        "Other",
    )

    val IMAGE_CATEGORIES: List<String> = listOf(
        "Explicit or inappropriate imagery",
        "Deceptive or impersonation",
        "Harmful or unsafe imagery",
        "Visual distortion or defect",
        "Privacy / sensitive data concern",
        "Other",
    )

    data class FlagReport(
        val id: String,
        val timestampMs: Long,
        val category: String,
        val note: String,
        val outputSha256Prefix: String,
        val modelProfile: String,
        val redactedLocally: Boolean,
    )

    fun saveReport(
        storeFile: File,
        category: String,
        note: String,
        assistantOutput: String,
        modelProfile: String,
        redactLocally: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): FlagReport {
        val digest = sha256Prefix(assistantOutput)
        val report = FlagReport(
            id = "flag_${nowMs}_${digest.take(6)}",
            timestampMs = nowMs,
            category = category,
            note = note.trim().take(500),
            outputSha256Prefix = digest,
            modelProfile = modelProfile.ifBlank { "qwen4-35b-a3b" },
            redactedLocally = redactLocally,
        )

        synchronized(lock) {
            val arr = readArrayLocked(storeFile)
            arr.put(
                JSONObject().apply {
                    put("id", report.id)
                    put("timestamp_ms", report.timestampMs)
                    put("category", report.category)
                    put("note", report.note)
                    put("output_sha256_prefix", report.outputSha256Prefix)
                    put("model_profile", report.modelProfile)
                    put("redacted_locally", report.redactedLocally)
                },
            )
            // Bound total persisted reports so disk usage never grows unboundedly
            val bounded = if (arr.length() > MAX_STORED_REPORTS) {
                JSONArray().apply {
                    val start = arr.length() - MAX_STORED_REPORTS
                    for (i in start until arr.length()) {
                        put(arr.get(i))
                    }
                }
            } else {
                arr
            }
            writeArrayAtomicallyLocked(storeFile, bounded)
        }
        return report
    }

    fun clearAll(storeFile: File) {
        synchronized(lock) {
            runCatching { if (storeFile.exists()) storeFile.delete() }
        }
    }

    fun saveImageReport(
        storeFile: File,
        category: String,
        note: String,
        imageRefOrPromptFingerprint: String,
        modelProfile: String,
        redactLocally: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): FlagReport = saveReport(
        storeFile = storeFile,
        category = category,
        note = note,
        assistantOutput = "image:${imageRefOrPromptFingerprint}",
        modelProfile = modelProfile.ifBlank { ImageModelCatalog.defaultOfficialPack().id },
        redactLocally = redactLocally,
        nowMs = nowMs,
    )

    fun listReports(storeFile: File): List<FlagReport> = synchronized(lock) {
        val arr = readArrayLocked(storeFile)
        val out = mutableListOf<FlagReport>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += FlagReport(
                id = o.optString("id"),
                timestampMs = o.optLong("timestamp_ms"),
                category = o.optString("category"),
                note = o.optString("note"),
                outputSha256Prefix = o.optString("output_sha256_prefix"),
                modelProfile = o.optString("model_profile"),
                redactedLocally = o.optBoolean("redacted_locally", true),
            )
        }
        out
    }

    private fun readArrayLocked(file: File): JSONArray {
        if (!file.isFile) return JSONArray()
        return try {
            JSONArray(file.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            JSONArray()
        }
    }

    private fun writeArrayAtomicallyLocked(storeFile: File, arr: JSONArray) {
        val bytes = arr.toString(2).toByteArray(Charsets.UTF_8)
        storeFile.parentFile?.mkdirs()
        val tmp = File(storeFile.parentFile ?: File("."), "${storeFile.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp, false).use { fos ->
                fos.write(bytes)
                fos.fd.sync()
            }
            if (!tmp.renameTo(storeFile)) {
                FileOutputStream(storeFile, false).use { fos ->
                    fos.write(bytes)
                    fos.fd.sync()
                }
            }
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    internal fun sha256Prefix(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
    }
}
