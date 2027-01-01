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
 * Kind of offline `.q4aud` audio/video model matching canonical `Q4AU` v1 binary header `model_kind`.
 *
 * Harmony v5.0 License Firewall: strictly Apache-2.0 / MIT containers ONLY
 * (OpenRAIL-M Supertonic-3, AudarAI Open v1.0, WIDER-FACE YuNet, and legacy SILMA/Qwen3-ASR purged).
 */
enum class AudioModelKind(val headerCode: Int, val wire: String) {
    COHERE_ASR2(3, "cohere_asr2"),
    AV_CED_TINY(6, "av_ced_tiny"),
    AV_CAMPP(7, "av_campp"),
    AV_LRASD(9, "av_lrasd"),
    AV_FACEDET(10, "av_facedet"),
    TINYASR_AR(11, "tinyasr_ar");

    val isAsr: Boolean
        get() = this == COHERE_ASR2 || this == TINYASR_AR

    val isTts: Boolean
        get() = false

    val isAvVideo: Boolean
        get() = this == AV_CED_TINY || this == AV_CAMPP || this == AV_LRASD || this == AV_FACEDET

    /** Visual-only `Q4AU` v1 containers (FaceDetector-small) intentionally store `sample_rate = 0`. */
    val requiresPositiveSampleRate: Boolean
        get() = this != AV_FACEDET

    val nativeSampleRateHz: Int
        get() = when (this) {
            COHERE_ASR2, TINYASR_AR, AV_CED_TINY, AV_CAMPP, AV_LRASD -> 16_000
            AV_FACEDET -> 0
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
    val hfRepoId: String = ModelCatalog.HF_V5_REPO_ID,
    val downloadUrl: String = "${
        if (hfRepoId.equals(ModelCatalog.HF_V4_LEGACY_REPO_ID, ignoreCase = true)) {
            ModelCatalog.HF_V4_LEGACY_BASE_URL
        } else {
            ModelCatalog.HF_V5_BASE_URL
        }
    }${remoteRelativePath.trim().trimStart('/').ifBlank { filename }}",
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
    val faceDetFile: File? = null,
    val lrasdFile: File? = null,
    val cedValid: Boolean = false,
    val camppValid: Boolean = false,
    val faceDetValid: Boolean = false,
    val lrasdValid: Boolean = false,
) {
    /** Minimum audio-only diarization readiness (`CAM++` required; `CED-Tiny` adds events + Speech-VAD). */
    val isDiarizationReady: Boolean
        get() = camppValid && camppFile != null

    /** Visual left/right active-speaker burst attribution readiness (`FaceDetector-small` + `LR-ASD`). */
    val isVisualAttributionReady: Boolean
        get() = faceDetValid && faceDetFile != null && lrasdValid && lrasdFile != null

    /** Complete 4-file `14.42 MiB` Audio-Visual Video Pack verified on disk. */
    val isCompletePackReady: Boolean
        get() = cedValid && camppValid && faceDetValid && lrasdValid &&
            cedFile != null && camppFile != null && faceDetFile != null && lrasdFile != null
}

data class InstalledTilawaPackStatus(
    val streamModelFile: File? = null,
    val verifierModelFile: File? = null,
    val referenceFile: File? = null,
    val streamValid: Boolean = false,
    val verifierValid: Boolean = false,
    val referenceValid: Boolean = false,
) {
    /** Complete 3-file Tilawa v3.2.0 LiteRT pack (`41.39 MiB`) SHA-256 verified on disk. */
    val isCompletePackReady: Boolean
        get() = streamValid && verifierValid && referenceValid &&
            streamModelFile != null && verifierModelFile != null && referenceFile != null
}

data class InstalledAudioPacksStatus(
    val asrPackFile: File? = null,
    val ttsPackFile: File? = null,
    val asrValid: Boolean = false,
    val ttsValid: Boolean = true, // Android native offline TextToSpeech (0 B download, 100% Sacred Quran bypass)
    val asrModelKind: AudioModelKind? = null,
    val ttsModelKind: AudioModelKind? = null,
    val ttsSampleRateHz: Int = 24_000,
    val smartTurnModelFile: File? = null,
    val smartTurnValid: Boolean = false,
    val avVideoPack: InstalledAvVideoPackStatus = InstalledAvVideoPackStatus(),
    val tilawaPack: InstalledTilawaPackStatus = InstalledTilawaPackStatus(),
    val cohereAsrPackFile: File? = null,
    val cohereAsrValid: Boolean = false,
    val tinyAsrPackFile: File? = null,
    val tinyAsrValid: Boolean = false,
)

/**
 * Harmony v5.0 Clean-License Offline Voice, AV-Video & Quran Hifz Pack (`MidhatN/Harmony-v5/voice/`, `~344.3 MiB`):
 * - **Voice Ears (ASR):** `CohereLabs/cohere-transcribe-2.0-nano` (`Apache-2.0`, `model_kind = 3`,
 *   `voice/cohere_transcribe_2_nano_q4q8.q4aud`, `294,189,952 B` / `280.56 MiB`, `-940 MiB` vs v4 2B)
 * - **Voice Mouth (TTS):** Android native offline `TextToSpeech` (`0 B` download, `0` license risk,
 *   `100%` Sacred Quran bypass)
 * - **Semantic Turn Detector (VAD/EOT):** `pipecat-ai/smart-turn-v3` (`BSD-2-Clause`, `Q4ST` v1,
 *   `voice/smart_turn_v32_i8.q4st`, `8,289,344 B` / `7.91 MiB`, FP32-source per-row I8 `#50` fix)
 * - **Audio-Visual Video Pack (`14.42 MiB`):** `CED-Tiny` (`Apache-2.0`) + `CAM++` (`Apache-2.0`) +
 *   `metrika-labs/FaceDetector-small` (`Apache-2.0`, 160K Google Open Images, ZERO WIDER FACE,
 *   `model_kind = 10`) + `LR-ASD` (`MIT`)
 * - **Quran Recitation & Hifz (`41.39 MiB`):** `yazinsai/tilawa v3.2.0` + `LiteRT 2.5.0` (`MIT` +
 *   Tanzil `CC-BY-3.0`)
 *
 * Preserves clean local BYOM compatibility for already-installed `Cohere Transcribe 2.0 2B` (`Apache-2.0`).
 */
object AudioModelCatalog {
    const val AUDIO_MODELS_SUBDIR: String = "models/audio"
    const val Q4AU_MAGIC: String = "Q4AU"
    const val Q4ST_MAGIC: String = "Q4ST"
    const val Q4AU_VERSION_1: Int = 1
    const val MIN_Q4AU_HEADER_BYTES: Int = 40

    // Harmony v5.0 official MidhatN/Harmony-v5 voice/ artifacts (verified commit 7a10270f)
    const val V5_COHERE_NANO_FILENAME: String = "cohere_transcribe_2_nano_q4q8.q4aud"
    const val V5_COHERE_NANO_RELPATH: String = "voice/cohere_transcribe_2_nano_q4q8.q4aud"
    const val COHERE_NANO_VERIFIED_SIZE_BYTES: Long = 294_189_952L
    const val COHERE_NANO_VERIFIED_SHA256: String =
        "9ecae1abe10dc36f623bed8d510c00c9d9cdde2d5e862e7585ee050844c1d392"

    // Optional local/BYOM Cohere 2B compatibility (Apache-2.0, never downloaded by default in v5.0)
    const val V4_COHERE_2B_FILENAME: String = "cohere_2b_uniform_q4_decq8.q4aud"
    const val V4_COHERE_2B_RELPATH: String = "voice/cohere_2b_uniform_q4_decq8.q4aud"
    const val V4_COHERE_2B_SIZE_BYTES: Long = 1_279_792_000L
    const val V4_COHERE_2B_SHA256: String =
        "e4727d504b5c17f153d132410b0fc3075344ec52cc9a9d6a0ab5dba26d6d215f"
    const val COHERE_2B_PRO_VERIFIED_SIZE_BYTES: Long = V4_COHERE_2B_SIZE_BYTES
    const val COHERE_2B_PRO_VERIFIED_SHA256: String = V4_COHERE_2B_SHA256

    const val SMART_TURN_V3_FILENAME: String = "smart_turn_v32_i8.q4st"
    const val V5_SMART_TURN_RELPATH: String = "voice/smart_turn_v32_i8.q4st"
    const val V4_SMART_TURN_RELPATH: String = V5_SMART_TURN_RELPATH
    const val V5_SMART_TURN_SIZE_BYTES: Long = 8_289_344L
    const val V4_SMART_TURN_SIZE_BYTES: Long = V5_SMART_TURN_SIZE_BYTES
    const val V5_SMART_TURN_SHA256: String =
        "d39a355175913171b0e1de5438c249aaa33051437b763429b43668256bfe0024"
    const val V4_SMART_TURN_SHA256: String = V5_SMART_TURN_SHA256
    const val LEGACY_SMART_TURN_V3_FILENAME: String = "smart_turn_v3.q4st"

    // Harmony v5.0 Pure-C11 Audio-Visual Video Understanding Pack (14.42 MiB, 100% Apache-2.0/MIT)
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

    // Apache-2.0 metrika-labs/FaceDetector-small (160K Google Open Images, ZERO WIDER FACE, model_kind=10)
    const val V5_AV_FACEDET_FILENAME: String = "facedet_metrika_small_q8.q4aud"
    const val V5_AV_FACEDET_RELPATH: String = "voice/facedet_metrika_small_q8.q4aud"
    const val V5_AV_FACEDET_SIZE_BYTES: Long = 108_544L
    const val V5_AV_FACEDET_SHA256: String =
        "4f31e02511978cbe30480c56fe5ca6f7e98ed34f5334010f69d312b9d3c2b182"

    const val V41_AV_LRASD_FILENAME: String = "lrasd_q8.q4aud"
    const val V41_AV_LRASD_RELPATH: String = "voice/lrasd_q8.q4aud"
    const val V41_AV_LRASD_SIZE_BYTES: Long = 934_656L
    const val V41_AV_LRASD_SHA256: String =
        "4ca04a4be659a91ec94b618db142a1e00661365fd8e27c8607e441938a50f7a3"

    /** Exact total byte size of the 4-file v5.0 Audio-Visual Video Pack (`15,116,608 B` / `14.42 MiB`). */
    const val AV_VIDEO_PACK_TOTAL_BYTES: Long =
        V41_AV_CED_TINY_SIZE_BYTES +
            V41_AV_CAMPP_SIZE_BYTES +
            V5_AV_FACEDET_SIZE_BYTES +
            V41_AV_LRASD_SIZE_BYTES

    // Harmony v5.0 Live Offline Quran Recitation & Hifz Pack (Tilawa v3.2.0 + LiteRT 2.5.0, MIT + CC-BY-3.0)
    const val V42_TILAWA_STREAM_FILENAME: String = "tilawa_v6_stream_int8.tflite"
    const val V42_TILAWA_STREAM_RELPATH: String = "voice/tilawa_v6_stream_int8.tflite"
    const val V42_TILAWA_STREAM_SIZE_BYTES: Long = 25_249_016L
    const val V42_TILAWA_STREAM_SHA256: String =
        "71ff0407482452babb535259f5c0c28eec0a4103c024a56ebcba5f0e00919f6e"

    const val V42_TILAWA_VERIFIER_FILENAME: String = "tilawa_v6_verifier_multi_int8.tflite"
    const val V42_TILAWA_VERIFIER_RELPATH: String = "voice/tilawa_v6_verifier_multi_int8.tflite"
    const val V42_TILAWA_VERIFIER_SIZE_BYTES: Long = 15_874_984L
    const val V42_TILAWA_VERIFIER_SHA256: String =
        "893fd982fe8cc3c34fb8059c333b11179f95c60c2720597662d7d250cebdcf2e"

    const val V42_TILAWA_REF_FILENAME: String = "tilawa_ref_v6_45.json"
    const val V42_TILAWA_REF_RELPATH: String = "voice/tilawa_ref_v6_45.json"
    const val V42_TILAWA_REF_SIZE_BYTES: Long = 2_274_422L
    const val V42_TILAWA_REF_SHA256: String =
        "09d628ac59dde4dd5f2c6cb159a3019f1ac95761c012d2eea347991aadc8ee08"

    /** Exact total byte size of the 3-file Tilawa v3.2.0 LiteRT Quran Hifz Pack (`43,398,422 B` / `41.39 MiB`). */
    const val TILAWA_PACK_TOTAL_BYTES: Long =
        V42_TILAWA_STREAM_SIZE_BYTES +
            V42_TILAWA_VERIFIER_SIZE_BYTES +
            V42_TILAWA_REF_SIZE_BYTES

    const val BYOM_COHERE_2B_FILENAME: String = "cohere_transcribe_2_2b_q4q8.q4aud"
    const val BYOM_COHERE_CUSTOM_FILENAME: String = "cohere_transcribe_2_byom.q4aud"
    const val BYOM_TINYASR_CUSTOM_FILENAME: String = "tinyasr_ar_byom.q4aud"

    // Harmony v5.0 ultra-light 12-dialect Arabic ASR (TelegramMessenger/TinyASR, Apache-2.0, model_kind=11)
    // Verified #4286/#4289/#4291 (MidhatN/Harmony-v5 commit 380ec564)
    const val V5_TINYASR_AR_FILENAME: String = "tinyasr_ar_q8.q4aud"
    const val V5_TINYASR_AR_RELPATH: String = "voice/tinyasr_ar_q8.q4aud"
    const val TINYASR_AR_VERIFIED_SIZE_BYTES: Long = 40_670_400L
    const val TINYASR_AR_VERIFIED_SHA256: String =
        "82709271297838fc9b1399d75550b746c3b8d92e23a7f9e59178a3caf5559347"

    val ACCEPTED_ASR_KINDS: Set<AudioModelKind> = setOf(
        AudioModelKind.COHERE_ASR2,
        AudioModelKind.TINYASR_AR,
    )

    val ACCEPTED_TTS_KINDS: Set<AudioModelKind> = emptySet()

    /**
     * Harmony v5.0 Flagship Voice Ears: `CohereLabs/cohere-transcribe-2.0-nano` (`Apache-2.0`,
     * `model_kind = 3`, `voice/cohere_transcribe_2_nano_q4q8.q4aud`, `294,189,952 B` / `280.56 MiB`).
     */
    val COHERE_TRANSCRIBE_2_NANO_PACK = AudioModelPack(
        id = "cohere_transcribe_2_nano_q4aud",
        kind = AudioModelKind.COHERE_ASR2,
        displayName = "Voice Ears: Cohere Transcribe 2.0 Nano (281 MiB · Apache-2.0)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        filename = V5_COHERE_NANO_FILENAME,
        sizeBytes = COHERE_NANO_VERIFIED_SIZE_BYTES,
        expectedSha256 = COHERE_NANO_VERIFIED_SHA256,
        sampleRateHz = 16_000,
        supportsArabic = true,
        supportsEnglish = true,
        supportsTashkeel = true,
        description = "100% offline 14-language bilingual ASR (Arabic, English & code-switching; Cohere Transcribe 2.0 Nano Q4/Q8, Apache-2.0, 280.56 MiB verified, 8 GB RAM friendly).",
        remoteRelativePath = V5_COHERE_NANO_RELPATH,
        hfRepoId = ModelCatalog.HF_V5_REPO_ID,
        recommended = true,
    )

    /**
     * Optional local/BYOM compatibility descriptor for `CohereLabs/cohere-transcribe-2.0` (`2B`,
     * `Apache-2.0`, `model_kind = 3`, `1.19 GiB`) if already installed on-device.
     */
    val COHERE_TRANSCRIBE_2_2B_V4_PACK = AudioModelPack(
        id = "cohere_2b_uniform_q4_decq8",
        kind = AudioModelKind.COHERE_ASR2,
        displayName = "Voice Ears: Cohere Transcribe 2.0 (2B · Local BYOM Compat)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        filename = V4_COHERE_2B_FILENAME,
        sizeBytes = V4_COHERE_2B_SIZE_BYTES,
        expectedSha256 = V4_COHERE_2B_SHA256,
        sampleRateHz = 16_000,
        supportsArabic = true,
        supportsEnglish = true,
        supportsTashkeel = true,
        description = "Optional local BYOM 14-language bilingual ASR (Cohere Transcribe 2.0 2B Q4/Q8, Apache-2.0, 1,220.5 MiB).",
        remoteRelativePath = V4_COHERE_2B_RELPATH,
        hfRepoId = ModelCatalog.HF_V4_LEGACY_REPO_ID,
        recommended = false,
        minRamMib = 12_288,
    )

    /**
     * Harmony v5.0 Semantic End-of-Turn Detector (`pipecat-ai/smart-turn-v3`, `BSD-2-Clause`,
     * `Q4ST` v1, `voice/smart_turn_v32_i8.q4st`, `8,289,344 B` / `7.91 MiB`, FP32-source `I8_PER_ROW`
     * + C11 per-64 dynamic activation quant addressing `#50`).
     */
    val SMART_TURN_V32_ARTIFACT = ModelArtifact(
        id = "smart_turn_v32_i8",
        name = "Smart Turn v3.2 Semantic Turn Detector (7.9 MiB · BSD-2-Clause)",
        filename = SMART_TURN_V3_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V5_SMART_TURN_SIZE_BYTES,
        sha256 = V5_SMART_TURN_SHA256,
        description = "100% offline pure-C11 semantic end-of-turn detector (pipecat-ai/smart-turn-v3, BSD-2-Clause, 7.91 MiB verified, #50 accuracy fix) preventing mid-thought cut-offs during Full-Duplex Voice.",
        required = false,
        recommended = false,
        generation = ModelGeneration.V50,
        remoteRelativePath = V5_SMART_TURN_RELPATH,
        hfRepoId = ModelCatalog.HF_V5_REPO_ID,
    )

    /** Compatibility alias pointing to Cohere Transcribe 2.0 2B local/BYOM compat pack. */
    val COHERE_TRANSCRIBE_2_2B_PRO_PACK: AudioModelPack = COHERE_TRANSCRIBE_2_2B_V4_PACK

    val DEFAULT_ASR_PACK: AudioModelPack = COHERE_TRANSCRIBE_2_NANO_PACK

    /**
     * Harmony v5.0 Audio-Visual Video Pack (4 `Q4AU v1` files, `15,116,608 B` / `14.42 MiB`,
     * 100% Apache-2.0 / MIT — ZERO WIDER FACE) transparently bundled inside Option 2.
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
        description = "100% offline speaker embedding & spectral diarization model (3D-Speaker CAM++ VoxCeleb2, Apache-2.0, Q4AU v1 model_kind=7).",
        required = false,
        recommended = false,
        generation = ModelGeneration.V8,
        remoteRelativePath = V41_AV_CAMPP_RELPATH,
    )

    val V5_AV_FACEDET_ARTIFACT = ModelArtifact(
        id = "av_facedet_metrika_small_q8",
        name = "Audio-Visual Face Detector: FaceDetector-small Q8 (106 KiB · Apache-2.0)",
        filename = V5_AV_FACEDET_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V5_AV_FACEDET_SIZE_BYTES,
        sha256 = V5_AV_FACEDET_SHA256,
        description = "100% offline face detector for active-speaker localization (metrika-labs/FaceDetector-small, Apache-2.0, 160K Google Open Images, zero WIDER FACE, Q4AU v1 model_kind=10).",
        required = false,
        recommended = false,
        generation = ModelGeneration.V50,
        remoteRelativePath = V5_AV_FACEDET_RELPATH,
        hfRepoId = ModelCatalog.HF_V5_REPO_ID,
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

    /** The 4 verified `Q4AU v1` Audio-Visual Video Pack artifacts (`15,116,608 B` / `14.42 MiB`). */
    val AV_VIDEO_PACK_ARTIFACTS: List<ModelArtifact> = listOf(
        V41_AV_CED_TINY_ARTIFACT,
        V41_AV_CAMPP_ARTIFACT,
        V5_AV_FACEDET_ARTIFACT,
        V41_AV_LRASD_ARTIFACT,
    )

    /**
     * Harmony v5.0 Live Offline Quran Recitation & Hifz Pack (`Tilawa v3.2.0` + `LiteRT 2.5.0`,
     * `43,398,422 B` / `41.39 MiB`, MIT + Tanzil CC-BY-3.0) transparently bundled inside Option 2.
     */
    val V42_TILAWA_STREAM_ARTIFACT = ModelArtifact(
        id = "tilawa_v6_stream_int8",
        name = "Quran Hifz Streamer: Tilawa v6 Zipformer2 INT8 (24.1 MiB · MIT)",
        filename = V42_TILAWA_STREAM_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V42_TILAWA_STREAM_SIZE_BYTES,
        sha256 = V42_TILAWA_STREAM_SHA256,
        description = "100% offline streaming Quran recitation tracker (yazinsai/tilawa v3.2.0 / Abdelkareem/tilawa-v6-litert, MIT, LiteRT 2.5.0 XNNPACK INT8).",
        required = false,
        recommended = false,
        generation = ModelGeneration.V50,
        remoteRelativePath = V42_TILAWA_STREAM_RELPATH,
        hfRepoId = ModelCatalog.HF_V5_REPO_ID,
    )

    val V42_TILAWA_VERIFIER_ARTIFACT = ModelArtifact(
        id = "tilawa_v6_verifier_multi_int8",
        name = "Quran Hifz Verifier: Tilawa v6 Multi-Bucket INT8 (15.1 MiB · MIT)",
        filename = V42_TILAWA_VERIFIER_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V42_TILAWA_VERIFIER_SIZE_BYTES,
        sha256 = V42_TILAWA_VERIFIER_SHA256,
        description = "100% offline Quran memorization & optional Tajweed verifier (yazinsai/tilawa v3.2.0, MIT, LiteRT 2.5.0 INT8).",
        required = false,
        recommended = false,
        generation = ModelGeneration.V50,
        remoteRelativePath = V42_TILAWA_VERIFIER_RELPATH,
        hfRepoId = ModelCatalog.HF_V5_REPO_ID,
    )

    val V42_TILAWA_REF_ARTIFACT = ModelArtifact(
        id = "tilawa_ref_v6_45",
        name = "Quran Hifz Reference: Hafs 45-Phoneme Table (2.2 MiB · MIT + CC-BY-3.0)",
        filename = V42_TILAWA_REF_FILENAME,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = V42_TILAWA_REF_SIZE_BYTES,
        sha256 = V42_TILAWA_REF_SHA256,
        description = "Packed canonical Hafs Uthmani word & 45-phoneme alignment reference table (yazinsai/tilawa v3.2.0 MIT + Tanzil CC-BY-3.0).",
        required = false,
        recommended = false,
        generation = ModelGeneration.V50,
        remoteRelativePath = V42_TILAWA_REF_RELPATH,
        hfRepoId = ModelCatalog.HF_V5_REPO_ID,
    )

    /** The 3 verified Tilawa v3.2.0 LiteRT Quran Hifz artifacts (`43,398,422 B` / `41.39 MiB`). */
    val TILAWA_PACK_ARTIFACTS: List<ModelArtifact> = listOf(
        V42_TILAWA_STREAM_ARTIFACT,
        V42_TILAWA_VERIFIER_ARTIFACT,
        V42_TILAWA_REF_ARTIFACT,
    )

    /**
     * Harmony v5.0 Ultra-Light 12-Dialect Arabic ASR: `TelegramMessenger/TinyASR` (`Apache-2.0`,
     * `model_kind = 11`, `voice/tinyasr_ar_q8.q4aud`, `40,670,400 B` / `38.79 MiB`).
     */
    val TINYASR_AR_PACK = AudioModelPack(
        id = "tinyasr_ar_q8_q4aud",
        kind = AudioModelKind.TINYASR_AR,
        displayName = "Voice Ears: TinyASR 12-Dialect Arabic (38.8 MiB · Apache-2.0)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        filename = V5_TINYASR_AR_FILENAME,
        sizeBytes = TINYASR_AR_VERIFIED_SIZE_BYTES,
        expectedSha256 = TINYASR_AR_VERIFIED_SHA256,
        sampleRateHz = 16_000,
        supportsArabic = true,
        supportsEnglish = false,
        supportsTashkeel = false,
        description = "100% offline ultra-light 12-dialect Arabic ASR (TelegramMessenger/TinyASR Zipformer2-TDT, Apache-2.0, 38.79 MiB verified, ~125 MiB peak RSS).",
        remoteRelativePath = V5_TINYASR_AR_RELPATH,
        hfRepoId = ModelCatalog.HF_V5_REPO_ID,
        recommended = true,
    )

    val TINYASR_AR_ARTIFACT = ModelArtifact(
        id = TINYASR_AR_PACK.id,
        name = TINYASR_AR_PACK.displayName,
        filename = TINYASR_AR_PACK.filename,
        role = ModelRole.AUDIO_PACK,
        sizeBytes = TINYASR_AR_PACK.sizeBytes,
        sha256 = TINYASR_AR_PACK.expectedSha256,
        description = TINYASR_AR_PACK.description,
        required = false,
        recommended = false,
        generation = ModelGeneration.V50,
        remoteRelativePath = TINYASR_AR_PACK.remoteRelativePath,
        hfRepoId = TINYASR_AR_PACK.hfRepoId,
    )

    /**
     * Combined size of Option 2 (Voice, AV-Video & Quran Hifz Pack):
     * `294,189,952 + 40,670,400 + 8,289,344 + 15,116,608 + 43,398,422 = 401,664,726 B` (`~383.06 MiB`, `-960+ MiB` vs v4.2.2!).
     */
    val DEFAULT_VOICE_BUNDLE_TOTAL_BYTES: Long =
        COHERE_TRANSCRIBE_2_NANO_PACK.sizeBytes +
            TINYASR_AR_PACK.sizeBytes +
            SMART_TURN_V32_ARTIFACT.sizeBytes +
            AV_VIDEO_PACK_TOTAL_BYTES +
            TILAWA_PACK_TOTAL_BYTES

    /**
     * Official v5.0 flagship `.q4aud` Voice Pack (`Cohere Transcribe 2.0 Nano` ASR, Apache-2.0).
     * Voice Mouth uses Android native offline `TextToSpeech` (`0 B`, `100%` Sacred Quran bypass).
     */
    val OFFICIAL_PACKS: List<AudioModelPack> = listOf(
        COHERE_TRANSCRIBE_2_NANO_PACK,
    )

    /**
     * Complete 10-file Option 2 (Voice, AV-Video & Quran Hifz Pack, `383.06 MiB`, 100% Apache-2.0/MIT/BSD/CC-BY-3.0)
     * downloaded atomically under one button (keeping `HarmonyPackCatalog.USER_VISIBLE_PACKS.size == 3`):
     * - `Cohere Transcribe 2.0 Nano` (bilingual EN/AR ASR) + `TinyASR` (38.8 MiB 12-dialect AR ASR) + `Smart Turn v3.2 #50` (EoT)
     * - `CED-Tiny` + `CAM++` + `FaceDetector-small` + `LR-ASD` (`14.42 MiB` Audio-Visual Video Pack)
     * - `Tilawa v3.2.0` stream + verifier + `ref-v6-45` (`41.39 MiB` Live Offline Quran Hifz)
     */
    val VOICE_PACK_ARTIFACTS: List<ModelArtifact> = listOf(
        ModelArtifact(
            id = COHERE_TRANSCRIBE_2_NANO_PACK.id,
            name = COHERE_TRANSCRIBE_2_NANO_PACK.displayName,
            filename = COHERE_TRANSCRIBE_2_NANO_PACK.filename,
            role = ModelRole.AUDIO_PACK,
            sizeBytes = COHERE_TRANSCRIBE_2_NANO_PACK.sizeBytes,
            sha256 = COHERE_TRANSCRIBE_2_NANO_PACK.expectedSha256,
            description = COHERE_TRANSCRIBE_2_NANO_PACK.description,
            required = false,
            recommended = false,
            generation = ModelGeneration.V50,
            remoteRelativePath = COHERE_TRANSCRIBE_2_NANO_PACK.remoteRelativePath,
            hfRepoId = COHERE_TRANSCRIBE_2_NANO_PACK.hfRepoId,
        ),
        TINYASR_AR_ARTIFACT,
        SMART_TURN_V32_ARTIFACT,
    ) + AV_VIDEO_PACK_ARTIFACTS + TILAWA_PACK_ARTIFACTS

    /** No separate sub-pack picker in v5.0 — Cohere 2.0 Nano + TinyASR ship together inside Option 2! */
    val PRO_OPTIONAL_PACKS: List<AudioModelPack> = emptyList()

    /** All known clean-license audio packs (v5 official Nano + TinyASR AR, followed by optional local BYOM 2B). */
    val ALL_KNOWN_PACKS: List<AudioModelPack> = listOf(
        COHERE_TRANSCRIBE_2_NANO_PACK,
        TINYASR_AR_PACK,
        COHERE_TRANSCRIBE_2_2B_V4_PACK,
    )

    fun audioModelsDir(context: Context): File = File(context.noBackupFilesDir, AUDIO_MODELS_SUBDIR)

    fun audioModelsDir(rootDir: File): File = File(rootDir, AUDIO_MODELS_SUBDIR)

    fun findById(packId: String): AudioModelPack? =
        ALL_KNOWN_PACKS.firstOrNull { it.id.equals(packId.trim(), ignoreCase = true) }

    fun findByKindOrNull(kind: AudioModelKind): AudioModelPack? =
        ALL_KNOWN_PACKS.firstOrNull { it.kind == kind }

    fun findByKind(kind: AudioModelKind): AudioModelPack =
        findByKindOrNull(kind) ?: DEFAULT_ASR_PACK

    /** Strict Harmony v5.0 License Firewall: strictly Apache-2.0 / MIT / BSD / CC-BY-3.0 ONLY. */
    fun isPlayCommercialAllowed(pack: AudioModelPack): Boolean =
        pack.commercialAllowed &&
            (pack.licenseSpdx.contains("Apache-2.0", ignoreCase = true) ||
                pack.licenseSpdx.contains("MIT", ignoreCase = true) ||
                pack.licenseSpdx.contains("BSD-2-Clause", ignoreCase = true) ||
                pack.licenseSpdx.contains("BSD-3-Clause", ignoreCase = true) ||
                pack.licenseSpdx.contains("CC-BY-3.0", ignoreCase = true))

    /**
     * Validates an ASR `.q4aud` pack (`model_kind = 3` `COHERE_ASR2`: default Nano or optional BYOM 2B).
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
     * Harmony v5.0 removes all neural `.q4aud` TTS packs in favor of Android native offline
     * `TextToSpeech`; any legacy `.q4aud` TTS file fails closed here.
     */
    fun validateTtsPackFile(
        file: File,
        expectedSha256Override: String = "",
    ): AudioPackValidationResult = AudioPackValidationResult(
        valid = false,
        file = file,
        error = "Legacy neural TTS .q4aud packs are removed in Harmony v5.0 (uses Android native offline TextToSpeech)",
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
     * official filename's pinned SHA-256 is non-blank.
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
            else -> actualKind == expectedKind
        }
        if (!kindCompatible || actualKind == null) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                header = header,
                error = "Q4AU model_kind mismatch: expected ${expectedKind.wire}, got ${actualKind?.wire ?: "unknown/disallowed"}",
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
     * Inspects `audioDir` for installed ASR `.q4aud` packs, Smart Turn v3.2 `.q4st`, AV-Video packs,
     * and Tilawa v3.2.0 LiteRT Quran Hifz packs.
     * - ASR default priority (`preferPro2BAsr = false`): prefers default `Cohere 2.0 Nano`
     *   (`280.56 MiB`, safe on 8 GB phones) before optional local BYOM `Cohere 2B`.
     * - TTS: Android native offline `TextToSpeech` is always available (`ttsValid = true`, `0 B` pack).
     */
    fun inspectInstalledPacks(
        audioDir: File,
        preferPro2BAsr: Boolean = false,
        preferredAsrEngine: com.harmony.qwen4.data.OfflineAsrEnginePreference =
            com.harmony.qwen4.data.OfflineAsrEnginePreference.AUTO,
    ): InstalledAudioPacksStatus {
        val extraQ4audFiles = audioDir.listFiles { f ->
            f.isFile && f.name.endsWith(".q4aud", ignoreCase = true)
        }?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()

        val cohereCandidates = if (preferPro2BAsr) {
            linkedSetOf(
                File(audioDir, V4_COHERE_2B_FILENAME),
                File(audioDir, BYOM_COHERE_2B_FILENAME),
                File(audioDir, COHERE_TRANSCRIBE_2_NANO_PACK.filename),
                File(audioDir, BYOM_COHERE_CUSTOM_FILENAME),
            )
        } else {
            linkedSetOf(
                File(audioDir, COHERE_TRANSCRIBE_2_NANO_PACK.filename),
                File(audioDir, V4_COHERE_2B_FILENAME),
                File(audioDir, BYOM_COHERE_2B_FILENAME),
                File(audioDir, BYOM_COHERE_CUSTOM_FILENAME),
            )
        }.apply { addAll(extraQ4audFiles) }

        val tinyAsrCandidates = linkedSetOf(
            File(audioDir, V5_TINYASR_AR_FILENAME),
            File(audioDir, BYOM_TINYASR_CUSTOM_FILENAME),
        ).apply { addAll(extraQ4audFiles) }

        var cohereFile: File? = null
        for (candidate in cohereCandidates) {
            if (!candidate.isFile) continue
            val res = validatePackFile(candidate, AudioModelKind.COHERE_ASR2)
            if (res.valid && res.header?.modelKind == AudioModelKind.COHERE_ASR2) {
                cohereFile = candidate
                break
            }
        }

        var tinyAsrFile: File? = null
        for (candidate in tinyAsrCandidates) {
            if (!candidate.isFile) continue
            val res = validatePackFile(candidate, AudioModelKind.TINYASR_AR)
            if (res.valid && res.header?.modelKind == AudioModelKind.TINYASR_AR) {
                tinyAsrFile = candidate
                break
            }
        }

        val (chosenAsr, chosenAsrKind) = when (preferredAsrEngine) {
            com.harmony.qwen4.data.OfflineAsrEnginePreference.TINYASR_AR -> when {
                tinyAsrFile != null -> tinyAsrFile to AudioModelKind.TINYASR_AR
                cohereFile != null -> cohereFile to AudioModelKind.COHERE_ASR2
                else -> null to null
            }
            com.harmony.qwen4.data.OfflineAsrEnginePreference.COHERE_NANO,
            com.harmony.qwen4.data.OfflineAsrEnginePreference.AUTO,
            -> when {
                cohereFile != null -> cohereFile to AudioModelKind.COHERE_ASR2
                tinyAsrFile != null -> tinyAsrFile to AudioModelKind.TINYASR_AR
                else -> null to null
            }
        }

        val smartTurnFile = findValidSmartTurnModel(audioDir)
        val avVideoPack = inspectInstalledAvVideoPack(audioDir)
        val tilawaPack = inspectInstalledTilawaPack(audioDir)

        return InstalledAudioPacksStatus(
            asrPackFile = chosenAsr,
            ttsPackFile = null,
            asrValid = chosenAsr != null,
            ttsValid = true,
            asrModelKind = chosenAsrKind,
            ttsModelKind = null,
            ttsSampleRateHz = 24_000,
            smartTurnModelFile = smartTurnFile,
            smartTurnValid = smartTurnFile != null,
            avVideoPack = avVideoPack,
            tilawaPack = tilawaPack,
            cohereAsrPackFile = cohereFile,
            cohereAsrValid = cohereFile != null,
            tinyAsrPackFile = tinyAsrFile,
            tinyAsrValid = tinyAsrFile != null,
        )
    }

    /**
     * Validates one of the 4 v5.0 Audio-Visual Video Pack `.q4aud` files (`model_kind = 6, 7, 9, 10`),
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
     * Inspects [audioDir] for the 4 verified v5.0 Audio-Visual Video Pack `.q4aud` artifacts
     * (`ced_tiny_q8.q4aud`, `campp_voxceleb_q8.q4aud`, `facedet_metrika_small_q8.q4aud`, `lrasd_q8.q4aud`).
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
        val faceDet = verifyOfficial(V5_AV_FACEDET_FILENAME, AudioModelKind.AV_FACEDET)
        val lrasd = verifyOfficial(V41_AV_LRASD_FILENAME, AudioModelKind.AV_LRASD)
        return InstalledAvVideoPackStatus(
            cedFile = ced,
            camppFile = campp,
            faceDetFile = faceDet,
            lrasdFile = lrasd,
            cedValid = ced != null,
            camppValid = campp != null,
            faceDetValid = faceDet != null,
            lrasdValid = lrasd != null,
        )
    }

    /**
     * Fail-closed validator for Tilawa v3.2.0 LiteRT `.tflite` model binaries (`TFL3` magic at bytes
     * `4..7`, exact size, and pinned SHA-256).
     */
    fun validateTilawaBinaryFile(
        file: File,
        expectedSizeBytes: Long,
        expectedSha256: String,
    ): AudioPackValidationResult {
        if (!file.isFile || file.length() != expectedSizeBytes) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                error = "Tilawa LiteRT model missing or size mismatch (${file.name}: ${file.length()} != $expectedSizeBytes)",
            )
        }
        val head = ByteArray(8)
        val read = runCatching { FileInputStream(file).use { it.read(head) } }.getOrDefault(0)
        if (read < 8 || String(head, 4, 4, Charsets.US_ASCII) != "TFL3") {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                error = "Invalid TFL3 FlatBuffer magic in ${file.name}",
            )
        }
        val observed = computeFileSha256Cached(file)
        if (!observed.equals(expectedSha256.trim(), ignoreCase = true)) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                observedSha256 = observed,
                error = "SHA-256 mismatch for ${file.name}",
            )
        }
        return AudioPackValidationResult(valid = true, file = file, observedSha256 = observed)
    }

    /**
     * Fail-closed validator for Tilawa v3.2.0 packed Hafs reference `tilawa_ref_v6_45.json`
     * (exact size + pinned SHA-256 + JSON `{` header).
     */
    fun validateTilawaReferenceFile(file: File): AudioPackValidationResult {
        if (!file.isFile || file.length() != V42_TILAWA_REF_SIZE_BYTES) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                error = "Tilawa ref-v6-45 missing or size mismatch (${file.name})",
            )
        }
        val head = ByteArray(16)
        val read = runCatching { FileInputStream(file).use { it.read(head) } }.getOrDefault(0)
        if (read <= 0 || !HarmonyBinaryValidator.hasValidJsonHeader(head.copyOf(read))) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                error = "Invalid JSON header in ${file.name}",
            )
        }
        val observed = computeFileSha256Cached(file)
        if (!observed.equals(V42_TILAWA_REF_SHA256, ignoreCase = true)) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                observedSha256 = observed,
                error = "SHA-256 mismatch for ${file.name}",
            )
        }
        return AudioPackValidationResult(valid = true, file = file, observedSha256 = observed)
    }

    /**
     * Inspects [audioDir] for the 3 verified Tilawa v3.2.0 LiteRT Quran Hifz files
     * (`tilawa_v6_stream_int8.tflite`, `tilawa_v6_verifier_multi_int8.tflite`, `tilawa_ref_v6_45.json`).
     */
    fun inspectInstalledTilawaPack(audioDir: File): InstalledTilawaPackStatus {
        if (!audioDir.isDirectory) return InstalledTilawaPackStatus()
        val stream = File(audioDir, V42_TILAWA_STREAM_FILENAME).takeIf {
            validateTilawaBinaryFile(it, V42_TILAWA_STREAM_SIZE_BYTES, V42_TILAWA_STREAM_SHA256).valid
        }
        val verifier = File(audioDir, V42_TILAWA_VERIFIER_FILENAME).takeIf {
            validateTilawaBinaryFile(it, V42_TILAWA_VERIFIER_SIZE_BYTES, V42_TILAWA_VERIFIER_SHA256).valid
        }
        val ref = File(audioDir, V42_TILAWA_REF_FILENAME).takeIf {
            validateTilawaReferenceFile(it).valid
        }
        return InstalledTilawaPackStatus(
            streamModelFile = stream,
            verifierModelFile = verifier,
            referenceFile = ref,
            streamValid = stream != null,
            verifierValid = verifier != null,
            referenceValid = ref != null,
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
