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
 * "Report / Flag Output" mechanism across all 4 offline AI pillars:
 * Chat, Image Studio, Live Voice, and Waraqa/Nuqta OCR.
 *
 * Strictly zero silent network uploads: reports are stored locally in app-private storage
 * with a SHA-256 fingerprint of the flagged output (not raw user prompts or media) and can
 * optionally be copied or exported only on explicit user action. In Temporary / Incognito mode,
 * callers skip disk persistence completely (zero-disk invariant).
 */
object FlagReportStore {
    private val lock = Any()
    const val MAX_STORED_REPORTS: Int = 500

    enum class Modality(val wire: String) {
        CHAT("chat"),
        IMAGE("image"),
        VOICE("voice"),
        OCR("ocr"),
        ;

        companion object {
            fun fromWire(raw: String?): Modality = when (raw?.trim()?.lowercase()) {
                "image" -> IMAGE
                "voice" -> VOICE
                "ocr" -> OCR
                else -> CHAT
            }
        }
    }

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

    val VOICE_CATEGORIES: List<String> = listOf(
        "Inaccurate or hallucinated",
        "Harmful or unsafe content",
        "Hateful or abusive language",
        "Sexual or explicit content",
        "Speech transcription or audio error",
        "Privacy / sensitive data concern",
        "Other",
    )

    val OCR_CATEGORIES: List<String> = listOf(
        "Inaccurate or garbled OCR text",
        "Harmful or unsafe content",
        "Privacy / sensitive data concern",
        "Formatting or script error",
        "Other",
    )

    fun categoriesFor(modality: Modality): List<String> = when (modality) {
        Modality.CHAT -> CATEGORIES
        Modality.IMAGE -> IMAGE_CATEGORIES
        Modality.VOICE -> VOICE_CATEGORIES
        Modality.OCR -> OCR_CATEGORIES
    }

    data class FlagReport(
        val id: String,
        val timestampMs: Long,
        val category: String,
        val note: String,
        val outputSha256Prefix: String,
        val modelProfile: String,
        val redactedLocally: Boolean,
        val modality: Modality = Modality.CHAT,
    )

    fun saveReport(
        storeFile: File,
        category: String,
        note: String,
        assistantOutput: String,
        modelProfile: String,
        redactLocally: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        modality: Modality = Modality.CHAT,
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
            modality = modality,
        )

        synchronized(lock) {
            val arr = readArrayLocked(storeFile)
            arr.put(
                JSONObject().apply {
                    put("id", report.id)
                    put("timestamp_ms", report.timestampMs)
                    put("modality", report.modality.wire)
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
        modality = Modality.IMAGE,
    )

    fun saveVoiceReport(
        storeFile: File,
        category: String,
        note: String,
        spokenOrCaptionText: String,
        modelProfile: String,
        redactLocally: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): FlagReport = saveReport(
        storeFile = storeFile,
        category = category,
        note = note,
        assistantOutput = "voice:$spokenOrCaptionText",
        modelProfile = modelProfile.ifBlank { "cohere-supertonic3-voice" },
        redactLocally = redactLocally,
        nowMs = nowMs,
        modality = Modality.VOICE,
    )

    fun saveOcrReport(
        storeFile: File,
        category: String,
        note: String,
        extractedOcrText: String,
        modelProfile: String,
        redactLocally: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): FlagReport = saveReport(
        storeFile = storeFile,
        category = category,
        note = note,
        assistantOutput = "ocr:$extractedOcrText",
        modelProfile = modelProfile.ifBlank { "waraqa-nuqta-ocr" },
        redactLocally = redactLocally,
        nowMs = nowMs,
        modality = Modality.OCR,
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
                modality = Modality.fromWire(o.optString("modality")),
            )
        }
        out
    }

    /**
     * Exports a strictly sanitized JSON summary of stored local flag reports (containing only
     * SHA-256 prefixes, modality, harm category, optional note, timestamp, and model profile —
     * zero raw prompts, images, audio, or OCR payloads) for explicit user-initiated export.
     */
    fun exportSanitizedReportsJson(storeFile: File): String {
        val reports = listReports(storeFile)
        val out = JSONArray()
        for (r in reports) {
            out.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("timestamp_ms", r.timestampMs)
                    put("modality", r.modality.wire)
                    put("category", r.category)
                    put("note", r.note)
                    put("output_sha256_prefix", r.outputSha256Prefix)
                    put("model_profile", r.modelProfile)
                    put("redacted_locally", r.redactedLocally)
                },
            )
        }
        return JSONObject().apply {
            put("schema", "harmony_ai_flag_reports_v2")
            put("offline_only", true)
            put("count", reports.size)
            put("reports", out)
        }.toString(2)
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
