// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Faithfully ported from inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — ling-ui-design/scripts/crop_elements.py & asset-placement.md).
package com.harmony.qwen4.studio

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

enum class AssetGateOutcome(val wire: String) {
    ACCEPTED("accepted"),
    REFINED("refined"),
    GENERATED("generated"),
    OMITTED("omitted"),
    UNRESOLVED("unresolved"),
}

enum class AssetObjectFit(val cssValue: String) {
    COVER("cover"),
    CONTAIN("contain"),
    INTRINSIC("none"),
    BACKGROUND("cover"),
}

data class MaterialRasterRegion(
    val slotName: String,
    val description: String,
    val bbox: PixelRect,
    val isFullBleedBackground: Boolean = false,
    val isEssential: Boolean = true,
    val preferredFit: AssetObjectFit = AssetObjectFit.COVER,
    val outcome: AssetGateOutcome = AssetGateOutcome.UNRESOLVED,
    val placeholderSubstitutionAttempted: Boolean = false,
)

data class PlacementHints(
    val canvasLabel: String,
    val aspectRatio: Double,
    val widthFraction: Double,
    val heightFraction: Double,
    val wideStripReview: Boolean,
    val reviewReason: String?,
)

data class CroppedUiAsset(
    val slotName: String,
    val assetRelPath: String, // e.g., "assets/hero.png"
    val bbox: PixelRect,
    val width: Int,
    val height: Int,
    val fit: AssetObjectFit,
    val hints: PlacementHints,
    val pngBytes: ByteArray,
)

data class AssetGateDecision(
    val passed: Boolean,
    val blockingReasons: List<String>,
    val resolvedAssets: List<CroppedUiAsset>,
)

/**
 * Faithful Kotlin port of `ling-ui-design`'s Asset Gate, device-chrome separator, and physical
 * raster element cropper (`crop_elements.py` + `references/asset-placement.md`).
 *
 * Non-Negotiable Guarantees:
 * - Blocks UI code generation if ANY essential material raster region remains `UNRESOLVED`.
 * - Rejects full-screenshot substitution (`widthFrac >= 0.92 && heightFrac >= 0.92` on a non-background slot)
 *   and improvised gradient/emoji placeholders.
 * - Separates product UI from OS status bar / navigation bar / browser chrome.
 * - Physically crops real raster regions into clean slot-named `assets/<slot>.png` PNG files.
 */
object UiAssetCropper {

    private const val FULL_SCREENSHOT_REJECT_FRAC = 0.92

    /**
     * Separates product UI bounds from OS status bar, browser address bar, and bottom gesture chrome.
     */
    fun stripDeviceChromeBounds(
        imageWidth: Int,
        imageHeight: Int,
        hasMobileStatusBar: Boolean = true,
        hasBrowserAddressBar: Boolean = false,
        hasBottomNavBar: Boolean = true,
    ): PixelRect {
        val w = imageWidth.coerceAtLeast(32)
        val h = imageHeight.coerceAtLeast(32)
        val topInset = when {
            hasBrowserAddressBar -> (h * 0.11).toInt()
            hasMobileStatusBar -> (h * 0.045).toInt()
            else -> 0
        }
        val bottomInset = if (hasBottomNavBar) (h * 0.035).toInt() else 0
        val top = topInset.coerceIn(0, h / 4)
        val bottom = (h - bottomInset).coerceIn(top + 16, h)
        return PixelRect(0, top, w, bottom)
    }

    fun computePlacementHints(box: PixelRect, canvasWidth: Int, canvasHeight: Int): PlacementHints {
        val cw = max(1, canvasWidth).toDouble()
        val ch = max(1, canvasHeight).toDouble()
        val wFrac = box.width / cw
        val hFrac = box.height / ch
        val ratio = round((box.width.toDouble() / max(1, box.height).toDouble()) * 1000.0) / 1000.0
        val mergedStrip = wFrac >= 0.60 && ratio >= 2.5
        return PlacementHints(
            canvasLabel = "${canvasWidth}x$canvasHeight",
            aspectRatio = ratio,
            widthFraction = round(wFrac * 1000.0) / 1000.0,
            heightFraction = round(hFrac * 1000.0) / 1000.0,
            wideStripReview = mergedStrip,
            reviewReason = if (mergedStrip) {
                "wide strip; likely multiple reference slots merged into one region"
            } else {
                null
            },
        )
    }

    /**
     * Enforces the `ling-ui-design` Asset Gate across all declared [regions] and physically crops
     * every `ACCEPTED` / `REFINED` / `GENERATED` region from [sourcePixels] into `assets/<slot>.png`.
     */
    fun evaluateAssetGateAndCrop(
        sourcePixels: IntArray,
        canvasWidth: Int,
        canvasHeight: Int,
        regions: List<MaterialRasterRegion>,
    ): AssetGateDecision {
        val blockers = mutableListOf<String>()
        val crops = mutableListOf<CroppedUiAsset>()
        val seenSlots = hashSetOf<String>()

        for (region in regions) {
            val cleanSlot = sanitizeSlotName(region.slotName)
            if (region.placeholderSubstitutionAttempted) {
                blockers += "Asset gate rejected placeholder/gradient/emoji substitution for slot '$cleanSlot'"
                continue
            }
            when (region.outcome) {
                AssetGateOutcome.UNRESOLVED -> {
                    blockers += "Unresolved material raster region '$cleanSlot' blocks page implementation"
                    continue
                }
                AssetGateOutcome.OMITTED -> {
                    if (region.isEssential) {
                        blockers += "Essential material raster region '$cleanSlot' cannot be silently omitted"
                    }
                    continue
                }
                AssetGateOutcome.ACCEPTED,
                AssetGateOutcome.REFINED,
                AssetGateOutcome.GENERATED,
                -> {
                    val hints = computePlacementHints(region.bbox, canvasWidth, canvasHeight)
                    // Reject using the complete reference screenshot as a non-background UI slot!
                    if (!region.isFullBleedBackground &&
                        hints.widthFraction >= FULL_SCREENSHOT_REJECT_FRAC &&
                        hints.heightFraction >= FULL_SCREENSHOT_REJECT_FRAC
                    ) {
                        blockers += "Rejected full-screenshot substitution for slot '$cleanSlot' (${hints.widthFraction}x${hints.heightFraction})"
                        continue
                    }
                    if (!seenSlots.add(cleanSlot)) {
                        blockers += "Duplicate asset slot name '$cleanSlot'"
                        continue
                    }
                    val expectedPixels = if (canvasWidth > 0 && canvasHeight > 0) {
                        canvasWidth.toLong() * canvasHeight.toLong()
                    } else {
                        -1L
                    }
                    if (expectedPixels <= 0L || sourcePixels.size.toLong() < expectedPixels) {
                        blockers += "Source image buffer too small to crop slot '$cleanSlot'"
                        continue
                    }
                    val cropped = SlideAssetAndBgProcessor.cropTightForegroundAsset(
                        sourcePixels = sourcePixels,
                        width = canvasWidth,
                        height = canvasHeight,
                        box = region.bbox,
                        assetName = cleanSlot,
                        relDir = "assets",
                        marginPx = 0,
                    )
                    crops += CroppedUiAsset(
                        slotName = cleanSlot,
                        assetRelPath = "assets/$cleanSlot.png",
                        bbox = cropped.rect,
                        width = cropped.width,
                        height = cropped.height,
                        fit = region.preferredFit,
                        hints = hints,
                        pngBytes = cropped.pngBytes,
                    )
                }
            }
        }

        return AssetGateDecision(
            passed = blockers.isEmpty(),
            blockingReasons = blockers,
            resolvedAssets = if (blockers.isEmpty()) crops else emptyList(),
        )
    }

    fun sanitizeSlotName(raw: String): String {
        val trimmed = raw.trim()
        val cleaned = trimmed
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .trim('-', '_')
        val hasNonAsciiAlnum = trimmed.any { ch -> ch.code > 0x7F && Character.isLetterOrDigit(ch) }
        if (!hasNonAsciiAlnum) {
            return cleaned.ifEmpty { "asset" }
        }
        val suffix = stableSlotHashHex8(trimmed)
        return if (cleaned.isEmpty()) {
            "asset-$suffix"
        } else {
            "$cleaned-$suffix"
        }
    }

    private fun stableSlotHashHex8(value: String): String {
        var h = 0x811C9DC5L // FNV-1a 32-bit offset basis
        for (b in value.toByteArray(Charsets.UTF_8)) {
            h = (h xor (b.toLong() and 0xFFL)) * 0x01000193L
            h = h and 0xFFFFFFFFL
        }
        return String.format(Locale.ROOT, "%08x", h)
    }
}
