// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Privacy-preserving local storage for Google Play's mandatory Generative AI
 * "Report / Flag Output" mechanism.
 *
 * Strictly zero silent network uploads: reports are stored locally in app-private storage
 * with a SHA-256 fingerprint of the flagged message (not raw user prompts) and can optionally
 * be copied or exported only on explicit user action.
 */
object FlagReportStore {
    val CATEGORIES: List<String> = listOf(
        "Inaccurate or hallucinated",
        "Harmful or unsafe content",
        "Hateful or abusive language",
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

        val arr = readArray(storeFile)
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
        storeFile.parentFile?.mkdirs()
        storeFile.writeText(arr.toString(2))
        return report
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
        modelProfile = modelProfile.ifBlank { "ming-image-0.2-design" },
        redactLocally = redactLocally,
        nowMs = nowMs,
    )

    fun listReports(storeFile: File): List<FlagReport> {
        val arr = readArray(storeFile)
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
        return out
    }

    private fun readArray(file: File): JSONArray {
        if (!file.isFile) return JSONArray()
        return try {
            JSONArray(file.readText())
        } catch (_: Throwable) {
            JSONArray()
        }
    }

    internal fun sha256Prefix(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
    }
}
