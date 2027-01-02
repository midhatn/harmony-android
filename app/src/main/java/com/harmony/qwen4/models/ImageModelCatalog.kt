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
    val minStreamingStageRamMb: Long = peakStageRamMb,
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

    // Exact live verified Harmony v5.0 FLUX.2-klein-4B Universal 8G/16G ET_N/2 + FLUX.2-small-decoder VAE bundle
    // Self-contained Q4IM v1 containers (zero .q4img.json companion manifests required; 4.31 GiB total, -41.31 MiB vs v4.2.2)
    const val FLUX2_DIT_FILENAME = "flux2_klein_4b_dit_v8_universal_8gb_etn2.q4img"
    const val FLUX2_DIT_RELPATH = "image/flux2_klein_4b_dit_v8_universal_8gb_etn2.q4img"
    const val FLUX2_DIT_SIZE_BYTES = 2_553_364_480L
    const val FLUX2_DIT_SHA256 = "483d1c908137ade70a25aaccca96604f067dec2a319cbfed6d3d7b43604e861c"

    const val FLUX2_TE_FILENAME = "qwen3_4b_te27_v8_w4g64_cv2_etn2_q8emb.q4img"
    const val FLUX2_TE_RELPATH = "image/qwen3_4b_te27_v8_w4g64_cv2_etn2_q8emb.q4img"
    const val FLUX2_TE_SIZE_BYTES = 1_935_294_464L
    const val FLUX2_TE_SHA256 = "8a6022e9f4e4a3551f9c9eaa9c1ee3d4daee34a8b5fd8f5620c083f59c1ca764"

    const val FLUX2_VAE_FILENAME = "vae_flux2_v5_small_dec_bf16.q4img"
    const val FLUX2_VAE_RELPATH = "image/vae_flux2_v5_small_dec_bf16.q4img"
    const val FLUX2_VAE_SIZE_BYTES = 125_419_520L
    const val FLUX2_VAE_SHA256 = "0e928e473b26360feb729dccdfc67cfc5bf3a3542846a6dda28bf9158067cef0"

    const val LEGACY_V41_FLUX2_VAE_FILENAME = "vae_flux2_v8_bf16.q4img"

    const val FLUX2_TOK_FILENAME = "flux2_qwen3_tokenizer.json"
    const val FLUX2_TOK_RELPATH = "image/flux2_qwen3_tokenizer.json"
    const val FLUX2_TOK_SIZE_BYTES = 11_422_654L
    const val FLUX2_TOK_SHA256 = "aeb13307a71acd8fe81861d94ad54ab689df773318809eed3cbe794b4492dae4"

    // Harmony v5.0 Image Studio add-ons (MidhatN/Harmony-v5/image/, verified #4280/#4282/#4283/#4285):
    // - madebyollin/taef2 live step preview decoder (MIT, Q4_IMG_ARCH_VAE_TAEF2 = 24, Q4_IMG_COMP_VAE = 3)
    // - qualcomm/ai-hub-models QuickSRNetLarge 4x sole shipped upscaler (BSD-3-Clause, scratch DIV2K, arch = 30, comp = 5)
    const val V5_TAEF2_PREVIEW_FILENAME = "taef2_flux2_dec_bf16.q4img"
    const val V5_TAEF2_PREVIEW_RELPATH = "image/taef2_flux2_dec_bf16.q4img"
    const val V5_TAEF2_PREVIEW_SIZE_BYTES = 2_842_624L
    const val V5_TAEF2_PREVIEW_SHA256 =
        "f36392488d3c3d15c6732f688476add76c4fdeb32d9508afb65f5a1d33034aaf"

    const val V5_UPSCALER_QUICKSRNET_FILENAME = "upscaler_quicksrnet_large_4x_bf16.q4img"
    const val V5_UPSCALER_QUICKSRNET_RELPATH = "image/upscaler_quicksrnet_large_4x_bf16.q4img"
    const val V5_UPSCALER_QUICKSRNET_SIZE_BYTES = 942_080L
    const val V5_UPSCALER_QUICKSRNET_SHA256 =
        "3b97b79b187654ef08ddcf41befa8359ced8d8ca5eb7b89e7b31ad2b4a11162a"

    const val FLUX2_TOTAL_DISK_BYTES: Long =
        FLUX2_DIT_SIZE_BYTES +
            FLUX2_TE_SIZE_BYTES +
            FLUX2_VAE_SIZE_BYTES +
            FLUX2_TOK_SIZE_BYTES +
            V5_TAEF2_PREVIEW_SIZE_BYTES +
            V5_UPSCALER_QUICKSRNET_SIZE_BYTES

    // Preserved Harmony v4.0.0 FLUX.2 filenames for seamless local discovery of already-downloaded packs
    const val LEGACY_V40_FLUX2_DIT_FILENAME = "flux2_klein_4b_dit_photo_mixed_svd.q4img"
    const val LEGACY_V40_FLUX2_TE_FILENAME = "qwen3_4b_te27_q_max_w8.q4img"
    const val LEGACY_V40_FLUX2_VAE_FILENAME = "vae_flux2_bf16.q4img"

    // Legacy v3 Ming-Image-0.2-Design local/BYOM verification digests (never downloaded from MidhatN/Harmony-v4)
    const val MING_DIT_SHA256 = "c356d265103ac157c269a86f9e493619829c6ef28788b727575ac0cdf556715c"
    const val MING_TE_SHA256 = "ddb2f3e79c152b0168576b1526b3e77d7f4096f05fd2c5e7a0d40bdc15496ab0"
    const val MING_VAE_SHA256 = "d53cb89cf165771a9f3887ff277838efd107ca4335679e8cb2fc36e83a9d027b"
    const val MING_TOK_SHA256 = "e7ff01708d504f7bf4dbf7f5815adde57bab9a40e7f563ab6ad1acace4464917"

    // Legacy v3 Pro Multimodal Image Packs (local BYOM compatibility only in v4.0.0)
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
     * Harmony v4.1.0 Flagship Single User-Facing Image Generation Pack (`Apache-2.0`, 4-step unified
     * photorealistic T2I + Multi-Ref Photo Edit, certified universal 8 GB & 16 GB `ET_N/2` bundle):
     * - DiT: `image/flux2_klein_4b_dit_v8_universal_8gb_etn2.q4img` (`2,553,364,480 B`, W4+SVD r32 CV2 ET_N/2)
     * - TE:  `image/qwen3_4b_te27_v8_w4g64_cv2_etn2_q8emb.q4img` (`1,935,294,464 B`, W4_G64 CV2 ET_N/2 Q8_G64-embed)
     * - VAE: `image/vae_flux2_v8_bf16.q4img` (`168,734,720 B`, lossless BF16 + Adreno OpenCL v6 BN32)
     * - Tok: `image/flux2_qwen3_tokenizer.json` (`11,422,654 B`, Qwen3-4B ByteLevel BPE)
     * Exact verified disk total: `4,668,816,318 B` (`~4.35 GiB` / `4.3 GB`).
     */
    val FLUX2_KLEIN_4B_PACK = ImageModelPack(
        id = "flux2_klein_4b_qmax",
        displayName = "FLUX.2-klein-4B (Universal ET_N/2 · Flagship)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        isDefault = true,
        defaultSteps = 4,
        peakStageRamMb = 3_027L,
        totalDiskBytes = FLUX2_TOTAL_DISK_BYTES,
        ditFilename = FLUX2_DIT_FILENAME,
        teFilename = FLUX2_TE_FILENAME,
        vaeFilename = FLUX2_VAE_FILENAME,
        description = "Harmony v5.0 flagship 4-step unified text-to-image + photo editing pack (Apache-2.0, universal 8 GB/16 GB ET_N/2 FLUX.2-klein-4B DiT + Qwen3-4B 27L Q8-embed TE + FLUX.2-small-decoder BF16 VAE, ~4.3 GiB).",
        tierBadge = "Flagship · 4-Step (Apache-2.0)",
        tokenizerFilename = FLUX2_TOK_FILENAME,
        legacyDitFilenames = listOf(LEGACY_V40_FLUX2_DIT_FILENAME, "flux2_klein_4b_dit_q8row_fwht64.q4img", "flux2_klein_4b_dit_w8g64.q4img"),
        legacyTeFilenames = listOf(LEGACY_V40_FLUX2_TE_FILENAME, "qwen3_4b_te27_q8row_fwht64.q4img", "qwen3_4b_te_w8g64.q4img"),
        legacyVaeFilenames = listOf(LEGACY_V41_FLUX2_VAE_FILENAME, LEGACY_V40_FLUX2_VAE_FILENAME, "vae_flux2_small_bf16.q4img", "flux2_vae_small_bf16.q4img"),
        recommended = true,
        availableForDownload = true,
        minStreamingStageRamMb = 2_048L,
    )

    /**
     * Legacy v3 compatibility pack (`MIT`, `Ming-Image-0.2-Design` `FP8_E4M3`):
     * Hidden from v4.0.0 downloads (`availableForDownload = false`, `isDefault = false`) while
     * remaining 100% discoverable & runnable for already-installed local files or BYOM imports.
     */
    val MING_IMAGE_02_PACK = ImageModelPack(
        id = "ming_image_02_design_fp8",
        displayName = "Ming-Image-0.2-Design (Legacy Local Compat)",
        licenseSpdx = "MIT",
        commercialAllowed = true,
        isDefault = false,
        defaultSteps = 12,
        peakStageRamMb = 5_200L,
        totalDiskBytes = 17_234_043_413L,
        ditFilename = "ming_image_02_dit_fp8.q4img",
        teFilename = "ming_bailing_te_w4g64.q4img",
        vaeFilename = "qwen_wan_vae_bf16.q4img",
        description = "Legacy v3 local compatibility pack (Ming-Image-0.2-Design FP8, MIT — local BYOM / already-installed files only).",
        tierBadge = "Legacy Compat",
        tokenizerFilename = "mllm_tokenizer.json",
        legacyDitFilenames = listOf("ming_image_02_dit_q8row_fwht64.q4img"),
        legacyTeFilenames = listOf(MING_TE_VISION_FILENAME),
        recommended = false,
        availableForDownload = false,
        minStreamingStageRamMb = 2_048L,
    )

    /**
     * Archived / BYOM-Only Photo-Edit Add-On (`Apache-2.0`, 8-step Lightning `W4_SVD_R128`):
     * Not hosted on the official HF hub (`availableForDownload = false` so no broken download
     * option is shown in UI; local BYOM staging remains supported).
     */
    val FIRERED_EDIT_11_PACK = ImageModelPack(
        id = "firered_edit_11_svd128",
        displayName = "FireRed-Image-Edit-1.1 (Archived · BYOM Only)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        isDefault = false,
        defaultSteps = 8,
        peakStageRamMb = 5_400L, // Double-buffered 8 MiB O_DIRECT streaming keeps RAM <= 5.4 GB
        totalDiskBytes = 17_843_875_840L, // DiT (17,589,579,776 B) + shared WanVAE (254,296,064 B)
        ditFilename = "firered_edit_11_dit_w4svd128.q4img",
        teFilename = "qwen25vl_7b_te_w4g64.q4img",
        vaeFilename = "qwen_wan_vae_bf16.q4img",
        description = "Archived BYOM photo-edit pack (Apache-2.0, local BYOM staging only — not hosted on official HF hub).",
        tierBadge = "Archived · BYOM Only",
        availableForDownload = false,
        minStreamingStageRamMb = 2_048L,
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
        availableForDownload = false,
        minStreamingStageRamMb = 2_048L,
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
        minStreamingStageRamMb = 2_048L,
    )

    /**
     * Single user-facing flagship image model shown in the default consumer picker
     * (`FLUX.2-klein-4B`, Mixed SVD, `Apache-2.0` — zero confusing multi-model picker).
     */
    val consumerCatalogPacks: List<ImageModelPack> = listOf(
        FLUX2_KLEIN_4B_PACK,
    )

    /** Alias preserved for call sites iterating default user-facing Image Studio packs. */
    val primaryDualModePacks: List<ImageModelPack> = consumerCatalogPacks

    /** Legacy compatibility packs hidden from default picker but supported if already installed. */
    val legacyCompatPacks: List<ImageModelPack> = listOf(
        MING_IMAGE_02_PACK,
    )

    val extraPacks: List<ImageModelPack> = listOf(
        FIRERED_EDIT_11_PACK,
    )

    /** Optional multi-layer RGBA decomposition add-ons (local BYOM compatibility only in v4.0.0). */
    val optionalLayerPacks: List<ImageModelPack> = listOf(
        MING_IMAGE_02_LAYER_PACK,
    )

    /**
     * Full loader/discovery registry (`FLUX.2-klein-4B` flagship first, preserving clean
     * compatibility for already-downloaded `Ming-Image-0.2-Design` or BYOM packs).
     */
    val officialPacks: List<ImageModelPack> = listOf(
        FLUX2_KLEIN_4B_PACK,
        MING_IMAGE_02_PACK,
        FIRERED_EDIT_11_PACK,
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
     * Returns the single default Play-legal commercial flagship image pack (`FLUX.2-klein-4B`, `Apache-2.0`).
     */
    fun defaultOfficialPack(): ImageModelPack =
        officialPacks.firstOrNull { it.isDefault && isEligibleForOfficialDownload(it) }
            ?: FLUX2_KLEIN_4B_PACK

    /**
     * Verified built-in live `MidhatN/Harmony-v4` artifacts for the flagship Image Generation pack
     * so downloads stay functional immediately even before a remote `manifest.json` refresh finishes.
     */
    fun builtInVerifiedArtifactsForPack(pack: ImageModelPack): List<ModelArtifact> = when (pack.id) {
        FLUX2_KLEIN_4B_PACK.id -> listOf(
            ModelArtifact(
                id = "img_flux2_klein_4b_dit_v8_universal_8gb_etn2",
                name = "FLUX.2-klein-4B DiT v4.1 Universal 8 GB/16 GB (W4+SVD r32 · ET_N/2 · Apache-2.0)",
                filename = FLUX2_DIT_FILENAME,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = FLUX2_DIT_SIZE_BYTES,
                sha256 = FLUX2_DIT_SHA256,
                description = "Self-contained Q4IM v1 FLUX.2-klein-4B DiT (W4_G64 + rank-32 HVX SVD + ET_N/2 SwiGLU, Apache-2.0) certified for 8 GB & 16 GB Snapdragon devices.",
                generation = ModelGeneration.V8,
                remoteRelativePath = FLUX2_DIT_RELPATH,
            ),
            ModelArtifact(
                id = "img_qwen3_4b_te27_v8_w4g64_cv2_etn2_q8emb",
                name = "Qwen3-4B 27L Text Encoder v4.1 (W4_G64 · ET_N/2 · Q8_G64 Embed · Apache-2.0)",
                filename = FLUX2_TE_FILENAME,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = FLUX2_TE_SIZE_BYTES,
                sha256 = FLUX2_TE_SHA256,
                description = "Self-contained Q4IM v1 Qwen3-4B 27-layer W4_G64 + ET_N/2 + Q8_G64-embed text encoder for FLUX.2-klein-4B (Apache-2.0).",
                generation = ModelGeneration.V8,
                remoteRelativePath = FLUX2_TE_RELPATH,
            ),
            ModelArtifact(
                id = "img_vae_flux2_v5_small_dec_bf16",
                name = "AutoencoderKLFlux2 Small-Decoder VAE v5.0 (Lossless BF16 + Full Encoder · Apache-2.0)",
                filename = FLUX2_VAE_FILENAME,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = FLUX2_VAE_SIZE_BYTES,
                sha256 = FLUX2_VAE_SHA256,
                description = "Lossless BF16 black-forest-labs/FLUX.2-small-decoder VAE (full [128,256,512,512] inpaint encoder + fast [96,192,384,384] decoder, -41.3 MiB vs v4, Apache-2.0).",
                generation = ModelGeneration.V50,
                remoteRelativePath = FLUX2_VAE_RELPATH,
                hfRepoId = ModelCatalog.HF_V5_REPO_ID,
            ),
            ModelArtifact(
                id = "img_flux2_qwen3_tokenizer",
                name = "FLUX.2-klein-4B Qwen3-4B ByteLevel BPE Tokenizer (Apache-2.0)",
                filename = FLUX2_TOK_FILENAME,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = FLUX2_TOK_SIZE_BYTES,
                sha256 = FLUX2_TOK_SHA256,
                description = "Qwen3-4B ByteLevel BPE tokenizer required by Stage 1 FLUX.2-klein-4B text encoding (Apache-2.0).",
                generation = ModelGeneration.V8,
                remoteRelativePath = FLUX2_TOK_RELPATH,
            ),
            ModelArtifact(
                id = "img_taef2_flux2_dec_bf16",
                name = "TAEF2 Live Step-by-Step Preview Decoder v5.0 (BF16 · MIT)",
                filename = V5_TAEF2_PREVIEW_FILENAME,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = V5_TAEF2_PREVIEW_SIZE_BYTES,
                sha256 = V5_TAEF2_PREVIEW_SHA256,
                description = "madebyollin/taef2 pure-C11 latent preview decoder (2.71 MiB, MIT) streaming sharp per-step denoising previews.",
                generation = ModelGeneration.V50,
                remoteRelativePath = V5_TAEF2_PREVIEW_RELPATH,
                hfRepoId = ModelCatalog.HF_V5_REPO_ID,
            ),
            ModelArtifact(
                id = "img_upscaler_quicksrnet_large_4x_bf16",
                name = "QuickSRNetLarge 4× In-App Image Upscaler v5.0 (BF16 · BSD-3-Clause)",
                filename = V5_UPSCALER_QUICKSRNET_FILENAME,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = V5_UPSCALER_QUICKSRNET_SIZE_BYTES,
                sha256 = V5_UPSCALER_QUICKSRNET_SHA256,
                description = "qualcomm/ai-hub-models QuickSRNetLarge 4x super-resolution upscaler (0.90 MiB, BSD-3-Clause, scratch DIV2K).",
                generation = ModelGeneration.V50,
                remoteRelativePath = V5_UPSCALER_QUICKSRNET_RELPATH,
                hfRepoId = ModelCatalog.HF_V5_REPO_ID,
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
     * Computes dynamic first-launch download totals, labels, and Wi-Fi threshold directly from
     * actual catalog byte counts for Core AI plus optional Harmony Image Studio.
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
        val qwenLabel = if (safeQwen > 0L) {
            "~${formatPackSizeGb(safeQwen)}"
        } else {
            "0.0 GB"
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
            if (pack.id == FLUX2_KLEIN_4B_PACK.id) {
                add(V5_TAEF2_PREVIEW_FILENAME)
                add(V5_UPSCALER_QUICKSRNET_FILENAME)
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
     * Resolves the complete verified artifact list for [pack] by merging built-in pinned entries
     * (`MidhatN/Harmony-v5` + immutable `MidhatN/Harmony-v4`) with any valid live remote overrides
     * in [catalog]. Ensures cross-repo v5 manifests (where `MidhatN/Harmony-v5/manifest.json`
     * lists only the 3 new v5 image files while unchanged DiT/TE/tokenizer remain on
     * `MidhatN/Harmony-v4`) always resolve all 6/6 artifacts without dropping unchanged files.
     */
    fun resolveMergedArtifactsForPack(
        pack: ImageModelPack,
        catalog: List<ModelArtifact>,
    ): List<ModelArtifact> {
        if (!isEligibleForOfficialDownload(pack) || !pack.availableForDownload) return emptyList()
        val builtIns = builtInVerifiedArtifactsForPack(pack)
        val fromCatalog = catalogArtifactsForPack(pack, catalog)
        if (builtIns.isEmpty()) return fromCatalog
        val fromCatalogByName = fromCatalog.associateBy { it.filename.lowercase(Locale.ROOT) }
        return builtIns.map { builtIn ->
            val remote = fromCatalogByName[builtIn.filename.lowercase(Locale.ROOT)]
            if (remote != null &&
                remote.sha256.length == 64 &&
                ModelCatalog.isAllowedDownloadUrl(remote.downloadUrl) &&
                remote.hfRepoId.equals(builtIn.hfRepoId, ignoreCase = true)
            ) {
                remote
            } else {
                builtIn
            }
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
        if (pack.id == FLUX2_KLEIN_4B_PACK.id) {
            add(V5_TAEF2_PREVIEW_FILENAME)
            add(V5_UPSCALER_QUICKSRNET_FILENAME)
        }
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
                    requiredRamMb = pack.minStreamingStageRamMb,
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

    /**
     * Discovers a verified `madebyollin/taef2` (`MIT`, `Q4_IMG_ARCH_VAE_TAEF2 = 24`) live
     * step-by-step preview decoder `.q4img` inside [imageDir].
     */
    fun findInstalledTaef2PreviewFile(imageDir: File): File? {
        if (!imageDir.isDirectory) return null
        val candidates = linkedSetOf(File(imageDir, V5_TAEF2_PREVIEW_FILENAME)).apply {
            imageDir.listFiles { f ->
                f.isFile && f.name.endsWith(".q4img", ignoreCase = true) && f.name.contains("taef2", ignoreCase = true)
            }?.sortedBy { it.name.lowercase(Locale.ROOT) }?.let { addAll(it) }
        }
        for (f in candidates) {
            if (!f.isFile) continue
            val check = HarmonyBinaryValidator.validateQ4ImgFile(f, requireCommercialLicense = true)
            if (check.valid && check.imgArchId == HarmonyBinaryValidator.Q4IMG_ARCH_VAE_TAEF2) {
                return f
            }
        }
        return null
    }

    /**
     * Discovers a verified 4× super-resolution upscaler `.q4img` (`BSD-3-Clause`,
     * `QuickSRNetLarge` `arch=30`) inside [imageDir].
     */
    fun findInstalledUpscalerFile(
        imageDir: File,
        @Suppress("UNUSED_PARAMETER")
        choice: com.harmony.qwen4.image.ImageUpscalerModelChoice =
            com.harmony.qwen4.image.ImageUpscalerModelChoice.AUTO,
    ): File? {
        if (!imageDir.isDirectory) return null
        val official = File(imageDir, V5_UPSCALER_QUICKSRNET_FILENAME)
        if (official.isFile) {
            val check = HarmonyBinaryValidator.validateQ4ImgFile(official, requireCommercialLicense = true)
            if (check.valid && check.imgArchId == HarmonyBinaryValidator.Q4IMG_ARCH_SR_QUICKSRNET_L) {
                return official
            }
        }
        val extras = imageDir.listFiles { f ->
            f.isFile && f.name.endsWith(".q4img", ignoreCase = true) && f.name.contains("upscale", ignoreCase = true)
        }?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
        for (f in extras) {
            val check = HarmonyBinaryValidator.validateQ4ImgFile(f, requireCommercialLicense = true)
            if (check.valid && check.imgArchId == HarmonyBinaryValidator.Q4IMG_ARCH_SR_QUICKSRNET_L) {
                return f
            }
        }
        return null
    }
}
