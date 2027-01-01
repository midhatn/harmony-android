// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import android.content.Context
import com.harmony.qwen4.BuildConfig
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale

/**
 * Kind of offline `.q4aud` audio model matching canonical `Q4AU` v1 binary header `model_kind`.
 */
enum class AudioModelKind(val headerCode: Int, val wire: String) {
    QWEN3_ASR_06B(1, "qwen3_asr_06b"),
    SILMA_TTS_V1_VOCOS(2, "silma_tts_v1_vocos"),
    COHERE_ASR2(3, "cohere_asr2"),
    AUDAR_TTS_NEUCODEC(4, "audar_tts_neucodec"),
    SUPERTONIC3_TTS(5, "supertonic3_tts"),
    AV_CED_TINY(6, "av_ced_tiny"),
    AV_CAMPP(7, "av_campp"),
    AV_YUNET(8, "av_yunet"),
    AV_LRASD(9, "av_lrasd");

    val isAsr: Boolean
        get() = this == COHERE_ASR2 || this == QWEN3_ASR_06B

    val isTts: Boolean
        get() = this == AUDAR_TTS_NEUCODEC || this == SILMA_TTS_V1_VOCOS || this == SUPERTONIC3_TTS

    val isAvVideo: Boolean
        get() = this == AV_CED_TINY || this == AV_CAMPP || this == AV_YUNET || this == AV_LRASD

    /** Visual-only `Q4AU` v1 containers (YuNet face detector) intentionally store `sample_rate = 0`. */
    val requiresPositiveSampleRate: Boolean
        get() = this != AV_YUNET

    val nativeSampleRateHz: Int
        get() = when (this) {
            SUPERTONIC3_TTS -> 44_100
            AUDAR_TTS_NEUCODEC, SILMA_TTS_V1_VOCOS -> 24_000
            COHERE_ASR2, QWEN3_ASR_06B, AV_CED_TINY, AV_CAMPP, AV_LRASD -> 16_000
            AV_YUNET -> 0
        }

    companion object {
        fun fromHeaderCode(code: Int): AudioModelKind? =
            entries.firstOrNull { it.headerCode == code }

        fun fromWire(raw: String?): AudioModelKind? =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * Optional, strictly on-demand Apache-2.0 / MIT offline audio pack stored under
 * `noBackupFilesDir/models/audio/`. Zero impact on Harmony's base install or permissions.
 */
data class AudioModelPack(
    val id: String,
    val kind: AudioModelKind,
    val displayName: String,
    val licenseSpdx: String,
    val commercialAllowed: Boolean,
    val filename: String,
    val sizeBytes: Long,
    val expectedSha256: String,
    val sampleRateHz: Int,
    val supportsArabic: Boolean,
    val supportsEnglish: Boolean,
    val supportsTashkeel: Boolean,
    val description: String,
    val remoteRelativePath: String = "",
    val downloadUrl: String = "${BuildConfig.HF_BASE_URL}${remoteRelativePath.trim().trimStart('/').ifBlank { filename }}",
    val recommended: Boolean = true,
    val minRamMib: Int = 0,
)

/**
 * Parsed `Q4AU` v1 binary header verified before handing any `.q4aud` weight file to native C.
 */
data class Q4auHeaderInfo(
    val magic: String,
    val version: Int,
    val modelKind: AudioModelKind?,
    val flags: Int,
    val nTensors: Int,
    val sampleRate: Int,
    val nMelBins: Int,
    val nFft: Int,
    val hopLength: Int,
)

data class AudioPackValidationResult(
    val valid: Boolean,
    val file: File,
    val header: Q4auHeaderInfo? = null,
    val observedSha256: String = "",
    val error: String = "",
)

data class InstalledAvVideoPackStatus(
    val cedFile: File? = null,
    val camppFile: File? = null,
    val yunetFile: File? = null,
    val lrasdFile: File? = null,
    val cedValid: Boolean = false,
    val camppValid: Boolean = false,
    val yunetValid: Boolean = false,
    val lrasdValid: Boolean = false,
) {
    /** Minimum audio-only diarization readiness (`CAM++` required; `CED-Tiny` adds events + Speech-VAD). */
    val isDiarizationReady: Boolean
        get() = camppValid && camppFile != null

    /** Visual left/right active-speaker burst attribution readiness (`YuNet` + `LR-ASD`). */
    val isVisualAttributionReady: Boolean
        get() = yunetValid && yunetFile != null && lrasdValid && lrasdFile != null

    /** Complete 4-file `14.394 MiB` Audio-Visual Video Pack verified on disk. */
    val isCompletePackReady: Boolean
        get() = cedValid && camppValid && yunetValid && lrasdValid &&
            cedFile != null && camppFile != null && yunetFile != null && lrasdFile != null
}

data class InstalledAudioPacksStatus(
    val asrPackFile: File? = null,
    val ttsPackFile: File? = null,
    val asrValid: Boolean = false,
    val ttsValid: Boolean = false,
    val asrModelKind: AudioModelKind? = null,
    val ttsModelKind: AudioModelKind? = null,
    val ttsSampleRateHz: Int = 24_000,
    val smartTurnModelFile: File? = null,
    val smartTurnValid: Boolean = false,
    val avVideoPack: InstalledAvVideoPackStatus = InstalledAvVideoPackStatus(),
) {
    val isSupertonic3Tts: Boolean
        get() = ttsValid && ttsModelKind == AudioModelKind.SUPERTONIC3_TTS
}

/**
 * Harmony v4.0.0 Full-Duplex Offline Bilingual Voice Pack (`MidhatN/Harmony-v4/voice/`, `~1.30 GiB`):
 * - **Voice Ears (ASR):** `CohereLabs/cohere-transcribe-2.0` (`2B`, `Apache-2.0`, `model_kind = 3`,
 *   `voice/cohere_2b_uniform_q4_decq8.q4aud`, exact verified `1,279,792,000 B`, pinned SHA-256)
 * - **Voice Mouth (TTS):** `Supertone/supertonic-3` (`BigScience Open RAIL-M`, `model_kind = 5`,
 *   `44.1 kHz`, `voice/supertonic3_q8.q4aud`, exact verified `107,584,448 B`, pinned SHA-256)
 * - **Semantic Turn Detector (VAD/EOT):** `pipecat-ai/smart-turn-v3` (`BSD-2-Clause`, `Q4ST` v1,
 *   `voice/smart_turn_v32_i8.q4st`, exact verified `8,289,280 B`, pinned SHA-256)
 *
 * The `Q4AU` v1 validator also preserves backward compatibility for already-installed local or BYOM
 * `.q4aud` packs (`Cohere Transcribe 2.0 Nano`, `Audar-TTS-V1-Flash + NeuCodec`, `SILMA TTS`,
 * and `Qwen3-ASR`).
 */
object AudioModelCatalog {
    const val AUDIO_MODELS_SUBDIR: String = "models/audio"
    const val Q4AU_MAGIC: String = "Q4AU"
    const val Q4ST_MAGIC: String = "Q4ST"
    const val Q4AU_VERSION_1: Int = 1
    const val MIN_Q4AU_HEADER_BYTES: Int = 40
    const val SUPERTONIC3_SAMPLE_RATE_HZ: Int = 44_100

    // Harmony v4.0.0 official MidhatN/Harmony-v4 voice/ artifacts (verified HEAD 28b918a4)
    const val V4_COHERE_2B_FILENAME: String = "cohere_2b_uniform_q4_decq8.q4aud"
    const val V4_COHERE_2B_RELPATH: String = "voice/cohere_2b_uniform_q4_decq8.q4aud"
    const val V4_COHERE_2B_SIZE_BYTES: Long = 1_279_792_000L
    const val V4_COHERE_2B_SHA256: String =
        "e4727d504b5c17f153d132410b0fc3075344ec52cc9a9d6a0ab5dba26d6d215f"

    const val V4_SUPERTONIC3_Q8_FILENAME: String = "supertonic3_q8.q4aud"
    const val V4_SUPERTONIC3_Q8_RELPATH: String = "voice/supertonic3_q8.q4aud"
    const val V4_SUPERTONIC3_Q8_SIZE_BYTES: Long = 107_584_448L
    const val V4_SUPERTONIC3_Q8_SHA256: String =
        "9fe058765a44fb6c8477a9e6188a0e1b6b31d978a026c288fc12ebadf8610be3"

    const val SMART_TURN_V3_FILENAME: String = "smart_turn_v32_i8.q4st"
    const val V4_SMART_TURN_RELPATH: String = "voice/smart_turn_v32_i8.q4st"
    const val V4_SMART_TURN_SIZE_BYTES: Long = 8_289_280L
    const val V4_SMART_TURN_SHA256: String =
        "2f000ecd8adcd964efd01f54f4a73b99f721f2f43922803ebaf9c716260fed0d"
    const val LEGACY_SMART_TURN_V3_FILENAME: String = "smart_turn_v3.q4st"

    // Harmony v4.1 Pure-C11 Audio-Visual Video Understanding Pack (14.394 MiB, 100% Apache-2.0/MIT)
    // Transparently bundled inside Option 2 (Voice Pack) while keeping USER_VISIBLE_PACKS.size == 3.
    const val V41_AV_CED_TINY_FILENAME: String = "ced_tiny_q8.q4aud"
    const val V41_AV_CED_TINY_RELPATH: String = "voice/ced_tiny_q8.q4aud"
    const val V41_AV_CED_TINY_SIZE_BYTES: Long = 6_072_064L
    const val V41_AV_CED_TINY_SHA256: String =
        "e65b8793796edec474e334efb5bb1f17d4914b0cce96efa8e11c497bab59302a"

    const val V41_AV_CAMPP_FILENAME: String = "campp_voxceleb_q8.q4aud"
    const val V41_AV_CAMPP_RELPATH: String = "voice/campp_voxceleb_q8.q4aud"
    const val V41_AV_CAMPP_SIZE_BYTES: Long = 8_001_344L
    const val V41_AV_CAMPP_SHA256: String =
        "4e84ab9ac0a4a5acb0c2d406448fc993253325118bdb1f3a7947fea4c028cc5d"

    const val V41_AV_YUNET_FILENAME: String = "yunet_q8.q4aud"
    const val V41_AV_YUNET_RELPATH: String = "voice/yunet_q8.q4aud"
    const val V41_AV_YUNET_SIZE_BYTES: Long = 85_376L
    const val V41_AV_YUNET_SHA256: String =
        "525bff803fb28a8db79f1cd91ae15538286ed39c66ef34e6447bb2406f5f769e"

    const val V41_AV_LRASD_FILENAME: String = "lrasd_q8.q4aud"
    const val V41_AV_LRASD_RELPATH: String = "voice/lrasd_q8.q4aud"
    const val V41_AV_LRASD_SIZE_BYTES: Long = 934_656L
    const val V41_AV_LRASD_SHA256: String =
        "4ca04a4be659a91ec94b618db142a1e00661365fd8e27c8607e441938a50f7a3"

    /** Exact total byte size of the 4-file v4.1 Audio-Visual Video Pack (`15,093,440 B` / `14.394 MiB`). */
    const val AV_VIDEO_PACK_TOTAL_BYTES: Long =
        V41_AV_CED_TINY_SIZE_BYTES +
            V41_AV_CAMPP_SIZE_BYTES +
            V41_AV_YUNET_SIZE_BYTES +
            V41_AV_LRASD_SIZE_BYTES

    const val BYOM_SUPERTONIC3_FILENAME: String = V4_SUPERTONIC3_Q8_FILENAME
    const val BYOM_SUPERTONIC3_Q4_FILENAME: String = "supertonic3_q4.q4aud"

    const val BIGSCIENCE_OPEN_RAIL_M_URL: String = "https://huggingface.co/MidhatN/Harmony-v4/blob/main/LICENSES/BIGSCIENCE_OPEN_RAIL_M.txt"
    const val AUDARAI_OPEN_LICENSE_V1_URL: String = "https://www.audarai.com/license/audarai-open-license-v1.0/"

    // Legacy v3 local/BYOM verification digests (never downloaded from MidhatN/Harmony-v4)
    const val COHERE_NANO_VERIFIED_SIZE_BYTES: Long = 294_189_952L
    const val COHERE_NANO_VERIFIED_SHA256: String =
        "9ecae1abe10dc36f623bed8d510c00c9d9cdde2d5e862e7585ee050844c1d392"
    const val AUDAR_Q8_VERIFIED_SIZE_BYTES: Long = 788_900_352L
    const val AUDAR_Q8_VERIFIED_SHA256: String =
        "32f378913fdeeee71f7f723327ba318abd6244245449f2bc068001b2105e225b"
    const val SILMA_TTS_VERIFIED_SIZE_BYTES: Long = 186_738_368L
    const val SILMA_TTS_VERIFIED_SHA256: String =
        "ab2b7ca20c1c9f87be7bc93207c020681da60b7f9ab040974967cfbd1430879a"
    const val COHERE_2B_PRO_VERIFIED_SIZE_BYTES: Long = V4_COHERE_2B_SIZE_BYTES
    const val COHERE_2B_PRO_VERIFIED_SHA256: String = V4_COHERE_2B_SHA256

    const val BYOM_COHERE_2B_FILENAME: String = "cohere_transcribe_2_2b_q4q8.q4aud"
    const val BYOM_COHERE_CUSTOM_FILENAME: String = "cohere_transcribe_2_byom.q4aud"
    const val BYOM_AUDAR_CUSTOM_FILENAME: String = "audar_tts_v1_flash_neucodec_byom.q4aud"
    const val LEGACY_QWEN3_ASR_06B_FILENAME: String = "qwen3_asr_06b_q4.q4aud"
    const val LEGACY_SILMA_TTS_Q8_FILENAME: String = "silma_tts_v1_vocos_q8.q4aud"
    const val LEGACY_SILMA_TTS_FILENAME: String = "silma_tts_v1_vocos24k_q8.q4aud"

    val ACCEPTED_ASR_KINDS: Set<AudioModelKind> = setOf(
        AudioModelKind.COHERE_ASR2,
        AudioModelKind.QWEN3_ASR_06B,
    )

    val ACCEPTED_TTS_KINDS: Set<AudioModelKind> = setOf(
        AudioModelKind.SUPERTONIC3_TTS,
        AudioModelKind.AUDAR_TTS_NEUCODEC,
        AudioModelKind.SILMA_TTS_V1_VOCOS,
    )

    /**
     * Harmony v4.0.0 Flagship Voice Ears: `CohereLabs/cohere-transcribe-2.0` (`2B`, `Apache-2.0`,
     * `model_kind = 3`, `voice/cohere_2b_uniform_q4_decq8.q4aud`, `1,279,792,000 B` / `1,220.5 MiB`).
     */
    val COHERE_TRANSCRIBE_2_2B_V4_PACK = AudioModelPack(
        id = "cohere_2b_uniform_q4_decq8",
        kind = AudioModelKind.COHERE_ASR2,
        displayName = "Voice Ears: Cohere Transcribe 2.0 (2B · 1.19 GiB)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        filename = V4_COHERE_2B_FILENAME,
        sizeBytes = V4_COHERE_2B_SIZE_BYTES,
        expectedSha256 = V4_COHERE_2B_SHA256,
        sampleRateHz = 16_000,
        supportsArabic = true,
        supportsEnglish = true,
        supportsTashkeel = true,
        description = "100% offline 14-language bilingual ASR (Arabic, English & code-switching; Cohere Transcribe 2.0 2B Q4/Q8, Apache-2.0, 1,220.5 MiB verified).",
        remoteRelativePath = V4_COHERE_2B_RELPATH,
        recommended = true,
    )

    /**
     * Harmony v4.0.0 Flagship 44.1 kHz Voice Mouth: `Supertone/supertonic-3`
     * (`BigScience Open RAIL-M`, `model_kind = 5`, `voice/supertonic3_q8.q4aud`,
     * `107,584,448 B` / `102.6 MiB`, 5-step Fast / 8-step HQ flow-matching synthesis).
     */
    val SUPERTONIC3_Q8_V4_PACK = AudioModelPack(
        id = "supertonic3_q8",
        kind = AudioModelKind.SUPERTONIC3_TTS,
        displayName = "Voice Mouth: Supertonic-3 Q8 (44.1 kHz · 103 MiB)",
        licenseSpdx = "BigScience-Open-RAIL-M",
        commercialAllowed = true,
        filename = V4_SUPERTONIC3_Q8_FILENAME,
        sizeBytes = V4_SUPERTONIC3_Q8_SIZE_BYTES,
        expectedSha256 = V4_SUPERTONIC3_Q8_SHA256,
        sampleRateHz = SUPERTONIC3_SAMPLE_RATE_HZ,
        supportsArabic = true,
        supportsEnglish = true,
        supportsTashkeel = true,
        description = "100% offline 44.1 kHz flow-matching bilingual neural TTS (Supertone/supertonic-3 Q8, BigScience Open RAIL-M License + Attachment A, 102.6 MiB verified).",
        remoteRelativePath = V4_SUPERTONIC3_Q8_RELPATH,
        recommended = true,
    )

    /**
     * Harmony v4.0.0 Semantic End-of-Turn Detector (`pipecat-ai/smart-turn-v3`, `BSD-2-Clause`,
     * `Q4ST` v1, `voice/smart_turn_v32_i8.q4st`, `8,289,280 B` / `7.9 MiB`).
     */
    val SMART_TURN_V32_ARTIFACT = ModelArtifact(
        id = "smart_turn_v32_i8",
        name = "Smart Turn v3.2 Semantic Turn Detector (7.9 MiB · BSD-2-Clause)",
        filename = SMART_TURN_V3_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V4_SMART_TURN_SIZE_BYTES,
        sha256 = V4_SMART_TURN_SHA256,
        description = "100% offline pure-C11 semantic end-of-turn detector (pipecat-ai/smart-turn-v3, BSD-2-Clause, 7.9 MiB verified) preventing mid-thought cut-offs during Full-Duplex Voice.",
        required = false,
        recommended = false,
        generation = ModelGeneration.V8,
        remoteRelativePath = V4_SMART_TURN_RELPATH,
    )

    /** Legacy v3 compatibility descriptor (kept strictly for already-installed local/BYOM files). */
    val COHERE_TRANSCRIBE_2_NANO_PACK = AudioModelPack(
        id = "cohere_transcribe_2_nano_q4aud",
        kind = AudioModelKind.COHERE_ASR2,
        displayName = "Voice Ears: Cohere Transcribe 2.0 Nano (Legacy Local Compat)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        filename = "cohere_transcribe_2_nano_q4q8.q4aud",
        sizeBytes = COHERE_NANO_VERIFIED_SIZE_BYTES,
        expectedSha256 = COHERE_NANO_VERIFIED_SHA256,
        sampleRateHz = 16_000,
        supportsArabic = true,
        supportsEnglish = true,
        supportsTashkeel = true,
        description = "Legacy v3 local compatibility pack (Cohere Transcribe 2.0 Nano, Apache-2.0).",
        recommended = false,
    )

    /** Legacy v3 compatibility descriptor (kept strictly for already-installed local/BYOM files). */
    val AUDAR_TTS_V1_FLASH_NEUCODEC_PACK = AudioModelPack(
        id = "audar_tts_v1_flash_neucodec_q4aud",
        kind = AudioModelKind.AUDAR_TTS_NEUCODEC,
        displayName = "Voice Mouth: Audar-TTS-V1-Flash + NeuCodec Q8 (Legacy Local Compat)",
        licenseSpdx = "AudarAI Open v1.0 / Apache-2.0",
        commercialAllowed = true,
        filename = "audar_tts_v1_flash_neucodec_q8.q4aud",
        sizeBytes = AUDAR_Q8_VERIFIED_SIZE_BYTES,
        expectedSha256 = AUDAR_Q8_VERIFIED_SHA256,
        sampleRateHz = 24_000,
        supportsArabic = true,
        supportsEnglish = true,
        supportsTashkeel = true,
        description = "Legacy v3 local compatibility pack (Audar-TTS-V1-Flash + NeuCodec Q8, AudarAI Open License v1.0 / Apache-2.0).",
        recommended = false,
    )

    /** Compatibility alias pointing to Harmony v4's official Cohere Transcribe 2.0 2B pack. */
    val COHERE_TRANSCRIBE_2_2B_PRO_PACK: AudioModelPack = COHERE_TRANSCRIBE_2_2B_V4_PACK

    val DEFAULT_ASR_PACK: AudioModelPack = COHERE_TRANSCRIBE_2_2B_V4_PACK
    val DEFAULT_TTS_PACK: AudioModelPack = SUPERTONIC3_Q8_V4_PACK

    /**
     * Harmony v4.1 Audio-Visual Video Pack (4 `Q4AU v1` files, `15,093,440 B` / `14.394 MiB`,
     * 100% Apache-2.0 / MIT) transparently bundled inside Option 2 (Voice & Video Audio Pack).
     */
    val V41_AV_CED_TINY_ARTIFACT = ModelArtifact(
        id = "av_ced_tiny_q8",
        name = "Audio-Visual Soundscape: CED-Tiny Q8 (5.79 MiB · Apache-2.0)",
        filename = V41_AV_CED_TINY_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V41_AV_CED_TINY_SIZE_BYTES,
        sha256 = V41_AV_CED_TINY_SHA256,
        description = "100% offline AudioSet-527 acoustic event tagger & Speech-VAD gate (mispeech/ced-tiny, Apache-2.0, Q4AU v1 model_kind=6).",
        required = false,
        recommended = false,
        generation = ModelGeneration.V8,
        remoteRelativePath = V41_AV_CED_TINY_RELPATH,
    )

    val V41_AV_CAMPP_ARTIFACT = ModelArtifact(
        id = "av_campp_voxceleb_q8",
        name = "Audio-Visual Diarizer: CAM++ Q8 (7.63 MiB · Apache-2.0)",
        filename = V41_AV_CAMPP_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V41_AV_CAMPP_SIZE_BYTES,
        sha256 = V41_AV_CAMPP_SHA256,
        description = "100% offline speaker embedding & spectral diarization model (3D-Speaker CAM++, Apache-2.0, Q4AU v1 model_kind=7).",
        required = false,
        recommended = false,
        generation = ModelGeneration.V8,
        remoteRelativePath = V41_AV_CAMPP_RELPATH,
    )

    val V41_AV_YUNET_ARTIFACT = ModelArtifact(
        id = "av_yunet_q8",
        name = "Audio-Visual Face Detector: YuNet Q8 (83.4 KiB · MIT)",
        filename = V41_AV_YUNET_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V41_AV_YUNET_SIZE_BYTES,
        sha256 = V41_AV_YUNET_SHA256,
        description = "100% offline 5-landmark face detector for active-speaker localization (OpenCV Zoo YuNet, MIT, Q4AU v1 model_kind=8).",
        required = false,
        recommended = false,
        generation = ModelGeneration.V8,
        remoteRelativePath = V41_AV_YUNET_RELPATH,
    )

    val V41_AV_LRASD_ARTIFACT = ModelArtifact(
        id = "av_lrasd_q8",
        name = "Audio-Visual Active Speaker Scorer: LR-ASD Q8 (912.8 KiB · MIT)",
        filename = V41_AV_LRASD_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V41_AV_LRASD_SIZE_BYTES,
        sha256 = V41_AV_LRASD_SHA256,
        description = "100% offline audio-visual lip-motion active speaker attribution scorer (LR-ASD, MIT, Q4AU v1 model_kind=9).",
        required = false,
        recommended = false,
        generation = ModelGeneration.V8,
        remoteRelativePath = V41_AV_LRASD_RELPATH,
    )

    /** The 4 verified `Q4AU v1` Audio-Visual Video Pack artifacts (`15,093,440 B` / `14.394 MiB`). */
    val AV_VIDEO_PACK_ARTIFACTS: List<ModelArtifact> = listOf(
        V41_AV_CED_TINY_ARTIFACT,
        V41_AV_CAMPP_ARTIFACT,
        V41_AV_YUNET_ARTIFACT,
        V41_AV_LRASD_ARTIFACT,
    )

    /**
     * Combined size of Option 2 (Voice & Video Audio Pack):
     * `1,279,792,000 + 107,584,448 + 8,289,280 + 15,093,440 = 1,410,759,168 B` (`~1.31 GiB`).
     */
    val DEFAULT_VOICE_BUNDLE_TOTAL_BYTES: Long =
        COHERE_TRANSCRIBE_2_2B_V4_PACK.sizeBytes +
            SUPERTONIC3_Q8_V4_PACK.sizeBytes +
            SMART_TURN_V32_ARTIFACT.sizeBytes +
            AV_VIDEO_PACK_TOTAL_BYTES

    /**
     * Official v4.0.0 `.q4aud` Voice Packs (`Cohere Transcribe 2.0 2B` ASR + `Supertonic-3 Q8` TTS).
     * Paired with [SMART_TURN_V32_ARTIFACT] and [AV_VIDEO_PACK_ARTIFACTS] in [VOICE_PACK_ARTIFACTS].
     */
    val OFFICIAL_PACKS: List<AudioModelPack> = listOf(
        COHERE_TRANSCRIBE_2_2B_V4_PACK,
        SUPERTONIC3_Q8_V4_PACK,
    )

    /**
     * Complete 7-file Option 2 (Voice & Video Audio Pack) downloaded atomically under one button
     * (keeping `HarmonyPackCatalog.USER_VISIBLE_PACKS.size == 3` strictly unchanged):
     * - `Cohere Transcribe 2.0` (ASR) + `Supertonic-3 Q8` (TTS) + `Smart Turn v3.2` (EoT)
     * - `CED-Tiny` + `CAM++` + `YuNet` + `LR-ASD` (`14.394 MiB` Audio-Visual Video Pack)
     */
    val VOICE_PACK_ARTIFACTS: List<ModelArtifact> = listOf(
        ModelArtifact(
            id = COHERE_TRANSCRIBE_2_2B_V4_PACK.id,
            name = COHERE_TRANSCRIBE_2_2B_V4_PACK.displayName,
            filename = COHERE_TRANSCRIBE_2_2B_V4_PACK.filename,
            role = ModelRole.AUDIO_PACK,
            sizeBytes = COHERE_TRANSCRIBE_2_2B_V4_PACK.sizeBytes,
            sha256 = COHERE_TRANSCRIBE_2_2B_V4_PACK.expectedSha256,
            description = COHERE_TRANSCRIBE_2_2B_V4_PACK.description,
            required = false,
            recommended = false,
            generation = ModelGeneration.V8,
            remoteRelativePath = COHERE_TRANSCRIBE_2_2B_V4_PACK.remoteRelativePath,
        ),
        ModelArtifact(
            id = SUPERTONIC3_Q8_V4_PACK.id,
            name = SUPERTONIC3_Q8_V4_PACK.displayName,
            filename = SUPERTONIC3_Q8_V4_PACK.filename,
            role = ModelRole.AUDIO_PACK,
            sizeBytes = SUPERTONIC3_Q8_V4_PACK.sizeBytes,
            sha256 = SUPERTONIC3_Q8_V4_PACK.expectedSha256,
            description = SUPERTONIC3_Q8_V4_PACK.description,
            required = false,
            recommended = false,
            generation = ModelGeneration.V8,
            remoteRelativePath = SUPERTONIC3_Q8_V4_PACK.remoteRelativePath,
        ),
        SMART_TURN_V32_ARTIFACT,
    ) + AV_VIDEO_PACK_ARTIFACTS

    /** No separate sub-pack picker in v4.0.0 — Cohere 2B is already the single unified Voice Pack ASR! */
    val PRO_OPTIONAL_PACKS: List<AudioModelPack> = emptyList()

    /** All known audio packs (v4 official first, followed by legacy local/BYOM compat packs). */
    val ALL_KNOWN_PACKS: List<AudioModelPack> = listOf(
        COHERE_TRANSCRIBE_2_2B_V4_PACK,
        SUPERTONIC3_Q8_V4_PACK,
        COHERE_TRANSCRIBE_2_NANO_PACK,
        AUDAR_TTS_V1_FLASH_NEUCODEC_PACK,
    )

    fun audioModelsDir(context: Context): File = File(context.noBackupFilesDir, AUDIO_MODELS_SUBDIR)

    fun audioModelsDir(rootDir: File): File = File(rootDir, AUDIO_MODELS_SUBDIR)

    fun findById(packId: String): AudioModelPack? =
        ALL_KNOWN_PACKS.firstOrNull { it.id.equals(packId.trim(), ignoreCase = true) }

    fun findByKindOrNull(kind: AudioModelKind): AudioModelPack? =
        ALL_KNOWN_PACKS.firstOrNull { it.kind == kind }

    fun findByKind(kind: AudioModelKind): AudioModelPack =
        findByKindOrNull(kind) ?: if (kind.isAsr) DEFAULT_ASR_PACK else DEFAULT_TTS_PACK

    fun isPlayCommercialAllowed(pack: AudioModelPack): Boolean =
        pack.commercialAllowed &&
            (pack.licenseSpdx.contains("Apache-2.0", ignoreCase = true) ||
                pack.licenseSpdx.contains("MIT", ignoreCase = true) ||
                pack.licenseSpdx.contains("BigScience", ignoreCase = true) ||
                pack.licenseSpdx.contains("RAIL-M", ignoreCase = true) ||
                pack.licenseSpdx.contains("BSD-2-Clause", ignoreCase = true) ||
                pack.licenseSpdx.contains("AudarAI Open", ignoreCase = true))

    /**
     * Validates an ASR `.q4aud` pack, seamlessly accepting BOTH `model_kind = 3` (`COHERE_ASR2`:
     * default Nano & optional BYOM 2B) AND `model_kind = 1` (`QWEN3_ASR_06B` legacy compatibility).
     */
    fun validateAsrPackFile(
        file: File,
        expectedSha256Override: String = "",
    ): AudioPackValidationResult = validatePackFile(
        file = file,
        expectedKind = AudioModelKind.COHERE_ASR2,
        expectedSha256Override = expectedSha256Override,
    )

    /**
     * Validates a TTS `.q4aud` pack, seamlessly accepting BOTH `model_kind = 4`
     * (`AUDAR_TTS_NEUCODEC` flagship) AND `model_kind = 2` (`SILMA_TTS_V1_VOCOS` ultra-compact
     * fallback) while strictly rejecting ASR or unknown model kinds.
     */
    fun validateTtsPackFile(
        file: File,
        expectedSha256Override: String = "",
    ): AudioPackValidationResult = validatePackFile(
        file = file,
        expectedKind = AudioModelKind.AUDAR_TTS_NEUCODEC,
        expectedSha256Override = expectedSha256Override,
    )

    /**
     * Parses the canonical `Q4AU` v1 binary header (`magic="Q4AU"`, `version=1`, `model_kind`,
     * `flags`, `n_tensors`, `sample_rate`, `n_mel_bins`, `n_fft`, `hop_length`).
     */
    fun parseQ4auHeader(bytes: ByteArray): Q4auHeaderInfo? {
        if (bytes.size < MIN_Q4AU_HEADER_BYTES) return null
        val magic = String(bytes, 0, 4, Charsets.US_ASCII)
        if (magic != Q4AU_MAGIC) return null
        val bb = ByteBuffer.wrap(bytes, 4, MIN_Q4AU_HEADER_BYTES - 4).order(ByteOrder.LITTLE_ENDIAN)
        val version = bb.int
        val modelKindCode = bb.int
        val flags = bb.int
        val nTensors = bb.int
        val sampleRate = bb.int
        val nMelBins = bb.int
        val nFft = bb.int
        val hopLength = bb.int
        return Q4auHeaderInfo(
            magic = magic,
            version = version,
            modelKind = AudioModelKind.fromHeaderCode(modelKindCode),
            flags = flags,
            nTensors = nTensors,
            sampleRate = sampleRate,
            nMelBins = nMelBins,
            nFft = nFft,
            hopLength = hopLength,
        )
    }

    /**
     * Validates a staged `.q4aud` file against `Q4AU` v1 magic/version/kind/sample-rate rules and
     * enforces exact SHA-256 verification whenever [expectedSha256Override] or the matched
     * official filename's [AudioModelPack.expectedSha256] is non-blank.
     *
     * - When [expectedKind] is an ASR role (`COHERE_ASR2` or `QWEN3_ASR_06B`), accepts BOTH
     *   `model_kind = 3` (`COHERE_ASR2`, Nano & BYOM 2B) AND `model_kind = 1` (`QWEN3_ASR_06B`).
     * - When [expectedKind] is a TTS role (`AUDAR_TTS_NEUCODEC` or `SILMA_TTS_V1_VOCOS`), accepts
     *   BOTH `model_kind = 4` (`AUDAR_TTS_NEUCODEC`) AND `model_kind = 2` (`SILMA_TTS_V1_VOCOS`).
     */
    fun validatePackFile(
        file: File,
        expectedKind: AudioModelKind,
        expectedSha256Override: String = "",
    ): AudioPackValidationResult {
        if (!file.isFile || file.length() < MIN_Q4AU_HEADER_BYTES) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                error = "Audio pack file missing or truncated (${file.name})",
            )
        }
        val headerBuf = ByteArray(MIN_Q4AU_HEADER_BYTES)
        val readBytes = runCatching {
            FileInputStream(file).use { it.read(headerBuf) }
        }.getOrDefault(0)
        if (readBytes < MIN_Q4AU_HEADER_BYTES) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                error = "Unable to read Q4AU header (${file.name})",
            )
        }
        val header = parseQ4auHeader(headerBuf)
            ?: return AudioPackValidationResult(
                valid = false,
                file = file,
                error = "Invalid Q4AU magic in ${file.name}",
            )
        if (header.version != Q4AU_VERSION_1) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                header = header,
                error = "Unsupported Q4AU version ${header.version} (expected $Q4AU_VERSION_1)",
            )
        }
        val actualKind = header.modelKind
        val kindCompatible = when {
            expectedKind.isAsr -> actualKind != null && actualKind in ACCEPTED_ASR_KINDS
            expectedKind.isTts -> actualKind != null && actualKind in ACCEPTED_TTS_KINDS
            else -> actualKind == expectedKind
        }
        if (!kindCompatible || actualKind == null) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                header = header,
                error = "Q4AU model_kind mismatch: expected ${expectedKind.wire}, got ${actualKind?.wire ?: "unknown"}",
            )
        }
        if ((actualKind.requiresPositiveSampleRate && header.sampleRate <= 0) ||
            header.sampleRate < 0 ||
            header.nTensors <= 0
        ) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                header = header,
                error = "Invalid Q4AU metadata (sampleRate=${header.sampleRate}, nTensors=${header.nTensors})",
            )
        }

        // Enforce pinned SHA-256 strictly on exact official filenames (both ASR/TTS packs and v4.1
        // AV Video Pack artifacts) so BYOM packs sharing a model_kind are never falsely rejected.
        val exactOfficialPackSha = ALL_KNOWN_PACKS.firstOrNull {
            it.kind == actualKind && it.filename.equals(file.name, ignoreCase = true)
        }?.expectedSha256 ?: AV_VIDEO_PACK_ARTIFACTS.firstOrNull {
            it.filename.equals(file.name, ignoreCase = true)
        }?.sha256
        val pinnedSha = expectedSha256Override.trim()
            .ifBlank { exactOfficialPackSha?.trim().orEmpty() }
            .lowercase(Locale.ROOT)
        if (pinnedSha.isNotEmpty()) {
            val observed = computeFileSha256Cached(file)
            if (!observed.equals(pinnedSha, ignoreCase = true)) {
                return AudioPackValidationResult(
                    valid = false,
                    file = file,
                    header = header,
                    observedSha256 = observed,
                    error = "SHA-256 mismatch for ${file.name} (expected ${pinnedSha.take(12)}…, got ${observed.take(12)}…)",
                )
            }
            return AudioPackValidationResult(
                valid = true,
                file = file,
                header = header,
                observedSha256 = observed,
            )
        }

        return AudioPackValidationResult(
            valid = true,
            file = file,
            header = header,
        )
    }

    /**
     * Inspects `audioDir` for installed ASR & TTS `.q4aud` packs in priority order:
     * - ASR: when [preferPro2BAsr] is `true` (default), prefers the optional 16 GB Pro Pack
     *   `cohere_transcribe_2_2b_q4q8.q4aud` if the user explicitly installed it alongside Nano,
     *   falling back to default `cohere_transcribe_2_nano_q4q8.q4aud` (`model_kind = 3`, pinned
     *   SHA-256) -> custom BYOM -> legacy `qwen3_asr_06b_q4.q4aud` (`model_kind = 1`).
     * - TTS: flagship `audar_tts_v1_flash_neucodec_q8.q4aud` (`model_kind = 4`, pinned SHA-256) ->
     *   optional BYOM `model_kind = 4` `.q4aud` -> ultra-compact fallback `silma_tts_v1_vocos_q8.q4aud`
     *   / `silma_tts_v1_vocos24k_q8.q4aud` (`model_kind = 2`) -> any other valid TTS `.q4aud` BYOM pack.
     */
    fun inspectInstalledPacks(
        audioDir: File,
        preferPro2BAsr: Boolean = true,
    ): InstalledAudioPacksStatus {
        val extraQ4audFiles = audioDir.listFiles { f ->
            f.isFile && f.name.endsWith(".q4aud", ignoreCase = true)
        }?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()

        val asrCandidates = if (preferPro2BAsr) {
            linkedSetOf(
                File(audioDir, V4_COHERE_2B_FILENAME),
                File(audioDir, BYOM_COHERE_2B_FILENAME),
                File(audioDir, COHERE_TRANSCRIBE_2_NANO_PACK.filename),
                File(audioDir, BYOM_COHERE_CUSTOM_FILENAME),
                File(audioDir, LEGACY_QWEN3_ASR_06B_FILENAME),
            )
        } else {
            linkedSetOf(
                File(audioDir, COHERE_TRANSCRIBE_2_NANO_PACK.filename),
                File(audioDir, V4_COHERE_2B_FILENAME),
                File(audioDir, BYOM_COHERE_2B_FILENAME),
                File(audioDir, BYOM_COHERE_CUSTOM_FILENAME),
                File(audioDir, LEGACY_QWEN3_ASR_06B_FILENAME),
            )
        }.apply { addAll(extraQ4audFiles) }

        val ttsCandidates = linkedSetOf(
            File(audioDir, V4_SUPERTONIC3_Q8_FILENAME),
            File(audioDir, BYOM_SUPERTONIC3_Q4_FILENAME),
            File(audioDir, AUDAR_TTS_V1_FLASH_NEUCODEC_PACK.filename),
            File(audioDir, BYOM_AUDAR_CUSTOM_FILENAME),
            File(audioDir, LEGACY_SILMA_TTS_Q8_FILENAME),
            File(audioDir, LEGACY_SILMA_TTS_FILENAME),
        ).apply { addAll(extraQ4audFiles) }

        var chosenAsr: File? = null
        var chosenAsrKind: AudioModelKind? = null
        for (candidate in asrCandidates) {
            if (!candidate.isFile) continue
            val res = validateAsrPackFile(candidate)
            if (res.valid) {
                chosenAsr = candidate
                chosenAsrKind = res.header?.modelKind
                break
            }
        }

        var chosenTts: File? = null
        var chosenTtsKind: AudioModelKind? = null
        var chosenTtsSampleRate = 24_000
        for (candidate in ttsCandidates) {
            if (!candidate.isFile) continue
            val res = validateTtsPackFile(candidate)
            if (res.valid) {
                chosenTts = candidate
                chosenTtsKind = res.header?.modelKind
                chosenTtsSampleRate = res.header?.sampleRate?.takeIf { it > 0 }
                    ?: chosenTtsKind?.nativeSampleRateHz
                    ?: 24_000
                break
            }
        }

        val smartTurnFile = findValidSmartTurnModel(audioDir)
        val avVideoPack = inspectInstalledAvVideoPack(audioDir)

        return InstalledAudioPacksStatus(
            asrPackFile = chosenAsr,
            ttsPackFile = chosenTts,
            asrValid = chosenAsr != null,
            ttsValid = chosenTts != null,
            asrModelKind = chosenAsrKind,
            ttsModelKind = chosenTtsKind,
            ttsSampleRateHz = chosenTtsSampleRate,
            smartTurnModelFile = smartTurnFile,
            smartTurnValid = smartTurnFile != null,
            avVideoPack = avVideoPack,
        )
    }

    /**
     * Validates one of the 4 v4.1 Audio-Visual Video Pack `.q4aud` files (`model_kind = 6..9`),
     * enforcing exact `Q4AU v1` header kind and pinned SHA-256 on official filenames.
     */
    fun validateAvVideoPackFile(
        file: File,
        expectedKind: AudioModelKind,
        expectedSha256Override: String = "",
    ): AudioPackValidationResult {
        if (!expectedKind.isAvVideo) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                error = "Expected an AV video model kind, got ${expectedKind.wire}",
            )
        }
        return validatePackFile(
            file = file,
            expectedKind = expectedKind,
            expectedSha256Override = expectedSha256Override,
        )
    }

    /**
     * Inspects [audioDir] for the 4 verified v4.1 Audio-Visual Video Pack `.q4aud` artifacts
     * (`ced_tiny_q8.q4aud`, `campp_voxceleb_q8.q4aud`, `yunet_q8.q4aud`, `lrasd_q8.q4aud`).
     */
    fun inspectInstalledAvVideoPack(audioDir: File): InstalledAvVideoPackStatus {
        if (!audioDir.isDirectory) return InstalledAvVideoPackStatus()
        fun verifyOfficial(filename: String, kind: AudioModelKind): File? {
            val f = File(audioDir, filename)
            if (!f.isFile) return null
            return f.takeIf { validateAvVideoPackFile(it, kind).valid }
        }
        val ced = verifyOfficial(V41_AV_CED_TINY_FILENAME, AudioModelKind.AV_CED_TINY)
        val campp = verifyOfficial(V41_AV_CAMPP_FILENAME, AudioModelKind.AV_CAMPP)
        val yunet = verifyOfficial(V41_AV_YUNET_FILENAME, AudioModelKind.AV_YUNET)
        val lrasd = verifyOfficial(V41_AV_LRASD_FILENAME, AudioModelKind.AV_LRASD)
        return InstalledAvVideoPackStatus(
            cedFile = ced,
            camppFile = campp,
            yunetFile = yunet,
            lrasdFile = lrasd,
            cedValid = ced != null,
            camppValid = campp != null,
            yunetValid = yunet != null,
            lrasdValid = lrasd != null,
        )
    }

    /**
     * Detects a valid V8 `Smart Turn v3` (`Q4ST`) model file in [audioDir].
     */
    fun findValidSmartTurnModel(audioDir: File): File? {
        if (!audioDir.isDirectory) return null
        val candidates = linkedSetOf(
            File(audioDir, SMART_TURN_V3_FILENAME),
            File(audioDir, LEGACY_SMART_TURN_V3_FILENAME),
        ).apply {
            audioDir.listFiles { f ->
                f.isFile && f.name.endsWith(".q4st", ignoreCase = true)
            }?.sortedBy { it.name.lowercase(Locale.ROOT) }?.let { addAll(it) }
        }
        return candidates.firstOrNull { isValidQ4stFile(it) }
    }

    fun isValidQ4stFile(file: File): Boolean {
        if (!file.isFile || file.length() < 16L) return false
        return runCatching {
            val head = ByteArray(4)
            val n = FileInputStream(file).use { it.read(head) }
            n == 4 && String(head, Charsets.US_ASCII) == Q4ST_MAGIC
        }.getOrDefault(false)
    }

    private data class ShaCacheEntry(
        val sizeBytes: Long,
        val lastModifiedMs: Long,
        val fileKey: String,
        val quickFingerprint: String,
        val sha256: String,
    )

    private val shaCacheLock = Any()
    private val shaCache = HashMap<String, ShaCacheEntry>()

    fun clearSha256Cache() = synchronized(shaCacheLock) {
        shaCache.clear()
    }

    private fun readFileKeyToken(file: File): String = runCatching {
        val attrs = java.nio.file.Files.readAttributes(
            file.toPath(),
            java.nio.file.attribute.BasicFileAttributes::class.java,
        )
        "${attrs.fileKey() ?: ""}|${attrs.creationTime().toMillis()}"
    }.getOrDefault("")

    /**
     * Constant-time (`<= 12 KiB`) head + middle + tail content fingerprint so same-size &
     * same-mtime in-place file replacements NEVER hit a stale cached SHA-256 digest (#371).
     */
    private fun computeQuickContentFingerprint(file: File, sizeBytes: Long): String {
        if (!file.isFile || sizeBytes < 0L) return ""
        return runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(sizeBytes.toString().toByteArray(Charsets.US_ASCII))
            val sampleLen = 4096
            val buf = ByteArray(sampleLen)
            java.io.RandomAccessFile(file, "r").use { raf ->
                val offsets = if (sizeBytes <= sampleLen.toLong() * 3L) {
                    longArrayOf(0L)
                } else {
                    longArrayOf(
                        0L,
                        ((sizeBytes - sampleLen) / 2L).coerceAtLeast(0L),
                        (sizeBytes - sampleLen).coerceAtLeast(0L),
                    )
                }
                if (offsets.size == 1) {
                    var rem = sizeBytes
                    while (rem > 0L) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        md.update(buf, 0, n)
                        rem -= n
                    }
                } else {
                    for (off in offsets) {
                        raf.seek(off)
                        val n = raf.read(buf, 0, sampleLen)
                        if (n > 0) md.update(buf, 0, n)
                    }
                }
            }
            md.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
        }.getOrDefault("")
    }

    /**
     * Computes or returns a cached SHA-256 digest keyed by `(canonicalPath, fileSize,
     * lastModifiedMs, fileKey/ctime, head+mid+tail content fingerprint)`, avoiding 1–2 GB of
     * redundant flash reads while closing same-size/same-mtime cache poisoning (#371).
     */
    fun computeFileSha256Cached(file: File): String {
        val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val sizeBefore = file.length()
        val mtimeBefore = file.lastModified()
        val fileKeyBefore = readFileKeyToken(file)
        val quickFpBefore = computeQuickContentFingerprint(file, sizeBefore)
        synchronized(shaCacheLock) {
            val cached = shaCache[key]
            if (cached != null &&
                cached.sizeBytes == sizeBefore &&
                cached.lastModifiedMs == mtimeBefore &&
                cached.fileKey == fileKeyBefore &&
                quickFpBefore.isNotEmpty() &&
                cached.quickFingerprint == quickFpBefore &&
                cached.sha256.length == 64
            ) {
                return cached.sha256
            }
        }
        val computed = computeFileSha256(file)
        val fileKeyAfter = readFileKeyToken(file)
        val quickFpAfter = computeQuickContentFingerprint(file, file.length())
        synchronized(shaCacheLock) {
            if (file.isFile &&
                file.length() == sizeBefore &&
                file.lastModified() == mtimeBefore &&
                fileKeyAfter == fileKeyBefore &&
                quickFpAfter.isNotEmpty() &&
                quickFpAfter == quickFpBefore
            ) {
                shaCache[key] = ShaCacheEntry(
                    sizeBytes = sizeBefore,
                    lastModifiedMs = mtimeBefore,
                    fileKey = fileKeyBefore,
                    quickFingerprint = quickFpBefore,
                    sha256 = computed,
                )
            }
        }
        return computed
    }

    fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
    }
}
