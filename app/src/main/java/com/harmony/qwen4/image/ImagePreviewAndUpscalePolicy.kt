// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.image

import java.util.Locale

/**
 * User-selectable 4× in-app Image Studio upscaler model (`BSD-3-Clause`, `qualcomm/ai-hub-models`,
 * scratch DIV2K, pure-C11 host feathered tiling, zero ONNX Runtime):
 * - [AUTO]: Uses the sole shipped Harmony v5.0 official upscaler (`QuickSRNetLarge 4×`, `0.90 MiB`).
 * - [QUICKSRNET_LARGE_4X]: `QuickSRNetLarge` 4× (`942,080 B`, razor-sharp Arabic/Latin typography & portraits).
 */
enum class ImageUpscalerModelChoice(val wire: String) {
    AUTO("auto"),
    QUICKSRNET_LARGE_4X("quicksrnet_large_4x");

    companion object {
        val DEFAULT: ImageUpscalerModelChoice = AUTO

        fun fromWire(raw: String?): ImageUpscalerModelChoice =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

/**
 * Pure JVM-testable runtime policy & validation guards for Harmony v5.0 Image Studio upgrades:
 * - `madebyollin/taef2` (`MIT`, `2.71 MiB`) live step-by-step latent preview decoder (`Q4IM`).
 * - `QuickSRNetLarge` (`BSD-3-Clause`, `0.90 MiB`, scratch DIV2K) 4× in-app upscaler (`Q4IM`).
 */
object ImagePreviewAndUpscalePolicy {
    const val UPSCALE_FACTOR_NONE: Int = 1
    const val UPSCALE_FACTOR_4X: Int = 4
    val ALLOWED_UPSCALE_FACTORS: Set<Int> = setOf(UPSCALE_FACTOR_NONE, UPSCALE_FACTOR_4X)

    const val MIN_UPSCALE_INPUT_SIDE_PX: Int = 64
    const val MAX_UPSCALE_INPUT_SIDE_PX: Int = 1_024
    const val MAX_UPSCALE_OUTPUT_SIDE_PX: Int = 4_096
    const val DEFAULT_UPSCALE_TILE_PX: Int = 256
    const val DEFAULT_UPSCALE_OVERLAP_PX: Int = 16

    // Zero-JNI-ABI-break `:image` runtime env vars (synced 1:1 with src_img/q4_img_runtime.c)
    const val ENV_IMG_TAEF2_PATH: String = "HARMONY_IMG_TAEF2_PATH"
    const val ENV_IMG_UPSCALE_PATH: String = "HARMONY_IMG_UPSCALE_PATH"
    const val ENV_IMG_UPSCALE_FACTOR: String = "HARMONY_IMG_UPSCALE_FACTOR"
    const val ENV_IMG_UPSCALE_TILE_PX: String = "HARMONY_IMG_UPSCALE_TILE_PX"

    /**
     * Validates an upscale request fail-closed so oversized inputs cannot OOM mobile `:image`.
     * Returns `null` when valid, or a descriptive error string when rejected.
     */
    fun validateUpscaleRequest(
        inputWidth: Int,
        inputHeight: Int,
        scaleFactor: Int = UPSCALE_FACTOR_4X,
    ): String? {
        if (scaleFactor !in ALLOWED_UPSCALE_FACTORS || scaleFactor == UPSCALE_FACTOR_NONE) {
            return "Unsupported upscale factor: $scaleFactor (expected 4x)."
        }
        if (inputWidth < MIN_UPSCALE_INPUT_SIDE_PX || inputHeight < MIN_UPSCALE_INPUT_SIDE_PX) {
            return "Image too small to upscale (${inputWidth}x$inputHeight; min ${MIN_UPSCALE_INPUT_SIDE_PX}px)."
        }
        val outW = inputWidth.toLong() * scaleFactor.toLong()
        val outH = inputHeight.toLong() * scaleFactor.toLong()
        if (inputWidth > MAX_UPSCALE_INPUT_SIDE_PX ||
            inputHeight > MAX_UPSCALE_INPUT_SIDE_PX ||
            outW > MAX_UPSCALE_OUTPUT_SIDE_PX.toLong() ||
            outH > MAX_UPSCALE_OUTPUT_SIDE_PX.toLong()
        ) {
            return "Upscale output ${outW}x$outH exceeds safe mobile limit (${MAX_UPSCALE_OUTPUT_SIDE_PX}px)."
        }
        return null
    }

    /**
     * Computes target upscaled output dimensions `(width * factor, height * factor)` clamped safely.
     */
    fun computeUpscaledDimensions(
        inputWidth: Int,
        inputHeight: Int,
        scaleFactor: Int = UPSCALE_FACTOR_4X,
    ): Pair<Int, Int> {
        val f = if (scaleFactor in ALLOWED_UPSCALE_FACTORS) scaleFactor else UPSCALE_FACTOR_NONE
        val outW = (inputWidth.toLong() * f.toLong()).coerceIn(1L, MAX_UPSCALE_OUTPUT_SIDE_PX.toLong()).toInt()
        val outH = (inputHeight.toLong() * f.toLong()).coerceIn(1L, MAX_UPSCALE_OUTPUT_SIDE_PX.toLong()).toInt()
        return outW to outH
    }

    /**
     * Formats an honest resolution summary label (e.g. `"512×512 → 2048×2048 (4×)"`).
     */
    fun formatUpscaleResolutionSummary(
        inputWidth: Int,
        inputHeight: Int,
        scaleFactor: Int = UPSCALE_FACTOR_4X,
    ): String {
        val (outW, outH) = computeUpscaledDimensions(inputWidth, inputHeight, scaleFactor)
        return String.format(Locale.US, "%d×%d → %d×%d (%d×)", inputWidth, inputHeight, outW, outH, scaleFactor)
    }
}
