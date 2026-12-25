// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * The ONLY 3 user-facing download packs in the Harmony APK:
 * 1. [CORE_AI] (Mandatory / Required) — 1 click downloads the entire Core AI runtime
 *    (LLM trunk + Engram + Vision/ViT + Arabic OCR + DFlash2 drafter + tokenizer & runtime companions).
 * 2. [IMAGE_GENERATION] (Optional) — 1 click downloads or removes the complete offline Image Studio pack.
 * 3. [VOICE] (Optional) — 1 click downloads or removes the complete Full-Duplex Voice pack
 *    (offline ASR + TTS + built-in native VAD bundled under one button; zero sub-pack pickers).
 */
enum class HarmonyPackId(
    val wire: String,
    val required: Boolean,
) {
    CORE_AI("core_ai", required = true),
    IMAGE_GENERATION("image_generation", required = false),
    VOICE("voice", required = false);

    companion object {
        fun fromWire(raw: String?): HarmonyPackId? =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) }
    }
}

enum class HarmonyPackStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    PAUSED_PARTIAL,
    INSTALLED,
}

data class HarmonyCorePackArtifactEntry(
    val id: String,
    val role: String,
    val required: Boolean,
    val filename: String,
    val bytes: Long,
    val sha256: String,
    val relativePath: String = filename,
    val companionFilename: String = "",
    val companionSizeBytes: Long = 0L,
    val companionSha256: String = "",
    val description: String = "",
)

/**
 * Structured Core AI manifest spec matching `harmony_v7_core_pack.json`
 * (`schema = "harmony_core_pack_manifest_v1"`).
 *
 * Keeps a single centralized Core AI definition so upgrading from today's live Harmony V6-B
 * weights to Harmony V7 (`FITQ 2.0`) is a 1-block manifest swap once V7 weights are published on
 * HuggingFace (zero dead 404 URLs on `main`, fail-closed SHA-256 + allowlist verification).
 */
data class HarmonyCorePackSpec(
    val schema: String = HarmonyPackCatalog.CORE_PACK_MANIFEST_SCHEMA,
    val packId: String,
    val packTier: String = HarmonyPackCatalog.MANDATORY_CORE_TIER,
    val displayName: String,
    val version: String,
    val fitqVersion: String,
    val hfRepo: String = ModelCatalog.HF_REPO_ID,
    val hfRevision: String = "main",
    val maxTrunkQ4rmBytes: Long = ModelCatalog.V5A_TRUNK_SIZE_BYTES,
    val totalBytes: Long,
    val fitq2WeightsSha256: String = "",
    val missingRequiredRoles: List<String> = emptyList(),
    val readyFor1ClickDownload: Boolean,
    val artifacts: List<HarmonyCorePackArtifactEntry>,
) {
    val isLiveDownloadable: Boolean
        get() {
            if (schema != HarmonyPackCatalog.CORE_PACK_MANIFEST_SCHEMA) return false
            if (packTier != HarmonyPackCatalog.MANDATORY_CORE_TIER) return false
            if (!readyFor1ClickDownload || missingRequiredRoles.isNotEmpty()) return false
            if (artifacts.isEmpty()) return false
            val presentRoles = artifacts.map { it.role.lowercase(Locale.ROOT) }.toSet()
            if (!HarmonyPackCatalog.REQUIRED_CORE_MANIFEST_ROLES.all { it in presentRoles }) return false
            return artifacts.all { entry ->
                val cleanRel = entry.relativePath.trim().trimStart('/')
                val primaryOk = entry.filename.isNotBlank() &&
                    cleanRel.isNotBlank() &&
                    entry.bytes > 0L &&
                    HarmonyPackCatalog.isValidSha256Hex(entry.sha256) &&
                    ModelCatalog.isAllowedDownloadUrl("${ModelCatalog.HF_BASE_URL}$cleanRel")
                if (!primaryOk) return@all false
                if (entry.companionFilename.isBlank()) {
                    true
                } else {
                    val compRel = HarmonyPackCatalog.resolveCompanionRelativePath(cleanRel, entry.companionFilename)
                    entry.companionSizeBytes > 0L &&
                        HarmonyPackCatalog.isValidSha256Hex(entry.companionSha256) &&
                        ModelCatalog.isAllowedDownloadUrl("${ModelCatalog.HF_BASE_URL}$compRel")
                }
            }
        }

    fun toModelArtifacts(): List<ModelArtifact> = artifacts.map { entry ->
        val safeName = ModelCatalog.sanitizeFilename(entry.filename)
        val cleanRel = entry.relativePath.trim().trimStart('/')
        val modelRole = HarmonyPackCatalog.mapCoreManifestRole(entry.role, safeName)
        ModelArtifact(
            id = entry.id.ifBlank { safeName.substringBeforeLast('.') },
            name = entry.description.ifBlank { safeName },
            filename = safeName,
            role = modelRole,
            sizeBytes = entry.bytes,
            sha256 = entry.sha256.lowercase(Locale.ROOT),
            description = entry.description.ifBlank { modelRole.label },
            required = entry.required,
            recommended = true,
            companionFilename = entry.companionFilename,
            companionSizeBytes = entry.companionSizeBytes,
            companionSha256 = entry.companionSha256,
            remoteRelativePath = cleanRel,
        )
    }
}

data class HarmonyPackDescriptor(
    val id: HarmonyPackId,
    val required: Boolean,
    val defaultSizeBytes: Long,
    val artifactCount: Int,
)

data class HarmonyPackTransferSnapshot(
    val filename: String,
    val state: String,
    val bytesDone: Long,
    val bytesTotal: Long,
    val speedBps: Long,
)

data class HarmonyPackProgress(
    val packId: HarmonyPackId,
    val status: HarmonyPackStatus,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val remainingBytes: Long,
    val fraction: Float,
    val percent: Int,
    val speedBps: Long,
    val etaSeconds: Long,
    val installedCount: Int,
    val totalCount: Int,
)

/**
 * Canonical 3-Pack Download Catalog for Harmony Android:
 *
 * - **Pack 1 — `CORE_AI` (Mandatory / Required, 1 click):**
 *   Single centralized [CORE_PACK] definition covering LLM trunk + Engram + Vision/ViT +
 *   Arabic OCR + DFlash2 drafter + tokenizer & runtime companions (`22.35 GiB` / `24.0 GB` live).
 *   Ready for 1-block swap to Harmony V7 (`FITQ 2.0`) via `harmony_v7_core_pack.json` once V7
 *   weights are uploaded to HuggingFace (`zero` 404 URLs on `main`).
 * - **Pack 2 — `IMAGE_GENERATION` (Optional, 1 click):**
 *   Complete flagship `Ming-Image-0.2-Design` (`FP8_E4M3`, `MIT`, `16.05 GiB` / `17.2 GB`).
 * - **Pack 3 — `VOICE` (Optional, 1 click):**
 *   Complete Full-Duplex offline bilingual Voice pack (`Cohere Transcribe 2.0 Nano` ASR +
 *   `Audar-TTS-V1-Flash + NeuCodec Q8` TTS + APK-bundled native VAD, `1.01 GiB` / `1.1 GB`).
 */
object HarmonyPackCatalog {
    const val CORE_PACK_MANIFEST_SCHEMA: String = "harmony_core_pack_manifest_v1"
    const val MANDATORY_CORE_TIER: String = "mandatory_core"
    const val V7_TARGET_MANIFEST_FILENAME: String = "harmony_v7_core_pack.json"
    const val V7_TARGET_MANIFEST_URL: String = "${ModelCatalog.HF_BASE_URL}$V7_TARGET_MANIFEST_FILENAME"
    const val EXPECTED_USER_VISIBLE_PACK_COUNT: Int = 3
    /**
     * Physical RAM threshold required for optional Pack #2 (`Image Generation`, Ming-Image-0.2-Design
     * FP8). Live SM8850 Gate 2 verified Path-A-strict (`--dit-cache-mb -1`) + Adreno OpenCL `WanVAE`
     * runs at `1.37 GiB` total system RAM drop (`100%` bit-exact SHA-256), unlocking `>= 8 GB`
     * (`>= 6,144 MiB` kernel `totalMem`) phones automatically with zero extra buttons while keeping
     * `< 8 GB` (`<= 6 GB` devices) safely guarded.
     * Unknown telemetry (`<= 0L`) fails open to `true` so devices with unreadable telemetry are
     * never falsely locked out.
     */
    const val IMAGE_GEN_MIN_RAM_MIB: Long = com.harmony.qwen4.engine.DeviceMemoryTierPolicy.IMAGE_GEN_MIN_TOTAL_RAM_MB // 6_144L
    const val IMAGE_GEN_MIN_RAM_BYTES: Long = IMAGE_GEN_MIN_RAM_MIB * 1024L * 1024L

    fun isImageGenerationSupportedForRam(totalRamBytes: Long): Boolean =
        totalRamBytes <= 0L || totalRamBytes >= IMAGE_GEN_MIN_RAM_BYTES

    private val SHA256_HEX_64 = Regex("^[0-9a-f]{64}$")

    /** The 6 mandatory roles required by `harmony_v7_core_pack.json` (`harmony_core_pack_manifest_v1`). */
    val REQUIRED_CORE_MANIFEST_ROLES: Set<String> = setOf(
        "llm_trunk",
        "engram_table",
        "vision_vit",
        "arabic_ocr",
        "speculative_drafter",
        "tokenizer",
    )

    // ============================================================================================
    // SINGLE CENTRALIZED CORE_PACK DEFINITION (1-BLOCK V7 FITQ 2.0 SWAP POINT)
    //
    // Currently points 100% to verified, live, non-404 HuggingFace artifacts (Harmony V6-B AC).
    // Once Harmony V7 (FITQ 2.0) weights and `harmony_v7_core_pack.json` are uploaded to
    // `MidhatN/Qwen4-35B-A3B-HexagonV81`, swap ONLY this single block (or supply the parsed
    // `harmony_v7_core_pack.json` spec to `resolvePackArtifacts`) — zero UI changes required!
    // ============================================================================================
    val CORE_PACK: HarmonyCorePackSpec = HarmonyCorePackSpec(
        schema = CORE_PACK_MANIFEST_SCHEMA,
        packId = "core_ai_v6b_active",
        packTier = MANDATORY_CORE_TIER,
        displayName = "Core AI (Harmony V6-B · V7-Ready)",
        version = "v6b-active",
        fitqVersion = "1.0.0",
        hfRepo = ModelCatalog.HF_REPO_ID,
        hfRevision = "main",
        maxTrunkQ4rmBytes = ModelCatalog.V5A_TRUNK_SIZE_BYTES,
        totalBytes =
            ModelCatalog.V6B_TRUNK_SIZE_BYTES +
                6_074_368L +
                ModelCatalog.V6B_LM_HEAD_OVERLAY_SIZE_BYTES +
                ModelCatalog.V6B_DFLASH2_SIZE_BYTES +
                10_570_530_816L +
                480_382_976L +
                ModelCatalog.REFLEX_QWEN35_SIZE_BYTES +
                ModelCatalog.OCR_WARAQA_TURATH_H96_SIZE_BYTES,
        fitq2WeightsSha256 = "",
        missingRequiredRoles = emptyList(),
        readyFor1ClickDownload = true,
        artifacts = listOf(
            HarmonyCorePackArtifactEntry(
                id = "trunk_v6b_fitq_10g",
                role = "llm_trunk",
                required = true,
                filename = ModelCatalog.V6B_TRUNK_FILENAME,
                bytes = ModelCatalog.V6B_TRUNK_SIZE_BYTES,
                sha256 = ModelCatalog.V6B_TRUNK_SHA256,
                description = "Harmony V6-B AlphaCentauri + FITQ Core LLM Trunk",
            ),
            HarmonyCorePackArtifactEntry(
                id = "tokenizer",
                role = "tokenizer",
                required = true,
                filename = ModelCatalog.TOKENIZER_FILENAME,
                bytes = 6_074_368L,
                sha256 = "759339ff07fa61016bd108b19fdc45b8e95975a2d625316ec6a0655c33e92a1e",
                description = "Qwen4 Binary Tokenizer (.q4t)",
            ),
            HarmonyCorePackArtifactEntry(
                id = "lm_head_2bit_fwht128_v6b",
                role = "lm_head_overlay",
                required = true,
                filename = ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME,
                bytes = ModelCatalog.V6B_LM_HEAD_OVERLAY_SIZE_BYTES,
                sha256 = ModelCatalog.V6B_LM_HEAD_OVERLAY_SHA256,
                companionFilename = "${ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME}.json",
                companionSizeBytes = ModelCatalog.V6B_LM_HEAD_COMPANION_SIZE_BYTES,
                companionSha256 = ModelCatalog.V6B_LM_HEAD_COMPANION_SHA256,
                description = "2-Bit FWHT-128 LM-Head Runtime Companion",
            ),
            HarmonyCorePackArtifactEntry(
                id = "dflash2_v6b_unified",
                role = "speculative_drafter",
                required = true,
                filename = ModelCatalog.V6B_DFLASH2_FILENAME,
                bytes = ModelCatalog.V6B_DFLASH2_SIZE_BYTES,
                sha256 = ModelCatalog.V6B_DFLASH2_SHA256,
                description = "DFlash2 Speculative Drafter",
            ),
            HarmonyCorePackArtifactEntry(
                id = "engram_q4",
                role = "engram_table",
                required = true,
                filename = ModelCatalog.ENGRAM_Q4_FILENAME,
                bytes = 10_570_530_816L,
                sha256 = "7926b93a8ccf9d64a3ef31b3ee267b645a1dd3e8d3d8a71597b378cc5dd9fd38",
                description = "Engram Q4 Memory Table (.q4e2)",
            ),
            HarmonyCorePackArtifactEntry(
                id = "vision_27l",
                role = "vision_vit",
                required = true,
                filename = ModelCatalog.VISION_FILENAME,
                bytes = 480_382_976L,
                sha256 = "018412fec7a094156af7507db57ea5a3e34d231e9a69d4a64482078f20445e4a",
                description = "Vision 27L ViT Encoder (.q4v)",
            ),
            HarmonyCorePackArtifactEntry(
                id = "reflex_qwen35_0_8b",
                role = "reflex",
                required = true,
                filename = ModelCatalog.REFLEX_QWEN35_FILENAME,
                bytes = ModelCatalog.REFLEX_QWEN35_SIZE_BYTES,
                sha256 = ModelCatalog.REFLEX_QWEN35_SHA256,
                description = "Tier-0 Reflex 0.8B Runtime Companion (.q4rf)",
            ),
            HarmonyCorePackArtifactEntry(
                id = "ocr_waraqa_turath_h96",
                role = "arabic_ocr",
                required = true,
                filename = ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME,
                bytes = ModelCatalog.OCR_WARAQA_TURATH_H96_SIZE_BYTES,
                sha256 = ModelCatalog.OCR_WARAQA_TURATH_H96_SHA256,
                description = "Waraqa Arabic OCR Pack (.q4ocr)",
            ),
        ),
    )

    /**
     * Structured Harmony V7 (`FITQ 2.0`) target placeholder awaiting publication of
     * `harmony_v7_core_pack.json` on HuggingFace (`readyFor1ClickDownload = false` so no 404
     * URL can ever be scheduled until live V7 hashes are published).
     */
    val V7_TARGET_PLACEHOLDER: HarmonyCorePackSpec = HarmonyCorePackSpec(
        schema = CORE_PACK_MANIFEST_SCHEMA,
        packId = "core_ai_v7",
        packTier = MANDATORY_CORE_TIER,
        displayName = "Core AI (Harmony V7)",
        version = "v7.0-fitq2",
        fitqVersion = "2.0.0",
        hfRepo = ModelCatalog.HF_REPO_ID,
        hfRevision = "main",
        maxTrunkQ4rmBytes = ModelCatalog.V5A_TRUNK_SIZE_BYTES,
        totalBytes = 0L,
        fitq2WeightsSha256 = "",
        missingRequiredRoles = REQUIRED_CORE_MANIFEST_ROLES.sorted(),
        readyFor1ClickDownload = false,
        artifacts = emptyList(),
    )

    val CORE_AI_DESCRIPTOR = HarmonyPackDescriptor(
        id = HarmonyPackId.CORE_AI,
        required = true,
        defaultSizeBytes = CORE_PACK.totalBytes,
        artifactCount = CORE_PACK.artifacts.size,
    )

    val IMAGE_GENERATION_DESCRIPTOR = HarmonyPackDescriptor(
        id = HarmonyPackId.IMAGE_GENERATION,
        required = false,
        defaultSizeBytes = ImageModelCatalog.MING_IMAGE_02_PACK.totalDiskBytes,
        artifactCount = 4,
    )

    val VOICE_DESCRIPTOR = HarmonyPackDescriptor(
        id = HarmonyPackId.VOICE,
        required = false,
        defaultSizeBytes = AudioModelCatalog.DEFAULT_VOICE_BUNDLE_TOTAL_BYTES,
        artifactCount = AudioModelCatalog.OFFICIAL_PACKS.size,
    )

    /**
     * The exact 3 packs exposed in the APK UI (`size == 3`, strictly ordered):
     * 1. Core AI (Required)
     * 2. Image Generation (Optional)
     * 3. Voice (Optional)
     */
    val USER_VISIBLE_PACKS: List<HarmonyPackDescriptor> = listOf(
        CORE_AI_DESCRIPTOR,
        IMAGE_GENERATION_DESCRIPTOR,
        VOICE_DESCRIPTOR,
    )

    fun isValidSha256Hex(raw: String): Boolean = SHA256_HEX_64.matches(raw.trim().lowercase(Locale.ROOT))

    fun resolveCompanionRelativePath(primaryRelativePath: String, companionFilename: String): String {
        val cleanComp = companionFilename.trim().trimStart('/')
        val cleanPrimary = primaryRelativePath.trim().trimStart('/')
        val parent = if ('/' in cleanPrimary) cleanPrimary.substringBeforeLast('/') else ""
        return if (parent.isNotBlank()) "$parent/$cleanComp" else cleanComp
    }

    /**
     * Returns every transfer filename (primary artifact + non-blank companion manifest) for a pack
     * so pausing or removing a pack cancels/cleans companion `.json` transfers too.
     */
    fun packTransferFilenames(
        packId: HarmonyPackId,
        catalog: List<ModelArtifact> = ModelCatalog.defaultArtifacts,
        v7CorePackOverride: HarmonyCorePackSpec? = null,
    ): List<String> = resolvePackArtifacts(packId, catalog, v7CorePackOverride)
        .flatMap { art ->
            buildList {
                add(art.filename)
                if (art.companionFilename.isNotBlank()) add(art.companionFilename)
            }
        }
        .distinct()

    fun mapCoreManifestRole(roleWire: String, filename: String): ModelRole = when (roleWire.trim().lowercase(Locale.ROOT)) {
        "llm_trunk", "trunk" -> ModelRole.TRUNK
        "engram_table", "engram" -> ModelRole.ENGRAM
        "vision_vit", "vision" -> ModelRole.VISION
        "arabic_ocr", "ocr_pack", "ocr" -> ModelRole.OCR_PACK
        "speculative_drafter", "dflash2", "drafter" -> ModelRole.DFLASH2
        "tokenizer" -> ModelRole.TOKENIZER
        "lm_head_overlay", "overlay" -> ModelRole.OVERLAY
        "reflex" -> ModelRole.REFLEX
        "frspec_vocab", "expert_perm", "profile" -> ModelRole.PROFILE
        else -> ModelRole.fromWire(roleWire, filename)
    }

    private fun JSONObject.optNonNullString(key: String, fallback: String = ""): String =
        if (isNull(key)) fallback else optString(key, fallback).trim()

    /**
     * Parses `harmony_v7_core_pack.json` (`schema = "harmony_core_pack_manifest_v1"`).
     * Fail-closed: returns `null` on malformed JSON, wrong schema, or unsafe/unallowlisted URLs.
     * Callers must check `spec.isLiveDownloadable` before switching live downloads away from [CORE_PACK].
     */
    fun parseCorePackManifestJson(json: String): HarmonyCorePackSpec? {
        return runCatching {
            val root = JSONObject(json)
            val schema = root.optNonNullString("schema", "")
            if (schema != CORE_PACK_MANIFEST_SCHEMA) return null
            val packId = root.optNonNullString("pack_id", "")
            if (packId.isBlank()) return null
            val packTier = root.optNonNullString("pack_tier", MANDATORY_CORE_TIER)
            val displayName = root.optNonNullString("display_name", "Core AI (Harmony V7)")
            val version = root.optNonNullString("version", "")
            val fitqVersion = root.optNonNullString("fitq_version", "")
            val hfRepo = root.optNonNullString("hf_repo", ModelCatalog.HF_REPO_ID)
            val hfRevision = root.optNonNullString("hf_revision", "main")
            if (hfRepo != ModelCatalog.HF_REPO_ID || hfRevision != "main") {
                return null
            }
            val maxTrunk = root.optLong("max_trunk_q4rm_bytes", ModelCatalog.V5A_TRUNK_SIZE_BYTES).coerceAtLeast(0L)
            val totalBytes = root.optLong("total_bytes", 0L).coerceAtLeast(0L)
            val fitq2WeightsSha = root.optNonNullString("fitq2_weights_sha256", "").lowercase(Locale.ROOT)
            val missingArr: JSONArray? = root.optJSONArray("missing_required_roles")
            val missingRoles = buildList {
                if (missingArr != null) {
                    for (i in 0 until missingArr.length()) {
                        if (missingArr.isNull(i)) continue
                        val r = missingArr.optString(i, "").trim()
                        if (r.isNotBlank()) add(r)
                    }
                }
            }
            val ready = root.optBoolean("ready_for_1click_download", false)
            val arr = root.optJSONArray("artifacts") ?: JSONArray()
            val parsedArtifacts = mutableListOf<HarmonyCorePackArtifactEntry>()
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val fallbackFile = obj.optNonNullString("filename", "")
                val rawRel = obj.optNonNullString("relative_path", fallbackFile).trimStart('/')
                val rawFilename = fallbackFile.ifBlank { rawRel }
                if (rawFilename.isBlank() || rawRel.isBlank()) continue
                val url = "${ModelCatalog.HF_BASE_URL}$rawRel"
                if (!ModelCatalog.isAllowedDownloadUrl(url)) return null
                val safeFilename = ModelCatalog.sanitizeFilename(rawFilename)
                if (!seen.add(safeFilename.lowercase(Locale.ROOT))) continue
                val bytes = obj.optLong("bytes", obj.optLong("size_bytes", 0L)).coerceAtLeast(0L)
                val sha = obj.optNonNullString("sha256", "").lowercase(Locale.ROOT)
                val role = obj.optNonNullString("role", "")
                val id = obj.optNonNullString("id", safeFilename.substringBeforeLast('.'))
                val required = obj.optBoolean("required", true)
                val rawCompName = obj.optNonNullString("companion_filename", "")
                val compName = if (rawCompName.isBlank()) {
                    ""
                } else {
                    if (rawCompName.contains("..") || rawCompName.contains("/") || rawCompName.contains("\\")) {
                        return null
                    }
                    ModelCatalog.sanitizeFilename(rawCompName)
                }
                if (compName.isNotBlank()) {
                    val compUrl = "${ModelCatalog.HF_BASE_URL}${resolveCompanionRelativePath(rawRel, compName)}"
                    if (!ModelCatalog.isAllowedDownloadUrl(compUrl)) return null
                }
                val compBytes = obj.optLong("companion_size_bytes", 0L).coerceAtLeast(0L)
                val compSha = obj.optNonNullString("companion_sha256", "").lowercase(Locale.ROOT)
                parsedArtifacts += HarmonyCorePackArtifactEntry(
                    id = id,
                    role = role,
                    required = required,
                    filename = safeFilename,
                    bytes = bytes,
                    sha256 = sha,
                    relativePath = rawRel,
                    companionFilename = compName,
                    companionSizeBytes = compBytes,
                    companionSha256 = compSha,
                )
            }
            HarmonyCorePackSpec(
                schema = schema,
                packId = packId,
                packTier = packTier,
                displayName = displayName,
                version = version,
                fitqVersion = fitqVersion,
                hfRepo = hfRepo,
                hfRevision = hfRevision,
                maxTrunkQ4rmBytes = maxTrunk,
                totalBytes = if (totalBytes > 0L) totalBytes else parsedArtifacts.sumOf { it.bytes },
                fitq2WeightsSha256 = fitq2WeightsSha,
                missingRequiredRoles = missingRoles,
                readyFor1ClickDownload = ready,
                artifacts = parsedArtifacts,
            )
        }.getOrNull()
    }

    /**
     * Resolves the active verified artifact list for any of the 3 packs:
     * - [HarmonyPackId.CORE_AI]: uses [v7CorePackOverride] ONLY when [HarmonyCorePackSpec.isLiveDownloadable]
     *   is strictly `true`; otherwise resolves today's live verified [CORE_PACK] merged with [catalog].
     * - [HarmonyPackId.IMAGE_GENERATION]: flagship `Ming-Image-0.2-Design` (`4` verified files).
     * - [HarmonyPackId.VOICE]: complete Full-Duplex Voice bundle (`Cohere Nano` ASR + `Audar Q8` TTS, `2` files).
     */
    fun resolvePackArtifacts(
        packId: HarmonyPackId,
        catalog: List<ModelArtifact> = ModelCatalog.defaultArtifacts,
        v7CorePackOverride: HarmonyCorePackSpec? = null,
    ): List<ModelArtifact> = when (packId) {
        HarmonyPackId.CORE_AI -> {
            if (v7CorePackOverride != null && v7CorePackOverride.isLiveDownloadable) {
                v7CorePackOverride.toModelArtifacts()
            } else {
                val merged = ModelCatalog.mergeBuiltInDayOneDefaults(catalog)
                val byName = merged.associateBy { it.filename.lowercase(Locale.ROOT) }
                CORE_PACK.toModelArtifacts().map { builtIn ->
                    val remote = byName[builtIn.filename.lowercase(Locale.ROOT)]
                    if (remote != null &&
                        remote.sha256.length == 64 &&
                        ModelCatalog.isAllowedDownloadUrl(remote.downloadUrl)
                    ) {
                        builtIn.copy(
                            sizeBytes = if (remote.sizeBytes > 0L) remote.sizeBytes else builtIn.sizeBytes,
                            sha256 = remote.sha256,
                            mirrors = remote.mirrors,
                            companionFilename = remote.companionFilename.ifBlank { builtIn.companionFilename },
                            companionSizeBytes = if (remote.companionSizeBytes > 0L) remote.companionSizeBytes else builtIn.companionSizeBytes,
                            companionSha256 = remote.companionSha256.ifBlank { builtIn.companionSha256 },
                        )
                    } else {
                        builtIn
                    }
                }
            }
        }

        HarmonyPackId.IMAGE_GENERATION -> {
            val pack = ImageModelCatalog.defaultOfficialPack()
            val fromCatalog = ImageModelCatalog.catalogArtifactsForPack(pack, catalog)
            if (fromCatalog.size >= 4) {
                fromCatalog
            } else {
                ImageModelCatalog.builtInVerifiedArtifactsForPack(pack)
            }
        }

        HarmonyPackId.VOICE -> {
            val byName = catalog.associateBy { it.filename.lowercase(Locale.ROOT) }
            AudioModelCatalog.OFFICIAL_PACKS.map { pack ->
                val remote = byName[pack.filename.lowercase(Locale.ROOT)]
                if (remote != null &&
                    remote.sha256.length == 64 &&
                    ModelCatalog.isAllowedDownloadUrl(remote.downloadUrl)
                ) {
                    remote.copy(
                        role = ModelRole.AUDIO_PACK,
                        sizeBytes = if (remote.sizeBytes > 0L) remote.sizeBytes else pack.sizeBytes,
                    )
                } else {
                    ModelArtifact(
                        id = pack.id,
                        name = pack.displayName,
                        filename = pack.filename,
                        role = ModelRole.AUDIO_PACK,
                        sizeBytes = pack.sizeBytes,
                        sha256 = pack.expectedSha256,
                        description = pack.description,
                        required = false,
                        recommended = false,
                    )
                }
            }
        }
    }

    /**
     * Computes a single unified progress + status snapshot for a pack so the UI renders
     * exactly ONE progress bar and ONE button per pack (zero per-file progress clutter!).
     */
    fun computePackProgress(
        packId: HarmonyPackId,
        artifacts: List<ModelArtifact>,
        installedSizesByFilename: Map<String, Long>,
        partialSizesByFilename: Map<String, Long> = emptyMap(),
        activeTransfersByFilename: Map<String, HarmonyPackTransferSnapshot> = emptyMap(),
        installedOverride: Boolean = false,
    ): HarmonyPackProgress {
        if (artifacts.isEmpty()) {
            return HarmonyPackProgress(
                packId = packId,
                status = if (installedOverride) HarmonyPackStatus.INSTALLED else HarmonyPackStatus.NOT_INSTALLED,
                totalBytes = 0L,
                downloadedBytes = 0L,
                remainingBytes = 0L,
                fraction = if (installedOverride) 1f else 0f,
                percent = if (installedOverride) 100 else 0,
                speedBps = 0L,
                etaSeconds = -1L,
                installedCount = 0,
                totalCount = 0,
            )
        }
        // Include both primary artifacts and their companion manifests (.q4sc.json, etc.)
        // so a missing companion sidecar never falsely marks Core AI as 100% INSTALLED.
        val trackedEntries = buildList<Pair<String, Long>> {
            val seen = HashSet<String>()
            for (art in artifacts) {
                if (seen.add(art.filename)) {
                    add(art.filename to art.sizeBytes.coerceAtLeast(0L))
                }
                if (art.companionFilename.isNotBlank() && seen.add(art.companionFilename)) {
                    add(art.companionFilename to art.companionSizeBytes.coerceAtLeast(0L))
                }
            }
        }
        val totalBytes = trackedEntries.sumOf { it.second }.coerceAtLeast(1L)
        var installedCount = 0
        var downloadedBytes = 0L
        var anyActive = false
        var anyPartial = false
        var speedBps = 0L

        for ((fname, expectedSize) in trackedEntries) {
            val installedBytes = installedSizesByFilename[fname]
            val transfer = activeTransfersByFilename[fname]
            val partialBytes = partialSizesByFilename[fname]
            when {
                installedBytes != null -> {
                    installedCount++
                    downloadedBytes += expectedSize.coerceAtLeast(installedBytes)
                }
                transfer != null && (transfer.state == "RUNNING" || transfer.state == "ENQUEUED") -> {
                    anyActive = true
                    downloadedBytes += transfer.bytesDone.coerceIn(0L, expectedSize.coerceAtLeast(transfer.bytesTotal))
                    speedBps += transfer.speedBps.coerceAtLeast(0L)
                }
                partialBytes != null && partialBytes > 0L -> {
                    anyPartial = true
                    downloadedBytes += partialBytes.coerceAtMost(expectedSize)
                }
            }
        }

        val allInstalled = installedOverride || installedCount == trackedEntries.size
        val clampedDone = if (allInstalled) totalBytes else downloadedBytes.coerceIn(0L, totalBytes)
        val remaining = if (allInstalled) 0L else (totalBytes - clampedDone).coerceAtLeast(0L)
        val fraction = if (allInstalled) 1f else (clampedDone.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        val percent = if (allInstalled) 100 else (fraction * 100f).toInt().coerceIn(0, 100)
        val etaSeconds = if (anyActive && speedBps > 0L && remaining > 0L) remaining / speedBps else -1L
        val status = when {
            allInstalled -> HarmonyPackStatus.INSTALLED
            anyActive -> HarmonyPackStatus.DOWNLOADING
            installedCount > 0 || anyPartial -> HarmonyPackStatus.PAUSED_PARTIAL
            else -> HarmonyPackStatus.NOT_INSTALLED
        }
        return HarmonyPackProgress(
            packId = packId,
            status = status,
            totalBytes = totalBytes,
            downloadedBytes = clampedDone,
            remainingBytes = remaining,
            fraction = fraction,
            percent = percent,
            speedBps = speedBps,
            etaSeconds = etaSeconds,
            installedCount = installedCount,
            totalCount = trackedEntries.size,
        )
    }

    /** Formats a compact human-readable binary GiB label (e.g. `"~22.4 GiB"`, `"~16.1 GiB"`, `"~1.0 GiB"`). */
    fun formatPackGib(bytes: Long): String {
        val gib = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f GiB", gib)
    }
}
