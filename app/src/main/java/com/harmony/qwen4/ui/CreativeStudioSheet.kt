// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Creative Studio workflows faithfully port inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — image-to-editable-ppt & ling-ui-design).
package com.harmony.qwen4.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.Slideshow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.harmony.qwen4.image.LayerBboxTarget
import com.harmony.qwen4.image.MingPromptEnhancer
import com.harmony.qwen4.studio.PreviewViewportPreset
import com.harmony.qwen4.studio.WebUiProjectBundle
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class CreativeStudioUiState(
    val isBusy: Boolean = false,
    val statusText: String = "",
    val errorText: String = "",
    val pptxOutputFilePath: String = "",
    val pptxSummaryText: String = "",
    val webProjectBundle: WebUiProjectBundle? = null,
    val webZipOutputFilePath: String = "",
    val visualFirstPromptUsed: String = "",
)

/**
 * Day-One Offline **Creative Studio** Modal Sheet (`inclusionAI/ling-cookbook` MIT workflows):
 * 1. **Slide → Editable PowerPoint (`.pptx`)**: pick any slide image/screenshot -> offline OCR +
 *    clean text-free background + tight foreground crops -> pure-Kotlin OOXML `.pptx` + Share / SAF Save.
 * 2. **Picture → Live Code (`HTML/CSS/JS`)** + **Visual-First Prompt → Code** toggle: live
 *    sandboxed WebView preview (`allowFileAccess = false`) with Mobile (`390px`) / Tablet (`768px`)
 *    / Desktop (`1280px`) viewport switcher, Copy Code, and Export `.zip` / SAF Save.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreativeStudioSheetContent(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onToast: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val strings = LocalAppStrings.current
    val st = strings.studio
    val studioUi = state.creativeStudio

    var activeTab by rememberSaveable { mutableIntStateOf(0) } // 0 = Slide->PPTX, 1 = Picture->Code, 2 = Ming Layer Presets
    var visualFirstMode by rememberSaveable { mutableStateOf(false) }
    var webBriefInput by rememberSaveable { mutableStateOf("") }
    var selectedViewport by rememberSaveable { mutableStateOf(PreviewViewportPreset.MOBILE) }
    var jsConsoleErrors by remember { mutableStateOf<List<String>>(emptyList()) }
    var riggingSubjectHint by rememberSaveable { mutableStateOf("") }
    var bboxTargetLabel by rememberSaveable {
        mutableStateOf(if (strings.isArabic) "العنصر الأمامي الرئيسي" else "main foreground subject")
    }
    var bboxX1 by rememberSaveable { mutableStateOf("180") }
    var bboxY1 by rememberSaveable { mutableStateOf("120") }
    var bboxX2 by rememberSaveable { mutableStateOf("820") }
    var bboxY2 by rememberSaveable { mutableStateOf("880") }
    var studioInpaintCanvasRef by rememberSaveable { mutableStateOf<String?>(null) }

    val inpaintPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri != null) {
            vm.stagePickedPhotoForInpaint(uri) { ref ->
                if (ref != null) {
                    studioInpaintCanvasRef = ref
                } else {
                    onToast(if (strings.isArabic) "تعذّر تحميل الصورة المختارة" else "Could not load selected photo")
                }
            }
        }
    }

    val slideImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri != null) {
            vm.runSlideToPptxFromUri(uri)
        }
    }

    val uiScreenshotPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri != null) {
            vm.runPictureToCodeFromUri(uri, brief = webBriefInput)
        }
    }

    val shareFile: (File, String, String) -> Unit = { file, mimeType, chooserTitle ->
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, chooserTitle))
        }.onFailure { err ->
            onToast(err.message ?: if (strings.isArabic) "المشاركة غير متاحة" else "Share unavailable")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = st.studioTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = st.studioSubtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 3-workflow tab switcher (Slide->PPTX, Picture->Code, Ming Layer Presets)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(
                selected = activeTab == 0,
                onClick = { activeTab = 0 },
                leadingIcon = { Icon(Icons.Default.Slideshow, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text(st.tabSlideToPptx, style = MaterialTheme.typography.labelMedium) },
            )
            FilterChip(
                selected = activeTab == 1,
                onClick = { activeTab = 1 },
                leadingIcon = { Icon(Icons.Default.Code, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text(st.tabPictureToCode, style = MaterialTheme.typography.labelMedium) },
            )
            FilterChip(
                selected = activeTab == 2,
                onClick = { activeTab = 2 },
                leadingIcon = { Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = {
                    Text(
                        if (strings.isArabic) "طبقات Ming" else "Ming Layers",
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
            )
        }

        if (studioUi.isBusy) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(
                    text = studioUi.statusText.ifBlank { st.processingLabel },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        if (studioUi.errorText.isNotBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                Text(
                    text = studioUi.errorText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }

        // Honest real-engine requirements notice (zero fake boilerplate fallback on Picture-to-Code / Visual-First)
        val qwenLive = state.telemetry.running && !isApiHubPreviewDemo(state.endpointMode, state.telemetry)
        val imageStudioInstalled = state.installedImagePackIds.isNotEmpty()
        val needsNotice = when {
            activeTab == 0 -> !qwenLive
            activeTab == 1 && visualFirstMode -> !qwenLive || !imageStudioInstalled
            activeTab == 1 -> !qwenLive
            else -> !qwenLive
        }
        if (needsNotice) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (strings.isArabic) {
                        when {
                            activeTab == 1 && visualFirstMode && !qwenLive && !imageStudioInstalled ->
                                "يتطلب التحويل البصري أولاً تشغيل محرك Qwen4 المحلي وتثبيت حزمة استوديو الصور FLUX.2 من النماذج والتخزين."
                            activeTab == 1 && visualFirstMode && !imageStudioInstalled ->
                                "يتطلب التحويل البصري أولاً تثبيت حزمة استوديو الصور FLUX.2 من النماذج والتخزين لتوليد النموذج البصري الحقيقي قبل كتابة الكود."
                            activeTab == 1 ->
                                "يتطلب تحويل الصورة إلى كود تشغيل محرك Qwen4 المحلي (لا يتم استخدام قوالب جاهزة عند توقف المحرك)."
                            else ->
                                "ملاحظة: محرك Qwen4 المحلي متوقف حالياً — سيستخدم تحويل الشرائح التحليل الهيكلي وقراءة ورقة OCR محلياً حتى تشغيل Qwen4."
                        }
                    } else {
                        when {
                            activeTab == 1 && visualFirstMode && !qwenLive && !imageStudioInstalled ->
                                "Visual-First Prompt-to-Code requires both the local Qwen4 engine running and the FLUX.2 Image Studio pack installed in Models & Storage."
                            activeTab == 1 && visualFirstMode && !imageStudioInstalled ->
                                "Visual-First Prompt-to-Code requires the FLUX.2 Image Studio pack installed in Models & Storage to generate the real visual mockup before Qwen4 writes code."
                            activeTab == 1 ->
                                "Picture-to-Code requires the local Qwen4 Vision engine to be installed and running (no offline boilerplate fallback is emitted)."
                            else ->
                                "Note: Local Qwen4 Vision engine is currently stopped — Slide-to-PPTX will use offline Waraqa OCR & layout extraction until Qwen4 is running."
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        if (activeTab == 0) {
            // ---- Workflow 1: Slide -> Editable PowerPoint (.pptx) ----
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = st.slideToPptxTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = st.slideToPptxSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        enabled = !studioUi.isBusy,
                        onClick = {
                            slideImagePicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Slideshow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(st.pickSlideImageBtn)
                    }

                    val pptxFile = studioUi.pptxOutputFilePath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
                    if (pptxFile != null) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            text = studioUi.pptxSummaryText.ifBlank { pptxFile.name },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = {
                                    shareFile(
                                        pptxFile,
                                        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                                        st.exportPptxBtn,
                                    )
                                },
                            ) {
                                Icon(Icons.Default.IosShare, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(st.exportPptxBtn)
                            }
                            if (state.safWorkspace.isConfigured) {
                                OutlinedButton(
                                    onClick = {
                                        vm.saveStudioFileToSafWorkspace(
                                            pptxFile,
                                            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                                        ) { ok, msg -> onToast(msg) }
                                    },
                                ) {
                                    Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(st.saveToWorkspaceBtn)
                                }
                            }
                        }
                    }
                }
            }
        } else if (activeTab == 1) {
            // ---- Workflow 2: Picture -> Live Code (HTML/CSS/JS) + Visual-First Toggle ----
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = st.pictureToCodeTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = st.pictureToCodeSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(
                                value = visualFirstMode,
                                role = Role.Switch,
                                onValueChange = { visualFirstMode = it },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = st.visualFirstToggleTitle,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = st.visualFirstToggleSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = visualFirstMode,
                            onCheckedChange = null,
                        )
                    }
                    DynamicBidiInputScope(webBriefInput) { inputDir ->
                        OutlinedTextField(
                            value = webBriefInput,
                            onValueChange = { webBriefInput = it },
                            textStyle = dynamicInputTextStyle(inputDir),
                            label = { Text(st.briefInputLabel) },
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (visualFirstMode) {
                        Button(
                            enabled = !studioUi.isBusy && webBriefInput.isNotBlank(),
                            onClick = {
                                jsConsoleErrors = emptyList()
                                vm.runVisualFirstPromptToCode(webBriefInput, selectedViewport)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(st.generateVisualFirstBtn)
                        }
                    } else {
                        Button(
                            enabled = !studioUi.isBusy,
                            onClick = {
                                jsConsoleErrors = emptyList()
                                uiScreenshotPicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.Code, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(st.pickUiScreenshotBtn)
                        }
                    }

                    val bundle = studioUi.webProjectBundle
                    if (bundle != null) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        // Viewport switcher: Mobile 390px / Tablet 768px / Desktop 1280px
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PreviewViewportPreset.entries.forEach { vp ->
                                FilterChip(
                                    selected = selectedViewport == vp,
                                    onClick = { selectedViewport = vp },
                                    label = { Text(vp.label, style = MaterialTheme.typography.labelSmall) },
                                )
                            }
                        }

                        // Safe standalone HTML builder (literal replacement: immune to JS template literals `${...}` and backslashes!)
                        val previewHtml = remember(bundle) {
                            StudioWebViewSandbox.buildSafeStandalonePreviewHtml(bundle)
                        }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 240.dp, max = 340.dp),
                        ) {
                            SandboxedStudioWebView(
                                htmlContent = previewHtml,
                                viewport = selectedViewport,
                                onConsoleError = { msg -> jsConsoleErrors = (jsConsoleErrors + msg).takeLast(5) },
                            )
                        }

                        if (jsConsoleErrors.isNotEmpty()) {
                            val consolePrefix = if (strings.isArabic) "وحدة تحكم JS:" else "JS Console:"
                            Text(
                                text = "$consolePrefix ${isolateLtr(jsConsoleErrors.last())}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        val zipFile = studioUi.webZipOutputFilePath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    // Copy complete self-contained previewHtml (with inlined CSS, JS & data-URI assets!)
                                    clipboard.nativeClipboard.setPrimaryClip(
                                        createSensitiveClipData("html", previewHtml, sensitive = state.isIncognito),
                                    )
                                    onToast(st.copiedCodeToast)
                                },
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(st.copyCodeBtn)
                            }
                            if (zipFile != null) {
                                Button(
                                    onClick = {
                                        shareFile(zipFile, "application/zip", st.exportZipBtn)
                                    },
                                ) {
                                    Icon(Icons.Default.IosShare, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(st.exportZipBtn)
                                }
                                if (state.safWorkspace.isConfigured) {
                                    OutlinedButton(
                                        onClick = {
                                            vm.saveStudioFileToSafWorkspace(zipFile, "application/zip") { _, msg -> onToast(msg) }
                                        },
                                    ) {
                                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(st.saveToWorkspaceBtn)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // ---- Workflow 3: FLUX.2 v4.2 Brush Inpaint + Ming Layer Decomposition Presets ----
            val isAr = strings.isArabic
            val ig = strings.imageGen
            val latestGeneratedRef = remember(state.messages) {
                state.messages.lastOrNull { it.generatedImageRefs.isNotEmpty() && !it.redacted }
                    ?.generatedImageRefs?.lastOrNull()
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = ig.flux2InpaintTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = ig.flux2SnapbackSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                inpaintPhotoPicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                        ) {
                            Icon(Icons.Default.Brush, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (isAr) "اختيار صورة للتعديل بالفرشاة" else "Pick Photo to Brush Inpaint")
                        }
                        if (latestGeneratedRef != null) {
                            OutlinedButton(
                                onClick = { studioInpaintCanvasRef = latestGeneratedRef },
                            ) {
                                Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (isAr) "تعديل آخر صورة مُولَّدة" else "Inpaint Latest Generated")
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Text(
                        text = if (isAr) "تفكيك طبقات الشخصيات للتحريك (2D Rigging)" else "2D Character Rigging Layers (Ming)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = if (isAr) {
                            "يستخدم موجه النظام الرسمي لـ Ming-Image لفصل الشعر والوجه والأطراف والملابس والخلفية كطبقات RGBA قابلة للتحرير."
                        } else {
                            "Uses Ming-Image's official character-rigging system prompt to decompose visible hair, facial controls, limbs, garments, and background into front-to-back RGBA layers."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    DynamicBidiInputScope(riggingSubjectHint) { inputDir ->
                        OutlinedTextField(
                            value = riggingSubjectHint,
                            onValueChange = { riggingSubjectHint = it },
                            textStyle = dynamicInputTextStyle(inputDir),
                            label = { Text(if (isAr) "ملاحظة اختيارية للشخصية" else "Optional character focus note") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                vm.armMingCharacterRiggingPreset(riggingSubjectHint)
                                onToast(
                                    if (isAr) {
                                        "تم تجهيز قالب تفكيك الشخصيات في مربع الرسائل"
                                    } else {
                                        "Character Rigging preset armed in composer"
                                    },
                                )
                                onDismiss()
                            },
                        ) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (isAr) "تجهيز في استوديو الصور" else "Use Rigging Preset")
                        }
                        OutlinedButton(
                            onClick = {
                                clipboard.nativeClipboard.setPrimaryClip(
                                    ClipData.newPlainText("rigging_prompt", MingPromptEnhancer.LAYER_RIGGING_SYSTEM_PROMPT),
                                )
                                onToast(if (isAr) "تم نسخ موجه Rigging" else "Copied Rigging system prompt")
                            },
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (isAr) "نسخ الموجه" else "Copy System Prompt")
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Text(
                        text = if (isAr) "تفكيك الطبقات بالإحداثيات (BBox 0–999)" else "Bounding-Box Layer Decomposition (0–999 xyxy)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(
                            selected = isBboxPresetExactMatch(bboxX1, bboxY1, bboxX2, bboxY2, "180", "120", "820", "880"),
                            onClick = { bboxX1 = "180"; bboxY1 = "120"; bboxX2 = "820"; bboxY2 = "880" },
                            label = { Text(if (isAr) "الوسط" else "Center", style = MaterialTheme.typography.labelSmall) },
                        )
                        FilterChip(
                            selected = isBboxPresetExactMatch(bboxX1, bboxY1, bboxX2, bboxY2, "40", "120", "480", "900"),
                            onClick = { bboxX1 = "40"; bboxY1 = "120"; bboxX2 = "480"; bboxY2 = "900" },
                            label = { Text(if (isAr) "اليسار" else "Left", style = MaterialTheme.typography.labelSmall) },
                        )
                        FilterChip(
                            selected = isBboxPresetExactMatch(bboxX1, bboxY1, bboxX2, bboxY2, "520", "120", "960", "900"),
                            onClick = { bboxX1 = "520"; bboxY1 = "120"; bboxX2 = "960"; bboxY2 = "900" },
                            label = { Text(if (isAr) "اليمين" else "Right", style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                    DynamicBidiInputScope(bboxTargetLabel) { inputDir ->
                        OutlinedTextField(
                            value = bboxTargetLabel,
                            onValueChange = { bboxTargetLabel = it },
                            textStyle = dynamicInputTextStyle(inputDir),
                            label = { Text(if (isAr) "وصف العنصر الأمامي" else "Foreground target label") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    // 2x2 LTR coordinate layout prevents 4-column crush at 200% font scale and preserves x1,y1,x2,y2 order in RTL!
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedTextField(
                                    value = bboxX1,
                                    onValueChange = { bboxX1 = it.filter(Char::isDigit).take(3) },
                                    label = { Text("x1") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = bboxY1,
                                    onValueChange = { bboxY1 = it.filter(Char::isDigit).take(3) },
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
                                    value = bboxX2,
                                    onValueChange = { bboxX2 = it.filter(Char::isDigit).take(3) },
                                    label = { Text("x2") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = bboxY2,
                                    onValueChange = { bboxY2 = it.filter(Char::isDigit).take(3) },
                                    label = { Text("y2") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    val studioBboxTargets = remember(bboxTargetLabel, bboxX1, bboxY1, bboxX2, bboxY2) {
                        val ax1 = bboxX1.toIntOrNull()?.coerceIn(0, 999) ?: 180
                        val ay1 = bboxY1.toIntOrNull()?.coerceIn(0, 999) ?: 120
                        val ax2 = bboxX2.toIntOrNull()?.coerceIn(0, 999) ?: 820
                        val ay2 = bboxY2.toIntOrNull()?.coerceIn(0, 999) ?: 880
                        listOf(
                            LayerBboxTarget(
                                x1 = minOf(ax1, ax2),
                                y1 = minOf(ay1, ay2),
                                x2 = maxOf(ax1, ax2),
                                y2 = maxOf(ay1, ay2),
                                targetLabel = bboxTargetLabel.trim().ifBlank { "foreground subject" },
                            ),
                        )
                    }
                    val studioBboxPrompt = remember(studioBboxTargets) {
                        MingPromptEnhancer.buildBboxLayerDecompositionPrompt(studioBboxTargets)
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            enabled = bboxTargetLabel.isNotBlank(),
                            onClick = {
                                vm.applyMingBboxLayerPrompt(studioBboxTargets)
                                onToast(
                                    if (isAr) "تم إدراج أمر طبقات BBox" else "Inserted BBox layer prompt into composer",
                                )
                                onDismiss()
                            },
                        ) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (isAr) "إدراج في المحادثة" else "Insert BBox Prompt")
                        }
                        OutlinedButton(
                            onClick = {
                                clipboard.nativeClipboard.setPrimaryClip(ClipData.newPlainText("bbox_prompt", studioBboxPrompt))
                                onToast(if (isAr) "تم نسخ أمر BBox" else "Copied BBox layer prompt")
                            },
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (isAr) "نسخ الأمر" else "Copy Prompt")
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
            Text(strings.closeLabel)
        }
    }

    studioInpaintCanvasRef?.let { canvasRef ->
        Flux2InpaintEditorDialog(
            canvasMediaRef = canvasRef,
            initialSnapbackLock = state.flux2SnapbackLockEnabled,
            initialFacefix = state.flux2FacefixEnabled,
            initialDiffDiffusion = state.flux2DiffDiffusionEnabled,
            onDismiss = { studioInpaintCanvasRef = null },
            onApplyInpaint = { promptText, strokes, w, h, denoise, featherPx, snapback, diffDiff, facefix ->
                studioInpaintCanvasRef = null
                vm.startFlux2BrushInpaint(
                    canvasMediaRef = canvasRef,
                    prompt = promptText,
                    strokes = strokes,
                    canvasWidth = w,
                    canvasHeight = h,
                    denoiseStrength = denoise,
                    maskFeatherPx = featherPx,
                    snapbackLock = snapback,
                    diffDiffusion = diffDiff,
                    facefixEnabled = facefix,
                )
                onToast(strings.imageGen.flux2InpaintStartedToast)
                onDismiss()
            },
        )
    }
}

/**
 * Pure, JVM unit-testable security perimeter for Creative Studio's offline WebView preview.
 * Mirrors [ArtifactExtractor]'s strict zero-network allowlist & comment-safe CSP injection.
 */
object StudioWebViewSandbox {
    const val STUDIO_BASE_URL = "https://studio.harmony.local/"
    private val STYLES_LINK_RE = Regex("""<link[^>]+href=["']styles\.css["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val APP_JS_SCRIPT_RE = Regex("""<script[^>]+src=["']app\.js["'][^>]*>\s*</script>""", RegexOption.IGNORE_CASE)
    private val VIEWPORT_META_RE = Regex("""<meta[^>]+name=["']viewport["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val CLOSING_STYLE_TAG_RE = Regex("""</style""", RegexOption.IGNORE_CASE)
    private val CLOSING_SCRIPT_TAG_RE = Regex("""</script""", RegexOption.IGNORE_CASE)

    fun isAllowedStudioRequestUrl(url: String): Boolean {
        if (url.isEmpty()) return false
        return url == STUDIO_BASE_URL ||
            url.startsWith("data:") ||
            url.startsWith("blob:$STUDIO_BASE_URL")
    }

    /**
     * Builds a self-contained HTML string using lambda `Regex.replace` (zero `$` / `\` regex group
     * interpretation!), inlining CSS, JS (escaping `</style` / `</script` breakouts), and base64
     * PNG assets cleanly without crashing on JS template literals like `` `${value}` ``.
     */
    fun buildSafeStandalonePreviewHtml(bundle: WebUiProjectBundle): String {
        val safeCss = CLOSING_STYLE_TAG_RE.replace(bundle.stylesCss) { "<\\/style" }
        val safeJs = CLOSING_SCRIPT_TAG_RE.replace(bundle.appJs) { "<\\/script" }
        var html = STYLES_LINK_RE.replace(bundle.indexHtml) {
            "<style>\n$safeCss\n</style>"
        }
        html = APP_JS_SCRIPT_RE.replace(html) {
            "<script>\n$safeJs\n</script>"
        }
        for ((relativePath, pngBytes) in bundle.assets) {
            val b64 = Base64.getEncoder().encodeToString(pngBytes)
            val dataUri = "data:image/png;base64,$b64"
            html = html.replace(relativePath, dataUri)
        }
        return html
    }

    fun buildStudioDocumentResponse(html: String): WebResourceResponse =
        LiveCanvasSandboxPolicy.buildCspDocumentResponse(html)

    /**
     * Finds the first real `<head...>` opening tag end index outside HTML5 comments (`<!--...-->`),
     * or `-1` if none exists — preventing `<!-- <head> -->` comment tricks from capturing meta tags.
     */
    internal fun findRealHeadTagCloseIndex(html: String): Int {
        val len = html.length
        var i = 0
        while (i < len) {
            val lt = html.indexOf('<', i)
            if (lt < 0) return -1
            if (lt + 3 < len && html[lt + 1] == '!' && html[lt + 2] == '-' && html[lt + 3] == '-') {
                i = LiveCanvasSandboxPolicy.findHtmlCommentEnd(html, lt)
                continue
            }
            if (lt + 5 < len &&
                html.regionMatches(lt + 1, "head", 0, 4, ignoreCase = true)
            ) {
                val after = html[lt + 5]
                if (after == '>' || after == '/' || after.isWhitespace()) {
                    val gt = html.indexOf('>', lt + 5)
                    return if (gt >= 0) gt else -1
                }
            }
            i = lt + 1
        }
        return -1
    }

    fun hardenPreviewHtml(rawHtml: String, viewport: PreviewViewportPreset? = null): String {
        val sanitized = LiveCanvasSandboxPolicy.sanitizeHtmlMarkup(rawHtml)
        val withViewport = if (viewport != null) {
            val vpMeta = """<meta name="viewport" content="width=${viewport.widthPx}, initial-scale=1.0">"""
            if (VIEWPORT_META_RE.containsMatchIn(sanitized)) {
                VIEWPORT_META_RE.replace(sanitized) { vpMeta }
            } else {
                val headClose = findRealHeadTagCloseIndex(sanitized)
                if (headClose >= 0) {
                    buildString(sanitized.length + vpMeta.length + 2) {
                        append(sanitized, 0, headClose + 1)
                        append('\n')
                        append(vpMeta)
                        append(sanitized, headClose + 1, sanitized.length)
                    }
                } else {
                    "$vpMeta\n$sanitized"
                }
            }
        } else {
            sanitized
        }
        return ArtifactExtractor.injectStrictOfflineCsp(withViewport)
    }
}

private fun destroyStudioWebViewSafely(view: WebView?) {
    if (view == null) return
    runCatching {
        view.stopLoading()
        view.loadUrl("about:blank")
        view.clearHistory()
        view.clearCache(true)
        runCatching { CookieManager.getInstance().removeAllCookies(null) }
        runCatching { android.webkit.WebStorage.getInstance().deleteAllData() }
        (view.parent as? ViewGroup)?.removeView(view)
        view.removeAllViews()
        view.destroy()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SandboxedStudioWebView(
    htmlContent: String,
    viewport: PreviewViewportPreset,
    onConsoleError: (String) -> Unit,
) {
    val scalePct = when (viewport) {
        PreviewViewportPreset.MOBILE -> 100
        PreviewViewportPreset.TABLET -> 65
        PreviewViewportPreset.DESKTOP -> 42
    }
    val hardenedHtml = remember(htmlContent, viewport) {
        StudioWebViewSandbox.hardenPreviewHtml(htmlContent, viewport)
    }
    val isArabic = LocalLayoutDirection.current == LayoutDirection.Rtl
    val maxAutoCrashRecoveries = 1
    var renderCrashRecoveryKey by remember { mutableIntStateOf(0) }
    var autoCrashRecoveries by remember(hardenedHtml) { mutableIntStateOf(0) }
    var renderCrashExhausted by remember(hardenedHtml) { mutableStateOf(false) }

    if (renderCrashExhausted) {
        Box(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = if (isArabic) {
                        "توقف عارض المعاينة عن الاستجابة"
                    } else {
                        "Preview renderer stopped responding"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = if (isArabic) {
                        "تم إيقاف الاستعادة التلقائية مؤقتاً بعد تعطل متكرر لمنع حلقة إعادة تحميل لا نهائية."
                    } else {
                        "Automatic recovery paused after repeated renderer crashes to prevent a reload loop."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = {
                        autoCrashRecoveries = 0
                        renderCrashExhausted = false
                        renderCrashRecoveryKey++
                    },
                ) {
                    Text(if (isArabic) "إعادة تحميل المعاينة" else "Reload preview")
                }
            }
        }
        return
    }

    key(renderCrashRecoveryKey) {
        // Scope WebView ref & DisposableEffect strictly inside key() so a previous generation's
        // onDispose can NEVER destroy the newly recreated WebView (#159 [SEC-08]).
        val localWebViewRef = remember { AtomicReference<WebView?>(null) }
        val latestHardenedHtmlRef = remember { AtomicReference(hardenedHtml) }
        latestHardenedHtmlRef.set(hardenedHtml)

        DisposableEffect(Unit) {
            onDispose {
                destroyStudioWebViewSafely(localWebViewRef.getAndSet(null))
            }
        }

        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    runCatching {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(false)
                        cm.setAcceptThirdPartyCookies(this, false)
                    }
                    settings.javaScriptEnabled = true
                    settings.blockNetworkLoads = true
                    settings.domStorageEnabled = false
                    @Suppress("DEPRECATION")
                    settings.databaseEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    @Suppress("DEPRECATION")
                    settings.allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    settings.allowUniversalAccessFromFileURLs = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.setSupportMultipleWindows(false)
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    @Suppress("DEPRECATION")
                    settings.setGeolocationEnabled(false)
                    settings.safeBrowsingEnabled = true
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true

                        @Deprecated("Deprecated in Android API")
                        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true

                        override fun onRenderProcessGone(
                            view: WebView?,
                            detail: RenderProcessGoneDetail?,
                        ): Boolean {
                            val claimed = localWebViewRef.getAndSet(null) ?: view
                            destroyStudioWebViewSafely(claimed)
                            if (autoCrashRecoveries < maxAutoCrashRecoveries) {
                                autoCrashRecoveries++
                                onConsoleError(
                                    if (isArabic) {
                                        "تمت إعادة تشغيل عارض المعاينة بنجاح"
                                    } else {
                                        "Preview renderer restarted cleanly"
                                    },
                                )
                                renderCrashRecoveryKey++
                            } else {
                                renderCrashExhausted = true
                                onConsoleError(
                                    if (isArabic) {
                                        "تعطل عارض المعاينة بشكل متكرر — اضغط إعادة تحميل المعاينة"
                                    } else {
                                        "Preview renderer crashed repeatedly — tap Reload preview"
                                    },
                                )
                            }
                            return true
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val url = request?.url?.toString().orEmpty()
                            if (url == StudioWebViewSandbox.STUDIO_BASE_URL) {
                                return StudioWebViewSandbox.buildStudioDocumentResponse(latestHardenedHtmlRef.get())
                            }
                            if (StudioWebViewSandbox.isAllowedStudioRequestUrl(url)) {
                                return super.shouldInterceptRequest(view, request)
                            }
                            return WebResourceResponse(
                                "text/plain",
                                "UTF-8",
                                403,
                                "Forbidden",
                                emptyMap(),
                                ByteArrayInputStream(ByteArray(0)),
                            )
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                            if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                onConsoleError(consoleMessage.message().orEmpty())
                            }
                            return true
                        }

                        override fun onPermissionRequest(request: PermissionRequest?) {
                            request?.deny()
                        }

                        override fun onGeolocationPermissionsShowPrompt(
                            origin: String?,
                            callback: GeolocationPermissions.Callback?,
                        ) {
                            callback?.invoke(origin, false, false)
                        }

                        override fun onJsAlert(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            result: JsResult?,
                        ): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onJsConfirm(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            result: JsResult?,
                        ): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onJsPrompt(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            defaultValue: String?,
                            result: JsPromptResult?,
                        ): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onJsBeforeUnload(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            result: JsResult?,
                        ): Boolean {
                            result?.confirm()
                            return true
                        }
                    }
                    localWebViewRef.set(this)
                }
            },
            update = { webView ->
                webView.setInitialScale(scalePct)
                val loadKey = "${viewport.name}:$renderCrashRecoveryKey:${hardenedHtml.hashCode()}:${hardenedHtml.length}"
                if (webView.tag != loadKey) {
                    webView.tag = loadKey
                    webView.loadUrl(StudioWebViewSandbox.STUDIO_BASE_URL)
                }
            },
            onRelease = { webView ->
                val claimed = localWebViewRef.getAndSet(null)
                if (claimed != null) {
                    destroyStudioWebViewSafely(claimed)
                } else if (webView.parent != null) {
                    destroyStudioWebViewSafely(webView)
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp),
        )
    }
}
