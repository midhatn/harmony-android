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
    SUPERTONIC3_TTS(5, "supertonic3_tts");

    val isAsr: Boolean
        get() = this == COHERE_ASR2 || this == QWEN3_ASR_06B

    val isTts: Boolean
        get() = this == AUDAR_TTS_NEUCODEC || this == SILMA_TTS_V1_VOCOS || this == SUPERTONIC3_TTS

    val nativeSampleRateHz: Int
        get() = when (this) {
            SUPERTONIC3_TTS -> 44_100
            AUDAR_TTS_NEUCODEC, SILMA_TTS_V1_VOCOS -> 24_000
            COHERE_ASR2, QWEN3_ASR_06B -> 16_000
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
    val downloadUrl: String = "${BuildConfig.HF_BASE_URL}$filename",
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
) {
    val isSupertonic3Tts: Boolean
        get() = ttsValid && ttsModelKind == AudioModelKind.SUPERTONIC3_TTS
}

/**
 * Single clean, 12 GB-RAM-safe flagship bilingual EN/AR offline Voice Bundle:
 * - **Voice Ears:** `Cohere Transcribe 2.0 Nano` (`456M`, `Apache-2.0`, `model_kind = 3`,
 *   verified `294,189,952 B` / `280.6 MiB`, pinned SHA-256)
 * - **Voice Mouth:** `Audar-TTS-V1-Flash + NeuCodec` (`AudarAI Open License v1.0` + `Apache-2.0`,
 *   `model_kind = 4`, verified `788,900,352 B` / `752.4 MiB` near-lossless `Q8_0`, `45.26 dB` mean
 *   SQNR, pinned SHA-256, Arabic MSA + Gulf/Saudi/Emirati/Egyptian/Levantine dialects + English +
 *   EN↔AR code-switching, 6 built-in synthetic voices)
 *
 * The `Q4AU` v1 validator also seamlessly accepts:
 * - ASR: BYOM `Cohere Transcribe 2.0 2B` (`model_kind = 3`) & legacy `Qwen3-ASR` (`model_kind = 1`).
 * - TTS: ultra-compact `SILMA TTS v1 + Vocos 24 kHz` (`model_kind = 2`, `~165 MB`) fallback.
 */
object AudioModelCatalog {
    const val AUDIO_MODELS_SUBDIR: String = "models/audio"
    const val Q4AU_MAGIC: String = "Q4AU"
    const val Q4ST_MAGIC: String = "Q4ST"
    const val Q4AU_VERSION_1: Int = 1
    const val MIN_Q4AU_HEADER_BYTES: Int = 40
    const val SUPERTONIC3_SAMPLE_RATE_HZ: Int = 44_100
    const val BYOM_SUPERTONIC3_FILENAME: String = "supertonic3_q8.q4aud"
    const val BYOM_SUPERTONIC3_Q4_FILENAME: String = "supertonic3_q4.q4aud"
    const val SMART_TURN_V3_FILENAME: String = "smart_turn_v3.q4st"

    const val AUDARAI_OPEN_LICENSE_V1_URL: String = "https://www.audarai.com/license/audarai-open-license-v1.0/"
    const val COHERE_NANO_VERIFIED_SIZE_BYTES: Long = 294_189_952L
    const val COHERE_NANO_VERIFIED_SHA256: String =
        "9ecae1abe10dc36f623bed8d510c00c9d9cdde2d5e862e7585ee050844c1d392"
    const val AUDAR_Q8_VERIFIED_SIZE_BYTES: Long = 788_900_352L
    const val AUDAR_Q8_VERIFIED_SHA256: String =
        "32f378913fdeeee71f7f723327ba318abd6244245449f2bc068001b2105e225b"
    const val SILMA_TTS_VERIFIED_SIZE_BYTES: Long = 186_738_368L
    const val SILMA_TTS_VERIFIED_SHA256: String =
        "ab2b7ca20c1c9f87be7bc93207c020681da60b7f9ab040974967cfbd1430879a"
    const val COHERE_2B_PRO_VERIFIED_SIZE_BYTES: Long = 1_279_792_000L
    const val COHERE_2B_PRO_VERIFIED_SHA256: String =
        "11f683dd2189843aeeb5f0c9e5782bc9e47e8a2143d1e4c503a085cbefd1f48f"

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
     * Default 12 GB-RAM-safe Voice Ears: `CohereLabs/cohere-transcribe-2.0-nano` (`456M`,
     * `Apache-2.0`, `model_kind = 3`, exact verified `294,189,952 B` = `280.6 MiB` `.q4aud`):
     * 14 languages including Arabic + English (`4.35%` FLEURS Arabic WER — `4.1x` better than
     * `Qwen3-ASR-0.6B`'s `17.99%` — and `0.61%` silence hallucination; `16 kHz`, `128` Mel bins).
     */
    val COHERE_TRANSCRIBE_2_NANO_PACK = AudioModelPack(
        id = "cohere_transcribe_2_nano_q4aud",
        kind = AudioModelKind.COHERE_ASR2,
        displayName = "Voice Ears: Cohere Transcribe 2.0 Nano (281 MiB)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        filename = "cohere_transcribe_2_nano_q4q8.q4aud",
        sizeBytes = COHERE_NANO_VERIFIED_SIZE_BYTES,
        expectedSha256 = COHERE_NANO_VERIFIED_SHA256,
        sampleRateHz = 16_000,
        supportsArabic = true,
        supportsEnglish = true,
        supportsTashkeel = true,
        description = "100% offline 14-language speech-to-text (Arabic, English & code-switching; 4.35% FLEURS Arabic WER, 0.61% silence hallucination, Apache-2.0, 280.6 MiB verified). 16 GB users can also drop in Cohere Transcribe 2.0 2B (.q4aud) via BYOM on the same engine.",
    )

    /**
     * Flagship Near-Lossless Studio `Q8_0` Voice Mouth: `audarai/Audar-TTS-V1-Flash`
     * (`AudarAI Open License v1.0`) + `neuphonic/neucodec` (`Apache-2.0`, `model_kind = 4`,
     * exact verified `788,900,352 B` = `752.4 MiB` `.q4aud`, `45.26 dB` mean SQNR, `1.70x` smaller
     * than upstream `Audar-Q8_0.gguf + NeuCodec = 1.34 GB`, faster than real-time `RTF 0.85-0.93`
     * warm on SM8850):
     * 100% offline Arabic (MSA + Gulf/Saudi/Emirati/Egyptian/Levantine dialects) + English +
     * EN↔AR code-switching neural speech synthesis with 6 built-in synthetic voices at `24 kHz`
     * (automatically resampled to `16 kHz` during hardware-AEC speakerphone Full-Duplex calls).
     */
    val AUDAR_TTS_V1_FLASH_NEUCODEC_PACK = AudioModelPack(
        id = "audar_tts_v1_flash_neucodec_q4aud",
        kind = AudioModelKind.AUDAR_TTS_NEUCODEC,
        displayName = "Voice Mouth: Audar-TTS-V1-Flash + NeuCodec Q8 (752 MiB)",
        licenseSpdx = "AudarAI Open v1.0 / Apache-2.0",
        commercialAllowed = true,
        filename = "audar_tts_v1_flash_neucodec_q8.q4aud",
        sizeBytes = AUDAR_Q8_VERIFIED_SIZE_BYTES,
        expectedSha256 = AUDAR_Q8_VERIFIED_SHA256,
        sampleRateHz = 24_000,
        supportsArabic = true,
        supportsEnglish = true,
        supportsTashkeel = true,
        description = "100% offline flagship studio Q8_0 Arabic (MSA + Gulf/Saudi/Emirati/Egyptian/Levantine dialects), English & EN↔AR code-switching neural TTS with 6 built-in synthetic voices via NeuCodec 24 kHz (AudarAI Open License v1.0 + Apache-2.0, 752.4 MiB verified, 45.26 dB SQNR). Hardware-quantized independent build.",
    )

    /**
     * Optional `16 GB` Pro Pack (`AUD-03`): `Cohere Transcribe 2.0 (2B)` (`Apache-2.0`,
     * `model_kind = 3`, exact verified `1,279,792,000 B` = `1,220.50 MiB`, pinned SHA-256,
     * live SM8850 certified `3.15x` RT EN / `5.47x` RT AR, `recommended = false`,
     * `minRamMib = 16384`). Keeps `Cohere Transcribe 2.0 Nano` as the 12 GB default while
     * exposing the verified 2B Pro Pack cleanly in the catalog.
     */
    val COHERE_TRANSCRIBE_2_2B_PRO_PACK = AudioModelPack(
        id = "cohere_transcribe_2_2b_pro_q4aud",
        kind = AudioModelKind.COHERE_ASR2,
        displayName = "Voice Ears Pro: Cohere Transcribe 2.0 (2B · 16 GB RAM)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        filename = BYOM_COHERE_2B_FILENAME,
        sizeBytes = COHERE_2B_PRO_VERIFIED_SIZE_BYTES,
        expectedSha256 = COHERE_2B_PRO_VERIFIED_SHA256,
        sampleRateHz = 16_000,
        supportsArabic = true,
        supportsEnglish = true,
        supportsTashkeel = true,
        description = "Optional 16 GB RAM Pro Pack: Cohere Transcribe 2.0 (2B, Apache-2.0, model_kind=3, 1,220.5 MiB verified, live SM8850 certified 3.15x RT EN / 5.47x RT AR) for maximum bilingual EN/AR accuracy. Keeps Cohere Transcribe 2.0 Nano as the 12 GB default.",
        recommended = false,
        minRamMib = 16_384,
    )

    val DEFAULT_ASR_PACK: AudioModelPack = COHERE_TRANSCRIBE_2_NANO_PACK
    val DEFAULT_TTS_PACK: AudioModelPack = AUDAR_TTS_V1_FLASH_NEUCODEC_PACK

    /** Combined size of Harmony's flagship 2-file Voice Bundle (`280.6 MiB + 752.4 MiB = ~1.01 GiB`). */
    val DEFAULT_VOICE_BUNDLE_TOTAL_BYTES: Long =
        COHERE_TRANSCRIBE_2_NANO_PACK.sizeBytes + AUDAR_TTS_V1_FLASH_NEUCODEC_PACK.sizeBytes

    /**
     * Single clean 2-file flagship Voice Bundle presented in the UI — zero confusing multi-model menu.
     */
    val OFFICIAL_PACKS: List<AudioModelPack> = listOf(
        COHERE_TRANSCRIBE_2_NANO_PACK,
        AUDAR_TTS_V1_FLASH_NEUCODEC_PACK,
    )

    /** Optional 16 GB Pro Packs (`recommended = false`, opt-in alongside flagship Nano bundle). */
    val PRO_OPTIONAL_PACKS: List<AudioModelPack> = listOf(
        COHERE_TRANSCRIBE_2_2B_PRO_PACK,
    )

    /** All official HF audio packs (flagship Nano + Audar Q8 + optional 16 GB Pro 2B; legacy SILMA retired to local BYOM). */
    val ALL_KNOWN_PACKS: List<AudioModelPack> = listOf(
        COHERE_TRANSCRIBE_2_NANO_PACK,
        AUDAR_TTS_V1_FLASH_NEUCODEC_PACK,
        COHERE_TRANSCRIBE_2_2B_PRO_PACK,
    )

    fun audioModelsDir(context: Context): File = File(context.noBackupFilesDir, AUDIO_MODELS_SUBDIR)

    fun audioModelsDir(rootDir: File): File = File(rootDir, AUDIO_MODELS_SUBDIR)

    fun findById(packId: String): AudioModelPack? =
        ALL_KNOWN_PACKS.firstOrNull { it.id.equals(packId.trim(), ignoreCase = true) }

    fun findByKindOrNull(kind: AudioModelKind): AudioModelPack? =
        ALL_KNOWN_PACKS.firstOrNull { it.kind == kind }

    fun findByKind(kind: AudioModelKind): AudioModelPack =
        findByKindOrNull(kind) ?: if (kind.isAsr) COHERE_TRANSCRIBE_2_NANO_PACK else AUDAR_TTS_V1_FLASH_NEUCODEC_PACK

    fun isPlayCommercialAllowed(pack: AudioModelPack): Boolean =
        pack.commercialAllowed &&
            (pack.licenseSpdx.contains("Apache-2.0", ignoreCase = true) ||
                pack.licenseSpdx.contains("MIT", ignoreCase = true) ||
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
        if (header.sampleRate <= 0 || header.nTensors <= 0) {
            return AudioPackValidationResult(
                valid = false,
                file = file,
                header = header,
                error = "Invalid Q4AU metadata (sampleRate=${header.sampleRate}, nTensors=${header.nTensors})",
            )
        }

        // Enforce pinned SHA-256 strictly on exact official filenames so BYOM packs (e.g. Cohere 2B)
        // sharing model_kind=3 are never falsely rejected by Nano's pinned digest.
        val exactOfficialPack = ALL_KNOWN_PACKS.firstOrNull {
            it.kind == actualKind && it.filename.equals(file.name, ignoreCase = true)
        }
        val pinnedSha = expectedSha256Override.trim()
            .ifBlank { exactOfficialPack?.expectedSha256?.trim().orEmpty() }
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
                File(audioDir, BYOM_COHERE_2B_FILENAME),
                File(audioDir, COHERE_TRANSCRIBE_2_NANO_PACK.filename),
                File(audioDir, BYOM_COHERE_CUSTOM_FILENAME),
                File(audioDir, LEGACY_QWEN3_ASR_06B_FILENAME),
            )
        } else {
            linkedSetOf(
                File(audioDir, COHERE_TRANSCRIBE_2_NANO_PACK.filename),
                File(audioDir, BYOM_COHERE_2B_FILENAME),
                File(audioDir, BYOM_COHERE_CUSTOM_FILENAME),
                File(audioDir, LEGACY_QWEN3_ASR_06B_FILENAME),
            )
        }.apply { addAll(extraQ4audFiles) }

        val ttsCandidates = linkedSetOf(
            File(audioDir, BYOM_SUPERTONIC3_FILENAME),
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
        )
    }

    /**
     * Detects a valid V8 `Smart Turn v3` (`Q4ST`) model file in [audioDir].
     */
    fun findValidSmartTurnModel(audioDir: File): File? {
        if (!audioDir.isDirectory) return null
        val candidates = linkedSetOf(File(audioDir, SMART_TURN_V3_FILENAME)).apply {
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
        val sha256: String,
    )

    private val shaCacheLock = Any()
    private val shaCache = HashMap<String, ShaCacheEntry>()

    fun clearSha256Cache() = synchronized(shaCacheLock) {
        shaCache.clear()
    }

    /**
     * Computes or returns a cached SHA-256 digest keyed by `(canonicalPath, fileSize, lastModifiedMs)`,
     * avoiding 1–2 GB of redundant flash reads on every ASR/TTS turn while re-statting after
     * hashing to prevent TOCTOU cache poisoning.
     */
    fun computeFileSha256Cached(file: File): String {
        val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val sizeBefore = file.length()
        val mtimeBefore = file.lastModified()
        synchronized(shaCacheLock) {
            val cached = shaCache[key]
            if (cached != null &&
                cached.sizeBytes == sizeBefore &&
                cached.lastModifiedMs == mtimeBefore &&
                cached.sha256.length == 64
            ) {
                return cached.sha256
            }
        }
        val computed = computeFileSha256(file)
        synchronized(shaCacheLock) {
            if (file.isFile && file.length() == sizeBefore && file.lastModified() == mtimeBefore) {
                shaCache[key] = ShaCacheEntry(sizeBefore, mtimeBefore, computed)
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
