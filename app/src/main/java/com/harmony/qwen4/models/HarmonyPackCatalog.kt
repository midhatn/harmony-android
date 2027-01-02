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
    QUEUED,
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
 * Structured Core AI manifest spec supporting BOTH:
 * - Legacy `harmony_core_pack_manifest_v1` (`MidhatN/Harmony-v4` immutable fallback)
 * - Harmony v5.0 `harmony_core_pack_manifest_v2` (`MidhatN/Harmony-v5` default, with fail-closed
 *   `min_engine_version`, `format_features`, and `replaces_legacy_files` atomic upgrade metadata).
 *
 * Keeps a single centralized Core AI definition so upgrading from `v4.1` (`MidhatN/Harmony-v4`)
 * to `v5.0` (`MidhatN/Harmony-v5`) is a clean fail-closed manifest swap with zero dead 404 URLs
 * and zero lockout for existing `v4.2.2` users.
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
    val minEngineVersion: String = "",
    val formatFeatures: List<String> = emptyList(),
    val replacesLegacyFiles: List<String> = emptyList(),
) {
    val isLiveDownloadable: Boolean
        get() {
            if (schema !in HarmonyPackCatalog.SUPPORTED_CORE_PACK_MANIFEST_SCHEMAS) return false
            if (packTier != HarmonyPackCatalog.MANDATORY_CORE_TIER) return false
            if (!ModelCatalog.isAllowedHfRepo(hfRepo) || hfRevision != "main") return false
            val repoBaseUrl = ModelCatalog.hfBaseUrlForRepoOrNull(hfRepo) ?: return false
            if (schema == HarmonyPackCatalog.CORE_PACK_MANIFEST_SCHEMA_V2) {
                if (!HarmonyPackCatalog.isEngineVersionCompatible(minEngineVersion)) return false
                if (formatFeatures.isEmpty() || !HarmonyPackCatalog.areFormatFeaturesSupported(formatFeatures)) {
                    return false
                }
            } else if (minEngineVersion.isNotBlank() && !HarmonyPackCatalog.isEngineVersionCompatible(minEngineVersion)) {
                return false
            }
            if (!readyFor1ClickDownload || missingRequiredRoles.isNotEmpty()) return false
            if (artifacts.isEmpty()) return false
            val presentRoles = artifacts.map { it.role.lowercase(Locale.ROOT) }.toSet()
            if (!HarmonyPackCatalog.REQUIRED_CORE_MANIFEST_ROLES.all { it in presentRoles }) return false
            return artifacts.all { entry ->
                val cleanRel = entry.relativePath.trim().trimStart('/')
                val safeName = ModelCatalog.sanitizeFilename(entry.filename)
                val primaryOk = entry.filename.isNotBlank() &&
                    cleanRel.isNotBlank() &&
                    entry.bytes > 0L &&
                    HarmonyPackCatalog.isValidSha256Hex(entry.sha256) &&
                    ModelCatalog.isAllowedDownloadUrl("$repoBaseUrl$cleanRel")
                if (!primaryOk) return@all false
                val requiresQ4scCompanion = schema == HarmonyPackCatalog.CORE_PACK_MANIFEST_SCHEMA_V2 &&
                    safeName.endsWith(".q4sc", ignoreCase = true)
                if (entry.companionFilename.isBlank()) {
                    !requiresQ4scCompanion
                } else {
                    if (requiresQ4scCompanion &&
                        !entry.companionFilename.trim().equals("$safeName.json", ignoreCase = true)
                    ) {
                        return@all false
                    }
                    val compRel = HarmonyPackCatalog.resolveCompanionRelativePath(cleanRel, entry.companionFilename)
                    entry.companionSizeBytes > 0L &&
                        HarmonyPackCatalog.isValidSha256Hex(entry.companionSha256) &&
                        ModelCatalog.isAllowedDownloadUrl("$repoBaseUrl$compRel")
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
            hfRepoId = hfRepo,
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
 *   Arabic OCR + DFlash2 drafter + tokenizer & runtime companions (size computed dynamically from
 *   [CORE_PACK.totalBytes]).
 * - **Pack 2 — `IMAGE_GENERATION` (Optional, 1 click):**
 *   Complete flagship `FLUX.2-klein-4B` pack (`Apache-2.0`, size computed dynamically from
 *   [ImageModelCatalog.FLUX2_KLEIN_4B_PACK.totalDiskBytes]).
 * - **Pack 3 — `VOICE` (Optional, 1 click):**
 *   Complete Full-Duplex offline bilingual Voice pack (size computed dynamically from
 *   [AudioModelCatalog.DEFAULT_VOICE_BUNDLE_TOTAL_BYTES]).
 */
object HarmonyPackCatalog {
    const val CORE_PACK_MANIFEST_SCHEMA: String = "harmony_core_pack_manifest_v1"
    const val CORE_PACK_MANIFEST_SCHEMA_V2: String = "harmony_core_pack_manifest_v2"
    val SUPPORTED_CORE_PACK_MANIFEST_SCHEMAS: Set<String> = setOf(
        CORE_PACK_MANIFEST_SCHEMA,
        CORE_PACK_MANIFEST_SCHEMA_V2,
    )
    const val MANDATORY_CORE_TIER: String = "mandatory_core"
    const val V7_TARGET_MANIFEST_FILENAME: String = "harmony_v7_core_pack.json"
    const val V7_TARGET_MANIFEST_URL: String = "${ModelCatalog.HF_BASE_URL}$V7_TARGET_MANIFEST_FILENAME"
    const val V5_TARGET_MANIFEST_FILENAME: String = "harmony_v5_core_pack.json"
    const val V5_TARGET_MANIFEST_URL: String = "${ModelCatalog.HF_V5_BASE_URL}$V5_TARGET_MANIFEST_FILENAME"
    const val CURRENT_ENGINE_VERSION: String = "5.0.0"
    const val EXPECTED_USER_VISIBLE_PACK_COUNT: Int = 3

    /**
     * Format features supported by Harmony v5.0 native engines (`FORMAT.md v2.0.7` + pure-C11
     * multimodal containers). Any unknown feature requested in `harmony_core_pack_manifest_v2`
     * `format_features` fails closed so older APKs never download incompatible weight formats.
     */
    val SUPPORTED_FORMAT_FEATURES: Set<String> = setOf(
        "fitq_2.0",
        "fitq_2.0.7",
        "exact_block_float",
        "q4ep_v1",
        "q4pr_v1",
        "dflash2_gu64",
        "q4ws_v1",
        "hqur_v1",
        "q4ocr_v1",
        "q4sc_w2_fwht128",
        "q4vp_frspec",
        "q4ac_v1",
        "q4v_27l",
        "q4e2_page4k_q4",
    )

    private val SEMVER_TRIPLE_RE = Regex("""^(\d+)\.(\d+)\.(\d+)$""")

    fun parseSemverTriple(raw: String): Triple<Int, Int, Int>? {
        val m = SEMVER_TRIPLE_RE.matchEntire(raw.trim().removePrefix("v").removePrefix("V")) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].toIntOrNull() ?: return null
        val patch = m.groupValues[3].toIntOrNull() ?: return null
        return Triple(major, minor, patch)
    }

    /**
     * Fail-closed engine semver compatibility gate: returns `true` iff both [minEngineVersion] and
     * [currentEngineVersion] are valid `major.minor.patch` triples and `current >= min`.
     */
    fun isEngineVersionCompatible(
        minEngineVersion: String,
        currentEngineVersion: String = CURRENT_ENGINE_VERSION,
    ): Boolean {
        val min = parseSemverTriple(minEngineVersion) ?: return false
        val cur = parseSemverTriple(currentEngineVersion) ?: return false
        if (cur.first != min.first) return cur.first > min.first
        if (cur.second != min.second) return cur.second > min.second
        return cur.third >= min.third
    }

    /**
     * Fail-closed format feature gate: returns `true` iff every non-blank required feature token is
     * in [supportedFeatures] (rejecting unknown or blank entries).
     */
    fun areFormatFeaturesSupported(
        requiredFeatures: List<String>,
        supportedFeatures: Set<String> = SUPPORTED_FORMAT_FEATURES,
    ): Boolean {
        if (requiredFeatures.isEmpty()) return true
        return requiredFeatures.all { feat ->
            val norm = feat.trim().lowercase(Locale.ROOT)
            norm.isNotEmpty() && norm in supportedFeatures
        }
    }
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
    // SINGLE CENTRALIZED CORE_PACK DEFINITION (Harmony v4.1.0 — MidhatN/Harmony-v4/core/)
    //
    // Wires all 13 locked v4.1.0 MidhatN/Harmony-v4 core/ artifacts (plus canonical .q4sc.json
    // companion = 14 files) with exact verified sizes & SHA-256s from HEAD 7756796c.
    // ============================================================================================
    private val v8CoreArtifactsList: List<HarmonyCorePackArtifactEntry> = buildList {
        if (ModelCatalog.V8_TRUNK_SHA256.length == 64 && ModelCatalog.V8_TRUNK_SIZE_BYTES > 0L) {
            add(
                HarmonyCorePackArtifactEntry(
                    id = "trunk_v41_bpw20_srow180",
                    role = "llm_trunk",
                    required = true,
                    filename = ModelCatalog.V8_TRUNK_FILENAME,
                    bytes = ModelCatalog.V8_TRUNK_SIZE_BYTES,
                    sha256 = ModelCatalog.V8_TRUNK_SHA256,
                    relativePath = ModelCatalog.V8_TRUNK_RELPATH,
                    description = "Harmony v4.1 Core LLM Trunk (FITQ 2.0 · 2.02 bpw s_row-180)",
                ),
            )
        }
        add(
            HarmonyCorePackArtifactEntry(
                id = "expert_perm_v41_bpw20_srow180",
                role = "expert_perm",
                required = true,
                filename = ModelCatalog.V8_EXPERT_PERM_FILENAME,
                bytes = ModelCatalog.V8_EXPERT_PERM_SIZE_BYTES,
                sha256 = ModelCatalog.V8_EXPERT_PERM_SHA256,
                relativePath = ModelCatalog.V8_EXPERT_PERM_RELPATH,
                description = "Harmony v4.1 Expert Permutation Sidecar (Q4EP v1)",
            ),
        )
        add(
            HarmonyCorePackArtifactEntry(
                id = "expert_freq_v41_bpw20_srow180",
                role = "expert_profile",
                required = true,
                filename = ModelCatalog.V8_EXPERT_FREQ_FILENAME,
                bytes = ModelCatalog.V8_EXPERT_FREQ_SIZE_BYTES,
                sha256 = ModelCatalog.V8_EXPERT_FREQ_SHA256,
                relativePath = ModelCatalog.V8_EXPERT_FREQ_RELPATH,
                description = "Harmony v4.1 Expert Routing Warm-Fill Profile (Q4PR v1)",
            ),
        )
        add(
            HarmonyCorePackArtifactEntry(
                id = "tokenizer",
                role = "tokenizer",
                required = true,
                filename = ModelCatalog.TOKENIZER_FILENAME,
                bytes = ModelCatalog.TOKENIZER_SIZE_BYTES,
                sha256 = ModelCatalog.TOKENIZER_SHA256,
                relativePath = ModelCatalog.TOKENIZER_RELPATH,
                description = "Qwen4 Binary Tokenizer (.q4t)",
            ),
        )
        add(
            HarmonyCorePackArtifactEntry(
                id = "engram_q4",
                role = "engram_table",
                required = true,
                filename = ModelCatalog.ENGRAM_Q4_FILENAME,
                bytes = ModelCatalog.ENGRAM_Q4_SIZE_BYTES,
                sha256 = ModelCatalog.ENGRAM_Q4_SHA256,
                relativePath = ModelCatalog.ENGRAM_Q4_RELPATH,
                description = "Engram Q4 Memory Table (.q4e2)",
            ),
        )
        if (ModelCatalog.V8_DFLASH2_SHA256.length == 64 && ModelCatalog.V8_DFLASH2_SIZE_BYTES > 0L) {
            add(
                HarmonyCorePackArtifactEntry(
                    id = "dflash2_v41_oceanz_gu64",
                    role = "speculative_drafter",
                    required = true,
                    filename = ModelCatalog.V8_DFLASH2_FILENAME,
                    bytes = ModelCatalog.V8_DFLASH2_SIZE_BYTES,
                    sha256 = ModelCatalog.V8_DFLASH2_SHA256,
                    relativePath = ModelCatalog.V8_DFLASH2_RELPATH,
                    description = "DFlash2 v4.1 OceanZ GU64 Speculative Drafter (.q4d)",
                ),
            )
        }
        add(
            HarmonyCorePackArtifactEntry(
                id = "lm_head_w2_v41_canonical",
                role = "lm_head_overlay",
                required = true,
                filename = ModelCatalog.V8_LM_HEAD_OVERLAY_FILENAME,
                bytes = ModelCatalog.V8_LM_HEAD_OVERLAY_SIZE_BYTES,
                sha256 = ModelCatalog.V8_LM_HEAD_OVERLAY_SHA256,
                relativePath = ModelCatalog.V8_LM_HEAD_OVERLAY_RELPATH,
                companionFilename = ModelCatalog.V8_LM_HEAD_COMPANION_FILENAME,
                companionSizeBytes = ModelCatalog.V8_LM_HEAD_COMPANION_SIZE_BYTES,
                companionSha256 = ModelCatalog.V8_LM_HEAD_COMPANION_SHA256,
                description = "2-Bit FWHT-128 Canonical LM-Head Shortlist Sidecar (.q4sc)",
            ),
        )
        add(
            HarmonyCorePackArtifactEntry(
                id = "q4ac_v7_gsp_table",
                role = "ace_gsp",
                required = true,
                filename = ModelCatalog.V8_ACE_GSP_FILENAME,
                bytes = ModelCatalog.V8_ACE_GSP_SIZE_BYTES,
                sha256 = ModelCatalog.V8_ACE_GSP_SHA256,
                relativePath = ModelCatalog.V8_ACE_GSP_RELPATH,
                description = "ACE Cold-Miss Skip GSP Prior Table (Q4AC v1)",
            ),
        )
        add(
            HarmonyCorePackArtifactEntry(
                id = "vision_27l",
                role = "vision_vit",
                required = true,
                filename = ModelCatalog.VISION_FILENAME,
                bytes = ModelCatalog.VISION_SIZE_BYTES,
                sha256 = ModelCatalog.VISION_SHA256,
                relativePath = ModelCatalog.VISION_RELPATH,
                description = "Vision 27L ViT Encoder (.q4v)",
            ),
        )
        add(
            HarmonyCorePackArtifactEntry(
                id = "waraqa_turath_h96_q8",
                role = "arabic_ocr",
                required = true,
                filename = ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME,
                bytes = ModelCatalog.OCR_WARAQA_TURATH_H96_SIZE_BYTES,
                sha256 = ModelCatalog.OCR_WARAQA_TURATH_H96_SHA256,
                relativePath = ModelCatalog.OCR_WARAQA_TURATH_H96_RELPATH,
                description = "Waraqa Turath H=96 Pure-C11 Arabic OCR (33.4 MiB · .q4ocr)",
            ),
        )
        add(
            HarmonyCorePackArtifactEntry(
                id = "ple_warmseed_226k",
                role = "warmseed",
                required = true,
                filename = ModelCatalog.V8_PLE_WARMSEED_FILENAME,
                bytes = ModelCatalog.V8_PLE_WARMSEED_SIZE_BYTES,
                sha256 = ModelCatalog.V8_PLE_WARMSEED_SHA256,
                relativePath = ModelCatalog.V8_PLE_WARMSEED_RELPATH,
                description = "Engram PLE Hot-Pin Warm-Seed (226K rows · Q4WS)",
            ),
        )
        add(
            HarmonyCorePackArtifactEntry(
                id = "hqur_v1_canonical_quran",
                role = "quran_db",
                required = true,
                filename = ModelCatalog.V8_QURAN_DB_FILENAME,
                bytes = ModelCatalog.V8_QURAN_DB_SIZE_BYTES,
                sha256 = ModelCatalog.V8_QURAN_DB_SHA256,
                relativePath = ModelCatalog.V8_QURAN_DB_RELPATH,
                description = "Canonical Hafs Uthmani Quran Verifier DB (HQUR v1)",
            ),
        )
        if (ModelCatalog.V8_FRSPEC_VOCAB_SHA256.length == 64 && ModelCatalog.V8_FRSPEC_VOCAB_SIZE_BYTES > 0L) {
            add(
                HarmonyCorePackArtifactEntry(
                    id = "frspec_vocab_perm_65536",
                    role = "frspec_vocab",
                    required = true,
                    filename = ModelCatalog.V8_FRSPEC_VOCAB_FILENAME,
                    bytes = ModelCatalog.V8_FRSPEC_VOCAB_SIZE_BYTES,
                    sha256 = ModelCatalog.V8_FRSPEC_VOCAB_SHA256,
                    relativePath = ModelCatalog.V8_FRSPEC_VOCAB_RELPATH,
                    description = "FR-Spec Stratified Vocab Permutation (65,536 · 424/424 Uthmani)",
                ),
            )
        }
    }

    private val v8MissingCoreRoles: List<String> = buildList {
        val present = v8CoreArtifactsList.map { it.role.lowercase(Locale.ROOT) }.toSet()
        for (req in REQUIRED_CORE_MANIFEST_ROLES.sorted()) {
            if (req !in present) add(req)
        }
    }

    val CORE_PACK: HarmonyCorePackSpec = HarmonyCorePackSpec(
        schema = CORE_PACK_MANIFEST_SCHEMA,
        packId = "core_ai_v8_harmony_v4",
        packTier = MANDATORY_CORE_TIER,
        displayName = "Harmony V8 Core",
        version = "v4.1.0",
        fitqVersion = "2.0.0-srow180",
        hfRepo = ModelCatalog.HF_REPO_ID,
        hfRevision = "main",
        maxTrunkQ4rmBytes = ModelCatalog.V8_TRUNK_SIZE_BYTES,
        totalBytes = v8CoreArtifactsList.sumOf { it.bytes + it.companionSizeBytes },
        fitq2WeightsSha256 = ModelCatalog.V8_TRUNK_SHA256,
        missingRequiredRoles = v8MissingCoreRoles,
        readyFor1ClickDownload = v8MissingCoreRoles.isEmpty(),
        artifacts = v8CoreArtifactsList,
    )

    // ============================================================================================
    // LOCKED HARMONY v5.0.0 CORE PACK DEFINITION (MidhatN/Harmony-v5/core/)
    //
    // Pins all 13 primary artifacts + 1 .q4sc.json companion (= 14 files) verified on SM8850
    // Hexagon v81 (FITQ v2.0.7 + Dual-Regime Heal + Arm 2 Arabic On-Policy DFlash-2 + Q4AC-GSP).
    // ============================================================================================
    private val v50CoreArtifactsList: List<HarmonyCorePackArtifactEntry> = listOf(
        HarmonyCorePackArtifactEntry(
            id = "trunk_v50_202bpw",
            role = "llm_trunk",
            required = true,
            filename = ModelCatalog.V50_TRUNK_FILENAME,
            bytes = ModelCatalog.V50_TRUNK_SIZE_BYTES,
            sha256 = ModelCatalog.V50_TRUNK_SHA256,
            relativePath = ModelCatalog.V50_TRUNK_RELPATH,
            description = "Harmony v5.0 Core LLM Trunk (FITQ 2.0.7 · Dual-Regime Heal · 2.02 bpw)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "expert_perm_v50",
            role = "expert_perm",
            required = true,
            filename = ModelCatalog.V50_EXPERT_PERM_FILENAME,
            bytes = ModelCatalog.V50_EXPERT_PERM_SIZE_BYTES,
            sha256 = ModelCatalog.V50_EXPERT_PERM_SHA256,
            relativePath = ModelCatalog.V50_EXPERT_PERM_RELPATH,
            description = "Harmony v5.0 Expert Permutation Sidecar (Q4EP v1)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "expert_freq_v50",
            role = "expert_profile",
            required = true,
            filename = ModelCatalog.V50_EXPERT_FREQ_FILENAME,
            bytes = ModelCatalog.V50_EXPERT_FREQ_SIZE_BYTES,
            sha256 = ModelCatalog.V50_EXPERT_FREQ_SHA256,
            relativePath = ModelCatalog.V50_EXPERT_FREQ_RELPATH,
            description = "Harmony v5.0 Expert Routing Warm-Fill Profile (Q4PR v1)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "tokenizer",
            role = "tokenizer",
            required = true,
            filename = ModelCatalog.TOKENIZER_FILENAME,
            bytes = ModelCatalog.TOKENIZER_SIZE_BYTES,
            sha256 = ModelCatalog.TOKENIZER_SHA256,
            relativePath = ModelCatalog.TOKENIZER_RELPATH,
            description = "Qwen4 Binary Tokenizer (.q4t)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "engram_q4",
            role = "engram_table",
            required = true,
            filename = ModelCatalog.ENGRAM_Q4_FILENAME,
            bytes = ModelCatalog.ENGRAM_Q4_SIZE_BYTES,
            sha256 = ModelCatalog.ENGRAM_Q4_SHA256,
            relativePath = ModelCatalog.ENGRAM_Q4_RELPATH,
            description = "Engram Q4 Memory Table (.q4e2)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "dflash2_v50_ar_w4q8",
            role = "speculative_drafter",
            required = true,
            filename = ModelCatalog.V50_DFLASH2_FILENAME,
            bytes = ModelCatalog.V50_DFLASH2_SIZE_BYTES,
            sha256 = ModelCatalog.V50_DFLASH2_SHA256,
            relativePath = ModelCatalog.V50_DFLASH2_RELPATH,
            description = "Harmony v5.0 Bilingual Arabic On-Policy DFlash-2 Drafter (.q4d)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "lm_head_w2_v50",
            role = "lm_head_overlay",
            required = true,
            filename = ModelCatalog.V50_LM_HEAD_OVERLAY_FILENAME,
            bytes = ModelCatalog.V50_LM_HEAD_OVERLAY_SIZE_BYTES,
            sha256 = ModelCatalog.V50_LM_HEAD_OVERLAY_SHA256,
            relativePath = ModelCatalog.V50_LM_HEAD_OVERLAY_RELPATH,
            companionFilename = ModelCatalog.V50_LM_HEAD_COMPANION_FILENAME,
            companionSizeBytes = ModelCatalog.V50_LM_HEAD_COMPANION_SIZE_BYTES,
            companionSha256 = ModelCatalog.V50_LM_HEAD_COMPANION_SHA256,
            description = "Harmony v5.0 2-Bit FWHT-128 LM-Head Shortlist Sidecar (.q4sc)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "q4ac_v50_gsp_table",
            role = "ace_gsp",
            required = true,
            filename = ModelCatalog.V50_ACE_GSP_FILENAME,
            bytes = ModelCatalog.V50_ACE_GSP_SIZE_BYTES,
            sha256 = ModelCatalog.V50_ACE_GSP_SHA256,
            relativePath = ModelCatalog.V50_ACE_GSP_RELPATH,
            description = "Harmony v5.0 ACE Cold-Miss Skip GSP Prior Table (Q4AC v1)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "vision_27l",
            role = "vision_vit",
            required = true,
            filename = ModelCatalog.VISION_FILENAME,
            bytes = ModelCatalog.VISION_SIZE_BYTES,
            sha256 = ModelCatalog.VISION_SHA256,
            relativePath = ModelCatalog.VISION_RELPATH,
            description = "Vision 27L ViT Encoder (.q4v)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "waraqa_turath_h96_q8",
            role = "arabic_ocr",
            required = true,
            filename = ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME,
            bytes = ModelCatalog.OCR_WARAQA_TURATH_H96_SIZE_BYTES,
            sha256 = ModelCatalog.OCR_WARAQA_TURATH_H96_SHA256,
            relativePath = ModelCatalog.OCR_WARAQA_TURATH_H96_RELPATH,
            description = "Waraqa Turath H=96 Pure-C11 Arabic OCR (33.4 MiB · .q4ocr)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "ple_warmseed_226k",
            role = "warmseed",
            required = true,
            filename = ModelCatalog.V8_PLE_WARMSEED_FILENAME,
            bytes = ModelCatalog.V8_PLE_WARMSEED_SIZE_BYTES,
            sha256 = ModelCatalog.V8_PLE_WARMSEED_SHA256,
            relativePath = ModelCatalog.V8_PLE_WARMSEED_RELPATH,
            description = "Engram PLE Hot-Pin Warm-Seed (226K rows · Q4WS)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "hqur_v1_canonical_quran",
            role = "quran_db",
            required = true,
            filename = ModelCatalog.V8_QURAN_DB_FILENAME,
            bytes = ModelCatalog.V8_QURAN_DB_SIZE_BYTES,
            sha256 = ModelCatalog.V8_QURAN_DB_SHA256,
            relativePath = ModelCatalog.V8_QURAN_DB_RELPATH,
            description = "Canonical Hafs Uthmani Quran Verifier DB (HQUR v1)",
        ),
        HarmonyCorePackArtifactEntry(
            id = "frspec_vocab_perm_65536_v50",
            role = "frspec_vocab",
            required = true,
            filename = ModelCatalog.V50_FRSPEC_VOCAB_FILENAME,
            bytes = ModelCatalog.V50_FRSPEC_VOCAB_SIZE_BYTES,
            sha256 = ModelCatalog.V50_FRSPEC_VOCAB_SHA256,
            relativePath = ModelCatalog.V50_FRSPEC_VOCAB_RELPATH,
            description = "Harmony v5.0 FR-Spec Stratified Vocab Permutation (65,536 · 100% Arabic+Bidi)",
        ),
    )

    val V50_CORE_PACK: HarmonyCorePackSpec = HarmonyCorePackSpec(
        schema = CORE_PACK_MANIFEST_SCHEMA_V2,
        packId = "core_ai_v5_harmony",
        packTier = MANDATORY_CORE_TIER,
        displayName = "Harmony v5.0 Core",
        version = "v5.0.0",
        fitqVersion = "2.0.7-feed-heal",
        hfRepo = ModelCatalog.HF_V5_REPO_ID,
        hfRevision = "main",
        maxTrunkQ4rmBytes = ModelCatalog.V50_TRUNK_SIZE_BYTES,
        totalBytes = v50CoreArtifactsList.sumOf { it.bytes + it.companionSizeBytes },
        fitq2WeightsSha256 = ModelCatalog.V50_TRUNK_SHA256,
        missingRequiredRoles = emptyList(),
        readyFor1ClickDownload = true,
        artifacts = v50CoreArtifactsList,
        minEngineVersion = CURRENT_ENGINE_VERSION,
        formatFeatures = listOf(
            "fitq_2.0.7",
            "exact_block_float",
            "q4ep_v1",
            "q4pr_v1",
            "dflash2_gu64",
            "q4ws_v1",
            "hqur_v1",
            "q4ocr_v1",
            "q4sc_w2_fwht128",
            "q4vp_frspec",
            "q4ac_v1",
            "q4v_27l",
            "q4e2_page4k_q4",
        ),
        replacesLegacyFiles = listOf(
            ModelCatalog.V8_TRUNK_FILENAME,
            ModelCatalog.V7_TRUNK_FILENAME,
            ModelCatalog.V8_EXPERT_PERM_FILENAME,
            ModelCatalog.V8_EXPERT_FREQ_FILENAME,
            ModelCatalog.V8_DFLASH2_FILENAME,
            ModelCatalog.V7_DFLASH2_FILENAME,
            ModelCatalog.V8_LM_HEAD_OVERLAY_FILENAME,
            ModelCatalog.V8_LM_HEAD_COMPANION_FILENAME,
            ModelCatalog.V8_ACE_GSP_FILENAME,
            ModelCatalog.V8_FRSPEC_VOCAB_FILENAME,
            "nuqta_08b_harmony_v8_uthmani_v6_q8.q4vo",
            "qwen35_0.8b_reflex_v1.q4rf",
            "supertonic3_q8.q4aud",
            "supertonic3_q4.q4aud",
            "yunet_q8.q4aud",
        ),
    )

    val CORE_AI_DESCRIPTOR = HarmonyPackDescriptor(
        id = HarmonyPackId.CORE_AI,
        required = true,
        defaultSizeBytes = CORE_PACK.totalBytes,
        artifactCount = CORE_PACK.artifacts.size,
    )

    val VOICE_DESCRIPTOR = HarmonyPackDescriptor(
        id = HarmonyPackId.VOICE,
        required = false,
        defaultSizeBytes = AudioModelCatalog.DEFAULT_VOICE_BUNDLE_TOTAL_BYTES,
        artifactCount = AudioModelCatalog.VOICE_PACK_ARTIFACTS.size,
    )

    val IMAGE_GENERATION_DESCRIPTOR = HarmonyPackDescriptor(
        id = HarmonyPackId.IMAGE_GENERATION,
        required = false,
        defaultSizeBytes = ImageModelCatalog.FLUX2_KLEIN_4B_PACK.totalDiskBytes,
        artifactCount = ImageModelCatalog.builtInVerifiedArtifactsForPack(ImageModelCatalog.FLUX2_KLEIN_4B_PACK).size,
    )

    /**
     * The exact 3 options exposed in the Harmony v4.0.0 APK UI (`size == 3`, strictly ordered):
     * 1. Harmony V8 Core (Required)
     * 2. Voice Pack (Optional)
     * 3. Image Generation Pack (Optional, >= 8 GB RAM)
     */
    val USER_VISIBLE_PACKS: List<HarmonyPackDescriptor> = listOf(
        CORE_AI_DESCRIPTOR,
        VOICE_DESCRIPTOR,
        IMAGE_GENERATION_DESCRIPTOR,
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
        "arabic_ocr", "ocr_pack", "ocr", "vlocr" -> ModelRole.OCR_PACK
        "speculative_drafter", "dflash2", "drafter" -> ModelRole.DFLASH2
        "tokenizer" -> ModelRole.TOKENIZER
        "lm_head_overlay", "overlay" -> ModelRole.OVERLAY
        "reflex" -> ModelRole.REFLEX
        "quran_db", "quran", "hqur" -> ModelRole.QURAN_DB
        "warmseed", "ple_warmseed", "engram_warmseed" -> ModelRole.WARMSEED
        "frspec_vocab", "expert_perm", "vocab_perm", "expert_profile", "routing_profile", "ace_gsp", "q4ac", "profile" -> ModelRole.PROFILE
        else -> ModelRole.fromWire(roleWire, filename)
    }

    private fun JSONObject.optNonNullString(key: String, fallback: String = ""): String =
        if (isNull(key)) fallback else optString(key, fallback).trim()

    /**
     * Parses `harmony_v5_core_pack.json` (`schema = "harmony_core_pack_manifest_v2"`,
     * `hf_repo = "MidhatN/Harmony-v5"`, `min_engine_version`, `format_features`) OR legacy
     * `harmony_v7_core_pack.json` (`schema = "harmony_core_pack_manifest_v1"`,
     * `hf_repo = "MidhatN/Harmony-v4"`).
     *
     * Fail-closed: returns `null` on malformed JSON, unknown schema, untrusted `hf_repo`, or
     * unsafe/unallowlisted URLs. Callers must check `spec.isLiveDownloadable` (which additionally
     * enforces `min_engine_version` & `format_features`) before switching live downloads away
     * from [CORE_PACK].
     */
    fun parseCorePackManifestJson(json: String): HarmonyCorePackSpec? {
        return runCatching {
            val root = JSONObject(json)
            val schema = root.optNonNullString("schema", "")
            if (schema !in SUPPORTED_CORE_PACK_MANIFEST_SCHEMAS) return null
            val packId = root.optNonNullString("pack_id", "")
            if (packId.isBlank()) return null
            val packTier = root.optNonNullString("pack_tier", MANDATORY_CORE_TIER)
            val displayName = root.optNonNullString(
                "display_name",
                if (schema == CORE_PACK_MANIFEST_SCHEMA_V2) "Harmony v5.0 Core" else "Core AI (Harmony V7)",
            )
            val version = root.optNonNullString("version", "")
            val fitqVersion = root.optNonNullString("fitq_version", "")
            val defaultRepo = if (schema == CORE_PACK_MANIFEST_SCHEMA_V2) {
                ModelCatalog.HF_V5_REPO_ID
            } else {
                ModelCatalog.HF_REPO_ID
            }
            val hfRepo = root.optNonNullString("hf_repo", defaultRepo)
            val hfRevision = root.optNonNullString("hf_revision", "main")
            if (!ModelCatalog.isAllowedHfRepo(hfRepo) || hfRevision != "main") {
                return null
            }
            val repoBaseUrl = ModelCatalog.hfBaseUrlForRepoOrNull(hfRepo) ?: return null
            val minEngineVersion = root.optNonNullString("min_engine_version", "")
            val featuresArr: JSONArray? = root.optJSONArray("format_features")
            val formatFeatures = buildList {
                if (featuresArr != null) {
                    for (i in 0 until featuresArr.length()) {
                        if (featuresArr.isNull(i)) continue
                        val feat = featuresArr.optString(i, "").trim()
                        if (feat.isNotBlank()) add(feat)
                    }
                }
            }
            val replacesArr: JSONArray? = root.optJSONArray("replaces_legacy_files")
            val replacesLegacy = buildList {
                if (replacesArr != null) {
                    for (i in 0 until replacesArr.length()) {
                        if (replacesArr.isNull(i)) continue
                        val legacy = replacesArr.optString(i, "").trim()
                        if (legacy.isNotBlank() && !legacy.contains("..") && !legacy.contains("/") && !legacy.contains("\\")) {
                            add(ModelCatalog.sanitizeFilename(legacy))
                        }
                    }
                }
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
                val url = "$repoBaseUrl$rawRel"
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
                    val compUrl = "$repoBaseUrl${resolveCompanionRelativePath(rawRel, compName)}"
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
                minEngineVersion = minEngineVersion,
                formatFeatures = formatFeatures,
                replacesLegacyFiles = replacesLegacy,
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
                            hfRepoId = remote.hfRepoId,
                        )
                    } else {
                        builtIn
                    }
                }
            }
        }

        HarmonyPackId.IMAGE_GENERATION -> {
            ImageModelCatalog.resolveMergedArtifactsForPack(
                ImageModelCatalog.defaultOfficialPack(),
                catalog,
            )
        }

        HarmonyPackId.VOICE -> {
            val byName = catalog.associateBy { it.filename.lowercase(Locale.ROOT) }
            AudioModelCatalog.VOICE_PACK_ARTIFACTS.map { builtIn ->
                val remote = byName[builtIn.filename.lowercase(Locale.ROOT)]
                if (remote != null &&
                    remote.sha256.length == 64 &&
                    ModelCatalog.isAllowedDownloadUrl(remote.downloadUrl)
                ) {
                    builtIn.copy(
                        sizeBytes = if (remote.sizeBytes > 0L) remote.sizeBytes else builtIn.sizeBytes,
                        sha256 = remote.sha256,
                        mirrors = remote.mirrors,
                        remoteRelativePath = remote.remoteRelativePath.ifBlank { builtIn.remoteRelativePath },
                        hfRepoId = remote.hfRepoId,
                    )
                } else {
                    builtIn
                }
            }
        }
    }

    /**
     * Builds the complete resumable-download lookup catalog covering the active [coreSpec]
     * (including `V50_CORE_PACK` primary + `.q4sc.json` companions), all 6/6 cross-repo Image Pack
     * files, all 9/9 Voice Pack files, and legacy Day-1 defaults so paused `.part` downloads always
     * resolve cleanly even offline before a remote manifest refresh completes.
     */
    fun buildResumableDownloadCatalog(
        coreSpec: HarmonyCorePackSpec,
        catalog: List<ModelArtifact>,
    ): List<ModelArtifact> {
        val byName = LinkedHashMap<String, ModelArtifact>()
        fun addWithCompanion(art: ModelArtifact) {
            byName.putIfAbsent(art.filename.lowercase(Locale.ROOT), art)
            art.companionArtifact?.let { comp ->
                byName.putIfAbsent(comp.filename.lowercase(Locale.ROOT), comp)
            }
        }
        coreSpec.toModelArtifacts().forEach(::addWithCompanion)
        resolvePackArtifacts(HarmonyPackId.IMAGE_GENERATION, catalog).forEach(::addWithCompanion)
        resolvePackArtifacts(HarmonyPackId.VOICE, catalog).forEach(::addWithCompanion)
        ModelCatalog.mergeBuiltInDayOneDefaults(catalog).forEach(::addWithCompanion)
        return byName.values.toList()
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
        var anyRunning = false
        var anyEnqueued = false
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
                transfer != null && transfer.state == "RUNNING" -> {
                    anyRunning = true
                    downloadedBytes += transfer.bytesDone.coerceIn(0L, expectedSize.coerceAtLeast(transfer.bytesTotal))
                    speedBps += transfer.speedBps.coerceAtLeast(0L)
                }
                transfer != null && transfer.state == "ENQUEUED" -> {
                    anyEnqueued = true
                    val effectiveDone = maxOf(
                        transfer.bytesDone.coerceAtLeast(0L),
                        (partialBytes ?: 0L).coerceAtLeast(0L),
                    )
                    downloadedBytes += effectiveDone.coerceIn(0L, expectedSize.coerceAtLeast(transfer.bytesTotal))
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
        val etaSeconds = if (anyRunning && speedBps > 0L && remaining > 0L) remaining / speedBps else -1L
        val status = when {
            allInstalled -> HarmonyPackStatus.INSTALLED
            anyRunning -> HarmonyPackStatus.DOWNLOADING
            anyEnqueued -> HarmonyPackStatus.QUEUED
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
