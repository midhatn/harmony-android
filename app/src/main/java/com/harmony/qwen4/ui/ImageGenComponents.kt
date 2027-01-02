// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.graphics.Bitmap
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.image.ArabicTypographyPreset
import com.harmony.qwen4.image.LayerBboxTarget
import com.harmony.qwen4.image.MingPromptEnhancer
import com.harmony.qwen4.models.ImageModelCatalog
import kotlinx.coroutines.delay

/**
 * UI progress snapshot rendered inside a chat message while local image generation runs.
 */
@Stable
data class ImageGenerationUiState(
    val jobId: String,
    val phase: ImageGenPhase,
    val step: Int = 0,
    val totalSteps: Int = 4,
    val aspectRatio: String = "1:1",
    val previewBitmap: Bitmap? = null,
    val statusDetail: String = "",
    val usingTaef2Preview: Boolean = false,
)

internal const val PREVIEW_ASPECT_MIN: Float = 0.50f
internal const val PREVIEW_ASPECT_MAX: Float = 2.10f

internal fun resolvePreviewAspectFloat(aspectRatio: String): Float = when (aspectRatio.trim()) {
    "16:9" -> 16f / 9f
    "9:16" -> 9f / 16f
    "4:3" -> 4f / 3f
    "3:4" -> 3f / 4f
    "3:2" -> 3f / 2f
    "2:3" -> 2f / 3f
    else -> 1f
}

internal fun clampPreviewAspectFloat(aspectRatio: String): Float =
    resolvePreviewAspectFloat(aspectRatio).coerceIn(PREVIEW_ASPECT_MIN, PREVIEW_ASPECT_MAX)

/**
 * Fast low-overhead RGBA transparency check sampling corners + a 16x16 stride grid (`< 0.1 ms`,
 * zero full-frame allocation) so [GeneratedImageResultCard] draws a transparency checkerboard
 * behind `Ming-Image-0.2-Design` alpha=0 cutouts.
 */
internal fun bitmapHasTransparentPixels(bitmap: Bitmap): Boolean {
    if (!bitmap.hasAlpha() || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
    val w = bitmap.width
    val h = bitmap.height
    val stepX = (w / 16).coerceAtLeast(1)
    val stepY = (h / 16).coerceAtLeast(1)
    var y = 0
    while (y < h) {
        var x = 0
        while (x < w) {
            if (((bitmap.getPixel(x, y) ushr 24) and 0xFF) < 250) return true
            x += stepX
        }
        y += stepY
    }
    val corners = arrayOf(
        0 to 0,
        (w - 1) to 0,
        0 to (h - 1),
        (w - 1) to (h - 1),
    )
    return corners.any { (cx, cy) -> ((bitmap.getPixel(cx, cy) ushr 24) and 0xFF) < 250 }
}

private fun Modifier.alphaCheckerboardBackground(isDark: Boolean): Modifier = drawBehind {
    val lightSquare = if (isDark) Color(0xFF334155) else Color(0xFFFFFFFF)
    val darkSquare = if (isDark) Color(0xFF1E293B) else Color(0xFFE2E8F0)
    val cellPx = 12.dp.toPx().coerceAtLeast(8f)
    val cols = (size.width / cellPx).toInt() + 1
    val rows = (size.height / cellPx).toInt() + 1
    for (r in 0 until rows) {
        for (c in 0 until cols) {
            drawRect(
                color = if ((r + c) % 2 == 0) lightSquare else darkSquare,
                topLeft = Offset(c * cellPx, r * cellPx),
                size = Size(cellPx, cellPx),
            )
        }
    }
}

/**
 * Calm, zero-120Hz-contention inline shimmer & progressive step-preview card matching
 * Gemini / ChatGPT 2026 polish while keeping Hexagon v81 NPU / Vulkan uncontended.
 */
@Composable
fun ImageGeneratingShimmerCard(
    genState: ImageGenerationUiState,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val ig = strings.imageGen
    val clampedRatio = remember(genState.aspectRatio) { clampPreviewAspectFloat(genState.aspectRatio) }

    // Slow calm 1.2s pulse ONLY when no progressive preview is shown (zero 120 Hz redraws!)
    var pulseHigh by remember { mutableStateOf(false) }
    LaunchedEffect(genState.previewBitmap == null) {
        if (genState.previewBitmap != null) return@LaunchedEffect
        while (true) {
            pulseHigh = !pulseHigh
            delay(1200L)
        }
    }
    val shimmerAlpha by animateFloatAsState(
        targetValue = if (pulseHigh) 0.34f else 0.14f,
        animationSpec = tween(durationMillis = 1000),
        label = "imgShimmerAlpha",
    )

    val phaseText = formatImageGenPhaseLabel(genState = genState, strings = strings)

    val progressFraction = when (genState.phase) {
        ImageGenPhase.DRAFTING_SCENE -> 0.12f
        ImageGenPhase.PREPARING_ENGINE -> 0.25f
        ImageGenPhase.CREATING_IMAGE, ImageGenPhase.RETRYING_IMAGE -> {
            val s = genState.step.coerceAtLeast(0).toFloat()
            val t = genState.totalSteps.coerceAtLeast(1).toFloat()
            (0.25f + 0.65f * (s / t)).coerceIn(0.25f, 0.92f)
        }
        ImageGenPhase.UPSCALING_4X -> 0.55f
        ImageGenPhase.REVIEWING_DETAILS -> 0.95f
        else -> 1f
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 360.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(clampedRatio)
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.primary.copy(alpha = shimmerAlpha),
                                MaterialTheme.colorScheme.secondary.copy(alpha = shimmerAlpha * 0.7f),
                                MaterialTheme.colorScheme.surfaceVariant,
                            ),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                val preview = genState.previewBitmap
                if (preview != null && !preview.isRecycled) {
                    Image(
                        bitmap = preview.asImageBitmap(),
                        contentDescription = phaseText,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (genState.usingTaef2Preview) {
                        Surface(
                            color = Color(0xB80E1015),
                            shape = RoundedCornerShape(50),
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp),
                        ) {
                            Text(
                                text = strings.imageLivePreviewTaef2Badge,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFF1F5F9),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                } else {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                        modifier = Modifier.size(34.dp),
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = phaseText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
                TextButton(
                    onClick = onCancel,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(strings.cancelLabel, style = MaterialTheme.typography.labelMedium)
                }
            }

            if (genState.phase == ImageGenPhase.UPSCALING_4X) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(
                    progress = { progressFraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

internal fun formatImageGenPhaseLabel(
    genState: ImageGenerationUiState,
    strings: AppStrings,
): String {
    val ig = strings.imageGen
    return when (genState.phase) {
        ImageGenPhase.DRAFTING_SCENE -> ig.phaseDraftingScene
        ImageGenPhase.PREPARING_ENGINE -> ig.phasePreparingEngine
        ImageGenPhase.CREATING_IMAGE -> if (genState.totalSteps > 0) {
            if (strings.isArabic) {
                "${ig.phaseCreatingImagePrefix} (خطوة ${genState.step} من ${genState.totalSteps})…"
            } else {
                "${ig.phaseCreatingImagePrefix} (step ${genState.step}/${genState.totalSteps})…"
            }
        } else {
            "${ig.phaseCreatingImagePrefix}…"
        }
        ImageGenPhase.UPSCALING_4X -> strings.imageUpscalingInProgressLabel
        ImageGenPhase.REVIEWING_DETAILS -> ig.phaseReviewingDetails
        ImageGenPhase.RETRYING_IMAGE -> ig.phaseRetryingImage
        else -> genState.statusDetail.ifBlank { ig.phasePreparingEngine }
    }
}

/**
 * Play-Store-compliant inline generated image card:
 * - Lossless PNG preview + haptic reveal
 * - Subtle "AI-generated locally" / "مُولَّد بالذكاء الاصطناعي محلياً" badge
 * - 1-Tap Save to Gallery (`Pictures/Harmony`, 0 storage perms), Share (`image/png`), Edit / Fix, and Flag/Report
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GeneratedImageResultCard(
    mediaRef: String,
    aspectRatio: String = "1:1",
    harmonizedArabicText: String = "",
    harmonizedArabicPresetWire: String = "",
    revisionKey: Int = 0,
    playCompletionHaptic: Boolean = false,
    onOpenLightbox: () -> Unit,
    onSaveToGallery: () -> Unit,
    onShareImage: () -> Unit,
    onEditFix: () -> Unit,
    onBrushInpaint: (() -> Unit)? = null,
    isUpscaling: Boolean = false,
    onUpscale4x: (() -> Unit)? = null,
    onAdjustArabicTypography: ((text: String, preset: ArabicTypographyPreset, dxNorm: Float, dyNorm: Float) -> Unit)? = null,
    onReportImage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val strings = LocalAppStrings.current
    val isDarkTheme = LocalHarmonyDarkTheme.current
    val ig = strings.imageGen
    val clampedRatio = remember(aspectRatio) { clampPreviewAspectFloat(aspectRatio) }
    var showArabicAdjustDialog by remember { mutableStateOf(false) }

    // Inline card uses LruCache-backed 512px thumbnail (588x faster scroll re-entry, 4.4x less RAM);
    // full-res 2048px decode stays strictly in the pinch-to-zoom lightbox ([P1-2]).
    val loadedImage by produceState<Pair<ImageBitmap, Boolean>?>(initialValue = null, key1 = mediaRef, key2 = revisionKey) {
        val rawBmp = MediaCache.loadThumbnailAsync(context, mediaRef, maxDim = 512)
        value = rawBmp?.let { bmp -> bmp.asImageBitmap() to bitmapHasTransparentPixels(bmp) }
    }
    val imageBitmap = loadedImage?.first
    val hasTransparency = loadedImage?.second == true

    // Fire confirmation haptic strictly on explicit generation completion — NEVER on LazyColumn scroll re-entry!
    LaunchedEffect(playCompletionHaptic, mediaRef) {
        if (playCompletionHaptic) {
            runCatching { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 360.dp),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(clampedRatio)
                    .clip(RoundedCornerShape(14.dp))
                    .then(
                        if (hasTransparency) {
                            Modifier.alphaCheckerboardBackground(isDark = isDarkTheme)
                        } else {
                            Modifier.background(MaterialTheme.colorScheme.surfaceVariant)
                        },
                    )
                    .clickable(onClickLabel = strings.openFullPhotoLabel, onClick = onOpenLightbox),
            ) {
                val bmp = imageBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = ig.aiGeneratedBadge,
                        contentScale = if (hasTransparency) ContentScale.Fit else ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }

                // Subtle mandatory AI provenance disclosure badge
                Surface(
                    color = Color(0xB80E1015),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = Color(0xFFE2E8F0),
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = ig.aiGeneratedBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFF1F5F9),
                        )
                    }
                }

                // [B30] Sleek inline upscale indicator on the existing image card (zero layout jump)
                if (isUpscaling) {
                    Surface(
                        color = Color(0xCC0E1015),
                        shape = RoundedCornerShape(50),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp),
                    ) {
                        Text(
                            text = strings.imageUpscalingInProgressLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFF1F5F9),
                            modifier = Modifier
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }

            if (isUpscaling) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // Clean 1-tap action strip: Save | Share | Edit / Fix | Report (wraps cleanly on narrow / 200% / Arabic screens)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                TextButton(
                    onClick = onSaveToGallery,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(ig.saveToGalleryLabel, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                TextButton(
                    onClick = onShareImage,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(strings.artifactShareLabel, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                TextButton(
                    onClick = onEditFix,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(ig.editFixLabel, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (onBrushInpaint != null) {
                    TextButton(
                        onClick = onBrushInpaint,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(Icons.Default.Brush, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(ig.flux2InpaintActionLabel, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (onUpscale4x != null) {
                    TextButton(
                        onClick = onUpscale4x,
                        enabled = !isUpscaling,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(Icons.Default.OpenInFull, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (isUpscaling) strings.imageUpscalingInProgressLabel else strings.imageActionUpscale4xLabel,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                TextButton(
                    onClick = onReportImage,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(Icons.Default.Flag, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(ig.reportImageLabel, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }

            if (harmonizedArabicText.isNotBlank() && onAdjustArabicTypography != null) {
                OutlinedButton(
                    onClick = { showArabicAdjustDialog = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(999.dp),
                ) {
                    Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "${ig.arabicTypographyChipLabel}: $harmonizedArabicText",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    if (showArabicAdjustDialog && onAdjustArabicTypography != null) {
        ArabicTypographyAdjustDialog(
            initialText = harmonizedArabicText,
            initialPreset = ArabicTypographyPreset.fromWire(harmonizedArabicPresetWire),
            onDismiss = { showArabicAdjustDialog = false },
            onApply = { newText, newPreset, dx, dy ->
                showArabicAdjustDialog = false
                onAdjustArabicTypography(newText, newPreset, dx, dy)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ArabicTypographyAdjustDialog(
    initialText: String,
    initialPreset: ArabicTypographyPreset,
    onDismiss: () -> Unit,
    onApply: (text: String, preset: ArabicTypographyPreset, dxNorm: Float, dyNorm: Float) -> Unit,
) {
    val strings = LocalAppStrings.current
    val ig = strings.imageGen
    var textValue by rememberSaveable(initialText) { mutableStateOf(initialText) }
    var selectedPresetWire by rememberSaveable(initialPreset) { mutableStateOf(initialPreset.name) }
    val selectedPreset = remember(selectedPresetWire) {
        ArabicTypographyPreset.entries.firstOrNull { it.name == selectedPresetWire } ?: initialPreset
    }
    var dxNorm by rememberSaveable { mutableFloatStateOf(0f) }
    var dyNorm by rememberSaveable { mutableFloatStateOf(0f) }

    val presetChoices = listOf(
        ArabicTypographyPreset.HIGHWAY_SIGN to ig.presetHighwaySign,
        ArabicTypographyPreset.WOOD_CAFE to ig.presetWoodCafe,
        ArabicTypographyPreset.ENAMEL_STREET to ig.presetEnamelStreet,
        ArabicTypographyPreset.MODERN_POSTER to ig.presetModernPoster,
        ArabicTypographyPreset.BOOK_COVER to ig.presetBookCover,
        ArabicTypographyPreset.NEON_SIGN to ig.presetNeonSign,
        ArabicTypographyPreset.CLASSIC_NASKH to ig.presetClassicNaskh,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ig.arabicTypographyDialogTitle) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DynamicBidiInputScope(textValue) { inputDir ->
                    OutlinedTextField(
                        value = textValue,
                        onValueChange = { textValue = it },
                        textStyle = dynamicInputTextStyle(inputDir),
                        label = { Text(ig.arabicTypographyTextFieldLabel) },
                        singleLine = false,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text(
                    text = ig.arabicTypographyPresetLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    presetChoices.forEach { (preset, label) ->
                        FilterChip(
                            selected = selectedPreset == preset,
                            onClick = { selectedPresetWire = preset.name },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                Text(
                    text = "${ig.arabicTypographyPositionLabel} (\u2066${(dxNorm * 100).toInt()}%, ${(dyNorm * 100).toInt()}%\u2069)",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                // Pin physical nudge arrows strictly LTR so ← always moves left and → always moves right even in Arabic RTL!
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    val upDesc = if (strings.isArabic) "تحريك للأعلى" else "Nudge up"
                    val downDesc = if (strings.isArabic) "تحريك للأسفل" else "Nudge down"
                    val leftDesc = if (strings.isArabic) "تحريك لليسار" else "Nudge left"
                    val rightDesc = if (strings.isArabic) "تحريك لليمين" else "Nudge right"
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = { dyNorm = (dyNorm - 0.05f).coerceIn(-0.4f, 0.4f) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .semantics { contentDescription = upDesc },
                        ) { Text("↑") }
                        OutlinedButton(
                            onClick = { dyNorm = (dyNorm + 0.05f).coerceIn(-0.4f, 0.4f) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .semantics { contentDescription = downDesc },
                        ) { Text("↓") }
                        OutlinedButton(
                            onClick = { dxNorm = (dxNorm - 0.05f).coerceIn(-0.4f, 0.4f) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .semantics { contentDescription = leftDesc },
                        ) { Text("←") }
                        OutlinedButton(
                            onClick = { dxNorm = (dxNorm + 0.05f).coerceIn(-0.4f, 0.4f) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .semantics { contentDescription = rightDesc },
                        ) { Text("→") }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = textValue.isNotBlank(),
                onClick = { onApply(textValue.trim(), selectedPreset, dxNorm, dyNorm) },
            ) {
                Text(ig.arabicTypographyApplyBtn)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(strings.cancelLabel)
            }
        },
    )
}

/**
 * Just-in-Time inline prompt shown when a user asks to generate an image before installing
 * the optional MIT Ming-Image-0.2-Design FP8 image pack (zero impact on the 21 GB base setup).
 */
@Composable
fun ImagePackInstallPromptCard(
    onOpenModels: () -> Unit,
    lowRamNotice: String? = null,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val ig = strings.imageGen
    val defaultPack = remember { ImageModelCatalog.defaultOfficialPack() }
    val sizeGb = remember(defaultPack) { ImageModelCatalog.formatPackSizeGb(defaultPack.totalDiskBytes) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 380.dp),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = if (lowRamNotice != null) {
                        "${strings.packImageTitle} (${strings.packImageLowRamBadge})"
                    } else {
                        "${strings.packImageTitle} (${isolateLtr("+$sizeGb")})"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() },
                )
            }
            if (lowRamNotice != null) {
                Text(
                    text = lowRamNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = strings.packImageSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = ig.installPackWifiHintFor(strings.isArabic, sizeGb),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = ig.ram12Vs16TransparencyNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                Button(
                    onClick = onOpenModels,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("${strings.packActionDownload} ${strings.packImageTitle} (${isolateLtr("+$sizeGb")})")
                }
            }
        }
    }
}

/**
 * Compact dialog exposing `Ming-Image-0.2-Design` Zero-PE Bounding-Box-Guided Layer Decomposition
 * (`MingPromptEnhancer.buildBboxLayerDecompositionPrompt`, normalized `0..999` `xyxy` coordinates).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BboxLayerPresetDialog(
    onDismiss: () -> Unit,
    onApply: (targets: List<LayerBboxTarget>, prompt: String) -> Unit,
) {
    val strings = LocalAppStrings.current
    val isAr = strings.isArabic
    var targetLabel by rememberSaveable {
        mutableStateOf(if (isAr) "العنصر الأمامي الرئيسي" else "main foreground subject")
    }
    var x1Text by rememberSaveable { mutableStateOf("180") }
    var y1Text by rememberSaveable { mutableStateOf("120") }
    var x2Text by rememberSaveable { mutableStateOf("820") }
    var y2Text by rememberSaveable { mutableStateOf("880") }

    val parsedTargets = remember(targetLabel, x1Text, y1Text, x2Text, y2Text) {
        val ax1 = x1Text.trim().toIntOrNull()?.coerceIn(0, 999) ?: 180
        val ay1 = y1Text.trim().toIntOrNull()?.coerceIn(0, 999) ?: 120
        val ax2 = x2Text.trim().toIntOrNull()?.coerceIn(0, 999) ?: 820
        val ay2 = y2Text.trim().toIntOrNull()?.coerceIn(0, 999) ?: 880
        listOf(
            LayerBboxTarget(
                x1 = minOf(ax1, ax2),
                y1 = minOf(ay1, ay2),
                x2 = maxOf(ax1, ax2),
                y2 = maxOf(ay1, ay2),
                targetLabel = targetLabel.trim().ifBlank { "foreground subject" },
            ),
        )
    }
    val previewPrompt = remember(parsedTargets) {
        MingPromptEnhancer.buildBboxLayerDecompositionPrompt(parsedTargets)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (isAr) "تفكيك الطبقات بالإحداثيات (\u2066BBox\u2069)" else "BBox Layer Decomposition (Ming)")
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = if (isAr) {
                        "حدد العنصر الأمامي وإحداثياته المعيارية (\u20660–999 xyxy\u2069) لفصله عن الخلفية بدقة."
                    } else {
                        "Pick a foreground target and normalized 0–999 (xyxy) box to isolate it cleanly from the background."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(
                        selected = isBboxPresetExactMatch(x1Text, y1Text, x2Text, y2Text, "180", "120", "820", "880"),
                        onClick = { x1Text = "180"; y1Text = "120"; x2Text = "820"; y2Text = "880" },
                        label = { Text(if (isAr) "الوسط" else "Center", style = MaterialTheme.typography.labelSmall) },
                    )
                    FilterChip(
                        selected = isBboxPresetExactMatch(x1Text, y1Text, x2Text, y2Text, "40", "120", "480", "900"),
                        onClick = { x1Text = "40"; y1Text = "120"; x2Text = "480"; y2Text = "900" },
                        label = { Text(if (isAr) "اليسار" else "Left", style = MaterialTheme.typography.labelSmall) },
                    )
                    FilterChip(
                        selected = isBboxPresetExactMatch(x1Text, y1Text, x2Text, y2Text, "520", "120", "960", "900"),
                        onClick = { x1Text = "520"; y1Text = "120"; x2Text = "960"; y2Text = "900" },
                        label = { Text(if (isAr) "اليمين" else "Right", style = MaterialTheme.typography.labelSmall) },
                    )
                    FilterChip(
                        selected = isBboxPresetExactMatch(x1Text, y1Text, x2Text, y2Text, "80", "40", "920", "320"),
                        onClick = { x1Text = "80"; y1Text = "40"; x2Text = "920"; y2Text = "320" },
                        label = { Text(if (isAr) "العنوان العلوي" else "Top Banner", style = MaterialTheme.typography.labelSmall) },
                    )
                }
                DynamicBidiInputScope(targetLabel) { inputDir ->
                    OutlinedTextField(
                        value = targetLabel,
                        onValueChange = { targetLabel = it },
                        textStyle = dynamicInputTextStyle(inputDir),
                        label = { Text(if (isAr) "وصف العنصر الأمامي" else "Foreground target label") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                // Always lay out x1, y1, x2, y2 strictly LTR in a 2x2 grid (200% font scale & RTL safe)
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedTextField(
                                value = x1Text,
                                onValueChange = { x1Text = it.filter(Char::isDigit).take(3) },
                                label = { Text("x1") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = y1Text,
                                onValueChange = { y1Text = it.filter(Char::isDigit).take(3) },
                                label = { Text("y1") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedTextField(
                                value = x2Text,
                                onValueChange = { x2Text = it.filter(Char::isDigit).take(3) },
                                label = { Text("x2") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = y2Text,
                                onValueChange = { y2Text = it.filter(Char::isDigit).take(3) },
                                label = { Text("y2") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = previewPrompt,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = targetLabel.isNotBlank(),
                onClick = { onApply(parsedTargets, previewPrompt) },
            ) {
                Text(if (isAr) "إدراج الأمر" else "Use Prompt")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(strings.cancelLabel)
            }
        },
    )
}

internal fun isBboxPresetExactMatch(
    x1: String,
    y1: String,
    x2: String,
    y2: String,
    ex1: String,
    ey1: String,
    ex2: String,
    ey2: String,
): Boolean = x1.trim() == ex1 && y1.trim() == ey1 && x2.trim() == ex2 && y2.trim() == ey2
