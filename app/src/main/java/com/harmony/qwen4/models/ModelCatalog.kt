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
    AUDIO_PACK("audio_pack", "Voice Pack (.q4aud)"),
    REFLEX("reflex", "Tier-0 Reflex (.q4rf)"),
    OCR_PACK("ocr_pack", "Waraqa OCR Pack (.q4ocr)"),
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
                filename.endsWith(".q4img", ignoreCase = true) ||
                    filename.equals("mllm_tokenizer.json", ignoreCase = true) ||
                    filename.equals("flux2_qwen3_tokenizer.json", ignoreCase = true) -> IMAGE_PACK
                filename.endsWith(".q4aud", ignoreCase = true) -> AUDIO_PACK
                filename.endsWith(".q4rf", ignoreCase = true) -> REFLEX
                filename.endsWith(".q4ocr", ignoreCase = true) -> OCR_PACK
                else -> OTHER
            }
        }
    }
}

enum class ModelGeneration(val label: String) {
    V6B("Harmony V6-B"),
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
        label = "Recommended · 10 GB Memory (~39.4 GiB All-In-One)",
        subtitle = "10.57 GB Engram · 95.49% full-model match · Downloads ~2× faster & saves 10.6 GB",
        chipLabel = "10 GB (~39.4 GiB)",
    ),
    I8_MAX(
        label = "Max Quality · 20 GB Memory (~49.3 GiB All-In-One)",
        subtitle = "21.14 GB Engram · 96.02% match (+0.53% higher for +10.6 GB storage)",
        chipLabel = "20 GB (~49.3 GiB)",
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

    const val V6B_TRUNK_FILENAME = "Qwen4-35B-A3B-Harmony-V6B_fitq_10g_ac.q4rm"
    const val V6B_TRUNK_SIZE_BYTES = 12_168_450_048L
    const val V6B_TRUNK_SHA256 = "10fb2aa6673b8573dd75ef70cc8af09a4a14fe495023ebdaf2bb87b592ddc4a5"
    const val V6B_LM_HEAD_OVERLAY_FILENAME = "lm_head_2bit_fwht128_v6b.q4sc"
    const val V6B_LM_HEAD_OVERLAY_SIZE_BYTES = 127_636_480L
    const val V6B_LM_HEAD_OVERLAY_SHA256 = "84a40e6fc0cd45d52bab0be6addab50aa8275ffff79d81ac6070abd8a8c1a136"
    const val V6B_LM_HEAD_COMPANION_SIZE_BYTES = 1_133L
    const val V6B_LM_HEAD_COMPANION_SHA256 = "309cb27c02179a0f53fd7d5343c39a62ad11fa3e811e0f8773de3be2c2093c3c"
    const val V6B_SWIFT_OVERLAY_FILENAME = "swift_attn_overlay_v6b.q4sc"
    const val V6B_SWIFT_OVERLAY_SIZE_BYTES = 695_402_496L
    const val V6B_SWIFT_OVERLAY_SHA256 = "12588c664b27f27cb83e7c79c639dc001e1f4725557e69e0d4ebd5f906d7dd8f"
    const val V6B_SWIFT_COMPANION_SIZE_BYTES = 120_966L
    const val V6B_SWIFT_COMPANION_SHA256 = "a8a7043dd2f9d9c271168db21336d46388f0f2754f42ffc59bf0b09c03729620"
    const val V6B_DFLASH2_FILENAME = "dflash2_harmony_v6b_ac_swift_w4q8.q4d"
    const val V6B_DFLASH2_SIZE_BYTES = 275_714_048L
    const val V6B_DFLASH2_SHA256 = "27c91ced9f0ed4e65fb090326db56bbf95b9782b3cccbf1e9b57b864f8ee6f22"
    const val V6B_DFLASH2_FITQ_T4_FILENAME = "dflash2_v6b_ac_swift_fitq_t4_hmx20.q4d"
    const val V6B_DFLASH2_FITQ_T4_SIZE_BYTES = 270_651_392L
    const val V6B_DFLASH2_FITQ_T4_SHA256 = "727be93d81550aaf71cfe105a47d59406d9c56acc41b79c8ff3576a533fe3bd2"

    // EG-B5 DFly2 Zero-KV Long-Context Q4DY Drafters (32K-128K optional companion drafters, Apache-2.0)
    const val DFLY2_SHISUIKI_V2_HC3_FILENAME = "dfly2_shisuiki_v2_hc3_w4.q4d"
    const val DFLY2_SHISUIKI_V2_HC3_SIZE_BYTES = 243_388_416L
    const val DFLY2_SHISUIKI_V2_HC3_SHA256 =
        "9c66febede7efa425c576f40db797025a3fdbcb02688b2a3dee1e136e6e48ce6"
    const val DFLY2_AKTOR_QSA_5L_FILENAME = "dfly2_aktor_qsa_5l_w4.q4d"
    const val DFLY2_AKTOR_QSA_5L_SIZE_BYTES = 202_956_800L
    const val DFLY2_AKTOR_QSA_5L_SHA256 =
        "0c92587da7c5167340854fdc42f3023f038498e5d6652220df15ca8fe427577c"

    const val V5A_TRUNK_FILENAME = "Qwen4-35B-A3B-Harmony-V5A_fitq_10g_ac.q4rm"
    const val V5A_TRUNK_SIZE_BYTES = 12_168_454_144L
    const val V5A_TRUNK_SHA256 = "5aaeb1299e89eca57b4537d9789237ab33acf9e2293c5c57d77b31c021891b78"
    const val V5A_OVERLAY_FILENAME = "swift_attn_overlay_v5a.q4sc"
    const val V5A_OVERLAY_SIZE_BYTES = 784_688_768L
    const val V5A_OVERLAY_SHA256 = "2a6dcc46880e7e3a9d8e8900664ca45ae50eb737016bd365020abb133d854615"
    const val V5A_OVERLAY_COMPANION_SIZE_BYTES = 116_584L
    const val V5A_OVERLAY_COMPANION_SHA256 = "4ea760e4ef98f01778e5295e25188ff01385b69c1eee381b382a161a10a052de"
    const val V5A_DFLASH2_FILENAME = "dflash2_harmony_v5_ac_swift_w4q8.q4d"
    const val V5A_DFLASH2_SIZE_BYTES = 275_714_048L
    const val V5A_DFLASH2_SHA256 = "99adf805c12945775cf376a589a4c587dddbff50035f04d429432af01ec32566"

    const val V4_TRUNK_FILENAME = "Qwen4-35B-A3B-Harmony-V4_fitq_10g_ac.q4rm"
    const val V4_OVERLAY_FILENAME = "swift_attn_overlay_v4.q4sc"
    const val V4_DFLASH2_FILENAME = "dflash2_oceanz_hvx_w4q8.q4d"

    const val ENGRAM_Q4_FILENAME = "engram_page4k_q4.q4e2"
    const val ENGRAM_I8_FILENAME = "engram_page4k_i8.q4e2"
    const val VISION_FILENAME = "qwen4_vision_q8.q4v"
    const val TOKENIZER_FILENAME = "tokenizer.q4t"
    const val REFLEX_QWEN35_FILENAME = "qwen35_0.8b_reflex_v1.q4rf"
    const val REFLEX_QWEN35_SIZE_BYTES = 334_288_384L
    const val REFLEX_QWEN35_SHA256 = "a44079dea297dbb9531ba4e367000d0fc99f7104ea592d5ba5551cb3d0976a54"

    const val OCR_WARAQA_TURATH_H96_FILENAME = "waraqa_turath_h96_q8.q4ocr"
    const val OCR_WARAQA_TURATH_H96_SIZE_BYTES = 35_021_728L
    const val OCR_WARAQA_TURATH_H96_SHA256 = "6b8d8d601236dd9d661088a679f8458e712b909cf7f998d035165f10cd14b6a8"

    // Built-In Day-1 Full-Duplex Bilingual Voice & Ming Image Studio weights (#1707 All-In-One)
    const val AUDIO_COHERE_NANO_FILENAME = "cohere_transcribe_2_nano_q4q8.q4aud"
    const val AUDIO_AUDAR_TTS_Q8_FILENAME = "audar_tts_v1_flash_neucodec_q8.q4aud"
    const val IMG_MING_DIT_FILENAME = "ming_image_02_dit_fp8.q4img"
    const val IMG_MING_DIT_SIZE_BYTES = 6_175_780_864L
    const val IMG_MING_TE_FILENAME = "ming_bailing_te_w4g64.q4img"
    const val IMG_MING_TE_SIZE_BYTES = 10_791_755_776L
    const val IMG_WAN_VAE_FILENAME = "qwen_wan_vae_bf16.q4img"
    const val IMG_WAN_VAE_SIZE_BYTES = 254_296_064L
    const val IMG_MING_TOKENIZER_FILENAME = "mllm_tokenizer.json"
    const val IMG_MING_TOKENIZER_SIZE_BYTES = 12_210_709L

    /** Single flagship default image generation model (`Ming-Image-0.2-Design`, `FP8_E4M3`, `MIT`). */
    const val FLAGSHIP_IMAGE_MODEL_ID = "ming_image_02_design_fp8"

    fun flagshipImagePack(): ImageModelPack = ImageModelCatalog.defaultOfficialPack()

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
            f.contains("v6b") || f.contains("harmony_v6") || f.contains("harmony-v6") -> ModelGeneration.V6B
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
            id = "trunk_v6b_fitq_10g",
            name = "Qwen4-35B-A3B Harmony V6-B AC (10.22 GiB 100%-RAM · Recommended)",
            filename = V6B_TRUNK_FILENAME,
            role = ModelRole.TRUNK,
            sizeBytes = V6B_TRUNK_SIZE_BYTES,
            sha256 = V6B_TRUNK_SHA256,
            description = "Harmony V6-B AlphaCentauri + FITQ trunk (10.22 GiB active 100%-RAM footprint, EG-B3 Astra-Tree K=8 & EG-B4 Zero-Shot Prefetch ready) for Snapdragon SM8975/SM8950/SM8850/SM8845/SM8835 (v81+) & SM8750 (v79) flagships.",
            required = true,
            recommended = true,
            generation = ModelGeneration.V6B,
        ),
        ModelArtifact(
            id = "trunk_v4_fitq_10g",
            name = "Qwen4-35B-A3B V4 FitQ 4-Code AlphaCentauri (Legacy Fallback)",
            filename = "Qwen4-35B-A3B-Harmony-V4_fitq_10g_ac.q4rm",
            role = ModelRole.TRUNK,
            sizeBytes = 12_168_491_008L,
            sha256 = "e024662f3d299810435177f31d16e904f7ffae0ff3d262c4f6eaba5eb07df28e",
            description = "4-code FITQ {t2,t2p5,t3,t4} AlphaCentauri + lossless P12B BF16 trunk (11.33 GiB, 0.1228 Pooled KL) kept for backward compatibility on Snapdragon flagships.",
            required = false,
            recommended = false,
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
            description = "Compact 0-RAM UFS 4.1 O_DIRECT Engram (~39.4 GiB / 42.3 GB All-In-One Day-1 suite): 95.49% full-model match, downloads ~2× faster and saves 10.6 GB vs 20 GB.",
            required = false,
            recommended = true,
        ),
        ModelArtifact(
            id = "dflash2_v6b_unified",
            name = "DFlash2 V6-B Unified Base+Swift Drafter (W4Q8 · Recommended)",
            filename = V6B_DFLASH2_FILENAME,
            role = ModelRole.DFLASH2,
            sizeBytes = V6B_DFLASH2_SIZE_BYTES,
            sha256 = V6B_DFLASH2_SHA256,
            description = "On-policy verifier-matched 5-layer DFlash2 QAT drafter (~263 MiB, HVX W4Q8) paired with Harmony V6-B AC Base + Swift overlay (SM8850 live-verified AL 5.82 on Swift).",
            required = false,
            recommended = true,
            generation = ModelGeneration.V6B,
        ),
        ModelArtifact(
            id = "dflash2_v6b_fitq_t4_hmx20",
            name = "DFlash2 V6-B Fast Variant (FITQ-t4 HMX20 · Optional)",
            filename = V6B_DFLASH2_FITQ_T4_FILENAME,
            role = ModelRole.DFLASH2,
            sizeBytes = V6B_DFLASH2_FITQ_T4_SIZE_BYTES,
            sha256 = V6B_DFLASH2_FITQ_T4_SHA256,
            description = "Optional compact FITQ-t4 HMX20 5-layer DFlash2 QAT drafter (~258 MiB) tuned for Harmony V6-B AC Base + Swift overlay.",
            required = false,
            recommended = false,
            generation = ModelGeneration.V6B,
        ),
        ModelArtifact(
            id = "dfly2_shisuiki_v2_hc3_w4",
            name = "DFly2 Shisuiki v2 HC3 4L Zero-KV Long-Context Drafter (32K–128K · Apache-2.0 · Optional)",
            filename = DFLY2_SHISUIKI_V2_HC3_FILENAME,
            role = ModelRole.DFLASH2,
            sizeBytes = DFLY2_SHISUIKI_V2_HC3_SIZE_BYTES,
            sha256 = DFLY2_SHISUIKI_V2_HC3_SHA256,
            description = "Recommended optional EG-B5 Q4DY zero-KV long-context (>= 32K) drafter (Shisuiki v2 R2-Lean-445M HC3 4L, 232.11 MiB verified, Apache-2.0) alongside default DFlash2 V6-B.",
            required = false,
            recommended = false,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "dfly2_aktor_qsa_5l_w4",
            name = "DFly2 Aktor 5L QSA Zero-KV Long-Context Drafter (32K–128K · Apache-2.0 · Optional)",
            filename = DFLY2_AKTOR_QSA_5L_FILENAME,
            role = ModelRole.DFLASH2,
            sizeBytes = DFLY2_AKTOR_QSA_5L_SIZE_BYTES,
            sha256 = DFLY2_AKTOR_QSA_5L_SHA256,
            description = "Optional EG-B5 Q4DY zero-KV long-context (>= 32K) drafter (Aktor 5L QSA, 193.55 MiB verified, Apache-2.0) alongside default DFlash2 V6-B.",
            required = false,
            recommended = false,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "dflash2_drafter",
            name = "DFlash2 Speculative Drafter (V4 Legacy HVX W4/Q8)",
            filename = "dflash2_oceanz_hvx_w4q8.q4d",
            role = ModelRole.DFLASH2,
            sizeBytes = 275_714_048L,
            sha256 = "0f5f47fbfd097ce7e5e19a5328eeb8c0107ea69a06c269f24a6ab772a68a100e",
            description = "Legacy 5-layer parallel speculative drafter (~263 MiB) kept for Harmony V4 backward compatibility.",
            required = false,
            recommended = false,
            generation = ModelGeneration.V4,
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
            description = "Max-Quality 0-RAM UFS 4.1 O_DIRECT Engram (~49.3 GiB / 52.9 GB All-In-One suite): 96.02% full-model match (+0.53% higher for +10.6 GB storage).",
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
            id = "lm_head_2bit_fwht128_v6b",
            name = "Harmony V6-B 2-Bit FWHT-128 LM-Head Overlay (127.6 MB · Recommended)",
            filename = V6B_LM_HEAD_OVERLAY_FILENAME,
            role = ModelRole.OVERLAY,
            sizeBytes = V6B_LM_HEAD_OVERLAY_SIZE_BYTES,
            sha256 = V6B_LM_HEAD_OVERLAY_SHA256,
            description = "Ultra-compact 2-bit FWHT-128 LM-Head overlay (127.6 MB, +12.0% decode speedup, 10.22 GiB active 100%-RAM footprint) for Harmony V6-B AC, paired with lm_head_2bit_fwht128_v6b.q4sc.json.",
            required = false,
            recommended = true,
            companionFilename = "${V6B_LM_HEAD_OVERLAY_FILENAME}.json",
            companionSizeBytes = V6B_LM_HEAD_COMPANION_SIZE_BYTES,
            companionSha256 = V6B_LM_HEAD_COMPANION_SHA256,
            generation = ModelGeneration.V6B,
        ),
        ModelArtifact(
            id = "swift_overlay_v6b",
            name = "Swift-Qwen4 V6-B Reasoning Overlay (+0 B RAM)",
            filename = V6B_SWIFT_OVERLAY_FILENAME,
            role = ModelRole.OVERLAY,
            sizeBytes = V6B_SWIFT_OVERLAY_SIZE_BYTES,
            sha256 = V6B_SWIFT_OVERLAY_SHA256,
            description = "+0 B RAM · Shorter <think> chains · Tuned for Harmony V6-B AC (695.4 MB, paired with swift_attn_overlay_v6b.q4sc.json).",
            required = false,
            recommended = false,
            companionFilename = "${V6B_SWIFT_OVERLAY_FILENAME}.json",
            companionSizeBytes = V6B_SWIFT_COMPANION_SIZE_BYTES,
            companionSha256 = V6B_SWIFT_COMPANION_SHA256,
            generation = ModelGeneration.V6B,
        ),
        ModelArtifact(
            id = "trunk_v5a_fitq_10g",
            name = "Qwen4-35B-A3B Harmony V5-A FitQ-t4 HMX (Legacy Fallback)",
            filename = V5A_TRUNK_FILENAME,
            role = ModelRole.TRUNK,
            sizeBytes = V5A_TRUNK_SIZE_BYTES,
            sha256 = V5A_TRUNK_SHA256,
            description = "Previous-generation Harmony V5-A FITQ-t4 HMX + AlphaCentauri trunk (~11.3 GiB, verified manifest SHA-256) kept for backward compatibility; Harmony V6-B is recommended for v3.0.0.",
            required = false,
            recommended = false,
            generation = ModelGeneration.V5A,
        ),
        ModelArtifact(
            id = "dflash2_v5a_unified",
            name = "DFlash2 Unified Base+Swift Drafter (V5-A HVX W4/Q8)",
            filename = V5A_DFLASH2_FILENAME,
            role = ModelRole.DFLASH2,
            sizeBytes = V5A_DFLASH2_SIZE_BYTES,
            sha256 = V5A_DFLASH2_SHA256,
            description = "Unified Base+Swift co-distilled 5-layer DFlash2 drafter (~263 MiB, verified manifest SHA-256) tuned for Harmony V5-A Base and Swift overlay.",
            required = false,
            recommended = false,
            generation = ModelGeneration.V5A,
        ),
        ModelArtifact(
            id = "swift_overlay_v5a",
            name = "Swift-Qwen4 V5-A Reasoning Overlay (+0 B RAM)",
            filename = V5A_OVERLAY_FILENAME,
            role = ModelRole.OVERLAY,
            sizeBytes = V5A_OVERLAY_SIZE_BYTES,
            sha256 = V5A_OVERLAY_SHA256,
            description = "+0 B RAM · Shorter <think> chains · Co-distilled with V5-A unified DFlash2. Streams in-place on load (paired with swift_attn_overlay_v5a.q4sc.json).",
            required = false,
            recommended = false,
            companionFilename = "${V5A_OVERLAY_FILENAME}.json",
            companionSizeBytes = V5A_OVERLAY_COMPANION_SIZE_BYTES,
            companionSha256 = V5A_OVERLAY_COMPANION_SHA256,
            generation = ModelGeneration.V5A,
        ),
        ModelArtifact(
            id = "reflex_qwen35_0_8b",
            name = "Tier-0 Reflex 0.8B (Qwen3.5-0.8B · Built-In Day 1 · Apache-2.0)",
            filename = REFLEX_QWEN35_FILENAME,
            role = ModelRole.REFLEX,
            sizeBytes = REFLEX_QWEN35_SIZE_BYTES,
            sha256 = REFLEX_QWEN35_SHA256,
            description = "Built-in Tier-0 CPU Reflex companion (Qwen3.5-0.8B, 334.3 MB, Apache-2.0) running on bare-metal EG-A6 libharmony_reflex_engine.so for instant UI triage & acknowledgements during NPU lease handoffs.",
            required = false,
            recommended = true,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "audio_cohere_nano",
            name = "Full-Duplex Voice Ears: Cohere Transcribe 2.0 Nano (Built-In Day 1 · Apache-2.0)",
            filename = AUDIO_COHERE_NANO_FILENAME,
            role = ModelRole.AUDIO_PACK,
            sizeBytes = AudioModelCatalog.COHERE_NANO_VERIFIED_SIZE_BYTES,
            sha256 = AudioModelCatalog.COHERE_NANO_VERIFIED_SHA256,
            description = "Built-in 100% offline 14-language Arabic + English speech-to-text (280.6 MiB verified, Apache-2.0) powering Full-Duplex Voice and voice notes from Day 1.",
            required = false,
            recommended = true,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "audio_audar_tts_q8",
            name = "Full-Duplex Voice Mouth: Audar-TTS-V1-Flash + NeuCodec Q8 (Built-In Day 1)",
            filename = AUDIO_AUDAR_TTS_Q8_FILENAME,
            role = ModelRole.AUDIO_PACK,
            sizeBytes = AudioModelCatalog.AUDAR_Q8_VERIFIED_SIZE_BYTES,
            sha256 = AudioModelCatalog.AUDAR_Q8_VERIFIED_SHA256,
            description = "Built-in 100% offline flagship Arabic (MSA + Gulf/Saudi/Emirati/Egyptian/Levantine dialects), English & code-switching neural speech synthesis with 6 synthetic voices (752.4 MiB verified, AudarAI Open License v1.0 / Apache-2.0).",
            required = false,
            recommended = true,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "img_ming_02_dit_fp8",
            name = "Image Studio DiT: Ming-Image-0.2-Design FP8 (Built-In Day 1 · MIT)",
            filename = IMG_MING_DIT_FILENAME,
            role = ModelRole.IMAGE_PACK,
            sizeBytes = IMG_MING_DIT_SIZE_BYTES,
            sha256 = ImageModelCatalog.MING_DIT_SHA256,
            description = "Built-in unified text-to-image + editing 6.28B S3-DiT (FP8_E4M3, MIT) powering Harmony Image Studio from Day 1.",
            required = false,
            recommended = true,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "img_ming_bailing_te_w4g64",
            name = "Image Studio Text Encoder: BailingMoeV2 W4 (Built-In Day 1 · MIT)",
            filename = IMG_MING_TE_FILENAME,
            role = ModelRole.IMAGE_PACK,
            sizeBytes = IMG_MING_TE_SIZE_BYTES,
            sha256 = ImageModelCatalog.MING_TE_SHA256,
            description = "Built-in BailingMoeV2 text encoder + connector for Ming-Image-0.2-Design (MIT).",
            required = false,
            recommended = true,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "img_qwen_wan_vae_bf16",
            name = "Image Studio VAE: Qwen WanVAE BF16 (Built-In Day 1 · Apache-2.0)",
            filename = IMG_WAN_VAE_FILENAME,
            role = ModelRole.IMAGE_PACK,
            sizeBytes = IMG_WAN_VAE_SIZE_BYTES,
            sha256 = ImageModelCatalog.MING_VAE_SHA256,
            description = "Built-in lossless BF16 WanVAE for Ming-Image-0.2-Design (Apache-2.0).",
            required = false,
            recommended = true,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "img_ming_mllm_tokenizer",
            name = "Image Studio BPE Tokenizer (Built-In Day 1 · MIT)",
            filename = IMG_MING_TOKENIZER_FILENAME,
            role = ModelRole.IMAGE_PACK,
            sizeBytes = IMG_MING_TOKENIZER_SIZE_BYTES,
            sha256 = ImageModelCatalog.MING_TOK_SHA256,
            description = "Built-in ByteLevel BPE tokenizer paired with Ming-Image-0.2-Design (MIT).",
            required = false,
            recommended = true,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "ocr_waraqa_turath_h96",
            name = "Waraqa Turath H=96 Classical/Tashkeel Pro (Built-In Day 1 · Apache-2.0)",
            filename = OCR_WARAQA_TURATH_H96_FILENAME,
            role = ModelRole.OCR_PACK,
            sizeBytes = OCR_WARAQA_TURATH_H96_SIZE_BYTES,
            sha256 = OCR_WARAQA_TURATH_H96_SHA256,
            description = "Built-in Classical Arabic & full-tashkeel H=96 Pro OCR pack (35.0 MB, Apache-2.0) alongside the APK-bundled 13.5 MB Day-1 Waraqa v1 pack.",
            required = false,
            recommended = true,
            generation = ModelGeneration.SHARED,
        ),
        // Optional v3.0.0 Pro Multimodal Upgrades (pinned verified SHA-256s; Day-1 All-In-One core bundle unchanged!)
        ModelArtifact(
            id = "audio_cohere_2b_pro",
            name = "Voice Ears Pro: Cohere Transcribe 2.0 (2B · 16 GB RAM · Apache-2.0 · Optional)",
            filename = AudioModelCatalog.BYOM_COHERE_2B_FILENAME,
            role = ModelRole.AUDIO_PACK,
            sizeBytes = AudioModelCatalog.COHERE_2B_PRO_VERIFIED_SIZE_BYTES,
            sha256 = AudioModelCatalog.COHERE_2B_PRO_VERIFIED_SHA256,
            description = "Optional 16 GB RAM Pro bilingual ASR upgrade (1,220.5 MiB verified, live SM8850 certified 3.15x RT EN / 5.47x RT AR, Apache-2.0).",
            required = false,
            recommended = false,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "img_ming_02_layer_dit_fp8",
            name = "Image Studio Pro: Ming-Image-0.2-Design-Layer DiT (FP8 Multi-Layer RGBA · MIT · Optional)",
            filename = ImageModelCatalog.MING_LAYER_DIT_FILENAME,
            role = ModelRole.IMAGE_PACK,
            sizeBytes = ImageModelCatalog.MING_LAYER_DIT_SIZE_BYTES,
            sha256 = ImageModelCatalog.MING_LAYER_DIT_SHA256,
            description = "Optional multi-layer RGBA decomposition S3-DiT (5,889.7 MiB verified, FP8_E4M3, MIT) sharing Ming TE & WanVAE.",
            required = false,
            recommended = false,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "img_ming_bailing_vit_q8g64",
            name = "Ming-Image-0.2-Design Stage-1 ViT + Linear Proj (Q8_G64 · MIT · Optional)",
            filename = ImageModelCatalog.MING_VIT_STAGE1_FILENAME,
            role = ModelRole.IMAGE_PACK,
            sizeBytes = ImageModelCatalog.MING_VIT_STAGE1_SIZE_BYTES,
            sha256 = ImageModelCatalog.MING_VIT_STAGE1_SHA256,
            description = "Optional standalone Stage-1 ViT + linear_proj encoder (846.75 MiB verified, Q8_G64/BF16, MIT) for Ming-Image-0.2-Design visual editing.",
            required = false,
            recommended = false,
            generation = ModelGeneration.SHARED,
        ),
        ModelArtifact(
            id = "img_ming_bailing_te_w4g64_vision",
            name = "Ming-Image-0.2-Design Vision-Enabled TE + Stage-1 ViT (W4/Q8 · MIT · Optional)",
            filename = ImageModelCatalog.MING_TE_VISION_FILENAME,
            role = ModelRole.IMAGE_PACK,
            sizeBytes = ImageModelCatalog.MING_TE_VISION_SIZE_BYTES,
            sha256 = ImageModelCatalog.MING_TE_VISION_SHA256,
            description = "Optional drop-in full BailingMoeV2 text encoder with embedded Stage-1 ViT (10.86 GiB verified, MIT) for direct visual reference editing.",
            required = false,
            recommended = false,
            generation = ModelGeneration.SHARED,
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
     * Evaluates whether a user with a legacy V4 or V5-A trunk installed should see a graceful,
     * non-blocking migration banner to Harmony V6-B (`v3.0.0`), while keeping existing trunks 100% functional.
     */
    fun evaluateV4Migration(
        localFiles: List<LocalModelFile>,
        catalog: List<ModelArtifact>,
        dismissed: Boolean = false,
    ): V4MigrationState {
        if (dismissed) return V4MigrationState(showBanner = false)
        val installedTrunks = localFiles.filter { !it.isPartial && it.role == ModelRole.TRUNK }
        if (installedTrunks.isEmpty()) return V4MigrationState(showBanner = false)
        val hasV6b = installedTrunks.any { detectGeneration(it.file.name) == ModelGeneration.V6B }
        if (hasV6b) return V4MigrationState(showBanner = false)
        val legacyTrunk = installedTrunks.firstOrNull { detectGeneration(it.file.name) == ModelGeneration.V5A }
            ?: installedTrunks.firstOrNull { detectGeneration(it.file.name) == ModelGeneration.V4 }
            ?: return V4MigrationState(showBanner = false)
        val targetArt = catalog.firstOrNull {
            it.role == ModelRole.TRUNK && detectGeneration(it.filename) == ModelGeneration.V6B
        } ?: catalog.firstOrNull {
            it.role == ModelRole.TRUNK && detectGeneration(it.filename) == ModelGeneration.V5A
        } ?: return V4MigrationState(showBanner = false)
        val targetGen = detectGeneration(targetArt.filename)
        val legacyLabel = if (detectGeneration(legacyTrunk.file.name) == ModelGeneration.V5A) "V5-A" else "V4"
        val targetLabel = if (targetGen == ModelGeneration.V6B) "V6-B" else "V5-A"
        val liveReady = targetArt.sha256.length == 64
        val msg = if (liveReady) {
            "Harmony $targetLabel is live in v3.0.0! Your $legacyLabel tokenizer, Engram & Vision weights remain 100% compatible — upgrade to $targetLabel in 1 tap or keep using $legacyLabel."
        } else {
            "Your $legacyLabel trunk (${legacyTrunk.file.name}) is fully supported in v3.0.0. Harmony $targetLabel will unlock automatically here as soon as manifest.json publishes."
        }
        return V4MigrationState(
            showBanner = true,
            installedV4Filename = legacyTrunk.file.name,
            v5aArtifact = targetArt,
            v5aLiveDownloadable = liveReady,
            message = msg,
        )
    }

    /**
     * Resolves the generation-matched Swift `.q4sc` dense attention overlay artifact for a given
     * trunk filename (explicitly excluding `lm_head_2bit_fwht128_v6b.q4sc`, which is resolved
     * separately via [resolveLmHeadW2OverlayForTrunk] and wired through `Q4_LM_HEAD_W2_PATH`).
     */
    fun resolveOverlayForTrunk(trunkFilename: String, catalog: List<ModelArtifact>): ModelArtifact? {
        val gen = if (trunkFilename.isNotBlank()) detectGeneration(trunkFilename) else ModelGeneration.V6B
        val overlays = catalog.filter {
            it.role == ModelRole.OVERLAY && !it.filename.contains("lm_head", ignoreCase = true)
        }
        return when (gen) {
            ModelGeneration.V6B -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V6B }
                ?: overlays.firstOrNull()
            ModelGeneration.V5A -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V5A }
                ?: overlays.firstOrNull()
            else -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V4 }
                ?: overlays.firstOrNull()
        }
    }

    /**
     * Resolves the paired 2-bit FWHT-128 `W2_LMHEAD` overlay (`lm_head_2bit_fwht128_v6b.q4sc`) for
     * Harmony V6-B trunks (`GAP-A03`), returning `null` for non-V6-B legacy trunks.
     */
    fun resolveLmHeadW2OverlayForTrunk(trunkFilename: String, catalog: List<ModelArtifact>): ModelArtifact? {
        val gen = if (trunkFilename.isNotBlank()) detectGeneration(trunkFilename) else ModelGeneration.V6B
        if (gen != ModelGeneration.V6B) return null
        return catalog.firstOrNull {
            it.role == ModelRole.OVERLAY &&
                it.filename.contains("lm_head", ignoreCase = true) &&
                (detectGeneration(it.filename) == ModelGeneration.V6B || detectGeneration(it.filename) == ModelGeneration.SHARED)
        }
    }

    /**
     * Resolves the best DFlash2 drafter artifact for a given trunk generation (prefers V6-B
     * when published, falling back cleanly to recommended/V5-A drafter for V6-B and unified
     * Base+Swift `dflash2_harmony_v5_ac_swift_w4q8.q4d` for V5-A).
     */
    fun resolveDrafterForTrunk(trunkFilename: String, catalog: List<ModelArtifact>): ModelArtifact? {
        val gen = if (trunkFilename.isNotBlank()) detectGeneration(trunkFilename) else ModelGeneration.V6B
        val drafters = catalog.filter { it.role == ModelRole.DFLASH2 }
        return when (gen) {
            ModelGeneration.V6B -> drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V6B && it.recommended }
                ?: drafters.firstOrNull { it.filename.equals(V6B_DFLASH2_FILENAME, ignoreCase = true) }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V6B }
                ?: drafters.firstOrNull { it.recommended }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V5A }
                ?: drafters.firstOrNull()
            ModelGeneration.V5A -> drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V5A }
                ?: drafters.firstOrNull { it.recommended }
                ?: drafters.firstOrNull()
            else -> drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V4 && it.recommended }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V4 }
                ?: drafters.firstOrNull()
        }
    }

    /**
     * Resolves the recommended optional `EG-B5` zero-KV `Q4DY` long-context (`>= 32K`) drafter
     * (`dfly2_shisuiki_v2_hc3_w4.q4d` preferred, falling back to `dfly2_aktor_qsa_5l_w4.q4d`)
     * without changing [resolveDrafterForTrunk]'s default `dflash2_harmony_v6b_ac_swift_w4q8.q4d`.
     */
    fun resolveLongContextDfly2Drafter(catalog: List<ModelArtifact> = defaultArtifacts): ModelArtifact? {
        val q4dy = catalog.filter {
            it.role == ModelRole.DFLASH2 && it.filename.startsWith("dfly2_", ignoreCase = true)
        }
        return q4dy.firstOrNull { it.filename.equals(DFLY2_SHISUIKI_V2_HC3_FILENAME, ignoreCase = true) }
            ?: q4dy.firstOrNull { it.filename.equals(DFLY2_AKTOR_QSA_5L_FILENAME, ignoreCase = true) }
            ?: q4dy.firstOrNull()
    }

    /**
     * Ensures all built-in Day-1 All-In-One modality weights (`#1707`: Brain + W2 LM-Head +
     * DFlash2 + Engram + Vision + Reflex 0.8B + Full-Duplex Bilingual Voice + Ming Image Studio +
     * Waraqa Turath H=96 Pro OCR) remain present and marked `recommended = true` even when a
     * remote `manifest.json` snapshot predates the unified All-In-One catalog.
     */
    fun mergeBuiltInDayOneDefaults(catalog: List<ModelArtifact>): List<ModelArtifact> {
        val builtInRecommended = defaultArtifacts.filter { it.recommended }.associateBy { it.filename.lowercase() }
        val seen = HashSet<String>(catalog.size + builtInRecommended.size)
        val merged = ArrayList<ModelArtifact>(catalog.size + builtInRecommended.size)
        for (art in catalog) {
            val key = art.filename.lowercase()
            seen.add(key)
            val builtIn = builtInRecommended[key]
            if (builtIn != null) {
                merged += art.copy(
                    recommended = true,
                    sha256 = art.sha256.ifBlank { builtIn.sha256 },
                    sizeBytes = if (art.sizeBytes > 0L) art.sizeBytes else builtIn.sizeBytes,
                    companionFilename = art.companionFilename.ifBlank { builtIn.companionFilename },
                    companionSizeBytes = if (art.companionSizeBytes > 0L) art.companionSizeBytes else builtIn.companionSizeBytes,
                    companionSha256 = art.companionSha256.ifBlank { builtIn.companionSha256 },
                )
            } else {
                merged += art
            }
        }
        for (art in defaultArtifacts) {
            if (art.recommended && art.filename.lowercase() !in seen) {
                merged += art
            }
        }
        return merged
    }

    /**
     * Canonical v3.0.0 All-In-One Day-1 Built-In Suite (`#1707`): ALWAYS includes Core Trunk +
     * Tokenizer + W2 LM-Head Overlay + DFlash2 + chosen 10 GB (`Q4_FAST`) or 20 GB (`I8_MAX`)
     * Engram + Vision + Tier-0 Reflex 0.8B + Full-Duplex Bilingual Voice (Cohere Nano + Audar Q8) +
     * Ming Image Generation & Editing Studio + Waraqa Turath H=96 Pro OCR — ZERO optional-pack hunting!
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
     * Resolves the unified All-In-One onboarding bundle from [catalog], automatically including
     * every built-in Day-1 `recommended` modality weight present in [catalog] (Brain, W2 LM-Head,
     * DFlash2, Engram, Vision, Reflex 0.8B, Full-Duplex Voice, Image Studio, Arabic OCR Pro) while
     * keeping legacy (`V5-A`/`V4`/`SILMA`/`FireRed`) and optional Swift/FITQ-t4 overrides excluded.
     */
    fun resolveOnboardingBundle(
        catalog: List<ModelArtifact>,
        engramChoice: EngramChoice = EngramChoice.Q4_FAST,
        includeDflash2: Boolean = true,
        includeVision: Boolean = true,
    ): List<ModelArtifact> {
        val out = mutableListOf<ModelArtifact>()
        val seen = HashSet<String>()
        fun addUnique(art: ModelArtifact?) {
            if (art != null && seen.add(art.filename.lowercase())) {
                out += art
            }
        }

        val trunk = catalog.firstOrNull { it.role == ModelRole.TRUNK && it.recommended }
            ?: catalog.firstOrNull { it.role == ModelRole.TRUNK }
        val tok = catalog.firstOrNull { it.role == ModelRole.TOKENIZER }
        addUnique(trunk)
        addUnique(tok)

        // Paired V6-B W2_LMHEAD overlay (+12.0% decode speedup, 10.22 GiB active RAM)
        if (trunk != null) {
            val lmHead = resolveLmHeadW2OverlayForTrunk(trunk.filename, catalog)
            if (lmHead != null && lmHead.recommended) {
                addUnique(lmHead)
            }
        }

        when (engramChoice) {
            EngramChoice.Q4_FAST -> {
                val q4 = catalog.firstOrNull {
                    it.role == ModelRole.ENGRAM &&
                        (it.filename.contains("q4", ignoreCase = true) && !it.filename.contains("i8", ignoreCase = true))
                } ?: catalog.firstOrNull { it.role == ModelRole.ENGRAM && it.recommended }
                    ?: catalog.firstOrNull { it.role == ModelRole.ENGRAM }
                addUnique(q4)
            }
            EngramChoice.I8_MAX -> {
                val i8 = catalog.firstOrNull {
                    it.role == ModelRole.ENGRAM && it.filename.contains("i8", ignoreCase = true)
                } ?: catalog.firstOrNull { it.role == ModelRole.ENGRAM }
                addUnique(i8)
            }
            EngramChoice.NONE -> Unit
        }

        if (includeDflash2) {
            val df = trunk?.let { resolveDrafterForTrunk(it.filename, catalog) }
                ?: catalog.firstOrNull { it.role == ModelRole.DFLASH2 && it.recommended }
                ?: catalog.firstOrNull { it.role == ModelRole.DFLASH2 }
            addUnique(df)
        }
        if (includeVision) {
            addUnique(catalog.firstOrNull { it.role == ModelRole.VISION })
        }

        // Built-In Day-1 All-In-One Modalities (Reflex 0.8B, Full-Duplex Voice, Image Studio, Arabic OCR Pro)
        for (art in catalog) {
            if (!art.recommended) continue
            when (art.role) {
                ModelRole.REFLEX,
                ModelRole.AUDIO_PACK,
                ModelRole.IMAGE_PACK,
                ModelRole.OCR_PACK,
                -> addUnique(art)
                else -> Unit
            }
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
