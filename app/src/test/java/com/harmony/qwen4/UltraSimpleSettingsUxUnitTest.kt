// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.ui.AppDestination
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.ui.backToDeveloperOptionsDesc
import com.harmony.qwen4.ui.backToSettingsDesc
import com.harmony.qwen4.ui.devApiMcpWorkspaceTitle
import com.harmony.qwen4.ui.devByomStorageTitle
import com.harmony.qwen4.ui.devDebugOverlaysHint
import com.harmony.qwen4.ui.devVoiceAudioTitle
import com.harmony.qwen4.ui.developerOptionsSubtitle
import com.harmony.qwen4.ui.developerOptionsTitle
import com.harmony.qwen4.ui.resolveBackDestination
import com.harmony.qwen4.ui.settingsAboutStorageTitle
import com.harmony.qwen4.ui.settingsAiModelsTitle
import com.harmony.qwen4.ui.settingsClearChatsBtn
import com.harmony.qwen4.ui.settingsPrivateOnDeviceLine
import com.harmony.qwen4.ui.settingsSimpleSubtitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies the Ultra-Simple Consumer UX & Developer-Options Consolidation contract:
 * 1. Normal Settings exposes ONLY the 5 bare-minimum essentials (AI Models, Language, Appearance,
 *    About & Storage, Developer Options).
 * 2. 100% of power-user & technical controls (Local API, API Hub, MCP Servers, BYOM, Context,
 *    MoE Top-K, DFlash2/SpecDecode, Session Cache, Reflex, Voice Tuning, Memory, Web Providers,
 *    Image Studio knobs, Diagnostics) live inside DeveloperOptionsScreen with zero lost functionality.
 * 3. Normal ModelsScreen exposes ONLY the 3 one-click packs + storage/Wi-Fi (zero BYOM clutter).
 * 4. Navigation Drawer, Chat Answer Style Sheet, Chat Bubbles, and Live Voice hide debug/dev chrome
 *    by default while keeping predictive-back navigation and EN/AR bilingual localization 100% intact.
 */
class UltraSimpleSettingsUxUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    @Test
    fun normalSettingsSurfaceSpecContainsExactlyFiveMinimalEssentials() {
        assertEquals(5, SettingsSurfaceSpec.NORMAL_USER_SECTION_COUNT)
        assertEquals(
            listOf(
                NormalSettingsSection.AI_MODELS,
                NormalSettingsSection.LANGUAGE,
                NormalSettingsSection.APPEARANCE,
                NormalSettingsSection.ABOUT_AND_STORAGE,
                NormalSettingsSection.DEVELOPER_OPTIONS,
            ),
            SettingsSurfaceSpec.NORMAL_USER_SECTIONS,
        )
    }

    @Test
    fun normalSettingsComposableContainsOnlyMinimalEssentialsAndMovesAllTechnicalControlsToDeveloperOptions() {
        val fullSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val normalStart = fullSrc.indexOf("fun ApiIntegrationsScreen(")
        val devStart = fullSrc.indexOf("fun DeveloperOptionsScreen(")
        assertTrue("Expected ApiIntegrationsScreen composable", normalStart >= 0)
        assertTrue("Expected DeveloperOptionsScreen composable after ApiIntegrationsScreen", devStart > normalStart)

        val normalBody = fullSrc.substring(normalStart, devStart)
        val devBody = fullSrc.substring(devStart)

        // Normal user Settings contains ONLY the 5 essential items
        val requiredNormalTokens = listOf(
            "settings_ai_models",
            "settings_language_appearance",
            "settings_about_storage",
            "settings_developer_options",
            "strings.settingsAiModelsTitle",
            "strings.languageTitle",
            "strings.appearanceTitle",
            "strings.settingsAboutStorageTitle",
            "strings.settingsClearChatsBtn",
            "strings.openPrivacyPolicyBtn",
            "strings.developerOptionsTitle",
            "onOpenModels",
            "vm.clearAllLocalChatsAndMedia()",
        )
        for (token in requiredNormalTokens) {
            assertTrue("Normal Settings must include '$token'", normalBody.contains(token))
        }

        // Normal user Settings must NOT expose ANY technical/power-user controls
        val forbiddenInNormalSettings = listOf(
            "McpServersSettingsSection(",
            "api_hub_settings_card_cta",
            "DeveloperByomStorageCard(",
            "ContextPreset.entries",
            "setMoeTopK(",
            "setDraftAdaptiveEnabled(",
            "setDraftTreeEnabled(",
            "setPrefillGpuShare(",
            "setStateCacheEnabled(",
            "setTypingPrewarmEnabled(",
            "setTwoPassPrefillEnabled(",
            "setRsiPreset(",
            "setSwiftOverlayEnabled(",
            "setKeepEngineLoaded(",
            "setCustomInstructions(",
            "strings.memorySectionTitle",
            "strings.webResearchSectionTitle",
            "WaraqaOcrPackChoice.entries",
            "setNeuralVoiceTtsEnabled(",
            "setMediaFriendlyMicMode(",
            "setAudioNoteVerbatimMode(",
            "setMingPromptEnhanceEnabled(",
            "setImageTransparentRgbaEnabled(",
            "setArabicTypographyHarmonizerEnabled(",
            "buildPiiFreeDiagnostics(",
            "runFastRpcSelfTest(",
            "SideloadCuaController.isSupported",
            "saf_workspace_title",
            "setLanEnabled(",
            "regenerateApiKey(",
        )
        for (token in forbiddenInNormalSettings) {
            assertFalse(
                "Technical/power-user control '$token' must NOT appear in normal Settings body",
                normalBody.contains(token),
            )
        }

        // ZERO lost functionality: 100% of those power-user controls live inside DeveloperOptionsScreen!
        for (token in forbiddenInNormalSettings) {
            assertTrue(
                "DeveloperOptionsScreen must preserve '$token' (zero lost functionality)",
                devBody.contains(token),
            )
        }
    }

    @Test
    fun normalModelsScreenHasZeroByomClutterAndByomLivesInDeveloperCard() {
        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        val modelsStart = modelsSrc.indexOf("fun ModelsScreen(")
        val devCardStart = modelsSrc.indexOf("internal fun DeveloperByomStorageCard(")
        assertTrue("Expected ModelsScreen composable", modelsStart >= 0)
        assertTrue("Expected DeveloperByomStorageCard composable", devCardStart > modelsStart)

        val normalModelsBody = modelsSrc.substring(modelsStart, devCardStart)
        val devCardBody = modelsSrc.substring(devCardStart)

        // Normal ModelsScreen keeps strictly the 3 packs + storage + Wi-Fi
        assertTrue(normalModelsBody.contains("HarmonyPackCatalog.USER_VISIBLE_PACKS"))
        assertTrue(normalModelsBody.contains("HarmonyThreePackCard("))
        assertFalse("Normal ModelsScreen must not render Advanced BYOM expander", normalModelsBody.contains("advancedByomTitle"))
        assertFalse("Normal ModelsScreen must not render CustomModelsSectionCard", normalModelsBody.contains("CustomModelsSectionCard("))
        assertFalse("Normal ModelsScreen must not render BYOM .q4img picker", normalModelsBody.contains("byomImagePackPicker"))
        assertFalse("Normal ModelsScreen must not render Sideload external folder input", normalModelsBody.contains("ALLOW_SIDELOAD_EXTERNAL_STORAGE"))

        // DeveloperByomStorageCard preserves 100% of BYOM/import/temp/cache/sideload controls
        assertTrue(devCardBody.contains("advancedByomTitle"))
        assertTrue(devCardBody.contains("CustomModelsSectionCard("))
        assertTrue(devCardBody.contains("byomImagePackPicker"))
        assertTrue(devCardBody.contains("safPicker"))
        assertTrue(devCardBody.contains("ALLOW_SIDELOAD_EXTERNAL_STORAGE"))
        assertTrue(devCardBody.contains("LoadCustomModelDialog("))
    }

    @Test
    fun chatDrawerAnswerStyleSheetBubblesAndLiveVoiceHideDevChromeByDefault() {
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()

        // Drawer hides API Hub behind Developer HUD (normal users see only AI Models + Settings)
        val apiHubGuardedCount = Regex("""if\s*\(\s*state\.showPerformanceStats\s*\)\s*\{\s*DrawerFooterNavRow\([^)]*api_hub_title""", RegexOption.DOT_MATCHES_ALL)
            .findAll(chatSrc)
            .count()
        assertEquals("Both scrollable and fixed drawer footers must guard API Hub on showPerformanceStats", 2, apiHubGuardedCount)

        // Answer Style Sheet hides Swift Mode toggle unless Developer Controls enabled and links cleanly to Settings
        assertTrue(chatSrc.contains("if (overlayReady && showDeveloperControls)"))
        assertFalse("Answer Style Sheet must not expose 'Engine & Dev Settings' jargon to normal users", chatSrc.contains("strings.engineDevSettingsLink"))

        // Chat bubbles hide OCR timing badge unless Developer HUD enabled, and collapse raw JSON tool calls by default
        assertTrue(chatSrc.contains("if (showPerformanceStats && msg.visionGroundingBadge.isNotBlank())"))
        assertTrue(chatSrc.contains("var showTools by remember(msg.id) { mutableStateOf(false) }"))

        // Live Voice keeps 1-tap voice switcher while moving ODE/speed/HW-AEC technical chrome behind Developer HUD
        val liveSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        assertTrue(liveSrc.contains("vm.cycleNeuralVoicePreset()"))
        assertTrue(liveSrc.contains("if (state.showPerformanceStats && showLegacyOdePill)"))
        assertTrue(liveSrc.contains("val aecLabel = if (!state.showPerformanceStats)"))
    }

    @Test
    fun backNavigationResolvesParentDestinationsAccurately() {
        assertEquals(AppDestination.CHAT, resolveBackDestination(AppDestination.CHAT))
        assertEquals(AppDestination.CHAT, resolveBackDestination(AppDestination.SETTINGS))
        assertEquals(AppDestination.SETTINGS, resolveBackDestination(AppDestination.DEVELOPER_OPTIONS))
        assertEquals(
            AppDestination.SETTINGS,
            resolveBackDestination(AppDestination.MODELS, modelsReturnDest = AppDestination.SETTINGS),
        )
        assertEquals(
            AppDestination.CHAT,
            resolveBackDestination(AppDestination.MODELS, modelsReturnDest = AppDestination.CHAT),
        )
        assertEquals(
            AppDestination.DEVELOPER_OPTIONS,
            resolveBackDestination(AppDestination.API_HUB, apiHubReturnDest = AppDestination.DEVELOPER_OPTIONS),
        )
        assertEquals(
            AppDestination.CHAT,
            resolveBackDestination(AppDestination.API_HUB, apiHubReturnDest = AppDestination.CHAT),
        )

        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("AppDestination.DEVELOPER_OPTIONS -> DeveloperOptionsScreen("))
        assertTrue(appSrc.contains("onOpenCustomModels = { dest = AppDestination.DEVELOPER_OPTIONS }"))
        assertTrue(appSrc.contains("strings.backToSettingsDesc"))
        assertTrue(appSrc.contains("strings.backToDeveloperOptionsDesc"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("onOpenCustomModels = onOpenCustomModels"))
        assertFalse(
            "ChatScreen WelcomeOnboardingCard must not route custom models to BYOM-free ModelsScreen",
            chatSrc.contains("onOpenCustomModels = onOpenModels,"),
        )

        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertTrue(modelsSrc.contains("backContentDescription: String? = null"))
        assertTrue(modelsSrc.contains("backContentDescription ?: strings.backToChatDesc"))
        assertFalse(modelsSrc.contains("Restart :engine in Settings if switching models while running."))
        assertTrue(modelsSrc.contains("Restart :engine in Developer Options if switching models while running."))

        val apiHubSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiHubScreen.kt").readText()
        assertTrue(apiHubSrc.contains("backContentDescription: String? = null"))
        assertTrue(apiHubSrc.contains("backContentDescription ?: stringResource(R.string.api_hub_back_cd)"))
    }

    @Test
    fun bilingualEnglishAndArabicSettingsAndDeveloperOptionsCopyIsCompleteAndDistinct() {
        val pairs = listOf(
            EnglishStrings.settingsAiModelsTitle to ArabicStrings.settingsAiModelsTitle,
            EnglishStrings.settingsSimpleSubtitle to ArabicStrings.settingsSimpleSubtitle,
            EnglishStrings.settingsAboutStorageTitle to ArabicStrings.settingsAboutStorageTitle,
            EnglishStrings.settingsPrivateOnDeviceLine to ArabicStrings.settingsPrivateOnDeviceLine,
            EnglishStrings.settingsClearChatsBtn to ArabicStrings.settingsClearChatsBtn,
            EnglishStrings.developerOptionsTitle to ArabicStrings.developerOptionsTitle,
            EnglishStrings.developerOptionsSubtitle to ArabicStrings.developerOptionsSubtitle,
            EnglishStrings.backToSettingsDesc to ArabicStrings.backToSettingsDesc,
            EnglishStrings.backToDeveloperOptionsDesc to ArabicStrings.backToDeveloperOptionsDesc,
            EnglishStrings.devVoiceAudioTitle to ArabicStrings.devVoiceAudioTitle,
            EnglishStrings.devApiMcpWorkspaceTitle to ArabicStrings.devApiMcpWorkspaceTitle,
            EnglishStrings.devByomStorageTitle to ArabicStrings.devByomStorageTitle,
            EnglishStrings.devDebugOverlaysHint to ArabicStrings.devDebugOverlaysHint,
        )
        for ((en, ar) in pairs) {
            assertTrue("English copy must not be blank", en.isNotBlank())
            assertTrue("Arabic copy must not be blank", ar.isNotBlank())
            assertNotEquals("Arabic translation must differ from English: $en", en, ar)
            assertTrue("Expected Arabic script in '$ar'", OfflineTtsController.containsArabicScript(ar))
        }
    }
}
