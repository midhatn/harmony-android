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

    /**
     * #1 Play-Store-legal Default Image Studio Champion (`MIT`, `#1` OW T2I 1093 Elo, `#1` Human Anatomy 1062 Elo):
     * Unified T2I + Edit (`FP8` S3-DiT + `W4` BailingMoeV2 TE + `0.25 GB` WanVAE + `12.2 MB` BPE tokenizer = `17,234,043,413 B` / `~16.1 GB`).
     */
    val MING_IMAGE_02_PACK = ImageModelPack(
        id = "ming_image_02_design_fp8",
        displayName = "Ming-Image-0.2-Design (Recommended · #1 Quality)",
        licenseSpdx = "MIT",
        commercialAllowed = true,
        isDefault = true,
        defaultSteps = 12,
        peakStageRamMb = 5_200L, // Fits both 12 GB and 16 GB phones via streaming offload
        totalDiskBytes = 17_234_043_413L, // Exact: 6,175,780,864 + 10,791,755,776 + 254,296,064 + 12,210,709
        ditFilename = "ming_image_02_dit_fp8.q4img",
        teFilename = "ming_bailing_te_w4g64.q4img",
        vaeFilename = "qwen_wan_vae_bf16.q4img",
        description = "Unified text-to-image + editing champion (#1 human anatomy & photorealism, MIT, FP8 DiT + W4 MoE TE + shared 0.25 GB WanVAE).",
        tierBadge = "Default · #1 Quality",
        tokenizerFilename = "mllm_tokenizer.json",
    )

    /**
     * Optional Pro Photo-Edit Add-On (`Apache-2.0`, 8-step Lightning `W4_SVD_R128`, `0.95` ArcFace studio identity lock):
     * Shares the `0.25 GB` WanVAE with Ming-Image-0.2-Design (`+12.6 GB`).
     */
    val FIRERED_EDIT_11_PACK = ImageModelPack(
        id = "firered_edit_11_svd128",
        displayName = "FireRed-Image-Edit-1.1 (Pro Photo-Edit)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        isDefault = false,
        defaultSteps = 8,
        peakStageRamMb = 5_400L, // Double-buffered 8 MiB O_DIRECT streaming keeps RAM <= 5.4 GB
        totalDiskBytes = 13_529_146_982L, // 12.6 GB exact (W4_SVD_R128 DiT + TE + shared WanVAE)
        ditFilename = "firered_edit_11_dit_w4svd128.q4img",
        teFilename = "qwen25vl_7b_te_w4g64.q4img",
        vaeFilename = "qwen_wan_vae_bf16.q4img",
        description = "Studio real-photo identity-preserving editing (0.95 ArcFace lock, 8-step Lightning W4_SVD_R128, Apache-2.0, shares 0.25 GB WanVAE).",
        tierBadge = "Pro Photo-Edit",
    )

    /**
     * Compact / Fast optional pack (`Apache-2.0`, `~7.1 GB`) for storage-conscious devices.
     */
    val FLUX2_KLEIN_4B_PACK = ImageModelPack(
        id = "flux2_klein_4b_qmax",
        displayName = "FLUX.2-klein-4B (Compact · Fast)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        isDefault = false,
        defaultSteps = 4,
        peakStageRamMb = 4_966L, // 4.85 GB sequential peak — fits both 12 GB and 16 GB phones
        totalDiskBytes = 7_620_000_000L, // ~7.1 GB (DiT W8_G64 + Qwen3-4B TE W8_G64 + small-decoder VAE BF16)
        ditFilename = "flux2_klein_4b_dit_w8g64.q4img",
        teFilename = "qwen3_4b_te_w8g64.q4img",
        vaeFilename = "flux2_vae_small_bf16.q4img",
        description = "Compact 4-step text-to-image + photo editing for storage-conscious phones (Apache-2.0, W8_G64 + BF16 globals + FP32 AdaLN).",
        tierBadge = "Compact · Fast",
    )

    val Z_IMAGE_TURBO_PACK = ImageModelPack(
        id = "z_image_turbo_qhigh",
        displayName = "Z-Image-Turbo (Optional Add-On)",
        licenseSpdx = "Apache-2.0",
        commercialAllowed = true,
        isDefault = false,
        defaultSteps = 8,
        peakStageRamMb = 5_400L,
        totalDiskBytes = 6_450_000_000L,
        ditFilename = "z_image_turbo_dit_w6g64.q4img",
        teFilename = "qwen3_4b_te_w8g64.q4img",
        vaeFilename = "flux1_vae_bf16.q4img",
        description = "8-step text-to-image model sharing Qwen3-4B text encoder (Apache-2.0, Q-High W6_G64 + Q8_G64 sensitive layers).",
        tierBadge = "Optional Add-On",
    )

    val officialPacks: List<ImageModelPack> = listOf(
        MING_IMAGE_02_PACK,
        FIRERED_EDIT_11_PACK,
        FLUX2_KLEIN_4B_PACK,
    )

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
     * Returns the default Play-legal commercial image pack (`Apache-2.0` / `MIT`).
     */
    fun defaultOfficialPack(): ImageModelPack =
        officialPacks.firstOrNull { it.isDefault && isEligibleForOfficialDownload(it) }
            ?: MING_IMAGE_02_PACK

    /**
     * Formats byte size consistently in binary GB (1 decimal place, e.g. `"7.1 GB"`).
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
        if (!isEligibleForOfficialDownload(pack)) return emptyList()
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
     * Resolves an installed official commercial image pack (verifying non-empty files + Q4IM headers).
     */
    fun findInstalledOfficialPack(imageDir: File): ResolvedImagePackPaths? {
        if (!imageDir.isDirectory) return null
        for (pack in officialPacks) {
            if (!isEligibleForOfficialDownload(pack)) continue
            val dit = File(imageDir, pack.ditFilename)
            val te = File(imageDir, pack.teFilename)
            val vae = File(imageDir, pack.vaeFilename)
            if (dit.isFile && te.isFile && vae.isFile) {
                val ditOk = HarmonyBinaryValidator.validateQ4ImgFile(dit, requireCommercialLicense = true).valid
                val teOk = HarmonyBinaryValidator.validateQ4ImgFile(te, requireCommercialLicense = true).valid
                val vaeOk = HarmonyBinaryValidator.validateQ4ImgFile(vae, requireCommercialLicense = true).valid
                if (ditOk && teOk && vaeOk) {
                    return ResolvedImagePackPaths(
                        packId = pack.id,
                        displayName = pack.displayName,
                        ditFile = dit,
                        teFile = te,
                        vaeFile = vae,
                        defaultSteps = pack.defaultSteps,
                        requiredRamMb = pack.peakStageRamMb,
                        isByom = false,
                    )
                }
            }
        }
        return null
    }

    /**
     * Validates a user-selected local BYOM `.q4img` pack (permits research/non-commercial licenses
     * strictly for local user imports while rejecting ELF/shared libraries and corrupt headers).
     */
    fun validateByomPack(file: File): HarmonyBinaryValidator.ValidationResult =
        HarmonyBinaryValidator.validateQ4ImgFile(file, requireCommercialLicense = false)
}
