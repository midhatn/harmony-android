// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import androidx.compose.runtime.Immutable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class ModelRole(val wire: String, val label: String) {
    TRUNK("trunk", "Model Trunk (.q4rm)"),
    ENGRAM("engram", "Engram Table (.q4e2)"),
    VISION("vision", "Vision 27L ViT (.q4v)"),
    DFLASH2("dflash2", "DFlash2 Drafter (.q4d)"),
    TOKENIZER("tokenizer", "Tokenizer (.q4t)"),
    PROFILE("profile", "Vocab / Routing Profile (.q4vp/.q4p)"),
    OVERLAY("overlay", "Reasoning Overlay (.q4sc)"),
    IMAGE_PACK("image_pack", "Image Pack (.q4img)"),
    AUDIO_PACK("audio_pack", "Voice Pack (.q4aud/.q4st)"),
    REFLEX("reflex", "Tier-0 Reflex (.q4rf)"),
    OCR_PACK("ocr_pack", "Arabic OCR Pack (.q4vo/.q4ocr)"),
    QURAN_DB("quran_db", "Canonical Quran DB (.q4qr)"),
    WARMSEED("warmseed", "Engram Warm-Seed (.bin)"),
    OTHER("other", "Model Artifact");

    companion object {
        fun fromWire(value: String, filename: String): ModelRole {
            val w = value.trim().lowercase()
            entries.firstOrNull { it.wire.equals(w, ignoreCase = true) }?.let { return it }
            when (w) {
                "llm_trunk" -> return TRUNK
                "engram_table" -> return ENGRAM
                "vision_vit" -> return VISION
                "speculative_drafter", "drafter" -> return DFLASH2
                "arabic_ocr", "ocr", "vlocr" -> return OCR_PACK
                "quran", "hqur" -> return QURAN_DB
                "ple_warmseed", "engram_warmseed" -> return WARMSEED
                "frspec_vocab", "expert_perm", "vocab_perm", "expert_profile", "routing_profile", "ace_gsp", "q4ac" -> return PROFILE
                "smart_turn", "voice", "tilawa", "tilawa_stream", "tilawa_verifier", "tilawa_ref" -> return AUDIO_PACK
                "image" -> return IMAGE_PACK
            }
            val lower = filename.trim().lowercase()
            return when {
                lower.endsWith(".q4rm") -> TRUNK
                lower.endsWith(".q4e2") || lower.endsWith(".q4e") -> ENGRAM
                lower.endsWith(".q4v") -> VISION
                lower.endsWith(".q4d") -> DFLASH2
                lower.endsWith(".q4t") -> TOKENIZER
                lower.endsWith(".q4vp") ||
                    lower.endsWith(".q4p") ||
                    lower.endsWith(".q4ep") ||
                    (lower.endsWith(".bin") && (lower.contains("q4ac") || lower.contains("gsp"))) -> PROFILE
                lower.endsWith(".q4sc") || lower.endsWith(".q4sc.json") -> OVERLAY
                lower.endsWith(".q4img") ||
                    lower.endsWith(".q4img.json") ||
                    lower == "mllm_tokenizer.json" ||
                    lower == "flux2_qwen3_tokenizer.json" -> IMAGE_PACK
                lower.endsWith(".q4aud") ||
                    lower.endsWith(".q4aud.json") ||
                    lower.endsWith(".q4aud.manifest.json") ||
                    lower.endsWith(".q4st") ||
                    lower.endsWith(".tflite") ||
                    lower == "tilawa_ref_v6_45.json" -> AUDIO_PACK
                lower.endsWith(".q4rf") -> REFLEX
                lower.endsWith(".q4vo") || lower.endsWith(".q4vlocr") || lower.endsWith(".q4ocr") -> OCR_PACK
                lower.endsWith(".q4qr") || lower.endsWith(".q4qr.manifest.json") -> QURAN_DB
                lower.endsWith(".q4ws") || (lower.contains("warmseed") && lower.endsWith(".bin")) -> WARMSEED
                else -> OTHER
            }
        }
    }
}

enum class ModelGeneration(val label: String) {
    V50("Harmony v5.0"),
    V8("Harmony V8"),
    V7("Harmony V7"),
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
        label = "Default · 10 GB Memory (~${ModelCatalog.formatApproxGib(ModelCatalog.V8_CORE_TOTAL_BYTES)} Day-1 Setup)",
        subtitle = "${ModelCatalog.formatApproxDecimalGb(ModelCatalog.ENGRAM_Q4_SIZE_BYTES)} Q4 Engram · 99.81% intelligence retention · Fast, compact single default",
        chipLabel = "10 GB (~${ModelCatalog.formatApproxGib(ModelCatalog.V8_CORE_TOTAL_BYTES)})",
    ),
    I8_MAX(
        label = "Legacy · 20 GB Memory (Deprecated)",
        subtitle = "21.14 GB INT8 Engram · Legacy local file compatibility only",
        chipLabel = "20 GB (Legacy)",
    ),
    NONE(
        label = "Skip Engram (Smallest Download)",
        subtitle = "Trunk + Tokenizer only (~${ModelCatalog.formatApproxGib(ModelCatalog.V8_TRUNK_SIZE_BYTES + ModelCatalog.TOKENIZER_SIZE_BYTES)} total)",
        chipLabel = "No Engram",
    ),
}

@Immutable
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
    val remoteRelativePath: String = "",
    val hfRepoId: String = ModelCatalog.HF_REPO_ID,
) {
    val downloadUrl: String
        get() {
            val cleanRel = remoteRelativePath.trim().trimStart('/')
            val baseUrl = ModelCatalog.hfBaseUrlForRepoOrNull(hfRepoId) ?: ModelCatalog.HF_BASE_URL
            return "$baseUrl${cleanRel.ifBlank { filename }}"
        }

    val candidateUrls: List<String>
        get() = (listOf(downloadUrl) + mirrors.filter { ModelCatalog.isAllowedDownloadUrl(it) }).distinct()

    val companionArtifact: ModelArtifact?
        get() = companionFilename.takeIf { it.isNotBlank() }?.let { cf ->
            val parentRel = remoteRelativePath.trim().trimStart('/').let { rel ->
                if ('/' in rel) rel.substringBeforeLast('/') else ""
            }
            val compRel = if (parentRel.isNotBlank()) "$parentRel/$cf" else ""
            ModelArtifact(
                id = "${id}_manifest",
                name = "$name (Manifest)",
                filename = cf,
                role = role,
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
                remoteRelativePath = compRel,
                hfRepoId = hfRepoId,
            )
        }
}

/**
 * Dual-repo source of truth for Harmony v5.0 model downloads:
 * - Primary `v5.0` hub: `https://huggingface.co/MidhatN/Harmony-v5/resolve/main/`
 * - Immutable read-only `v4` legacy hub (zero-lockout `v4.1` trunk fallback):
 *   `https://huggingface.co/MidhatN/Harmony-v4/resolve/main/`
 * (plus strictly allowlisted `hf-mirror.com` and official GitHub Release HTTPS mirrors verifying
 * the exact same 64-hex SHA-256).
 */
object ModelCatalog {
    const val HF_V5_REPO_ID = "MidhatN/Harmony-v5"
    const val HF_V5_BASE_URL = "https://huggingface.co/MidhatN/Harmony-v5/resolve/main/"
    const val HF_V5_MIRROR_BASE_URL = "https://hf-mirror.com/MidhatN/Harmony-v5/resolve/main/"
    const val V5_MANIFEST_URL = "${HF_V5_BASE_URL}manifest.json"
    const val V5_SHA256SUMS_URL = "${HF_V5_BASE_URL}manifests/SHA256SUMS.json"

    const val HF_V4_LEGACY_REPO_ID = "MidhatN/Harmony-v4"
    const val HF_V4_LEGACY_BASE_URL = "https://huggingface.co/MidhatN/Harmony-v4/resolve/main/"
    const val HF_V4_LEGACY_MIRROR_BASE_URL = "https://hf-mirror.com/MidhatN/Harmony-v4/resolve/main/"

    // Built-in verified v4.1 Core fallback pins resolve strictly against immutable MidhatN/Harmony-v4
    // until Harmony v5.0 Core weights are published on MidhatN/Harmony-v5 (zero dead 404 URLs).
    const val HF_REPO_ID = HF_V4_LEGACY_REPO_ID
    const val HF_BASE_URL = HF_V4_LEGACY_BASE_URL
    const val HF_MIRROR_BASE_URL = HF_V4_LEGACY_MIRROR_BASE_URL
    const val MANIFEST_URL = "${HF_BASE_URL}manifest.json"
    const val SHA256SUMS_URL = "${HF_BASE_URL}manifests/SHA256SUMS.json"
    const val GITHUB_REPO_URL = "https://github.com/midhatn/harmony-hexagon-v81"
    const val ANDROID_REPO_URL = "https://github.com/midhatn/harmony-android"

    val ALLOWED_HF_REPOS: Set<String> = setOf(
        HF_V5_REPO_ID,
        HF_V4_LEGACY_REPO_ID,
    )

    fun isAllowedHfRepo(repoId: String): Boolean = repoId.trim() in ALLOWED_HF_REPOS

    fun hfBaseUrlForRepoOrNull(repoId: String): String? = when (repoId.trim()) {
        HF_V5_REPO_ID -> HF_V5_BASE_URL
        HF_V4_LEGACY_REPO_ID -> HF_V4_LEGACY_BASE_URL
        else -> null
    }

    fun hfBaseUrlForRepo(repoId: String): String =
        hfBaseUrlForRepoOrNull(repoId)
            ?: throw IllegalArgumentException("Untrusted HuggingFace repo rejected: '$repoId'")

    fun hfMirrorBaseUrlForRepoOrNull(repoId: String): String? = when (repoId.trim()) {
        HF_V5_REPO_ID -> HF_V5_MIRROR_BASE_URL
        HF_V4_LEGACY_REPO_ID -> HF_V4_LEGACY_MIRROR_BASE_URL
        else -> null
    }

    // =========================================================================
    // Harmony v4.1.0 Official MidhatN/Harmony-v4 Core Artifacts (Option 1)
    // Verified bit-exact against MidhatN/Harmony-v4 (HEAD 7756796c)
    // =========================================================================
    const val ENGRAM_Q4_FILENAME = "engram_page4k_q4.q4e2"
    const val ENGRAM_Q4_RELPATH = "core/engram_page4k_q4.q4e2"
    const val ENGRAM_Q4_SIZE_BYTES = 10_570_530_816L
    const val ENGRAM_Q4_SHA256 = "7926b93a8ccf9d64a3ef31b3ee267b645a1dd3e8d3d8a71597b378cc5dd9fd38"

    const val VISION_FILENAME = "qwen4_vision_q8.q4v"
    const val VISION_RELPATH = "core/qwen4_vision_q8.q4v"
    const val VISION_SIZE_BYTES = 480_382_976L
    const val VISION_SHA256 = "018412fec7a094156af7507db57ea5a3e34d231e9a69d4a64482078f20445e4a"

    const val TOKENIZER_FILENAME = "tokenizer.q4t"
    const val TOKENIZER_RELPATH = "core/tokenizer.q4t"
    const val TOKENIZER_SIZE_BYTES = 6_074_368L
    const val TOKENIZER_SHA256 = "759339ff07fa61016bd108b19fdc45b8e95975a2d625316ec6a0655c33e92a1e"

    const val V8_PLE_WARMSEED_FILENAME = "ple_warmseed_226k.bin"
    const val V8_PLE_WARMSEED_RELPATH = "core/ple_warmseed_226k.bin"
    const val V8_PLE_WARMSEED_SIZE_BYTES = 906_816L
    const val V8_PLE_WARMSEED_SHA256 = "17d64ae01cf2a011221f764f6c562e4f35f79ea0b823991db9201d50e3bbb331"

    const val V8_QURAN_DB_FILENAME = "hqur_v1.q4qr"
    const val V8_QURAN_DB_RELPATH = "core/hqur_v1.q4qr"
    const val V8_QURAN_DB_SIZE_BYTES = 321_532L
    const val V8_QURAN_DB_SHA256 = "035ffbbcb29868a53572f36710c57ae895e885fbbb21f9076b31ed3300260dfd"

    const val OCR_WARAQA_TURATH_H96_FILENAME = "waraqa_turath_h96_q8.q4ocr"
    const val OCR_WARAQA_TURATH_H96_RELPATH = "core/waraqa_turath_h96_q8.q4ocr"
    const val OCR_WARAQA_TURATH_H96_SIZE_BYTES = 35_021_728L
    const val OCR_WARAQA_TURATH_H96_SHA256 = "6b8d8d601236dd9d661088a679f8458e712b909cf7f998d035165f10cd14b6a8"

    // Locked Harmony v4.1.0 core/ artifacts verified on MidhatN/Harmony-v4 (HEAD 7756796c):
    const val V8_TRUNK_FILENAME = "Qwen4-35B-A3B-Harmony-V41-2.02bpw-srow180.q4rm"
    const val V8_TRUNK_RELPATH = "core/Qwen4-35B-A3B-Harmony-V41-2.02bpw-srow180.q4rm"
    const val V8_TRUNK_SIZE_BYTES = 9_683_927_040L
    const val V8_TRUNK_SHA256 = "b47cce1a99540b466700001396a8f04a9cad02eecd5c49ecd2a8454003d5c764"

    const val V8_EXPERT_PERM_FILENAME = "expert_perm_bpw20_srow180.q4ep"
    const val V8_EXPERT_PERM_RELPATH = "core/expert_perm_bpw20_srow180.q4ep"
    const val V8_EXPERT_PERM_SIZE_BYTES = 81_984L
    const val V8_EXPERT_PERM_SHA256 = "2a350380f9e95e88ea07d206316853c023bafc4865a903d71b0a5db6452ee070"

    const val V8_EXPERT_FREQ_FILENAME = "expert_freq_bpw20_srow180.q4p"
    const val V8_EXPERT_FREQ_RELPATH = "core/expert_freq_bpw20_srow180.q4p"
    const val V8_EXPERT_FREQ_SIZE_BYTES = 123_136L
    const val V8_EXPERT_FREQ_SHA256 = "1e0b767e8731c27affa8c49a40ec62cc52c50b23831f16d7bb61d1e34daca306"

    const val V8_DFLASH2_FILENAME = "oceanz_dflash2_v41_gu64.q4d"
    const val V8_DFLASH2_RELPATH = "core/oceanz_dflash2_v41_gu64.q4d"
    const val V8_DFLASH2_SIZE_BYTES = 275_714_048L
    const val V8_DFLASH2_SHA256 = "a783a778cdd03400963f01e26417c84f2876486be606f7f33406d4d1820e0a30"

    const val V8_LM_HEAD_OVERLAY_FILENAME = "lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc"
    const val V8_LM_HEAD_OVERLAY_RELPATH = "core/lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc"
    const val V8_LM_HEAD_OVERLAY_SIZE_BYTES = 127_636_480L
    const val V8_LM_HEAD_OVERLAY_SHA256 = "967cd3ec124868f0e72122d2e697959b95558d981146866b893b91edb5d520b8"
    const val V8_LM_HEAD_COMPANION_FILENAME = "lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc.json"
    const val V8_LM_HEAD_COMPANION_SIZE_BYTES = 1_152L
    const val V8_LM_HEAD_COMPANION_SHA256 = "1cb810fff4a424095407478e54912a0c5cbd9ed0401ac955e8c1d3df1fcbd848"

    const val V8_ACE_GSP_FILENAME = "q4ac_v7_gsp.bin"
    const val V8_ACE_GSP_RELPATH = "core/q4ac_v7_gsp.bin"
    const val V8_ACE_GSP_SIZE_BYTES = 20_736L
    const val V8_ACE_GSP_SHA256 = "4de25983f9978b960b3ef49cf3f93680f4a65d8bc9eaa45ebed11eff2ef37672"

    const val V8_FRSPEC_VOCAB_FILENAME = "frspec_vocab_perm_65536.q4vp"
    const val V8_FRSPEC_VOCAB_RELPATH = "core/frspec_vocab_perm_65536.q4vp"
    const val V8_FRSPEC_VOCAB_SIZE_BYTES = 1_986_624L
    const val V8_FRSPEC_VOCAB_SHA256 = "a2369e7830c09116c8481cee3cb9bcc7e81cb34dfddb4d71569a2beaeaf8e338"

    // Harmony v5.0 (FITQ 2.0.7 + Dual-Regime Heal) Core trunk & trunk-matched sidecars (MidhatN/Harmony-v5)
    const val V50_TRUNK_FILENAME = "Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm"
    const val V50_TRUNK_RELPATH = "core/Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm"
    const val V50_TRUNK_SIZE_BYTES = 9_687_793_664L
    const val V50_TRUNK_SHA256 = "532415b56da61f0ddf7d67f842eead210c21692726ea796b1ac2b8a379e9c1be"

    const val V50_EXPERT_PERM_FILENAME = "expert_perm_v50.q4ep"
    const val V50_EXPERT_PERM_RELPATH = "core/expert_perm_v50.q4ep"
    const val V50_EXPERT_PERM_SIZE_BYTES = 81_984L
    const val V50_EXPERT_PERM_SHA256 = "c9abddfa31fa6682d2670e51f43c75841516ca203159c70817cb366699514238"

    const val V50_EXPERT_FREQ_FILENAME = "expert_freq_v50.q4p"
    const val V50_EXPERT_FREQ_RELPATH = "core/expert_freq_v50.q4p"
    const val V50_EXPERT_FREQ_SIZE_BYTES = 123_136L
    const val V50_EXPERT_FREQ_SHA256 = "9fd9b0c35e5e13e91fb6229249e52d46428aca3ecf8a849f805b4de40d8e760e"

    const val V50_DFLASH2_FILENAME = "dflash2_harmony_v50_ar_w4q8.q4d"
    const val V50_DFLASH2_RELPATH = "core/dflash2_harmony_v50_ar_w4q8.q4d"
    const val V50_DFLASH2_SIZE_BYTES = 275_714_048L
    const val V50_DFLASH2_SHA256 = "3f678913a7f31d29aa7469317a0c476d1f11ff93cc839b17fd9b9d598eece6a7"

    const val V50_LM_HEAD_OVERLAY_FILENAME = "lm_head_2bit_fwht128_v50.q4sc"
    const val V50_LM_HEAD_OVERLAY_RELPATH = "core/lm_head_2bit_fwht128_v50.q4sc"
    const val V50_LM_HEAD_OVERLAY_SIZE_BYTES = 127_636_480L
    const val V50_LM_HEAD_OVERLAY_SHA256 = "0ca136f529cb7afb7a897c8eb6f9efd2d52e4be22a912132a329d7ce4d61dd2e"
    const val V50_LM_HEAD_COMPANION_FILENAME = "lm_head_2bit_fwht128_v50.q4sc.json"
    const val V50_LM_HEAD_COMPANION_SIZE_BYTES = 1_152L
    const val V50_LM_HEAD_COMPANION_SHA256 = "83387b612c6dbefb9b3510251d05ffdbc7abb321018131fc7ef4fb1fce69b99a"

    const val V50_ACE_GSP_FILENAME = "q4ac_v50_gsp.bin"
    const val V50_ACE_GSP_RELPATH = "core/q4ac_v50_gsp.bin"
    const val V50_ACE_GSP_SIZE_BYTES = 20_736L
    const val V50_ACE_GSP_SHA256 = "8d675b59084c27fddf6f25b16592985a1601cab4bb129f9239f4ac81cf33ac79"

    const val V50_FRSPEC_VOCAB_FILENAME = "frspec_vocab_perm_65536_v50.q4vp"
    const val V50_FRSPEC_VOCAB_RELPATH = "core/frspec_vocab_perm_65536_v50.q4vp"
    const val V50_FRSPEC_VOCAB_SIZE_BYTES = 1_986_624L
    const val V50_FRSPEC_VOCAB_SHA256 = "a2369e7830c09116c8481cee3cb9bcc7e81cb34dfddb4d71569a2beaeaf8e338"

    // Preserved Harmony v4.0.0 / V7 local compatibility constants so existing users keep local models
    const val V7_TRUNK_FILENAME = "Qwen4-35B-A3B-Harmony-V7-FITQ2.q4rm"
    const val V7_TRUNK_RELPATH = "core/Qwen4-35B-A3B-Harmony-V7-FITQ2.q4rm"
    const val V7_TRUNK_SIZE_BYTES = 12_034_375_680L
    const val V7_TRUNK_SHA256 = "e351a264c5ef62a5200eac6c219f6b3b0a6af8b7f9c2356b833967b6c210bf49"

    const val V7_DFLASH2_FILENAME = "dflash2_harmony_v7_bilingual.q4d"
    const val V7_DFLASH2_RELPATH = "core/dflash2_harmony_v7_bilingual.q4d"
    const val V7_DFLASH2_SIZE_BYTES = 275_714_048L
    const val V7_DFLASH2_SHA256 = "434cad627a1bc3cea7744b45b09c3ce25ab0f8c630d734ce8747c54f5ae79e7b"

    // Legacy v3/v2 filename constants retained strictly for local file migration / BYOM compatibility
    // (NEVER exposed as official v4.0.0 download options!)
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
    const val LEGACY_DFLASH2_HVX_FILENAME = "dflash2_hvx_w4q8.q4d"

    const val V8_CORE_TOTAL_BYTES: Long =
        V8_TRUNK_SIZE_BYTES +
            V8_EXPERT_PERM_SIZE_BYTES +
            V8_EXPERT_FREQ_SIZE_BYTES +
            TOKENIZER_SIZE_BYTES +
            ENGRAM_Q4_SIZE_BYTES +
            V8_DFLASH2_SIZE_BYTES +
            V8_LM_HEAD_OVERLAY_SIZE_BYTES +
            V8_LM_HEAD_COMPANION_SIZE_BYTES +
            V8_ACE_GSP_SIZE_BYTES +
            VISION_SIZE_BYTES +
            OCR_WARAQA_TURATH_H96_SIZE_BYTES +
            V8_PLE_WARMSEED_SIZE_BYTES +
            V8_QURAN_DB_SIZE_BYTES +
            V8_FRSPEC_VOCAB_SIZE_BYTES

    const val V50_CORE_TOTAL_BYTES: Long =
        V50_TRUNK_SIZE_BYTES +
            V50_EXPERT_PERM_SIZE_BYTES +
            V50_EXPERT_FREQ_SIZE_BYTES +
            TOKENIZER_SIZE_BYTES +
            ENGRAM_Q4_SIZE_BYTES +
            V50_DFLASH2_SIZE_BYTES +
            V50_LM_HEAD_OVERLAY_SIZE_BYTES +
            V50_LM_HEAD_COMPANION_SIZE_BYTES +
            V50_ACE_GSP_SIZE_BYTES +
            VISION_SIZE_BYTES +
            OCR_WARAQA_TURATH_H96_SIZE_BYTES +
            V8_PLE_WARMSEED_SIZE_BYTES +
            V8_QURAN_DB_SIZE_BYTES +
            V50_FRSPEC_VOCAB_SIZE_BYTES

    fun formatApproxGib(bytes: Long): String {
        val gib = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f GiB", gib)
    }

    fun formatApproxDecimalGb(bytes: Long): String {
        val gb = bytes.coerceAtLeast(0L) / 1_000_000_000.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    data class DefaultLocalArtifactPaths(
        val modelPath: String,
        val tokenizerPath: String,
        val engramPath: String,
        val dflash2Path: String,
        val visionPath: String,
    )

    data class TrunkSidecarPaths(
        val expertPermPath: String = "",
        val expertProfilePath: String = "",
    )

    private fun hasExpectedMagic4(file: File, expectedMagic: Int, minBytes: Long): Boolean {
        if (!file.isFile || !file.canRead() || file.length() < minBytes) return false
        return runCatching {
            file.inputStream().use { fis ->
                val hdr = ByteArray(4)
                var off = 0
                while (off < 4) {
                    val n = fis.read(hdr, off, 4 - off)
                    if (n <= 0) return@use false
                    off += n
                }
                val magic = java.nio.ByteBuffer.wrap(hdr).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                magic == expectedMagic
            }
        }.getOrDefault(false)
    }

    /**
     * Resolves validated sibling `.q4ep` (Q4EP expert permutation) and `.q4p` (Q4PR expert routing
     * frequency profile) sidecars alongside [modelFile], strictly generation-isolated so Harmony
     * v5.0 trunks never cross-load legacy v4.1/V7 routing tables:
     * - v5.0 `.q4ep`: `<stem>.q4ep` -> `expert_perm_v50.q4ep` (min 64 B, magic `Q4EP`)
     * - v5.0 `.q4p`:  `<stem>.q4p` -> `expert_freq_v50.q4p` (min 256 B, magic `Q4PR`)
     * - legacy `.q4ep`: `<stem>.q4ep` -> `expert_perm_v7.q4ep` -> `expert_perm.q4ep`
     * - legacy `.q4p`:  `<stem>.q4p` -> `expert_freq_v7_40x256.q4p` -> `expert_freq_40x256.q4p` -> `expert_freq.q4p`
     */
    fun resolveTrunkSidecarPaths(modelFile: File): TrunkSidecarPaths {
        val dir = modelFile.parentFile ?: return TrunkSidecarPaths()
        if (!dir.isDirectory) return TrunkSidecarPaths()
        val stem = modelFile.name.removeSuffix(".q4rm").removeSuffix(".Q4RM")
        val isV50 = isV50GenerationFilename(modelFile.name)
        val permCandidates = buildList {
            if (stem.isNotBlank() && stem != modelFile.name) add("$stem.q4ep")
            if (isV50) {
                add(V50_EXPERT_PERM_FILENAME)
            } else {
                if (isV41GenerationFilename(modelFile.name)) add(V8_EXPERT_PERM_FILENAME)
                add("expert_perm_v7.q4ep")
                add("expert_perm.q4ep")
            }
        }
        val profileCandidates = buildList {
            if (stem.isNotBlank() && stem != modelFile.name) add("$stem.q4p")
            if (isV50) {
                add(V50_EXPERT_FREQ_FILENAME)
            } else {
                if (isV41GenerationFilename(modelFile.name)) add(V8_EXPERT_FREQ_FILENAME)
                add("expert_freq_v7_40x256.q4p")
                add("expert_freq_40x256.q4p")
                add("expert_freq.q4p")
            }
        }
        val permPath = permCandidates
            .firstNotNullOfOrNull { name ->
                File(dir, name).takeIf { hasExpectedMagic4(it, HarmonyBinaryValidator.MAGIC_Q4EP, 64L) }?.absolutePath
            }
            ?: ""
        val profilePath = profileCandidates
            .firstNotNullOfOrNull { name ->
                File(dir, name).takeIf { hasExpectedMagic4(it, HarmonyBinaryValidator.MAGIC_Q4PR, 256L) }?.absolutePath
            }
            ?: ""
        return TrunkSidecarPaths(
            expertPermPath = permPath,
            expertProfilePath = profilePath,
        )
    }

    /**
     * Single source of truth for resolving default local engine artifact paths in [baseDir],
     * preferring live Harmony v4.1 / V8 Core filenames with clean compatibility fallback to legacy generations.
     */
    fun resolveDefaultLocalPaths(baseDir: File): DefaultLocalArtifactPaths {
        val discoveredV50Trunk = baseDir.listFiles()
            .orEmpty()
            .filter {
                it.isFile &&
                    it.length() > 0L &&
                    it.name.endsWith(".q4rm", ignoreCase = true) &&
                    isV50GenerationFilename(it.name)
            }
            .sortedByDescending { it.name.lowercase(Locale.ROOT) }
            .firstOrNull()
            ?.absolutePath

        val discoveredV41Trunk = baseDir.listFiles()
            .orEmpty()
            .filter {
                it.isFile &&
                    it.length() > 0L &&
                    it.name.endsWith(".q4rm", ignoreCase = true) &&
                    isV41GenerationFilename(it.name)
            }
            .sortedByDescending { it.name.lowercase(Locale.ROOT) }
            .firstOrNull()
            ?.absolutePath

        val trunkCandidates = listOf(
            V50_TRUNK_FILENAME,
            V8_TRUNK_FILENAME,
            V7_TRUNK_FILENAME,
            V6B_TRUNK_FILENAME,
            V5A_TRUNK_FILENAME,
            V4_TRUNK_FILENAME,
        )
        val modelPath = File(baseDir, V50_TRUNK_FILENAME).takeIf { it.isFile && it.length() > 0L }?.absolutePath
            ?: discoveredV50Trunk
            ?: File(baseDir, V8_TRUNK_FILENAME).takeIf { it.isFile && it.length() > 0L }?.absolutePath
            ?: discoveredV41Trunk
            ?: trunkCandidates
                .firstNotNullOfOrNull { name -> File(baseDir, name).takeIf { it.isFile }?.absolutePath }
            ?: File(baseDir, V8_TRUNK_FILENAME).absolutePath

        val tokenizerPath = File(baseDir, TOKENIZER_FILENAME).absolutePath

        val engramPath = listOf(ENGRAM_Q4_FILENAME, ENGRAM_I8_FILENAME)
            .firstNotNullOfOrNull { name -> File(baseDir, name).takeIf { it.isFile }?.absolutePath }
            ?: File(baseDir, ENGRAM_Q4_FILENAME).absolutePath

        val dflashCandidates = listOf(
            V50_DFLASH2_FILENAME,
            V8_DFLASH2_FILENAME,
            V7_DFLASH2_FILENAME,
            V6B_DFLASH2_FILENAME,
            V6B_DFLASH2_FITQ_T4_FILENAME,
            V5A_DFLASH2_FILENAME,
            V4_DFLASH2_FILENAME,
            LEGACY_DFLASH2_HVX_FILENAME,
        )
        val dflash2Path = dflashCandidates
            .firstNotNullOfOrNull { name -> File(baseDir, name).takeIf { it.isFile }?.absolutePath }
            ?: File(baseDir, V8_DFLASH2_FILENAME).absolutePath

        val visionPath = File(baseDir, VISION_FILENAME).absolutePath

        return DefaultLocalArtifactPaths(
            modelPath = modelPath,
            tokenizerPath = tokenizerPath,
            engramPath = engramPath,
            dflash2Path = dflash2Path,
            visionPath = visionPath,
        )
    }

    const val ENGRAM_I8_FILENAME = "engram_page4k_i8.q4e2"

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

    /** Single flagship default image generation model in v4.0.0 (`FLUX.2-klein-4B`, `Apache-2.0`). */
    const val FLAGSHIP_IMAGE_MODEL_ID = "flux2_klein_4b_qmax"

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

    fun isV50GenerationFilename(filename: String): Boolean {
        val f = filename.lowercase(Locale.ROOT)
        if (f.contains("v5a") || f.contains("v5_ac") || f.contains("v5-ac")) return false
        return f.contains("_v50") || f.contains("-v50") || f.startsWith("v50_") || f.startsWith("v50-") ||
            f.contains(".v50") || f.contains("v50.") || f.contains("v5.0") ||
            f.contains("harmony_v50") || f.contains("harmony-v50") ||
            f.contains("harmony_v5.") || f.contains("harmony-v5.") ||
            f.contains("harmony_v5-") || f.contains("harmony-v5-") ||
            f.contains("harmony_v5_") || f.contains("harmony-v5_")
    }

    fun isV41GenerationFilename(filename: String): Boolean {
        val f = filename.lowercase(Locale.ROOT)
        return f.contains("_v41") || f.contains("-v41") || f.startsWith("v41_") || f.startsWith("v41-") ||
            f.contains(".v41") || f.contains("v41.") || f.contains("harmony_v41") || f.contains("harmony-v41") ||
            f.contains("v4.1")
    }

    fun detectGeneration(filename: String): ModelGeneration {
        val f = filename.lowercase(Locale.ROOT)
        return when {
            isV50GenerationFilename(f) -> ModelGeneration.V50
            isV41GenerationFilename(f) -> ModelGeneration.V8
            f.contains("_v8") || f.contains("-v8") || f.startsWith("v8_") || f.startsWith("v8-") ||
                f.contains(".v8") || f.contains("v8.") || f.contains("harmony_v8") || f.contains("harmony-v8") ->
                ModelGeneration.V8
            f.contains("_v7") || f.contains("-v7") || f.startsWith("v7_") || f.startsWith("v7-") ||
                f.contains(".v7") || f.contains("v7.") || f.contains("harmony_v7") || f.contains("harmony-v7") ->
                ModelGeneration.V7
            f.contains("v6b") || f.contains("harmony_v6") || f.contains("harmony-v6") -> ModelGeneration.V6B
            f.contains("v5a") || f.contains("harmony_v5") || f.contains("harmony-v5") -> ModelGeneration.V5A
            f.contains("_v4") || f.contains("-v4") || f.startsWith("v4_") || f.contains("oceanz") -> ModelGeneration.V4
            else -> ModelGeneration.SHARED
        }
    }

    private val ALLOWED_HTTPS_PREFIXES: List<String> = listOf(
        HF_V5_BASE_URL,
        HF_V5_MIRROR_BASE_URL,
        HF_V4_LEGACY_BASE_URL,
        HF_V4_LEGACY_MIRROR_BASE_URL,
        "https://github.com/midhatn/harmony-hexagon-v81/releases/download/",
        "https://github.com/midhatn/harmony-android/releases/download/",
    )

    /**
     * Derives the official `hf-mirror.com` failover URL for any allowlisted official Harmony
     * Hugging Face download URL (`MidhatN/Harmony-v5` or immutable legacy `MidhatN/Harmony-v4`;
     * returns `null` for non-HF or disallowed URLs). All bytes downloaded from any mirror remain
     * strictly verified against Harmony's pinned 64-hex SHA-256.
     */
    fun deriveHfMirrorUrl(url: String): String? {
        val trimmed = url.trim()
        val candidate = when {
            trimmed.startsWith(HF_V5_BASE_URL) -> "$HF_V5_MIRROR_BASE_URL${trimmed.removePrefix(HF_V5_BASE_URL)}"
            trimmed.startsWith(HF_V4_LEGACY_BASE_URL) -> "$HF_V4_LEGACY_MIRROR_BASE_URL${trimmed.removePrefix(HF_V4_LEGACY_BASE_URL)}"
            else -> return null
        }
        return candidate.takeIf { isAllowedDownloadUrl(it) }
    }

    fun isAllowedDownloadUrl(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        if (url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return false
        if (url.contains('\\') || url.contains('?') || url.contains('#')) return false
        val matchedPrefix = ALLOWED_HTTPS_PREFIXES.firstOrNull { url.startsWith(it) } ?: return false
        val rel = url.removePrefix(matchedPrefix)
        val relLower = rel.lowercase(Locale.ROOT)
        if (rel.isBlank() ||
            rel.contains("..") ||
            rel.contains("://") ||
            rel.startsWith("/") ||
            relLower.contains("%00") ||
            relLower.contains("%2e") ||
            relLower.contains("%2f") ||
            relLower.contains("%5c") ||
            relLower.contains("%252e") ||
            relLower.contains("%252f") ||
            relLower.contains("%255c")
        ) {
            return false
        }
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "https" ||
            parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty() ||
            parsed.encodedQuery != null ||
            parsed.encodedFragment != null
        ) {
            return false
        }
        val canonical = parsed.toString()
        if (!canonical.startsWith(matchedPrefix)) return false
        val canonicalRel = canonical.removePrefix(matchedPrefix)
        if (canonicalRel.isBlank() || canonicalRel.startsWith("/") || canonicalRel.contains("..")) {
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
     * Built-in Harmony v4.0.0 catalog pointing strictly to `MidhatN/Harmony-v4` (`core/`,
     * `voice/`, `image/`), automatically refreshed when `manifest.json` is fetched over HTTPS.
     * ZERO legacy `MidhatN/Qwen4-35B-A3B-HexagonV81` / V6-B / Ming / Audar download entries.
     */
    val defaultArtifacts: List<ModelArtifact> = buildList {
        // --- Option 1: Harmony v4.1 Core (Mandatory, 1-click all-in-one) ---
        if (V8_TRUNK_SHA256.length == 64 && V8_TRUNK_SIZE_BYTES > 0L) {
            add(
                ModelArtifact(
                    id = "trunk_v41_bpw20_srow180",
                    name = "Qwen4-35B-A3B Harmony v4.1 Core Trunk (FITQ 2.0 · 2.02 bpw s_row-180)",
                    filename = V8_TRUNK_FILENAME,
                    role = ModelRole.TRUNK,
                    sizeBytes = V8_TRUNK_SIZE_BYTES,
                    sha256 = V8_TRUNK_SHA256,
                    description = "Harmony v4.1.0 locked 2.02 bpw s_row-180 FITQ 2.0 2 MiB-clustered MoE trunk (9.02 GiB) for Snapdragon SM8975/SM8950/SM8850/SM8845/SM8835 (v81+) & SM8750 (v79) flagships.",
                    required = true,
                    recommended = true,
                    generation = ModelGeneration.V8,
                    remoteRelativePath = V8_TRUNK_RELPATH,
                ),
            )
        }
        add(
            ModelArtifact(
                id = "expert_perm_v41_bpw20_srow180",
                name = "Harmony v4.1 Expert Permutation Sidecar (Q4EP v1)",
                filename = V8_EXPERT_PERM_FILENAME,
                role = ModelRole.PROFILE,
                sizeBytes = V8_EXPERT_PERM_SIZE_BYTES,
                sha256 = V8_EXPERT_PERM_SHA256,
                description = "Q4EP v1 2 MiB-clustered expert permutation sidecar paired to the v4.1.0 Core trunk.",
                required = true,
                recommended = true,
                generation = ModelGeneration.V8,
                remoteRelativePath = V8_EXPERT_PERM_RELPATH,
            ),
        )
        add(
            ModelArtifact(
                id = "expert_freq_v41_bpw20_srow180",
                name = "Harmony v4.1 Expert Routing Warm-Fill Profile (Q4PR v1)",
                filename = V8_EXPERT_FREQ_FILENAME,
                role = ModelRole.PROFILE,
                sizeBytes = V8_EXPERT_FREQ_SIZE_BYTES,
                sha256 = V8_EXPERT_FREQ_SHA256,
                description = "Q4PR v1 40x256 perm_sha256-stamped expert routing profile for cold-start T1+T2 warm-fill.",
                required = true,
                recommended = true,
                generation = ModelGeneration.V8,
                remoteRelativePath = V8_EXPERT_FREQ_RELPATH,
            ),
        )
        add(
            ModelArtifact(
                id = "tokenizer",
                name = "Qwen4 Binary Tokenizer",
                filename = TOKENIZER_FILENAME,
                role = ModelRole.TOKENIZER,
                sizeBytes = TOKENIZER_SIZE_BYTES,
                sha256 = TOKENIZER_SHA256,
                description = "Zero-dependency 248,320-token BPE binary tokenizer with chat & tool templates.",
                required = true,
                recommended = true,
                generation = ModelGeneration.V8,
                remoteRelativePath = TOKENIZER_RELPATH,
            ),
        )
        add(
            ModelArtifact(
                id = "engram_q4",
                name = "Engram Q4 Lloyd-4 Memory Table (10.57 GB)",
                filename = ENGRAM_Q4_FILENAME,
                role = ModelRole.ENGRAM,
                sizeBytes = ENGRAM_Q4_SIZE_BYTES,
                sha256 = ENGRAM_Q4_SHA256,
                description = "Compact 0-RAM UFS 4.1 O_DIRECT Engram page-4K table (99.81% intelligence retention).",
                required = true,
                recommended = true,
                generation = ModelGeneration.V8,
                remoteRelativePath = ENGRAM_Q4_RELPATH,
            ),
        )
        if (V8_DFLASH2_SHA256.length == 64 && V8_DFLASH2_SIZE_BYTES > 0L) {
            add(
                ModelArtifact(
                    id = "dflash2_v41_oceanz_gu64",
                    name = "DFlash2 v4.1 OceanZ GU64 Drafter (W4Q8)",
                    filename = V8_DFLASH2_FILENAME,
                    role = ModelRole.DFLASH2,
                    sizeBytes = V8_DFLASH2_SIZE_BYTES,
                    sha256 = V8_DFLASH2_SHA256,
                    description = "5-layer OceanZ/Qwen4-35B-A3B-DFlash2 speculative drafter repacked with zero-overhead GU64 fused Gate+Up layout.",
                    required = true,
                    recommended = true,
                    generation = ModelGeneration.V8,
                    remoteRelativePath = V8_DFLASH2_RELPATH,
                ),
            )
        }
        add(
            ModelArtifact(
                id = "lm_head_w2_v41_canonical",
                name = "2-Bit FWHT-128 Canonical LM-Head Shortlist Sidecar",
                filename = V8_LM_HEAD_OVERLAY_FILENAME,
                role = ModelRole.OVERLAY,
                sizeBytes = V8_LM_HEAD_OVERLAY_SIZE_BYTES,
                sha256 = V8_LM_HEAD_OVERLAY_SHA256,
                description = "Canonical Qwen4-35B-A3B 2-bit FWHT-128 Lloyd-Max nibble-LUT LM-head shortlist sidecar.",
                required = true,
                recommended = true,
                companionFilename = V8_LM_HEAD_COMPANION_FILENAME,
                companionSizeBytes = V8_LM_HEAD_COMPANION_SIZE_BYTES,
                companionSha256 = V8_LM_HEAD_COMPANION_SHA256,
                generation = ModelGeneration.V8,
                remoteRelativePath = V8_LM_HEAD_OVERLAY_RELPATH,
            ),
        )
        add(
            ModelArtifact(
                id = "q4ac_v7_gsp_table",
                name = "ACE Cold-Miss Skip GSP Prior Table (Q4AC v1)",
                filename = V8_ACE_GSP_FILENAME,
                role = ModelRole.PROFILE,
                sizeBytes = V8_ACE_GSP_SIZE_BYTES,
                sha256 = V8_ACE_GSP_SHA256,
                description = "CRC32-verified 40x256 FP16 Q4AC v1 Global Structural Prior table for opt-in 8 GB ACE cold-miss skip.",
                required = true,
                recommended = true,
                generation = ModelGeneration.V8,
                remoteRelativePath = V8_ACE_GSP_RELPATH,
            ),
        )
        add(
            ModelArtifact(
                id = "vision_27l",
                name = "Qwen4 27L Vision Encoder (Q8)",
                filename = VISION_FILENAME,
                role = ModelRole.VISION,
                sizeBytes = VISION_SIZE_BYTES,
                sha256 = VISION_SHA256,
                description = "On-device Hexagon NPU Vision Transformer for image & 4-frame video understanding.",
                required = true,
                recommended = true,
                generation = ModelGeneration.V8,
                remoteRelativePath = VISION_RELPATH,
            ),
        )
        add(
            ModelArtifact(
                id = "waraqa_turath_h96_q8",
                name = "Waraqa Turath H=96 Pure-C11 Arabic OCR (33.4 MiB · Apache-2.0)",
                filename = OCR_WARAQA_TURATH_H96_FILENAME,
                role = ModelRole.OCR_PACK,
                sizeBytes = OCR_WARAQA_TURATH_H96_SIZE_BYTES,
                sha256 = OCR_WARAQA_TURATH_H96_SHA256,
                description = "Pure-C11 classical & modern printed Arabic OCR (33.4 MiB Q8, 0.60% Base CER, Apache-2.0) with deskew, page_clean, and Uthmani->Imla'i normalizer paired with Qwen4 27L Vision.",
                required = true,
                recommended = true,
                generation = ModelGeneration.V8,
                remoteRelativePath = OCR_WARAQA_TURATH_H96_RELPATH,
            ),
        )
        add(
            ModelArtifact(
                id = "ple_warmseed_226k",
                name = "Engram PLE Hot-Pin Warm-Seed (226K rows · Q4WS)",
                filename = V8_PLE_WARMSEED_FILENAME,
                role = ModelRole.WARMSEED,
                sizeBytes = V8_PLE_WARMSEED_SIZE_BYTES,
                sha256 = V8_PLE_WARMSEED_SHA256,
                description = "Pre-populated Q4WS v1 Engram PLE LRU warm-seed (906.8 KB, Apache-2.0) eliminating cold-start UFS stalls.",
                required = true,
                recommended = true,
                generation = ModelGeneration.V8,
                remoteRelativePath = V8_PLE_WARMSEED_RELPATH,
            ),
        )
        add(
            ModelArtifact(
                id = "hqur_v1_canonical_quran",
                name = "Canonical Hafs Uthmani Quran Verifier DB (HQUR v1 · CC BY 3.0)",
                filename = V8_QURAN_DB_FILENAME,
                role = ModelRole.QURAN_DB,
                sizeBytes = V8_QURAN_DB_SIZE_BYTES,
                sha256 = V8_QURAN_DB_SHA256,
                description = "Verbatim Tanzil Hafs 'an 'Asim Uthmani canonical Quran verification database (114 Surahs, 6,236 Ayahs, 321.5 KB, CC BY 3.0).",
                required = true,
                recommended = true,
                generation = ModelGeneration.V8,
                remoteRelativePath = V8_QURAN_DB_RELPATH,
            ),
        )
        if (V8_FRSPEC_VOCAB_SHA256.length == 64 && V8_FRSPEC_VOCAB_SIZE_BYTES > 0L) {
            add(
                ModelArtifact(
                    id = "frspec_vocab_perm_65536",
                    name = "FR-Spec Stratified Vocab Permutation (65,536 · 424/424 Uthmani)",
                    filename = V8_FRSPEC_VOCAB_FILENAME,
                    role = ModelRole.PROFILE,
                    sizeBytes = V8_FRSPEC_VOCAB_SIZE_BYTES,
                    sha256 = V8_FRSPEC_VOCAB_SHA256,
                    description = "Q4VP stratified draft vocabulary permutation with 424/424 Arabic & Uthmani hot-coverage guarantee.",
                    required = true,
                    recommended = true,
                    generation = ModelGeneration.V8,
                    remoteRelativePath = V8_FRSPEC_VOCAB_RELPATH,
                ),
            )
        }
        // --- Option 2: Voice Pack (Optional, 1-click) ---
        addAll(AudioModelCatalog.VOICE_PACK_ARTIFACTS)
        // --- Option 3: Image Generation Pack (Optional, >= 8 GB RAM, 1-click) ---
        addAll(ImageModelCatalog.builtInVerifiedArtifactsForPack(ImageModelCatalog.FLUX2_KLEIN_4B_PACK))
    }

    @Immutable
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
        val hasModernTrunk = installedTrunks.any {
            val g = detectGeneration(it.file.name)
            g == ModelGeneration.V50 || g == ModelGeneration.V8 || g == ModelGeneration.V7 || g == ModelGeneration.V6B
        }
        if (hasModernTrunk) return V4MigrationState(showBanner = false)
        val legacyTrunk = installedTrunks.firstOrNull { detectGeneration(it.file.name) == ModelGeneration.V5A }
            ?: installedTrunks.firstOrNull { detectGeneration(it.file.name) == ModelGeneration.V4 }
            ?: return V4MigrationState(showBanner = false)
        val targetArt = catalog.firstOrNull {
            it.role == ModelRole.TRUNK && detectGeneration(it.filename) == ModelGeneration.V50
        } ?: catalog.firstOrNull {
            it.role == ModelRole.TRUNK && detectGeneration(it.filename) == ModelGeneration.V8
        } ?: catalog.firstOrNull {
            it.role == ModelRole.TRUNK && detectGeneration(it.filename) == ModelGeneration.V7
        } ?: catalog.firstOrNull {
            it.role == ModelRole.TRUNK && detectGeneration(it.filename) == ModelGeneration.V6B
        } ?: catalog.firstOrNull {
            it.role == ModelRole.TRUNK && detectGeneration(it.filename) == ModelGeneration.V5A
        } ?: return V4MigrationState(showBanner = false)
        val targetGen = detectGeneration(targetArt.filename)
        val legacyLabel = if (detectGeneration(legacyTrunk.file.name) == ModelGeneration.V5A) "V5-A" else "V4"
        val targetLabel = when (targetGen) {
            ModelGeneration.V50 -> "v5.0"
            ModelGeneration.V8 -> "V8"
            ModelGeneration.V7 -> "V7"
            ModelGeneration.V6B -> "V6-B"
            else -> "V5-A"
        }
        val liveReady = targetArt.sha256.length == 64
        val msg = if (liveReady) {
            "Harmony $targetLabel is live in v4.0.0! Your $legacyLabel tokenizer, Engram & Vision weights remain 100% compatible — upgrade to $targetLabel in 1 tap or keep using $legacyLabel."
        } else {
            "Your $legacyLabel trunk (${legacyTrunk.file.name}) is fully supported in v4.0.0. Harmony $targetLabel will unlock automatically here as soon as manifest.json publishes."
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
        val gen = if (trunkFilename.isNotBlank()) detectGeneration(trunkFilename) else ModelGeneration.V8
        val overlays = catalog.filter {
            it.role == ModelRole.OVERLAY && !it.filename.contains("lm_head", ignoreCase = true)
        }
        return when (gen) {
            ModelGeneration.V50 -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V50 }
                ?: overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.SHARED }
            ModelGeneration.V8 -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V8 }
                ?: overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V7 }
                ?: overlays.firstOrNull()
            ModelGeneration.V7 -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V7 }
                ?: overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V6B }
                ?: overlays.firstOrNull()
            ModelGeneration.V6B -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V6B }
                ?: overlays.firstOrNull()
            ModelGeneration.V5A -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V5A }
                ?: overlays.firstOrNull()
            else -> overlays.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V4 }
                ?: overlays.firstOrNull()
        }
    }

    /**
     * Resolves the paired 2-bit FWHT-128 `W2_LMHEAD` overlay for Harmony V8 / V7 / V6-B trunks,
     * returning `null` for non-matching legacy trunks so mismatched generation overlays never load.
     */
    fun resolveLmHeadW2OverlayForTrunk(trunkFilename: String, catalog: List<ModelArtifact>): ModelArtifact? {
        val gen = if (trunkFilename.isNotBlank()) detectGeneration(trunkFilename) else ModelGeneration.V8
        return when (gen) {
            ModelGeneration.V50 -> catalog.firstOrNull {
                it.role == ModelRole.OVERLAY &&
                    it.filename.contains("lm_head", ignoreCase = true) &&
                    (detectGeneration(it.filename) == ModelGeneration.V50 || detectGeneration(it.filename) == ModelGeneration.SHARED)
            }
            ModelGeneration.V8 -> catalog.firstOrNull {
                it.role == ModelRole.OVERLAY &&
                    it.filename.contains("lm_head", ignoreCase = true) &&
                    (detectGeneration(it.filename) == ModelGeneration.V8 || detectGeneration(it.filename) == ModelGeneration.SHARED)
            }
            ModelGeneration.V7 -> catalog.firstOrNull {
                it.role == ModelRole.OVERLAY &&
                    it.filename.contains("lm_head", ignoreCase = true) &&
                    (detectGeneration(it.filename) == ModelGeneration.V7 || detectGeneration(it.filename) == ModelGeneration.SHARED)
            }
            ModelGeneration.V6B -> catalog.firstOrNull {
                it.role == ModelRole.OVERLAY &&
                    it.filename.contains("lm_head", ignoreCase = true) &&
                    (detectGeneration(it.filename) == ModelGeneration.V6B || detectGeneration(it.filename) == ModelGeneration.SHARED)
            }
            else -> null
        }
    }

    /**
     * Resolves the best DFlash2 drafter artifact for a given trunk generation.
     */
    fun resolveDrafterForTrunk(trunkFilename: String, catalog: List<ModelArtifact>): ModelArtifact? {
        val gen = if (trunkFilename.isNotBlank()) detectGeneration(trunkFilename) else ModelGeneration.V8
        val drafters = catalog.filter { it.role == ModelRole.DFLASH2 }
        return when (gen) {
            ModelGeneration.V50 -> drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V50 && it.recommended }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V50 }
                ?: drafters.firstOrNull { it.recommended }
                ?: drafters.firstOrNull()
            ModelGeneration.V8 -> drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V8 && it.recommended }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V8 }
                ?: drafters.firstOrNull { it.recommended }
                ?: drafters.firstOrNull()
            ModelGeneration.V7 -> drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V7 && it.recommended }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V8 && it.recommended }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V7 }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V8 }
                ?: drafters.firstOrNull { detectGeneration(it.filename) == ModelGeneration.V6B && it.recommended }
                ?: drafters.firstOrNull { it.recommended }
                ?: drafters.firstOrNull()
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
     * Ensures all mandatory Core AI weights (LLM trunk + Tokenizer + W2 LM-Head + DFlash2 +
     * 10 GB Q4 Engram + Vision/ViT + Reflex 0.8B + Waraqa Turath H=96 Arabic OCR,
     * `~22.4 GiB` / `24.0 GB`) remain present and marked `recommended = true` even when a remote
     * `manifest.json` snapshot predates the catalog, while keeping optional Pack #2
     * (`IMAGE_PACK`, `16.05 GiB`) and optional Pack #3 (`AUDIO_PACK`, `1.01 GiB`) strictly opt-in
     * and hiding the deprecated `21.14 GB` INT8 Engram option.
     */
    fun mergeBuiltInDayOneDefaults(catalog: List<ModelArtifact>): List<ModelArtifact> {
        val builtInRecommended = defaultArtifacts.filter { it.recommended }.associateBy { it.filename.lowercase() }
        val seen = HashSet<String>(catalog.size + builtInRecommended.size)
        val merged = ArrayList<ModelArtifact>(catalog.size + builtInRecommended.size)
        for (art in catalog) {
            val key = art.filename.lowercase()
            if (key == ENGRAM_I8_FILENAME.lowercase()) continue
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
            } else if (art.role == ModelRole.IMAGE_PACK || art.role == ModelRole.AUDIO_PACK) {
                // Simplified 3-Pack UX: Image Generation (Pack #2) and Voice (Pack #3) are optional 1-click packs
                merged += art.copy(recommended = false)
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
     * Canonical Pack #1 — **Core AI** (`~22.4 GiB` / `24.0 GB`): Core LLM Trunk + Tokenizer +
     * W2 LM-Head Overlay + DFlash2 Drafter + 10.57 GB Q4 Engram + Vision 27L ViT +
     * Tier-0 Reflex 0.8B + Waraqa Turath H=96 Arabic OCR (`8` primary files).
     *
     * Optional Pack #2 (**Image Generation**, `16.05 GiB`) and Pack #3 (**Voice**, `1.01 GiB`)
     * are strictly separate 1-click optional packs unless explicitly requested via
     * [includeImagePack] / [includeVoicePack].
     */
    fun defaultBundleArtifacts(
        engramChoice: EngramChoice = EngramChoice.Q4_FAST,
        catalog: List<ModelArtifact> = defaultArtifacts,
        includeImagePack: Boolean = false,
        includeVoicePack: Boolean = false,
    ): List<ModelArtifact> {
        val effectiveEngram = if (engramChoice == EngramChoice.I8_MAX) EngramChoice.I8_MAX else EngramChoice.Q4_FAST
        return resolveOnboardingBundle(
            catalog = catalog,
            engramChoice = effectiveEngram,
            includeDflash2 = true,
            includeVision = true,
            includeImagePack = includeImagePack,
            includeVoicePack = includeVoicePack,
        )
    }

    fun defaultBundleArtifacts(
        preferMaxQuality: Boolean,
        catalog: List<ModelArtifact> = defaultArtifacts,
        includeImagePack: Boolean = false,
        includeVoicePack: Boolean = false,
    ): List<ModelArtifact> = defaultBundleArtifacts(
        engramChoice = if (preferMaxQuality) EngramChoice.I8_MAX else EngramChoice.Q4_FAST,
        catalog = catalog,
        includeImagePack = includeImagePack,
        includeVoicePack = includeVoicePack,
    )

    /**
     * Resolves the mandatory Pack #1 Core AI bundle (`~22.4 GiB` / `24.0 GB`) from [catalog],
     * including Core LLM Trunk, Tokenizer, W2 LM-Head, DFlash2, 10 GB Q4 Engram, Vision,
     * Reflex 0.8B, and Waraqa Arabic OCR. Optional Pack #2 (`IMAGE_PACK`, `16.05 GiB`) and
     * Pack #3 (`AUDIO_PACK`, `1.01 GiB`) are excluded by default and installed via 1-click packs.
     */
    fun resolveOnboardingBundle(
        catalog: List<ModelArtifact>,
        engramChoice: EngramChoice = EngramChoice.Q4_FAST,
        includeDflash2: Boolean = true,
        includeVision: Boolean = true,
        includeImagePack: Boolean = false,
        includeVoicePack: Boolean = false,
    ): List<ModelArtifact> {
        val out = mutableListOf<ModelArtifact>()
        val seen = HashSet<String>()
        fun addUnique(art: ModelArtifact?) {
            if (art != null && seen.add(art.filename.lowercase())) {
                out += art
            }
        }

        val trunk = catalog.firstOrNull {
            it.role == ModelRole.TRUNK && it.recommended && detectGeneration(it.filename) == ModelGeneration.V50
        }
            ?: catalog.firstOrNull {
                it.role == ModelRole.TRUNK && it.recommended && it.filename.equals(V8_TRUNK_FILENAME, ignoreCase = true)
            }
            ?: catalog.firstOrNull { it.role == ModelRole.TRUNK && it.recommended }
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
                } ?: catalog.firstOrNull {
                    it.role == ModelRole.ENGRAM &&
                        (it.filename.contains("q4", ignoreCase = true) && !it.filename.contains("i8", ignoreCase = true))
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

        // Core AI runtime companions (Nuqta V8 OCR, PLE Warm-Seed, Canonical Quran DB, FR-Spec Vocab Perm).
        // Optional Option 2 (Voice Pack) and Option 3 (Image Generation) are strictly separate 1-click packs.
        for (art in catalog) {
            if (!art.recommended) continue
            when (art.role) {
                ModelRole.REFLEX,
                ModelRole.OCR_PACK,
                ModelRole.QURAN_DB,
                ModelRole.WARMSEED,
                ModelRole.PROFILE,
                -> addUnique(art)
                else -> Unit
            }
        }
        if (includeImagePack) {
            val flagship = ImageModelCatalog.catalogArtifactsForPack(flagshipImagePack(), catalog)
                .ifEmpty { ImageModelCatalog.builtInVerifiedArtifactsForPack(flagshipImagePack()) }
            flagship.forEach { addUnique(it) }
        }
        if (includeVoicePack) {
            HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.VOICE, catalog)
                .forEach { addUnique(it) }
        }
        return out
    }

    /**
     * Parses `manifest.json` (array format) OR `manifests/SHA256SUMS.json` (`harmony_v4_sha256sums_v1`
     * / `harmony_v5_sha256sums_v2` object-map format) from `MidhatN/Harmony-v5` or immutable legacy
     * `MidhatN/Harmony-v4`, enforcing that every primary URL and optional mirror remains strictly on
     * our dual-repo official allowlist.
     */
    fun parseManifestJson(json: String, fallbackHfRepoId: String = HF_REPO_ID): List<ModelArtifact> {
        val root = JSONObject(json)
        val explicitRepo = root.optString("repository", root.optString("hf_repo", "")).trim()
        val resolvedRepo = if (explicitRepo.isNotBlank()) explicitRepo else fallbackHfRepoId.trim()
        val repoBaseUrl = hfBaseUrlForRepoOrNull(resolvedRepo) ?: return defaultArtifacts
        val arr: JSONArray? = root.optJSONArray("files") ?: root.optJSONArray("artifacts")
        val filesObj: JSONObject? = if (arr == null) root.optJSONObject("files") else null
        if (arr == null && filesObj == null) return defaultArtifacts

        val parsed = mutableListOf<ModelArtifact>()
        val companionsByParent = mutableMapOf<String, Triple<String, Long, String>>()

        fun ingestEntry(rawPath: String, item: JSONObject) {
            val safeRel = rawPath.trim().trimStart('/')
            if (safeRel.isBlank()) return
            val url = "$repoBaseUrl$safeRel"
            if (!isAllowedDownloadUrl(url)) return
            val filename = sanitizeFilename(safeRel)
            val size = item.optLong("size_bytes", item.optLong("bytes", item.optLong("size", 0L))).coerceAtLeast(0L)
            val sha = item.optString("sha256", "").trim().lowercase()
            if (filename.endsWith(".q4sc.json", ignoreCase = true) ||
                filename.endsWith(".q4img.json", ignoreCase = true) ||
                filename.endsWith(".q4aud.json", ignoreCase = true) ||
                filename.endsWith(".q4rm.json", ignoreCase = true) ||
                filename.endsWith(".q4d.json", ignoreCase = true)
            ) {
                companionsByParent[filename.removeSuffix(".json").lowercase()] = Triple(filename, size, sha)
                return
            }
            if (filename.endsWith(".manifest.json", ignoreCase = true)) {
                return
            }
            val packHint = item.optString("pack", "").trim()
            val roleWire = item.optString("role", "").trim().ifBlank {
                when (packHint.lowercase()) {
                    "voice" -> "audio_pack"
                    "image" -> "image_pack"
                    else -> ""
                }
            }
            val role = ModelRole.fromWire(roleWire, filename)
            val id = item.optString("id", filename.substringBeforeLast('.'))
            val name = item.optString("name", filename)
            val desc = item.optString("description", role.label)
            val isCorePack = packHint.equals("core", ignoreCase = true) || safeRel.startsWith("core/")
            val required = item.optBoolean(
                "required",
                isCorePack || role == ModelRole.TRUNK || role == ModelRole.TOKENIZER,
            )
            val recommended = item.optBoolean("recommended", isCorePack || required)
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
                remoteRelativePath = safeRel,
                hfRepoId = resolvedRepo,
            )
        }

        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val rawPath = item.optString("filename", item.optString("path", "")).trim()
                ingestEntry(rawPath, item)
            }
        } else if (filesObj != null) {
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val rawPath = keys.next()
                val item = filesObj.optJSONObject(rawPath) ?: continue
                ingestEntry(rawPath, item)
            }
        }

        val merged = parsed.map { art ->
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
        }
        return if (merged.isNotEmpty()) merged else defaultArtifacts
    }
}
