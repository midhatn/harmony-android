// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.image.Flux2BrushPoint
import com.harmony.qwen4.image.Flux2BrushStroke
import com.harmony.qwen4.image.Flux2InpaintCanvasPlanner
import com.harmony.qwen4.image.Flux2MaskRasterizer
import com.harmony.qwen4.image.Flux2StudioConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Interactive clean-room `v4.2` **FLUX.2 Brush-Mask Inpainting & Snapback Studio** dialog:
 * - Paint an edit mask directly over any generated or selected photo (Brush / Eraser / Size / Undo / Clear)
 * - Toggle **Snapback Background Pixel Lock** (`PSNR = ∞` on 100% of unpainted pixels)
 * - Adjust **Edit Strength (`--denoise`)**, **Mask Feather (`--mask-feather`)**,
 *   **Face Refine (`--facefix`)**, and **Differential Diffusion (`--diff-diffusion`)**
 * - Full English + Arabic RTL support with LTR isolates around percentages/dimensions and `>= 48.dp` targets.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Flux2InpaintEditorDialog(
    canvasMediaRef: String,
    initialSnapbackLock: Boolean,
    initialFacefix: Boolean,
    initialDiffDiffusion: Boolean,
    onDismiss: () -> Unit,
    onApplyInpaint: (
        prompt: String,
        strokes: List<Flux2BrushStroke>,
        canvasWidth: Int,
        canvasHeight: Int,
        denoiseStrength: Float,
        maskFeatherPx: Int,
        snapbackLock: Boolean,
        diffDiffusion: Boolean,
        facefixEnabled: Boolean,
    ) -> Unit,
) {
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    val ig = strings.imageGen

    var isLoading by remember(canvasMediaRef) { mutableStateOf(true) }
    var sourceBitmap by remember(canvasMediaRef) { mutableStateOf<Bitmap?>(null) }
    var imageBitmap by remember(canvasMediaRef) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(canvasMediaRef) {
        isLoading = true
        val bmp = try {
            if (Flux2InpaintCanvasPlanner.isStagedCanvasRef(canvasMediaRef)) {
                withContext(Dispatchers.IO) {
                    val staged = Flux2InpaintCanvasPlanner.resolveStagedCanvasFile(context, canvasMediaRef)
                    if (staged != null && staged.isFile) {
                        BitmapFactory.decodeFile(staged.absolutePath)
                    } else {
                        null
                    }
                }
            } else {
                MediaCache.loadFullBitmapAsync(context, canvasMediaRef)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        val prev = sourceBitmap
        sourceBitmap = bmp
        imageBitmap = bmp?.asImageBitmap()
        if (prev != null && prev !== bmp && !prev.isRecycled) {
            runCatching { prev.recycle() }
        }
        isLoading = false
    }

    // Recycle full-resolution decoded preview Bitmap cleanly when dialog disposes (#225 #6)
    DisposableEffect(sourceBitmap) {
        val held = sourceBitmap
        onDispose {
            if (held != null && !held.isRecycled) {
                runCatching { held.recycle() }
            }
        }
    }

    val handleDismiss = {
        val appCtx = context.applicationContext
        val refToClean = canvasMediaRef
        if (Flux2InpaintCanvasPlanner.isStagedCanvasRef(refToClean)) {
            CoroutineScope(Dispatchers.IO).launch {
                Flux2InpaintCanvasPlanner.deleteStagedCanvasIfTemporary(appCtx, refToClean)
            }
        }
        onDismiss()
    }

    val strokes = remember(canvasMediaRef) { mutableStateListOf<Flux2BrushStroke>() }
    var activeStrokePoints by remember(canvasMediaRef) { mutableStateOf<List<Flux2BrushPoint>>(emptyList()) }
    var isEraserMode by rememberSaveable { mutableStateOf(false) }
    var brushRadiusNorm by rememberSaveable { mutableFloatStateOf(Flux2MaskRasterizer.DEFAULT_BRUSH_RADIUS_NORM) }
    var denoiseStrength by rememberSaveable { mutableFloatStateOf(Flux2StudioConfig.DEFAULT_INPAINT_DENOISE) }
    var maskFeatherPx by rememberSaveable { mutableIntStateOf(Flux2StudioConfig.DEFAULT_MASK_FEATHER_PX) }
    var snapbackLock by rememberSaveable(initialSnapbackLock) { mutableStateOf(initialSnapbackLock) }
    var diffDiffusion by rememberSaveable(initialDiffDiffusion) { mutableStateOf(initialDiffDiffusion) }
    var facefixEnabled by rememberSaveable(initialFacefix) { mutableStateOf(initialFacefix) }
    var editPrompt by rememberSaveable { mutableStateOf("") }
    var canvasPixelSize by remember { mutableStateOf(IntSize.Zero) }

    // Fast 64x64 coverage preview (< 0.2 ms) tracking BOTH exact hasPaintedPixels (prevents <0.5% lockout,
    // #225 #4) and integer masked percentage vs Snapback locked %.
    val (hasPaintedMask, maskedPct) = remember(strokes.size, activeStrokePoints.size) {
        val all = if (activeStrokePoints.isNotEmpty()) {
            strokes.toList() + Flux2BrushStroke(activeStrokePoints, brushRadiusNorm, isEraserMode)
        } else {
            strokes.toList()
        }
        if (all.isEmpty()) {
            false to 0
        } else {
            val preview = Flux2MaskRasterizer.rasterizeMaskBytes(64, 64, all)
            val anyPainted = Flux2MaskRasterizer.hasPaintedPixels(preview)
            val pct = (Flux2MaskRasterizer.computeMaskedCoverageFraction(preview) * 100f).roundToInt().coerceIn(0, 100)
            anyPainted to pct
        }
    }

    val srcW = sourceBitmap?.width?.takeIf { it > 0 } ?: 1024
    val srcH = sourceBitmap?.height?.takeIf { it > 0 } ?: 1024
    // Preview uses the EXACT target bucket aspect ratio + ContentScale.Crop matching stageCanvasAsExactPng()
    // 1:1 so painted circles never warp into misaligned ellipses vs Snapback pixels (#225 #1).
    val targetSpec = remember(srcW, srcH) { Flux2InpaintCanvasPlanner.resolveTargetSpec(srcW, srcH) }
    val targetAspect = targetSpec.targetWidth.toFloat() / targetSpec.targetHeight.toFloat()

    Dialog(
        onDismissRequest = handleDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(22.dp),
            tonalElevation = 4.dp,
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(vertical = 8.dp)
                .heightIn(max = 760.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Brush,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = ig.flux2InpaintTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = ig.flux2InpaintSubtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = handleDismiss) {
                        Icon(Icons.Default.Close, contentDescription = strings.closeLabel)
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Interactive Brush-Mask Canvas (exact targetAspect via BoxWithConstraints + ContentScale.Crop)
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        val maxPreviewHeight = 250.dp
                        val fitWidth = if (maxWidth / maxPreviewHeight > targetAspect) {
                            maxPreviewHeight * targetAspect
                        } else {
                            maxWidth
                        }
                        val fitHeight = fitWidth / targetAspect
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.size(width = fitWidth, height = fitHeight),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(14.dp))
                                    .onSizeChanged { canvasPixelSize = it },
                                contentAlignment = Alignment.Center,
                            ) {
                                val bmp = imageBitmap
                                if (isLoading) {
                                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                                } else if (bmp != null) {
                                    Image(
                                        bitmap = bmp,
                                        contentDescription = ig.flux2InpaintCanvasDesc,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    // Offscreen compositing layer so Eraser uses BlendMode.Clear cleanly instead
                                    // of painting translucent cyan over red (#225 #5).
                                    Canvas(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .graphicsLayer {
                                                compositingStrategy = CompositingStrategy.Offscreen
                                                alpha = 0.53f
                                            }
                                            .pointerInput(isEraserMode, brushRadiusNorm, canvasPixelSize) {
                                                detectTapGestures { pos ->
                                                    val w = canvasPixelSize.width.toFloat().coerceAtLeast(1f)
                                                    val h = canvasPixelSize.height.toFloat().coerceAtLeast(1f)
                                                    val pt = Flux2BrushPoint(
                                                        xNorm = (pos.x / w).coerceIn(0f, 1f),
                                                        yNorm = (pos.y / h).coerceIn(0f, 1f),
                                                    )
                                                    strokes += Flux2BrushStroke(
                                                        points = listOf(pt),
                                                        radiusNorm = brushRadiusNorm,
                                                        isEraser = isEraserMode,
                                                    )
                                                }
                                            }
                                            .pointerInput(isEraserMode, brushRadiusNorm, canvasPixelSize) {
                                                detectDragGestures(
                                                    onDragStart = { start ->
                                                        val w = canvasPixelSize.width.toFloat().coerceAtLeast(1f)
                                                        val h = canvasPixelSize.height.toFloat().coerceAtLeast(1f)
                                                        activeStrokePoints = listOf(
                                                            Flux2BrushPoint(
                                                                xNorm = (start.x / w).coerceIn(0f, 1f),
                                                                yNorm = (start.y / h).coerceIn(0f, 1f),
                                                            ),
                                                        )
                                                    },
                                                    onDrag = { change, _ ->
                                                        change.consume()
                                                        val w = canvasPixelSize.width.toFloat().coerceAtLeast(1f)
                                                        val h = canvasPixelSize.height.toFloat().coerceAtLeast(1f)
                                                        val pt = Flux2BrushPoint(
                                                            xNorm = (change.position.x / w).coerceIn(0f, 1f),
                                                            yNorm = (change.position.y / h).coerceIn(0f, 1f),
                                                        )
                                                        activeStrokePoints = activeStrokePoints + pt
                                                    },
                                                    onDragEnd = {
                                                        if (activeStrokePoints.isNotEmpty()) {
                                                            strokes += Flux2BrushStroke(
                                                                points = activeStrokePoints,
                                                                radiusNorm = brushRadiusNorm,
                                                                isEraser = isEraserMode,
                                                            )
                                                            activeStrokePoints = emptyList()
                                                        }
                                                    },
                                                    onDragCancel = {
                                                        activeStrokePoints = emptyList()
                                                    },
                                                )
                                            },
                                    ) {
                                        val cw = size.width
                                        val ch = size.height
                                        val minDim = min(cw, ch)
                                        val allStrokes = if (activeStrokePoints.isNotEmpty()) {
                                            strokes.toList() + Flux2BrushStroke(activeStrokePoints, brushRadiusNorm, isEraserMode)
                                        } else {
                                            strokes.toList()
                                        }
                                        val opaquePaintRed = Color(0xFFEF4444)
                                        for (s in allStrokes) {
                                            val rPx = s.radiusNorm * minDim
                                            val strokeColor = if (s.isEraser) Color.Transparent else opaquePaintRed
                                            val blend = if (s.isEraser) BlendMode.Clear else BlendMode.SrcOver
                                            if (s.points.size == 1) {
                                                val p = s.points[0]
                                                drawCircle(
                                                    color = strokeColor,
                                                    radius = rPx,
                                                    center = Offset(p.xNorm * cw, p.yNorm * ch),
                                                    blendMode = blend,
                                                )
                                            } else if (s.points.size > 1) {
                                                val path = Path().apply {
                                                    moveTo(s.points[0].xNorm * cw, s.points[0].yNorm * ch)
                                                    for (idx in 1 until s.points.size) {
                                                        lineTo(s.points[idx].xNorm * cw, s.points[idx].yNorm * ch)
                                                    }
                                                }
                                                drawPath(
                                                    path = path,
                                                    color = strokeColor,
                                                    style = Stroke(
                                                        width = rPx * 2f,
                                                        cap = StrokeCap.Round,
                                                        join = StrokeJoin.Round,
                                                    ),
                                                    blendMode = blend,
                                                )
                                            }
                                        }
                                    }
                                }

                                // Coverage + Snapback lock pill
                                Surface(
                                    color = Color(0xCC0E1015),
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        if (snapbackLock) {
                                            Icon(
                                                imageVector = Icons.Default.Lock,
                                                contentDescription = null,
                                                tint = Color(0xFF34D399),
                                                modifier = Modifier.size(12.dp),
                                            )
                                        }
                                        Text(
                                            text = ig.flux2MaskCoverageBadge(
                                                isArabic = strings.isArabic,
                                                maskedPct = maskedPct,
                                                snapbackLocked = snapbackLock,
                                                hasPaintedPixels = hasPaintedMask,
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFFF8FAFC),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Brush / Eraser / Undo / Clear toolbar
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(
                            selected = !isEraserMode,
                            onClick = { isEraserMode = false },
                            leadingIcon = { Icon(Icons.Default.Brush, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            label = { Text(ig.flux2BrushLabel, style = MaterialTheme.typography.labelSmall) },
                        )
                        FilterChip(
                            selected = isEraserMode,
                            onClick = { isEraserMode = true },
                            label = { Text(ig.flux2EraserLabel, style = MaterialTheme.typography.labelSmall) },
                        )
                        OutlinedButton(
                            enabled = strokes.isNotEmpty(),
                            onClick = { if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(ig.flux2UndoLabel, style = MaterialTheme.typography.labelSmall)
                        }
                        OutlinedButton(
                            enabled = strokes.isNotEmpty(),
                            onClick = { strokes.clear() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(ig.flux2ClearMaskLabel, style = MaterialTheme.typography.labelSmall)
                        }
                    }

                    // Brush size slider
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${ig.flux2BrushSizeLabel}: ${isolateLtr("${(brushRadiusNorm * 100).roundToInt()}%")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Slider(
                            value = brushRadiusNorm,
                            onValueChange = {
                                brushRadiusNorm = it.coerceIn(
                                    Flux2MaskRasterizer.MIN_BRUSH_RADIUS_NORM,
                                    Flux2MaskRasterizer.MAX_BRUSH_RADIUS_NORM,
                                )
                            },
                            valueRange = Flux2MaskRasterizer.MIN_BRUSH_RADIUS_NORM..Flux2MaskRasterizer.MAX_BRUSH_RADIUS_NORM,
                        )
                    }

                    // Edit prompt field
                    DynamicBidiInputScope(editPrompt) { inputDir ->
                        OutlinedTextField(
                            value = editPrompt,
                            onValueChange = { editPrompt = it },
                            textStyle = dynamicInputTextStyle(inputDir),
                            label = { Text(ig.flux2InpaintPromptLabel) },
                            placeholder = { Text(ig.flux2InpaintPromptHint) },
                            minLines = 2,
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    // Keep Background Unchanged switch
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .padding(vertical = 4.dp)
                            .toggleable(
                                value = snapbackLock,
                                role = Role.Switch,
                                onValueChange = { snapbackLock = it },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = ig.flux2SnapbackTitle,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = ig.flux2SnapbackSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = snapbackLock, onCheckedChange = null)
                    }

                    // Denoise Strength (--denoise) slider + quick presets
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "${ig.flux2DenoiseLabel}: ${isolateLtr("${(denoiseStrength * 100).roundToInt()}%")}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Slider(
                            value = denoiseStrength,
                            onValueChange = { denoiseStrength = Flux2StudioConfig.clampDenoise(it) },
                            valueRange = Flux2StudioConfig.MIN_UI_INPAINT_DENOISE..Flux2StudioConfig.MAX_UI_INPAINT_DENOISE,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Flux2StudioConfig.DENOISE_PRESETS.forEach { preset ->
                                FilterChip(
                                    selected = kotlin.math.abs(denoiseStrength - preset) < 0.03f,
                                    onClick = { denoiseStrength = preset },
                                    label = {
                                        Text(
                                            text = isolateLtr("${(preset * 100).roundToInt()}%"),
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    // Mask Feather (--mask-feather) + Facefix (--facefix) + Differential Diffusion (--diff-diffusion)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = ig.flux2FeatherLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Flux2StudioConfig.FEATHER_PRESETS_PX.forEach { px ->
                                FilterChip(
                                    selected = maskFeatherPx == px,
                                    onClick = { maskFeatherPx = px },
                                    label = {
                                        Text(
                                            text = isolateLtr("${px} px"),
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    },
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            FilterChip(
                                selected = facefixEnabled,
                                onClick = { facefixEnabled = !facefixEnabled },
                                leadingIcon = { Icon(Icons.Default.Face, contentDescription = null, modifier = Modifier.size(15.dp)) },
                                label = { Text(ig.flux2FacefixChipLabel, style = MaterialTheme.typography.labelSmall) },
                            )
                            FilterChip(
                                selected = diffDiffusion,
                                onClick = { diffDiffusion = !diffDiffusion },
                                leadingIcon = { Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(15.dp)) },
                                label = { Text(ig.flux2DiffDiffusionChipLabel, style = MaterialTheme.typography.labelSmall) },
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Bottom action row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = handleDismiss) {
                        Text(strings.cancelLabel)
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = hasPaintedMask && editPrompt.isNotBlank() && !isLoading,
                        onClick = {
                            onApplyInpaint(
                                editPrompt.trim(),
                                strokes.toList(),
                                srcW,
                                srcH,
                                Flux2StudioConfig.clampDenoise(denoiseStrength),
                                Flux2StudioConfig.clampFeatherPx(maskFeatherPx),
                                snapbackLock,
                                diffDiffusion,
                                facefixEnabled,
                            )
                        },
                    ) {
                        Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(ig.flux2ApplyInpaintBtn)
                    }
                }
            }
        }
    }
}
