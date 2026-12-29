// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.UUID

/**
 * Named Bring Your Own Model (BYOM) profile allowing users to run custom repacked Qwen4
 * weights (e.g., GSQ-RCO IQ2_S `.q4rm` + `IQ4_NL` `.q4e` Engram) on the **locked, bundled
 * Harmony native engine**.
 *
 * Security invariant: This model intentionally has ZERO fields for `.so` engine or Hexagon
 * DSP skeleton paths — the runtime engine binary is strictly non-overridable.
 */
@Immutable
data class CustomModelProfile(
    val id: String = newProfileId(),
    val displayName: String,
    val trunkPath: String,
    val engramPath: String = "",
    val useOfficialEngram: Boolean = true,
    val tokenizerPath: String = "",
    val useOfficialTokenizer: Boolean = true,
    val drafterPath: String = "",
    val overlayPath: String = "",
    val visionPath: String = "",
    val trunkBadge: String = "Q4RM Trunk",
    val engramBadge: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val trunkDisplayName: String = "",
) {
    val hasZeroCopySafMount: Boolean
        get() = allSlotPaths().any { SafZeroCopyByomMount.isContentUri(it) }

    fun allSlotPaths(): List<String> = listOf(
        trunkPath,
        engramPath,
        tokenizerPath,
        drafterPath,
        overlayPath,
        visionPath,
    ).filter { it.isNotBlank() }

    fun effectiveTrunkLabel(): String =
        trunkDisplayName.ifBlank { SafZeroCopyByomMount.displayNameForPath(trunkPath) }

    fun isTrunkAvailable(persistedSafReadUris: Set<String> = emptySet()): Boolean {
        val trimmed = trunkPath.trim()
        if (trimmed.isEmpty()) return false
        return if (SafZeroCopyByomMount.isContentUri(trimmed)) {
            trimmed in persistedSafReadUris
        } else {
            File(trimmed).isFile
        }
    }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("display_name", displayName)
        put("trunk_path", trunkPath)
        put("engram_path", engramPath)
        put("use_official_engram", useOfficialEngram)
        put("tokenizer_path", tokenizerPath)
        put("use_official_tokenizer", useOfficialTokenizer)
        put("drafter_path", drafterPath)
        put("overlay_path", overlayPath)
        put("vision_path", visionPath)
        put("trunk_badge", trunkBadge)
        put("engram_badge", engramBadge)
        put("created_at_ms", createdAtMs)
        if (trunkDisplayName.isNotBlank()) {
            put("trunk_display_name", trunkDisplayName)
        }
    }

    data class ResolvedCustomPaths(
        val trunkPath: String,
        val engramPath: String,
        val tokenizerPath: String,
        val drafterPath: String,
        val overlayPath: String,
        val visionPath: String,
    )

    companion object {
        fun newProfileId(): String = "byom_${UUID.randomUUID().toString().replace("-", "").take(10)}"

        fun fromJsonObject(obj: JSONObject): CustomModelProfile? {
            val id = sanitizeProfileId(obj.optString("id", ""))
            val name = obj.optString("display_name", "").trim()
            val trunk = obj.optString("trunk_path", "").trim()
            if (id.isBlank() || name.isBlank() || trunk.isBlank()) return null
            return CustomModelProfile(
                id = id,
                displayName = name,
                trunkPath = trunk,
                engramPath = obj.optString("engram_path", "").trim(),
                useOfficialEngram = obj.optBoolean("use_official_engram", true),
                tokenizerPath = obj.optString("tokenizer_path", "").trim(),
                useOfficialTokenizer = obj.optBoolean("use_official_tokenizer", true),
                drafterPath = obj.optString("drafter_path", "").trim(),
                overlayPath = obj.optString("overlay_path", "").trim(),
                visionPath = obj.optString("vision_path", "").trim(),
                trunkBadge = obj.optString("trunk_badge", "Q4RM Trunk").ifBlank { "Q4RM Trunk" },
                engramBadge = obj.optString("engram_badge", ""),
                createdAtMs = obj.optLong("created_at_ms", 0L),
                trunkDisplayName = obj.optString("trunk_display_name", "").trim(),
            )
        }

        fun toJsonArrayString(profiles: List<CustomModelProfile>): String {
            val arr = JSONArray()
            profiles.forEach { arr.put(it.toJsonObject()) }
            return arr.toString()
        }

        fun fromJsonArrayString(raw: String): List<CustomModelProfile> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<CustomModelProfile>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    fromJsonObject(obj)?.let { out += it }
                }
                out
            }.getOrDefault(emptyList())
        }

        fun sanitizeProfileId(raw: String): String {
            val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9_-]"), "_")
            return cleaned.takeIf { it.isNotBlank() && !it.contains("..") } ?: ""
        }

        /**
         * Validates a user-supplied custom model download URL (e.g. Hugging Face `resolve/main/...`
         * or a local HTTPS/loopback server). Strictly blocks native shared-library / APK extensions
         * and non-loopback cleartext HTTP (matching Android Network Security Config).
         *
         * Returns `Pair(errorMessageOrNull, sanitizedFilename)`.
         */
        fun validateCustomDownloadUrl(
            rawUrl: String,
            expectedRole: ModelRole,
            isArabic: Boolean = false,
        ): Pair<String?, String> {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) {
                return (if (isArabic) "أدخل رابط تنزيل HTTPS مباشر." else "Enter a direct HTTPS download URL.") to ""
            }
            val uri = try {
                URI(trimmed)
            } catch (_: Throwable) {
                return (if (isArabic) "رابط غير صالح." else "Malformed URL.") to ""
            }
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host?.lowercase().orEmpty()
            if (host.isBlank()) {
                return (if (isArabic) "يجب أن يتضمن الرابط اسم مضيف صالحاً." else "URL must include a valid hostname.") to ""
            }
            val isLoopback = host == "127.0.0.1" || host == "localhost"
            if (scheme != "https" && !(scheme == "http" && isLoopback)) {
                return (
                    if (isArabic) {
                        "يُسمح فقط بروابط HTTPS (أو العنوان المحلي http://127.0.0.1)."
                    } else {
                        "Only HTTPS URLs (or local loopback http://127.0.0.1) are permitted."
                    }
                    ) to ""
            }
            val rawPath = uri.path.orEmpty()
            if (rawPath.contains("..")) {
                return (if (isArabic) "مسار الرابط غير صالح." else "Invalid URL path.") to ""
            }
            val candidateName = rawPath.substringAfterLast('/').trim()
            if (candidateName.isNotBlank() && HarmonyBinaryValidator.isBlockedEngineFilename(candidateName)) {
                return HarmonyBinaryValidator.ENGINE_LOCK_ERROR to ""
            }
            val fallbackExt = when (expectedRole) {
                ModelRole.TRUNK -> "custom_trunk.q4rm"
                ModelRole.ENGRAM -> "custom_engram.q4e"
                ModelRole.TOKENIZER -> "custom_tokenizer.q4t"
                ModelRole.DFLASH2 -> "custom_drafter.q4d"
                ModelRole.OVERLAY -> "custom_overlay.q4sc"
                ModelRole.VISION -> "custom_vision.q4v"
                else -> "custom_model.bin"
            }
            val safeName = if (candidateName.isNotBlank()) {
                ModelCatalog.sanitizeFilename(candidateName)
            } else {
                fallbackExt
            }
            if (HarmonyBinaryValidator.isBlockedEngineFilename(safeName)) {
                return HarmonyBinaryValidator.ENGINE_LOCK_ERROR to ""
            }
            return null to safeName
        }

        /**
         * Resolves concrete runtime file paths for an active BYOM profile, gracefully falling
         * back to Official Harmony's `tokenizer.q4t`, Engram, or Vision weights when the user
         * chose official reuse (or left optional slots blank), and fail-closing `.q4sc` overlays
         * unless their sibling `.q4sc.json` exists.
         */
        fun resolveCustomStartPaths(
            profile: CustomModelProfile,
            officialFiles: List<LocalModelFile>,
            fallbackModelsDir: File,
            swiftOverlayEnabled: Boolean,
        ): ResolvedCustomPaths {
            val completeOfficial = officialFiles.filter { !it.isPartial }
            val officialTok = completeOfficial.firstOrNull { it.role == ModelRole.TOKENIZER }?.file?.absolutePath
                ?: File(fallbackModelsDir, "tokenizer.q4t").absolutePath
            val officialEngram = completeOfficial.firstOrNull {
                it.role == ModelRole.ENGRAM &&
                    it.file.name.contains("q4", ignoreCase = true) &&
                    !it.file.name.contains("i8", ignoreCase = true)
            }?.file?.absolutePath
                ?: completeOfficial.firstOrNull { it.role == ModelRole.ENGRAM }?.file?.absolutePath
                ?: ""
            val officialVision = completeOfficial.firstOrNull { it.role == ModelRole.VISION }?.file?.absolutePath ?: ""

            val resolvedEngram = when {
                !profile.useOfficialEngram && profile.engramPath.isNotBlank() -> profile.engramPath
                profile.useOfficialEngram -> officialEngram
                else -> ""
            }
            val resolvedTokenizer = if (!profile.useOfficialTokenizer && profile.tokenizerPath.isNotBlank()) {
                profile.tokenizerPath
            } else {
                officialTok
            }
            val resolvedVision = profile.visionPath.ifBlank { officialVision }
            val resolvedOverlay = if (profile.overlayPath.isNotBlank()) {
                val ovFile = File(profile.overlayPath)
                if (ModelRepository.isOverlayReady(ovFile)) ovFile.absolutePath else ""
            } else if (swiftOverlayEnabled) {
                // Never cross-apply an Official V4/V5-A .q4sc overlay automatically onto a BYOM trunk!
                ""
            } else {
                ""
            }
            return ResolvedCustomPaths(
                trunkPath = profile.trunkPath,
                engramPath = resolvedEngram,
                tokenizerPath = resolvedTokenizer,
                drafterPath = profile.drafterPath,
                overlayPath = resolvedOverlay,
                visionPath = resolvedVision,
            )
        }
    }
}
