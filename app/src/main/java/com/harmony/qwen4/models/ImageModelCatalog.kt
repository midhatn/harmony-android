// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import android.content.Context
import com.harmony.qwen4.data.NetworkMonitor
import java.io.File
import java.util.Locale

/**
 * Optional, strictly on-demand Image Pack catalog (`noBackupFilesDir/models/image/`) with
 * Commercial License Guard (Play-legal `Apache-2.0` defaults) and explicit local BYOM `.q4img` path.
 *
 * Zero impact on Harmony's `21 GB` base Qwen4 setup: users download an image pack only if/when
 * they choose to generate images locally (via existing `ModelTransferJobService` with Wi-Fi-first
 * notice and SHA-256 verification).
 */
data class ImageModelPack(
    val id: String,
    val displayName: String,
    val licenseSpdx: String,
    val commercialAllowed: Boolean,
    val isDefault: Boolean,
    val defaultSteps: Int,
    val peakStageRamMb: Long,
    val totalDiskBytes: Long,
    val ditFilename: String,
    val teFilename: String,
    val vaeFilename: String,
    val description: String,
    val tierBadge: String = "",
    val tokenizerFilename: String = "",
    val legacyDitFilenames: List<String> = emptyList(),
    val legacyTeFilenames: List<String> = emptyList(),
    val legacyVaeFilenames: List<String> = emptyList(),
    val recommended: Boolean = isDefault,
    val supportsMultiLayerRgba: Boolean = false,
    val maxLayerCount: Int = 1,
    val availableForDownload: Boolean = true,
)

data class ResolvedImagePackPaths(
    val packId: String,
    val displayName: String,
    val ditFile: File,
    val teFile: File,
    val vaeFile: File,
    val defaultSteps: Int,
    val requiredRamMb: Long,
    val isByom: Boolean,
    val licenseSpdx: String = "Apache-2.0",
)

/**
 * Dynamic first-launch onboarding download plan combining required Qwen4 (`~21 GB`)
 * with optional Harmony Image Studio (`+X.X GB` computed live from [ImageModelCatalog]).
 */
data class OnboardingDownloadPlan(
    val includeImagePack: Boolean,
    val qwen4Bytes: Long,
    val imagePackBytes: Long,
    val totalBytes: Long,
    val qwen4SizeLabel: String,
    val imagePackDeltaLabel: String,
    val totalSizeLabel: String,
    val requiresWifiWarningOnCellular: Boolean,
    val imagePack: ImageModelPack,
)

object ImageModelCatalog {
    const val IMAGE_MODELS_SUBDIR = "models/image"
    const val WIFI_WARNING_THRESHOLD_BYTES: Long = 200L * 1024L * 1024L
    const val THERMAL_DOWNGRADE_MIN_STATUS: Int = 2 // PowerManager.THERMAL_STATUS_MODERATE
    const val RAM_HEADROOM_FLOOR_MB: Long = 768L

    // Exact live verified HF Hub SHA-256 digests (commit 331f5e28 / a28f8cf1)
    const val FLUX2_DIT_SHA256 = "0234be2e9d8d2055d954592d9670b5b281556bfed56dd6c37e1ba10b763aefef"
    const val FLUX2_TE_SHA256 = "fc9f0915e25081660719f5991490e6d2eec3d4a119fa005b801f2772c2f9ecd1"
    const val FLUX2_VAE_SHA256 = "673c1d8198df6611888269cbc01cb979ead1c26895236d8ffa6355f78511993e"
    const val FLUX2_TOK_SHA256 = "aeb13307a71acd8fe81861d94ad54ab689df773318809eed3cbe794b4492dae4"

    const val MING_DIT_SHA256 = "c356d265103ac157c269a86f9e493619829c6ef28788b727575ac0cdf556715c"
    const val MING_TE_SHA256 = "ddb2f3e79c152b0168576b1526b3e77d7f4096f05fd2c5e7a0d40bdc15496ab0"
    const val MING_VAE_SHA256 = "d53cb89cf165771a9f3887ff277838efd107ca4335679e8cb2fc36e83a9d027b"
    const val MING_TOK_SHA256 = "e7ff01708d504f7bf4dbf7f5815adde57bab9a40e7f563ab6ad1acace4464917"

    // Exact verified v3.0.0 Pro Multimodal Image Packs (IMG-02a + IMG-02b)
    const val MING_LAYER_DIT_FILENAME = "ming_image_02_layer_dit_fp8.q4img"
    const val MING_LAYER_DIT_SIZE_BYTES = 6_175_797_248L
    const val MING_LAYER_DIT_SHA256 = "5fa457c0109c108c0eb3aff6cc7c8279b9d18e5974ee559b903f034110888c34"

    const val MING_VIT_STAGE1_FILENAME = "ming_bailing_vit_q8g64.q4img"
    const val MING_VIT_STAGE1_SIZE_BYTES = 887_877_632L
    const val MING_VIT_STAGE1_SHA256 = "a4d469c64efea96330add8c987522713b520f60dd830dcacf1dedc83628cb2f2"

    const val MING_TE_VISION_FILENAME = "ming_bailing_te_w4g64_vision.q4img"
    const val MING_TE_VISION_SIZE_BYTES = 11_657_990_144L
    const val MING_TE_VISION_SHA256 = "721741dee8984da8066f2df441d05bb458ca4db3de4c6591afa88306cf7e7ab8"

    /**
     * Legacy compatibility pack (`Apache-2.0`, 4-step unified T2I + Multi-Ref Photo Edit):
     * Hidden from the default consumer picker so users never face a confusing multi-model choice,
     * while remaining 100% discoverable & runnable for already-downloaded files or power-user imports.
     */
    val FLUX2_KLEIN_4B_PACK = ImageModelPack(
        id = "flux2_klein_4b_qmax",
        displayName = "FLUX.2-klein-4B (Legacy Compat)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        isDefault = false,
        defaultSteps = 4,
        peakStageRamMb = 4_966L, // 4.85 GB sequential peak — fits both 12 GB and 16 GB phones
        totalDiskBytes = 7_718_656_958L, // Exact: 4,074,659,840 + 3,507,154,944 + 125,419,520 + 11,422,654
        ditFilename = "flux2_klein_4b_dit_q8row_fwht64.q4img",
        teFilename = "qwen3_4b_te27_q8row_fwht64.q4img",
        vaeFilename = "vae_flux2_small_bf16.q4img",
        description = "Legacy compatibility 4-step unified text-to-image + photo editing pack (Apache-2.0, Q8_ROW+FWHT64 DiT & Qwen3-4B TE27 + small BF16 VAE).",
        tierBadge = "Legacy Compat",
        tokenizerFilename = "flux2_qwen3_tokenizer.json",
        legacyDitFilenames = listOf("flux2_klein_4b_dit_w8g64.q4img"),
        legacyTeFilenames = listOf("qwen3_4b_te_w8g64.q4img"),
        legacyVaeFilenames = listOf("flux2_vae_small_bf16.q4img"),
    )

    /**
     * Single Flagship User-Facing Image Studio Champion (`MIT`, `#1` Open-Weights `1093 ±12` Elo, `FP8_E4M3`):
     * Unified T2I + Edit (`FP8_E4M3` S3-DiT `6,175,780,864 B` + `W4` BailingMoeV2 TE `10,791,755,776 B`
     * + `0.25 GB` WanVAE `254,296,064 B` + `12.2 MB` BPE tokenizer `12,210,709 B`
     * = `17,234,043,413 B` / `16.1 GB` binary GiB / `~17.2 GB` decimal).
     *
     * Runs the exact same full-quality `FP8` weights on both `12 GB` and `16 GB` phones (zero quality downgrade:
     * `16 GB` keeps blocks resident in RAM for peak speed; `12 GB` streams the exact same blocks safely from UFS).
     */
    val MING_IMAGE_02_PACK = ImageModelPack(
        id = "ming_image_02_design_fp8",
        displayName = "Ming-Image-0.2-Design (FP8 · Flagship)",
        licenseSpdx = "MIT",
        commercialAllowed = true,
        isDefault = true,
        defaultSteps = 12,
        peakStageRamMb = 5_200L, // Identical full-quality FP8 weights on 12 GB (UFS block streaming) and 16 GB (RAM-resident)
        totalDiskBytes = 17_234_043_413L, // Exact: 6,175,780,864 + 10,791,755,776 + 254,296,064 + 12,210,709
        ditFilename = "ming_image_02_dit_fp8.q4img",
        teFilename = "ming_bailing_te_w4g64.q4img",
        vaeFilename = "qwen_wan_vae_bf16.q4img",
        description = "Single flagship unified text-to-image + editing champion (#1 Open-Weights 1093 Elo, MIT, FP8_E4M3 S3-DiT + W4 MoE TE + shared 0.25 GB WanVAE). Identical full-quality output on 12 GB and 16 GB phones.",
        tierBadge = "Flagship · #1 Quality (FP8)",
        tokenizerFilename = "mllm_tokenizer.json",
        legacyDitFilenames = listOf("ming_image_02_dit_q8row_fwht64.q4img"),
        legacyTeFilenames = listOf(MING_TE_VISION_FILENAME),
    )

    /**
     * Archived / BYOM-Only Photo-Edit Add-On (`Apache-2.0`, 8-step Lightning `W4_SVD_R128`):
     * `firered_edit_11_dit_w4svd128.q4img` (`17,589,579,776 B`) is archived on HF, while the paired
     * `qwen25vl_7b_te_w4g64.q4img` text encoder is not hosted (`availableForDownload = false` so no
     * broken download option is shown in UI; local BYOM staging remains supported).
     */
    val FIRERED_EDIT_11_PACK = ImageModelPack(
        id = "firered_edit_11_svd128",
        displayName = "FireRed-Image-Edit-1.1 (Archived · BYOM Only)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        isDefault = false,
        defaultSteps = 8,
        peakStageRamMb = 5_400L, // Double-buffered 8 MiB O_DIRECT streaming keeps RAM <= 5.4 GB
        totalDiskBytes = 17_843_875_840L, // Exact archived HF DiT (17,589,579,776 B) + shared WanVAE (254,296,064 B)
        ditFilename = "firered_edit_11_dit_w4svd128.q4img",
        teFilename = "qwen25vl_7b_te_w4g64.q4img",
        vaeFilename = "qwen_wan_vae_bf16.q4img",
        description = "Archived DiT-only photo-edit pack (Apache-2.0, 16.4 GiB DiT on HF + shared 0.25 GB WanVAE; paired Qwen2.5-VL TE is not hosted — BYOM local staging only).",
        tierBadge = "Archived · BYOM Only",
        availableForDownload = false,
    )

    /**
     * Optional `IMG-01` Multi-Layer RGBA Decomposition Pack (`MIT`, `recommended = false`):
     * `Ming-Image-0.2-Design-Layer` decomposes graphic designs into editable RGBA foreground,
     * background, and transparent alpha-channel layers alongside existing `Ming-Image-0.2-Design`
     * without altering any shipping SHA-256!
     */
    val MING_IMAGE_02_LAYER_PACK = ImageModelPack(
        id = "ming_image_02_design_layer_fp8",
        displayName = "Ming-Image-0.2-Design-Layer (Multi-Layer RGBA · MIT)",
        licenseSpdx = "MIT",
        commercialAllowed = true,
        isDefault = false,
        defaultSteps = 12,
        peakStageRamMb = 5_600L,
        totalDiskBytes = 17_234_059_797L, // Exact: 6,175,797,248 + 10,791,755,776 + 254,296,064 + 12,210,709
        ditFilename = MING_LAYER_DIT_FILENAME,
        teFilename = "ming_bailing_te_w4g64.q4img",
        vaeFilename = "qwen_wan_vae_bf16.q4img",
        description = "Optional multi-layer RGBA image decomposition add-on (MIT, verified FP8 DiT 6,175,797,248 B): decomposes scenes and graphic designs into transparent foreground, text, and background RGBA layers alongside Ming-Image-0.2-Design.",
        tierBadge = "Optional · Multi-Layer RGBA",
        tokenizerFilename = "mllm_tokenizer.json",
        legacyTeFilenames = listOf(MING_TE_VISION_FILENAME),
        recommended = false,
        supportsMultiLayerRgba = true,
        maxLayerCount = 8,
    )

    /** Standalone Stage-1 ViT + `linear_proj` (`IMG-02b`, `MIT`, exact verified `887,877,632 B`). */
    val MING_STAGE1_VIT_ARTIFACT = ModelArtifact(
        id = "img_ming_bailing_vit_q8g64",
        name = "Ming-Image-0.2-Design Stage-1 ViT + Linear Proj (Q8_G64 · MIT)",
        filename = MING_VIT_STAGE1_FILENAME,
        role = ModelRole.IMAGE_PACK,
        sizeBytes = MING_VIT_STAGE1_SIZE_BYTES,
        sha256 = MING_VIT_STAGE1_SHA256,
        description = "Optional standalone Stage-1 ViT + linear_proj encoder (846.75 MiB verified, Q8_G64/BF16, MIT) for Ming-Image-0.2-Design visual editing.",
        required = false,
        recommended = false,
        generation = ModelGeneration.SHARED,
    )

    /** Drop-in full vision-enabled Ming TE + Stage-1 ViT (`IMG-02b`, `MIT`, exact verified `11,657,990,144 B`). */
    val MING_TE_VISION_ARTIFACT = ModelArtifact(
        id = "img_ming_bailing_te_w4g64_vision",
        name = "Ming-Image-0.2-Design Vision-Enabled TE + Stage-1 ViT (W4/Q8 · MIT)",
        filename = MING_TE_VISION_FILENAME,
        role = ModelRole.IMAGE_PACK,
        sizeBytes = MING_TE_VISION_SIZE_BYTES,
        sha256 = MING_TE_VISION_SHA256,
        description = "Optional drop-in full BailingMoeV2 text encoder with embedded Stage-1 ViT (10.86 GiB verified, MIT) for direct visual reference editing.",
        required = false,
        recommended = false,
        generation = ModelGeneration.SHARED,
    )

    /** Verified optional Pro Vision image-editing add-on artifacts (`IMG-02b`). */
    val proVisionArtifacts: List<ModelArtifact> = listOf(
        MING_STAGE1_VIT_ARTIFACT,
        MING_TE_VISION_ARTIFACT,
    )

    val Z_IMAGE_TURBO_PACK = ImageModelPack(
        id = "z_image_turbo_qhigh",
        displayName = "Z-Image-Turbo (BYOM Only)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        isDefault = false,
        defaultSteps = 8,
        peakStageRamMb = 5_400L,
        totalDiskBytes = 6_450_000_000L,
        ditFilename = "z_image_turbo_dit_w6g64.q4img",
        teFilename = "qwen3_4b_te27_q8row_fwht64.q4img",
        vaeFilename = "flux1_vae_bf16.q4img",
        description = "8-step text-to-image model sharing Qwen3-4B text encoder (Apache-2.0, BYOM local staging only — not hosted on official HF hub).",
        tierBadge = "BYOM Only",
        availableForDownload = false,
    )

    /**
     * Single user-facing flagship image model shown in the default consumer picker
     * (`Ming-Image-0.2-Design`, `FP8_E4M3`, `MIT` — zero confusing multi-model picker).
     */
    val consumerCatalogPacks: List<ImageModelPack> = listOf(
        MING_IMAGE_02_PACK,
    )

    /** Alias preserved for call sites iterating default user-facing Image Studio packs. */
    val primaryDualModePacks: List<ImageModelPack> = consumerCatalogPacks

    /** Legacy compatibility packs hidden from default picker but supported if already installed. */
    val legacyCompatPacks: List<ImageModelPack> = listOf(
        FLUX2_KLEIN_4B_PACK,
    )

    val extraPacks: List<ImageModelPack> = listOf(
        FIRERED_EDIT_11_PACK,
    )

    /** Optional multi-layer RGBA decomposition add-ons (`recommended = false`, opt-in). */
    val optionalLayerPacks: List<ImageModelPack> = listOf(
        MING_IMAGE_02_LAYER_PACK,
    )

    /**
     * Full loader/discovery registry (`Ming-Image-0.2-Design` flagship first, preserving clean
     * compatibility for already-downloaded `FLUX.2-klein-4B` or optional add-on packs).
     */
    val officialPacks: List<ImageModelPack> = listOf(
        MING_IMAGE_02_PACK,
        FIRERED_EDIT_11_PACK,
        FLUX2_KLEIN_4B_PACK,
    )

    /** Complete catalog including optional multi-layer RGBA packs (`IMG-01`). */
    val allCatalogPacks: List<ImageModelPack> = officialPacks + optionalLayerPacks

    fun packById(packId: String): ImageModelPack? =
        allCatalogPacks.firstOrNull { it.id == packId }

    fun hasDualImagePacksInstalled(installedPackIds: Set<String>): Boolean =
        FLUX2_KLEIN_4B_PACK.id in installedPackIds && MING_IMAGE_02_PACK.id in installedPackIds

    fun imageModelsDir(context: Context): File =
        File(context.noBackupFilesDir, IMAGE_MODELS_SUBDIR).apply { mkdirs() }

    /**
     * Checks whether an official pack satisfies Play Store's Commercial License Guard.
     */
    fun isEligibleForOfficialDownload(pack: ImageModelPack): Boolean =
        pack.commercialAllowed && (pack.licenseSpdx == "Apache-2.0" || pack.licenseSpdx == "MIT")

    fun requiresWifiWarning(pack: ImageModelPack): Boolean =
        pack.totalDiskBytes >= WIFI_WARNING_THRESHOLD_BYTES

    /**
     * Returns the single default Play-legal commercial flagship image pack (`Ming-Image-0.2-Design`, `FP8_E4M3`, `MIT`).
     */
    fun defaultOfficialPack(): ImageModelPack =
        officialPacks.firstOrNull { it.isDefault && isEligibleForOfficialDownload(it) }
            ?: MING_IMAGE_02_PACK

    /**
     * Verified built-in live HF Hub artifacts for the primary Dual-Mode packs so downloads stay
     * functional immediately even before a remote `manifest.json` refresh finishes.
     */
    fun builtInVerifiedArtifactsForPack(pack: ImageModelPack): List<ModelArtifact> = when (pack.id) {
        FLUX2_KLEIN_4B_PACK.id -> listOf(
            ModelArtifact(
                id = "img_flux2_klein_4b_dit_q8row_fwht64",
                name = "FLUX.2-klein-4B DiT (Q8_ROW+FWHT64 · Apache-2.0)",
                filename = FLUX2_KLEIN_4B_PACK.ditFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 4_074_659_840L,
                sha256 = FLUX2_DIT_SHA256,
                description = "Fast 4-step unified T2I + Multi-Ref Photo Edit DiT (Apache-2.0).",
            ),
            ModelArtifact(
                id = "img_qwen3_4b_te27_q8row_fwht64",
                name = "Qwen3-4B 27L Text Encoder (Q8_ROW+FWHT64 · Apache-2.0)",
                filename = FLUX2_KLEIN_4B_PACK.teFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 3_507_154_944L,
                sha256 = FLUX2_TE_SHA256,
                description = "Qwen3-4B 27-layer text encoder for FLUX.2-klein-4B (Apache-2.0).",
            ),
            ModelArtifact(
                id = "img_vae_flux2_small_bf16",
                name = "FLUX.2 Small VAE (BF16 · Apache-2.0)",
                filename = FLUX2_KLEIN_4B_PACK.vaeFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 125_419_520L,
                sha256 = FLUX2_VAE_SHA256,
                description = "Compact lossless BF16 VAE for FLUX.2-klein-4B (Apache-2.0).",
            ),
            ModelArtifact(
                id = "img_flux2_qwen3_tokenizer",
                name = "FLUX.2 Qwen3 ByteLevel BPE Tokenizer (Apache-2.0)",
                filename = FLUX2_KLEIN_4B_PACK.tokenizerFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 11_422_654L,
                sha256 = FLUX2_TOK_SHA256,
                description = "ByteLevel BPE tokenizer for FLUX.2-klein-4B (Apache-2.0).",
            ),
        )
        MING_IMAGE_02_PACK.id -> listOf(
            ModelArtifact(
                id = "img_ming_02_dit_fp8",
                name = "Ming-Image-0.2-Design DiT (FP8_E4M3 · MIT)",
                filename = MING_IMAGE_02_PACK.ditFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 6_175_780_864L,
                sha256 = MING_DIT_SHA256,
                description = "Unified text-to-image + edit 6.28B S3-DiT (#1 human anatomy & photorealism, FP8_E4M3 + 1/16 o_proj guard, MIT).",
            ),
            ModelArtifact(
                id = "img_ming_bailing_te_w4g64",
                name = "Ming-Image-0.2-Design BailingMoeV2 Text Encoder (W4/Q8 · MIT)",
                filename = MING_IMAGE_02_PACK.teFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 10_791_755_776L,
                sha256 = MING_TE_SHA256,
                description = "Asymmetric BailingMoeV2 text encoder + connector (MIT).",
            ),
            ModelArtifact(
                id = "img_qwen_wan_vae_bf16",
                name = "Shared AutoencoderKLQwenImage / WanVAE (Lossless BF16 · Apache-2.0)",
                filename = MING_IMAGE_02_PACK.vaeFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 254_296_064L,
                sha256 = MING_VAE_SHA256,
                description = "Shared lossless BF16 WanVAE (Apache-2.0).",
            ),
            ModelArtifact(
                id = "img_ming_mllm_tokenizer",
                name = "Ming-Image-0.2-Design BailingMoeV2 ByteLevel BPE Tokenizer (MIT)",
                filename = MING_IMAGE_02_PACK.tokenizerFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 12_210_709L,
                sha256 = MING_TOK_SHA256,
                description = "ByteLevel BPE tokenizer for Ming-Image-0.2-Design (MIT).",
            ),
        )
        MING_IMAGE_02_LAYER_PACK.id -> listOf(
            ModelArtifact(
                id = "img_ming_02_layer_dit_fp8",
                name = "Ming-Image-0.2-Design-Layer DiT (FP8_E4M3 · Multi-Layer RGBA · MIT)",
                filename = MING_IMAGE_02_LAYER_PACK.ditFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = MING_LAYER_DIT_SIZE_BYTES,
                sha256 = MING_LAYER_DIT_SHA256,
                description = "Optional multi-layer RGBA decomposition S3-DiT (6,175,797,248 B verified, FP8_E4M3, MIT).",
            ),
            ModelArtifact(
                id = "img_ming_bailing_te_w4g64",
                name = "Ming-Image-0.2-Design BailingMoeV2 Text Encoder (W4/Q8 · MIT)",
                filename = MING_IMAGE_02_LAYER_PACK.teFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 10_791_755_776L,
                sha256 = MING_TE_SHA256,
                description = "Asymmetric BailingMoeV2 text encoder + connector (MIT).",
            ),
            ModelArtifact(
                id = "img_qwen_wan_vae_bf16",
                name = "Shared AutoencoderKLQwenImage / WanVAE (Lossless BF16 · Apache-2.0)",
                filename = MING_IMAGE_02_LAYER_PACK.vaeFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 254_296_064L,
                sha256 = MING_VAE_SHA256,
                description = "Shared lossless BF16 WanVAE (Apache-2.0).",
            ),
            ModelArtifact(
                id = "img_ming_mllm_tokenizer",
                name = "Ming-Image-0.2-Design BailingMoeV2 ByteLevel BPE Tokenizer (MIT)",
                filename = MING_IMAGE_02_LAYER_PACK.tokenizerFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 12_210_709L,
                sha256 = MING_TOK_SHA256,
                description = "ByteLevel BPE tokenizer for Ming-Image-0.2-Design (MIT).",
            ),
        )
        else -> emptyList()
    }

    /**
     * Formats byte size consistently in binary GB (1 decimal place, e.g. `"7.2 GB"`).
     */
    fun formatPackSizeGb(bytes: Long): String {
        val gib = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f GB", gib)
    }

    /**
     * Computes dynamic first-launch download totals, labels, and Wi-Fi threshold
     * for Qwen4 (`~21 GB`) with optional Harmony Image Studio (`includeImagePack`, unchecked by default).
     */
    fun computeOnboardingDownloadPlan(
        qwen4BundleBytes: Long,
        includeImagePack: Boolean,
        imagePack: ImageModelPack = defaultOfficialPack(),
    ): OnboardingDownloadPlan {
        val safeQwen = qwen4BundleBytes.coerceAtLeast(0L)
        val packBytes = imagePack.totalDiskBytes.coerceAtLeast(0L)
        val includedImgBytes = if (includeImagePack) packBytes else 0L
        val total = safeQwen + includedImgBytes
        val qwenLabel = if (safeQwen == 0L || safeQwen >= 20L * 1024L * 1024L * 1024L) {
            "~21 GB"
        } else {
            NetworkMonitor.formatApproximateDownloadSize(safeQwen)
        }
        val deltaLabel = "+${formatPackSizeGb(packBytes)}"
        val totalLabel = if (includeImagePack) {
            "~${formatPackSizeGb(total)}"
        } else {
            qwenLabel
        }
        val wifiWarn = total >= NetworkMonitor.LARGE_DOWNLOAD_WARN_BYTES ||
            (includeImagePack && requiresWifiWarning(imagePack))
        return OnboardingDownloadPlan(
            includeImagePack = includeImagePack,
            qwen4Bytes = safeQwen,
            imagePackBytes = includedImgBytes,
            totalBytes = total,
            qwen4SizeLabel = qwenLabel,
            imagePackDeltaLabel = deltaLabel,
            totalSizeLabel = totalLabel,
            requiresWifiWarningOnCellular = wifiWarn,
            imagePack = imagePack,
        )
    }

    /**
     * Resolves verified `ModelRole.IMAGE_PACK` artifacts from the live catalog matching [pack]
     * (only artifacts with a full 64-hex SHA-256 on the official allowlist are eligible).
     */
    fun catalogArtifactsForPack(
        pack: ImageModelPack,
        catalog: List<ModelArtifact>,
    ): List<ModelArtifact> {
        if (!isEligibleForOfficialDownload(pack) || !pack.availableForDownload) return emptyList()
        val wanted = buildSet {
            add(pack.ditFilename)
            add(pack.teFilename)
            add(pack.vaeFilename)
            if (pack.tokenizerFilename.isNotBlank()) {
                add(pack.tokenizerFilename)
            }
        }
        return catalog.filter { art ->
            art.role == ModelRole.IMAGE_PACK &&
                art.filename in wanted &&
                art.sha256.length == 64 &&
                ModelCatalog.isAllowedDownloadUrl(art.downloadUrl)
        }
    }

    /**
     * Returns all file names owned by [pack] (including optional tokenizer & legacy filenames).
     */
    fun allKnownFilenamesForPack(pack: ImageModelPack): Set<String> = buildSet {
        add(pack.ditFilename)
        add(pack.teFilename)
        add(pack.vaeFilename)
        if (pack.tokenizerFilename.isNotBlank()) add(pack.tokenizerFilename)
        addAll(pack.legacyDitFilenames)
        addAll(pack.legacyTeFilenames)
        addAll(pack.legacyVaeFilenames)
    }

    private fun resolveFirstPresentFile(dir: File, primary: String, fallbacks: List<String>): File? {
        val p = File(dir, primary)
        if (p.isFile && p.length() > 0L) return p
        for (fb in fallbacks) {
            val f = File(dir, fb)
            if (f.isFile && f.length() > 0L) return f
        }
        return null
    }

    /**
     * Discovers every installed & Q4IM-validated commercial official image pack in [imageDir],
     * ordered by [allCatalogPacks] (`officialPacks` first, then `optionalLayerPacks` such as
     * `Ming-Image-0.2-Design-Layer`).
     */
    fun findAllInstalledOfficialPacks(imageDir: File): List<ResolvedImagePackPaths> {
        if (!imageDir.isDirectory) return emptyList()
        val found = mutableListOf<ResolvedImagePackPaths>()
        for (pack in allCatalogPacks) {
            if (!isEligibleForOfficialDownload(pack)) continue
            val dit = resolveFirstPresentFile(imageDir, pack.ditFilename, pack.legacyDitFilenames) ?: continue
            val te = resolveFirstPresentFile(imageDir, pack.teFilename, pack.legacyTeFilenames) ?: continue
            val vae = resolveFirstPresentFile(imageDir, pack.vaeFilename, pack.legacyVaeFilenames) ?: continue
            val ditOk = HarmonyBinaryValidator.validateQ4ImgFile(dit, requireCommercialLicense = true).valid
            val teOk = HarmonyBinaryValidator.validateQ4ImgFile(te, requireCommercialLicense = true).valid
            val vaeOk = HarmonyBinaryValidator.validateQ4ImgFile(vae, requireCommercialLicense = true).valid
            if (ditOk && teOk && vaeOk) {
                found += ResolvedImagePackPaths(
                    packId = pack.id,
                    displayName = pack.displayName,
                    ditFile = dit,
                    teFile = te,
                    vaeFile = vae,
                    defaultSteps = pack.defaultSteps,
                    requiredRamMb = pack.peakStageRamMb,
                    isByom = false,
                    licenseSpdx = pack.licenseSpdx,
                )
            }
        }
        return found
    }

    /**
     * Resolves the user's preferred installed image pack (`Fast` or `Studio Max`),
     * automatically falling back to the highest-priority installed official pack if the preferred one isn't installed.
     */
    fun resolveActiveImagePack(
        imageDir: File,
        preferredPackId: String,
    ): ResolvedImagePackPaths? {
        val installed = findAllInstalledOfficialPacks(imageDir)
        if (installed.isEmpty()) return null
        return installed.firstOrNull { it.packId == preferredPackId } ?: installed.first()
    }

    /**
     * Pure pack selector honoring zero quality downgrade: always runs the exact full-quality
     * chosen pack (`Ming-Image-0.2-Design` `FP8` by default) on both `12 GB` and `16 GB` phones
     * (`12 GB` streams the exact same blocks safely from UFS instead of downgrading to a lower-quality model).
     */
    fun resolveEffectivePackForRun(
        installedPacks: List<ResolvedImagePackPaths>,
        preferredPackId: String,
        thermalStatus: Int,
        memAvailMb: Long,
    ): Pair<ResolvedImagePackPaths?, Boolean> {
        if (installedPacks.isEmpty()) return null to false
        val chosen = installedPacks.firstOrNull { it.packId == preferredPackId } ?: installedPacks.first()
        // Never silently downgrade Ming-Image-0.2-Design FP8 quality on 12 GB or moderate thermal states:
        // 12 GB devices stream the exact same FP8 blocks from UFS storage safely.
        return chosen to false
    }

    /**
     * Resolves an installed official commercial image pack (verifying non-empty files + Q4IM headers).
     */
    fun findInstalledOfficialPack(imageDir: File): ResolvedImagePackPaths? =
        findAllInstalledOfficialPacks(imageDir).firstOrNull()

    /**
     * Validates a user-selected local BYOM `.q4img` pack (permits research/non-commercial licenses
     * strictly for local user imports while rejecting ELF/shared libraries and corrupt headers).
     */
    fun validateByomPack(file: File): HarmonyBinaryValidator.ValidationResult =
        HarmonyBinaryValidator.validateQ4ImgFile(file, requireCommercialLicense = false)
}
