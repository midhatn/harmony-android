// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FullDuplexSnapshot
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.OfflinePackCheckResult
import com.harmony.qwen4.data.OfflinePackState
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.StorageSummary
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.ChatScreen
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.FirstTimeModelSetupContent
import com.harmony.qwen4.ui.HarmonyTheme
import com.harmony.qwen4.ui.HarmonyUiState
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.ImageGeneratingShimmerCard
import com.harmony.qwen4.ui.ImageGenerationUiState
import com.harmony.qwen4.ui.ImagePackInstallPromptCard
import com.harmony.qwen4.ui.LiveVoiceDialog
import com.harmony.qwen4.ui.LocalAppStrings
import com.harmony.qwen4.ui.LocalHarmonyAdaptiveSpec
import com.harmony.qwen4.ui.LocalIsArabic
import com.harmony.qwen4.ui.ModelsScreen
import com.harmony.qwen4.ui.OfflineSpeechDialogStep
import com.harmony.qwen4.ui.OfflineSpeechGateDialogs
import com.harmony.qwen4.ui.SystemSpeechNoticeBanner
import com.harmony.qwen4.ui.addAttachmentDesc
import com.harmony.qwen4.ui.branchHereDesc
import com.harmony.qwen4.ui.computeAdaptiveSpec
import com.harmony.qwen4.ui.editAndResendDesc
import com.harmony.qwen4.ui.endLiveVoiceDesc
import com.harmony.qwen4.ui.flagOutputDesc
import com.harmony.qwen4.ui.hideCaptionsDesc
import com.harmony.qwen4.ui.readAloudDesc
import com.harmony.qwen4.ui.rememberOfflineSpeechGate
import com.harmony.qwen4.ui.retryDesc
import com.harmony.qwen4.ui.showCaptionsDesc
import com.harmony.qwen4.ui.snapPhotoAndAskDesc
import com.harmony.qwen4.ui.startLiveVoiceDesc
import com.harmony.qwen4.ui.stopGeneratingDesc
import com.harmony.qwen4.ui.takePhotoDesc
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * Deterministic, offline-safe Jetpack Compose UI instrumentation tests for Harmony:
 *  1. Onboarding / Model Setup (`23.36 GiB` core pack list, lazy Image Studio separation, storage & RAM gates)
 *  2. Main Chat screen (message rendering, composer input, send/stop semantics & TalkBack `contentDescription`s)
 *  3. Arabic RTL layout (`LocalLayoutDirection.Rtl`, mirrored top-bar geometry, localized Compose & XML strings)
 *  4. Voice / Mic permission entry UI, first-time disclosures, offline-pack vs Incognito hard-lock & Live Voice controls
 *  5. Image Studio lazy pack download prompt, shimmer progress card & ModelsScreen on-demand controls
 */
@RunWith(AndroidJUnit4::class)
class HarmonyUiInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var viewModelStore: ViewModelStore
    private lateinit var viewModel: HarmonyViewModel

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        viewModelStore = ViewModelStore()
        val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app)
        viewModel = ViewModelProvider(viewModelStore, factory)[HarmonyViewModel::class.java]
    }

    @After
    fun tearDown() {
        if (::viewModelStore.isInitialized) {
            viewModelStore.clear()
        }
    }

    @Composable
    private fun HarmonyTestHost(
        isArabic: Boolean = false,
        darkTheme: Boolean = true,
        content: @Composable () -> Unit,
    ) {
        val strings = if (isArabic) ArabicStrings else EnglishStrings
        val layoutDirection = if (isArabic) LayoutDirection.Rtl else LayoutDirection.Ltr
        val phoneSpec = remember { computeAdaptiveSpec(widthDp = 412, heightDp = 915) }
        HarmonyTheme(darkTheme = darkTheme, isArabic = isArabic) {
            CompositionLocalProvider(
                LocalAppStrings provides strings,
                LocalIsArabic provides isArabic,
                LocalLayoutDirection provides layoutDirection,
                LocalHarmonyAdaptiveSpec provides phoneSpec,
            ) {
                content()
            }
        }
    }

    private fun tier1ReadyState(
        freeGiB: Long = 80L,
        totalGiB: Long = 256L,
    ): HarmonyUiState {
        val gib = 1024L * 1024L * 1024L
        val compat = HardwareCompatibility.classify(
            totalRamBytes = 16L * gib,
            socTier = DspSkelExtractor.SupportTier.VERIFIED_SM8850,
            detectedSoc = "SM8850",
        )
        return HarmonyUiState(
            hardwareProbeReady = true,
            hardwareCompatibility = compat,
            storageSummary = StorageSummary(
                modelsDirPath = "",
                usedBytes = 0L,
                freeBytes = freeGiB * gib,
                totalBytes = totalGiB * gib,
            ),
            wifiOnlyDownloads = true,
        )
    }

    // -------------------------------------------------------------------------
    // 1. Onboarding / Model Setup Screen
    // -------------------------------------------------------------------------

    @Test
    fun onboarding_verifies2336GiBCorePackListLazyImageStudioAndStorageOk() {
        val coreBundle = ModelCatalog.defaultBundleArtifacts(EngramChoice.Q4_FAST)
        assertEquals("Expected exactly 10 Day-1 core artifacts", 10, coreBundle.size)
        assertFalse(
            "Day-1 core pack list must exclude lazy Image Studio artifacts",
            coreBundle.any { it.role == ModelRole.IMAGE_PACK },
        )
        val coreBytes = coreBundle.sumOf { it.sizeBytes }
        val coreGiBFormatted = String.format(
            Locale.US,
            "%.2f",
            coreBytes.toDouble() / (1024.0 * 1024.0 * 1024.0),
        )
        assertEquals("Day-1 core bundle must total 23.36 GiB", "23.36", coreGiBFormatted)

        val fullWithLazyImage = ModelCatalog.defaultBundleArtifacts(
            engramChoice = EngramChoice.Q4_FAST,
            includeImagePack = true,
        )
        assertEquals(4, fullWithLazyImage.count { it.role == ModelRole.IMAGE_PACK })

        val state = tier1ReadyState(freeGiB = 80L, totalGiB = 256L)
        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                ) {
                    FirstTimeModelSetupContent(
                        state = state,
                        vm = viewModel,
                        onRequestNotifications = {},
                        onPreviewDemo = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText(EnglishStrings.onboardingTitle).assertIsDisplayed()
        composeRule.onNodeWithText("23.4 GiB / 25.1 GB Day-1 Core", substring = true).assertIsDisplayed()

        // Primary CTA must reflect the ~23.4 GiB Day-1 core size and be enabled when 80 GiB is free
        composeRule
            .onNode(
                hasText("Set Up All-In-One Harmony", substring = true) and
                    hasText("23.4 GiB (25.1 GB)", substring = true) and
                    hasClickAction(),
            )
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()

        composeRule.onNodeWithText(EnglishStrings.tryPreviewFirstCta)
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()

        // Storage preflight status line
        composeRule.onNodeWithText("80.0 GiB available · 23.4 GiB (25.1 GB) needed")
            .performScrollTo()
            .assertIsDisplayed()

        // Wi-Fi-only guard defaults to ON
        composeRule.onNodeWithText(EnglishStrings.wifiOnlyLabel)
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsOn()

        // Built-in Day-1 core chips + explicit On-Demand lazy Image Studio separation chip
        composeRule.onNodeWithText(EnglishStrings.includedAutomaticallyLabel)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.includedCoreAiChip)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.includedVoiceChip)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.includedVisionChip)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.includedFastBoostChip)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Harmony Image Studio (On-Demand · ~16.1 GiB)")
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun onboarding_tightStorageShowsWarningAndDisablesDownloadCta() {
        val state = tier1ReadyState(freeGiB = 10L, totalGiB = 128L)
        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                ) {
                    FirstTimeModelSetupContent(
                        state = state,
                        vm = viewModel,
                        onRequestNotifications = {},
                        onPreviewDemo = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText("Storage is tight: 10.0 GiB available · 23.4 GiB (25.1 GB) needed")
            .performScrollTo()
            .assertIsDisplayed()

        composeRule
            .onNode(hasText("Set Up All-In-One Harmony", substring = true) and hasClickAction())
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotEnabled()

        composeRule.onNodeWithText(EnglishStrings.tryPreviewFirstCta)
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
    }

    @Test
    fun onboarding_insufficientRamBlocks35bDownloadAndRoutesToDemoOrCustomModel() {
        val gib = 1024L * 1024L * 1024L
        val lowRamState = tier1ReadyState().copy(
            hardwareCompatibility = HardwareCompatibility.classify(
                totalRamBytes = 8L * gib,
                socTier = DspSkelExtractor.SupportTier.VERIFIED_SM8850,
                detectedSoc = "SM8850",
            ),
        )
        var previewClicked = false
        var customModelsClicked = false

        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                ) {
                    FirstTimeModelSetupContent(
                        state = lowRamState,
                        vm = viewModel,
                        onRequestNotifications = {},
                        onPreviewDemo = { previewClicked = true },
                        onOpenCustomModels = { customModelsClicked = true },
                    )
                }
            }
        }

        composeRule.onNodeWithText(EnglishStrings.hwRamRequiredTitle).assertIsDisplayed()
        composeRule.onNode(hasText("Set Up All-In-One Harmony", substring = true)).assertDoesNotExist()
        composeRule.onNodeWithText(EnglishStrings.hwTryInteractiveDemoCta)
            .assertIsDisplayed()
            .performClick()
        assertTrue("Expected interactive demo CTA callback", previewClicked)

        composeRule.onNodeWithText(EnglishStrings.hwLoadSmallerCustomModelLink)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertTrue("Expected smaller custom model callback", customModelsClicked)
    }

    // -------------------------------------------------------------------------
    // 2. Main Chat Screen (Messages, Composer Input, Send Semantics & A11y)
    // -------------------------------------------------------------------------

    @Test
    fun chatScreen_rendersMessagesComposerInputSendSemanticsAndA11yDescriptions() {
        val userPrompt = "What is 17 times 23?"
        val assistantReply = "17 times 23 equals 391."
        val chatState = HarmonyUiState(
            endpointMode = EndpointMode.DEMO_REPLAY,
            isGenerating = false,
            messages = listOf(
                ChatMessage(id = "u1", seq = 1, role = "user", content = userPrompt),
                ChatMessage(
                    id = "a1",
                    seq = 2,
                    role = "assistant",
                    content = assistantReply,
                    hasAnswerStarted = true,
                ),
            ),
        )

        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                ChatScreen(
                    state = chatState,
                    vm = viewModel,
                    onRequestNotifications = {},
                    onToast = {},
                )
            }
        }

        // Top bar accessibility descriptions
        composeRule.onNodeWithContentDescription(EnglishStrings.menuDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.answerStyleTitle).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.tempChatToggleDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.newChatDesc).assertIsDisplayed()

        // Rendered user & assistant conversation messages
        composeRule.onNodeWithText(userPrompt).assertIsDisplayed()
        composeRule.onNodeWithText(assistantReply).assertIsDisplayed()

        // Message action accessibility descriptions (2 Copy buttons: user + assistant)
        composeRule.onAllNodesWithContentDescription(EnglishStrings.copyLabel).assertCountEquals(2)
        composeRule.onNodeWithContentDescription(EnglishStrings.editAndResendDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.readAloudDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.retryDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.branchHereDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.artifactShareLabel).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.flagOutputDesc).assertIsDisplayed()

        // Composer empty state: placeholder + Add + Take Photo + Live Voice (no Send button yet)
        composeRule.onNodeWithText(EnglishStrings.composerPlaceholder).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.addAttachmentDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.takePhotoDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.startLiveVoiceDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.sendLabel).assertDoesNotExist()

        // Typing into the composer flips Live Voice -> Send button with clickable semantics
        composeRule.onNode(hasSetTextAction()).performTextInput("Explain Hexagon v81 VTCM")
        composeRule.onNodeWithContentDescription(EnglishStrings.sendLabel)
            .assertIsDisplayed()
            .assertIsEnabled()
        composeRule.onNodeWithContentDescription(EnglishStrings.startLiveVoiceDesc).assertDoesNotExist()

        // Opening the "+" attachment sheet exposes zero-permission media & studio entries
        composeRule.onNodeWithContentDescription(EnglishStrings.addAttachmentDesc).performClick()
        composeRule.onNodeWithText(EnglishStrings.addToMessageTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.attachCameraTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.attachLibraryTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.attachFileTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.studio.entryTitle)
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun chatScreen_generatingShowsStopSemanticsAndEmptyStateShowsStarterTiles() {
        val generatingState = HarmonyUiState(
            endpointMode = EndpointMode.DEMO_REPLAY,
            isGenerating = true,
            messages = listOf(
                ChatMessage(id = "u1", seq = 1, role = "user", content = "Hello"),
                ChatMessage(
                    id = "a1",
                    seq = 2,
                    role = "assistant",
                    content = "Streaming local answer...",
                    hasAnswerStarted = true,
                ),
            ),
        )

        var currentState by mutableStateOf(generatingState)
        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                ChatScreen(
                    state = currentState,
                    vm = viewModel,
                    onRequestNotifications = {},
                    onToast = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription(EnglishStrings.stopGeneratingDesc)
            .assertIsDisplayed()
            .assertIsEnabled()
        composeRule.onNodeWithContentDescription(EnglishStrings.sendLabel).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(EnglishStrings.startLiveVoiceDesc).assertDoesNotExist()

        // Switch to empty Demo chat and verify starter tiles + Answer Style sheet
        composeRule.runOnIdle {
            currentState = HarmonyUiState(
                endpointMode = EndpointMode.DEMO_REPLAY,
                isGenerating = false,
                messages = emptyList(),
            )
        }
        composeRule.onNodeWithText(EnglishStrings.emptyHeroTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.starterSnapTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.starterPhotoTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.starterWriteTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.starterExplainTitle)
            .performScrollTo()
            .assertIsDisplayed()

        composeRule.onNodeWithContentDescription(EnglishStrings.answerStyleTitle).performClick()
        composeRule.onNodeWithText(EnglishStrings.styleInstantTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.styleBalancedTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.styleDeepTitle)
            .performScrollTo()
            .assertIsDisplayed()
    }

    // -------------------------------------------------------------------------
    // 3. Arabic RTL Layout
    // -------------------------------------------------------------------------

    @Test
    fun arabicRtl_chatMirrorsLayoutDirectionAndRendersLocalizedStringsAndXmlResources() {
        var observedDirection: LayoutDirection? = null
        val arabicChatState = HarmonyUiState(
            endpointMode = EndpointMode.DEMO_REPLAY,
            isGenerating = false,
            messages = listOf(
                ChatMessage(id = "ar_u1", seq = 1, role = "user", content = "مرحباً هارموني"),
                ChatMessage(
                    id = "ar_a1",
                    seq = 2,
                    role = "assistant",
                    content = "أهلاً بك! يعمل الذكاء الاصطناعي محلياً على جهازك.",
                    hasAnswerStarted = true,
                ),
            ),
        )

        composeRule.setContent {
            HarmonyTestHost(isArabic = true) {
                observedDirection = LocalLayoutDirection.current
                ChatScreen(
                    state = arabicChatState,
                    vm = viewModel,
                    onRequestNotifications = {},
                    onToast = {},
                )
            }
        }

        assertEquals(LayoutDirection.Rtl, observedDirection)

        // Verify mirrored RTL top-bar geometry: start-aligned Menu icon sits to the RIGHT of end-aligned New Chat icon
        val menuBounds = composeRule.onNodeWithContentDescription(ArabicStrings.menuDesc)
            .assertIsDisplayed()
            .getBoundsInRoot()
        val newChatBounds = composeRule.onNodeWithContentDescription(ArabicStrings.newChatDesc)
            .assertIsDisplayed()
            .getBoundsInRoot()
        assertTrue(
            "In RTL layout, start menu button (${menuBounds.left}) must sit to the right of end new-chat button (${newChatBounds.right})",
            menuBounds.left > newChatBounds.right,
        )

        composeRule.onNodeWithContentDescription(ArabicStrings.answerStyleTitle).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(ArabicStrings.tempChatToggleDesc).assertIsDisplayed()
        composeRule.onNodeWithText("مرحباً هارموني").assertIsDisplayed()
        composeRule.onNodeWithText("أهلاً بك! يعمل الذكاء الاصطناعي محلياً على جهازك.").assertIsDisplayed()
        composeRule.onNodeWithText(ArabicStrings.composerPlaceholder).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(ArabicStrings.addAttachmentDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(ArabicStrings.takePhotoDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(ArabicStrings.startLiveVoiceDesc).assertIsDisplayed()

        // Typing Arabic text switches Live Voice -> Arabic Send button
        composeRule.onNode(hasSetTextAction()).performTextInput("اشرح المعالج العصبي")
        composeRule.onNodeWithContentDescription(ArabicStrings.sendLabel)
            .assertIsDisplayed()
            .assertIsEnabled()

        // Verify Arabic XML resources resolve cleanly under Locale("ar")
        val baseCtx = ApplicationProvider.getApplicationContext<Application>()
        val arCfg = Configuration(baseCtx.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("ar"))
        }
        val arRes = baseCtx.createConfigurationContext(arCfg).resources
        assertEquals("هارموني: ذكاء خاص بدون إنترنت", arRes.getString(R.string.app_name))
        assertEquals("مركز الواجهة البرمجية", arRes.getString(R.string.api_hub_title))
        assertEquals("الاستوديو الإبداعي", arRes.getString(R.string.creative_studio_title))
    }

    @Test
    fun arabicRtl_onboardingRendersArabicCoreSuiteAndOnDemandImageStudioChip() {
        val state = tier1ReadyState(freeGiB = 80L, totalGiB = 256L)
        composeRule.setContent {
            HarmonyTestHost(isArabic = true) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                ) {
                    FirstTimeModelSetupContent(
                        state = state,
                        vm = viewModel,
                        onRequestNotifications = {},
                        onPreviewDemo = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText(ArabicStrings.onboardingTitle, substring = false).assertIsDisplayed()
        composeRule
            .onNode(
                hasText(ArabicStrings.onboardingTitle, substring = true) and
                    hasText("23.4 GiB", substring = true) and
                    hasClickAction(),
            )
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()

        composeRule.onNodeWithText("80.0 GiB", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(ArabicStrings.wifiOnlyLabel)
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsOn()
        composeRule.onNodeWithText(ArabicStrings.includedAutomaticallyLabel)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule
            .onNode(
                hasText(ArabicStrings.imageGen.onboardingImagePackTitle, substring = true) and
                    hasText("عند الطلب", substring = true),
            )
            .performScrollTo()
            .assertIsDisplayed()
    }

    // -------------------------------------------------------------------------
    // 4. Voice / Mic Permission Entry UI & Consent / Status Affordance
    // -------------------------------------------------------------------------

    @Test
    fun voiceEntry_tappingLiveVoiceOpensFirstTimeVoiceConsentDisclosure() {
        val state = HarmonyUiState(
            endpointMode = EndpointMode.DEMO_REPLAY,
            voiceConsentAccepted = false,
            isGenerating = false,
        )

        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                ChatScreen(
                    state = state,
                    vm = viewModel,
                    onRequestNotifications = {},
                    onToast = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription(EnglishStrings.startLiveVoiceDesc)
            .assertIsDisplayed()
            .performClick()

        composeRule.onNodeWithText(EnglishStrings.consentVoiceTitle).assertIsDisplayed()
        composeRule.onNodeWithText("100% on-device offline speech recognition", substring = true)
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.consentVoiceConfirm).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.consentNotNow)
            .assertIsDisplayed()
            .performClick()

        composeRule.onNodeWithText(EnglishStrings.consentVoiceTitle).assertDoesNotExist()
    }

    @Test
    fun voiceConsent_offlineSpeechGateSupportsNormalEscalationAndIncognitoHardLock() {
        val pack = OfflinePackCheckResult(
            state = OfflinePackState.DOWNLOADABLE,
            matchedLanguageTag = "en-US",
            targetLanguageTag = "en-US",
        )
        var isIncognito by mutableStateOf(false)
        var bannerDismissed = false
        var gateController: com.harmony.qwen4.ui.OfflineSpeechGateController? = null

        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                val controller = rememberOfflineSpeechGate(
                    isArabic = false,
                    isIncognito = isIncognito,
                    voiceOnlineFallbackConsented = false,
                    onPersistSystemFallbackConsent = {},
                    onLaunchVoice = { _, _ -> },
                    onToast = {},
                )
                gateController = controller
                Column(modifier = Modifier.fillMaxSize()) {
                    SystemSpeechNoticeBanner(onDismiss = { bannerDismissed = true })
                }
                OfflineSpeechGateDialogs(controller = controller)
            }
        }

        // Verify System Speech notice banner & dismiss affordance
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.systemSpeechBanner).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.closeLabel).performClick()
        assertTrue("Expected SystemSpeechNoticeBanner dismiss callback", bannerDismissed)

        // Step 1 (Normal chat): offers offline pack download + explicit Step 2 escalation
        composeRule.runOnIdle {
            gateController!!.dialogStep = OfflineSpeechDialogStep.PackNeeded(
                packResult = pack,
                isIncognito = false,
            )
        }
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.offlinePackNeededTitle).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.downloadOfflinePackBtn)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.openSpeechSettingsBtn)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.useSystemSpeechOptionBtn)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        // Step 2 (Normal chat): explicit system-server consent disclosure
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.systemConsentTitle).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.systemConsentConfirmBtn).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.stayOfflineOnlyBtn)
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.systemConsentTitle).assertDoesNotExist()

        // Temporary / Incognito chat hard-lock: zero system-server escalation button
        composeRule.runOnIdle {
            isIncognito = true
            gateController!!.dialogStep = OfflineSpeechDialogStep.PackNeeded(
                packResult = pack,
                isIncognito = true,
            )
        }
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.incognitoBlockedTitle).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.downloadOfflinePackBtn).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.voicePrivacy.useSystemSpeechOptionBtn).assertDoesNotExist()
    }

    @Test
    fun liveVoiceDialog_showsFullDuplexMicConsentAndStatusAffordances() {
        val appCtx = ApplicationProvider.getApplicationContext<Application>()
        val hasMicPerm = ContextCompat.checkSelfPermission(
            appCtx,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        // isGenerating = true puts LiveVoiceDialog in deterministic THINKING state (zero breathing loop)
        val liveState = HarmonyUiState(
            isGenerating = true,
            fullDuplexMicConsentAccepted = false,
            liveVoiceCaptionUser = "What is Hexagon VTCM?",
            liveVoiceCaptionAssistant = "On-chip vector tightly coupled memory.",
            fullDuplexSnapshot = FullDuplexSnapshot(permissionDeclinedFallback = true),
        )
        var dismissed = false

        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                LiveVoiceDialog(
                    state = liveState,
                    vm = viewModel,
                    onToast = {},
                    onDismiss = { dismissed = true },
                )
            }
        }

        if (!hasMicPerm) {
            composeRule.onNodeWithText("Enable On-Device Full-Duplex Microphone?").assertIsDisplayed()
            composeRule.onNodeWithText("Allow On-Device Mic").assertIsDisplayed()
            composeRule.onNodeWithText("Use Tap-to-Talk Instead")
                .assertIsDisplayed()
                .performClick()
            composeRule.onNodeWithText("Enable On-Device Full-Duplex Microphone?").assertDoesNotExist()
        }

        composeRule.onNodeWithText(EnglishStrings.liveVoiceTitle).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.offlineBadge).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.liveStatusThinking).assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.audioWorkflow.fullDuplexFallbackNotice).assertIsDisplayed()
        composeRule.onNodeWithText("What is Hexagon VTCM?").assertIsDisplayed()
        composeRule.onNodeWithText("On-chip vector tightly coupled memory.").assertIsDisplayed()

        // Toggle live captions accessibility affordance
        composeRule.onNodeWithContentDescription(EnglishStrings.hideCaptionsDesc)
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithContentDescription(EnglishStrings.showCaptionsDesc).assertIsDisplayed()

        // Camera snap + End Live Voice controls
        composeRule.onNodeWithContentDescription(EnglishStrings.snapPhotoAndAskDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(EnglishStrings.endLiveVoiceDesc)
            .assertIsDisplayed()
            .performClick()
        assertTrue("Expected End Live Voice button to invoke onDismiss", dismissed)
    }

    // -------------------------------------------------------------------------
    // 5. Image Studio Screen (Lazy Pack Download Prompt & Controls)
    // -------------------------------------------------------------------------

    @Test
    fun imageStudio_inlineLazyPackPromptAndProgressCardRenderControls() {
        var openModelsClicks = 0
        var cancelClicks = 0
        val previewBmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try {
            composeRule.setContent {
                HarmonyTestHost(isArabic = false) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        ImagePackInstallPromptCard(onOpenModels = { openModelsClicks++ })
                        ImageGeneratingShimmerCard(
                            genState = ImageGenerationUiState(
                                jobId = "ui_test_job",
                                phase = ImageGenPhase.CREATING_IMAGE,
                                step = 4,
                                totalSteps = 12,
                                aspectRatio = "1:1",
                                previewBitmap = previewBmp,
                            ),
                            onCancel = { cancelClicks++ },
                        )
                    }
                }
            }

            composeRule.onNodeWithText("Harmony Image Studio (+16.1 GB)").assertIsDisplayed()
            composeRule.onNodeWithText("Ming-Image-0.2-Design", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("Recommended over Wi-Fi (~16.1 GB, SHA-256 verified)")
                .assertIsDisplayed()
            composeRule.onNodeWithText(EnglishStrings.imageGen.ram12Vs16TransparencyNote)
                .assertIsDisplayed()

            composeRule.onNodeWithText("Download Image Studio (+16.1 GB)")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            composeRule.onNodeWithText(EnglishStrings.imageGen.importByomImagePackBtn)
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            assertEquals(2, openModelsClicks)

            composeRule.onNodeWithText("Creating image (step 4/12)…")
                .performScrollTo()
                .assertIsDisplayed()
            composeRule.onNodeWithText(EnglishStrings.cancelLabel)
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            assertEquals(1, cancelClicks)
        } finally {
            previewBmp.recycle()
        }
    }

    @Test
    fun imageStudio_modelsScreenShowsLazyOnDemandPackTogglesAndMorePacksExpander() {
        val state = tier1ReadyState(freeGiB = 80L, totalGiB = 256L).copy(
            installedImagePackIds = emptySet(),
            installedImagePackName = null,
            mingPromptEnhanceEnabled = true,
            imageTransparentRgbaEnabled = false,
            arabicTypographyHarmonizerEnabled = true,
        )

        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                ModelsScreen(
                    state = state,
                    vm = viewModel,
                    onRequestNotifications = {},
                    onToast = {},
                )
            }
        }

        val list = composeRule.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText(EnglishStrings.imageGen.modelsImageStudioSectionTitle))

        composeRule.onNodeWithText(EnglishStrings.imageGen.modelsImageStudioSectionTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("On-Demand · +16.1 GB")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Ming-Image-0.2-Design · Flagship · 16.1 GB")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("+16.1 GB", substring = false)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Recommended over Wi-Fi (~16.1 GB, SHA-256 verified)")
            .performScrollTo()
            .assertIsDisplayed()

        // Image Studio controls (Prompt Enhance, Transparent RGBA, HarfBuzz Arabic Typography)
        composeRule.onNodeWithText(EnglishStrings.imageGen.mingPromptEnhanceTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.imageGen.transparentRgbaTitle)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.imageGen.arabicTypographyToggleTitle)
            .performScrollTo()
            .assertIsDisplayed()

        // Expand "More Packs & Custom Import" to reveal Multi-Layer RGBA & BYOM .q4img controls
        composeRule.onNodeWithText(EnglishStrings.imageGen.morePacksExpanderTitle)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        list.performScrollToNode(hasText(EnglishStrings.imageGen.importByomImagePackBtn))
        composeRule.onNodeWithText(ImageModelCatalog.MING_IMAGE_02_LAYER_PACK.displayName)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.imageGen.importByomImagePackBtn)
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun imageStudio_modelsScreenInstalledPackDisplaysActiveAndRemoveControls() {
        val flagship = ImageModelCatalog.MING_IMAGE_02_PACK
        val state = tier1ReadyState(freeGiB = 80L, totalGiB = 256L).copy(
            installedImagePackIds = setOf(flagship.id),
            installedImagePackName = flagship.displayName,
            selectedImagePackId = flagship.id,
            activeImagePackLicense = flagship.licenseSpdx,
        )

        composeRule.setContent {
            HarmonyTestHost(isArabic = false) {
                ModelsScreen(
                    state = state,
                    vm = viewModel,
                    onRequestNotifications = {},
                    onToast = {},
                )
            }
        }

        val list = composeRule.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText(EnglishStrings.imageGen.modelsImageStudioSectionTitle))

        composeRule.onNodeWithText("Installed · Offline", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.imageGen.packStatusActive)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(EnglishStrings.imageGen.packActionRemove)
            .performScrollTo()
            .assertIsDisplayed()
    }
}
