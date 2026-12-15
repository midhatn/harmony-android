// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import org.json.JSONArray
import org.json.JSONObject

enum class ModelRole(val wire: String, val label: String) {
    TRUNK("trunk", "Model Trunk (.q4rm)"),
    ENGRAM("engram", "Engram Table (.q4e2)"),
    VISION("vision", "Vision 27L ViT (.q4v)"),
    DFLASH2("dflash2", "DFlash2 Drafter (.q4d)"),
    TOKENIZER("tokenizer", "Tokenizer (.q4t)"),
    PROFILE("profile", "Routing Profile (.q4p)"),
    OVERLAY("overlay", "Reasoning Overlay (.q4sc)"),
    IMAGE_PACK("image_pack", "Image Pack (.q4img)"),
    OTHER("other", "Model Artifact");

    companion object {
        fun fromWire(value: String, filename: String): ModelRole {
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) }?.let { return it }
            return when {
                filename.endsWith(".q4rm", ignoreCase = true) -> TRUNK
                filename.endsWith(".q4e2", ignoreCase = true) || filename.endsWith(".q4e", ignoreCase = true) -> ENGRAM
                filename.endsWith(".q4v", ignoreCase = true) -> VISION
                filename.endsWith(".q4d", ignoreCase = true) -> DFLASH2
                filename.endsWith(".q4t", ignoreCase = true) -> TOKENIZER
                filename.endsWith(".q4p", ignoreCase = true) -> PROFILE
                filename.endsWith(".q4sc", ignoreCase = true) -> OVERLAY
                filename.endsWith(".q4img", ignoreCase = true) -> IMAGE_PACK
                else -> OTHER
            }
        }
    }
}

enum class ModelGeneration(val label: String) {
    V5A("Harmony V5-A"),
    V4("Harmony V4"),
    SHARED("Shared");
}

enum class EngramChoice(
    val label: String,
    val subtitle: String,
    val chipLabel: String,
) {
    Q4_FAST(
        label = "Recommended · 10 GB Memory (~21 GB total)",
        subtitle = "10.57 GB · 95.49% full-model match · Downloads ~2× faster & saves 10.6 GB",
        chipLabel = "10 GB (~21 GB)",
    ),
    I8_MAX(
        label = "Max Quality · 20 GB Memory (~32 GB total)",
        subtitle = "21.14 GB · 96.02% match (+0.53% higher for +10.6 GB storage)",
        chipLabel = "20 GB (~32 GB)",
    ),
    NONE(
        label = "Skip Engram (Smallest Download)",
        subtitle = "Trunk + Tokenizer only (~11 GB total)",
        chipLabel = "No Engram",
    ),
}

data class ModelArtifact(
    val id: String,
    val name: String,
    val filename: String,
    val role: ModelRole,
    val sizeBytes: Long,
    val sha256: String,
    val description: String,
    val required: Boolean = false,
    val recommended: Boolean = false,
    val mirrors: List<String> = emptyList(),
    val companionFilename: String = "",
    val companionSizeBytes: Long = 0L,
    val companionSha256: String = "",
    val generation: ModelGeneration = ModelCatalog.detectGeneration(filename),
) {
    val downloadUrl: String
        get() = "${ModelCatalog.HF_BASE_URL}$filename"

    val candidateUrls: List<String>
        get() = (listOf(downloadUrl) + mirrors.filter { ModelCatalog.isAllowedDownloadUrl(it) }).distinct()

    val companionArtifact: ModelArtifact?
        get() = companionFilename.takeIf { it.isNotBlank() }?.let { cf ->
            ModelArtifact(
                id = "${id}_manifest",
                name = "$name (Manifest)",
                filename = cf,
                role = ModelRole.OTHER,
                sizeBytes = companionSizeBytes,
                sha256 = companionSha256,
                description = "Companion manifest required alongside $filename.",
                required = false,
                recommended = false,
                mirrors = mirrors.mapNotNull { m ->
                    val base = m.substringBeforeLast('/')
                    val cand = "$base/$cf"
                    cand.takeIf { ModelCatalog.isAllowedDownloadUrl(it) }
                },
            )
        }
}

/**
 * Single source of truth for Harmony model downloads:
 * exclusively `https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81/resolve/main/`
 * (plus strictly allowlisted official HTTPS mirrors verifying the exact same SHA-256).
 */
object ModelCatalog {
    const val HF_REPO_ID = "MidhatN/Qwen4-35B-A3B-HexagonV81"
    const val HF_BASE_URL = "https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81/resolve/main/"
    const val MANIFEST_URL = "${HF_BASE_URL}manifest.json"
    const val GITHUB_REPO_URL = "https://github.com/midhatn/harmony-hexagon-v81"
    const val ANDROID_REPO_URL = "https://github.com/midhatn/harmony-android"

    const val V5A_TRUNK_FILENAME = "Qwen4-35B-A3B-Harmony-V5A_fitq_10g_ac.q4rm"
    const val V5A_OVERLAY_FILENAME = "swift_attn_overlay_v5a.q4sc"
    const val V5A_DFLASH2_FILENAME = "dflash2_harmony_v5_ac_swift_w4q8.q4d"

    const val V4_TRUNK_FILENAME = "Qwen4-35B-A3B-Harmony-V4_fitq_10g_ac.q4rm"
    const val V4_OVERLAY_FILENAME = "swift_attn_overlay_v4.q4sc"
    const val V4_DFLASH2_FILENAME = "dflash2_oceanz_hvx_w4q8.q4d"

    const val ENGRAM_Q4_FILENAME = "engram_page4k_q4.q4e2"
    const val ENGRAM_I8_FILENAME = "engram_page4k_i8.q4e2"
    const val VISION_FILENAME = "qwen4_vision_q8.q4v"
    const val TOKENIZER_FILENAME = "tokenizer.q4t"

    // Exact real measured 40-layer BF16 evaluation match metrics (10 GB Q4 vs 20 GB INT8 Engram)
    const val ENGRAM_Q4_MATCH_PCT = "95.49%"
    const val ENGRAM_I8_MATCH_PCT = "96.02%"
    const val ENGRAM_MATCH_DELTA_PCT = "+0.53%"
    const val ENGRAM_STORAGE_DELTA_GB = "10.6 GB"

    fun engramFilenameFor(choice: EngramChoice): String = when (choice) {
        EngramChoice.I8_MAX -> ENGRAM_I8_FILENAME
        else -> ENGRAM_Q4_FILENAME
    }

    fun detectGeneration(filename: String): ModelGeneration {
        val f = filename.lowercase()
        return when {
            f.contains("v5a") || f.contains("harmony_v5") || f.contains("harmony-v5") -> ModelGeneration.V5A
            f.contains("_v4") || f.contains("-v4") || f.startsWith("v4_") || f.contains("oceanz") -> ModelGeneration.V4
            else -> ModelGeneration.SHARED
        }
    }

    private val ALLOWED_HTTPS_PREFIXES: List<String> = listOf(
        HF_BASE_URL,
        "https://github.com/midhatn/harmony-hexagon-v81/releases/download/",
        "https://github.com/midhatn/harmony-android/releases/download/",
    )

    fun isAllowedDownloadUrl(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        val matchedPrefix = ALLOWED_HTTPS_PREFIXES.firstOrNull { url.startsWith(it) } ?: return false
        val rel = url.removePrefix(matchedPrefix)
        if (rel.isBlank() || rel.contains("..") || rel.contains("://") || rel.startsWith("/")) {
            return false
        }
        return true
    }

    fun sanitizeFilename(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return cleaned.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "model.bin"
    }

    /**
     * Built-in catalog pointing strictly to MidhatN/Qwen4-35B-A3B-HexagonV81,
     * automatically refreshed when `manifest.json` is fetched over HTTPS.
     */
    val defaultArtifacts: List<ModelArtifact> = listOf(
        ModelArtifact(
            id = "trunk_v4_fitq_10g",
            name = "Qwen4-35B-A3B V4 FitQ 4-Code AlphaCentauri (Recommended)",
            filename = "Qwen4-35B-A3B-Harmony-V4_fitq_10g_ac.q4rm",
            role = ModelRole.TRUNK,
            sizeBytes = 12_168_491_008L,
            sha256 = "e024662f3d299810435177f31d16e904f7ffae0ff3d262c4f6eaba5eb07df28e",
            description = "4-code FITQ {t2,t2p5,t3,t4} AlphaCentauri + lossless P12B BF16 trunk (11.33 GiB, 0.1228 Pooled KL) for >= 12 GB (16/24 GB recommended) Snapdragon SM8850/SM8845 (v81) & SM8750 (v79) flagships.",
            required = true,
            recommended = true,
        ),
        ModelArtifact(
            id = "tokenizer",
            name = "Qwen4 Binary Tokenizer",
            filename = "tokenizer.q4t",
            role = ModelRole.TOKENIZER,
            sizeBytes = 6_074_368L,
            sha256 = "759339ff07fa61016bd108b19fdc45b8e95975a2d625316ec6a0655c33e92a1e",
            description = "Zero-dependency 248,320-token BPE binary tokenizer with chat & tool templates.",
            required = true,
            recommended = true,
        ),
        ModelArtifact(
            id = "engram_q4",
            name = "Engram Q4 Lloyd-4 — Recommended 10 GB Memory (10.57 GB • Default)",
            filename = ENGRAM_Q4_FILENAME,
            role = ModelRole.ENGRAM,
            sizeBytes = 10_570_530_816L,
            sha256 = "7926b93a8ccf9d64a3ef31b3ee267b645a1dd3e8d3d8a71597b378cc5dd9fd38",
            description = "Compact 0-RAM UFS 4.1 O_DIRECT Engram (~21 GB bundle): 95.49% full-model match, downloads ~2× faster and saves 10.6 GB vs 20 GB.",
            required = false,
            recommended = true,
        ),
        ModelArtifact(
            id = "dflash2_drafter",
            name = "DFlash2 Speculative Drafter (HVX W4/Q8)",
            filename = "dflash2_oceanz_hvx_w4q8.q4d",
            role = ModelRole.DFLASH2,
            sizeBytes = 275_714_048L,
            sha256 = "0f5f47fbfd097ce7e5e19a5328eeb8c0107ea69a06c269f24a6ab772a68a100e",
            description = "5-layer parallel speculative drafter (~263 MiB) boosting decode throughput.",
            required = false,
            recommended = true,
        ),
        ModelArtifact(
            id = "vision_27l",
            name = "Qwen4 27L Vision Encoder (Q8)",
            filename = VISION_FILENAME,
            role = ModelRole.VISION,
            sizeBytes = 480_382_976L,
            sha256 = "018412fec7a094156af7507db57ea5a3e34d231e9a69d4a64482078f20445e4a",
            description = "On-device Hexagon NPU Vision Transformer for image & 4-frame video understanding.",
            required = false,
            recommended = true,
        ),
        ModelArtifact(
            id = "engram_q4e2",
            name = "Engram INT8 — Max Quality 20 GB Memory (21.14 GB)",
            filename = ENGRAM_I8_FILENAME,
            role = ModelRole.ENGRAM,
            sizeBytes = 21_141_057_536L,
            sha256 = "088ed5d8e0b98e99ac7c8dc7fd7e9966d439db91b3b875781b130f5cbb08466e",
            description = "Max-Quality 0-RAM UFS 4.1 O_DIRECT Engram (~32 GB bundle): 96.02% full-model match (+0.53% higher for +10.6 GB storage).",
            required = false,
            recommended = false,
        ),
        ModelArtifact(
            id = "swift_overlay_v4",
            name = "Swift-Qwen4 Reasoning Overlay (+0 B RAM)",
            filename = "swift_attn_overlay_v4.q4sc",
            role = ModelRole.OVERLAY,
            sizeBytes = 1_088_552_960L,
            sha256 = "99a5bae5f57e37a394558af0ea2862e042893f95c7829bf65eeef476ef8b09ea",
            description = "+0 B RAM · Shorter <think> chains · Higher DFlash2 acceptance. Optional V1.1 dense attention overlay streamed in-place on load (paired with swift_attn_overlay_v4.q4sc.json).",
            required = false,
            recommended = false,
            companionFilename = "swift_attn_overlay_v4.q4sc.json",
            companionSizeBytes = 101_119L,
            companionSha256 = "c10ad45788d90eede45c037d20ceb54db6554e57e1acc31adeefec7313c73747",
            generation = ModelGeneration.V4,
        ),
        ModelArtifact(
            id = "trunk_v5a_fitq_10g",
            name = "Qwen4-35B-A3B Harmony V5-A FitQ-t4 HMX (Next-Gen)",
            filename = V5A_TRUNK_FILENAME,
            role = ModelRole.TRUNK,
            sizeBytes = 12_168_491_008L,
            sha256 = "",
            description = "Next-gen Harmony V5-A FITQ-t4 HMX + AlphaCentauri trunk (~11.3 GiB) for arm30a Hexagon v81 (SM8850/SM8845) & v79 (SM8750). Live SHA-256 populated automatically via manifest.json upon release; V4 remains 100% supported.",
            required = false,
            recommended = false,
            generation = ModelGeneration.V5A,
        ),
        ModelArtifact(
            id = "dflash2_v5a_unified",
            name = "DFlash2 Unified Base+Swift Drafter (V5-A HVX W4/Q8)",
            filename = V5A_DFLASH2_FILENAME,
            role = ModelRole.DFLASH2,
            sizeBytes = 275_714_048L,
            sha256 = "",
            description = "Unified Base+Swift co-distilled 5-layer DFlash2 drafter (~263 MiB) tuned for both Harmony V5-A Base and Swift overlay.",
            required = false,
            recommended = false,
            generation = ModelGeneration.V5A,
        ),
        ModelArtifact(
            id = "swift_overlay_v5a",
            name = "Swift-Qwen4 V5-A Reasoning Overlay (+0 B RAM)",
            filename = V5A_OVERLAY_FILENAME,
            role = ModelRole.OVERLAY,
            sizeBytes = 1_088_552_960L,
            sha256 = "",
            description = "+0 B RAM · Shorter <think> chains · Co-distilled with V5-A unified DFlash2. Streams in-place on load (paired with swift_attn_overlay_v5a.q4sc.json).",
            required = false,
            recommended = false,
            companionFilename = "swift_attn_overlay_v5a.q4sc.json",
            generation = ModelGeneration.V5A,
        ),
    )

    data class V4MigrationState(
        val showBanner: Boolean,
        val installedV4Filename: String = "",
        val v5aArtifact: ModelArtifact? = null,
        val v5aLiveDownloadable: Boolean = false,
        val message: String = "",
    )

    /**
     * Evaluates whether a user with an existing V4 trunk installed should see a graceful,
     * non-blocking V4 -> V5-A migration banner (keeps V4 100% functional alongside V5-A).
     */
    fun evaluateV4Migration(
        localFiles: List<LocalModelFile>,
        catalog: List<ModelArtifact>,
        dismissed: Boolean = false,
    ): V4MigrationState {
        if (dismissed) return V4MigrationState(showBanner = false)
        val installedTrunks = localFiles.filter { !it.isPartial && it.role == ModelRole.TRUNK }
        if (installedTrunks.isEmpty()) return V4MigrationState(showBanner = false)
        val hasV5a = installedTrunks.any { detectGeneration(it.file.name) == ModelGeneration.V5A }
        if (hasV5a) return V4MigrationState(showBanner = false)
        val v4Trunk = installedTrunks.firstOrNull { detectGeneration(it.file.name) == ModelGeneration.V4 }
            ?: return V4MigrationState(showBanner = false)
        val v5aArt = catalog.firstOrNull {
            it.role == ModelRole.TRUNK && detectGeneration(it.filename) == ModelGeneration.V5A
        } ?: return V4MigrationState(showBanner = false)
        val liveReady = v5aArt.sha256.length == 64
        val msg = if (liveReady) {
            "Harmony V5-A is live! Your V4 model, tokenizer, Engram & Vision weights remain 100% compatible — upgrade just the trunk in 1 tap or keep using V4."
        } else {
            "Your V4 trunk (${v4Trunk.file.name}) is fully supported in v0.4.0. Harmony V5-A will unlock automatically here as soon as manifest.json publishes."
        }
        return V4MigrationState(
            showBanner = true,
            installedV4Filename = v4Trunk.file.name,
            v5aArtifact = v5aArt,
            v5aLiveDownloadable = liveReady,
            message = msg,
        )
    }

    /**
     * Resolves the generation-matched Swift `.q4sc` overlay artifact for a given trunk filename
     * (V5-A trunk -> `swift_attn_overlay_v5a.q4sc`; V4 trunk -> `swift_attn_overlay_v4.q4sc`).
     */
    fun resolveOverlayForTrunk(trunkFilename: String, catalog: List<ModelArtifact>): ModelArtifact? {
        val gen = if (trunkFilename.isNotBlank()) detectGeneration(trunkFilename) else ModelGeneration.V4
        val overlays = catalog.filter { it.role == ModelRole.OVERLAY }
        return when (gen) {
            ModelGeneration.V5A -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V5A }
                ?: overlays.firstOrNull()
            else -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V4 }
                ?: overlays.firstOrNull()
        }
    }

    /**
     * Resolves the best DFlash2 drafter artifact for a given trunk generation (prefers unified
     * Base+Swift `dflash2_harmony_v5_ac_swift_w4q8.q4d` for V5-A, falling back cleanly).
     */
    fun resolveDrafterForTrunk(trunkFilename: String, catalog: List<ModelArtifact>): ModelArtifact? {
        val gen = if (trunkFilename.isNotBlank()) detectGeneration(trunkFilename) else ModelGeneration.V4
        val drafters = catalog.filter { it.role == ModelRole.DFLASH2 }
        return when (gen) {
            ModelGeneration.V5A -> drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V5A }
                ?: drafters.firstOrNull { it.recommended }
                ?: drafters.firstOrNull()
            else -> drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V4 && it.recommended }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V4 }
                ?: drafters.firstOrNull()
        }
    }

    /**
     * Canonical v0.7.2 default first-time bundle: ALWAYS includes Core Trunk + Tokenizer +
     * Vision (`qwen4_vision_q8.q4v`) + Fast Boost (`DFlash2`) + chosen 10 GB (`Q4_FAST`) or
     * 20 GB (`I8_MAX`) Engram — zero checkboxes or skipped defaults.
     */
    fun defaultBundleArtifacts(
        engramChoice: EngramChoice = EngramChoice.Q4_FAST,
        catalog: List<ModelArtifact> = defaultArtifacts,
    ): List<ModelArtifact> {
        val effectiveEngram = if (engramChoice == EngramChoice.I8_MAX) EngramChoice.I8_MAX else EngramChoice.Q4_FAST
        return resolveOnboardingBundle(
            catalog = catalog,
            engramChoice = effectiveEngram,
            includeDflash2 = true,
            includeVision = true,
        )
    }

    fun defaultBundleArtifacts(
        preferMaxQuality: Boolean,
        catalog: List<ModelArtifact> = defaultArtifacts,
    ): List<ModelArtifact> = defaultBundleArtifacts(
        engramChoice = if (preferMaxQuality) EngramChoice.I8_MAX else EngramChoice.Q4_FAST,
        catalog = catalog,
    )

    /**
     * Resolves the 1-tap onboarding bundle from the active catalog, preferring
     * the compact 10.57 GB Q4 Engram by default when available.
     */
    fun resolveOnboardingBundle(
        catalog: List<ModelArtifact>,
        engramChoice: EngramChoice = EngramChoice.Q4_FAST,
        includeDflash2: Boolean = true,
        includeVision: Boolean = true,
    ): List<ModelArtifact> {
        val out = mutableListOf<ModelArtifact>()
        val trunk = catalog.firstOrNull { it.role == ModelRole.TRUNK && it.recommended }
            ?: catalog.firstOrNull { it.role == ModelRole.TRUNK }
        val tok = catalog.firstOrNull { it.role == ModelRole.TOKENIZER }
        if (trunk != null) out += trunk
        if (tok != null) out += tok

        when (engramChoice) {
            EngramChoice.Q4_FAST -> {
                val q4 = catalog.firstOrNull {
                    it.role == ModelRole.ENGRAM &&
                        (it.filename.contains("q4", ignoreCase = true) && !it.filename.contains("i8", ignoreCase = true))
                } ?: catalog.firstOrNull { it.role == ModelRole.ENGRAM && it.recommended }
                    ?: catalog.firstOrNull { it.role == ModelRole.ENGRAM }
                if (q4 != null) out += q4
            }
            EngramChoice.I8_MAX -> {
                val i8 = catalog.firstOrNull {
                    it.role == ModelRole.ENGRAM && it.filename.contains("i8", ignoreCase = true)
                } ?: catalog.firstOrNull { it.role == ModelRole.ENGRAM }
                if (i8 != null) out += i8
            }
            EngramChoice.NONE -> Unit
        }

        if (includeDflash2) {
            val df = trunk?.let { resolveDrafterForTrunk(it.filename, catalog) }
                ?: catalog.firstOrNull { it.role == ModelRole.DFLASH2 && it.recommended }
                ?: catalog.firstOrNull { it.role == ModelRole.DFLASH2 }
            if (df != null) out += df
        }
        if (includeVision) {
            catalog.firstOrNull { it.role == ModelRole.VISION }?.let { out += it }
        }
        return out
    }

    /**
     * Parses `manifest.json` from MidhatN/Qwen4-35B-A3B-HexagonV81, enforcing that
     * every primary URL and optional mirror remains strictly on our official allowlist.
     */
    fun parseManifestJson(json: String): List<ModelArtifact> {
        val root = JSONObject(json)
        val arr: JSONArray = root.optJSONArray("files")
            ?: root.optJSONArray("artifacts")
            ?: return defaultArtifacts

        val parsed = mutableListOf<ModelArtifact>()
        val companionsByParent = mutableMapOf<String, Triple<String, Long, String>>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val rawPath = item.optString("filename", item.optString("path", "")).trim()
            if (rawPath.isBlank()) continue
            val safeRel = rawPath.trimStart('/')
            val url = "${HF_BASE_URL}$safeRel"
            if (!isAllowedDownloadUrl(url)) continue
            val filename = sanitizeFilename(safeRel)
            val size = item.optLong("size_bytes", item.optLong("size", 0L)).coerceAtLeast(0L)
            val sha = item.optString("sha256", "").trim().lowercase()
            if (filename.endsWith(".q4sc.json", ignoreCase = true)) {
                companionsByParent[filename.removeSuffix(".json").lowercase()] = Triple(filename, size, sha)
                continue
            }
            val role = ModelRole.fromWire(item.optString("role", ""), filename)
            val id = item.optString("id", filename.substringBeforeLast('.'))
            val name = item.optString("name", filename)
            val desc = item.optString("description", role.label)
            val required = item.optBoolean("required", role == ModelRole.TRUNK || role == ModelRole.TOKENIZER)
            val recommended = item.optBoolean("recommended", required)
            val explicitComp = item.optString("companion_filename", "").trim()
            val compName = when {
                explicitComp.isNotBlank() -> sanitizeFilename(explicitComp)
                role == ModelRole.OVERLAY -> "$filename.json"
                else -> ""
            }
            val compSize = item.optLong("companion_size_bytes", 0L).coerceAtLeast(0L)
            val compSha = item.optString("companion_sha256", "").trim().lowercase()
            val mirrors = mutableListOf<String>()
            val mArr = item.optJSONArray("mirrors")
            if (mArr != null) {
                for (mi in 0 until mArr.length()) {
                    val mUrl = mArr.optString(mi, "").trim()
                    if (isAllowedDownloadUrl(mUrl)) {
                        mirrors += mUrl
                    }
                }
            }
            parsed += ModelArtifact(
                id = id,
                name = name,
                filename = filename,
                role = role,
                sizeBytes = size,
                sha256 = sha,
                description = desc,
                required = required,
                recommended = recommended,
                mirrors = mirrors,
                companionFilename = compName,
                companionSizeBytes = compSize,
                companionSha256 = compSha,
            )
        }
        val merged = parsed.map { art ->
            if (art.role == ModelRole.OVERLAY) {
                val c = companionsByParent[art.filename.lowercase()]
                if (c != null) {
                    art.copy(
                        companionFilename = c.first,
                        companionSizeBytes = if (c.second > 0L) c.second else art.companionSizeBytes,
                        companionSha256 = c.third.ifBlank { art.companionSha256 },
                    )
                } else {
                    art
                }
            } else {
                art
            }
        }
        return if (merged.isNotEmpty()) merged else defaultArtifacts
    }
}
