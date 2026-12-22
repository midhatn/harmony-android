// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.graphics.Color
import com.harmony.qwen4.data.ApiHubEngineStatus
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ui.AmoledDarkPalette
import com.harmony.qwen4.ui.LightPalette
import com.harmony.qwen4.ui.buildInlineMarkdown
import com.harmony.qwen4.ui.clampLightboxPanOffset
import com.harmony.qwen4.ui.formatOnboardingDualSizeLabel
import com.harmony.qwen4.ui.friendlyArtifactTitle
import com.harmony.qwen4.ui.isApiHubPreviewDemo
import com.harmony.qwen4.ui.reconcileFullDuplexConsentBody
import com.harmony.qwen4.ui.resolveEffectiveApiHubStatus
import com.harmony.qwen4.ui.socTierColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

class QaUiA11yAndContrastUnitTest {

    private fun resolveAppFile(relativeFromApp: String): File {
        val candidates = listOf(
            File(relativeFromApp),
            File("app", relativeFromApp),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate app file: $relativeFromApp (cwd=${File(".").absolutePath})")
    }

    /**
     * Exact W3C WCAG 2.2 relative luminance formula (`sRGB -> linear -> 0.2126R + 0.7152G + 0.0722B`).
     */
    private fun relativeLuminance(color: Color): Double {
        fun linearize(channel: Float): Double {
            val c = channel.toDouble()
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)
    }

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun parseHexColor(hex: String): Color {
        val clean = hex.trim().removePrefix("#")
        val value = clean.toLong(16)
        val argb = if (clean.length == 6) (0xFF000000L or value) else value
        return Color(argb)
    }

    @Test
    fun lightAndDarkPalettesMeetWcag22AaContrastThresholds() {
        // LightPalette.primary (#0369A1) on #FFFFFF and #F8FAFC >= 4.5:1 (AA normal text)
        val primaryOnWhite = contrastRatio(LightPalette.primary, LightPalette.onPrimary)
        val primaryOnBg = contrastRatio(LightPalette.primary, LightPalette.background)
        assertTrue("LightPalette.primary vs onPrimary must be >= 4.5:1 (was $primaryOnWhite)", primaryOnWhite >= 4.5)
        assertTrue("LightPalette.primary vs background must be >= 4.5:1 (was $primaryOnBg)", primaryOnBg >= 4.5)

        // LightPalette.secondary (#047857) on #FFFFFF and #F8FAFC >= 4.5:1 (AA normal text)
        val secondaryOnWhite = contrastRatio(LightPalette.secondary, LightPalette.onSecondary)
        val secondaryOnBg = contrastRatio(LightPalette.secondary, LightPalette.background)
        assertTrue("LightPalette.secondary vs onSecondary must be >= 4.5:1 (was $secondaryOnWhite)", secondaryOnWhite >= 4.5)
        assertTrue("LightPalette.secondary vs background must be >= 4.5:1 (was $secondaryOnBg)", secondaryOnBg >= 4.5)

        // Outline tokens >= 3.0:1 (WCAG 2.2 AA non-text UI component contrast)
        val lightOutlineRatio = contrastRatio(LightPalette.outline, LightPalette.surface)
        assertTrue("LightPalette.outline vs surface must be >= 3.0:1 (was $lightOutlineRatio)", lightOutlineRatio >= 3.0)

        val darkOutlineRatio = contrastRatio(AmoledDarkPalette.outline, AmoledDarkPalette.background)
        assertTrue("AmoledDarkPalette.outline vs background must be >= 3.0:1 (was $darkOutlineRatio)", darkOutlineRatio >= 3.0)

        // Theme-aware socTierColor must achieve >= 4.5:1 in BOTH Light and Dark modes for every SoC tier
        for (tier in DspSkelExtractor.SupportTier.entries) {
            // Backward compatibility: default arg equals isDark = true
            assertEquals(socTierColor(tier, isDark = true), socTierColor(tier))

            val lightColor = socTierColor(tier, isDark = false)
            val ratioLightSurface = contrastRatio(lightColor, LightPalette.surface)
            val ratioLightBg = contrastRatio(lightColor, LightPalette.background)
            assertTrue(
                "socTierColor($tier, isDark=false) vs white must be >= 4.5:1 (was $ratioLightSurface)",
                ratioLightSurface >= 4.5,
            )
            assertTrue(
                "socTierColor($tier, isDark=false) vs light bg must be >= 4.5:1 (was $ratioLightBg)",
                ratioLightBg >= 4.5,
            )

            val darkColor = socTierColor(tier, isDark = true)
            val ratioDarkSurface = contrastRatio(darkColor, AmoledDarkPalette.surface)
            assertTrue(
                "socTierColor($tier, isDark=true) vs dark surface must be >= 4.5:1 (was $ratioDarkSurface)",
                ratioDarkSurface >= 4.5,
            )
        }
    }

    @Test
    fun adaptiveLauncherIconsIncludeMonochromeAndShortcutIconsHaveHighContrastOpaqueBackground() {
        val launcher = resolveAppFile("src/main/res/mipmap-anydpi-v26/ic_launcher.xml").readText()
        val launcherRound = resolveAppFile("src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml").readText()
        assertTrue(
            "ic_launcher.xml must declare <monochrome> for Android 13-16 Material You themed icons",
            launcher.contains("<monochrome android:drawable=\"@drawable/ic_launcher_monochrome\""),
        )
        assertTrue(
            "ic_launcher_round.xml must declare <monochrome> for Android 13-16 Material You themed icons",
            launcherRound.contains("<monochrome android:drawable=\"@drawable/ic_launcher_monochrome\""),
        )

        val monochromeDrawable = resolveAppFile("src/main/res/drawable/ic_launcher_monochrome.xml").readText()
        assertTrue(monochromeDrawable.contains("<vector"))
        assertTrue(monochromeDrawable.contains("#FFFFFFFF"))

        val shortcutDrawable = resolveAppFile("src/main/res/drawable/ic_shortcut_harmony.xml").readText()
        val fillMatch = Regex("""android:fillColor="(#[0-9A-Fa-f]{6,8})"""").findAll(shortcutDrawable)
            .map { it.groupValues[1] }
            .firstOrNull { !it.equals("#00000000", ignoreCase = true) }
        val strokeMatch = Regex("""android:strokeColor="(#[0-9A-Fa-f]{6,8})"""").find(shortcutDrawable)?.groupValues?.get(1)
        assertTrue("ic_shortcut_harmony.xml must have a non-transparent background fillColor", fillMatch != null)
        assertTrue("ic_shortcut_harmony.xml must have a visible foreground strokeColor", strokeMatch != null)

        val bgColor = parseHexColor(fillMatch!!)
        val fgColor = parseHexColor(strokeMatch!!)
        assertTrue("Shortcut background must be opaque (alpha >= 0.95f)", bgColor.alpha >= 0.95f)
        val glyphContrast = contrastRatio(fgColor, bgColor)
        assertTrue("Shortcut glyph vs circular badge must be >= 4.5:1 (was $glyphContrast)", glyphContrast >= 4.5)
        val badgeOnLightLauncher = contrastRatio(bgColor, Color.White)
        assertTrue("Shortcut circular badge must stand out on Light launchers (>= 4.5:1, was $badgeOnLightLauncher)", badgeOnLightLauncher >= 4.5)

        val playShortcuts = resolveAppFile("src/play/res/xml/shortcuts.xml").readText()
        val sideloadShortcuts = resolveAppFile("src/sideload/res/xml/shortcuts.xml").readText()
        assertTrue(playShortcuts.contains("@drawable/ic_shortcut_harmony"))
        assertFalse(playShortcuts.contains("@drawable/ic_tile_harmony"))
        assertTrue(sideloadShortcuts.contains("@drawable/ic_shortcut_harmony"))
        assertFalse(sideloadShortcuts.contains("@drawable/ic_tile_harmony"))
    }

    @Test
    fun friendlyArtifactTitlesAreUniqueAndV6bTrunkReportsAccurate1133Gib() {
        val titles = ModelCatalog.defaultArtifacts.map { friendlyArtifactTitle(it) }
        assertEquals(
            "Every catalog artifact must render a distinct friendly title in ModelsScreen: $titles",
            titles.size,
            titles.toSet().size,
        )

        val dflash2Titles = ModelCatalog.defaultArtifacts
            .filter { it.role == ModelRole.DFLASH2 }
            .map { friendlyArtifactTitle(it) }
        assertTrue("Expected at least 3 DFLASH2 Speed Booster artifacts", dflash2Titles.size >= 3)
        assertEquals(
            "All Speed Booster cards must have unique role titles: $dflash2Titles",
            dflash2Titles.size,
            dflash2Titles.toSet().size,
        )

        val v6bTrunk = ModelCatalog.defaultArtifacts.first { it.filename == ModelCatalog.V6B_TRUNK_FILENAME }
        val trunkTitle = friendlyArtifactTitle(v6bTrunk)
        assertTrue("V6-B trunk title must accurately state 11.33 GiB (was '$trunkTitle')", trunkTitle.contains("11.33 GiB"))
        assertFalse("V6-B trunk title must not show stale 10.22 GiB", trunkTitle.contains("10.22 GiB"))
    }

    @Test
    fun inlineMarkdownIsolatesCodeAndMathEquationsLtrForArabicRtl() {
        val lri = '\u2066'
        val pdi = '\u2069'

        val inlineCode = buildInlineMarkdown("`17 × 23 = 391`", Color.Gray, Color.Cyan).text
        assertEquals("${lri}17 × 23 = 391$pdi", inlineCode)

        val arabicWithBareMath = buildInlineMarkdown("النتيجة هي 17 × 23 = 391 فقط.", Color.Gray, Color.Cyan).text
        assertTrue("Bare equation inside Arabic text must be wrapped with LRI/PDI", arabicWithBareMath.contains("${lri}17 × 23 = 391$pdi"))
        assertTrue(arabicWithBareMath.startsWith("النتيجة هي "))

        val latexMath = buildInlineMarkdown("""المعادلة \(a + b = c\) صحيحة""", Color.Gray, Color.Cyan).text
        assertTrue(latexMath.contains("""$lri\(a + b = c\)$pdi"""))

        // Currency must NOT be treated as inline math
        val currency = buildInlineMarkdown("Costs \$50 and \$100 today", Color.Gray, Color.Cyan).text
        assertFalse("Currency spans must not be altered with LRI/PDI", currency.contains(lri))
    }

    @Test
    fun apiHubPreviewDemoNeverReportsFakeRunningServerAndConsentCopyMatchesButton() {
        val demoTelemetry = EngineTelemetry(
            running = true,
            backend = "preview-demo",
            modelLoaded = true,
            modelProfile = "harmony-preview-demo",
        )
        assertTrue(isApiHubPreviewDemo(EndpointMode.DEMO_REPLAY, demoTelemetry))
        assertEquals(
            ApiHubEngineStatus.STOPPED,
            resolveEffectiveApiHubStatus(EndpointMode.DEMO_REPLAY, demoTelemetry, imageHandoffActive = false),
        )
        assertEquals(
            ApiHubEngineStatus.STOPPED,
            resolveEffectiveApiHubStatus(EndpointMode.LOCAL_NPU, demoTelemetry, imageHandoffActive = false),
        )

        val liveTelemetry = EngineTelemetry(
            running = true,
            backend = "hexagon-v81",
            modelLoaded = true,
            modelProfile = "qwen4-35b-a3b",
        )
        assertFalse(isApiHubPreviewDemo(EndpointMode.LOCAL_NPU, liveTelemetry))
        assertEquals(
            ApiHubEngineStatus.RUNNING,
            resolveEffectiveApiHubStatus(EndpointMode.LOCAL_NPU, liveTelemetry, imageHandoffActive = false),
        )

        val reconciled = reconcileFullDuplexConsentBody(
            body = FeatureConsentType.FULL_DUPLEX_MIC.disclosure,
            cancelLabel = FeatureConsentType.FULL_DUPLEX_MIC.negativeLabel,
        )
        assertFalse("Consent dialog #2 must not refer to 'Not now'", reconciled.contains("If you choose Not now"))
        assertTrue(
            "Consent dialog #2 must match button label 'Use Tap-to-Talk Instead'",
            reconciled.contains("If you choose Use Tap-to-Talk Instead"),
        )
    }

    @Test
    fun onboardingSizeLabelLightboxPanClampingAndUiSourceGuardsAreWired() {
        // Reconciled dual GiB + decimal GB label for Day-1 bundle (~42.3 GB = ~39.4 GiB)
        val dualLabel = formatOnboardingDualSizeLabel(42_305_426_000L)
        assertEquals("~39.4 GiB (42.3 GB)", dualLabel)

        // PhotoLightboxDialog pan clamping keeps zoomed photo inside viewport bounds
        val clamped = clampLightboxPanOffset(
            offsetX = 9999f,
            offsetY = -9999f,
            scale = 2f,
            containerWidthPx = 1000,
            containerHeightPx = 2000,
        )
        assertEquals(500f, clamped.x, 0.01f)
        assertEquals(-1000f, clamped.y, 0.01f)
        val unzoomed = clampLightboxPanOffset(100f, 100f, 1f, 1000, 2000)
        assertEquals(0f, unzoomed.x, 0.01f)
        assertEquals(0f, unzoomed.y, 0.01f)

        // Verify critical UI/a11y/navigation fixes in source files
        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains(".consumeWindowInsets(innerPadding)"))
        assertTrue(
            "Drawer BackHandler must be registered AFTER destination BackHandler (LIFO priority)",
            appSrc.indexOf("BackHandler(enabled = dest != AppDestination.CHAT") <
                appSrc.indexOf("BackHandler(enabled = !adaptive.usePermanentDrawer && drawerState.isOpen)"),
        )
        assertTrue(appSrc.contains("(context as? Activity)?.finish()"))
        assertTrue(appSrc.contains("if (enoughSpace) Icons.Default.CheckCircle else Icons.Default.Warning"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("scrollOffset = Int.MAX_VALUE"))
        assertTrue(chatSrc.contains("BackHandler(enabled = adaptive.useSplitPreview && state.activeArtifact != null)"))
        assertTrue(chatSrc.contains("LocalLayoutDirection provides LayoutDirection.Ltr"))

        val liveSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        assertTrue(liveSrc.contains(".navigationBarsPadding()"))
        assertTrue(liveSrc.contains("role = Role.Button"))
        assertTrue(liveSrc.contains("reconcileFullDuplexConsentBody("))

        val apiHubSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiHubScreen.kt").readText()
        assertTrue(apiHubSrc.contains("Preview Demo (Server Stopped)"))
        assertTrue(apiHubSrc.contains("Color(0xFF047857)"))

        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(
            "Consumer General section must appear BEFORE MCP Servers & API Hub in Settings",
            settingsSrc.indexOf("strings.generalSectionTitle") < settingsSrc.indexOf("McpServersSettingsSection("),
        )
        assertTrue(settingsSrc.contains("enabled = urlErr == null && customUrlInput.isNotBlank()"))

        val mcpSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/McpServersSection.kt").readText()
        assertTrue(mcpSrc.contains("showRemoveConfirmDialog"))
        assertTrue(mcpSrc.contains("Remove MCP Server?"))

        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertTrue(modelsSrc.contains("PendingModelDeletion"))
        assertTrue(modelsSrc.contains("Delete Downloaded Model?"))
        assertTrue(modelsSrc.contains("contentDescription = \"Download from URL\""))
        assertFalse("ModelsScreen must not retain stale '~21 GB' cellular warning", modelsSrc.contains("\"~21 GB\""))

        val overlaySrc = resolveAppFile("src/sideload/java/com/harmony/app/cua/SideloadPearlCursorOverlay.kt").readText()
        assertTrue(overlaySrc.contains("Gravity.TOP or Gravity.LEFT"))
        assertFalse(overlaySrc.contains("Gravity.TOP or Gravity.START"))
    }
}
