// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.graphics.Color
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelCpalPalette
import com.harmony.qwen4.arabic.TashkeelFontFormat
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.arabic.TashkeelPaletteChoice
import com.harmony.qwen4.arabic.TashkeelRenderState
import com.harmony.qwen4.arabic.TashkeelSurfaceTheme
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.AndroidFullDuplexAudioDriver
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.quran.QuranTajweedRenderer
import com.harmony.qwen4.quran.TajweedColorBucket
import com.harmony.qwen4.quran.TajweedPaletteTheme
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.ui.AmoledDarkPalette
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.BIDI_LRI
import com.harmony.qwen4.ui.BIDI_PDI
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.LightPalette
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.PermissionRequestAction
import com.harmony.qwen4.ui.PoetryLineMetrics
import com.harmony.qwen4.ui.RuntimePermissionPolicy
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.ui.WebArtifact
import com.harmony.qwen4.ui.autoTashkeelPaletteLabel
import com.harmony.qwen4.ui.byomDialogTitle
import com.harmony.qwen4.ui.byomLoadCustomBtn
import com.harmony.qwen4.ui.byomSaveActivateBtn
import com.harmony.qwen4.ui.cameraUnavailableToast
import com.harmony.qwen4.ui.cleanTempFilesBtn
import com.harmony.qwen4.ui.computePoetryWaveSegments
import com.harmony.qwen4.ui.couldNotOpenBrowserToast
import com.harmony.qwen4.ui.devCopyCurlBtn
import com.harmony.qwen4.ui.devDiagnosticsCapabilitiesHeader
import com.harmony.qwen4.ui.devRotateKeyBtn
import com.harmony.qwen4.ui.fileSaverUnavailableToast
import com.harmony.qwen4.ui.formatKbSize
import com.harmony.qwen4.ui.fullDuplexMicInterruptedNotice
import com.harmony.qwen4.ui.liveCanvasWebViewDesc
import com.harmony.qwen4.ui.localizeDiagnosticsDflash2Line
import com.harmony.qwen4.ui.localizeDiagnosticsKernelLine
import com.harmony.qwen4.ui.localizeDiagnosticsQ4pcLine
import com.harmony.qwen4.ui.localizeDiagnosticsSourceLine
import com.harmony.qwen4.ui.localizeDiagnosticsSwiftOverlayLine
import com.harmony.qwen4.ui.localizeDiagnosticsVersionLine
import com.harmony.qwen4.ui.localizeOemBatteryGuide
import com.harmony.qwen4.ui.localizeRamThermalSiliconLine
import com.harmony.qwen4.ui.localizeSocBadgeLabel
import com.harmony.qwen4.ui.localizedArtifactTitle
import com.harmony.qwen4.ui.localizedCanvasTitle
import com.harmony.qwen4.ui.openAppSettingsBtn
import com.harmony.qwen4.ui.packImageLowRamBadge
import com.harmony.qwen4.ui.packImageSubtitle
import com.harmony.qwen4.ui.packVoiceSubtitle
import com.harmony.qwen4.ui.permMicDeniedDialogBody
import com.harmony.qwen4.ui.permMicDeniedDialogTitle
import com.harmony.qwen4.ui.permNotifDeniedDialogBody
import com.harmony.qwen4.ui.permNotifDeniedDialogTitle
import com.harmony.qwen4.ui.resolveLocalApiCardStatus
import com.harmony.qwen4.ui.shouldStackDrawerHeader
import com.harmony.qwen4.ui.tashkeelContrastGuardedNotice
import com.harmony.qwen4.ui.unableToShareImageToast
import com.harmony.qwen4.ui.unableToSharePhotoToast
import com.harmony.qwen4.ui.voiceInputUnavailableToast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive JVM regression test suite for ALL 9 `[P1]` fixes from
 * `V41_BRUTAL_A11Y_AR_PERMS_AUDIT.md`:
 * - `[P1-1]` Permanent permission denial (`USER_FIXED`) rationale + App Settings deep-link
 * - `[P1-2]` Internal `SnackbarHost` inside `LiveVoiceDialog`
 * - `[P1-3]` `200%` font-scale HTML card `FlowRow` buttons (`>= 48.dp`)
 * - `[P1-4]` `200%` font-scale Drawer header responsive stacking (no mid-word split)
 * - `[P1-5]` Arabic poetry broken-meter wavy underline strictly under actual text bounds
 * - `[P1-6]` Mathematical WCAG 2.1 AA (`>= 4.5:1`) across ALL Light/Dark/Sepia Tajweed + CPAL palettes
 * - `[P1-7]` Arabic BiDi isolates (`\u2066...\u2069`) for `@abualhesh`, `DSP/JNI`, MCP, Onboarding, Models
 * - `[P1-8]` Elimination of untranslated hardcoded English strings in Arabic mode
 * - `[P1-9]` Full-duplex `AudioRecord.read() < 0` fallback recovery (zero zombie listening state)
 */
class V41A11yArabicBidiPermsUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun hasBalancedBidiIsolates(text: String): Boolean {
        var depth = 0
        for (ch in text) {
            when (ch) {
                BIDI_LRI, '\u2067', '\u2068' -> depth++
                BIDI_PDI -> {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return depth == 0
    }

    // =========================================================================
    // [P1-1] Permanent Permission Denial Rationale & Settings Deep-Link
    // =========================================================================

    @Test
    fun p1_1_permissionPolicyDetectsPermanentDenialAndWiresAppSettingsDeepLink() {
        // Already granted -> never prompt or show settings dialog
        assertEquals(
            PermissionRequestAction.ALREADY_GRANTED,
            RuntimePermissionPolicy.resolveAction(isGranted = true, wasRequestedBefore = false, shouldShowRationale = false),
        )
        assertEquals(
            PermissionRequestAction.ALREADY_GRANTED,
            RuntimePermissionPolicy.resolveAction(isGranted = true, wasRequestedBefore = true, shouldShowRationale = false),
        )

        // First request (never requested yet, rationale=false) -> prompt OS dialog
        assertEquals(
            PermissionRequestAction.REQUEST_SYSTEM_PROMPT,
            RuntimePermissionPolicy.resolveAction(isGranted = false, wasRequestedBefore = false, shouldShowRationale = false),
        )

        // Denied once (wasRequested=true, rationale=true) -> OS will still display prompt
        assertEquals(
            PermissionRequestAction.REQUEST_SYSTEM_PROMPT,
            RuntimePermissionPolicy.resolveAction(isGranted = false, wasRequestedBefore = true, shouldShowRationale = true),
        )
        assertFalse(
            RuntimePermissionPolicy.isPermanentlyDeniedAfterResult(granted = false, shouldShowRationale = true),
        )

        // Denied permanently / USER_FIXED (wasRequested=true, rationale=false) -> App Settings deep-link!
        assertEquals(
            PermissionRequestAction.SHOW_PERMANENT_DENIAL_SETTINGS_DIALOG,
            RuntimePermissionPolicy.resolveAction(isGranted = false, wasRequestedBefore = true, shouldShowRationale = false),
        )
        assertTrue(
            RuntimePermissionPolicy.isPermanentlyDeniedAfterResult(granted = false, shouldShowRationale = false),
        )
        assertFalse(
            RuntimePermissionPolicy.isPermanentlyDeniedAfterResult(granted = true, shouldShowRationale = false),
        )
        assertEquals("package:com.harmony.qwen4", RuntimePermissionPolicy.buildAppSettingsUriString("com.harmony.qwen4"))

        // Bilingual EN + AR permanent denial dialog copy + "Open App Settings" / "فتح إعدادات التطبيق"
        assertEquals("Open App Settings", EnglishStrings.openAppSettingsBtn)
        assertEquals("فتح إعدادات التطبيق", ArabicStrings.openAppSettingsBtn)
        for ((en, ar) in listOf(
            EnglishStrings.permMicDeniedDialogTitle to ArabicStrings.permMicDeniedDialogTitle,
            EnglishStrings.permMicDeniedDialogBody to ArabicStrings.permMicDeniedDialogBody,
            EnglishStrings.permNotifDeniedDialogTitle to ArabicStrings.permNotifDeniedDialogTitle,
            EnglishStrings.permNotifDeniedDialogBody to ArabicStrings.permNotifDeniedDialogBody,
        )) {
            assertTrue(en.isNotBlank())
            assertTrue(OfflineTtsController.containsArabicScript(ar))
            assertNotEquals(en, ar)
        }

        // Source wiring in LiveVoiceScreen.kt & HarmonyApp.kt
        val liveVoiceSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        assertTrue(liveVoiceSrc.contains("ActivityCompat.shouldShowRequestPermissionRationale"))
        assertTrue(liveVoiceSrc.contains("RuntimePermissionPolicy.createAppSettingsIntent"))
        assertTrue(liveVoiceSrc.contains("strings.openAppSettingsBtn"))

        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("ActivityCompat.shouldShowRequestPermissionRationale"))
        assertTrue(appSrc.contains("RuntimePermissionPolicy.createAppSettingsIntent"))
        assertTrue(appSrc.contains("strings.openAppSettingsBtn"))
    }

    @Test
    fun p1_1_onResumeAutoUpgradesFullDuplexAfterAppSettingsGrant() {
        // Permanent denial recovery: tapping "Open App Settings" dismisses the dialog
        // (showMicPermanentDenialDialog = false) and sets pendingMicSettingsReturn = true.
        // Even if permissionDeclinedFallback was false, returning on ON_RESUME with RECORD_AUDIO
        // granted MUST auto-upgrade into Full-Duplex!
        assertTrue(
            RuntimePermissionPolicy.shouldAutoUpgradeFullDuplexOnResume(
                hasRecordAudioPermission = true,
                usingFullDuplex = false,
                fullDuplexPaused = false,
                pendingMicSettingsReturn = true,
                showMicPermanentDenialDialog = false,
                permissionDeclinedFallback = false,
            ),
        )

        // Manual grant in Android Settings while in declined fallback mode also upgrades
        assertTrue(
            RuntimePermissionPolicy.shouldAutoUpgradeFullDuplexOnResume(
                hasRecordAudioPermission = true,
                usingFullDuplex = false,
                fullDuplexPaused = false,
                pendingMicSettingsReturn = false,
                showMicPermanentDenialDialog = false,
                permissionDeclinedFallback = true,
            ),
        )

        // Returning from Settings WITHOUT granting RECORD_AUDIO must NOT upgrade
        assertFalse(
            RuntimePermissionPolicy.shouldAutoUpgradeFullDuplexOnResume(
                hasRecordAudioPermission = false,
                usingFullDuplex = false,
                fullDuplexPaused = false,
                pendingMicSettingsReturn = true,
                showMicPermanentDenialDialog = false,
                permissionDeclinedFallback = true,
            ),
        )

        // User explicitly paused Full-Duplex -> must NOT auto-resume on ON_RESUME
        assertFalse(
            RuntimePermissionPolicy.shouldAutoUpgradeFullDuplexOnResume(
                hasRecordAudioPermission = true,
                usingFullDuplex = false,
                fullDuplexPaused = true,
                pendingMicSettingsReturn = true,
                showMicPermanentDenialDialog = false,
                permissionDeclinedFallback = true,
            ),
        )

        // Already running Full-Duplex -> no redundant restart
        assertFalse(
            RuntimePermissionPolicy.shouldAutoUpgradeFullDuplexOnResume(
                hasRecordAudioPermission = true,
                usingFullDuplex = true,
                fullDuplexPaused = false,
                pendingMicSettingsReturn = true,
                showMicPermanentDenialDialog = false,
                permissionDeclinedFallback = false,
            ),
        )

        // Ordinary ON_RESUME with no settings return / dialog / fallback must NOT surprise-start
        assertFalse(
            RuntimePermissionPolicy.shouldAutoUpgradeFullDuplexOnResume(
                hasRecordAudioPermission = true,
                usingFullDuplex = false,
                fullDuplexPaused = false,
                pendingMicSettingsReturn = false,
                showMicPermanentDenialDialog = false,
                permissionDeclinedFallback = false,
            ),
        )

        // Source-level regression guard: DisposableEffect(lifecycleOwner) must read live
        // vm.ui.value.fullDuplexSnapshot (not stale `state.fullDuplexSnapshot`) and wire pendingMicSettingsReturn.
        val liveVoiceSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        assertTrue(liveVoiceSrc.contains("var pendingMicSettingsReturn by rememberSaveable { mutableStateOf(false) }"))
        assertTrue(liveVoiceSrc.contains("pendingMicSettingsReturn = true"))
        assertTrue(liveVoiceSrc.contains("val liveSnap = vm.ui.value.fullDuplexSnapshot"))
        assertTrue(liveVoiceSrc.contains("RuntimePermissionPolicy.shouldAutoUpgradeFullDuplexOnResume("))
        val dispStart = liveVoiceSrc.indexOf("DisposableEffect(lifecycleOwner)")
        assertTrue("DisposableEffect(lifecycleOwner) missing", dispStart >= 0)
        val dispEnd = liveVoiceSrc.indexOf("LaunchedEffect(fdSnap.captureErrorNonce)", dispStart)
        assertTrue("LaunchedEffect boundary missing", dispEnd > dispStart)
        val dispBlock = liveVoiceSrc.substring(dispStart, dispEnd)
        assertFalse(
            "DisposableEffect(lifecycleOwner) must never capture stale initial state.fullDuplexSnapshot",
            dispBlock.contains("state.fullDuplexSnapshot"),
        )
    }

    // =========================================================================
    // [P1-2] Internal SnackbarHost Inside LiveVoiceDialog
    // =========================================================================

    @Test
    fun p1_2_liveVoiceDialogHostsInternalSnackbarHostAboveOpaqueSurface() {
        val liveVoiceSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        assertTrue("LiveVoiceDialog must create its own SnackbarHostState", liveVoiceSrc.contains("val dialogSnackbarHostState = remember { SnackbarHostState() }"))
        assertTrue("LiveVoiceDialog must render SnackbarHost inside Dialog", liveVoiceSrc.contains("SnackbarHost("))
        assertTrue("LiveVoiceDialog must route permission fallback notice to internal SnackbarHost", liveVoiceSrc.contains("showDialogNotice(aw.fullDuplexFallbackNotice)"))
        assertTrue("LiveVoiceDialog must route capture error notice to internal SnackbarHost", liveVoiceSrc.contains("showDialogNotice(strings.fullDuplexMicInterruptedNotice)"))
    }

    // =========================================================================
    // [P1-3] & [P1-4] 200% Font Scale HTML Card FlowRow & Drawer Header Stacking
    // =========================================================================

    @Test
    fun p1_3_and_p1_4_htmlCardUsesFlowRowAndDrawerHeaderStacksAtLargeFontScale() {
        val mdSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/MarkdownMessage.kt").readText()
        val tapIdx = mdSrc.indexOf("strings.artifactTapToPreview")
        val codeIdx = mdSrc.indexOf("strings.codeTabLabel", startIndex = tapIdx.coerceAtLeast(0))
        assertTrue(tapIdx > 0 && codeIdx > tapIdx)
        val buttonsSection = mdSrc.substring(tapIdx, codeIdx)
        assertTrue("HTML card buttons must use FlowRow instead of horizontalScroll Row", buttonsSection.contains("FlowRow("))
        assertFalse("HTML card buttons must not use horizontalScroll", buttonsSection.contains("horizontalScroll"))

        // Drawer header responsive stacking threshold prevents mid-word splits (المحاد/ثات, Harmon/y)
        assertFalse(shouldStackDrawerHeader(fontScale = 1.0f))
        assertFalse(shouldStackDrawerHeader(fontScale = 1.3f))
        assertTrue(shouldStackDrawerHeader(fontScale = 1.4f))
        assertTrue(shouldStackDrawerHeader(fontScale = 1.5f))
        assertTrue(shouldStackDrawerHeader(fontScale = 2.0f))
        assertTrue(shouldStackDrawerHeader(fontScale = 1.0f, drawerWidthDp = 220f))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("shouldStackDrawerHeader(fontScale)"))
    }

    // =========================================================================
    // [P1-5] Arabic Poetry Broken-Meter Wavy Underline Geometry
    // =========================================================================

    @Test
    fun p1_5_poetryWaveUnderlineSpansStrictlyRenderedGlyphBoundsWithDiacriticClearance() {
        // Single short RTL hemistich occupying right half [180..360] of 360px card
        val shortRtlLine = listOf(PoetryLineMetrics(left = 180f, right = 360f, bottom = 44f))
        val singleSegs = computePoetryWaveSegments(
            lines = shortRtlLine,
            bottomClearancePx = 6f,
            ampPx = 3f,
            strokeWidthPx = 3f,
            maxHeightPx = 68f,
        )
        assertEquals(1, singleSegs.size)
        assertEquals("Wave must NOT start at x=0 across empty whitespace", 180f, singleSegs[0].startX, 0.01f)
        assertEquals(360f, singleSegs[0].endX, 0.01f)
        assertTrue(
            "Wave baseline (${singleSegs[0].baselineY}) must clear line.bottom + clearance (${44f + 6f})",
            singleSegs[0].baselineY >= 50f,
        )
        assertTrue(
            "Wave stroke must stay within padded container height",
            singleSegs[0].baselineY + 3f + 1.5f <= 68f,
        )

        // Multi-line wrapped hemistich: upper line + shorter lower line + zero-width blank skipped
        val multiLines = listOf(
            PoetryLineMetrics(left = 20f, right = 340f, bottom = 44f),
            PoetryLineMetrics(left = 210f, right = 340f, bottom = 88f),
            PoetryLineMetrics(left = 340f, right = 340f, bottom = 132f),
        )
        val multiSegs = computePoetryWaveSegments(
            lines = multiLines,
            bottomClearancePx = 6f,
            ampPx = 3f,
            strokeWidthPx = 3f,
            maxHeightPx = 112f,
        )
        assertEquals("Must underline both non-empty lines and skip empty line", 2, multiSegs.size)
        assertEquals(20f, multiSegs[0].startX, 0.01f)
        assertEquals(340f, multiSegs[0].endX, 0.01f)
        assertEquals(210f, multiSegs[1].startX, 0.01f)
        assertEquals(340f, multiSegs[1].endX, 0.01f)
        assertTrue("Second line wave must sit below first line wave", multiSegs[1].baselineY > multiSegs[0].baselineY)

        val mdSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/MarkdownMessage.kt").readText()
        assertTrue(mdSrc.contains("onTextLayout = { textLayout = it }"))
        assertTrue(mdSrc.contains("layout.getLineLeft("))
        assertTrue(mdSrc.contains("layout.getLineRight("))
        assertTrue(mdSrc.contains("layout.getLineBottom("))
        assertTrue(mdSrc.contains("computePoetryWaveSegments("))
    }

    // =========================================================================
    // [P1-6] Mathematical WCAG 2.1 AA (>= 4.5:1) Tajweed & Tashkeel CPAL Contrast
    // =========================================================================

    @Test
    fun p1_6_allTajweedAndTashkeelCpalPalettesMathematicallyPassWcagAa45AcrossLightDarkSepia() {
        val lightWhite = Color(0xFFFFFFFF)
        val lightBg = LightPalette.background // #F8FAFC
        val lightSurfaceVariant = LightPalette.surfaceVariant // #F1F5F9
        val darkBg = AmoledDarkPalette.background // #0E1015
        val darkSurface = AmoledDarkPalette.surface // #13161D
        val sepiaBg = Color(0xFFFBF4E4)

        // 1. ALL 8 TajweedColorBucket x 3 themes = 24 colors MUST pass WCAG 2.1 AA >= 4.5:1
        assertEquals(8, TajweedColorBucket.entries.size)
        for (bucket in TajweedColorBucket.entries) {
            val lightRatioW = QuranTajweedRenderer.wcagContrastRatio(bucket.lightColor, lightWhite)
            val lightRatioBg = QuranTajweedRenderer.wcagContrastRatio(bucket.lightColor, lightBg)
            val lightRatioSv = QuranTajweedRenderer.wcagContrastRatio(bucket.lightColor, lightSurfaceVariant)
            assertTrue("Tajweed ${bucket.name} LIGHT vs #FFFFFF must be >= 4.5:1 (was $lightRatioW)", lightRatioW >= 4.5)
            assertTrue("Tajweed ${bucket.name} LIGHT vs #F8FAFC must be >= 4.5:1 (was $lightRatioBg)", lightRatioBg >= 4.5)
            assertTrue("Tajweed ${bucket.name} LIGHT vs #F1F5F9 must be >= 4.5:1 (was $lightRatioSv)", lightRatioSv >= 4.5)

            val darkRatioBg = QuranTajweedRenderer.wcagContrastRatio(bucket.darkColor, darkBg)
            val darkRatioSf = QuranTajweedRenderer.wcagContrastRatio(bucket.darkColor, darkSurface)
            assertTrue("Tajweed ${bucket.name} DARK vs #0E1015 must be >= 4.5:1 (was $darkRatioBg)", darkRatioBg >= 4.5)
            assertTrue("Tajweed ${bucket.name} DARK vs #13161D must be >= 4.5:1 (was $darkRatioSf)", darkRatioSf >= 4.5)

            val sepiaRatio = QuranTajweedRenderer.wcagContrastRatio(bucket.sepiaColor, sepiaBg)
            assertTrue("Tajweed ${bucket.name} SEPIA vs #FBF4E4 must be >= 4.5:1 (was $sepiaRatio)", sepiaRatio >= 4.5)
        }

        // 2. ALL 3 TashkeelSurfaceTheme x ALL 6 TashkeelPaletteChoice = 18 combinations >= 4.5:1
        val surfaceBgs = mapOf(
            TashkeelSurfaceTheme.LIGHT to listOf("#FFFFFF", "#F8FAFC", "#F1F5F9"),
            TashkeelSurfaceTheme.DARK to listOf("#0E1015", "#13161D"),
            TashkeelSurfaceTheme.SEPIA to listOf("#FBF4E4"),
        )
        for (surface in TashkeelSurfaceTheme.entries) {
            val bgs = surfaceBgs.getValue(surface)
            for (choice in TashkeelPaletteChoice.entries) {
                val fgHex = TashkeelKitabEngine.resolveEffectiveHexColor(surface, choice)
                for (bgHex in bgs) {
                    val ratio = TashkeelKitabEngine.wcagContrastRatio(fgHex, bgHex)
                    assertTrue(
                        "Tashkeel CPAL ($surface, $choice -> $fgHex) vs $bgHex must be >= 4.5:1 (was $ratio)",
                        ratio >= 4.5,
                    )
                }
            }
        }

        // 3. Explicit contrast guard blocks invisible BLACK-on-DARK (1.07:1) & WHITE-on-LIGHT/SEPIA (1.10:1/1.00:1)
        assertTrue(TashkeelKitabEngine.isChoiceContrastGuarded(TashkeelSurfaceTheme.DARK, TashkeelPaletteChoice.BLACK))
        assertTrue(TashkeelKitabEngine.isChoiceContrastGuarded(TashkeelSurfaceTheme.LIGHT, TashkeelPaletteChoice.WHITE))
        assertTrue(TashkeelKitabEngine.isChoiceContrastGuarded(TashkeelSurfaceTheme.SEPIA, TashkeelPaletteChoice.WHITE))
        assertFalse(TashkeelKitabEngine.isChoiceContrastGuarded(TashkeelSurfaceTheme.LIGHT, TashkeelPaletteChoice.BLACK))
        assertFalse(TashkeelKitabEngine.isChoiceContrastGuarded(TashkeelSurfaceTheme.DARK, TashkeelPaletteChoice.WHITE))
        assertEquals(TashkeelCpalPalette.WHITE, TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.DARK, TashkeelPaletteChoice.BLACK))
        assertEquals(TashkeelCpalPalette.BLACK, TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.LIGHT, TashkeelPaletteChoice.WHITE))
        assertEquals(TashkeelCpalPalette.BLACK, TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.SEPIA, TashkeelPaletteChoice.WHITE))
        assertEquals("#9A4D00", TashkeelKitabEngine.resolveEffectiveHexColor(TashkeelSurfaceTheme.SEPIA, TashkeelPaletteChoice.AUTO))

        // 4. WebView CSS emits override-colors for Sepia AMBER (#9A4D00) & Dark BLUE (#60A5FA)
        val dummyWoff = tempFolder.newFile("TashkeelKitab-Harmony.woff2").apply { writeBytes(byteArrayOf('w'.code.toByte(), 'O'.code.toByte(), 'F'.code.toByte(), '2'.code.toByte())) }
        val sepiaCss = TashkeelKitabEngine.buildWebViewStyleBlockForState(
            state = TashkeelRenderState(
                mode = AutoTashkeelMode.FULL,
                paletteChoice = TashkeelPaletteChoice.AUTO,
                webViewFontFormat = TashkeelFontFormat.WOFF2,
                webViewFontFile = dummyWoff,
            ),
            htmlContent = "<p>مرحبا بالعالم</p>",
            isDarkTheme = false,
            surfaceOverride = TashkeelSurfaceTheme.SEPIA,
        )
        assertTrue("Sepia WebView CSS must override AMBER to WCAG AA #9A4D00", sepiaCss.contains("override-colors: 0 #9A4D00;"))

        // 5. OpenType CPAL BGRA patching preserves exact SFNT & head.checkSumAdjustment
        val srcTtf = File(tempFolder.newFolder("cpal_wcag_src"), TashkeelFontFormat.TTF.filename).apply {
            writeBytes(buildMinimalCpalTtf())
        }
        val cacheDir = tempFolder.newFolder("cpal_wcag_cache")
        val sepiaTtf = TashkeelKitabEngine.materializePaletteTtf(
            sourceTtf = srcTtf,
            targetPalette = TashkeelCpalPalette.AMBER,
            cacheDir = cacheDir,
            sourceTag = "wcag",
            overrideHexColor = "#9A4D00",
        )
        assertTrue(TashkeelKitabEngine.verifyOpenTypeChecksums(sepiaTtf))
        assertEquals(3, TashkeelKitabEngine.readCpalDefaultColorRecordIndex(sepiaTtf))

        // 6. [P2-3] Partial mid-stream ornate Quran opener (﴿ without closing ﴾ yet) stays excluded
        assertTrue(TashkeelKitabEngine.isSacredQuranOrTajweedText("قال تعالى: \uFD3Fبِسْمِ ٱللَّهِ"))
        assertFalse(TashkeelKitabEngine.shouldApplyAutoTashkeel("قال تعالى: \uFD3Fبِسْمِ ٱللَّهِ", AutoTashkeelMode.FULL))
    }

    // =========================================================================
    // [P1-7] Arabic BiDi Isolates (LRI/PDI)
    // =========================================================================

    @Test
    fun p1_7_arabicBidiStringsWrapHandlesPathsUnitsInLriPdiWithCleanWawSpacing() {
        val aboutAr = ArabicStrings.audioWorkflow.aboutVoiceLicensesBody
        assertTrue("@abualhesh must be LTR-isolated", aboutAr.contains("${BIDI_LRI}@abualhesh${BIDI_PDI}"))
        assertTrue("DSP must be space-separated after waw and LTR-isolated", aboutAr.contains("و ${BIDI_LRI}DSP${BIDI_PDI}"))
        assertTrue("JNI must be space-separated after waw and LTR-isolated", aboutAr.contains("و ${BIDI_LRI}JNI${BIDI_PDI}"))
        assertTrue("CONTRIBUTORS.md must be LTR-isolated", aboutAr.contains("${BIDI_LRI}CONTRIBUTORS.md${BIDI_PDI}"))
        assertTrue("harmony-hexagon-v81 must be LTR-isolated", aboutAr.contains("${BIDI_LRI}harmony-hexagon-v81${BIDI_PDI}"))
        assertTrue("harmony-android must be LTR-isolated", aboutAr.contains("${BIDI_LRI}harmony-android${BIDI_PDI}"))
        assertFalse("Must not glue waw directly onto DSP", aboutAr.contains("وDSP"))
        assertFalse("Must not glue waw directly onto JNI", aboutAr.contains("وJNI"))
        assertTrue("BiDi isolates must be balanced in aboutVoiceLicensesBody", hasBalancedBidiIsolates(aboutAr))

        val cpuNoticeAr = ArabicStrings.hwCpuSlowNoticeBody
        assertTrue(cpuNoticeAr.contains("و ${BIDI_LRI}Gen 6${BIDI_PDI}"))
        assertTrue(cpuNoticeAr.contains("و ${BIDI_LRI}Extreme${BIDI_PDI}"))
        assertFalse("Must not glue waw directly before LRI", cpuNoticeAr.contains("و${BIDI_LRI}"))
        assertTrue(hasBalancedBidiIsolates(cpuNoticeAr))

        val voiceSubAr = ArabicStrings.packVoiceSubtitle
        assertTrue(voiceSubAr.contains("${BIDI_LRI}Cohere Transcribe 2.0${BIDI_PDI}"))
        assertTrue(voiceSubAr.contains("و ${BIDI_LRI}Supertonic-3${BIDI_PDI}"))
        assertTrue(voiceSubAr.contains("و ${BIDI_LRI}Smart Turn v3.2${BIDI_PDI}"))
        assertFalse(voiceSubAr.contains("وSupertonic"))
        assertFalse(voiceSubAr.contains("وSmart"))
        assertTrue(hasBalancedBidiIsolates(voiceSubAr))

        val imgSubAr = ArabicStrings.packImageSubtitle
        assertTrue("8 GB+ RAM requirement must be LTR-isolated with NBSP", imgSubAr.contains("${BIDI_LRI}8\u00A0GB+${BIDI_PDI}"))
        assertTrue(hasBalancedBidiIsolates(imgSubAr))
        assertTrue(ArabicStrings.packImageLowRamBadge.contains("${BIDI_LRI}8\u00A0GB+${BIDI_PDI}"))

        val mcpSubAr = ArabicStrings.mcp.pcPresetSubtitle
        assertTrue(mcpSubAr.contains("${BIDI_LRI}@pc${BIDI_PDI}"))
        assertTrue(mcpSubAr.contains("${BIDI_LRI}@mac${BIDI_PDI}"))
        assertTrue(mcpSubAr.contains("${BIDI_LRI}@server${BIDI_PDI}"))
        assertTrue(mcpSubAr.contains("(${BIDI_LRI}@handle${BIDI_PDI})"))
        assertTrue(hasBalancedBidiIsolates(mcpSubAr))

        val mcpSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/McpServersSection.kt").readText()
        assertFalse("McpServersSection must not render raw 'HTTP :8765' colon-prefix glitch", mcpSrc.contains("HTTP :8765"))
        assertTrue(mcpSrc.contains("\"HTTP 8765\""))
    }

    // =========================================================================
    // [P1-8] Zero Untranslated Hardcoded English Strings in Arabic Mode
    // =========================================================================

    @Test
    fun p1_8_arabicModeLocalizesHtmlPreviewDiagnosticsModelsAndChatToasts() {
        // 1. Default artifact & canvas titles translate cleanly in Arabic while preserving custom titles
        val defaultTitles = listOf(
            "Interactive HTML Preview" to WebArtifact.Kind.HTML,
            "SVG Vector Preview" to WebArtifact.Kind.SVG,
            "CSV Data Table" to WebArtifact.Kind.CSV,
            "Markdown Document" to WebArtifact.Kind.MARKDOWN,
            "JSON Data" to WebArtifact.Kind.JSON,
            "Code Snippet" to WebArtifact.Kind.CODE,
        )
        for ((title, kind) in defaultTitles) {
            assertEquals(title, EnglishStrings.localizedArtifactTitle(title, kind))
            val ar = ArabicStrings.localizedArtifactTitle(title, kind)
            assertTrue("Arabic default artifact title for '$title' must contain Arabic script (got '$ar')", OfflineTtsController.containsArabicScript(ar))
            assertNotEquals(title, ar)
            assertTrue(hasBalancedBidiIsolates(ar))
            assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.localizedCanvasTitle(title)))
        }
        assertEquals("Solar Calculator", ArabicStrings.localizedArtifactTitle("Solar Calculator", WebArtifact.Kind.HTML))

        // 2. All 13 visible Arabic Diagnostics & API controls localized
        val socProfile = DspSkelExtractor.SocProfile(
            tier = DspSkelExtractor.SupportTier.UNSUPPORTED,
            targetArch = null,
            detectedSoc = "ranchu",
            badgeLabel = "ARM64 CPU Mode (Unsupported NPU SoC: ranchu)",
        )
        val arPairs = listOf(
            EnglishStrings.devRotateKeyBtn to ArabicStrings.devRotateKeyBtn,
            EnglishStrings.devCopyCurlBtn to ArabicStrings.devCopyCurlBtn,
            EnglishStrings.localizeSocBadgeLabel(socProfile) to ArabicStrings.localizeSocBadgeLabel(socProfile),
            EnglishStrings.localizeDiagnosticsVersionLine("4.0.0", "play", 4096L, false, false) to
                ArabicStrings.localizeDiagnosticsVersionLine("4.0.0", "play", 4096L, false, false),
            EnglishStrings.devDiagnosticsCapabilitiesHeader("v4.0.0 (V8)") to
                ArabicStrings.devDiagnosticsCapabilitiesHeader("v4.0.0 (V8)"),
            EnglishStrings.localizeDiagnosticsSourceLine("Official Harmony Catalog · Locked Harmony Engine") to
                ArabicStrings.localizeDiagnosticsSourceLine("Official Harmony Catalog · Locked Harmony Engine"),
            EnglishStrings.localizeDiagnosticsKernelLine("ARM64 NEON CPU Fallback (no i8mm)") to
                ArabicStrings.localizeDiagnosticsKernelLine("ARM64 NEON CPU Fallback (no i8mm)"),
            EnglishStrings.localizeDiagnosticsDflash2Line("Not installed (optional 263 MiB)") to
                ArabicStrings.localizeDiagnosticsDflash2Line("Not installed (optional 263 MiB)"),
            EnglishStrings.localizeDiagnosticsSwiftOverlayLine("Not downloaded (optional +0 B RAM)") to
                ArabicStrings.localizeDiagnosticsSwiftOverlayLine("Not downloaded (optional +0 B RAM)"),
            EnglishStrings.localizeDiagnosticsQ4pcLine("Disk-Backed Auto (<14.5 GiB DRAM · 0 .q4pc)") to
                ArabicStrings.localizeDiagnosticsQ4pcLine("Disk-Backed Auto (<14.5 GiB DRAM · 0 .q4pc)"),
            EnglishStrings.localizeRamThermalSiliconLine("12GB", "NONE (0)", "NOT_RUN") to
                ArabicStrings.localizeRamThermalSiliconLine("12GB", "NONE (0)", "NOT_RUN"),
            EnglishStrings.localizeOemBatteryGuide("Google", "App Info -> Battery", false) to
                ArabicStrings.localizeOemBatteryGuide("Google", "App Info -> Battery", false),
            EnglishStrings.cameraUnavailableToast to ArabicStrings.cameraUnavailableToast,
            EnglishStrings.voiceInputUnavailableToast to ArabicStrings.voiceInputUnavailableToast,
            EnglishStrings.unableToShareImageToast to ArabicStrings.unableToShareImageToast,
            EnglishStrings.unableToSharePhotoToast to ArabicStrings.unableToSharePhotoToast,
            EnglishStrings.couldNotOpenBrowserToast to ArabicStrings.couldNotOpenBrowserToast,
            EnglishStrings.fileSaverUnavailableToast to ArabicStrings.fileSaverUnavailableToast,
            EnglishStrings.formatKbSize(42L) to ArabicStrings.formatKbSize(42L),
            EnglishStrings.cleanTempFilesBtn(3) to ArabicStrings.cleanTempFilesBtn(3),
            EnglishStrings.byomLoadCustomBtn to ArabicStrings.byomLoadCustomBtn,
            EnglishStrings.byomDialogTitle to ArabicStrings.byomDialogTitle,
            EnglishStrings.byomSaveActivateBtn to ArabicStrings.byomSaveActivateBtn,
            EnglishStrings.fullDuplexMicInterruptedNotice to ArabicStrings.fullDuplexMicInterruptedNotice,
            EnglishStrings.tashkeelContrastGuardedNotice to ArabicStrings.tashkeelContrastGuardedNotice,
            EnglishStrings.liveCanvasWebViewDesc to ArabicStrings.liveCanvasWebViewDesc,
        )
        for ((en, ar) in arPairs) {
            assertTrue("EN string must not be blank", en.isNotBlank())
            assertTrue("AR string must contain Arabic script (got '$ar')", OfflineTtsController.containsArabicScript(ar))
            assertNotEquals("AR string must differ from EN: $en", en, ar)
            assertTrue("AR string BiDi isolates must be balanced: $ar", hasBalancedBidiIsolates(ar))
        }

        val (_, arStoppedApiStatus) = resolveLocalApiCardStatus(EndpointMode.LOCAL_NPU, EngineTelemetry(), isArabic = true)
        assertTrue(OfflineTtsController.containsArabicScript(arStoppedApiStatus))

        // [P2-1] Auto palette label no longer advertises unwired Sepia app theme
        assertFalse(EnglishStrings.autoTashkeelPaletteLabel(TashkeelPaletteChoice.AUTO).contains("Sepia"))
        assertFalse(ArabicStrings.autoTashkeelPaletteLabel(TashkeelPaletteChoice.AUTO).contains("سيبيا"))

        // Hardcoded English regressions removed from UI sources
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertFalse(chatSrc.contains("onToast(\"Camera unavailable on this device\")"))
        assertFalse(chatSrc.contains("onToast(\"Voice input unavailable on this device\")"))
        assertFalse(chatSrc.contains("onToast(\"Unable to share image\")"))
        assertFalse(chatSrc.contains("onToast(\"Unable to share photo\")"))
        assertFalse(chatSrc.contains("onToast(\"Could not open browser\")"))

        val previewSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveArtifactPreview.kt").readText()
        assertFalse(previewSrc.contains("onToast(\"File saver unavailable on this device\")"))

        val apiSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertFalse(apiSrc.contains("Text(\"Rotate Key\")"))
        assertFalse(apiSrc.contains("Text(\"Copy curl\")"))
        assertFalse(apiSrc.contains("text = \"Engine Capabilities •"))

        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertFalse(modelsSrc.contains("Text(\"Load Custom Model\")"))
        assertFalse(modelsSrc.contains("Text(\"Save & Activate\")"))
    }

    // =========================================================================
    // [P1-9] Full-Duplex AudioRecord.read() < 0 Recovery (Zero Zombie State)
    // =========================================================================

    @Test
    fun p1_9_audioRecordNegativeReadInvokesFallbackAndExitsZombieListeningState() {
        val validSamples = mutableListOf<Int>()
        val fatalErrors = mutableListOf<Int>()

        // Normal positive read continues loop
        assertTrue(
            AndroidFullDuplexAudioDriver.dispatchAudioReadResult(
                read = 320,
                stillRunning = true,
                onValidSamples = { validSamples += it },
                onFatalError = { fatalErrors += it },
            ),
        )
        assertEquals(listOf(320), validSamples)
        assertTrue(fatalErrors.isEmpty())

        // Zero-length read continues cleanly without error
        assertTrue(
            AndroidFullDuplexAudioDriver.dispatchAudioReadResult(
                read = 0,
                stillRunning = true,
                onValidSamples = { validSamples += it },
                onFatalError = { fatalErrors += it },
            ),
        )
        assertTrue(fatalErrors.isEmpty())

        // Fatal negative read (ERROR_DEAD_OBJECT = -6) while running MUST fire onFatalError and break loop
        assertFalse(
            AndroidFullDuplexAudioDriver.dispatchAudioReadResult(
                read = -6,
                stillRunning = true,
                onValidSamples = { validSamples += it },
                onFatalError = { fatalErrors += it },
            ),
        )
        assertEquals(listOf(-6), fatalErrors)

        // Deliberate stop (stillRunning = false) must NOT trigger spurious fatal error
        fatalErrors.clear()
        assertFalse(
            AndroidFullDuplexAudioDriver.dispatchAudioReadResult(
                read = -6,
                stillRunning = false,
                onValidSamples = { validSamples += it },
                onFatalError = { fatalErrors += it },
            ),
        )
        assertTrue(fatalErrors.isEmpty())

        // FullDuplexVoiceSession transitions cleanly out of LISTENING -> FALLBACK_HALF_DUPLEX
        val flushCount = AtomicInteger(0)
        val fakeSink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {
                flushCount.incrementAndGet()
            }
            override fun release() {}
        }
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 1L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = ""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = 0f
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String = "{}"
            override fun synthesizePcm16(handle: Long, text: String, langHint: String, speed: Float, odeSteps: Int, useMidpoint: Boolean, outSampleRate: Int): ShortArray = ShortArray(0)
        }
        val fakeCallbacks = object : FullDuplexTurnCallbacks {
            override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
            override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {}
            override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
        }

        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = fakeSink,
            callbacks = fakeCallbacks,
            audioEngineHandleProvider = { 1L },
        )
        session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
        assertEquals(FullDuplexState.LISTENING, session.snapshot.value.state)
        assertTrue(session.snapshot.value.usingFullDuplex)

        session.handleCaptureFailure(-6)
        val after = session.snapshot.value
        assertEquals(FullDuplexState.FALLBACK_HALF_DUPLEX, after.state)
        assertFalse("Must exit active full-duplex mode on fatal mic read error", after.usingFullDuplex)
        assertTrue(after.permissionDeclinedFallback)
        assertEquals(-6, after.lastCaptureErrorCode)
        assertEquals(1, after.captureErrorNonce)
        assertTrue("Must flush playback on fatal mic failure", flushCount.get() >= 1)
        session.stop()

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("onCaptureError = { errorCode -> handleFullDuplexCaptureError(errorCode) }"))
        assertTrue(vmSrc.contains("fullDuplexSession.handleCaptureFailure(errorCode)"))
    }

    // =========================================================================
    // Strict UX Surface Guard: 5-Item Consumer Settings & 3-Option Model Catalog
    // =========================================================================

    @Test
    fun consumerFiveItemSettingsAndThreeOptionModelCatalogRemainStrictlyUntouched() {
        assertEquals(5, SettingsSurfaceSpec.NORMAL_USER_SECTION_COUNT)
        assertEquals(5, NormalSettingsSection.entries.size)
        assertEquals(3, HarmonyPackCatalog.EXPECTED_USER_VISIBLE_PACK_COUNT)
        assertEquals(3, HarmonyPackId.entries.size)
    }

    private fun buildMinimalCpalTtf(): ByteArray {
        fun otChecksum(bytes: ByteArray): Long {
            var sum = 0L
            var i = 0
            while (i < bytes.size) {
                val b0 = (bytes[i].toInt() and 0xFF).toLong()
                val b1 = if (i + 1 < bytes.size) (bytes[i + 1].toInt() and 0xFF).toLong() else 0L
                val b2 = if (i + 2 < bytes.size) (bytes[i + 2].toInt() and 0xFF).toLong() else 0L
                val b3 = if (i + 3 < bytes.size) (bytes[i + 3].toInt() and 0xFF).toLong() else 0L
                sum = (sum + ((b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3)) and 0xFFFFFFFFL
                i += 4
            }
            return sum
        }
        val cpal = ByteArray(42)
        val cpalBb = ByteBuffer.wrap(cpal).order(ByteOrder.BIG_ENDIAN)
        cpalBb.putShort(0)
        cpalBb.putShort(1)
        cpalBb.putShort(5)
        cpalBb.putShort(5)
        cpalBb.putInt(22)
        for (p in 0 until 5) cpalBb.putShort(p.toShort())
        val bgra = arrayOf(
            byteArrayOf(0xEB.toByte(), 0x63, 0x25, 0xFF.toByte()),
            byteArrayOf(0x27, 0x18, 0x11, 0xFF.toByte()),
            byteArrayOf(0xF6.toByte(), 0xF4.toByte(), 0xF3.toByte(), 0xFF.toByte()),
            byteArrayOf(0x06, 0x77, 0xD9.toByte(), 0xFF.toByte()),
            byteArrayOf(0x69, 0x96.toByte(), 0x05, 0xFF.toByte()),
        )
        for (c in bgra) cpalBb.put(c)

        val head = ByteArray(54)
        val headBb = ByteBuffer.wrap(head).order(ByteOrder.BIG_ENDIAN)
        headBb.putInt(0x00010000)
        headBb.putInt(0x00010000)
        headBb.putInt(0)
        headBb.putInt(0x5F0F3CF5)

        val cpalOff = 12 + 2 * 16
        val headOff = cpalOff + ((cpal.size + 3) and 3.inv())
        val totalLen = headOff + ((head.size + 3) and 3.inv())
        val font = ByteArray(totalLen)
        val bb = ByteBuffer.wrap(font).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00010000)
        bb.putShort(2)
        bb.putShort(32)
        bb.putShort(1)
        bb.putShort(0)
        bb.putInt(0x4350414C)
        bb.putInt(otChecksum(cpal).toInt())
        bb.putInt(cpalOff)
        bb.putInt(cpal.size)
        bb.putInt(0x68656164)
        bb.putInt(otChecksum(head).toInt())
        bb.putInt(headOff)
        bb.putInt(head.size)
        System.arraycopy(cpal, 0, font, cpalOff, cpal.size)
        System.arraycopy(head, 0, font, headOff, head.size)
        val adj = (0xB1B0AFBAL - otChecksum(font)) and 0xFFFFFFFFL
        ByteBuffer.wrap(font, headOff + 8, 4).order(ByteOrder.BIG_ENDIAN).putInt(adj.toInt())
        return font
    }
}
