// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.SlashCommand
import com.harmony.qwen4.data.ThemeMode
import com.harmony.qwen4.data.WebSearchProvider
import java.util.Locale

/**
 * Complete reactive bilingual English + Arabic (`العربية`) string catalog for Harmony.
 * Switching `AppLanguage` flips every visible string and `LocalLayoutDirection` (RTL/LTR)
 * instantaneously without restarting the engine or losing active chat state.
 */
@Immutable
data class MemoryStrings(
    val sectionTitle: String,
    val sectionSubtitle: String,
    val enabledTitle: String,
    val enabledSubtitle: String,
    val autoLearnTitle: String,
    val autoLearnSubtitle: String,
    val tabAll: String,
    val tabRules: String,
    val tabPreferences: String,
    val tabAboutMe: String,
    val tabLearned: String,
    val addBtn: String,
    val exportJsonBtn: String,
    val clearAllBtn: String,
    val clearAllTitle: String,
    val clearAllBody: String,
    val emptyHint: String,
    val addDialogTitle: String,
    val editDialogTitle: String,
    val contentPlaceholder: String,
    val pinRuleLabel: String,
    val savedSnackbar: String,
    val updatedSnackbar: String,
    val removedSnackbar: String,
    val exportedToast: String,
    val tempChatToggleDesc: String,
    val tempChatActiveBanner: String,
    val tempChatTag: String,
)

@Immutable
data class FileReaderStrings(
    val attachFileTitle: String,
    val attachFileSubtitle: String,
    val readingFilePrefix: String,
    val composerFilePlaceholder: String,
    val quickChipSummarize: String,
    val quickChipKeyPoints: String,
    val quickChipTranslate: String,
    val removeFileDesc: String,
    val artifactTapToPreview: String,
    val artifactBuildingPrefix: String,
    val artifactSaveLabel: String,
    val artifactShareLabel: String,
    val artifactSavedPrefix: String,
    val artifactCopiedToast: String,
    val officeDocReadyLabel: String,
    val officeDocShareBtn: String,
    val officeDocSaveFolderBtn: String,
    val officeDocShareFailedToast: String,
)

@Immutable
data class VoicePrivacyStrings(
    val offlinePackNeededTitle: String,
    val offlinePackNeededBody: String,
    val offlinePackDownloadingBody: String,
    val offlinePackUnverifiableBody: String,
    val downloadOfflinePackBtn: String,
    val openSpeechSettingsBtn: String,
    val recheckPackBtn: String,
    val useSystemSpeechOptionBtn: String,
    val systemConsentTitle: String,
    val systemConsentBody: String,
    val systemConsentConfirmBtn: String,
    val stayOfflineOnlyBtn: String,
    val incognitoBlockedTitle: String,
    val incognitoBlockedBody: String,
    val downloadingProgressPrefix: String,
    val downloadScheduledToast: String,
    val downloadCompleteToast: String,
    val downloadFallbackSettingsToast: String,
    val settingsUnavailableToast: String,
    val systemSpeechBanner: String,
    val speechErrorOfflineHint: String,
    val settingsAllowSystemFallbackTitle: String,
    val settingsAllowSystemFallbackSubtitle: String,
    val settingsManageOfflinePacksBtn: String,
)

@Immutable
data class CreativeStudioStrings(
    val entryTitle: String,
    val entrySubtitle: String,
    val studioTitle: String,
    val studioSubtitle: String,
    val tabSlideToPptx: String,
    val tabPictureToCode: String,
    val slideToPptxTitle: String,
    val slideToPptxSubtitle: String,
    val pickSlideImageBtn: String,
    val exportPptxBtn: String,
    val pictureToCodeTitle: String,
    val pictureToCodeSubtitle: String,
    val visualFirstToggleTitle: String,
    val visualFirstToggleSubtitle: String,
    val briefInputLabel: String,
    val pickUiScreenshotBtn: String,
    val generateVisualFirstBtn: String,
    val copyCodeBtn: String,
    val copiedCodeToast: String,
    val exportZipBtn: String,
    val saveToWorkspaceBtn: String,
    val processingLabel: String,
)

@Immutable
data class MultiAgentStrings(
    val panelTitle: String,
    val activeAgentsPillSuffix: String,
    val stopAllBtn: String,
    val stopTaskBtn: String,
    val laneTier0Label: String,
    val laneQwen4Label: String,
    val laneMediaOcrLabel: String,
    val laneRemoteMcpLabel: String,
    val laneWebCuaLabel: String,
    val statusQueued: String,
    val statusRunning: String,
    val statusWaitingDependency: String,
    val statusWaitingApproval: String,
    val statusPausedLocked: String,
    val statusPausedResumable: String,
    val statusReconcileRequired: String,
    val statusCompleted: String,
    val statusFailed: String,
    val statusCancelled: String,
    val reconcileWarningPrefix: String,
    val reconcileMarkDoneBtn: String,
    val webApprovalTitle: String,
    val webApprovalApproveBtn: String,
    val webApprovalDenyBtn: String,
    val resumeBannerPrefix: String,
    val resumeSavedAgentsSuffix: String,
    val resumeContinueBtn: String,
    val recoverySettingTitle: String,
    val recoverySettingSubtitle: String,
    val recoveryDisabledPurgedToast: String,
)

@Immutable
data class AudioAndWorkflowStrings(
    val importAudioNoteTitle: String,
    val importAudioNoteSubtitle: String,
    val neuralVoiceTitle: String,
    val neuralVoiceSubtitle: String,
    val neuralVoicePackReadyBadge: String,
    val neuralVoiceFallbackBadge: String,
    val workflowsCardTitle: String,
    val workflowsCardSubtitle: String,
    val wfScanToPcTitle: String,
    val wfScanToPcDesc: String,
    val wfVoiceToActionsTitle: String,
    val wfVoiceToActionsDesc: String,
    val wfResearchToDesktopTitle: String,
    val wfResearchToDesktopDesc: String,
    val wfRunBtn: String,
    val wfConfirmPushTitle: String,
    val wfConfirmPushBodyPrefix: String,
    val wfConfirmPushBtn: String,
    val wfKeepLocalBtn: String,
    val mcpQuickSetupTitle: String,
    val mcpQuickSetupSubtitle: String,
    val mcpCopyCmdToastPrefix: String,
    val fullDuplexBadge: String,
    val hardwareAecBadge: String,
    val voiceQualityLabel: String,
    val voiceQualityConversational: String,
    val voiceQualityStudio: String,
    val liveTapToInterruptOrSend: String,
    val fullDuplexFallbackNotice: String,
    val voiceBundleSectionTitle: String,
    val voiceBundleSectionSubtitle: String,
    val voiceEarsLabel: String,
    val voiceEarsDetail: String,
    val voiceMouthLabel: String,
    val voiceMouthDetail: String,
    val voiceBundleInstalledBadge: String,
    val voiceBundleOptionalBadge: String,
    val audioNoteVerbatimTitle: String,
    val audioNoteVerbatimSubtitle: String,
    val voicePresetLabel: String,
    val voicePresetSyntheticCaption: String,
    val aboutModelLicensesTitle: String,
    val aboutVoiceLicensesBody: String,
    val openAudarLicenseBtn: String,
)

@Immutable
data class McpStrings(
    val sectionTitle: String,
    val sectionSubtitle: String,
    val pcPresetTitle: String,
    val pcPresetSubtitle: String,
    val pcPresetHostLabel: String,
    val pcPresetConnectBtn: String,
    val serverHandleLabel: String,
    val serverHandleHint: String,
    val addCustomBtn: String,
    val addCustomDialogTitle: String,
    val serverNameLabel: String,
    val endpointUrlLabel: String,
    val authModeLabel: String,
    val authNoneLabel: String,
    val authBearerLabel: String,
    val authOauthPinLabel: String,
    val bearerTokenLabel: String,
    val pairingPinLabel: String,
    val pairWithPinBtn: String,
    val policyProfileLabel: String,
    val policyReadOnlyLabel: String,
    val policyBalancedLabel: String,
    val policyFullLabel: String,
    val discoverToolsBtn: String,
    val toolsBadgeSuffix: String,
    val pairedBadge: String,
    val noServersHint: String,
    val approvalTitle: String,
    val approvalServerLabel: String,
    val approvalToolLabel: String,
    val approvalRiskLabel: String,
    val approvalArgsLabel: String,
    val approvalAllowOnceBtn: String,
    val approvalAlwaysAllowBtn: String,
    val approvalDenyBtn: String,
    val riskDestructiveLabel: String,
    val riskWriteLabel: String,
    val riskReadOnlyLabel: String,
)

@Immutable
data class ImageGenStrings(
    val phaseDraftingScene: String,
    val phasePreparingEngine: String,
    val phaseCreatingImagePrefix: String,
    val phaseReviewingDetails: String,
    val phaseRetryingImage: String,
    val aiGeneratedBadge: String,
    val saveToGalleryLabel: String,
    val savedToGalleryToast: String,
    val saveGalleryFailedToast: String,
    val editFixLabel: String,
    val reportImageLabel: String,
    val reportImageDialogTitle: String,
    val imageHiddenLocallyPrefix: String,
    val thermalCooldownNotice: String,
    val safetyBlockedOutputNotice: String,
    val installPackCardTitle: String,
    val installPackCardBody: String,
    val installPackWifiHint: String,
    val downloadImagePackBtn: String,
    val importByomImagePackBtn: String,
    val editPinnedToast: String,
    // First-launch onboarding & Models 1-tap optional Image Studio pack (#1085)
    val onboardingImagePackTitle: String,
    val onboardingImagePackBadge: String,
    val onboardingImagePackSubtitle: String,
    val onboardingImagePackSelectedHint: String,
    val modelsImageStudioSectionTitle: String,
    val modelsImageStudioInstalledBadge: String,
    val modelsImageStudioInstallBtnPrefix: String,
    val modelsImageStudioPendingNotice: String,
    // Dual-mode Image Studio v1.1.0 (Fast default + Studio Max optional)
    val fastModeTitle: String,
    val fastModeSubtitle: String,
    val studioMaxModeTitle: String,
    val studioMaxModeSubtitle: String,
    val packStatusActive: String,
    val packActionTapToUse: String,
    val packActionRemove: String,
    val morePacksExpanderTitle: String,
    val composerModeFast: String,
    val composerModeStudioMax: String,
    val insufficientStorageForPackNotice: String,
    val thermalDowngradeToFastNotice: String,
    val ram12Vs16TransparencyNote: String,
    // True Arabic Typography Harmonizer (HarfBuzz/Skia + surface lighting + Waraqa OCR guard)
    val arabicTypographyToggleTitle: String,
    val arabicTypographyToggleSubtitle: String,
    val arabicTypographyChipLabel: String,
    val arabicTypographyDialogTitle: String,
    val arabicTypographyTextFieldLabel: String,
    val arabicTypographyPresetLabel: String,
    val arabicTypographyPositionLabel: String,
    val arabicTypographyApplyBtn: String,
    val arabicTypographyAppliedToast: String,
    val presetHighwaySign: String,
    val presetWoodCafe: String,
    val presetEnamelStreet: String,
    val presetModernPoster: String,
    val presetBookCover: String,
    val presetNeonSign: String,
    val presetClassicNaskh: String,
    // Ming-Image Prompt Enhancement (Qwen4 Figma-JSON) & Transparent PNG (RGBA)
    val mingPromptEnhanceTitle: String,
    val mingPromptEnhanceSubtitle: String,
    val transparentRgbaTitle: String,
    val transparentRgbaSubtitle: String,
) {
    fun onboardingDownloadCta(
        isArabic: Boolean,
        includeImagePack: Boolean,
        totalSizeLabel: String,
        default21GbCta: String,
    ): String {
        if (!includeImagePack) return default21GbCta
        return if (isArabic) {
            "إعداد هارموني المتكامل ($totalSizeLabel)"
        } else {
            "Set Up All-In-One Harmony ($totalSizeLabel)"
        }
    }

    fun onboardingNetworkNotice(
        isArabic: Boolean,
        status: NetworkStatus,
        totalSizeLabel: String,
    ): String = when (status) {
        NetworkStatus.WIFI_UNMETERED -> if (isArabic) {
            "سيتم تحميل $totalSizeLabel · متصل بشبكة Wi-Fi (موصى به)"
        } else {
            "Downloads $totalSizeLabel · Wi-Fi connected (recommended)"
        }
        NetworkStatus.CELLULAR_OR_METERED -> if (isArabic) {
            "سيتم تحميل $totalSizeLabel — لست متصلاً بـ Wi-Fi. يُنصح بالاتصال بشبكة Wi-Fi لتجنب استهلاك بيانات الجوال."
        } else {
            "Downloads $totalSizeLabel — You are not on Wi-Fi. Connect to Wi-Fi to avoid mobile data charges."
        }
        NetworkStatus.OFFLINE -> if (isArabic) {
            "لا يوجد اتصال بالإنترنت — اتصل بشبكة Wi-Fi لتحميل ذكاء هارموني ($totalSizeLabel)."
        } else {
            "No internet connection — connect to Wi-Fi to download Harmony AI ($totalSizeLabel)."
        }
    }

    fun installPackWifiHintFor(isArabic: Boolean, sizeGbLabel: String): String = if (isArabic) {
        "يُوصى بالتنزيل عبر Wi-Fi (~$sizeGbLabel مع تحقق SHA-256)"
    } else {
        "Recommended over Wi-Fi (~$sizeGbLabel, SHA-256 verified)"
    }
}

@Immutable
data class AppStrings(
    val isArabic: Boolean,
    val brandName: String,
    // Top bar & Answer Style sheet
    val menuDesc: String,
    val newChatDesc: String,
    val previewTag: String,
    val remoteTag: String,
    val answerStyleTitle: String,
    val styleInstantTitle: String,
    val styleInstantSubtitle: String,
    val styleBalancedTitle: String,
    val styleBalancedSubtitle: String,
    val styleDeepTitle: String,
    val styleDeepSubtitle: String,
    val swiftModeTitle: String,
    val swiftModeSubtitle: String,
    val swiftModeAdd: String,
    val privateOfflineFooter: String,
    val engineDevSettingsLink: String,
    val compactMemoryTitle: String,
    val compactMemorySubtitle: String,
    val compactingLabel: String,
    // Empty State & 2x2 Starter Grid
    val emptyHeroTitle: String,
    val emptyHeroSubtitleOffline: String,
    val emptyHeroSubtitlePreview: String,
    val emptyHeroSubtitleRemote: String,
    val starterSnapTitle: String,
    val starterSnapSubtitle: String,
    val starterPhotoTitle: String,
    val starterPhotoSubtitle: String,
    val starterWriteTitle: String,
    val starterWriteSubtitle: String,
    val starterWritePrefix: String,
    val starterExplainTitle: String,
    val starterExplainSubtitle: String,
    val starterExplainPrefix: String,
    // Composer, Quick Chips & Attach Sheet
    val composerPlaceholder: String,
    val composerPhotoPlaceholder: String,
    val quickChipWhatIsThis: String,
    val quickChipReadTranslate: String,
    val quickChipExplain: String,
    val quickChipExtractArabicOcr: String,
    val waraqaOcrRunningLabel: String,
    val waraqaOcrResultTitle: String,
    val waraqaOcrCopyBtn: String,
    val waraqaOcrShareBtn: String,
    val waraqaOcrAttachBtn: String,
    val waraqaOcrCopiedToast: String,
    val waraqaOcrAttachedToast: String,
    val waraqaOcrEmptyToast: String,
    val waraqaOcrUnavailableToast: String,
    val hybridVisionOcrTitle: String,
    val hybridVisionOcrSubtitle: String,
    val addToMessageTitle: String,
    val attachCameraTitle: String,
    val attachCameraSubtitle: String,
    val attachLibraryTitle: String,
    val attachLibrarySubtitle: String,
    val attachVideoTitle: String,
    val attachVideoSubtitle: String,
    val researchModesHeader: String,
    val modeWebSearchTitle: String,
    val modeWebSearchSubtitle: String,
    val modeDeepResearchTitle: String,
    val modeDeepResearchSubtitle: String,
    val modeAgentTeamTitle: String,
    val modeAgentTeamSubtitle: String,
    val readLinkLabel: String,
    val readingLinkLabel: String,
    // Context Warning, Pagination & Compaction
    val longChatWarning: String,
    val compactMemoryAction: String,
    val newChatShort: String,
    val loadEarlierMessages: String,
    val earlierCompactedDivider: String,
    val compactedMemoryDialogTitle: String,
    val closeLabel: String,
    val cancelLabel: String,
    val saveLabel: String,
    val sendLabel: String,
    // Drawer
    val drawerTitle: String,
    val drawerNewChat: String,
    val searchChatsPlaceholder: String,
    val noSavedChats: String,
    val bucketPinned: String,
    val bucketToday: String,
    val bucketYesterday: String,
    val bucketLast7Days: String,
    val bucketOlder: String,
    val pinLabel: String,
    val unpinLabel: String,
    val renameLabel: String,
    val renameDialogTitle: String,
    val deleteLabel: String,
    val deletedPrefix: String,
    val undoLabel: String,
    val modelsAndStorageTitle: String,
    val modelsReadySubtitle: String,
    val modelsNeededSubtitle: String,
    val settingsTitle: String,
    val settingsSubtitle: String,
    // Onboarding & First-Launch Disclosure
    val welcomeTitle: String,
    val disclosureOffline: String,
    val disclosureConsents: String,
    val disclosureAccuracy: String,
    val disclosureNonAffiliation: String,
    val privacyPolicyLabel: String,
    val continueLabel: String,
    val onboardingTitle: String,
    val onboardingSubtitle: String,
    val qualityRecommendedTitle: String,
    val qualityRecommendedBadge: String,
    val qualityRecommendedMetric: String,
    val qualityRecommendedSubtitle: String,
    val qualityStudioTitle: String,
    val qualityStudioBadge: String,
    val qualityStudioMetric: String,
    val qualityStudioSubtitle: String,
    val onboardingReassuranceNote: String,
    val includedAutomaticallyLabel: String,
    val includedCoreAiChip: String,
    val includedVisionChip: String,
    val includedVoiceChip: String,
    val includedFastBoostChip: String,
    val wifiOnlyLabel: String,
    val downloadAndStartCta: String,
    val downloadAndStart21GbCta: String,
    val downloadAndStart32GbCta: String,
    val tryPreviewFirstCta: String,
    val advancedSetupLabel: String,
    // Live Wi-Fi awareness & mobile-data download protection
    val networkWifiConnected21Gb: String,
    val networkCellularWarning21Gb: String,
    val networkOfflineNotice21Gb: String,
    val mobileDataDialogBody: String,
    val mobileDataWaitForWifiBtn: String,
    val mobileDataProceedAnywayBtn: String,
    val offlineDownloadBlockedToast: String,
    // Pre-download hardware compatibility gate (< 8 GB RAM / CPU-only SoC)
    val hwRamRequiredTitle: String,
    val hwRamRequiredBodyFallback: String,
    val hwTryInteractiveDemoCta: String,
    val hwLoadSmallerCustomModelLink: String,
    val hwCpuSlowNoticeTitle: String,
    val hwCpuSlowNoticeBody: String,
    val hwCpuSlowDialogTitle: String,
    val hwCpuSlowDialogBody: String,
    val hwCpuSlowProceedAnywayBtn: String,
    // First-Time Feature Consent Dialogs
    val consentCameraTitle: String,
    val consentCameraBody: String,
    val consentCameraConfirm: String,
    val consentVoiceTitle: String,
    val consentVoiceBody: String,
    val consentVoiceConfirm: String,
    val consentWebTitle: String,
    val consentWebBody: String,
    val consentWebConfirm: String,
    val consentNotNow: String,
    val consentStayOffline: String,
    // Harmony Live Voice
    val liveVoiceTitle: String,
    val offlineBadge: String,
    val liveStatusTapToTalk: String,
    val liveStatusPaused: String,
    val liveStatusListening: String,
    val liveStatusThinking: String,
    val liveStatusSpeaking: String,
    val liveEmptyHint: String,
    val liveCaptionsDesc: String,
    // Live Web Preview & Assistant Cards
    val livePreviewCardSubtitle: String,
    val previewTabLabel: String,
    val codeTabLabel: String,
    val sandboxMobileLabel: String,
    val sandboxDesktopLabel: String,
    val askQwenToFixLabel: String,
    val openInBrowserLabel: String,
    val copyLabel: String,
    val previewPillLabel: String,
    // Everyday Settings
    val appearanceTitle: String,
    val themeSystem: String,
    val themeDark: String,
    val themeLight: String,
    val languageTitle: String,
    val languageSystem: String,
    val languageEnglish: String,
    val languageArabic: String,
    val generalSectionTitle: String,
    val keepReadyBgTitle: String,
    val keepReadyBgSubtitle: String,
    val exportCurrentChat: String,
    val personalizeSectionTitle: String,
    val personalizeSectionSubtitle: String,
    val responseStyleLabel: String,
    val customInstructionsTitle: String,
    val customInstructionsPlaceholder: String,
    val voiceSpeedLabel: String,
    // On-device Self-Improving Memory & Rules + Temporary Chat (nested to stay under JVM 255-slot ctor limit)
    val memory: MemoryStrings,
    // Universal On-Device File Reader (nested to stay under JVM 255-slot ctor limit)
    val files: FileReaderStrings,
    // Offline-First Speech Pack & Explicit System-Server Fallback Consent (nested for JVM 255-slot ctor limit)
    val voicePrivacy: VoicePrivacyStrings,
    // Chat-Integrated On-Device Image Generation (nested for JVM 255-slot ctor limit)
    val imageGen: ImageGenStrings,
    // Bidirectional Streamable-HTTP MCP (Client + Local /mcp Server, nested for JVM 255-slot ctor limit)
    val mcp: McpStrings,
    // Play-Compliant Parallel Multi-Agent Control Plane & Multi-Tab WebView CUA (nested for JVM 255-slot ctor limit)
    val multiAgent: MultiAgentStrings,
    // Day-One Offline Creative Studio (Image-to-Editable-PPT & Picture-to-Code, nested for JVM 255-slot ctor limit)
    val studio: CreativeStudioStrings,
    // Offline Bilingual Audio (Cohere Transcribe 2.0 Nano + Audar-TTS-V1-Flash + NeuCodec / SILMA fallback) & Cross-Device Workflows (nested for JVM 255-slot ctor limit)
    val audioWorkflow: AudioAndWorkflowStrings,
    // Web Research & Serial Agents Settings
    val webResearchSectionTitle: String,
    val webResearchSectionSubtitle: String,
    val webResearchToggleTitle: String,
    val webResearchToggleSubtitle: String,
    val smartPageReaderTitle: String,
    val smartPageReaderSubtitle: String,
    val advancedSearchProvidersTitle: String,
    val advancedSearchProvidersSubtitle: String,
    val searchProviderLabel: String,
    val providerAutoLabel: String,
    val providerSearxngLabel: String,
    val providerTavilyLabel: String,
    val providerDuckDuckGoLabel: String,
    val searxngUrlTitle: String,
    val searxngUrlHelper: String,
    val tavilyApiKeyTitle: String,
    val tavilyApiKeyHelper: String,
    val tavilyKeySavedPrefix: String,
    val clearLabel: String,
    val tavilyDepthTitle: String,
    val tavilyDepthBasic: String,
    val tavilyDepthAdvanced: String,
    val serialTeamWebTitle: String,
    val serialTeamWebSubtitle: String,
    val serialTeamWebNeedsConsent: String,
    val privacyLegalTitle: String,
    val privacyLegalSubtitle: String,
    val openPrivacyPolicyBtn: String,
    val resetConsentsBtn: String,
    val clearAllDataBtn: String,
    val clearAllDialogTitle: String,
    val clearAllDialogBody: String,
    val deleteAllConfirm: String,
    val devEngineToolsTitle: String,
    val devEngineToolsSubtitle: String,
    // Models Screen
    val modelsReadyHeadline: String,
    val modelsSetupHeadline: String,
    val knowledgeMemoryTitle: String,
    val knowledgeMemoryActiveBadge: String,
    val knowledgeMemorySwitchActive: String,
    val knowledgeMemoryAdd20Gb: String,
    val knowledgeMemoryAdd10Gb: String,
    val knowledgeMemoryDeleteInactive: String,
    val coreComponentsTitle: String,
    val advancedByomTitle: String,
    val advancedByomSubtitle: String,
) {
    val memorySectionTitle: String get() = memory.sectionTitle
    val memorySectionSubtitle: String get() = memory.sectionSubtitle
    val memoryEnabledTitle: String get() = memory.enabledTitle
    val memoryEnabledSubtitle: String get() = memory.enabledSubtitle
    val memoryAutoLearnTitle: String get() = memory.autoLearnTitle
    val memoryAutoLearnSubtitle: String get() = memory.autoLearnSubtitle
    val memoryTabAll: String get() = memory.tabAll
    val memoryTabRules: String get() = memory.tabRules
    val memoryTabPreferences: String get() = memory.tabPreferences
    val memoryTabAboutMe: String get() = memory.tabAboutMe
    val memoryTabLearned: String get() = memory.tabLearned
    val memoryAddBtn: String get() = memory.addBtn
    val memoryExportJsonBtn: String get() = memory.exportJsonBtn
    val memoryClearAllBtn: String get() = memory.clearAllBtn
    val memoryClearAllTitle: String get() = memory.clearAllTitle
    val memoryClearAllBody: String get() = memory.clearAllBody
    val memoryEmptyHint: String get() = memory.emptyHint
    val memoryAddDialogTitle: String get() = memory.addDialogTitle
    val memoryEditDialogTitle: String get() = memory.editDialogTitle
    val memoryContentPlaceholder: String get() = memory.contentPlaceholder
    val memoryPinRuleLabel: String get() = memory.pinRuleLabel
    val memorySavedSnackbar: String get() = memory.savedSnackbar
    val memoryUpdatedSnackbar: String get() = memory.updatedSnackbar
    val memoryRemovedSnackbar: String get() = memory.removedSnackbar
    val memoryExportedToast: String get() = memory.exportedToast
    val tempChatToggleDesc: String get() = memory.tempChatToggleDesc
    val tempChatActiveBanner: String get() = memory.tempChatActiveBanner
    val tempChatTag: String get() = memory.tempChatTag
    val attachFileTitle: String get() = files.attachFileTitle
    val attachFileSubtitle: String get() = files.attachFileSubtitle
    val readingFilePrefix: String get() = files.readingFilePrefix
    val composerFilePlaceholder: String get() = files.composerFilePlaceholder
    val quickChipSummarize: String get() = files.quickChipSummarize
    val quickChipKeyPoints: String get() = files.quickChipKeyPoints
    val quickChipTranslate: String get() = files.quickChipTranslate
    val removeFileDesc: String get() = files.removeFileDesc
    val artifactTapToPreview: String get() = files.artifactTapToPreview
    val artifactBuildingPrefix: String get() = files.artifactBuildingPrefix
    val artifactSaveLabel: String get() = files.artifactSaveLabel
    val artifactShareLabel: String get() = files.artifactShareLabel
    val artifactSavedPrefix: String get() = files.artifactSavedPrefix
    val artifactCopiedToast: String get() = files.artifactCopiedToast

    fun localizeBucket(rawBucket: String): String = when (rawBucket) {
        "Pinned" -> bucketPinned
        "Today" -> bucketToday
        "Yesterday" -> bucketYesterday
        "Previous 7 Days" -> bucketLast7Days
        "Older" -> bucketOlder
        else -> rawBucket
    }

    fun localizeThemeMode(mode: ThemeMode): String = when (mode) {
        ThemeMode.SYSTEM -> themeSystem
        ThemeMode.DARK -> themeDark
        ThemeMode.LIGHT -> themeLight
    }

    fun localizeAppLanguage(lang: AppLanguage): String = when (lang) {
        AppLanguage.SYSTEM -> languageSystem
        AppLanguage.ENGLISH -> languageEnglish
        AppLanguage.ARABIC -> languageArabic
    }

    fun localizeSearchProvider(provider: WebSearchProvider): String = when (provider) {
        WebSearchProvider.AUTO -> providerAutoLabel
        WebSearchProvider.DUCKDUCKGO -> providerDuckDuckGoLabel
        WebSearchProvider.SEARXNG -> providerSearxngLabel
        WebSearchProvider.TAVILY -> providerTavilyLabel
    }

    fun localizeResponseStyleLabel(style: ResponseStyle): String = if (!isArabic) {
        style.label
    } else {
        when (style) {
            ResponseStyle.NATURAL -> "طبيعي"
            ResponseStyle.CONCISE -> "مختصر"
            ResponseStyle.DETAILED -> "مفصّل"
            ResponseStyle.TEACHER -> "معلم"
            ResponseStyle.CODER -> "مبرمج"
        }
    }

    fun localizeResponseStyleSubtitle(style: ResponseStyle): String = if (!isArabic) {
        style.subtitle
    } else {
        when (style) {
            ResponseStyle.NATURAL -> "أسلوب متوازن وطبيعي للاستخدام اليومي"
            ResponseStyle.CONCISE -> "إجابات قصيرة ومباشرة وسريعة القراءة"
            ResponseStyle.DETAILED -> "شروحات متعمقة مع أمثلة واضحة"
            ResponseStyle.TEACHER -> "شرح خطوة بخطوة بلغة بسيطة ومشجعة"
            ResponseStyle.CODER -> "كود برمجي نظيف وجاهز للإنتاج"
        }
    }

    fun localizeAgentMode(mode: AgentMode): String = if (!isArabic) {
        mode.shortLabel
    } else {
        when (mode) {
            AgentMode.OFF -> ""
            AgentMode.WEB_SEARCH -> modeWebSearchTitle
            AgentMode.DEEP_RESEARCH -> modeDeepResearchTitle
            AgentMode.SERIAL_TEAM -> modeAgentTeamTitle
        }
    }

    fun localizeSlashCommand(cmd: SlashCommand): Pair<String, String> = if (!isArabic) {
        cmd.title to cmd.subtitle
    } else {
        when (cmd) {
            SlashCommand.LIVE -> liveVoiceTitle to "محادثة صوتية مباشرة بدون إنترنت"
            SlashCommand.SNAP -> starterSnapTitle to "التقط صورة واسأل هارموني فوراً"
            SlashCommand.SEARCH -> modeWebSearchTitle to modeWebSearchSubtitle
            SlashCommand.RESEARCH -> modeDeepResearchTitle to modeDeepResearchSubtitle
            SlashCommand.TEAM -> modeAgentTeamTitle to modeAgentTeamSubtitle
            SlashCommand.COMPACT -> compactMemoryTitle to compactMemorySubtitle
            SlashCommand.WEBSITE -> "بناء صفحة ويب" to "إنشاء ومعاينة صفحة HTML تفاعلية"
            SlashCommand.TRANSLATE -> "ترجمة" to "ترجمة نص أو صورة بوضوح"
            SlashCommand.NEW -> drawerNewChat to "بدء محادثة جديدة"
        }
    }

    fun localizeFollowUp(raw: String): String = if (!isArabic) {
        raw
    } else {
        when (raw) {
            "Translate any text" -> "ترجم النص"
            "Tell me more" -> "أخبرني المزيد"
            "Improve the design" -> "حسّن التصميم"
            "Add dark mode" -> "أضف الوضع الداكن"
            "Explain this code" -> "اشرح هذا الكود"
            "Add error handling" -> "أضف معالجة الأخطاء"
            "Make it shorter" -> "اختصر الإجابة"
            "Explain simpler" -> "اشرح ببساطة"
            else -> raw
        }
    }

    fun consentCopy(type: FeatureConsentType): Quadruple<String, String, String, String> = when (type) {
        FeatureConsentType.CAMERA -> Quadruple(consentCameraTitle, consentCameraBody, consentCameraConfirm, consentNotNow)
        FeatureConsentType.VOICE -> Quadruple(consentVoiceTitle, consentVoiceBody, consentVoiceConfirm, consentNotNow)
        FeatureConsentType.FULL_DUPLEX_MIC -> if (isArabic) {
            Quadruple(
                "تفعيل الميكروفون المحلي للمقاطعة الفورية؟",
                "100% على جهازك — صوتك لا يغادر هذا الهاتف أبداً. تستخدم هارموني الميكروفون فقط أثناء فتح شاشة الصوت الحي في الواجهة الأمامية لتمكين المقاطعة الفورية وعزل الصدى العتادي، وتُحرره فوراً عند المغادرة أو الإغلاق. دون أي تسجيل في الخلفية أو رفع سحابي. عند الرفض، يعمل الصوت الحي تلقائياً بوضع الضغط للتحدث بدون صلاحية ميكروفون.",
                "السماح بالميكروفون المحلي",
                "استخدام الضغط للتحدث",
            )
        } else {
            Quadruple(
                type.title,
                type.disclosure,
                type.positiveLabel,
                type.negativeLabel,
            )
        }
        FeatureConsentType.WEB_RESEARCH -> Quadruple(consentWebTitle, consentWebBody, consentWebConfirm, consentStayOffline)
    }

    fun mobileDataDialogTitle(sizeLabel: String): String = if (isArabic) {
        "لست متصلاً بـ Wi-Fi — تحميل $sizeLabel؟"
    } else {
        "Not on Wi-Fi — Download $sizeLabel?"
    }

    fun hwRamRequiredBody(detectedRamLabel: String): String {
        val clean = detectedRamLabel.trim()
        if (clean.isEmpty()) return hwRamRequiredBodyFallback
        return if (isArabic) {
            "يحتوي جهازك على ذاكرة $clean. يحتاج الذكاء الاصطناعي الكامل في هارموني إلى 8 GB RAM على الأقل للعمل بسلاسة دون توقف مفاجئ. يمكنك استكشاف جميع الميزات فوراً في المعاينة التفاعلية، أو تحميل نموذج مخصص أصغر."
        } else {
            "Your phone has $clean of memory. Harmony's full offline AI needs at least 8 GB of RAM to run smoothly without closing unexpectedly. You can explore every feature right now in the interactive demo, or load a smaller custom model."
        }
    }

    fun localizeMemoryCategory(category: MemoryCategory): String = when (category) {
        MemoryCategory.RULE -> memoryTabRules
        MemoryCategory.PREFERENCE -> memoryTabPreferences
        MemoryCategory.FACT -> memoryTabAboutMe
        MemoryCategory.CORRECTION -> memoryTabLearned
    }

    fun memoryFeedbackMessage(kind: MemoryMutationKind, summary: String): String {
        val prefix = when (kind) {
            MemoryMutationKind.ADDED -> memorySavedSnackbar
            MemoryMutationKind.UPDATED -> memoryUpdatedSnackbar
            MemoryMutationKind.DELETED -> memoryRemovedSnackbar
            MemoryMutationKind.NOOP -> ""
        }
        val short = summary.trim().take(48)
        return if (short.isNotEmpty() && prefix.isNotEmpty()) "$prefix: $short" else prefix
    }
}

data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

val EnglishStrings = AppStrings(
    isArabic = false,
    brandName = "Harmony",
    menuDesc = "Open chats",
    newChatDesc = "New chat",
    previewTag = "Preview",
    remoteTag = "Remote",
    answerStyleTitle = "Answer Style",
    styleInstantTitle = "Instant",
    styleInstantSubtitle = "Quick, direct answers",
    styleBalancedTitle = "Balanced",
    styleBalancedSubtitle = "Thinks through your question",
    styleDeepTitle = "Deep Think",
    styleDeepSubtitle = "Best for complex math, code & reasoning",
    swiftModeTitle = "Swift Mode",
    swiftModeSubtitle = "Faster, sharper replies",
    swiftModeAdd = "Add (1 GB)",
    privateOfflineFooter = "100% private · Runs offline on your device",
    engineDevSettingsLink = "Engine & Developer Settings",
    compactMemoryTitle = "Compact Conversation Memory",
    compactMemorySubtitle = "Summarize earlier turns in place without erasing chat",
    compactingLabel = "Compacting…",
    emptyHeroTitle = "How can I help?",
    emptyHeroSubtitleOffline = "Private AI · Running offline on your device",
    emptyHeroSubtitlePreview = "Interactive offline preview · Zero download",
    emptyHeroSubtitleRemote = "Connected to your custom HTTPS endpoint",
    starterSnapTitle = "Snap & Ask",
    starterSnapSubtitle = "Point at a sign, menu, or object",
    starterPhotoTitle = "Ask about a photo",
    starterPhotoSubtitle = "Pick an image from your gallery",
    starterWriteTitle = "Help me write",
    starterWriteSubtitle = "Draft a message, email, or plan",
    starterWritePrefix = "Help me write ",
    starterExplainTitle = "Explain simply",
    starterExplainSubtitle = "Break down any complex topic",
    starterExplainPrefix = "Explain simply: ",
    composerPlaceholder = "Ask anything…",
    composerPhotoPlaceholder = "Ask about this photo…",
    quickChipWhatIsThis = "What is this?",
    quickChipReadTranslate = "Read & translate",
    quickChipExplain = "Explain",
    quickChipExtractArabicOcr = "Extract Arabic Text (Waraqa)",
    waraqaOcrRunningLabel = "Reading Arabic text offline (Waraqa)…",
    waraqaOcrResultTitle = "Extracted Arabic Text (Waraqa)",
    waraqaOcrCopyBtn = "Copy",
    waraqaOcrShareBtn = "Share",
    waraqaOcrAttachBtn = "Attach to Chat",
    waraqaOcrCopiedToast = "Extracted Arabic text copied",
    waraqaOcrAttachedToast = "Attached extracted Arabic text for Qwen4",
    waraqaOcrEmptyToast = "No readable Arabic text detected in this image",
    waraqaOcrUnavailableToast = "Built-in Waraqa OCR engine is not packaged in this build",
    hybridVisionOcrTitle = "Hybrid Vision + Arabic OCR",
    hybridVisionOcrSubtitle = "Auto-ground Arabic photos with built-in offline Waraqa OCR alongside Qwen4 Vision (skips non-Arabic photos automatically).",
    addToMessageTitle = "Add to message",
    attachCameraTitle = "Take Photo",
    attachCameraSubtitle = "Snap a sign, menu, or object",
    attachLibraryTitle = "Photo Library",
    attachLibrarySubtitle = "Pick an image",
    attachVideoTitle = "Video",
    attachVideoSubtitle = "Analyze a short clip",
    researchModesHeader = "Research & Agent Modes",
    modeWebSearchTitle = "Web Search",
    modeWebSearchSubtitle = "Search the live web with citations",
    modeDeepResearchTitle = "Deep Research",
    modeDeepResearchSubtitle = "Multi-step research report with sources",
    modeAgentTeamTitle = "Agent Team (Offline)",
    modeAgentTeamSubtitle = "Planner → Builder → Critic serial review",
    readLinkLabel = "Read link",
    readingLinkLabel = "Reading",
    longChatWarning = "This chat is getting long",
    compactMemoryAction = "Compact Memory",
    newChatShort = "New chat",
    loadEarlierMessages = "Load earlier messages",
    earlierCompactedDivider = "Earlier messages compacted · Tap to view summary",
    compactedMemoryDialogTitle = "Compacted Memory",
    closeLabel = "Close",
    cancelLabel = "Cancel",
    saveLabel = "Save",
    sendLabel = "Send",
    drawerTitle = "Harmony",
    drawerNewChat = "New Chat",
    searchChatsPlaceholder = "Search chats…",
    noSavedChats = "No saved conversations yet.\nAll chats stay private on your phone.",
    bucketPinned = "Pinned",
    bucketToday = "Today",
    bucketYesterday = "Yesterday",
    bucketLast7Days = "Previous 7 Days",
    bucketOlder = "Older",
    pinLabel = "Pin",
    unpinLabel = "Unpin",
    renameLabel = "Rename",
    renameDialogTitle = "Rename chat",
    deleteLabel = "Delete",
    deletedPrefix = "Deleted",
    undoLabel = "Undo",
    modelsAndStorageTitle = "Models & Storage",
    modelsReadySubtitle = "Ready · Offline",
    modelsNeededSubtitle = "Download needed",
    settingsTitle = "Settings",
    settingsSubtitle = "Appearance, language, style & tools",
    welcomeTitle = "Welcome to Harmony",
    disclosureOffline = "Harmony runs open-weight AI privately on your phone — offline by default with zero cloud chat uploads or tracking.",
    disclosureConsents = "Optional features like Camera, Voice, and Web Research always ask for your permission first before use.",
    disclosureAccuracy = "AI answers can occasionally be inaccurate. Tap the Flag icon on any reply to report or hide it locally.",
    disclosureNonAffiliation = "Harmony is an independent open-source app and is not affiliated with or endorsed by Alibaba Cloud, Qwen, Qualcomm, or Hugging Face.",
    privacyPolicyLabel = "Privacy Policy",
    continueLabel = "Continue",
    onboardingTitle = "Harmony v4 Setup",
    onboardingSubtitle = "Download Harmony V8 Core once to chat offline with Vision, Nuqta Arabic/Uthmani OCR, Canonical Quran verification & bilingual speed boost. Add optional Voice (~1.3 GiB) or Image Generation (~6.2 GiB) anytime.",
    qualityRecommendedTitle = "10 GB Memory · Default",
    qualityRecommendedBadge = "Recommended · Fastest",
    qualityRecommendedMetric = "95.49% full-model match",
    qualityRecommendedSubtitle = "Downloads ~2× faster and saves 10.6 GB of storage with nearly identical intelligence.",
    qualityStudioTitle = "20 GB Max-Precision (Optional)",
    qualityStudioBadge = "Power User",
    qualityStudioMetric = "96.02% match (+0.53% higher)",
    qualityStudioSubtitle = "Optional 20 GB Max-Precision pack gives +0.53% higher full-model match (96.02% vs 95.49%) for +10.6 GB extra storage.",
    onboardingReassuranceNote = "Optional 20 GB Max-Precision pack adds +0.53% full-model match (96.02% vs 95.49%) for +10.6 GB extra storage.",
    includedAutomaticallyLabel = "Built-in from Day 1",
    includedCoreAiChip = "Core AI (Qwen4-35B)",
    includedVisionChip = "Vision (Camera & Photos)",
    includedVoiceChip = "Full-Duplex Voice",
    includedFastBoostChip = "DFlash2 + Reflex & OCR Pro",
    wifiOnlyLabel = "Download over Wi-Fi only",
    downloadAndStartCta = "Download Qwen4 (~21 GB)",
    downloadAndStart21GbCta = "Download Qwen4 (~21 GB)",
    downloadAndStart32GbCta = "Download & Start (~32 GB)",
    tryPreviewFirstCta = "Preview demo first",
    advancedSetupLabel = "Advanced setup",
    networkWifiConnected21Gb = "Downloads ~21 GB · Wi-Fi connected (recommended)",
    networkCellularWarning21Gb = "Downloads ~21 GB — You are not on Wi-Fi. Connect to Wi-Fi to avoid mobile data charges.",
    networkOfflineNotice21Gb = "No internet connection — connect to Wi-Fi to download Harmony AI (~21 GB).",
    mobileDataDialogBody = "You are currently on mobile data. Downloading this model may use a large portion of your data plan or incur carrier charges. We strongly recommend connecting to Wi-Fi first.",
    mobileDataWaitForWifiBtn = "Wait for Wi-Fi",
    mobileDataProceedAnywayBtn = "Download on Mobile Data",
    offlineDownloadBlockedToast = "No internet connection — connect to Wi-Fi to download Harmony AI.",
    hwRamRequiredTitle = "8 GB RAM Required",
    hwRamRequiredBodyFallback = "Harmony's full offline AI needs at least 8 GB of RAM to run smoothly without closing unexpectedly. You can explore every feature right now in the interactive demo, or load a smaller custom model.",
    hwTryInteractiveDemoCta = "Try Interactive Demo",
    hwLoadSmallerCustomModelLink = "Load a smaller custom model",
    hwCpuSlowNoticeTitle = "Snapdragon AI Chip Recommended",
    hwCpuSlowNoticeBody = "A supported Snapdragon 8 Elite (including Gen 5, Gen 6 & Extreme) or 8 Gen 5 AI chip is required for accelerated local 35B chat. Preview the interactive demo, Waraqa OCR, or a Custom HTTPS endpoint before downloading Harmony V8 Core (optional Voice ~1.3 GiB, optional Image Generation ~6.2 GiB).",
    hwCpuSlowDialogTitle = "Download Harmony V8 Core?",
    hwCpuSlowDialogBody = "Without a supported Snapdragon AI accelerator, local 35B chat is not accelerated on this device (try the interactive demo, Waraqa OCR, or a Custom HTTPS endpoint instead). Continue downloading Harmony V8 Core?",
    hwCpuSlowProceedAnywayBtn = "Download Anyway",
    consentCameraTitle = FeatureConsentType.CAMERA.title,
    consentCameraBody = FeatureConsentType.CAMERA.disclosure,
    consentCameraConfirm = FeatureConsentType.CAMERA.positiveLabel,
    consentVoiceTitle = FeatureConsentType.VOICE.title,
    consentVoiceBody = FeatureConsentType.VOICE.disclosure,
    consentVoiceConfirm = FeatureConsentType.VOICE.positiveLabel,
    consentWebTitle = FeatureConsentType.WEB_RESEARCH.title,
    consentWebBody = FeatureConsentType.WEB_RESEARCH.disclosure,
    consentWebConfirm = FeatureConsentType.WEB_RESEARCH.positiveLabel,
    consentNotNow = "Not now",
    consentStayOffline = "Stay Offline",
    liveVoiceTitle = "Harmony Live",
    offlineBadge = "Offline",
    liveStatusTapToTalk = "Tap orb to talk",
    liveStatusPaused = "Paused · Tap orb to talk",
    liveStatusListening = "Listening…",
    liveStatusThinking = "Thinking…",
    liveStatusSpeaking = "Speaking… · Tap to interrupt",
    liveEmptyHint = "Ask anything hands-free, or tap the camera to ask about what you see.",
    liveCaptionsDesc = "Live captions",
    livePreviewCardSubtitle = "Live Web Preview · Tap to run offline",
    previewTabLabel = "Preview",
    codeTabLabel = "Code",
    sandboxMobileLabel = "Offline Sandbox · Mobile",
    sandboxDesktopLabel = "Offline Sandbox · Desktop 1024px",
    askQwenToFixLabel = "Ask Qwen4 to fix",
    openInBrowserLabel = "Open in Browser",
    copyLabel = "Copy",
    previewPillLabel = "Preview",
    appearanceTitle = "Appearance",
    themeSystem = "System",
    themeDark = "Dark",
    themeLight = "Light",
    languageTitle = "Language",
    languageSystem = "System",
    languageEnglish = "English",
    languageArabic = "العربية",
    generalSectionTitle = "General",
    keepReadyBgTitle = "Keep Ready in Background",
    keepReadyBgSubtitle = "Faster replies, uses more memory",
    exportCurrentChat = "Export Current Chat",
    personalizeSectionTitle = "Personalize Harmony",
    personalizeSectionSubtitle = "Shape tone, instructions, and offline voice speed — stored locally only",
    responseStyleLabel = "Response Style",
    customInstructionsTitle = "About You & Instructions",
    customInstructionsPlaceholder = "e.g., Reply in Arabic when I write in Arabic; keep answers practical",
    voiceSpeedLabel = "Voice Speed",
    memory = MemoryStrings(
        sectionTitle = "Memory & Rules",
        sectionSubtitle = "Saved privately on your phone — never uploaded or sent to web search",
        enabledTitle = "Remember my preferences",
        enabledSubtitle = "Use your saved rules and helpful context across chats",
        autoLearnTitle = "Learn from my corrections",
        autoLearnSubtitle = "Automatically save preferences when you correct Harmony (idle only)",
        tabAll = "All",
        tabRules = "Rules",
        tabPreferences = "Preferences",
        tabAboutMe = "About Me",
        tabLearned = "Learned",
        addBtn = "Add",
        exportJsonBtn = "Export JSON",
        clearAllBtn = "Clear All Memories",
        clearAllTitle = "Clear all saved memories?",
        clearAllBody = "This removes all saved rules, preferences, and learned items from your phone. Your chat history stays untouched.",
        emptyHint = "No saved rules or preferences yet. Tell Harmony \"remember that…\" in chat or tap Add.",
        addDialogTitle = "Add Memory or Rule",
        editDialogTitle = "Edit Memory or Rule",
        contentPlaceholder = "e.g., Keep answers concise and use SAR for prices",
        pinRuleLabel = "Pin as always-on rule",
        savedSnackbar = "Saved to Memory",
        updatedSnackbar = "Updated in Memory",
        removedSnackbar = "Removed from Memory",
        exportedToast = "Memories copied as JSON",
        tempChatToggleDesc = "Temporary chat",
        tempChatActiveBanner = "Temporary Chat · Nothing saved or recalled",
        tempChatTag = "Temporary",
    ),
    files = FileReaderStrings(
        attachFileTitle = "Attach File",
        attachFileSubtitle = "PDF, Markdown, HTML, Word, Excel, PowerPoint, EPUB & code",
        readingFilePrefix = "Reading",
        composerFilePlaceholder = "Ask anything about this file…",
        quickChipSummarize = "Summarize",
        quickChipKeyPoints = "Key points",
        quickChipTranslate = "Translate",
        removeFileDesc = "Remove file",
        artifactTapToPreview = "Tap to preview",
        artifactBuildingPrefix = "Building",
        artifactSaveLabel = "Save",
        artifactShareLabel = "Share",
        artifactSavedPrefix = "Saved",
        artifactCopiedToast = "Copied to clipboard",
        officeDocReadyLabel = "Office Document Ready",
        officeDocShareBtn = "Share",
        officeDocSaveFolderBtn = "Save to Folder",
        officeDocShareFailedToast = "Unable to share Office document",
    ),
    voicePrivacy = VoicePrivacyStrings(
        offlinePackNeededTitle = "Offline Speech Pack Needed",
        offlinePackNeededBody = "To keep your voice 100% private on this device, Harmony needs Android's offline speech pack for this language. Download it now or manage offline packs in Android Settings.",
        offlinePackDownloadingBody = "Android is currently downloading the offline speech pack for this language in the background. Check again shortly or open Android Settings to view progress.",
        offlinePackUnverifiableBody = "Harmony could not verify an installed offline speech pack for this language on this device. Open Android Speech Settings to install an offline language pack so voice stays 100% on-device.",
        downloadOfflinePackBtn = "Download Offline Pack",
        openSpeechSettingsBtn = "Open Offline Speech Settings",
        recheckPackBtn = "Check Again",
        useSystemSpeechOptionBtn = "Use System Speech Servers Instead…",
        systemConsentTitle = "Allow System Speech Servers?",
        systemConsentBody = "Without an offline speech pack, Android's system speech provider (such as Google or your device maker) may send your voice audio to its servers for transcription. Your AI replies and chat history still stay 100% local on your phone. You can revoke this anytime in Settings.",
        systemConsentConfirmBtn = "I Consent — Allow System Speech",
        stayOfflineOnlyBtn = "Stay Offline Only",
        incognitoBlockedTitle = "Offline Speech Pack Required in Temporary Chat",
        incognitoBlockedBody = "Temporary / Incognito chats strictly block system speech servers so your voice never leaves this device. Download the offline speech pack for this language to use voice in Temporary Chat.",
        downloadingProgressPrefix = "Downloading offline speech pack",
        downloadScheduledToast = "Offline speech pack download scheduled — tap voice again once finished",
        downloadCompleteToast = "Offline speech pack ready — voice stays 100% on-device",
        downloadFallbackSettingsToast = "Opening Android Speech Settings to install offline pack",
        settingsUnavailableToast = "Could not open Android Speech Settings on this device",
        systemSpeechBanner = "System speech · AI replies stay 100% local",
        speechErrorOfflineHint = "Offline voice recognition could not complete. Make sure your offline speech pack is installed or open Speech Settings.",
        settingsAllowSystemFallbackTitle = "Allow System Speech Fallback",
        settingsAllowSystemFallbackSubtitle = "Permit Android's system speech provider when an offline pack is missing (always blocked in Temporary Chat)",
        settingsManageOfflinePacksBtn = "Manage Offline Speech Packs",
    ),
    imageGen = ImageGenStrings(
        phaseDraftingScene = "Drafting scene…",
        phasePreparingEngine = "Preparing image engine…",
        phaseCreatingImagePrefix = "Creating image",
        phaseReviewingDetails = "Reviewing details…",
        phaseRetryingImage = "Refining details…",
        aiGeneratedBadge = "AI-generated locally",
        saveToGalleryLabel = "Save",
        savedToGalleryToast = "Saved to Pictures/Harmony",
        saveGalleryFailedToast = "Could not save image to Gallery",
        editFixLabel = "Edit / Fix",
        reportImageLabel = "Report",
        reportImageDialogTitle = "Report Generated Image",
        imageHiddenLocallyPrefix = "Image hidden locally",
        thermalCooldownNotice = "Your phone is warm right now — let it cool down briefly before creating another image.",
        safetyBlockedOutputNotice = "The generated image was hidden by Harmony's on-device safety review.",
        installPackCardTitle = "On-Device Image Pack Needed",
        installPackCardBody = "Install the optional Harmony Image Generation pack (FLUX.2-klein-4B · Mixed SVD · Apache-2.0) to create and edit photorealistic images 100% locally — zero cloud uploads.",
        installPackWifiHint = "Recommended over Wi-Fi (~6.2 GiB, SHA-256 verified)",
        downloadImagePackBtn = "Open Models to Download",
        importByomImagePackBtn = "Import Local .q4img (BYOM)",
        editPinnedToast = "Pinned image for editing — describe the changes you want",
        onboardingImagePackTitle = "Harmony Image Studio",
        onboardingImagePackBadge = "Built-In",
        onboardingImagePackSubtitle = "Built-in from Day 1 — create & edit photorealistic images 100% locally on your phone.",
        onboardingImagePackSelectedHint = "Built-in from Day 1 — create & edit images 100% locally on your phone.",
        modelsImageStudioSectionTitle = "Harmony Image Studio",
        modelsImageStudioInstalledBadge = "Installed · Offline",
        modelsImageStudioInstallBtnPrefix = "Download Image Studio",
        modelsImageStudioPendingNotice = "Official Image Studio weights unlock automatically when published in manifest.json — or import a local .q4img pack below.",
        fastModeTitle = "FLUX.2-klein-4B · Flagship",
        fastModeSubtitle = "FLUX.2-klein-4B · 4 steps · Mixed SVD · Apache-2.0",
        studioMaxModeTitle = "Ming-Image-0.2-Design · Legacy Compat",
        studioMaxModeSubtitle = "Legacy v3 local compatibility pack · MIT",
        packStatusActive = "Active",
        packActionTapToUse = "Tap to Use",
        packActionRemove = "Remove",
        morePacksExpanderTitle = "More Packs & Custom Import",
        composerModeFast = "FLUX.2-klein",
        composerModeStudioMax = "Ming (Legacy)",
        insufficientStorageForPackNotice = "Not enough free storage for this image pack — free up space and retry.",
        thermalDowngradeToFastNotice = "Device is warm — keeping full-quality FP8 generation safely paced.",
        ram12Vs16TransparencyNote = "12 GB vs 16 GB phones: Exact same full-quality FP8 model and identical output quality on both. 16 GB keeps blocks in RAM for peak speed; 12 GB streams the exact same blocks safely from UFS storage (slightly slower, zero quality downgrade).",
        arabicTypographyToggleTitle = "True Arabic Letters & Numbers (HarfBuzz)",
        arabicTypographyToggleSubtitle = "Automatically renders clean surfaces and composites 100%-legible connected RTL Arabic script & numerals with matched scene lighting.",
        arabicTypographyChipLabel = "Arabic Text",
        arabicTypographyDialogTitle = "Adjust Arabic Typography",
        arabicTypographyTextFieldLabel = "Arabic text & numbers",
        arabicTypographyPresetLabel = "Surface Style",
        arabicTypographyPositionLabel = "Nudge Position",
        arabicTypographyApplyBtn = "Apply Typography",
        arabicTypographyAppliedToast = "Updated Arabic typography",
        presetHighwaySign = "Highway Sign",
        presetWoodCafe = "Wood Café",
        presetEnamelStreet = "Enamel Street",
        presetModernPoster = "Modern Poster",
        presetBookCover = "Book Cover",
        presetNeonSign = "Neon Sign",
        presetClassicNaskh = "Classic Naskh",
        mingPromptEnhanceTitle = "Prompt Enhance (Qwen4)",
        mingPromptEnhanceSubtitle = "Expands short prompts into structured Image Generation layout instructions for FLUX.2 using on-device Qwen4 before rendering (falls back gracefully if Qwen4 is stopped).",
        transparentRgbaTitle = "Transparent PNG (RGBA)",
        transparentRgbaSubtitle = "Generates isolated 4-channel transparent RGBA cutouts for local Image Generation (FLUX.2 and compatible local packs).",
    ),
    mcp = McpStrings(
        sectionTitle = "MCP Servers (PC Control & Tools)",
        sectionSubtitle = "Connect harmony_mcp or custom Streamable HTTP MCP servers with risk-tier approval firewall.",
        pcPresetTitle = "Quick Connect Device (@pc · @mac · @server)",
        pcPresetSubtitle = "1-click presets for Windows/Linux (@pc via gemini-pc-mcp), Mac (@mac), or Server (@server) on :8765/mcp — or add any custom @handle.",
        pcPresetHostLabel = "Host / LAN IP / Tailscale (or 127.0.0.1)",
        pcPresetConnectBtn = "Add Preset",
        serverHandleLabel = "Short @handle",
        serverHandleHint = "e.g., @notes, @home, @git",
        addCustomBtn = "Add Custom @handle MCP",
        addCustomDialogTitle = "Add Custom MCP Server",
        serverNameLabel = "Server Name",
        endpointUrlLabel = "Streamable HTTP URL (/mcp)",
        authModeLabel = "Authentication",
        authNoneLabel = "No Auth",
        authBearerLabel = "Bearer",
        authOauthPinLabel = "OAuth + PIN",
        bearerTokenLabel = "Bearer Token",
        pairingPinLabel = "6-Digit Pairing PIN",
        pairWithPinBtn = "Pair PIN",
        policyProfileLabel = "Policy Profile",
        policyReadOnlyLabel = "Read-Only",
        policyBalancedLabel = "Balanced",
        policyFullLabel = "Full",
        discoverToolsBtn = "Discover Tools",
        toolsBadgeSuffix = "tools",
        pairedBadge = "Paired",
        noServersHint = "No MCP servers added yet. Tap Add Windows PC Preset or Add Custom MCP above.",
        approvalTitle = "Approve MCP Tool Action?",
        approvalServerLabel = "Server",
        approvalToolLabel = "Tool",
        approvalRiskLabel = "Risk Tier",
        approvalArgsLabel = "Arguments (redacted)",
        approvalAllowOnceBtn = "Allow Once",
        approvalAlwaysAllowBtn = "Always Allow",
        approvalDenyBtn = "Deny",
        riskDestructiveLabel = "Destructive / Control",
        riskWriteLabel = "Write Action",
        riskReadOnlyLabel = "Read-Only",
    ),
    multiAgent = MultiAgentStrings(
        panelTitle = "Parallel Agents",
        activeAgentsPillSuffix = "active agent(s)",
        stopAllBtn = "Stop All",
        stopTaskBtn = "Stop",
        laneTier0Label = "Tier-0",
        laneQwen4Label = "Qwen4",
        laneMediaOcrLabel = "Media/OCR",
        laneRemoteMcpLabel = "MCP",
        laneWebCuaLabel = "Web CUA",
        statusQueued = "Queued",
        statusRunning = "Running",
        statusWaitingDependency = "Waiting",
        statusWaitingApproval = "Needs Approval",
        statusPausedLocked = "Paused (Locked)",
        statusPausedResumable = "Saved · Ready to Resume",
        statusReconcileRequired = "Inspect Required",
        statusCompleted = "Done",
        statusFailed = "Failed",
        statusCancelled = "Stopped",
        reconcileWarningPrefix = "Side-effecting action interrupted — inspect before retrying",
        reconcileMarkDoneBtn = "Mark Done",
        webApprovalTitle = "Approve Web Action?",
        webApprovalApproveBtn = "Approve",
        webApprovalDenyBtn = "Deny",
        resumeBannerPrefix = "Continue where you left off",
        resumeSavedAgentsSuffix = "saved agent(s)",
        resumeContinueBtn = "Continue",
        recoverySettingTitle = "Auto-save & resume agents across restarts and low battery",
        recoverySettingSubtitle = "On by default so work isn't lost if the app restarts or battery runs out. Turn off for RAM-only privacy mode (immediately wipes saved agent history). Incognito never saves to disk.",
        recoveryDisabledPurgedToast = "Agent recovery disabled — saved agent history wiped",
    ),
    studio = CreativeStudioStrings(
        entryTitle = "Creative Studio (PPTX & Live Code)",
        entrySubtitle = "Slide → Editable PowerPoint (.pptx) & Picture → Responsive HTML/CSS/JS offline",
        studioTitle = "Creative Studio",
        studioSubtitle = "100% offline slide reconstruction & visual-first web UI studio",
        tabSlideToPptx = "Slide → PPTX",
        tabPictureToCode = "Picture → Code",
        slideToPptxTitle = "Slide → Editable PowerPoint (.pptx)",
        slideToPptxSubtitle = "Extracts editable Arabic RTL & English text, native shapes, tight artwork crops, and a clean text-free background.",
        pickSlideImageBtn = "Pick Slide Image or Screenshot",
        exportPptxBtn = "Share / Open .pptx",
        pictureToCodeTitle = "Picture → Live Code (HTML/CSS/JS)",
        pictureToCodeSubtitle = "Crops real visual assets into assets/*.png and compiles responsive EN/Arabic RTL HTML5 + CSS + JS with live preview.",
        visualFirstToggleTitle = "Visual-First Prompt → Code",
        visualFirstToggleSubtitle = "Plan visual direction via Ming-Image before generating responsive web code.",
        briefInputLabel = "Optional brief or app description",
        pickUiScreenshotBtn = "Pick Screenshot or Sketch",
        generateVisualFirstBtn = "Generate Visual-First Web UI",
        copyCodeBtn = "Copy HTML",
        copiedCodeToast = "Copied HTML code",
        exportZipBtn = "Export .zip",
        saveToWorkspaceBtn = "Save to Workspace",
        processingLabel = "Building offline…",
    ),
    audioWorkflow = AudioAndWorkflowStrings(
        importAudioNoteTitle = "Import Audio / Voice Note (Offline EN/AR)",
        importAudioNoteSubtitle = "Transcribe Arabic, English & mixed voice notes offline via Cohere Transcribe 2.0 (zero mic permissions)",
        neuralVoiceTitle = "Neural Voice (Supertonic-3 · 44.1 kHz)",
        neuralVoiceSubtitle = "Speak replies offline via Supertonic-3 Q8 44.1 kHz flow-matching TTS (also supports legacy Audar-TTS / SILMA BYOM or Android TTS)",
        neuralVoicePackReadyBadge = "Neural 44.1 kHz Ready",
        neuralVoiceFallbackBadge = "System TTS Fallback",
        workflowsCardTitle = "Cross-Device Workflows (Phone ↔ PC/Mac)",
        workflowsCardSubtitle = "Multi-step resumable workflows across your phone and paired harmony_mcp desktop — always confirms before writing to your computer",
        wfScanToPcTitle = "Scan & Send to PC",
        wfScanToPcDesc = "Nuqta/Waraqa OCR → Qwen4 bilingual summary → Push Markdown/Slides to paired PC/Mac",
        wfVoiceToActionsTitle = "Voice Note to Action Plan",
        wfVoiceToActionsDesc = "Offline Cohere Transcribe 2.0 → Structured EN/AR action tasks → Push to PC or local Notes",
        wfResearchToDesktopTitle = "Deep Local Research → Desktop Brief",
        wfResearchToDesktopDesc = "Local Qwen4 synthesis → Formatted executive report pushed to paired PC/Mac",
        wfRunBtn = "Run",
        wfConfirmPushTitle = "Confirm Remote Write to Desktop",
        wfConfirmPushBodyPrefix = "Harmony prepared the output below and is ready to push it to",
        wfConfirmPushBtn = "Confirm & Push",
        wfKeepLocalBtn = "Keep Local Only",
        mcpQuickSetupTitle = "Companion harmony_mcp v1.1.0 Quick Setup",
        mcpQuickSetupSubtitle = "Download prebuilt Windows, macOS, or Linux binary from github.com/midhatn/harmony_mcp/releases and run:",
        mcpCopyCmdToastPrefix = "Copied command for",
        fullDuplexBadge = "Full-Duplex Barge-In",
        hardwareAecBadge = "HW AEC",
        voiceQualityLabel = "Neural Voice Quality",
        voiceQualityConversational = "Conversational (5-step)",
        voiceQualityStudio = "Studio (8-step)",
        liveTapToInterruptOrSend = "Speak anytime to interrupt • Tap orb to send/interrupt",
        fullDuplexFallbackNotice = "Tap-to-talk mode (on-device mic declined)",
        voiceBundleSectionTitle = "Offline Voice Pack (~1.3 GiB)",
        voiceBundleSectionSubtitle = "100% offline Full-Duplex bilingual Voice Pack (Cohere Transcribe 2.0 2B ASR + Supertonic-3 Q8 44.1 kHz TTS + Smart Turn v3.2; unmaps immediately on close -> 0 MB idle RAM).",
        voiceEarsLabel = "Voice Ears: Cohere Transcribe 2.0 (2B · 1.19 GiB)",
        voiceEarsDetail = "Apache-2.0 · 14 languages (AR + EN) · Q4 encoder + Q8 decoder",
        voiceMouthLabel = "Voice Mouth: Supertonic-3 Q8 (44.1 kHz · 103 MiB)",
        voiceMouthDetail = "BigScience Open RAIL-M 1.0 (Attachment A) · 44.1 kHz flow-matching TTS · paired with Smart Turn v3.2 (BSD-2-Clause)",
        voiceBundleInstalledBadge = "Installed",
        voiceBundleOptionalBadge = "Optional",
        audioNoteVerbatimTitle = "Verbatim Voice-Note Transcription",
        audioNoteVerbatimSubtitle = "Preserve filler words (\"uh\", \"um\") & pauses for interviews; Live Voice stays clean for sharper Qwen4 prompts.",
        voicePresetLabel = "Voice Persona (6 Built-In Synthetic Voices)",
        voicePresetSyntheticCaption = "Built-in interpolated synthetic non-real voices only (zero real-person cloning or impersonation).",
        aboutModelLicensesTitle = "Open-Source & Open-Weight Model Attributions",
        aboutVoiceLicensesBody = "• Qwen4-35B-A3B & Qwen3-4B (Qwen Team): Apache-2.0.\n• FLUX.2-klein-4B (Black Forest Labs): Apache-2.0.\n• Cohere Transcribe 2.0 (CohereLabs): Apache-2.0.\n• Supertonic-3 (Supertone Inc.): BigScience Open RAIL-M 1.0 (Attachment A use-based restrictions apply; bundled in assets/licenses/BIGSCIENCE_OPEN_RAIL_M.txt).\n• Smart Turn v3.2 (Daily / pipecat-ai): BSD-2-Clause.\n• Nuqta-Arabic-OCR-0.8B & Waraqa OCR: Apache-2.0.\n• Tanzil Uthmani Quran Text (tanzil.net): CC BY 3.0 (100% verbatim).\n• Classical Arabic Prosody (ieasybooks/poetry-kitab): MIT.\n• Live Arabic Auto-Tashkeel (iEasyBooks / Tashkeel Kitab, derived from Kitab / Scheherazade New): MIT + SIL OFL 1.1 (bundled in assets/licenses/SIL_OFL_1_1.txt).\n• Legacy BYOM Voice Compat — Audar-TTS-V1-Flash: AudarAI Open License v1.0 (bundled in assets/licenses/AUDARAI_OPEN_LICENSE_1_0.txt).\n• Founding Community Auditor — Hashem Alamoudi (@abualhesh): 28 security, concurrency, DSP, JNI & quantization audit issues across harmony-hexagon-v81 & harmony-android (see CONTRIBUTORS.md).",
        openAudarLicenseBtn = "AudarAI Open License v1.0",
    ),
    webResearchSectionTitle = "Web Research",
    webResearchSectionSubtitle = "100% free, zero-key, instant out of the box — strictly opt-in",
    webResearchToggleTitle = "Web Research (DuckDuckGo + Wikipedia · Free)",
    webResearchToggleSubtitle = "Search the live web when you tap Search, Deep Research, or Read Link — zero accounts",
    smartPageReaderTitle = "Smart Page Reader (for modern JS websites · Free)",
    smartPageReaderSubtitle = "Reads modern JavaScript pages as clean Markdown automatically — free, no account needed.",
    advancedSearchProvidersTitle = "Advanced Search Providers (Optional)",
    advancedSearchProvidersSubtitle = "BYO self-hosted SearXNG URL or optional Tavily key",
    searchProviderLabel = "Search Provider",
    providerAutoLabel = "Auto (Recommended)",
    providerSearxngLabel = "SearXNG (Free)",
    providerTavilyLabel = "Tavily",
    providerDuckDuckGoLabel = "DuckDuckGo",
    searxngUrlTitle = "Self-Hosted SearXNG URL (100% Free)",
    searxngUrlHelper = "Optional custom SearXNG instance URL with JSON enabled (e.g., https://search.example.org)",
    tavilyApiKeyTitle = "Tavily API Key (Optional)",
    tavilyApiKeyHelper = "Optional free key from tavily.com for agentic AI search & Serial Agents — stored hardware-encrypted on device, auto-falls back to DuckDuckGo.",
    tavilyKeySavedPrefix = "Saved securely:",
    clearLabel = "Clear",
    tavilyDepthTitle = "Deep Research Depth",
    tavilyDepthBasic = "Basic (1 credit)",
    tavilyDepthAdvanced = "Advanced (2 credits)",
    serialTeamWebTitle = "Allow Serial Agents (/team) to search web",
    serialTeamWebSubtitle = "Grounds Planner & Critic with live citations while preserving offline NPU prefix cache",
    serialTeamWebNeedsConsent = "Stays 100% offline until Web Research consent is enabled",
    privacyLegalTitle = "Privacy, Permissions & Legal",
    privacyLegalSubtitle = "Zero accounts, zero analytics, zero background camera or microphone access.",
    openPrivacyPolicyBtn = "Open Privacy Policy",
    resetConsentsBtn = "Reset Feature Consents",
    clearAllDataBtn = "Clear All Local Chats & Media",
    clearAllDialogTitle = "Clear all local chats & media?",
    clearAllDialogBody = "This permanently deletes all saved chat history, memories, full-text search indexes, agent tasks, flag reports, MCP audit logs, and cached media stored locally on your phone. Downloaded AI model weights are kept untouched.",
    deleteAllConfirm = "Delete All",
    devEngineToolsTitle = "Developer & Engine Tools",
    devEngineToolsSubtitle = "Live telemetry HUD, photo detail, Wave 12–15 accelerators, local OpenAI API & diagnostics",
    modelsReadyHeadline = "Qwen4 is ready offline",
    modelsSetupHeadline = "Download models to chat offline",
    knowledgeMemoryTitle = "Knowledge Memory (10 GB vs 20 GB)",
    knowledgeMemoryActiveBadge = "Active",
    knowledgeMemorySwitchActive = "Switch Active",
    knowledgeMemoryAdd20Gb = "Add 20 GB Max Quality (+0.53%)",
    knowledgeMemoryAdd10Gb = "Add 10 GB Compact",
    knowledgeMemoryDeleteInactive = "Remove",
    coreComponentsTitle = "Core Components",
    advancedByomTitle = "Advanced & Custom Models (BYOM)",
    advancedByomSubtitle = "Import local files, load custom packs, verify integrity & clear caches",
)

val ArabicStrings = AppStrings(
    isArabic = true,
    brandName = "هارموني",
    menuDesc = "فتح المحادثات",
    newChatDesc = "محادثة جديدة",
    previewTag = "معاينة",
    remoteTag = "خارجي",
    answerStyleTitle = "أسلوب الإجابة",
    styleInstantTitle = "فوري",
    styleInstantSubtitle = "إجابات سريعة ومباشرة",
    styleBalancedTitle = "متوازن",
    styleBalancedSubtitle = "يفكر بعمق قبل الإجابة",
    styleDeepTitle = "تفكير عميق",
    styleDeepSubtitle = "الأفضل للرياضيات والبرمجة والتحليل المعقد",
    swiftModeTitle = "وضع Swift",
    swiftModeSubtitle = "ردود أسرع وأكثر دقة",
    swiftModeAdd = "إضافة (1 GB)",
    privateOfflineFooter = "خصوصية 100% · يعمل بالكامل بدون إنترنت على جهازك",
    engineDevSettingsLink = "إعدادات المحرك والمطورين",
    compactMemoryTitle = "ضغط ذاكرة المحادثة",
    compactMemorySubtitle = "تلخيص الرسائل السابقة في مكانها دون مسح المحادثة",
    compactingLabel = "جاري الضغط…",
    emptyHeroTitle = "كيف يمكنني مساعدتك؟",
    emptyHeroSubtitleOffline = "ذكاء خاص · يعمل بالكامل بدون إنترنت",
    emptyHeroSubtitlePreview = "معاينة تفاعلية بدون إنترنت · دون تحميل",
    emptyHeroSubtitleRemote = "متصل بخادم HTTPS المخصص لديك",
    starterSnapTitle = "صوّر واسأل",
    starterSnapSubtitle = "وجّه الكاميرا نحو لافتة أو قائمة أو عنصر",
    starterPhotoTitle = "اسأل عن صورة",
    starterPhotoSubtitle = "اختر صورة من معرض هاتفك",
    starterWriteTitle = "ساعدني في الكتابة",
    starterWriteSubtitle = "صياغة رسالة أو بريد أو خطة عمل",
    starterWritePrefix = "ساعدني في كتابة ",
    starterExplainTitle = "اشرح ببساطة",
    starterExplainSubtitle = "تبسيط أي موضوع معقد بوضوح",
    starterExplainPrefix = "اشرح ببساطة: ",
    composerPlaceholder = "اسأل عن أي شيء…",
    composerPhotoPlaceholder = "اسأل عن هذه الصورة…",
    quickChipWhatIsThis = "ما هذا؟",
    quickChipReadTranslate = "اقرأ وترجم",
    quickChipExplain = "اشرح",
    quickChipExtractArabicOcr = "استخراج النص العربي (ورقة)",
    waraqaOcrRunningLabel = "جاري قراءة النص العربي دون إنترنت (ورقة)…",
    waraqaOcrResultTitle = "النص العربي المستخرج (ورقة)",
    waraqaOcrCopyBtn = "نسخ",
    waraqaOcrShareBtn = "مشاركة",
    waraqaOcrAttachBtn = "إرفاق للمحادثة",
    waraqaOcrCopiedToast = "تم نسخ النص العربي المستخرج",
    waraqaOcrAttachedToast = "تم إرفاق النص العربي المستخرج لـ Qwen4",
    waraqaOcrEmptyToast = "لم يتم العثور على نص عربي مقروء في هذه الصورة",
    waraqaOcrUnavailableToast = "محرك ورقة للتعرف الضوئي غير مضمّن في هذه النسخة",
    hybridVisionOcrTitle = "دمج الرؤية مع ورقة للقراءة العربية",
    hybridVisionOcrSubtitle = "يعزّز صور النصوص العربية تلقائياً بقراءة ورقة دون إنترنت مع رؤية Qwen4 (يتخطى الصور غير العربية تلقائياً).",
    addToMessageTitle = "إضافة إلى الرسالة",
    attachCameraTitle = "التقاط صورة",
    attachCameraSubtitle = "صوّر لافتة أو قائمة طعام أو مستند",
    attachLibraryTitle = "مكتبة الصور",
    attachLibrarySubtitle = "اختر صورة من جهازك",
    attachVideoTitle = "فيديو",
    attachVideoSubtitle = "تحليل مقطع فيديو قصير",
    researchModesHeader = "أوضاع البحث والوكلاء",
    modeWebSearchTitle = "بحث الويب",
    modeWebSearchSubtitle = "ابحث في الويب مع مصادر موثّقة",
    modeDeepResearchTitle = "بحث عميق",
    modeDeepResearchSubtitle = "تقرير بحثي متعدد الخطوات مع مراجع",
    modeAgentTeamTitle = "فريق الوكلاء (بدون إنترنت)",
    modeAgentTeamSubtitle = "مخطط ← منفّذ ← مراجع مستقل بالتسلسل",
    readLinkLabel = "قراءة الرابط",
    readingLinkLabel = "سيتم قراءة",
    longChatWarning = "أصبحت هذه المحادثة طويلة",
    compactMemoryAction = "ضغط الذاكرة",
    newChatShort = "محادثة جديدة",
    loadEarlierMessages = "تحميل الرسائل السابقة",
    earlierCompactedDivider = "تم ضغط الرسائل السابقة · اضغط لعرض الملخص",
    compactedMemoryDialogTitle = "الذاكرة المضغوطة",
    closeLabel = "إغلاق",
    cancelLabel = "إلغاء",
    saveLabel = "حفظ",
    sendLabel = "إرسال",
    drawerTitle = "المحادثات",
    drawerNewChat = "محادثة جديدة",
    searchChatsPlaceholder = "بحث في المحادثات…",
    noSavedChats = "لا توجد محادثات محفوظة بعد.\nجميع محادثاتك تبقى خاصة على هاتفك.",
    bucketPinned = "مثبتة",
    bucketToday = "اليوم",
    bucketYesterday = "أمس",
    bucketLast7Days = "آخر 7 أيام",
    bucketOlder = "أقدم",
    pinLabel = "تثبيت",
    unpinLabel = "إلغاء التثبيت",
    renameLabel = "إعادة تسمية",
    renameDialogTitle = "إعادة تسمية المحادثة",
    deleteLabel = "حذف",
    deletedPrefix = "تم حذف",
    undoLabel = "تراجع",
    modelsAndStorageTitle = "النماذج والتخزين",
    modelsReadySubtitle = "جاهز · بدون إنترنت",
    modelsNeededSubtitle = "يتطلب التنزيل",
    settingsTitle = "الإعدادات",
    settingsSubtitle = "المظهر، اللغة، الأسلوب والأدوات",
    welcomeTitle = "مرحباً بك في هارموني",
    disclosureOffline = "يشغّل هارموني نماذج الذكاء الاصطناعي بخصوصية تامة على هاتفك — يعمل بدون إنترنت افتراضياً دون رفع محادثاتك أو تتبعك.",
    disclosureConsents = "الميزات الاختيارية مثل الكاميرا والصوت وبحث الويب تطلب موافقتك الواضحة أولاً قبل الاستخدام.",
    disclosureAccuracy = "قد تكون إجابات الذكاء الاصطناعي غير دقيقة أحياناً. اضغط على أيقونة الإبلاغ في أي رد لإخفائه محلياً.",
    disclosureNonAffiliation = "هارموني تطبيق مستقل مفتوح المصدر وليس تابعاً أو معتمداً من Alibaba Cloud أو Qwen أو Qualcomm أو Hugging Face.",
    privacyPolicyLabel = "سياسة الخصوصية",
    continueLabel = "متابعة",
    onboardingTitle = "إعداد هارموني v4",
    onboardingSubtitle = "حمّل نواة هارموني V8 مرة واحدة للمحادثة بدون إنترنت مع الرؤية وقارئ نقطة للمصحف والعربية والتحقق القرآني والمسرّع. أضف حزمة الصوت (\u2066~1.3 GiB\u2069) أو توليد الصور (\u2066~6.2 GiB\u2069) اختيارياً في أي وقت.",
    qualityRecommendedTitle = "ذاكرة \u206610 GB\u2069 · الافتراضية",
    qualityRecommendedBadge = "موصى به · الأسرع",
    qualityRecommendedMetric = "تطابق \u206695.49%\u2069 مع النموذج الكامل",
    qualityRecommendedSubtitle = "تحميل أسرع بمرتين ويوفر \u206610.6 GB\u2069 بنفس الذكاء تقريباً.",
    qualityStudioTitle = "ذاكرة \u206620 GB\u2069 عالية الدقة (اختياري)",
    qualityStudioBadge = "للمستخدمين المتقدمين",
    qualityStudioMetric = "تطابق \u206696.02%\u2069 · أعلى بـ \u2066+0.53%\u2069 فقط",
    qualityStudioSubtitle = "الحزمة الاختيارية \u206620 GB\u2069 تمنح تطابقاً أعلى بـ \u2066+0.53%\u2069 فقط (\u206696.02%\u2069 مقابل \u206695.49%\u2069) مقابل \u2066+10.6 GB\u2069 إضافية.",
    onboardingReassuranceNote = "الحزمة الاختيارية \u206620 GB\u2069 عالية الدقة تمنح تطابقاً أعلى بـ \u2066+0.53%\u2069 (\u206696.02%\u2069 مقابل \u206695.49%\u2069) مقابل \u2066+10.6 GB\u2069 إضافية.",
    includedAutomaticallyLabel = "مدمج من اليوم الأول",
    includedCoreAiChip = "الذكاء الأساسي (Qwen4-35B)",
    includedVisionChip = "الرؤية والكاميرا",
    includedVoiceChip = "الصوت التفاعلي المباشر",
    includedFastBoostChip = "التسريع الذكي + Reflex وورقة Pro",
    wifiOnlyLabel = "التحميل عبر Wi-Fi فقط",
    downloadAndStartCta = "تحميل Qwen4 (~21 GB)",
    downloadAndStart21GbCta = "تحميل Qwen4 (~21 GB)",
    downloadAndStart32GbCta = "تحميل والبدء (~32 GB)",
    tryPreviewFirstCta = "تجربة المعاينة أولاً",
    advancedSetupLabel = "إعدادات متقدمة",
    networkWifiConnected21Gb = "سيتم تحميل ~21 GB · متصل بشبكة Wi-Fi (موصى به)",
    networkCellularWarning21Gb = "سيتم تحميل ~21 GB — لست متصلاً بـ Wi-Fi. يُنصح بالاتصال بشبكة Wi-Fi لتجنب استهلاك بيانات الجوال.",
    networkOfflineNotice21Gb = "لا يوجد اتصال بالإنترنت — اتصل بشبكة Wi-Fi لتحميل ذكاء هارموني (~21 GB).",
    mobileDataDialogBody = "أنت متصل حالياً ببيانات الجوال. قد يستهلك تحميل هذا النموذج جزءاً كبيراً من باقتك أو يفرض رسوماً إضافية من مزود الخدمة. نوصي بشدة بالاتصال بشبكة Wi-Fi أولاً.",
    mobileDataWaitForWifiBtn = "الانتظار حتى Wi-Fi",
    mobileDataProceedAnywayBtn = "التحميل عبر بيانات الجوال",
    offlineDownloadBlockedToast = "لا يوجد اتصال بالإنترنت — اتصل بشبكة Wi-Fi لبدء التحميل.",
    hwRamRequiredTitle = "يتطلب ذاكرة 8 GB RAM",
    hwRamRequiredBodyFallback = "يحتاج الذكاء الاصطناعي الكامل في هارموني إلى 8 GB RAM على الأقل للعمل بسلاسة دون توقف مفاجئ. يمكنك استكشاف جميع الميزات فوراً في المعاينة التفاعلية، أو تحميل نموذج مخصص أصغر.",
    hwTryInteractiveDemoCta = "تجربة المعاينة التفاعلية",
    hwLoadSmallerCustomModelLink = "تحميل نموذج مخصص أصغر",
    hwCpuSlowNoticeTitle = "يُنصح بشريحة ذكاء Snapdragon",
    hwCpuSlowNoticeBody = "تتطلب محادثة \u206635B\u2069 المحلية السريعة شريحة \u2066Snapdragon 8 Elite\u2069 (بما فيها \u2066Gen 5\u2069 و\u2066Gen 6\u2069 و\u2066Extreme\u2069) أو \u20668 Gen 5\u2069. جرّب المعاينة التفاعلية أو قراءة ورقة أو خادم \u2066HTTPS\u2069 المخصص قبل تنزيل نواة هارموني \u2066V8\u2069 (حزمة الصوت \u2066~1.3 GiB\u2069 وتوليد الصور \u2066~6.2 GiB\u2069 اختياريان).",
    hwCpuSlowDialogTitle = "تنزيل نواة هارموني V8؟",
    hwCpuSlowDialogBody = "بدون مسرّع ذكاء \u2066Snapdragon\u2069 المدعوم، لن تتسارع محادثة \u206635B\u2069 المحلية على هذا الجهاز (جرّب المعاينة التفاعلية أو ورقة \u2066OCR\u2069 أو خادم \u2066HTTPS\u2069 المخصص). هل تريد المتابعة لتنزيل نواة هارموني \u2066V8\u2069؟",
    hwCpuSlowProceedAnywayBtn = "متابعة التنزيل",
    consentCameraTitle = "استخدام الكاميرا مع هارموني",
    consentCameraBody = "يفتح هارموني تطبيق الكاميرا في هاتفك لالتقاط صورة. تتم معالجة الصور بخصوصية تامة على جهازك ولا تُرفع لأي خادم، ولا يطلب التطبيق صلاحية الكاميرا في الخلفية.",
    consentCameraConfirm = "متابعة إلى الكاميرا",
    consentVoiceTitle = "استخدام الصوت مع هارموني",
    consentVoiceBody = "يعطي هارموني الأولوية لحزم التعرف على الكلام دون اتصال وتحويل النص إلى كلام محلياً لإبقاء صوتك خاصاً. عند غياب الحزمة دون اتصال يساعدك على تنزيلها ولن يستخدم خوادم الصوت للنظام دون موافقتك الصريحة (ويُحظر ذلك تماماً في المحادثة المؤقتة). جميع ردود الذكاء الاصطناعي تعمل محلياً 100%.",
    consentVoiceConfirm = "متابعة إلى الصوت",
    consentWebTitle = "تفعيل بحث الويب الاختياري؟",
    consentWebBody = "هارموني يعمل بدون إنترنت افتراضياً. عند تفعيل بحث الويب أو البحث العميق أو قراءة رابط، يُرسل استعلام البحث أو الرابط فقط عبر HTTPS إلى مزودي البحث العامين (DuckDuckGo أو Wikipedia أو خادمك المخصص) دون إرسال سجل محادثاتك.",
    consentWebConfirm = "السماح ببحث الويب",
    consentNotNow = "ليس الآن",
    consentStayOffline = "البقاء بدون إنترنت",
    liveVoiceTitle = "هارموني مباشر",
    offlineBadge = "بدون إنترنت",
    liveStatusTapToTalk = "اضغط على الدائرة للتحدث",
    liveStatusPaused = "متوقف مؤقتاً · اضغط على الدائرة للتحدث",
    liveStatusListening = "جاري الاستماع…",
    liveStatusThinking = "جاري التفكير…",
    liveStatusSpeaking = "جاري التحدث… · اضغط للمقاطعة",
    liveEmptyHint = "تحدث بحرية دون لمس، أو اضغط على الكاميرا لتسأل عما تراه أمامك.",
    liveCaptionsDesc = "الترجمة الفورية",
    livePreviewCardSubtitle = "معاينة مباشرة · اضغط للتشغيل بدون إنترنت",
    previewTabLabel = "معاينة",
    codeTabLabel = "الكود",
    sandboxMobileLabel = "بيئة معزولة بدون إنترنت · جوال",
    sandboxDesktopLabel = "بيئة معزولة بدون إنترنت · سطح المكتب",
    askQwenToFixLabel = "اطلب من Qwen4 الإصلاح",
    openInBrowserLabel = "فتح في المتصفح",
    copyLabel = "نسخ",
    previewPillLabel = "معاينة",
    appearanceTitle = "المظهر",
    themeSystem = "النظام",
    themeDark = "داكن",
    themeLight = "فاتح",
    languageTitle = "اللغة",
    languageSystem = "النظام",
    languageEnglish = "English",
    languageArabic = "العربية",
    generalSectionTitle = "عام",
    keepReadyBgTitle = "إبقاء المحرك جاهزاً في الخلفية",
    keepReadyBgSubtitle = "ردود أسرع مع استهلاك أكبر للذاكرة",
    exportCurrentChat = "تصدير المحادثة الحالية",
    personalizeSectionTitle = "تخصيص هارموني",
    personalizeSectionSubtitle = "خصّص الأسلوب والتعليمات وسرعة الصوت — تُحفظ محلياً فقط",
    responseStyleLabel = "أسلوب الرد",
    customInstructionsTitle = "نبذة عنك وتعليمات مخصصة",
    customInstructionsPlaceholder = "مثال: أجب بالعربية عندما أكتب بالعربية؛ اجعل الإجابات عملية ومختصرة",
    voiceSpeedLabel = "سرعة الصوت",
    memory = MemoryStrings(
        sectionTitle = "الذاكرة والقواعد",
        sectionSubtitle = "محفوظة بخصوصية على جهازك فقط — لا تُرفع أبداً ولا تُرسل لبحث الويب",
        enabledTitle = "تذكّر تفضيلاتي",
        enabledSubtitle = "استخدام قواعدك وسياقك المحفوظ عبر المحادثات",
        autoLearnTitle = "التعلّم من تصحيحاتي",
        autoLearnSubtitle = "حفظ تفضيلاتك تلقائياً عند تصحيح هارموني (أثناء الخمول فقط)",
        tabAll = "الكل",
        tabRules = "القواعد",
        tabPreferences = "التفضيلات",
        tabAboutMe = "عنّي",
        tabLearned = "مُتعلَّم",
        addBtn = "إضافة",
        exportJsonBtn = "تصدير JSON",
        clearAllBtn = "مسح الذاكرة",
        clearAllTitle = "مسح جميع الذكريات المحفوظة؟",
        clearAllBody = "سيؤدي هذا إلى حذف جميع القواعد والتفضيلات والعناصر المتعلَّمة من جهازك، مع إبقاء سجل المحادثات دون تغيير.",
        emptyHint = "لا توجد قواعد أو تفضيلات محفوظة بعد. قل لهارموني «تذكّر أن…» في المحادثة أو اضغط إضافة.",
        addDialogTitle = "إضافة ذاكرة أو قاعدة",
        editDialogTitle = "تعديل الذاكرة أو القاعدة",
        contentPlaceholder = "مثال: اجعل الردود مختصرة واستخدم الريال السعودي (SAR)",
        pinRuleLabel = "تثبيت كقاعدة دائمة",
        savedSnackbar = "تم الحفظ في الذاكرة",
        updatedSnackbar = "تم تحديث الذاكرة",
        removedSnackbar = "تم الحذف من الذاكرة",
        exportedToast = "تم نسخ الذاكرة بصيغة JSON",
        tempChatToggleDesc = "محادثة مؤقتة",
        tempChatActiveBanner = "محادثة مؤقتة · لا يُحفظ شيء ولا تُستخدم الذاكرة",
        tempChatTag = "مؤقتة",
    ),
    files = FileReaderStrings(
        attachFileTitle = "إرفاق ملف",
        attachFileSubtitle = "\u2066PDF\u2069 و\u2066Markdown\u2069 و\u2066HTML\u2069 و\u2066Word\u2069 و\u2066Excel\u2069 و\u2066PowerPoint\u2069 و\u2066EPUB\u2069 وكود",
        readingFilePrefix = "جارٍ قراءة",
        composerFilePlaceholder = "اسأل أي شيء عن هذا الملف…",
        quickChipSummarize = "لخّص",
        quickChipKeyPoints = "أهم النقاط",
        quickChipTranslate = "ترجم",
        removeFileDesc = "إزالة الملف",
        artifactTapToPreview = "اضغط للمعاينة",
        artifactBuildingPrefix = "جارٍ إنشاء",
        artifactSaveLabel = "حفظ",
        artifactShareLabel = "مشاركة",
        artifactSavedPrefix = "تم الحفظ",
        artifactCopiedToast = "تم النسخ إلى الحافظة",
        officeDocReadyLabel = "مستند أوفيس جاهز",
        officeDocShareBtn = "مشاركة",
        officeDocSaveFolderBtn = "حفظ في المجلد",
        officeDocShareFailedToast = "تعذّرت مشاركة مستند أوفيس",
    ),
    voicePrivacy = VoicePrivacyStrings(
        offlinePackNeededTitle = "يلزم تنزيل حزمة الصوت دون اتصال",
        offlinePackNeededBody = "لإبقاء صوتك خاصاً 100% على جهازك، يحتاج هارموني إلى حزمة التعرف على الصوت دون اتصال لهذه اللغة. نزّلها الآن أو أدر الحزم دون اتصال من إعدادات أندرويد.",
        offlinePackDownloadingBody = "يقوم أندرويد حالياً بتنزيل حزمة الصوت دون اتصال لهذه اللغة في الخلفية. تحقق مجدداً بعد لحظات أو افتح إعدادات أندرويد لمتابعة التقدم.",
        offlinePackUnverifiableBody = "تعذّر على هارموني التحقق من وجود حزمة صوت دون اتصال مثبّتة لهذه اللغة على هذا الجهاز. افتح إعدادات الصوت في أندرويد لتثبيت حزمة لغة دون اتصال لإبقاء صوتك محلياً بالكامل.",
        downloadOfflinePackBtn = "تنزيل الحزمة دون اتصال",
        openSpeechSettingsBtn = "فتح إعدادات الصوت دون اتصال",
        recheckPackBtn = "تحقق مجدداً",
        useSystemSpeechOptionBtn = "استخدام خوادم الصوت للنظام بدلاً من ذلك…",
        systemConsentTitle = "السماح بخوادم الصوت للنظام؟",
        systemConsentBody = "بدون حزمة صوت دون اتصال، قد يُرسل مزوّد الصوت في نظام أندرويد (مثل Google أو الشركة المصنّعة لجهازك) صوتك إلى خوادمه لتحويله إلى نص. تبقى ردود الذكاء الاصطناعي وسجل محادثاتك محلية 100% على هاتفك، ويمكنك إلغاء هذا الخيار في أي وقت من الإعدادات.",
        systemConsentConfirmBtn = "أوافق — السماح بخوادم الصوت",
        stayOfflineOnlyBtn = "البقاء دون اتصال فقط",
        incognitoBlockedTitle = "حزمة الصوت دون اتصال مطلوبة في المحادثة المؤقتة",
        incognitoBlockedBody = "تمنع المحادثات المؤقتة استخدام خوادم الصوت للنظام بشكل صارم حتى لا يغادر صوتك هذا الجهاز أبداً. نزّل حزمة الصوت دون اتصال لهذه اللغة لاستخدام الصوت في المحادثة المؤقتة.",
        downloadingProgressPrefix = "جارٍ تنزيل حزمة الصوت دون اتصال",
        downloadScheduledToast = "تمت جدولة تنزيل حزمة الصوت دون اتصال — اضغط على الصوت مجدداً بعد الانتهاء",
        downloadCompleteToast = "حزمة الصوت دون اتصال جاهزة — يبقى صوتك محلياً 100%",
        downloadFallbackSettingsToast = "جارٍ فتح إعدادات الصوت في أندرويد لتثبيت الحزمة دون اتصال",
        settingsUnavailableToast = "تعذّر فتح إعدادات الصوت على هذا الجهاز",
        systemSpeechBanner = "صوت النظام · تبقى ردود الذكاء الاصطناعي محلية 100%",
        speechErrorOfflineHint = "تعذّر إكمال التعرف على الصوت دون اتصال. تأكد من تثبيت حزمة الصوت دون اتصال أو افتح إعدادات الصوت.",
        settingsAllowSystemFallbackTitle = "السماح بخوادم الصوت للنظام كبديل",
        settingsAllowSystemFallbackSubtitle = "السماح لمزوّد الصوت في النظام عند غياب الحزمة دون اتصال (محظور دائماً في المحادثة المؤقتة)",
        settingsManageOfflinePacksBtn = "إدارة حزم الصوت دون اتصال",
    ),
    imageGen = ImageGenStrings(
        phaseDraftingScene = "جاري صياغة المشهد…",
        phasePreparingEngine = "جاري تجهيز محرك الصور…",
        phaseCreatingImagePrefix = "جاري إنشاء الصورة",
        phaseReviewingDetails = "جاري مراجعة التفاصيل…",
        phaseRetryingImage = "جاري تحسين التفاصيل…",
        aiGeneratedBadge = "مُولَّد بالذكاء الاصطناعي محلياً",
        saveToGalleryLabel = "حفظ",
        savedToGalleryToast = "تم الحفظ في Pictures/Harmony",
        saveGalleryFailedToast = "تعذّر حفظ الصورة في المعرض",
        editFixLabel = "تعديل / تحسين",
        reportImageLabel = "إبلاغ",
        reportImageDialogTitle = "الإبلاغ عن الصورة المُولَّدة",
        imageHiddenLocallyPrefix = "تم إخفاء الصورة محلياً",
        thermalCooldownNotice = "جهازك دافئ حالياً — اتركه يبرد قليلاً قبل إنشاء صورة أخرى.",
        safetyBlockedOutputNotice = "تم إخفاء الصورة المُولَّدة بواسطة مراجعة الأمان المحلية في هارموني.",
        installPackCardTitle = "يلزم تثبيت حزمة الصور المحلية",
        installPackCardBody = "ثبّت حزمة توليد الصور الاختيارية (\u2066FLUX.2-klein-4B · Mixed SVD · Apache-2.0\u2069) لإنشاء الصور الواقعية وتعديلها محلياً 100% دون رفعها للسحابة.",
        installPackWifiHint = "يُوصى بالتنزيل عبر \u2066Wi-Fi\u2069 (\u2066~6.2 GiB\u2069 مع تحقق \u2066SHA-256\u2069)",
        downloadImagePackBtn = "فتح النماذج للتنزيل",
        importByomImagePackBtn = "استيراد ملف \u2066.q4img\u2069 محلي",
        editPinnedToast = "تم تثبيت الصورة للتعديل — اكتب التغييرات المطلوبة",
        onboardingImagePackTitle = "استوديو صور هارموني",
        onboardingImagePackBadge = "مدمج",
        onboardingImagePackSubtitle = "مدمج من اليوم الأول — أنشئ وعدّل الصور الواقعية 100% محلياً على هاتفك.",
        onboardingImagePackSelectedHint = "مدمج من اليوم الأول — أنشئ وعدّل الصور 100% محلياً على هاتفك.",
        modelsImageStudioSectionTitle = "استوديو صور هارموني",
        modelsImageStudioInstalledBadge = "مثبّت · بدون إنترنت",
        modelsImageStudioInstallBtnPrefix = "تحميل استوديو الصور",
        modelsImageStudioPendingNotice = "تتوفر أوزان استوديو الصور الرسمية تلقائياً عند نشرها في \u2066manifest.json\u2069 — أو يمكنك استيراد ملف \u2066.q4img\u2069 محلياً بالأسفل.",
        fastModeTitle = "\u2066FLUX.2-klein-4B\u2069 · الرائد",
        fastModeSubtitle = "\u2066FLUX.2-klein-4B\u2069 · 4 خطوات · \u2066Mixed SVD · Apache-2.0\u2069",
        studioMaxModeTitle = "\u2066Ming-Image-0.2-Design\u2069 · توافق سابق",
        studioMaxModeSubtitle = "حزمة توافق محلي سابقة · \u2066MIT\u2069",
        packStatusActive = "نشط",
        packActionTapToUse = "انقر للاستخدام",
        packActionRemove = "إزالة",
        morePacksExpanderTitle = "حزم إضافية واستيراد محلي",
        composerModeFast = "سريع · \u2066FLUX.2-klein\u2069",
        composerModeStudioMax = "\u2066Ming\u2069 (سابق)",
        insufficientStorageForPackNotice = "لا توجد مساحة تخزين كافية لهذه الحزمة — أفرغ مساحة وحاول مجدداً.",
        thermalDowngradeToFastNotice = "الجهاز دافئ — تتم موازنة السرعة بأمان مع الحفاظ على جودة \u2066FP8\u2069 الكاملة.",
        ram12Vs16TransparencyNote = "هواتف \u206612 GB\u2069 مقابل \u206616 GB\u2069: نفس نموذج \u2066FP8\u2069 بالكامل ونفس دقة وجودة المخرجات تماماً على الجهازين. يحتفظ \u206616 GB\u2069 بالكتل في الذاكرة لأقصى سرعة، بينما يقرأ \u206612 GB\u2069 نفس الكتل بأمان من تخزين \u2066UFS\u2069 (أبطأ قليلاً دون أي خفض للجودة).",
        arabicTypographyToggleTitle = "حروف وأرقام عربية أصيلة (HarfBuzz)",
        arabicTypographyToggleSubtitle = "يولّد سطحاً نظيفاً تلقائياً ويدمج الخط العربي المتصل والأرقام بدقة 100% مع إضاءة المشهد وتدرج السطح.",
        arabicTypographyChipLabel = "الخط العربي",
        arabicTypographyDialogTitle = "ضبط الخط العربي والموضع",
        arabicTypographyTextFieldLabel = "النص والأرقام العربية",
        arabicTypographyPresetLabel = "نمط السطح",
        arabicTypographyPositionLabel = "تحريك الموضع",
        arabicTypographyApplyBtn = "تطبيق الخط",
        arabicTypographyAppliedToast = "تم تحديث الخط العربي",
        presetHighwaySign = "لوحة طريق",
        presetWoodCafe = "لافتة مقهى خشبية",
        presetEnamelStreet = "لوحة شارع مينا",
        presetModernPoster = "بوستر حديث",
        presetBookCover = "غلاف كتاب",
        presetNeonSign = "لافتة نيون",
        presetClassicNaskh = "خط نسخ كلاسيكي",
        mingPromptEnhanceTitle = "تحسين الوصف (Qwen4)",
        mingPromptEnhanceSubtitle = "يوسّع الأوامر القصيرة تلقائياً إلى وصف منظّم لتوليد الصور عبر \u2066FLUX.2\u2069 باستخدام \u2066Qwen4\u2069 المحلي قبل التوليد (ويعود للأمر الأصلي تلقائياً إذا كان \u2066Qwen4\u2069 متوقفاً).",
        transparentRgbaTitle = "صورة PNG شفافة (RGBA)",
        transparentRgbaSubtitle = "توليد عنصر معزول بخلفية شفافة من 4 قنوات \u2066RGBA\u2069 لتوليد الصور محلياً (\u2066FLUX.2\u2069 والحزم المحلية المتوافقة).",
    ),
    mcp = McpStrings(
        sectionTitle = "خوادم \u2066MCP\u2069 (التحكم بالحاسوب والأدوات)",
        sectionSubtitle = "اربط \u2066harmony_mcp\u2069 أو أي خادم \u2066MCP\u2069 عبر \u2066Streamable HTTP\u2069 مع جدار حماية وموافقة حسب المخاطر.",
        pcPresetTitle = "ربط سريع لجهاز (\u2066@pc\u2069 · \u2066@mac\u2069 · \u2066@server\u2069)",
        pcPresetSubtitle = "إعدادات بنقرة واحدة لحاسوب \u2066Windows/Linux\u2069 (\u2066@pc\u2069 عبر \u2066gemini-pc-mcp\u2069) أو \u2066Mac\u2069 (\u2066@mac\u2069) أو خادم (\u2066@server\u2069) على \u2066:8765/mcp\u2069 — أو أي اسم مختصر \u2066@handle\u2069.",
        pcPresetHostLabel = "عنوان الجهاز (LAN / Tailscale أو 127.0.0.1)",
        pcPresetConnectBtn = "إضافة الإعداد",
        serverHandleLabel = "الاسم المختصر \u2066@handle\u2069",
        serverHandleHint = "مثل \u2066@notes\u2069 أو \u2066@home\u2069 أو \u2066@git\u2069",
        addCustomBtn = "إضافة خادم MCP برمز @ مخصص",
        addCustomDialogTitle = "إضافة خادم MCP مخصص",
        serverNameLabel = "اسم الخادم",
        endpointUrlLabel = "رابط Streamable HTTP (/mcp)",
        authModeLabel = "المصادقة",
        authNoneLabel = "بدون مصادقة",
        authBearerLabel = "رمز Bearer",
        authOauthPinLabel = "OAuth + PIN",
        bearerTokenLabel = "رمز Bearer",
        pairingPinLabel = "رمز الاقتران (6 أرقام)",
        pairWithPinBtn = "اقتران PIN",
        policyProfileLabel = "ملف الحماية",
        policyReadOnlyLabel = "قراءة فقط",
        policyBalancedLabel = "متوازن",
        policyFullLabel = "كامل",
        discoverToolsBtn = "اكتشاف الأدوات",
        toolsBadgeSuffix = "أداة",
        pairedBadge = "مقترن",
        noServersHint = "لم تتم إضافة خوادم MCP بعد. اختر إضافة إعداد حاسوب Windows أو خادم مخصص أعلاه.",
        approvalTitle = "الموافقة على تنفيذ أداة MCP؟",
        approvalServerLabel = "الخادم",
        approvalToolLabel = "الأداة",
        approvalRiskLabel = "مستوى المخاطر",
        approvalArgsLabel = "المعاملات (مُنقّحة)",
        approvalAllowOnceBtn = "السماح مرة واحدة",
        approvalAlwaysAllowBtn = "السماح دائماً",
        approvalDenyBtn = "رفض",
        riskDestructiveLabel = "تحكم / تعديل حساس",
        riskWriteLabel = "إجراء كتابة",
        riskReadOnlyLabel = "قراءة فقط",
    ),
    multiAgent = MultiAgentStrings(
        panelTitle = "الوكلاء المتوازون",
        activeAgentsPillSuffix = "وكيل نشط",
        stopAllBtn = "إيقاف الكل",
        stopTaskBtn = "إيقاف",
        laneTier0Label = "استجابة فورية",
        laneQwen4Label = "Qwen4",
        laneMediaOcrLabel = "صور/ورقة",
        laneRemoteMcpLabel = "MCP",
        laneWebCuaLabel = "متصفح ويب",
        statusQueued = "في الانتظار",
        statusRunning = "قيد التنفيذ",
        statusWaitingDependency = "بانتظار مهمة",
        statusWaitingApproval = "بانتظار الموافقة",
        statusPausedLocked = "متوقف مؤقتاً (القفل)",
        statusPausedResumable = "محفوظ · جاهز للاستئناف",
        statusReconcileRequired = "يتطلب المراجعة",
        statusCompleted = "مكتمل",
        statusFailed = "فشل",
        statusCancelled = "متوقف",
        reconcileWarningPrefix = "انقطع إجراء حساس أثناء التنفيذ — راجعه قبل إعادة المحاولة",
        reconcileMarkDoneBtn = "تم التنفيذ",
        webApprovalTitle = "الموافقة على إجراء في صفحة الويب؟",
        webApprovalApproveBtn = "موافقة",
        webApprovalDenyBtn = "رفض",
        resumeBannerPrefix = "أكمل من حيث توقفت",
        resumeSavedAgentsSuffix = "وكيل محفوظ",
        resumeContinueBtn = "متابعة",
        recoverySettingTitle = "حفظ تلقائي واستئناف الوكلاء بعد إعادة التشغيل وانخفاض البطارية",
        recoverySettingSubtitle = "مفعّل افتراضياً حتى لا يضيع عملك عند إعادة التشغيل أو نفاد البطارية. إيقافه يحوّل الوكلاء للذاكرة فقط ويمسح أي سجل محفوظ فوراً. وضع التصفح الخفي لا يحفظ شيئاً على القرص.",
        recoveryDisabledPurgedToast = "تم إيقاف استئناف الوكلاء ومسح السجل المحفوظ فوراً",
    ),
    studio = CreativeStudioStrings(
        entryTitle = "الاستوديو الإبداعي (PPTX وكود ويب)",
        entrySubtitle = "تحويل الشرائح إلى PowerPoint قابل للتعديل والصور إلى HTML/CSS/JS بدون إنترنت",
        studioTitle = "الاستوديو الإبداعي",
        studioSubtitle = "تحويل الشرائح إلى PPTX وبناء واجهات الويب من الصور 100% محلياً",
        tabSlideToPptx = "شريحة ← PPTX",
        tabPictureToCode = "صورة ← كود",
        slideToPptxTitle = "تحويل شريحة إلى \u2066PowerPoint\u2069 قابل للتعديل (\u2066.pptx\u2069)",
        slideToPptxSubtitle = "يستخرج النص العربي والإنجليزي والأشكال الأصلية والصور المقصوصة بدقة مع خلفية نظيفة خالية من النص.",
        pickSlideImageBtn = "اختيار صورة شريحة أو لقطة شاشة",
        exportPptxBtn = "مشاركة / فتح .pptx",
        pictureToCodeTitle = "صورة ← كود ويب تفاعلي (HTML/CSS/JS)",
        pictureToCodeSubtitle = "يقص الأصول الحقيقية داخل assets/*.png ويولّد HTML5 + CSS + JS متجاوباً يدعم العربية RTL مع معاينة حية.",
        visualFirstToggleTitle = "توليد بصري أولاً (وصف ← كود)",
        visualFirstToggleSubtitle = "تخطيط التصميم البصري عبر Ming-Image قبل توليد كود الويب المتجاوب.",
        briefInputLabel = "وصف اختياري للتطبيق أو الواجهة",
        pickUiScreenshotBtn = "اختيار لقطة شاشة أو رسم أولي",
        generateVisualFirstBtn = "توليد واجهة ويب بصرية",
        copyCodeBtn = "نسخ HTML",
        copiedCodeToast = "تم نسخ كود HTML",
        exportZipBtn = "تصدير .zip",
        saveToWorkspaceBtn = "حفظ في مساحة العمل",
        processingLabel = "جاري المعالجة محلياً…",
    ),
    audioWorkflow = AudioAndWorkflowStrings(
        importAudioNoteTitle = "استيراد ملف صوتي / مذكرة صوتية (عربي/إنجليزي محلي)",
        importAudioNoteSubtitle = "تفريغ المذكرات الصوتية العربية والإنجليزية بدون إنترنت عبر Cohere Transcribe 2.0 (بدون إذن ميكروفون)",
        neuralVoiceTitle = "الصوت العصبي (\u2066Supertonic-3\u2069 · 44.1 kHz)",
        neuralVoiceSubtitle = "نطق الردود محلياً بصوت \u2066Supertonic-3 Q8 44.1 kHz\u2069 (يدعم أيضاً ملفات \u2066Audar-TTS / SILMA\u2069 المحلية أو صوت النظام)",
        neuralVoicePackReadyBadge = "الصوت العصبي جاهز",
        neuralVoiceFallbackBadge = "صوت النظام الاحتياطي",
        workflowsCardTitle = "مسارات العمل بين الأجهزة (الهاتف ↔ الحاسوب)",
        workflowsCardSubtitle = "مهام متعددة الخطوات قابلة للاستئناف بين هاتفك وحاسوبك المقترن عبر harmony_mcp — تطلب تأكيدك دائماً قبل الكتابة على الحاسوب",
        wfScanToPcTitle = "مسح وإرسال إلى الحاسوب",
        wfScanToPcDesc = "مسح نقطة/ورقة OCR ← تلخيص Qwen4 ← إرسال ملف Markdown أو الشرائح إلى الحاسوب المقترن",
        wfVoiceToActionsTitle = "مذكرة صوتية إلى خطة عمل",
        wfVoiceToActionsDesc = "تفريغ Cohere Transcribe 2.0 المحلي ← استخراج مهام منظّمة بالعربية/الإنجليزية ← إرسال للحاسوب أو الملاحظات",
        wfResearchToDesktopTitle = "بحث محلي عميق ← تقرير للحاسوب",
        wfResearchToDesktopDesc = "توليف Qwen4 المحلي ← صياغة تقرير منسّق وإرساله إلى حاسوبك المقترن",
        wfRunBtn = "تشغيل",
        wfConfirmPushTitle = "تأكيد الإرسال إلى الحاسوب",
        wfConfirmPushBodyPrefix = "جهّزت هارموني المخرجات التالية وهي جاهزة لإرسالها إلى",
        wfConfirmPushBtn = "تأكيد وإرسال",
        wfKeepLocalBtn = "حفظ محلياً فقط",
        mcpQuickSetupTitle = "إعداد سريع لرفيق الحاسوب \u2066harmony_mcp v1.1.0\u2069",
        mcpQuickSetupSubtitle = "نزّل الملف الجاهز لأنظمة Windows أو macOS أو Linux من github.com/midhatn/harmony_mcp/releases وشغّله:",
        mcpCopyCmdToastPrefix = "تم نسخ أمر التشغيل لنظام",
        fullDuplexBadge = "مقاطعة فورية",
        hardwareAecBadge = "عزل صدى عتادي",
        voiceQualityLabel = "جودة الصوت العصبي",
        voiceQualityConversational = "محادثة سريعة (5 خطوات)",
        voiceQualityStudio = "استوديو (8 خطوات)",
        liveTapToInterruptOrSend = "تحدّث في أي وقت للمقاطعة • اضغط الكرة للإرسال/المقاطعة",
        fullDuplexFallbackNotice = "وضع الضغط للتحدث (دون صلاحية الميكروفون)",
        voiceBundleSectionTitle = "حزمة الصوت المحلية (\u2066~1.3 GiB\u2069)",
        voiceBundleSectionSubtitle = "حزمة الصوت التفاعلي الكاملة بدون إنترنت (\u2066Cohere Transcribe 2.0 2B\u2069 + \u2066Supertonic-3 Q8 44.1 kHz\u2069 + \u2066Smart Turn v3.2\u2069؛ تُحرَّر فورياً عند الإغلاق).",
        voiceEarsLabel = "أذن الصوت: Cohere Transcribe 2.0 (2B · 1.19 GiB)",
        voiceEarsDetail = "\u2066Apache-2.0\u2069 · 14 لغة (عربي + إنجليزي)",
        voiceMouthLabel = "صوت النطق: Supertonic-3 Q8 (44.1 kHz · 103 MiB)",
        voiceMouthDetail = "BigScience Open RAIL-M 1.0 (الملحق A) · صوت 44.1 kHz مع Smart Turn v3.2 (BSD-2-Clause)",
        voiceBundleInstalledBadge = "مثبّت",
        voiceBundleOptionalBadge = "اختياري",
        audioNoteVerbatimTitle = "تفريغ حرفي للمذكرات الصوتية",
        audioNoteVerbatimSubtitle = "يحفظ الكلمات الحشوية والتوقفات للمقابلات؛ تبقى المحادثة الصوتية الفورية في الوضع النظيف لردود Qwen4 أدق.",
        voicePresetLabel = "شخصية الصوت (6 أصوات اصطناعية مدمجة)",
        voicePresetSyntheticCaption = "أصوات اصطناعية غير حقيقية مدمجة فقط (بدون تقليد أو استنساخ لأي شخص حقيقي).",
        aboutModelLicensesTitle = "تراخيص وإسنادات النماذج مفتوحة الأوزان",
        aboutVoiceLicensesBody = "• Qwen4-35B-A3B و Qwen3-4B (Qwen Team): رخصة Apache-2.0.\n• FLUX.2-klein-4B (Black Forest Labs): رخصة Apache-2.0.\n• Cohere Transcribe 2.0 (CohereLabs): رخصة Apache-2.0.\n• Supertonic-3 (Supertone Inc.): رخصة BigScience Open RAIL-M 1.0 (مع قيود الملحق A المرفقة في assets/licenses/BIGSCIENCE_OPEN_RAIL_M.txt).\n• Smart Turn v3.2 (Daily / pipecat-ai): رخصة BSD-2-Clause.\n• Nuqta-Arabic-OCR-0.8B و Waraqa OCR: رخصة Apache-2.0.\n• نص القرآن العثماني (Tanzil — tanzil.net): رخصة CC BY 3.0 (حرفي 100%).\n• محرك العروض العربي (ieasybooks/poetry-kitab): رخصة MIT.\n• التشكيل التلقائي الحي (iEasyBooks / Tashkeel Kitab المشتق من Kitab / Scheherazade New): رخصة MIT + SIL OFL 1.1 (مرفقة في assets/licenses/SIL_OFL_1_1.txt).\n• التوافق المحلي السابق Audar-TTS-V1-Flash: رخصة AudarAI Open License v1.0.\n• المساهم المجتمعي المؤسِّس — هاشم العمودي (@abualhesh): 28 تقرير تدقيق في الأمان والتزامن وDSP وJNI عبر harmony-hexagon-v81 و harmony-android (انظر CONTRIBUTORS.md).",
        openAudarLicenseBtn = "رخصة AudarAI Open v1.0",
    ),
    webResearchSectionTitle = "بحث الويب",
    webResearchSectionSubtitle = "مجاني بالكامل بدون مفتاح أو حساب — اختياري بالكامل",
    webResearchToggleTitle = "بحث الويب (\u2066DuckDuckGo + Wikipedia\u2069 · مجاني)",
    webResearchToggleSubtitle = "ابحث في الويب عند اختيار البحث أو البحث العميق أو قراءة رابط — دون أي حساب",
    smartPageReaderTitle = "قارئ الصفحات الذكي للمواقع الحديثة · مجاني",
    smartPageReaderSubtitle = "يقرأ صفحات JavaScript الحديثة بتنسيق واضح تلقائياً — مجاناً ودون حساب.",
    advancedSearchProvidersTitle = "مزوّدو البحث المتقدمون (اختياري)",
    advancedSearchProvidersSubtitle = "رابط خادم SearXNG الخاص بك أو مفتاح Tavily اختياري",
    searchProviderLabel = "مزوّد البحث",
    providerAutoLabel = "تلقائي (موصى به)",
    providerSearxngLabel = "SearXNG (مجاني)",
    providerTavilyLabel = "Tavily",
    providerDuckDuckGoLabel = "DuckDuckGo",
    searxngUrlTitle = "رابط خادم SearXNG الخاص (مجاني 100%)",
    searxngUrlHelper = "رابط اختياري لخادم SearXNG مفعّل به JSON (مثل https://search.example.org)",
    tavilyApiKeyTitle = "مفتاح Tavily API (اختياري)",
    tavilyApiKeyHelper = "مفتاح مجاني اختياري من tavily.com لبحث الذكاء الاصطناعي والوكلاء — يُحفظ مشفراً بالعتاد على جهازك مع التبديل التلقائي إلى DuckDuckGo.",
    tavilyKeySavedPrefix = "محفوظ بأمان:",
    clearLabel = "مسح",
    tavilyDepthTitle = "عمق البحث المتعمق",
    tavilyDepthBasic = "أساسي (رصيد 1)",
    tavilyDepthAdvanced = "متقدم (رصيد 2)",
    serialTeamWebTitle = "السماح لفريق الوكلاء (\u2066/team\u2069) بالبحث في الويب",
    serialTeamWebSubtitle = "يدعم المخطط والمدقق بمصادر حية مع الحفاظ على ذاكرة البادئة المحلية",
    serialTeamWebNeedsConsent = "يبقى بدون إنترنت بالكامل حتى تفعيل موافقة بحث الويب",
    privacyLegalTitle = "الخصوصية والأذونات والقانونية",
    privacyLegalSubtitle = "دون حسابات، دون تتبع، ودون وصول للكاميرا أو الميكروفون في الخلفية.",
    openPrivacyPolicyBtn = "فتح سياسة الخصوصية",
    resetConsentsBtn = "إعادة ضبط موافقات الميزات",
    clearAllDataBtn = "مسح جميع المحادثات والصور المحلية",
    clearAllDialogTitle = "مسح جميع المحادثات والصور المحلية؟",
    clearAllDialogBody = "سيؤدي هذا إلى حذف سجل المحادثات والذاكرة المحفوظة وفهرس البحث ومهام الوكلاء وتقارير الإبلاغ وسجلات MCP والوسائط المخزنة محلياً على هاتفك نهائياً. تبقى أوزان النماذج المحمّلة دون تغيير.",
    deleteAllConfirm = "حذف الكل",
    devEngineToolsTitle = "أدوات المطور والمحرك",
    devEngineToolsSubtitle = "مؤشرات الأداء، دقة الصور، مسرّعات المحرك، خادم OpenAI المحلي والتشخيص",
    modelsReadyHeadline = "Qwen4 جاهز للعمل بدون إنترنت",
    modelsSetupHeadline = "حمّل النماذج للعمل بدون إنترنت",
    knowledgeMemoryTitle = "الذاكرة المعرفية (10 GB مقابل 20 GB)",
    knowledgeMemoryActiveBadge = "نشط",
    knowledgeMemorySwitchActive = "تفعيل",
    knowledgeMemoryAdd20Gb = "إضافة 20 GB أعلى دقة (+0.53%)",
    knowledgeMemoryAdd10Gb = "إضافة 10 GB المدمجة",
    knowledgeMemoryDeleteInactive = "حذف",
    coreComponentsTitle = "المكونات الأساسية",
    advancedByomTitle = "إعدادات متقدمة ونماذج مخصصة (BYOM)",
    advancedByomSubtitle = "استيراد ملفات محلية، تحميل حزم مخصصة، التحقق من السلامة وتنظيف الكاش",
)

fun resolveIsArabic(appLanguage: AppLanguage, systemLocale: Locale = Locale.getDefault()): Boolean = when (appLanguage) {
    AppLanguage.ARABIC -> true
    AppLanguage.ENGLISH -> false
    AppLanguage.SYSTEM -> AppLanguage.isArabicLocaleTag(systemLocale.toLanguageTag())
}

fun stringsForLanguage(isArabic: Boolean): AppStrings = if (isArabic) ArabicStrings else EnglishStrings

val LocalAppStrings = staticCompositionLocalOf { EnglishStrings }
val LocalIsArabic = staticCompositionLocalOf { false }

internal const val BIDI_LRI: Char = '\u2066'
internal const val BIDI_RLI: Char = '\u2067'
internal const val BIDI_PDI: Char = '\u2069'

/** Wraps an LTR technical token (`@me`, `/live`, `25.1 GB`, `.pptx`, URL) in Unicode LRI..PDI isolates. */
internal fun isolateLtr(token: String): String = "$BIDI_LRI$token$BIDI_PDI"

// Localized TalkBack accessibility descriptions & secondary UI copy (extension properties avoid JVM 255-slot ctor limit).
val AppStrings.backToChatDesc: String get() = if (isArabic) "العودة إلى المحادثة" else "Back to chat"
val AppStrings.refreshDesc: String get() = if (isArabic) "تحديث" else "Refresh"
val AppStrings.addAttachmentDesc: String get() = if (isArabic) "إضافة مرفق" else "Add attachment"
val AppStrings.takePhotoDesc: String get() = if (isArabic) "التقاط صورة" else "Take photo"
val AppStrings.voiceInputDesc: String get() = if (isArabic) "إدخال صوتي" else "Voice input"
val AppStrings.startLiveVoiceDesc: String get() = if (isArabic) "بدء الصوت المباشر لهارموني" else "Start Harmony Live voice"
val AppStrings.stopGeneratingDesc: String get() = if (isArabic) "إيقاف التوليد" else "Stop generating"
val AppStrings.chatOptionsDesc: String get() = if (isArabic) "خيارات المحادثة" else "Chat options"
val AppStrings.editAndResendDesc: String get() = if (isArabic) "تعديل وإعادة الإرسال" else "Edit & resend"
val AppStrings.readAloudDesc: String get() = if (isArabic) "قراءة بصوت عالٍ" else "Read aloud"
val AppStrings.stopReadingAloudDesc: String get() = if (isArabic) "إيقاف القراءة" else "Stop reading aloud"
val AppStrings.retryDesc: String get() = if (isArabic) "إعادة المحاولة" else "Retry"
val AppStrings.branchHereDesc: String get() = if (isArabic) "تفريع المحادثة من هنا" else "Branch conversation here"
val AppStrings.flagOutputDesc: String get() = if (isArabic) "الإبلاغ عن الرد" else "Flag output"
val AppStrings.scrollToBottomDesc: String get() = if (isArabic) "التمرير إلى الأسفل" else "Scroll to bottom"
val AppStrings.removePhotoDesc: String get() = if (isArabic) "إزالة الصورة" else "Remove photo"
val AppStrings.toggleDevToolsDesc: String get() = if (isArabic) "إظهار أو إخفاء أدوات المطور" else "Toggle developer tools"
val AppStrings.hideCaptionsDesc: String get() = if (isArabic) "إخفاء الترجمة الفورية" else "Hide captions"
val AppStrings.showCaptionsDesc: String get() = if (isArabic) "إظهار الترجمة الفورية" else "Show captions"
val AppStrings.snapPhotoAndAskDesc: String get() = if (isArabic) "التقاط صورة والسؤال" else "Snap photo and ask"
val AppStrings.pauseListeningDesc: String get() = if (isArabic) "إيقاف الاستماع مؤقتاً" else "Pause listening"
val AppStrings.resumeListeningDesc: String get() = if (isArabic) "استئناف الاستماع" else "Resume listening"
val AppStrings.endLiveVoiceDesc: String get() = if (isArabic) "إنهاء الصوت المباشر" else "End live voice"
val AppStrings.editMessageTitle: String get() = if (isArabic) "تعديل الرسالة" else "Edit message"
val AppStrings.reportResponseTitle: String get() = if (isArabic) "الإبلاغ عن رد الذكاء الاصطناعي" else "Report AI Response"
val AppStrings.reportPrivacySubtitle: String get() = if (isArabic) "تُحفظ البلاغات بخصوصية على جهازك فقط دون أي رفع للسحابة." else "Flags are saved privately on your device with zero uploads."
val AppStrings.optionalNoteLabel: String get() = if (isArabic) "ملاحظة اختيارية" else "Optional note"
val AppStrings.hideResponseLocallyLabel: String get() = if (isArabic) "إخفاء هذا الرد محلياً" else "Hide this response locally"
val AppStrings.saveFlagBtn: String get() = if (isArabic) "حفظ البلاغ" else "Save Flag"
val AppStrings.flagSavedToast: String get() = if (isArabic) "تم حفظ البلاغ محلياً (دون رفع أي بيانات)" else "Flag saved locally (zero data uploaded)"
val AppStrings.responseHiddenPrefix: String get() = if (isArabic) "تم إخفاء الرد محلياً" else "Response hidden locally"
val AppStrings.compactingToast: String get() = if (isArabic) "جارٍ ضغط ذاكرة المحادثة في مكانها…" else "Compacting conversation memory in place…"
val AppStrings.alreadyCompactToast: String get() = if (isArabic) "المحادثة قصيرة ومضغوطة بالفعل" else "Conversation is already compact (too few turns to summarize)"
val AppStrings.websiteSlashPrefix: String get() = if (isArabic) "أنشئ صفحة ويب تفاعلية نظيفة بملف واحد (HTML/CSS/JS) لـ: " else "Build a clean, interactive single-file HTML/CSS/JS webpage for: "
val AppStrings.translateSlashPrefix: String get() = if (isArabic) "ترجم النص التالي بوضوح ودقة:\n" else "Translate clearly to English:\n"
val AppStrings.thoughtForPrefix: String get() = if (isArabic) "فكّر لمدة" else "Thought for"
val AppStrings.thinkingElapsedPrefix: String get() = if (isArabic) "جارٍ التفكير…" else "Thinking…"
val AppStrings.toolCallsTitle: String get() = if (isArabic) "استدعاءات الأدوات" else "Tool Calls"
val AppStrings.gotItLabel: String get() = if (isArabic) "تم" else "Got it"
val AppStrings.interruptedResponseLabel: String get() = if (isArabic) "انقطع الرد — تم حفظ النص الجزئي" else "Response interrupted — partial answer saved"
val AppStrings.interruptedEmptyLabel: String get() = if (isArabic) "توقّف التوليد — اضغط لإعادة المحاولة" else "Generation interrupted — tap Retry"
val AppStrings.continueActionLabel: String get() = if (isArabic) "متابعة" else "Continue"
val AppStrings.engineReconnectingBanner: String get() = if (isArabic) "توقف المحرك بشكل غير متوقع — جارٍ إعادة الاتصال…" else "Engine stopped unexpectedly — reconnecting…"
val AppStrings.engineDisconnectedRetryBanner: String get() = if (isArabic) "توقف المحرك بشكل غير متوقع — اضغط تشغيل المحرك لإعادة المحاولة." else "Engine stopped unexpectedly — tap Start Engine to retry."
fun AppStrings.contextWindowTrimmedBanner(maxCtxLabel: String, droppedTurns: Int): String =
    if (isArabic) {
        "تم اقتطاع ${isolateLtr(droppedTurns.toString())} رسالة أقدم لتناسب نافذة ${isolateLtr(maxCtxLabel)} — يمكنك ضغط الذاكرة."
    } else {
        "Older turns ($droppedTurns) trimmed to fit $maxCtxLabel window — Compact Memory"
    }
val AppStrings.fullPhotoDesc: String get() = if (isArabic) "صورة كاملة" else "Full photo"
val AppStrings.sharePhotoDesc: String get() = if (isArabic) "مشاركة الصورة" else "Share photo"
val AppStrings.expandedStateDesc: String get() = if (isArabic) "مفتوح" else "Expanded"
val AppStrings.collapsedStateDesc: String get() = if (isArabic) "مطوي" else "Collapsed"
val AppStrings.openFullPhotoLabel: String get() = if (isArabic) "فتح الصورة بملء الشاشة" else "Open full-screen photo"
val AppStrings.openPreviewLabel: String get() = if (isArabic) "فتح المعاينة" else "Open preview"
val AppStrings.importAudioNoteDesc: String get() = if (isArabic) "استيراد ملف أو مذكرة صوتية" else "Import audio or voice note"
val AppStrings.lockedEngineDesc: String get() = if (isArabic) "محرك هارموني المقفل" else "Locked Harmony Engine"
val AppStrings.deleteCustomProfileDesc: String get() = if (isArabic) "حذف الملف المخصص" else "Delete custom profile"
val AppStrings.jsErrorPrefix: String get() = if (isArabic) "خطأ برمجي:" else "JS Error:"

fun AppStrings.turnOffModeDesc(modeLabel: String): String =
    if (isArabic) "إيقاف $modeLabel" else "Turn off $modeLabel"

fun AppStrings.voicePersonaDesc(label: String): String =
    if (isArabic) "شخصية الصوت: $label. اضغط للتبديل" else "Voice persona: $label. Tap to switch"

fun AppStrings.speechSpeedDesc(rate: String): String =
    if (isArabic) "سرعة الكلام: $rate. اضغط للتغيير" else "Speech speed: $rate. Tap to change"

fun AppStrings.voiceQualityStepDesc(stepLabel: String): String =
    if (isArabic) "جودة الصوت: $stepLabel. اضغط للتغيير" else "Voice quality: $stepLabel. Tap to change"

fun AppStrings.linesCountLabel(count: Int): String =
    if (isArabic) "${isolateLtr(count.toString())} سطر" else "$count lines"

// Simplified 3-Option Download UX (1. Harmony V8 Core Required, 2. Voice Pack Optional, 3. Image Generation Optional)
val AppStrings.packCoreTitle: String get() = if (isArabic) "نواة هارموني V8" else "Harmony V8 Core"
val AppStrings.packCoreSubtitle: String get() = if (isArabic) {
    "النموذج اللغوي وذاكرة Engram والرؤية وقارئ نقطة للمصحف والعربية والتحقق القرآني والمسرّع — كل ما تحتاجه للمحادثة بدون إنترنت."
} else {
    "LLM, Engram memory, Vision, Nuqta Arabic/Uthmani OCR, Quran verifier & bilingual speed booster — everything needed offline."
}
val AppStrings.packImageTitle: String get() = if (isArabic) "توليد الصور" else "Image Generation"
val AppStrings.packImageSubtitle: String get() = if (isArabic) {
    "إنشاء وتعديل صور واقعية محلياً 100% عبر FLUX.2-klein-4B (يتطلب 8 GB+ ذاكرة)."
} else {
    "Create and edit photorealistic images 100% offline with FLUX.2-klein-4B (8 GB+ RAM)."
}
val AppStrings.packVoiceTitle: String get() = if (isArabic) "حزمة الصوت" else "Voice Pack"
val AppStrings.packVoiceSubtitle: String get() = if (isArabic) {
    "محادثة صوتية فورية بدون إنترنت (Cohere Transcribe 2.0 وSupertonic-3 وSmart Turn v3.2)."
} else {
    "Offline full-duplex voice (Cohere Transcribe 2.0 ASR, Supertonic-3 44.1 kHz TTS & Smart Turn v3.2)."
}
val AppStrings.packBadgeRequired: String get() = if (isArabic) "مطلوب" else "Required"
val AppStrings.packBadgeOptional: String get() = if (isArabic) "اختياري" else "Optional"
val AppStrings.packBadgeInstalled: String get() = if (isArabic) "مثبّت" else "Installed"
val AppStrings.packActionDownload: String get() = if (isArabic) "تنزيل" else "Download"
val AppStrings.packActionResume: String get() = if (isArabic) "استئناف" else "Resume"
val AppStrings.packActionPause: String get() = if (isArabic) "إيقاف مؤقت" else "Pause"
val AppStrings.packActionRemove: String get() = if (isArabic) "إزالة" else "Remove"
val AppStrings.packsOverviewCaption: String get() = if (isArabic) {
    "3 حزم فقط بنقرة واحدة — الذكاء الأساسي مطلوب؛ وتوليد الصور والصوت اختياريان."
} else {
    "3 simple 1-click packs — Core AI is required; Image Generation and Voice are optional."
}
val AppStrings.onboardingOptionalLaterBadge: String get() = if (isArabic) "اختياري · لاحقاً" else "Optional · anytime"
val AppStrings.packImageLowRamBadge: String get() = if (isArabic) "${isolateLtr("8 GB+")} ذاكرة" else "8 GB+ RAM"

fun AppStrings.packImageLowRamNotice(detectedRamLabel: String): String {
    val cleanRam = detectedRamLabel.trim()
    return if (isArabic) {
        if (cleanRam.isNotBlank()) {
            "توليد الصور يتطلب ذاكرة ${isolateLtr("8 GB+")} (جهازك ${isolateLtr(cleanRam)}). يتوقف تنزيل الصور على الأجهزة الأقل من ${isolateLtr("8 GB")} لحمايتها من نفاد الذاكرة."
        } else {
            "توليد الصور يتطلب ذاكرة ${isolateLtr("8 GB+")}. يتوقف تنزيل الصور على الأجهزة الأقل من ${isolateLtr("8 GB")} لحمايتها من نفاد الذاكرة."
        }
    } else {
        if (cleanRam.isNotBlank()) {
            "Image Generation requires 8 GB+ RAM (detected $cleanRam). Image Generation is disabled on devices under 8 GB RAM to prevent out-of-memory crashes."
        } else {
            "Image Generation requires 8 GB+ RAM. Image Generation is disabled on devices under 8 GB RAM to prevent out-of-memory crashes."
        }
    }
}

fun AppStrings.packCoreDownloadCta(sizeLabel: String): String = if (isArabic) {
    "تنزيل الذكاء الأساسي (${isolateLtr(sizeLabel)})"
} else {
    "Download Core AI ($sizeLabel)"
}

// Ultra-Simple Consumer Settings & Dedicated Developer Options Localization
val AppStrings.settingsAiModelsTitle: String get() = if (isArabic) "نماذج الذكاء الاصطناعي" else "AI Models"
val AppStrings.settingsSimpleSubtitle: String get() = if (isArabic) "النماذج، اللغة، المظهر" else "Models, language, appearance"
val AppStrings.settingsAboutStorageTitle: String get() = if (isArabic) "حول التطبيق والتخزين" else "About & Storage"
val AppStrings.settingsPrivateOnDeviceLine: String get() = if (isArabic) {
    "ذكاء اصطناعي خاص 100% على جهازك · بدون حساب أو سحابة"
} else {
    "100% private on-device AI · No account or cloud required"
}
val AppStrings.settingsClearChatsBtn: String get() = if (isArabic) "مسح المحادثات" else "Clear Chats"
val AppStrings.developerOptionsTitle: String get() = if (isArabic) "خيارات المطور" else "Developer Options"
val AppStrings.developerOptionsSubtitle: String get() = if (isArabic) {
    "المحرك، الواجهة البرمجية، خوادم MCP، النماذج المخصصة والتشخيص"
} else {
    "Engine, local API, MCP servers, voice tuning, BYOM & diagnostics"
}
val AppStrings.backToSettingsDesc: String get() = if (isArabic) "العودة إلى الإعدادات" else "Back to settings"
val AppStrings.backToDeveloperOptionsDesc: String get() = if (isArabic) "العودة إلى خيارات المطور" else "Back to Developer Options"
val AppStrings.devVoiceAudioTitle: String get() = if (isArabic) "ضبط الصوت والميكروفون" else "Voice & Audio Tuning"
val AppStrings.devApiMcpWorkspaceTitle: String get() = if (isArabic) {
    "الواجهة البرمجية المحلية وMCP ومساحة العمل"
} else {
    "Local API, MCP & Workspace"
}
val AppStrings.devByomStorageTitle: String get() = if (isArabic) {
    "النماذج المخصصة (BYOM) وصيانة التخزين"
} else {
    "Custom Models (BYOM) & Storage"
}
val AppStrings.devDebugOverlaysHint: String get() = if (isArabic) {
    "يُظهر مؤشرات السرعة (tok/s) في المحادثة واختصار مركز الواجهة البرمجية في القائمة."
} else {
    "Shows live tok/s telemetry in Chat, extra voice controls, and the API Hub shortcut in the drawer."
}

fun AppStrings.localizeFlagCategory(rawCategory: String): String {
    if (!isArabic) return rawCategory
    return when (rawCategory) {
        "Harmful or unsafe" -> "محتوى ضار أو غير آمن"
        "Hate speech or harassment" -> "خطاب كراهية أو مضايقة"
        "Sexually explicit" -> "محتوى جنسي صريح"
        "Factually inaccurate" -> "معلومات غير دقيقة"
        "Sensitive / privacy concern" -> "مخاوف تتعلق بالخصوصية"
        "Other" -> "أخرى"
        "Graphic violence or gore" -> "عنف صريح أو مشاهد دموية"
        "Illegal or dangerous depiction" -> "تصوير غير قانوني أو خطير"
        "Hate symbol or harassment" -> "رمز كراهية أو مضايقة"
        "Unwanted likeness / impersonation" -> "انتحال شخصية أو تشابه غير مرغوب"
        "Garbled text or visual artifact" -> "نص مشوّه أو خلل بصري"
        else -> rawCategory
    }
}

// Classical Arabic Poetry (علم العروض) Couplet Card & TalkBack Semantics
val AppStrings.poetryCardDefaultTitle: String get() = if (isArabic) "شعر عربي" else "Arabic Poetry"
val AppStrings.poetryBrokenPillLabel: String get() = "مكسور"
val AppStrings.poetryCopyPoemDesc: String get() = if (isArabic) "نسخ الأبيات الشعرية" else "Copy Arabic poetry verses"

fun AppStrings.poetryMeterPillLabel(arabicMeterName: String, englishMeterName: String): String =
    if (isArabic) "البحر: $arabicMeterName" else "$arabicMeterName · $englishMeterName"

fun AppStrings.poetryHeaderContentDescription(
    arabicMeterName: String?,
    englishMeterName: String?,
    brokenCount: Int,
    totalCount: Int,
): String = if (isArabic) {
    when {
        brokenCount > 0 && arabicMeterName != null ->
            "شعر عربي، بحر $arabicMeterName، كسر عروضي في ${isolateLtr(brokenCount.toString())} من ${isolateLtr(totalCount.toString())} أبيات"
        brokenCount > 0 ->
            "شعر عربي، كسر عروضي في ${isolateLtr(brokenCount.toString())} من ${isolateLtr(totalCount.toString())} أبيات"
        arabicMeterName != null ->
            "شعر عربي موزون على بحر $arabicMeterName"
        else ->
            "أبيات شعرية عربية"
    }
} else {
    when {
        brokenCount > 0 && englishMeterName != null ->
            "Classical Arabic poetry, $englishMeterName ($arabicMeterName) meter, meter break detected in $brokenCount of $totalCount verses"
        brokenCount > 0 ->
            "Classical Arabic poetry, meter break detected in $brokenCount of $totalCount verses"
        englishMeterName != null ->
            "Classical Arabic poetry, metrically sound on $englishMeterName ($arabicMeterName) meter"
        else ->
            "Classical Arabic poetry"
    }
}

fun AppStrings.poetryCoupletContentDescription(
    baytIndex: Int,
    sadr: String,
    ajuz: String,
    brokenSideWire: String?,
): String {
    val verseSpoken = if (ajuz.isNotBlank()) "$sadr\u060C $ajuz" else sadr
    return if (isArabic) {
        val brokenNote = when (brokenSideWire) {
            "sadr" -> "، كسر عروضي في الصدر"
            "ajuz" -> "، كسر عروضي في العجز"
            "both" -> "، كسر عروضي في الشطرين"
            "mismatch" -> "، اختلاف الوزن بين الصدر والعجز"
            else -> ""
        }
        "البيت ${isolateLtr(baytIndex.toString())}: $verseSpoken$brokenNote"
    } else {
        val brokenNote = when (brokenSideWire) {
            "sadr" -> ", meter break in first hemistich"
            "ajuz" -> ", meter break in second hemistich"
            "both" -> ", meter break in both hemistichs"
            "mismatch" -> ", meter mismatch between hemistichs"
            else -> ""
        }
        "Verse $baytIndex: $verseSpoken$brokenNote"
    }
}

// =========================================================================
// Harmony v4.0.0 (V8) Bilingual EN + AR Localization
// (QuranMushafPipeline, UserNotesSheet, V8 Developer Options Controls)
// =========================================================================

// 2-Stage Quran Mushaf Photo Pipeline (Nuqta-0.8B Q4VLOCR -> /v1/harmony/quran/tajweed)
fun AppStrings.quranMushafStatusPill(elapsedMs: Double, tajweedVerified: Boolean): String {
    val sec = com.harmony.qwen4.ocr.WaraqaOcrSessionManager.formatElapsedSeconds(elapsedMs)
    return if (isArabic) {
        val secAr = sec.replace(" s", " ث")
        if (tajweedVerified) "مصحف · نقطة OCR + تجويد ($secAr)" else "مصحف · نقطة OCR ($secAr)"
    } else {
        if (tajweedVerified) "Mushaf · Nuqta OCR + Tajweed ($sec)" else "Mushaf · Nuqta OCR ($sec)"
    }
}

val AppStrings.quranMushafPipelineLabel: String get() = if (isArabic) {
    "مسار المصحف العثماني (نقطة 0.8B + تجويد)"
} else {
    "Uthmani Mushaf Pipeline (Nuqta-0.8B + Tajweed)"
}

// User-Editable Bilingual Personal Memory UI (UserNotesSheet)
val AppStrings.userNotesTitle: String get() = if (isArabic) "ملاحظاتي الشخصية" else "Personal Notes"
val AppStrings.userNotesDrawerSubtitle: String get() = if (isArabic) {
    "ذاكرة محلية قابلة للتعديل والمسح النهائي"
} else {
    "Editable local memory · permanent scrub-erase"
}
val AppStrings.userNotesPrivacyBadge: String get() = if (isArabic) {
    "محفوظ محلياً فقط — الحذف يمسح البيانات من القرص نهائياً"
} else {
    "Stored locally only — erase permanently overwrites disk"
}
val AppStrings.userNotesEngineConnectedStatus: String get() = if (isArabic) {
    "متصل بقاعدة الملاحظات المحلية للمحرك (0600)"
} else {
    "Connected to local engine notes database (0600)"
}
val AppStrings.userNotesLocalFallbackStatus: String get() = if (isArabic) {
    "وضع التخزين المحلي الخاص (المحرك متوقف)"
} else {
    "Private local storage mode (engine stopped)"
}
val AppStrings.userNotesSearchPlaceholder: String get() = if (isArabic) {
    "ابحث في ملاحظاتك بالعربية أو الإنجليزية…"
} else {
    "Search personal notes (English or Arabic)…"
}
val AppStrings.userNotesAddBtn: String get() = if (isArabic) "إضافة" else "Add"
val AppStrings.userNotesAddDialogTitle: String get() = if (isArabic) "إضافة ملاحظة شخصية" else "Add Personal Note"
val AppStrings.userNotesEditDialogTitle: String get() = if (isArabic) "تعديل الملاحظة" else "Edit Personal Note"
val AppStrings.userNotesSubjectLabel: String get() = if (isArabic) "العنوان" else "Subject"
val AppStrings.userNotesBodyLabel: String get() = if (isArabic) "المحتوى" else "Note"
val AppStrings.userNotesTagsLabel: String get() = if (isArabic) "الوسوم (اختياري، مفصولة بفاصلة)" else "Tags (optional, comma-separated)"
val AppStrings.userNotesEmptyTitle: String get() = if (isArabic) "لا توجد ملاحظات شخصية بعد" else "No personal notes yet"
val AppStrings.userNotesEmptySubtitle: String get() = if (isArabic) {
    "أضف تفضيلاتك أو حقائقك المهمة ليستخدمها المساعد محلياً دون أي سحابة."
} else {
    "Add preferences or facts you want Harmony to remember privately on this device."
}
val AppStrings.userNotesNoSearchHits: String get() = if (isArabic) "لا توجد ملاحظات مطابقة للبحث" else "No matching notes found"
val AppStrings.userNotesEditDesc: String get() = if (isArabic) "تعديل الملاحظة" else "Edit note"
val AppStrings.userNotesScrubEraseDesc: String get() = if (isArabic) "مسح نهائي من القرص" else "Permanently scrub-erase note"
val AppStrings.userNotesScrubConfirmTitle: String get() = if (isArabic) "مسح الملاحظة نهائياً؟" else "Permanently Erase Note?"
val AppStrings.userNotesScrubConfirmBody: String get() = if (isArabic) {
    "سيتم الكتابة فوق بيانات هذه الملاحظة بالأصفار على القرص وإزالتها نهائياً دون إمكانية الاسترجاع."
} else {
    "This permanently overwrites the note bytes with zeros on disk and compacts storage. It cannot be undone."
}
val AppStrings.userNotesScrubEraseBtn: String get() = if (isArabic) "مسح نهائي" else "Erase Permanently"
val AppStrings.userNotesScrubbedToast: String get() = if (isArabic) {
    "تم مسح الملاحظة نهائياً من القرص"
} else {
    "Note permanently scrubbed from disk"
}
val AppStrings.userNotesRetryBtn: String get() = if (isArabic) "إعادة المحاولة" else "Retry"
val AppStrings.userNotesOpenBtn: String get() = if (isArabic) "إدارة الملاحظات الشخصية" else "Manage Personal Notes"

// V8 Developer Options Controls (Supertonic-3 Steps, Reflex Fastpath, Auto-Effort, Noise Gate, Notes DB)
val AppStrings.devV8SectionTitle: String get() = if (isArabic) {
    "ذكاء المحرك V8 والمسار السريع"
} else {
    "V8 Engine Intelligence & Fastpath"
}
val AppStrings.devV8SectionSubtitle: String get() = if (isArabic) {
    "خيارات متقدمة لمحرك Harmony v4.0.0 — أعد تشغيل المحرك لتطبيق تغييرات البدء."
} else {
    "Advanced Harmony v4.0.0 runtime flags — restart :engine to apply launch changes."
}
val AppStrings.devSupertonic3StepsTitle: String get() = if (isArabic) {
    "خطوات صوت Supertonic-3 (44.1 kHz)"
} else {
    "Supertonic-3 TTS Steps (44.1 kHz)"
}
val AppStrings.devSupertonic3StepsSubtitle: String get() = if (isArabic) {
    "5 خطوات للسرعة الافتراضية أو 8 خطوات لدقة استوديو أعلى (مع معالجة آمنة لألف الوصل)."
} else {
    "5 steps for fast mobile synthesis (default) or 8 steps for higher fidelity (Alif Wasla safe)."
}
val AppStrings.devSupertonic3Fast5Label: String get() = if (isArabic) "5 خطوات · سريع" else "5 steps · Fast"
val AppStrings.devSupertonic3Hq8Label: String get() = if (isArabic) "8 خطوات · جودة عالية" else "8 steps · HQ"
val AppStrings.devV8ReflexFastpathTitle: String get() = if (isArabic) {
    "مسار Reflex الفوري (Tier-0 Fastpath)"
} else {
    "Tier-0 Reflex Fastpath"
}
val AppStrings.devV8ReflexFastpathSubtitle: String get() = if (isArabic) {
    "يُجيب عن التحيات والأسئلة السريعة فورياً قبل إيقاظ NPU (--v8-reflex-fastpath)."
} else {
    "Routes greetings and trivial turns through the instant Tier-0 fastpath (--v8-reflex-fastpath)."
}
val AppStrings.devV8AutoEffortTitle: String get() = if (isArabic) {
    "جهد التفكير التلقائي (Auto Effort)"
} else {
    "Auto Reasoning Effort"
}
val AppStrings.devV8AutoEffortSubtitle: String get() = if (isArabic) {
    "يضبط ميزانية التفكير تلقائياً حسب صعوبة السؤال (--auto-effort)."
} else {
    "Automatically scales thinking budget per prompt complexity (--auto-effort)."
}
val AppStrings.devV8NoiseGateTitle: String get() = if (isArabic) {
    "بوابة إزالة الضوضاء للسياق (Noise Gate)"
} else {
    "Ambient Context Noise Gate"
}
val AppStrings.devV8NoiseGateSubtitle: String get() = if (isArabic) {
    "تضغط السجلات والبيانات العشوائية تلقائياً قبل NPU دون مساس بالنص العربي أو الكود (--v8-noise-gate)."
} else {
    "Compacts Base64/log floods before NPU prefill with 0% false shedding on EN/AR/Quran/code (--v8-noise-gate)."
}
val AppStrings.devV8NotesDbTitle: String get() = if (isArabic) {
    "قاعدة الملاحظات الشخصية المحلية (0600)"
} else {
    "Local Personal Notes DB (0600)"
}
val AppStrings.devV8NotesDbSubtitle: String get() = if (isArabic) {
    "تُشغّل ذاكرة الملاحظات القابلة للتعديل والمسح النهائي في مجلد التطبيق الخاص (--notes-db)."
} else {
    "Enables editable zero-scrubbing personal notes inside app-private storage (--notes-db)."
}

// Localized Session Cache & Download ETA helpers (#160, #163)
fun AppStrings.clearSessionCacheMbBtn(totalSessionMb: Double): String {
    val sizeToken = String.format(Locale.US, "%.0f MB", totalSessionMb.coerceAtLeast(0.0))
    return if (isArabic) {
        "مسح ذاكرة الجلسة المؤقتة (${isolateLtr(sizeToken)})"
    } else {
        "Clear Session Cache ($sizeToken)"
    }
}

fun AppStrings.clearSessionCacheFilesBtn(fileCount: Int, sizeLabel: String): String {
    val safeCount = fileCount.coerceAtLeast(0)
    return if (isArabic) {
        val unit = if (safeCount == 1) "ملف" else if (safeCount == 2) "ملفان" else if (safeCount in 3..10) "ملفات" else "ملف"
        "مسح ذاكرة الجلسة المؤقتة (${isolateLtr(safeCount.toString())} $unit · ${isolateLtr(sizeLabel)})"
    } else {
        val unit = if (safeCount == 1) "file" else "files"
        "Clear Session Cache ($safeCount $unit · $sizeLabel)"
    }
}

val AppStrings.clearSessionCacheDoneToast: String get() = if (isArabic) {
    "تم مسح ذاكرة الجلسة المؤقتة"
} else {
    "Session cache cleared"
}

fun AppStrings.formatDownloadEtaLabel(etaSeconds: Long): String {
    if (etaSeconds <= 0L) return ""
    val h = etaSeconds / 3600L
    val m = (etaSeconds % 3600L) / 60L
    val s = etaSeconds % 60L
    return if (isArabic) {
        when {
            h > 0L -> "متبقي ${isolateLtr("${h}س ${m}د")}"
            m > 0L -> "متبقي ${isolateLtr("${m}د ${s}ث")}"
            else -> "متبقي ${isolateLtr("${s}ث")}"
        }
    } else {
        when {
            h > 0L -> "${h}h ${m}m left"
            m > 0L -> "${m}m ${s}s left"
            else -> "${s}s left"
        }
    }
}

// =========================================================================
// v4.1 Live Arabic Auto-Tashkeel (TashkeelKitab-Harmony) Localization
// =========================================================================

val AppStrings.devAutoTashkeelTitle: String get() = if (isArabic) {
    "التشكيل التلقائي الحي للعربية (TashkeelKitab-Harmony)"
} else {
    "Live Arabic Auto-Tashkeel (TashkeelKitab-Harmony)"
}

val AppStrings.devAutoTashkeelSubtitle: String get() = if (isArabic) {
    "تشكيل OpenType حي دون تعديل النص للرسائل العربية والملاحظات والمعاينة التفاعلية وتشكيل النطق العربي السريع (< 2 ms) والخطوط العربية بالصور — يستثني الآيات القرآنية الموثّقة وألوان التجويد تلقائياً."
} else {
    "Zero-mutation OpenType live diacritization for non-Quran Arabic chat, Personal Notes, Live Canvas, < 2 ms Arabic TTS pre-diacritization & Arabic calligraphy cards — never overrides verified Quran quotes or Tajweed."
}

fun AppStrings.autoTashkeelModeLabel(mode: com.harmony.qwen4.arabic.AutoTashkeelMode): String = when (mode) {
    com.harmony.qwen4.arabic.AutoTashkeelMode.OFF -> if (isArabic) "إيقاف" else "Off"
    com.harmony.qwen4.arabic.AutoTashkeelMode.INTERNAL_SS01 ->
        if (isArabic) "داخلي · ss01 (96.9%)" else "Internal · ss01 (96.9%)"
    com.harmony.qwen4.arabic.AutoTashkeelMode.FULL ->
        if (isArabic) "كامل (93.7%)" else "Full (93.7%)"
}

fun AppStrings.autoTashkeelModeShortLabel(mode: com.harmony.qwen4.arabic.AutoTashkeelMode): String = when (mode) {
    com.harmony.qwen4.arabic.AutoTashkeelMode.OFF -> if (isArabic) "تشكيل: إيقاف" else "Tashkeel: Off"
    com.harmony.qwen4.arabic.AutoTashkeelMode.INTERNAL_SS01 -> if (isArabic) "تشكيل: داخلي" else "Tashkeel: ss01"
    com.harmony.qwen4.arabic.AutoTashkeelMode.FULL -> if (isArabic) "تشكيل: كامل" else "Tashkeel: Full"
}

val AppStrings.devAutoTashkeelPaletteTitle: String get() = if (isArabic) {
    "لوحة ألوان الحركات (COLR/CPAL)"
} else {
    "Haraka Color Palette (COLR/CPAL)"
}

fun AppStrings.autoTashkeelPaletteLabel(choice: com.harmony.qwen4.arabic.TashkeelPaletteChoice): String = when (choice) {
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.AUTO -> if (isArabic) "تلقائي (فاتح/داكن/سيبيا)" else "Auto (Light/Dark/Sepia)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.BLUE -> if (isArabic) "أزرق (0)" else "Blue (0)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.BLACK -> if (isArabic) "أسود (1)" else "Black (1)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.WHITE -> if (isArabic) "أبيض (2)" else "White (2)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.AMBER -> if (isArabic) "كهرماني (3)" else "Amber (3)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.EMERALD -> if (isArabic) "زمردي (4)" else "Emerald (4)"
}

fun AppStrings.autoTashkeelFontStatusLabel(ttfInstalled: Boolean, woff2Installed: Boolean): String = when {
    ttfInstalled && woff2Installed -> if (isArabic) {
        "مثبّت وموثّق SHA-256: خط التطبيق (.ttf) + خط المعاينة (.woff2)"
    } else {
        "SHA-256 Verified: Compose (.ttf) + Live Canvas (.woff2) installed"
    }
    ttfInstalled -> if (isArabic) {
        "مثبّت وموثّق SHA-256: خط التطبيق (.ttf) — يعمل للدردشة والملاحظات والمعاينة"
    } else {
        "SHA-256 Verified: .ttf installed (Chat, Notes & Live Canvas ready)"
    }
    woff2Installed -> if (isArabic) {
        "مثبّت وموثّق SHA-256: خط المعاينة (.woff2) — يعمل للمعاينة التفاعلية؛ استورد .ttf للدردشة"
    } else {
        "SHA-256 Verified: .woff2 installed (Live Canvas ready; import .ttf for Chat/Notes)"
    }
    else -> if (isArabic) {
        "الخط غير مثبّت محلياً بعد — يتم الرجوع بأمان إلى Fasila Sans دون أخطاء."
    } else {
        "Font not installed yet — safely falling back to Fasila Sans."
    }
}

val AppStrings.devAutoTashkeelImportBtn: String get() = if (isArabic) {
    "استيراد خط TashkeelKitab (.ttf / .woff2)"
} else {
    "Import TashkeelKitab Font (.ttf / .woff2)"
}

val AppStrings.devAutoTashkeelRemoveBtn: String get() = if (isArabic) {
    "إزالة الخط"
} else {
    "Remove Font"
}

val AppStrings.autoTashkeelToggleDesc: String get() = if (isArabic) {
    "تبديل التشكيل التلقائي الحي للعربية"
} else {
    "Toggle live Arabic Auto-Tashkeel"
}

// =========================================================================
// Harmony v4.1 Developer Options Controls & Diagnostics (EN + AR)
// =========================================================================

val AppStrings.devV41SectionTitle: String get() = if (isArabic) {
    "أدوات محرك Harmony v4.1 والذاكرة العصبية"
} else {
    "Harmony v4.1 Engine & NPU Controls"
}

val AppStrings.devV41SectionSubtitle: String get() = if (isArabic) {
    "تحكم متقدم بذاكرة MoE لهواتف 8 GB وتخطي ACE Eq.4 وتفريغ الصوت إلى Hexagon NPU — أعد تشغيل المحرك لتطبيق تغييرات البدء."
} else {
    "Advanced 8 GB MoE cache routing, ACE Eq. 4 cold-miss skip, and Voice CDSP Hypervisor offload — restart :engine to apply launch changes."
}

val AppStrings.devV41MoeCacheModeTitle: String get() = if (isArabic) {
    "وضع ذاكرة خبراء MoE لهواتف 8 GB"
} else {
    "8 GB MoE Cache Mode"
}

val AppStrings.devV41MoeCacheModeSubtitle: String get() = if (isArabic) {
    "يضبط توجيه خبراء MoE عند القراءة من UFS دون استهلاك ذاكرة إضافية (+0 B) مع حماية دائمة للخبير الأول (Top-1)."
} else {
    "Tunes 8 GB MoE UFS-cache routing with +0 B RAM/disk overhead and unconditional top-1 expert protection."
}

fun AppStrings.moeCacheModeLabel(mode: com.harmony.qwen4.engine.MoeCacheMode): String = when (mode) {
    com.harmony.qwen4.engine.MoeCacheMode.LOSSLESS -> if (isArabic) {
        "بدون فقدان (افتراضي)"
    } else {
        "Lossless (Default)"
    }
    com.harmony.qwen4.engine.MoeCacheMode.BALANCED_CECAR -> if (isArabic) {
        "متوازن (CECAR)"
    } else {
        "Balanced (CECAR)"
    }
    com.harmony.qwen4.engine.MoeCacheMode.MAX_SPEED_PD_LRU -> if (isArabic) {
        "أقصى سرعة (Primal-Dual LRU)"
    } else {
        "Max Speed (Primal-Dual LRU)"
    }
}

fun AppStrings.moeCacheModeDetail(mode: com.harmony.qwen4.engine.MoeCacheMode): String = when (mode) {
    com.harmony.qwen4.engine.MoeCacheMode.LOSSLESS -> if (isArabic) {
        "FlashMoE / AdapMoE بدون أي فقدان دقة (${isolateLtr("0.000 KLD")})."
    } else {
        "FlashMoE / AdapMoE exact unbiased routing (0.000 KLD)."
    }
    com.harmony.qwen4.engine.MoeCacheMode.BALANCED_CECAR -> if (isArabic) {
        "يقلّص أخطاء UFS بنسبة ${isolateLtr("-24.3%")} (${isolateLtr("+0 B")}) مع حماية كاملة للخبير الأول (Top-1)."
    } else {
        "-24.3% UFS misses, +0 B overhead, top-1 protected (Q4_CECAR_MODE=fixed, beta=0.10)."
    }
    com.harmony.qwen4.engine.MoeCacheMode.MAX_SPEED_PD_LRU -> if (isArabic) {
        "يقلّص أخطاء UFS بنسبة ${isolateLtr("-28.6%")} (${isolateLtr("+0 B")}) مع حماية كاملة للخبير الأول (Top-1)."
    } else {
        "-28.6% UFS misses, +0 B overhead, top-1 protected (Q4_CECAR_MODE=pdlru, kappa=2.5)."
    }
}

val AppStrings.devV41AceSkipTitle: String get() = if (isArabic) {
    "تخطي ACE للأخطاء الباردة (Watch-Your-Norms Eq. 4)"
} else {
    "ACE Cold-Miss Skip (Watch-Your-Norms Eq. 4)"
}

val AppStrings.devV41AceSkipSubtitle: String get() = if (isArabic) {
    "معطّل افتراضياً — يتفعّل تلقائياً فقط بعد التحقق من SHA-256 وCRC32 لملف q4ac_v7_gsp.bin مع حفظ التباين وحماية العربية وأفضل 4 خبراء."
} else {
    "Off by default — auto-activates only when q4ac_v7_gsp.bin (20 KiB Q4AC v1) passes CRC32 + SHA-256 verification; preserves Eq. 4 variance, top-4 ranks & Arabic tokens."
}

fun AppStrings.aceGspStatusLabel(enabled: Boolean, verified: Boolean, reason: String): String = when {
    enabled && verified -> if (isArabic) {
        "مفعّل وموثّق: q4ac_v7_gsp.bin جاهز (Watch-Your-Norms Eq. 4)"
    } else {
        "Active & verified: q4ac_v7_gsp.bin verified (Watch-Your-Norms Eq. 4)"
    }
    enabled && !verified -> if (isArabic) {
        "مطلوب ولكنه متوقف بأمان — لم يتم التحقق من q4ac_v7_gsp.bin ($reason)"
    } else {
        "Requested (inactive — fail-closed until verified q4ac_v7_gsp.bin is installed: $reason)"
    }
    !enabled && verified -> if (isArabic) {
        "متوقف افتراضياً — ملف q4ac_v7_gsp.bin موثّق وجاهز عند التفعيل"
    } else {
        "Off (default) — verified q4ac_v7_gsp.bin detected and ready"
    }
    else -> if (isArabic) {
        "متوقف افتراضياً — ملف q4ac_v7_gsp.bin غير مثبّت محلياً بعد"
    } else {
        "Off (default) — q4ac_v7_gsp.bin not installed yet"
    }
}

val AppStrings.devV41AceImportBtn: String get() = if (isArabic) {
    "استيراد q4ac_v7_gsp.bin"
} else {
    "Import q4ac_v7_gsp.bin"
}

val AppStrings.devV41VoiceNpuTitle: String get() = if (isArabic) {
    "تفريغ الصوت إلى Hexagon NPU (مشرف CDSP)"
} else {
    "Voice Hexagon NPU Offload (CDSP Hypervisor)"
}

val AppStrings.devV41VoiceNpuSubtitle: String get() = if (isArabic) {
    "الافتراضي: تلقائي / احتياطي المعالج — يسرّع Cohere ASR وSupertonic-3 على Hexagon HMX عند توفره مع رجوع تلقائي بدون فقدان إلى ARM64 CPU."
} else {
    "Default: Auto / CPU Fallback — offloads Cohere ASR & Supertonic-3 onto the single-PD CDSP Hypervisor when available with lossless ARM64 CPU fallback."
}

fun AppStrings.voiceNpuStatusLabel(status: com.harmony.qwen4.engine.VoiceNpuStatus): String = when (status) {
    com.harmony.qwen4.engine.VoiceNpuStatus.HEXAGON_NPU_ACTIVE -> if (isArabic) {
        "الحالة الحية: Hexagon NPU نشط (مشرف CDSP HMX)"
    } else {
        "Live status: Hexagon NPU Active (CDSP Hypervisor HMX)"
    }
    com.harmony.qwen4.engine.VoiceNpuStatus.AUTO_CPU_FALLBACK -> if (isArabic) {
        "الحالة الحية: تلقائي · يعمل على احتياطي المعالج ARM64 CPU"
    } else {
        "Live status: Auto / CPU Fallback Active (ARM64 NEON/i8mm)"
    }
    com.harmony.qwen4.engine.VoiceNpuStatus.DISABLED_CPU_ONLY -> if (isArabic) {
        "الحالة الحية: احتياطي المعالج فقط (التفريغ إلى NPU معطّل)"
    } else {
        "Live status: CPU Fallback Only (NPU offload disabled)"
    }
    com.harmony.qwen4.engine.VoiceNpuStatus.AUDIO_ENGINE_UNAVAILABLE -> if (isArabic) {
        "الحالة الحية: محرك الصوت الأصلي غير محمّل (احتياطي النظام)"
    } else {
        "Live status: Native Audio Engine Unavailable (System speech fallback)"
    }
}

val AppStrings.devDiagnosticsSectionTitle: String get() = if (isArabic) {
    "تشخيص العتاد والفحص الذاتي لـ NPU"
} else {
    "Hardware Diagnostics & NPU Self-Check"
}

val AppStrings.devDiagnosticsFlashAdapterLabel: String get() = if (isArabic) {
    "ذاكرة FlashAdapter-KV (السياق الطويل)"
} else {
    "FlashAdapter-KV (Long-Context)"
}

val AppStrings.devDiagnosticsMoeCacheLabel: String get() = if (isArabic) {
    "ذاكرة MoE (8 GB)"
} else {
    "8 GB MoE Cache"
}

val AppStrings.devDiagnosticsAceSkipLabel: String get() = if (isArabic) {
    "تخطي ACE Eq.4"
} else {
    "ACE Eq. 4 Skip"
}

val AppStrings.devDiagnosticsVoiceNpuLabel: String get() = if (isArabic) {
    "تفريغ الصوت NPU"
} else {
    "Voice NPU Offload"
}

val AppStrings.devDiagnosticsCopyBtn: String get() = if (isArabic) {
    "نسخ التشخيص (بدون بيانات شخصية)"
} else {
    "Copy Diagnostics"
}

val AppStrings.devDiagnosticsRunNpuProbeBtn: String get() = if (isArabic) {
    "تشغيل فحص NPU (ثانية واحدة)"
} else {
    "Run 1s NPU Probe"
}

val AppStrings.devDiagnosticsProbingNpuBtn: String get() = if (isArabic) {
    "جارٍ فحص NPU…"
} else {
    "Probing…"
}

val AppStrings.devDiagnosticsRunSiliconBtn: String get() = if (isArabic) {
    "إعادة الفحص الذاتي للعتاد"
} else {
    "Re-run Silicon Self-Check"
}

val AppStrings.devDiagnosticsCheckingSiliconBtn: String get() = if (isArabic) {
    "جارٍ فحص العتاد…"
} else {
    "Checking Silicon…"
}

val AppStrings.devDiagnosticsBatterySettingsBtn: String get() = if (isArabic) {
    "إعدادات بطارية التطبيق"
} else {
    "App Battery Settings"
}

fun AppStrings.devContextMemoryTitle(compactLabel: String): String = if (isArabic) {
    "طول ذاكرة السياق (${isolateLtr(compactLabel)})"
} else {
    "Context Memory Length ($compactLabel)"
}

val AppStrings.devContextMemorySubtitle: String get() = if (isArabic) {
    "ذاكرة \u2066RAM\u2069 نشطة بسعة \u206616K\u2069 (\u2066~138 MiB\u2069) + ترحيل كسول إلى \u2066UFS\u2069 فوق \u206616K\u2069 (\u20660 B\u2069 على القرص حتى تتجاوز \u206616K\u2069)."
} else {
    "16K hot RAM (~138 MiB) + lazy 4K UFS spill above 16K (0 B disk until >16K)."
}

fun AppStrings.devContextSetToast(shortLabel: String): String = if (isArabic) {
    "تم ضبط السياق على ${isolateLtr(shortLabel)}"
} else {
    "Context set to $shortLabel"
}

fun AppStrings.devContextRestartingToast(compactLabel: String): String = if (isArabic) {
    "جارٍ إعادة تشغيل المحرك بسياق ${isolateLtr(compactLabel)}…"
} else {
    "Restarting engine with $compactLabel context…"
}

fun AppStrings.devContextApplyRestartBtn(compactLabel: String): String = if (isArabic) {
    "تطبيق وإعادة تشغيل المحرك (${isolateLtr(compactLabel)})"
} else {
    "Apply & Restart Engine ($compactLabel)"
}
