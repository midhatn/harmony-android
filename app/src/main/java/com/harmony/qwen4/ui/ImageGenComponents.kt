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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.models.ImageModelCatalog
import kotlinx.coroutines.delay

/**
 * UI progress snapshot rendered inside a chat message while local image generation runs.
 */
data class ImageGenerationUiState(
    val jobId: String,
    val phase: ImageGenPhase,
    val step: Int = 0,
    val totalSteps: Int = 4,
    val aspectRatio: String = "1:1",
    val previewBitmap: Bitmap? = null,
    val statusDetail: String = "",
)

private fun aspectFloat(aspectRatio: String): Float = when (aspectRatio.trim()) {
    "16:9" -> 16f / 9f
    "9:16" -> 9f / 16f
    "4:3" -> 4f / 3f
    "3:4" -> 3f / 4f
    else -> 1f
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
    val ratio = remember(genState.aspectRatio) { aspectFloat(genState.aspectRatio) }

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

    val phaseText = when (genState.phase) {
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
        ImageGenPhase.REVIEWING_DETAILS -> ig.phaseReviewingDetails
        ImageGenPhase.RETRYING_IMAGE -> ig.phaseRetryingImage
        else -> genState.statusDetail.ifBlank { ig.phasePreparingEngine }
    }

    val progressFraction = when (genState.phase) {
        ImageGenPhase.DRAFTING_SCENE -> 0.12f
        ImageGenPhase.PREPARING_ENGINE -> 0.25f
        ImageGenPhase.CREATING_IMAGE, ImageGenPhase.RETRYING_IMAGE -> {
            val s = genState.step.coerceAtLeast(0).toFloat()
            val t = genState.totalSteps.coerceAtLeast(1).toFloat()
            (0.25f + 0.65f * (s / t)).coerceIn(0.25f, 0.92f)
        }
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
                    .aspectRatio(ratio.coerceIn(0.65f, 1.85f))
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
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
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

            LinearProgressIndicator(
                progress = { progressFraction },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * Play-Store-compliant inline generated image card:
 * - Lossless PNG preview + haptic reveal
 * - Subtle "AI-generated locally" / "مُولَّد بالذكاء الاصطناعي محلياً" badge
 * - 1-Tap Save to Gallery (`Pictures/Harmony`, 0 storage perms), Share (`image/png`), Edit / Fix, and Flag/Report
 */
@Composable
fun GeneratedImageResultCard(
    mediaRef: String,
    aspectRatio: String = "1:1",
    onOpenLightbox: () -> Unit,
    onSaveToGallery: () -> Unit,
    onShareImage: () -> Unit,
    onEditFix: () -> Unit,
    onReportImage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val strings = LocalAppStrings.current
    val ig = strings.imageGen
    val ratio = remember(aspectRatio) { aspectFloat(aspectRatio) }

    val imageBitmap by produceState<ImageBitmap?>(initialValue = null, key1 = mediaRef) {
        value = MediaCache.loadFullBitmapAsync(context, mediaRef, maxDim = 1280)?.asImageBitmap()
    }

    LaunchedEffect(imageBitmap != null) {
        if (imageBitmap != null) {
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
                    .aspectRatio(ratio.coerceIn(0.65f, 1.85f))
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable(onClick = onOpenLightbox),
            ) {
                val bmp = imageBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = ig.aiGeneratedBadge,
                        contentScale = ContentScale.Crop,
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
            }

            // Clean 1-tap action strip: Save | Share | Edit / Fix | Report
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onSaveToGallery,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(ig.saveToGalleryLabel, style = MaterialTheme.typography.labelSmall)
                }
                TextButton(
                    onClick = onShareImage,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(strings.artifactShareLabel, style = MaterialTheme.typography.labelSmall)
                }
                TextButton(
                    onClick = onEditFix,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(ig.editFixLabel, style = MaterialTheme.typography.labelSmall)
                }
                TextButton(
                    onClick = onReportImage,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Icon(Icons.Default.Flag, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(ig.reportImageLabel, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

/**
 * Just-in-Time inline prompt shown when a user asks to generate an image before installing
 * the optional Apache-2.0 FLUX.2-klein-4B image pack (zero impact on the 21 GB base setup).
 */
@Composable
fun ImagePackInstallPromptCard(
    onOpenModels: () -> Unit,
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
                    text = "${ig.onboardingImagePackTitle} (+$sizeGb)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = ig.installPackCardBody,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = ig.installPackWifiHintFor(strings.isArabic, sizeGb),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(2.dp))
            Button(
                onClick = onOpenModels,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("${ig.modelsImageStudioInstallBtnPrefix} (+$sizeGb)")
            }
            OutlinedButton(
                onClick = onOpenModels,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(ig.importByomImagePackBtn)
            }
        }
    }
}
