// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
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
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.ModelCatalog
import java.util.Locale

private val CATALOG_CORE_GIB_LABEL: String =
    "~${HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.CORE_PACK.totalBytes)}"
private val CATALOG_VOICE_GIB_LABEL: String =
    "~${HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.VOICE_DESCRIPTOR.defaultSizeBytes)}"
private val CATALOG_IMAGE_GIB_LABEL: String =
    "~${HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.IMAGE_GENERATION_DESCRIPTOR.defaultSizeBytes)}"
private val CATALOG_ALL_PACKS_GIB_LABEL: String =
    "~${HarmonyPackCatalog.formatPackGib(
        HarmonyPackCatalog.CORE_PACK.totalBytes +
            HarmonyPackCatalog.VOICE_DESCRIPTOR.defaultSizeBytes +
            HarmonyPackCatalog.IMAGE_GENERATION_DESCRIPTOR.defaultSizeBytes,
    )}"
private val CATALOG_ENGRAM_Q4_GB_LABEL: String =
    ModelCatalog.formatApproxDecimalGb(ModelCatalog.ENGRAM_Q4_SIZE_BYTES)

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
    val officeDocOpenBtn: String,
    val officeDocShareBtn: String,
    val officeDocSaveFolderBtn: String,
    val officeDocOpenFailedToast: String,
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
    // v4.2 FLUX.2 Mobile Image Studio (Snapback Inpaint, Facefix, 2-Slot Streaming, Tiled VAE)
    val flux2InpaintActionLabel: String,
    val flux2InpaintTitle: String,
    val flux2InpaintSubtitle: String,
    val flux2InpaintCanvasDesc: String,
    val flux2BrushLabel: String,
    val flux2EraserLabel: String,
    val flux2UndoLabel: String,
    val flux2ClearMaskLabel: String,
    val flux2BrushSizeLabel: String,
    val flux2InpaintPromptLabel: String,
    val flux2InpaintPromptHint: String,
    val flux2SnapbackTitle: String,
    val flux2SnapbackSubtitle: String,
    val flux2DenoiseLabel: String,
    val flux2FeatherLabel: String,
    val flux2FacefixChipLabel: String,
    val flux2DiffDiffusionChipLabel: String,
    val flux2ApplyInpaintBtn: String,
    val flux2InpaintStartedToast: String,
    val flux2DevSectionTitle: String,
    val flux2FacefixTitle: String,
    val flux2FacefixSubtitle: String,
    val flux2Stream2SlotTitle: String,
    val flux2Stream2SlotSubtitle: String,
    val flux2VaeTiledBpbTitle: String,
    val flux2VaeTiledBpbSubtitle: String,
    val flux2VaeTilePxLabel: String,
    val flux2DiffDiffusionTitle: String,
    val flux2DiffDiffusionSubtitle: String,
) {
    fun flux2MaskCoverageBadge(
        isArabic: Boolean,
        maskedPct: Int,
        snapbackLocked: Boolean,
        hasPaintedPixels: Boolean = maskedPct > 0,
    ): String {
        val clamped = maskedPct.coerceIn(0, 100)
        val tinyMask = hasPaintedPixels && clamped == 0
        val maskStr = if (tinyMask) "<1%" else "$clamped%"
        val bgStr = if (tinyMask) ">99%" else "${100 - clamped}%"
        return if (isArabic) {
            if (snapbackLocked) {
                "محدّد ${isolateLtr(maskStr)} · خلفية محفوظة ${isolateLtr(bgStr)}"
            } else {
                "منطقة التعديل ${isolateLtr(maskStr)}"
            }
        } else {
            if (snapbackLocked) {
                "$maskStr masked · $bgStr unchanged"
            } else {
                "$maskStr edit area masked"
            }
        }
    }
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
    ): String {
        val safeSize = if (isArabic) isolateLtr(totalSizeLabel) else totalSizeLabel
        return when (status) {
            NetworkStatus.WIFI_UNMETERED -> if (isArabic) {
                "سيتم تحميل $safeSize · متصل بشبكة Wi-Fi (موصى به)"
            } else {
                "Downloads $totalSizeLabel · Wi-Fi connected (recommended)"
            }
            NetworkStatus.WIFI_METERED -> if (isArabic) {
                "سيتم تحميل $safeSize · متصل بشبكة Wi-Fi محدودة البيانات (قد تنطبق حدود الباقة)"
            } else {
                "Downloads $totalSizeLabel · Connected to metered Wi-Fi (data caps may apply)"
            }
            NetworkStatus.CELLULAR_OR_METERED -> if (isArabic) {
                "سيتم تحميل $safeSize — لست متصلاً بـ Wi-Fi. يُنصح بالاتصال بشبكة Wi-Fi لتجنب استهلاك بيانات الجوال."
            } else {
                "Downloads $totalSizeLabel — You are not on Wi-Fi. Connect to Wi-Fi to avoid mobile data charges."
            }
            NetworkStatus.OFFLINE -> if (isArabic) {
                "لا يوجد اتصال بالإنترنت — اتصل بشبكة Wi-Fi لتحميل ذكاء هارموني ($safeSize)."
            } else {
                "No internet connection — connect to Wi-Fi to download Harmony AI ($totalSizeLabel)."
            }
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
            SlashCommand.HIFZ -> "تسميع القرآن" to "تتبع وتصحيح تلاوة وحفظ القرآن بدون إنترنت"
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

    fun localizeFollowUp(raw: String, forceArabic: Boolean = false): String = if (!isArabic && !forceArabic) {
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
        FeatureConsentType.FULL_DUPLEX_MIC -> Quadruple(
            consentFullDuplexMicTitle,
            consentFullDuplexMicBody,
            consentFullDuplexMicConfirm,
            consentFullDuplexMicDecline,
        )
        FeatureConsentType.WEB_RESEARCH -> Quadruple(consentWebTitle, consentWebBody, consentWebConfirm, consentStayOffline)
    }

    fun mobileDataDialogTitle(sizeLabel: String): String = if (isArabic) {
        "لست متصلاً بـ Wi-Fi — تحميل ${isolateLtr(sizeLabel)}؟"
    } else {
        "Not on Wi-Fi — Download $sizeLabel?"
    }

    val packStatusQueuedLabel: String
        get() = if (isArabic) "في قائمة الانتظار" else "Queued"

    val meteredWifiDownloadNotice: String
        get() = if (isArabic) {
            "متصل بشبكة Wi-Fi محدودة البيانات — جارٍ التنزيل عبر Wi-Fi…"
        } else {
            "Connected to metered Wi-Fi — downloading over Wi-Fi…"
        }

    fun bannerSettingUpCore(remainingCount: Int): String = if (isArabic) {
        "جارٍ إعداد هارموني (\u2066$remainingCount\u2069 ملفات أساسية عبر \u2066HTTPS\u2069 سريع)…"
    } else {
        "Setting up Harmony ($remainingCount core file${if (remainingCount == 1) "" else "s"} via 8-stream HTTPS)…"
    }

    val bannerDownloadVerifiedStarting: String
        get() = if (isArabic) {
            "تم التحقق من التنزيل! جارٍ تشغيل محرك \u2066Qwen4\u2069 المحلي…"
        } else {
            "Download verified! Starting local Qwen4 engine…"
        }

    val bannerDownloadVerifiedOpenToStart: String
        get() = if (isArabic) {
            "تم التحقق من التنزيل! افتح هارموني لتشغيل محرك \u2066Qwen4\u2069 المحلي."
        } else {
            "Download verified! Open Harmony to start the local Qwen4 engine."
        }

    fun bannerAssistReady(assistPackage: String): String {
        val cleanPkg = assistPackage.trim()
        return if (isArabic) {
            val pkgNote = if (cleanPkg.isNotEmpty()) " · من \u2066$cleanPkg\u2069" else ""
            "مساعد هارموني جاهز$pkgNote — شارك لقطة شاشة أو اضغط على الصوت للسؤال دون إنترنت."
        } else {
            val pkgNote = if (cleanPkg.isNotEmpty()) " · Assist from $cleanPkg" else ""
            "Harmony Assist ready$pkgNote — share a screenshot or tap Voice to ask offline."
        }
    }

    val bannerStartingIsolatedEngine: String
        get() = if (isArabic) {
            "\u20661/4\u2069 جارٍ تشغيل خدمة المحرك المعزولة…"
        } else {
            "1/4 Starting isolated :engine service…"
        }

    val bannerStoppingEngine: String
        get() = if (isArabic) {
            "جارٍ إيقاف المحرك وتحرير الذاكرة…"
        } else {
            "Stopping engine & releasing RAM…"
        }

    fun bannerResumingPausedDownloads(count: Int): String = if (isArabic) {
        "جارٍ استئناف \u2066$count\u2069 تنزيل متوقف مؤقتاً من الأجزاء المحفوظة…"
    } else {
        "Resuming $count paused download(s) from saved chunks…"
    }

    val bannerDownloadsPaused: String
        get() = if (isArabic) {
            "تم إيقاف التنزيلات مؤقتاً (تم حفظ تقدم أجزاء \u206632 MiB\u2069 للاستئناف)."
        } else {
            "Downloads paused (32 MiB chunk progress saved for resume)."
        }

    val bannerDisableApiBeforeClearKey: String
        get() = if (isArabic) {
            "عطّل واجهة \u2066OpenAI API\u2069 المحلية ووضع \u2066LAN\u2069 قبل مسح مفتاح \u2066Bearer\u2069.\u200F"
        } else {
            "Disable Local OpenAI API and LAN mode before clearing the Bearer API key."
        }

    val bannerPreviewDemoActive: String
        get() = if (isArabic) {
            "وضع المعاينة الإرشادية نشط — لم يتم تحميل نموذج ذكاء اصطناعي محلي بعد."
        } else {
            "Guided Preview Mode active — no local AI model loaded yet."
        }

    fun hwRamRequiredBody(detectedRamLabel: String): String {
        val clean = detectedRamLabel.trim()
        if (clean.isEmpty()) return hwRamRequiredBodyFallback
        return if (isArabic) {
            "يحتوي جهازك على ذاكرة \u2066$clean\u2069. يحتاج الذكاء الاصطناعي الكامل في هارموني إلى \u20668 GB RAM\u2069 على الأقل للعمل بسلاسة دون توقف مفاجئ. يمكنك استكشاف جميع الميزات فوراً في المعاينة التفاعلية، أو تحميل نموذج مخصص أصغر."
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

/**
 * Re-translates active known static status banners (such as Guided Preview Mode) when the user
 * toggles app language mid-session so Arabic RTL / English UI stays 100% consistent (#211).
 */
internal fun retranslateKnownEngineBanner(currentBanner: String, targetIsArabic: Boolean): String {
    if (currentBanner.isEmpty()) return currentBanner
    val pairs = listOf(
        EnglishStrings.bannerPreviewDemoActive to ArabicStrings.bannerPreviewDemoActive,
        EnglishStrings.bannerDownloadVerifiedStarting to ArabicStrings.bannerDownloadVerifiedStarting,
        EnglishStrings.bannerDownloadVerifiedOpenToStart to ArabicStrings.bannerDownloadVerifiedOpenToStart,
        EnglishStrings.bannerStartingIsolatedEngine to ArabicStrings.bannerStartingIsolatedEngine,
        EnglishStrings.bannerStoppingEngine to ArabicStrings.bannerStoppingEngine,
        EnglishStrings.bannerDownloadsPaused to ArabicStrings.bannerDownloadsPaused,
        EnglishStrings.bannerDisableApiBeforeClearKey to ArabicStrings.bannerDisableApiBeforeClearKey,
    )
    for ((en, ar) in pairs) {
        if (currentBanner == en || currentBanner == ar) {
            return if (targetIsArabic) ar else en
        }
    }
    return currentBanner
}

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
    onboardingTitle = "Harmony v5 Setup",
    onboardingSubtitle = "Download Harmony V8 Core ($CATALOG_CORE_GIB_LABEL) once to chat offline with Vision, Waraqa Arabic/Uthmani OCR, Canonical Quran verification & bilingual speed boost. Add optional Voice ($CATALOG_VOICE_GIB_LABEL) or Image Generation ($CATALOG_IMAGE_GIB_LABEL) anytime.",
    qualityRecommendedTitle = "$CATALOG_ENGRAM_Q4_GB_LABEL Q4 Engram · Default",
    qualityRecommendedBadge = "Recommended · Fastest",
    qualityRecommendedMetric = "99.81% intelligence retention",
    qualityRecommendedSubtitle = "Compact $CATALOG_ENGRAM_Q4_GB_LABEL Q4 Engram memory table built into Harmony V8 Core ($CATALOG_CORE_GIB_LABEL).",
    qualityStudioTitle = "Legacy 20 GB INT8 Engram (Local BYOM Only)",
    qualityStudioBadge = "Legacy Compat",
    qualityStudioMetric = "Local file compatibility only",
    qualityStudioSubtitle = "Harmony V8 Core standardizes on the compact $CATALOG_ENGRAM_Q4_GB_LABEL Q4 Engram table; legacy INT8 files remain supported locally via BYOM.",
    onboardingReassuranceNote = "Harmony V8 Core ($CATALOG_CORE_GIB_LABEL) includes the compact $CATALOG_ENGRAM_Q4_GB_LABEL Q4 Engram table with 99.81% intelligence retention.",
    includedAutomaticallyLabel = "Built-in from Day 1",
    includedCoreAiChip = "Core AI (Qwen4-35B)",
    includedVisionChip = "Vision (Camera & Photos)",
    includedVoiceChip = "Full-Duplex Voice",
    includedFastBoostChip = "DFlash2 & Waraqa OCR",
    wifiOnlyLabel = "Download over Wi-Fi only",
    downloadAndStartCta = "Download Core AI ($CATALOG_CORE_GIB_LABEL)",
    downloadAndStart21GbCta = "Download Core AI ($CATALOG_CORE_GIB_LABEL)",
    downloadAndStart32GbCta = "Download All Packs ($CATALOG_ALL_PACKS_GIB_LABEL)",
    tryPreviewFirstCta = "Preview demo first",
    advancedSetupLabel = "Advanced setup",
    networkWifiConnected21Gb = "Downloads $CATALOG_CORE_GIB_LABEL · Wi-Fi connected (recommended)",
    networkCellularWarning21Gb = "Downloads $CATALOG_CORE_GIB_LABEL — You are not on Wi-Fi. Connect to Wi-Fi to avoid mobile data charges.",
    networkOfflineNotice21Gb = "No internet connection — connect to Wi-Fi to download Harmony AI ($CATALOG_CORE_GIB_LABEL).",
    mobileDataDialogBody = "You are currently on mobile data. Downloading this model may use a large portion of your data plan or incur carrier charges. We strongly recommend connecting to Wi-Fi first.",
    mobileDataWaitForWifiBtn = "Wait for Wi-Fi",
    mobileDataProceedAnywayBtn = "Download on Mobile Data",
    offlineDownloadBlockedToast = "No internet connection — connect to Wi-Fi to download Harmony AI.",
    hwRamRequiredTitle = "8 GB RAM Required",
    hwRamRequiredBodyFallback = "Harmony's full offline AI needs at least 8 GB of RAM to run smoothly without closing unexpectedly. You can explore every feature right now in the interactive demo, or load a smaller custom model.",
    hwTryInteractiveDemoCta = "Try Interactive Demo",
    hwLoadSmallerCustomModelLink = "Load a smaller custom model",
    hwCpuSlowNoticeTitle = "Snapdragon AI Chip Recommended",
    hwCpuSlowNoticeBody = "A supported Snapdragon 8 Elite (including Gen 5, Gen 6 & Extreme) or 8 Gen 5 AI chip is required for accelerated local 35B chat. Preview the interactive demo, Waraqa OCR, or a Custom HTTPS endpoint before downloading Harmony V8 Core ($CATALOG_CORE_GIB_LABEL; optional Voice $CATALOG_VOICE_GIB_LABEL, optional Image Generation $CATALOG_IMAGE_GIB_LABEL).",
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
        officeDocOpenBtn = "Open",
        officeDocShareBtn = "Share",
        officeDocSaveFolderBtn = "Save to Folder",
        officeDocOpenFailedToast = "No app found to open this file",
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
        installPackWifiHint = "Recommended over Wi-Fi ($CATALOG_IMAGE_GIB_LABEL, SHA-256 verified)",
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
        flux2InpaintActionLabel = "Inpaint",
        flux2InpaintTitle = "Brush Inpaint",
        flux2InpaintSubtitle = "Paint only what you want to change. Unpainted areas stay untouched.",
        flux2InpaintCanvasDesc = "Interactive brush-mask inpaint canvas",
        flux2BrushLabel = "Brush",
        flux2EraserLabel = "Eraser",
        flux2UndoLabel = "Undo",
        flux2ClearMaskLabel = "Clear",
        flux2BrushSizeLabel = "Brush size",
        flux2InpaintPromptLabel = "Describe the change inside the painted area",
        flux2InpaintPromptHint = "e.g., replace jacket with a dark wool coat",
        flux2SnapbackTitle = "Keep unpainted areas unchanged",
        flux2SnapbackSubtitle = "Preserves unpainted areas as-is with smooth edge blending.",
        flux2DenoiseLabel = "Edit strength",
        flux2FeatherLabel = "Edge softness",
        flux2FacefixChipLabel = "Face Refine",
        flux2DiffDiffusionChipLabel = "Smooth Blend",
        flux2ApplyInpaintBtn = "Apply Inpaint",
        flux2InpaintStartedToast = "Brush inpaint started",
        flux2DevSectionTitle = "FLUX.2 Engine Controls",
        flux2FacefixTitle = "Face-Crop Refine (--facefix)",
        flux2FacefixSubtitle = "Refines detected faces locally while preserving outside pixels bit-exact (PSNR = ∞).",
        flux2Stream2SlotTitle = "2-Slot Overlapped Streaming (--stream-2slot)",
        flux2Stream2SlotSubtitle = "Forces strict 0/N resident 2-slot DiT streaming (<= 220 MiB HWM); automatic on 8 GB phones.",
        flux2VaeTiledBpbTitle = "Streaming Tiled VAE (--vae-tiled-bpb)",
        flux2VaeTiledBpbSubtitle = "Rolling row-strip VAE decode cuts peak scratch RAM 55–75% at 0-LSB parity (auto > 512px on low RAM).",
        flux2VaeTilePxLabel = "VAE tile size (--vae-tile-px)",
        flux2DiffDiffusionTitle = "Differential Diffusion (--diff-diffusion)",
        flux2DiffDiffusionSubtitle = "Uses continuous per-pixel strength gating for smoother feathered inpaint transitions.",
    ),
    mcp = McpStrings(
        sectionTitle = "MCP Servers (PC Control & Tools)",
        sectionSubtitle = "Connect harmony_mcp or custom Streamable HTTP MCP servers with risk-tier approval firewall.",
        pcPresetTitle = "Quick Connect Device (@pc · @mac · @server)",
        pcPresetSubtitle = "1-click presets for Windows/Linux (@pc via harmony_mcp), Mac (@mac), or Server (@server) on :8765/mcp — or add any custom @handle.",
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
        visualFirstToggleSubtitle = "Plan visual direction via Image Studio before generating responsive web code.",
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
        neuralVoiceTitle = "Offline Voice Speech (Android Native TTS)",
        neuralVoiceSubtitle = "Speak replies 100% offline via Android native TextToSpeech (0 B download, automatic 100% Sacred Quran bypass)",
        neuralVoicePackReadyBadge = "Offline TTS Ready",
        neuralVoiceFallbackBadge = "System Offline TTS",
        workflowsCardTitle = "Cross-Device Workflows (Phone ↔ PC/Mac)",
        workflowsCardSubtitle = "Multi-step resumable workflows across your phone and paired harmony_mcp desktop — always confirms before writing to your computer",
        wfScanToPcTitle = "Scan & Send to PC",
        wfScanToPcDesc = "Waraqa OCR → Qwen4 bilingual summary → Push Markdown/Slides to paired PC/Mac",
        wfVoiceToActionsTitle = "Voice Note to Action Plan",
        wfVoiceToActionsDesc = "Offline Cohere Transcribe 2.0 → Structured EN/AR action tasks → Push to PC or local Notes",
        wfResearchToDesktopTitle = "Deep Local Research → Desktop Brief",
        wfResearchToDesktopDesc = "Local Qwen4 synthesis → Formatted executive report pushed to paired PC/Mac",
        wfRunBtn = "Run",
        wfConfirmPushTitle = "Confirm Remote Write to Desktop",
        wfConfirmPushBodyPrefix = "Harmony prepared the output below and is ready to push it to",
        wfConfirmPushBtn = "Confirm & Push",
        wfKeepLocalBtn = "Keep Local Only",
        mcpQuickSetupTitle = "Companion harmony_mcp v1.2.2 Quick Setup",
        mcpQuickSetupSubtitle = "Download prebuilt Windows, macOS, or Linux binary from github.com/midhatn/harmony_mcp/releases and run:",
        mcpCopyCmdToastPrefix = "Copied command for",
        fullDuplexBadge = "Full-Duplex Barge-In",
        hardwareAecBadge = "HW AEC",
        voiceQualityLabel = "Neural Voice Quality",
        voiceQualityConversational = "Conversational (5-step)",
        voiceQualityStudio = "Studio (8-step)",
        liveTapToInterruptOrSend = "Speak anytime to interrupt • Tap orb to send/interrupt",
        fullDuplexFallbackNotice = "Tap-to-talk mode (on-device mic declined)",
        voiceBundleSectionTitle = "Offline Voice & Quran Hifz Pack ($CATALOG_VOICE_GIB_LABEL)",
        voiceBundleSectionSubtitle = "100% offline Full-Duplex Voice, AV-Video & Quran Hifz Pack (Cohere Transcribe 2.0 Nano ASR + Smart Turn v3.2 + FaceDetector-small + Tilawa v3.2.0 + Android native offline TTS; unmaps immediately on close -> 0 MB idle RAM).",
        voiceEarsLabel = "Voice Ears: Cohere Transcribe 2.0 Nano (281 MiB)",
        voiceEarsDetail = "Apache-2.0 · 14 languages (AR + EN) · Q4 encoder + Q8 decoder",
        voiceMouthLabel = "Voice Mouth: Android Native Offline TTS (0 B)",
        voiceMouthDetail = "Built-in on-device TextToSpeech · 100% Sacred Quran bypass · paired with Smart Turn v3.2 (BSD-2-Clause) & Tilawa v3.2.0 (MIT)",
        voiceBundleInstalledBadge = "Installed",
        voiceBundleOptionalBadge = "Optional",
        audioNoteVerbatimTitle = "Verbatim Voice-Note Transcription",
        audioNoteVerbatimSubtitle = "Preserve filler words (\"uh\", \"um\") & pauses for interviews; Live Voice stays clean for sharper Qwen4 prompts.",
        voicePresetLabel = "Voice Persona",
        voicePresetSyntheticCaption = "On-device offline system voices only (zero cloud voice upload or impersonation).",
        aboutModelLicensesTitle = "Open-Source & Open-Weight Model Attributions",
        aboutVoiceLicensesBody = "• Qwen4-35B-A3B & Qwen3-4B (Qwen Team): Apache-2.0.\n• FLUX.2-klein-4B & FLUX.2-small-decoder (Black Forest Labs): Apache-2.0.\n• Cohere Transcribe 2.0 Nano (CohereLabs): Apache-2.0.\n• Smart Turn v3.2 (Daily / pipecat-ai): BSD-2-Clause.\n• Metrika Labs FaceDetector-small (Google Open Images, zero WIDER FACE): Apache-2.0.\n• CED-Tiny (mispeech) & 3D-Speaker CAM++ (VoxCeleb2): Apache-2.0; LR-ASD: MIT.\n• Tilawa v3.2.0 Quran Hifz (yazinsai/tilawa + QuickJS): MIT; Google AI Edge LiteRT 2.5.0: Apache-2.0.\n• Arabic ASR Inverse Text Normalization (sohaibt/arabic-itn, Copyright (c) 2026 Sohaib Thiab): MIT.\n• Waraqa Turath H=96 OCR: Apache-2.0.\n• Tanzil Uthmani Quran Text (tanzil.net): CC BY 3.0 (100% verbatim).\n• Classical Arabic Prosody (ieasybooks/poetry-kitab): MIT.\n• Live Arabic Auto-Tashkeel (iEasyBooks / Tashkeel Kitab, derived from Kitab / Scheherazade New): MIT + SIL OFL 1.1 (bundled in assets/licenses/SIL_OFL_1_1.txt).\n• Founding Community Auditor — Hashem Alamoudi (@abualhesh): 61 security, concurrency, DSP, JNI & quantization audit issues across harmony-hexagon-v81 (32) & harmony-android (29) (see CONTRIBUTORS.md).",
        openAudarLicenseBtn = "Open-Source Licenses",
    ),
    webResearchSectionTitle = "Web Research",
    webResearchSectionSubtitle = "100% free, zero-key, instant out of the box — strictly opt-in",
    webResearchToggleTitle = "Web Research (DuckDuckGo + Wikipedia · Free)",
    webResearchToggleSubtitle = "Search the live web automatically via local SearXNG or DuckDuckGo + Wikipedia — zero setup or accounts",
    smartPageReaderTitle = "Smart Page Reader (for modern JS websites · Free)",
    smartPageReaderSubtitle = "Reads modern JavaScript pages as clean Markdown automatically — free, no account needed.",
    advancedSearchProvidersTitle = "Advanced Search Providers (Optional)",
    advancedSearchProvidersSubtitle = "Auto-detects local SearXNG or falls back to DuckDuckGo automatically (custom URL & Tavily optional)",
    searchProviderLabel = "Search Provider",
    providerAutoLabel = "Auto (Recommended)",
    providerSearxngLabel = "SearXNG (Free)",
    providerTavilyLabel = "Tavily",
    providerDuckDuckGoLabel = "DuckDuckGo",
    searxngUrlTitle = "Self-Hosted SearXNG URL (100% Free)",
    searxngUrlHelper = "Auto-detects local SearXNG (http://127.0.0.1:8888) or custom HTTPS instance — automatically falls back to DuckDuckGo + Wikipedia.",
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
    knowledgeMemoryAdd20Gb = "Import Legacy 20 GB INT8 (BYOM)",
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
    disclosureNonAffiliation = "هارموني تطبيق مستقل مفتوح المصدر وليس تابعاً أو معتمداً من \u2066Alibaba Cloud\u2069 أو \u2066Qwen\u2069 أو \u2066Qualcomm\u2069 أو \u2066Hugging Face\u2069\u200F.",
    privacyPolicyLabel = "سياسة الخصوصية",
    continueLabel = "متابعة",
    onboardingTitle = "إعداد هارموني v5",
    onboardingSubtitle = "حمّل نواة هارموني V8 (\u2066$CATALOG_CORE_GIB_LABEL\u2069) مرة واحدة للمحادثة بدون إنترنت مع الرؤية وقارئ ورقة للمصحف والعربية والتحقق القرآني والمسرّع. أضف حزمة الصوت (\u2066$CATALOG_VOICE_GIB_LABEL\u2069) أو توليد الصور (\u2066$CATALOG_IMAGE_GIB_LABEL\u2069) اختيارياً في أي وقت.",
    qualityRecommendedTitle = "ذاكرة \u2066$CATALOG_ENGRAM_Q4_GB_LABEL\u2069 · الافتراضية",
    qualityRecommendedBadge = "موصى به · الأسرع",
    qualityRecommendedMetric = "احتفاظ بالذكاء \u206699.81%\u2069",
    qualityRecommendedSubtitle = "جدول ذاكرة \u2066Q4 Engram\u2069 مدمج بحجم \u2066$CATALOG_ENGRAM_Q4_GB_LABEL\u2069 ضمن نواة هارموني V8 (\u2066$CATALOG_CORE_GIB_LABEL\u2069).",
    qualityStudioTitle = "ذاكرة \u206620 GB INT8\u2069 قديمة (توافق محلي فقط)",
    qualityStudioBadge = "توافق محلي",
    qualityStudioMetric = "توافق مع الملفات المحلية فقط",
    qualityStudioSubtitle = "تعتمد نواة هارموني V8 على جدول \u2066Q4 Engram\u2069 المدمج (\u2066$CATALOG_ENGRAM_Q4_GB_LABEL\u2069) مع استمرار التوافق المحلي مع ملفات \u2066INT8\u2069 القديمة.",
    onboardingReassuranceNote = "تتضمن نواة هارموني V8 (\u2066$CATALOG_CORE_GIB_LABEL\u2069) جدول \u2066Q4 Engram\u2069 المدمج (\u2066$CATALOG_ENGRAM_Q4_GB_LABEL\u2069) باحتفاظ \u206699.81%\u2069 بالذكاء.",
    includedAutomaticallyLabel = "مدمج من اليوم الأول",
    includedCoreAiChip = "الذكاء الأساسي (Qwen4-35B)",
    includedVisionChip = "الرؤية والكاميرا",
    includedVoiceChip = "الصوت التفاعلي المباشر",
    includedFastBoostChip = "التسريع الذكي وورقة \u2066OCR\u2069",
    wifiOnlyLabel = "التحميل عبر Wi-Fi فقط",
    downloadAndStartCta = "تحميل الذكاء الأساسي (\u2066$CATALOG_CORE_GIB_LABEL\u2069)",
    downloadAndStart21GbCta = "تحميل الذكاء الأساسي (\u2066$CATALOG_CORE_GIB_LABEL\u2069)",
    downloadAndStart32GbCta = "تحميل جميع الحزم (\u2066$CATALOG_ALL_PACKS_GIB_LABEL\u2069)",
    tryPreviewFirstCta = "تجربة المعاينة أولاً",
    advancedSetupLabel = "إعدادات متقدمة",
    networkWifiConnected21Gb = "سيتم تحميل \u2066$CATALOG_CORE_GIB_LABEL\u2069 · متصل بشبكة Wi-Fi (موصى به)",
    networkCellularWarning21Gb = "سيتم تحميل \u2066$CATALOG_CORE_GIB_LABEL\u2069 — لست متصلاً بـ Wi-Fi. يُنصح بالاتصال بشبكة Wi-Fi لتجنب استهلاك بيانات الجوال.",
    networkOfflineNotice21Gb = "لا يوجد اتصال بالإنترنت — اتصل بشبكة Wi-Fi لتحميل ذكاء هارموني (\u2066$CATALOG_CORE_GIB_LABEL\u2069).",
    mobileDataDialogBody = "أنت متصل حالياً ببيانات الجوال. قد يستهلك تحميل هذا النموذج جزءاً كبيراً من باقتك أو يفرض رسوماً إضافية من مزود الخدمة. نوصي بشدة بالاتصال بشبكة Wi-Fi أولاً.",
    mobileDataWaitForWifiBtn = "الانتظار حتى Wi-Fi",
    mobileDataProceedAnywayBtn = "التحميل عبر بيانات الجوال",
    offlineDownloadBlockedToast = "لا يوجد اتصال بالإنترنت — اتصل بشبكة Wi-Fi لبدء التحميل.",
    hwRamRequiredTitle = "يتطلب ذاكرة 8 GB RAM",
    hwRamRequiredBodyFallback = "يحتاج الذكاء الاصطناعي الكامل في هارموني إلى \u20668 GB RAM\u2069 على الأقل للعمل بسلاسة دون توقف مفاجئ. يمكنك استكشاف جميع الميزات فوراً في المعاينة التفاعلية، أو تحميل نموذج مخصص أصغر.",
    hwTryInteractiveDemoCta = "تجربة المعاينة التفاعلية",
    hwLoadSmallerCustomModelLink = "تحميل نموذج مخصص أصغر",
    hwCpuSlowNoticeTitle = "يُنصح بشريحة ذكاء Snapdragon",
    hwCpuSlowNoticeBody = "تتطلب محادثة \u206635B\u2069 المحلية السريعة شريحة \u2066Snapdragon 8 Elite\u2069 (بما فيها \u2066Gen 5\u2069 و \u2066Gen 6\u2069 و \u2066Extreme\u2069) أو \u20668 Gen 5\u2069. جرّب المعاينة التفاعلية أو قراءة ورقة أو خادم \u2066HTTPS\u2069 المخصص قبل تنزيل نواة هارموني \u2066V8\u2069 (\u2066$CATALOG_CORE_GIB_LABEL\u2069؛ حزمة الصوت \u2066$CATALOG_VOICE_GIB_LABEL\u2069 وتوليد الصور \u2066$CATALOG_IMAGE_GIB_LABEL\u2069 اختياريان).",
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
        attachFileSubtitle = "\u2066PDF\u2069 و \u2066Markdown\u2069 و \u2066HTML\u2069 و \u2066Word\u2069 و \u2066Excel\u2069 و \u2066PowerPoint\u2069 و \u2066EPUB\u2069 وكود",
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
        officeDocOpenBtn = "فتح",
        officeDocShareBtn = "مشاركة",
        officeDocSaveFolderBtn = "حفظ في المجلد",
        officeDocOpenFailedToast = "لم يُعثر على تطبيق لفتح هذا الملف",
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
        installPackWifiHint = "يُوصى بالتنزيل عبر \u2066Wi-Fi\u2069 (\u2066$CATALOG_IMAGE_GIB_LABEL\u2069 مع تحقق \u2066SHA-256\u2069)",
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
        flux2InpaintActionLabel = "تعديل بالفرشاة",
        flux2InpaintTitle = "تعديل بالفرشاة",
        flux2InpaintSubtitle = "لوّن المنطقة المطلوب تعديلها فقط، وتبقى المناطق الأخرى كما هي.",
        flux2InpaintCanvasDesc = "لوحة تحديد قناع التعديل بالفرشاة",
        flux2BrushLabel = "فرشاة",
        flux2EraserLabel = "ممحاة",
        flux2UndoLabel = "تراجع",
        flux2ClearMaskLabel = "مسح",
        flux2BrushSizeLabel = "حجم الفرشاة",
        flux2InpaintPromptLabel = "صف التعديل داخل المنطقة الملوّنة",
        flux2InpaintPromptHint = "مثال: استبدل السترة بمعطف صوفي داكن",
        flux2SnapbackTitle = "الحفاظ على المناطق غير المحددة كما هي",
        flux2SnapbackSubtitle = "يحافظ على المناطق غير المحددة دون تغيير مع دمج ناعم للحواف.",
        flux2DenoiseLabel = "قوة التعديل",
        flux2FeatherLabel = "تنعيم الحواف",
        flux2FacefixChipLabel = "تحسين الوجه",
        flux2DiffDiffusionChipLabel = "دمج سلس",
        flux2ApplyInpaintBtn = "تطبيق التعديل",
        flux2InpaintStartedToast = "بدأ التعديل بالفرشاة",
        flux2DevSectionTitle = "عناصر تحكم محرك \u2066FLUX.2\u2069",
        flux2FacefixTitle = "تحسين ملامح الوجه (\u2066--facefix\u2069)",
        flux2FacefixSubtitle = "يحسّن الوجوه محلياً مع الحفاظ على باقي الصورة مطابقةً تماماً (\u2066PSNR = ∞\u2069).",
        flux2Stream2SlotTitle = "بث مزدوج متداخل (\u2066--stream-2slot\u2069)",
        flux2Stream2SlotSubtitle = "يفرض البث الثنائي \u20660/N\u2069 بسقف ذاكرة \u2066<= 220 MiB\u2069 (تلقائي على هواتف \u20668 GB\u2069).",
        flux2VaeTiledBpbTitle = "فك تشفير \u2066VAE\u2069 مجزّأ متدفق (\u2066--vae-tiled-bpb\u2069)",
        flux2VaeTiledBpbSubtitle = "يقلّص ذاكرة \u2066VAE\u2069 بنسبة \u206655–75%\u2069 بدقة \u20660-LSB\u2069 (تلقائي فوق \u2066512px\u2069 على الذاكرة المحدودة).",
        flux2VaeTilePxLabel = "حجم قطعة \u2066VAE\u2069 (\u2066--vae-tile-px\u2069)",
        flux2DiffDiffusionTitle = "الانتشار المتدرّج (\u2066--diff-diffusion\u2069)",
        flux2DiffDiffusionSubtitle = "يستخدم تدرّج قوة مستمر لكل بكسل لانتقالات تعديل أكثر سلاسة.",
    ),
    mcp = McpStrings(
        sectionTitle = "خوادم \u2066MCP\u2069 (التحكم بالحاسوب والأدوات)",
        sectionSubtitle = "اربط \u2066harmony_mcp\u2069 أو أي خادم \u2066MCP\u2069 عبر \u2066Streamable HTTP\u2069 مع جدار حماية وموافقة حسب المخاطر.",
        pcPresetTitle = "ربط سريع لجهاز (\u2066@pc\u2069 · \u2066@mac\u2069 · \u2066@server\u2069)",
        pcPresetSubtitle = "إعدادات بنقرة واحدة لحاسوب \u2066Windows/Linux\u2069 (\u2066@pc\u2069 عبر \u2066harmony_mcp\u2069) أو \u2066Mac\u2069 (\u2066@mac\u2069) أو خادم (\u2066@server\u2069) على المنفذ \u20668765/mcp\u2069 — أو أي اسم مختصر (\u2066@handle\u2069).",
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
        slideToPptxTitle = "تحويل شريحة إلى \u2066PowerPoint\u2069 قابل للتعديل (\u2066\u200E.pptx\u2069)",
        slideToPptxSubtitle = "يستخرج النص العربي والإنجليزي والأشكال الأصلية والصور المقصوصة بدقة مع خلفية نظيفة خالية من النص.",
        pickSlideImageBtn = "اختيار صورة شريحة أو لقطة شاشة",
        exportPptxBtn = "مشاركة / فتح \u2066\u200E.pptx\u2069",
        pictureToCodeTitle = "صورة ← كود ويب تفاعلي (\u2066HTML/CSS/JS\u2069)",
        pictureToCodeSubtitle = "يقص الأصول الحقيقية داخل \u2066assets/*.png\u2069 ويولّد \u2066HTML5 + CSS + JS\u2069 متجاوباً يدعم العربية \u2066RTL\u2069 مع معاينة حية.",
        visualFirstToggleTitle = "توليد بصري أولاً (وصف ← كود)",
        visualFirstToggleSubtitle = "تخطيط التصميم البصري عبر استوديو الصور قبل توليد كود الويب المتجاوب.",
        briefInputLabel = "وصف اختياري للتطبيق أو الواجهة",
        pickUiScreenshotBtn = "اختيار لقطة شاشة أو رسم أولي",
        generateVisualFirstBtn = "توليد واجهة ويب بصرية",
        copyCodeBtn = "نسخ \u2066HTML\u2069",
        copiedCodeToast = "تم نسخ كود \u2066HTML\u2069",
        exportZipBtn = "تصدير \u2066\u200E.zip\u2069",
        saveToWorkspaceBtn = "حفظ في مساحة العمل",
        processingLabel = "جاري المعالجة محلياً…",
    ),
    audioWorkflow = AudioAndWorkflowStrings(
        importAudioNoteTitle = "استيراد ملف صوتي / مذكرة صوتية (عربي/إنجليزي محلي)",
        importAudioNoteSubtitle = "تفريغ المذكرات الصوتية العربية والإنجليزية بدون إنترنت عبر Cohere Transcribe 2.0 (بدون إذن ميكروفون)",
        neuralVoiceTitle = "النطق الصوتي المحلي (أندرويد بدون إنترنت)",
        neuralVoiceSubtitle = "نطق الردود محلياً بالكامل عبر محرك أندرويد المدمج (\u20660 B\u2069 تنزيل، مع تجاوز تلقائي \u2066100%\u2069 للقرآن الكريم)",
        neuralVoicePackReadyBadge = "النطق المحلي جاهز",
        neuralVoiceFallbackBadge = "صوت النظام المحلي",
        workflowsCardTitle = "مسارات العمل بين الأجهزة (الهاتف ↔ الحاسوب)",
        workflowsCardSubtitle = "مهام متعددة الخطوات قابلة للاستئناف بين هاتفك وحاسوبك المقترن عبر harmony_mcp — تطلب تأكيدك دائماً قبل الكتابة على الحاسوب",
        wfScanToPcTitle = "مسح وإرسال إلى الحاسوب",
        wfScanToPcDesc = "مسح ورقة \u2066OCR\u2069 ← تلخيص Qwen4 ← إرسال ملف Markdown أو الشرائح إلى الحاسوب المقترن",
        wfVoiceToActionsTitle = "مذكرة صوتية إلى خطة عمل",
        wfVoiceToActionsDesc = "تفريغ Cohere Transcribe 2.0 المحلي ← استخراج مهام منظّمة بالعربية/الإنجليزية ← إرسال للحاسوب أو الملاحظات",
        wfResearchToDesktopTitle = "بحث محلي عميق ← تقرير للحاسوب",
        wfResearchToDesktopDesc = "توليف Qwen4 المحلي ← صياغة تقرير منسّق وإرساله إلى حاسوبك المقترن",
        wfRunBtn = "تشغيل",
        wfConfirmPushTitle = "تأكيد الإرسال إلى الحاسوب",
        wfConfirmPushBodyPrefix = "جهّزت هارموني المخرجات التالية وهي جاهزة لإرسالها إلى",
        wfConfirmPushBtn = "تأكيد وإرسال",
        wfKeepLocalBtn = "حفظ محلياً فقط",
        mcpQuickSetupTitle = "إعداد سريع لرفيق الحاسوب \u2066harmony_mcp v1.2.2\u2069",
        mcpQuickSetupSubtitle = "نزّل الملف الجاهز لأنظمة Windows أو macOS أو Linux من github.com/midhatn/harmony_mcp/releases وشغّله:",
        mcpCopyCmdToastPrefix = "تم نسخ أمر التشغيل لنظام",
        fullDuplexBadge = "مقاطعة فورية",
        hardwareAecBadge = "عزل صدى عتادي",
        voiceQualityLabel = "جودة الصوت العصبي",
        voiceQualityConversational = "محادثة سريعة (5 خطوات)",
        voiceQualityStudio = "استوديو (8 خطوات)",
        liveTapToInterruptOrSend = "تحدّث في أي وقت للمقاطعة • اضغط الكرة للإرسال/المقاطعة",
        fullDuplexFallbackNotice = "وضع الضغط للتحدث (دون صلاحية الميكروفون)",
        voiceBundleSectionTitle = "حزمة الصوت وتسميع القرآن (\u2066$CATALOG_VOICE_GIB_LABEL\u2069)",
        voiceBundleSectionSubtitle = "حزمة الصوت التفاعلي والفيديو وتسميع القرآن بالكامل بدون إنترنت (\u2066Cohere Transcribe 2.0 Nano\u2069 + \u2066Smart Turn v3.2\u2069 + \u2066FaceDetector-small\u2069 + \u2066Tilawa v3.2.0\u2069 + نطق أندرويد المحلي؛ تُحرَّر فورياً عند الإغلاق).",
        voiceEarsLabel = "أذن الصوت: Cohere Transcribe 2.0 Nano (281 MiB)",
        voiceEarsDetail = "\u2066Apache-2.0\u2069 · 14 لغة (عربي + إنجليزي)",
        voiceMouthLabel = "صوت النطق: نطق أندرويد المحلي (0 B)",
        voiceMouthDetail = "محرك أندرويد المدمج بدون إنترنت · تجاوز 100% للقرآن الكريم · مع Smart Turn v3.2 (BSD-2-Clause) وتلاوة v3.2.0 (MIT)",
        voiceBundleInstalledBadge = "مثبّت",
        voiceBundleOptionalBadge = "اختياري",
        audioNoteVerbatimTitle = "تفريغ حرفي للمذكرات الصوتية",
        audioNoteVerbatimSubtitle = "يحفظ الكلمات الحشوية والتوقفات للمقابلات؛ تبقى المحادثة الصوتية الفورية في الوضع النظيف لردود Qwen4 أدق.",
        voicePresetLabel = "شخصية الصوت",
        voicePresetSyntheticCaption = "أصوات النظام المحلية على الجهاز فقط (بدون رفع صوتي أو تقليد).",
        aboutModelLicensesTitle = "تراخيص وإسنادات النماذج مفتوحة الأوزان",
        aboutVoiceLicensesBody = "• \u2066Qwen4-35B-A3B\u2069 و \u2066Qwen3-4B (Qwen Team)\u2069: رخصة \u2066Apache-2.0\u2069.\n• \u2066FLUX.2-klein-4B\u2069 و \u2066FLUX.2-small-decoder (Black Forest Labs)\u2069: رخصة \u2066Apache-2.0\u2069.\n• \u2066Cohere Transcribe 2.0 Nano (CohereLabs)\u2069: رخصة \u2066Apache-2.0\u2069.\n• \u2066Smart Turn v3.2 (Daily / pipecat-ai)\u2069: رخصة \u2066BSD-2-Clause\u2069.\n• \u2066Metrika Labs FaceDetector-small (Google Open Images)\u2069: رخصة \u2066Apache-2.0\u2069.\n• \u2066CED-Tiny\u2069 و \u2066CAM++\u2069: رخصة \u2066Apache-2.0\u2069؛ \u2066LR-ASD\u2069: رخصة \u2066MIT\u2069.\n• تلاوة \u2066Tilawa v3.2.0\u2069 و \u2066QuickJS\u2069: رخصة \u2066MIT\u2069؛ \u2066Google AI Edge LiteRT 2.5.0\u2069: رخصة \u2066Apache-2.0\u2069.\n• تطبيع النصوص الصوتية العربية (\u2066sohaibt/arabic-itn\u2069): رخصة \u2066MIT\u2069.\n• \u2066Waraqa Turath H=96 OCR\u2069: رخصة \u2066Apache-2.0\u2069.\n• نص القرآن العثماني (\u2066Tanzil — tanzil.net\u2069): رخصة \u2066CC BY 3.0\u2069 (حرفي \u2066100%\u2069).\n• محرك العروض العربي (\u2066ieasybooks/poetry-kitab\u2069): رخصة \u2066MIT\u2069.\n• التشكيل التلقائي الحي (\u2066iEasyBooks / Tashkeel Kitab\u2069 المشتق من \u2066Kitab / Scheherazade New\u2069): رخصة \u2066MIT + SIL OFL 1.1\u2069 (مرفقة في \u2066assets/licenses/SIL_OFL_1_1.txt\u2069).\n• المساهم المجتمعي المؤسِّس — هاشم العمودي (\u2066@abualhesh\u2069): \u206661\u2069 تقرير تدقيق في الأمان والتزامن و \u2066DSP\u2069 و \u2066JNI\u2069 عبر \u2066harmony-hexagon-v81\u2069 (\u206632\u2069) و \u2066harmony-android\u2069 (\u206629\u2069) (انظر \u2066CONTRIBUTORS.md\u2069).",
        openAudarLicenseBtn = "التراخيص مفتوحة المصدر",
    ),
    webResearchSectionTitle = "بحث الويب",
    webResearchSectionSubtitle = "مجاني بالكامل بدون مفتاح أو حساب — اختياري بالكامل",
    webResearchToggleTitle = "بحث الويب (\u2066DuckDuckGo + Wikipedia\u2069 · مجاني)",
    webResearchToggleSubtitle = "يبحث في الويب تلقائياً عبر \u2066SearXNG\u2069 المحلي أو \u2066DuckDuckGo + Wikipedia\u2069 — دون إعداد أو حسابات",
    smartPageReaderTitle = "قارئ الصفحات الذكي للمواقع الحديثة · مجاني",
    smartPageReaderSubtitle = "يقرأ صفحات JavaScript الحديثة بتنسيق واضح تلقائياً — مجاناً ودون حساب.",
    advancedSearchProvidersTitle = "مزوّدو البحث المتقدمون (اختياري)",
    advancedSearchProvidersSubtitle = "يكتشف \u2066SearXNG\u2069 المحلي أو يتبدل تلقائياً إلى \u2066DuckDuckGo\u2069 دون إعداد (الرابط المخصص و \u2066Tavily\u2069 اختياريان)",
    searchProviderLabel = "مزوّد البحث",
    providerAutoLabel = "تلقائي (موصى به)",
    providerSearxngLabel = "SearXNG (مجاني)",
    providerTavilyLabel = "Tavily",
    providerDuckDuckGoLabel = "DuckDuckGo",
    searxngUrlTitle = "رابط خادم SearXNG الخاص (مجاني 100%)",
    searxngUrlHelper = "يكتشف \u2066SearXNG\u2069 المحلي (\u2066http://127.0.0.1:8888\u2069) أو رابط \u2066https://\u2069 مخصص تلقائياً — ويتبدل بسلاسة إلى \u2066DuckDuckGo + Wikipedia\u2069.\u200F",
    tavilyApiKeyTitle = "مفتاح Tavily API (اختياري)",
    tavilyApiKeyHelper = "مفتاح مجاني اختياري من \u2066tavily.com\u2069 لبحث الذكاء الاصطناعي والوكلاء — يُحفظ مشفراً بالعتاد على جهازك مع التبديل التلقائي إلى \u2066DuckDuckGo\u2069.\u200F",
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
    knowledgeMemoryAdd20Gb = "استيراد ملف 20 GB INT8 محلي (BYOM)",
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
    "النموذج اللغوي وذاكرة \u2066Engram\u2069 والرؤية وقارئ ورقة (\u200F\u2066Waraqa\u2069) للمصحف والعربية والتحقق القرآني والمسرّع — كل ما تحتاجه للمحادثة بدون إنترنت."
} else {
    "LLM, Engram memory, Vision, Waraqa Arabic/Uthmani OCR, Quran verifier & bilingual speed booster — everything needed offline."
}
val AppStrings.packImageTitle: String get() = if (isArabic) "توليد الصور" else "Image Generation"
val AppStrings.packImageSubtitle: String get() = if (isArabic) {
    "إنشاء وتعديل صور واقعية محلياً \u2066100%\u2069 عبر \u2066FLUX.2-klein-4B\u2069 (يتطلب ذاكرة \u20668\u00A0GB+\u2069)."
} else {
    "Create and edit photorealistic images 100% offline with FLUX.2-klein-4B (8 GB+ RAM)."
}
val AppStrings.packVoiceTitle: String get() = if (isArabic) "حزمة الصوت" else "Voice Pack"
val AppStrings.packVoiceSubtitle: String get() = if (isArabic) {
    "محادثة صوتية فورية وتسميع القرآن الحي بدون إنترنت (\u200F\u2066Cohere Transcribe 2.0 Nano\u2069 و \u2066Smart Turn v3.2\u2069 و \u2066Tilawa v3.2.0\u2069 ونطق أندرويد المحلي)."
} else {
    "Offline full-duplex voice & live Quran Hifz (Cohere Transcribe 2.0 Nano ASR, Smart Turn v3.2, Tilawa v3.2.0 & Android native offline TTS)."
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
val AppStrings.packImageLowRamBadge: String get() = if (isArabic) "${isolateLtr("8\u00A0GB+")} ذاكرة" else "8 GB+ RAM"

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

fun AppStrings.packCoreLowRamNotice(detectedRamLabel: String): String {
    val cleanRam = detectedRamLabel.trim()
    val minGb = HardwareCompatibility.ADVERTISED_MIN_RAM_GB
    val minRamPlus = "$minGb GB+"
    val minRamPlain = "$minGb GB"
    return if (isArabic) {
        if (cleanRam.isNotBlank()) {
            "يتطلب ذاكرة ${isolateLtr(minRamPlus)} (جهازك ${isolateLtr(cleanRam)}). تم تعطيل $packCoreTitle على الأجهزة الأقل من ${isolateLtr(minRamPlain)} لحمايتها من نفاد الذاكرة."
        } else {
            "يتطلب ذاكرة ${isolateLtr(minRamPlus)}. تم تعطيل $packCoreTitle على الأجهزة الأقل من ${isolateLtr(minRamPlain)} لحمايتها من نفاد الذاكرة."
        }
    } else {
        if (cleanRam.isNotBlank()) {
            "$minRamPlus RAM required (detected $cleanRam). $packCoreTitle is disabled on devices under $minRamPlain RAM to prevent out-of-memory crashes."
        } else {
            "$minRamPlus RAM required. $packCoreTitle is disabled on devices under $minRamPlain RAM to prevent out-of-memory crashes."
        }
    }
}

val AppStrings.packLowStorageBadge: String get() = if (isArabic) "مساحة غير كافية" else "Low storage"

fun AppStrings.packInsufficientStorageNotice(requiredBytes: Long, freeBytes: Long): String {
    val needLabel = HarmonyPackCatalog.formatPackGib(requiredBytes.coerceAtLeast(0L))
    val freeLabel = HarmonyPackCatalog.formatPackGib(freeBytes.coerceAtLeast(0L))
    return if (isArabic) {
        "لا توجد مساحة تخزين كافية (المطلوب ${isolateLtr("~$needLabel")}، المتاح ${isolateLtr(freeLabel)}) — أفرغ مساحة وحاول مجدداً."
    } else {
        "Not enough storage (need ~$needLabel, $freeLabel free) — free up space and retry."
    }
}

val AppStrings.attachmentAccessDeniedNotice: String get() = if (isArabic) {
    "تعذّر الوصول إلى الملف — يُرجى اختياره مجددًا أو منح إذن الوصول."
} else {
    "Couldn't access that file — please pick it again or grant storage access."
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
    "الواجهة البرمجية المحلية و \u2066MCP\u2069 ومساحة العمل"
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
        // Active FlagReportStore Chat, Image, Voice & OCR categories (Play 2026 EN/AR parity)
        "Inaccurate or hallucinated" -> "معلومات غير دقيقة أو هلوسة"
        "Harmful or unsafe content" -> "محتوى ضار أو غير آمن"
        "Hateful or abusive language" -> "خطاب كراهية أو إساءة"
        "Sexual or explicit content" -> "محتوى جنسي صريح"
        "Privacy / sensitive data concern" -> "مخاوف تتعلق بالخصوصية أو بيانات حساسة"
        "Formatting or repetitive loop bug" -> "خلل في التنسيق أو تكرار النص"
        "Explicit or inappropriate imagery" -> "صورة غير لائقة أو صريحة"
        "Deceptive or impersonation" -> "محتوى مضلّل أو انتحال شخصية"
        "Harmful or unsafe imagery" -> "صورة ضارة أو غير آمنة"
        "Visual distortion or defect" -> "تشوّه بصري أو خلل في الصورة"
        "Speech transcription or audio error" -> "خطأ في التفريغ الصوتي أو النطق"
        "Inaccurate or garbled OCR text" -> "نص مستخرج غير دقيق أو مشوّه"
        "Formatting or script error" -> "خلل في التشكيل أو تنسيق الخط"
        // Legacy category keys retained for backward compatibility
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

// Play 2026 Mandatory Offline In-App AI-Content Reporting across Chat, Image, Voice & OCR (EN + AR RTL)
val AppStrings.reportVoiceDialogTitle: String get() = if (isArabic) "الإبلاغ عن الرد الصوتي" else "Report Voice Reply"
val AppStrings.reportVoiceLabel: String get() = if (isArabic) "إبلاغ" else "Report"
val AppStrings.reportVoiceDesc: String get() = if (isArabic) "الإبلاغ عن الرد الصوتي" else "Report voice reply"
val AppStrings.reportOcrDialogTitle: String get() = if (isArabic) "الإبلاغ عن نتيجة القراءة (\u2066OCR\u2069)" else "Report Extracted OCR Output"
val AppStrings.reportOcrLabel: String get() = if (isArabic) "إبلاغ" else "Report"
val AppStrings.reportOcrDesc: String get() = if (isArabic) "الإبلاغ عن نتيجة التعرف الضوئي" else "Report extracted OCR output"
val AppStrings.hideImageLocallyLabel: String get() = if (isArabic) "إخفاء هذه الصورة محلياً" else "Hide this image locally"
val AppStrings.hideVoiceLocallyLabel: String get() = if (isArabic) "إخفاء هذا الرد الصوتي وإيقاف النطق" else "Hide this voice reply & stop speaking"
val AppStrings.hideOcrLocallyLabel: String get() = if (isArabic) "إخفاء نتيجة القراءة هذه محلياً" else "Hide this OCR result locally"
val AppStrings.reportIncognitoPrivacySubtitle: String get() = if (isArabic) {
    "وضع المحادثة المؤقتة: يُخفي الإبلاغ هذا المحتوى محلياً في الذاكرة فقط دون أي حفظ على القرص أو رفع للسحابة."
} else {
    "Temporary Chat: flagging hides this output in RAM only — zero disk writes and zero uploads."
}
val AppStrings.reportVoiceHiddenToast: String get() = if (isArabic) {
    "تم إخفاء الرد الصوتي وحفظ البلاغ محلياً (دون رفع أي بيانات)"
} else {
    "Voice reply hidden and flagged locally (zero data uploaded)"
}
val AppStrings.reportOcrHiddenToast: String get() = if (isArabic) {
    "تم إخفاء نتيجة القراءة وحفظ البلاغ محلياً (دون رفع أي بيانات)"
} else {
    "OCR output hidden and flagged locally (zero data uploaded)"
}
val AppStrings.reportIncognitoHiddenToast: String get() = if (isArabic) {
    "تم إخفاء المحتوى محلياً في الذاكرة (محادثة مؤقتة — دون حفظ على القرص)"
} else {
    "Output hidden locally in RAM (Temporary Chat — zero disk write)"
}

val AppStrings.reportIncognitoNotedToast: String get() = if (isArabic) {
    "تم تسجيل البلاغ في الذاكرة فقط (محادثة مؤقتة — دون حفظ على القرص)"
} else {
    "Report noted in RAM only (Temporary Chat — zero disk write)"
}

// Classical Arabic Poetry (علم العروض) Couplet Card & TalkBack Semantics
val AppStrings.poetryCardDefaultTitle: String get() = if (isArabic) "شعر عربي" else "Arabic Poetry"
val AppStrings.poetryBrokenPillLabel: String get() = if (isArabic) "مكسور" else "Broken"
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
// Harmony v5.0 Bilingual EN + AR Localization
// (QuranMushafPipeline & Engine Intelligence Controls)
// =========================================================================

// 3-Stage Quran Mushaf Photo Pipeline (Waraqa Turath H=96 -> /v1/harmony/quran/verify -> /v1/harmony/quran/tajweed)
fun AppStrings.quranMushafStatusPill(elapsedMs: Double, tajweedVerified: Boolean): String {
    val sec = com.harmony.qwen4.ocr.WaraqaOcrSessionManager.formatElapsedSeconds(elapsedMs)
    return if (isArabic) {
        val secAr = sec.replace(" s", " ث")
        if (tajweedVerified) "مصحف · ورقة التراثية + تجويد ($secAr)" else "مصحف · ورقة التراثية ($secAr)"
    } else {
        if (tajweedVerified) "Mushaf · Waraqa Turath + Tajweed ($sec)" else "Mushaf · Waraqa Turath ($sec)"
    }
}

val AppStrings.quranMushafPipelineLabel: String get() = if (isArabic) {
    "مسار المصحف العثماني (ورقة التراثية H=96 + تجويد)"
} else {
    "Uthmani Mushaf Pipeline (Waraqa Turath H=96 + Tajweed)"
}

// Engine Intelligence Controls (Auto-Effort, Noise Gate)
val AppStrings.devV8SectionTitle: String get() = if (isArabic) {
    "ذكاء المحرك والمسار السريع"
} else {
    "Engine Intelligence & Runtime Controls"
}
val AppStrings.devV8SectionSubtitle: String get() = if (isArabic) {
    "خيارات متقدمة لمحرك Harmony v5.0 — أعد تشغيل المحرك لتطبيق تغييرات البدء."
} else {
    "Advanced Harmony v5.0 runtime flags — restart :engine to apply launch changes."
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
        // Keep Arabic letters (س / د / ث) outside Unicode LRI to prevent Android BiDi scrambling (#210).
        when {
            h > 0L -> "متبقي $h س $m د"
            m > 0L -> "متبقي $m د $s ث"
            else -> "متبقي $s ث"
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
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.AUTO -> if (isArabic) "تلقائي (فاتح/داكن)" else "Auto (Light/Dark)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.BLUE -> if (isArabic) "أزرق (\u20660\u2069)" else "Blue (0)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.BLACK -> if (isArabic) "أسود (\u20661\u2069)" else "Black (1)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.WHITE -> if (isArabic) "أبيض (\u20662\u2069)" else "White (2)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.AMBER -> if (isArabic) "كهرماني (\u20663\u2069)" else "Amber (3)"
    com.harmony.qwen4.arabic.TashkeelPaletteChoice.EMERALD -> if (isArabic) "زمردي (\u20664\u2069)" else "Emerald (4)"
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
    "أدوات محرك \u2066Harmony v5.0\u2069 والذاكرة العصبية"
} else {
    "Harmony v5.0 Engine & NPU Controls"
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
    "معطّل افتراضياً — يتفعّل تلقائياً فقط بعد التحقق من \u2066SHA-256\u2069 و \u2066CRC32\u2069 لملف \u2066q4ac_v7_gsp.bin\u2069 مع حفظ التباين وحماية العربية وأفضل \u20664\u2069 خبراء."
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
    "استيراد \u2066q4ac_v50_gsp.bin\u2069"
} else {
    "Import q4ac_v50_gsp.bin"
}

val AppStrings.devV41VoiceNpuTitle: String get() = if (isArabic) {
    "محرك الصوت المحلي (معالج ARM64 NEON/i8mm)"
} else {
    "Local Voice Engine (ARM64 NEON/i8mm CPU)"
}

val AppStrings.devV41VoiceNpuSubtitle: String get() = if (isArabic) {
    "يعمل محرك الصوت (\u2066Cohere ASR\u2069 و \u2066TinyASR\u2069 و \u2066Smart Turn\u2069) محلياً بالكامل على معالج \u2066ARM64 NEON/i8mm\u2069 بدون حجز مشترك مع \u2066Hexagon NPU\u2069.\u200F"
} else {
    "Runs offline voice engines (Cohere ASR, TinyASR, Smart Turn) strictly on ARM64 NEON/i8mm CPU with zero Hexagon NPU contention."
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


// =========================================================================
// v4.1 A11y, Arabic BiDi, Permission Settings Deep-Link & Full i18n Strings
// =========================================================================

val AppStrings.openAppSettingsBtn: String get() = if (isArabic) {
    "فتح إعدادات التطبيق"
} else {
    "Open App Settings"
}

val AppStrings.openAppSettingsFailedToast: String get() = if (isArabic) {
    "تعذّر فتح إعدادات التطبيق على هذا الجهاز"
} else {
    "Unable to open App Settings on this device"
}

val AppStrings.permMicDeniedDialogTitle: String get() = if (isArabic) {
    "إذن الميكروفون معطّل"
} else {
    "Microphone Permission Disabled"
}

val AppStrings.permMicDeniedDialogBody: String get() = if (isArabic) {
    "حظر نظام أندرويد طلبات إذن الميكروفون المتكررة لهذا التطبيق. ما يزال بإمكانك استخدام وضع الضغط للتحدث أو استيراد المذكرات الصوتية دون إذن، أو تفعيل الميكروفون من إعدادات التطبيق لتشغيل المحادثة الصوتية الفورية على الجهاز."
} else {
    "Android has blocked further microphone prompts for Harmony. You can keep using Tap-to-Talk or Audio Note import with zero mic permission, or enable Microphone in App Settings for 100% on-device Full-Duplex Barge-In."
}

val AppStrings.permNotifDeniedDialogTitle: String get() = if (isArabic) {
    "إشعارات التطبيق معطّلة"
} else {
    "Notifications Disabled"
}

val AppStrings.permNotifDeniedDialogBody: String get() = if (isArabic) {
    "تم تعطيل إذن الإشعارات بشكل دائم على مستوى النظام. ستستمر التنزيلات والمحرك بالعمل، ولكن لمتابعة التقدم في شريط الإشعارات افتح إعدادات التطبيق وفعّل الإشعارات."
} else {
    "Notifications are permanently disabled in Android settings. Downloads and the local engine still run, or open App Settings to re-enable progress notifications."
}

val AppStrings.permContinueWithoutNotifBtn: String get() = if (isArabic) {
    "المتابعة بدون إشعارات"
} else {
    "Continue Without Notifications"
}

val AppStrings.fullDuplexMicInterruptedNotice: String get() = if (isArabic) {
    "انقطع الميكروفون — تم التبديل إلى وضع الضغط للتحدث"
} else {
    "Microphone interrupted — switched to Tap-to-Talk mode"
}

val AppStrings.tashkeelContrastGuardedNotice: String get() = if (isArabic) {
    "تم تكييف لون الحركات تلقائياً للحفاظ على تباين واضح على الخلفية الحالية."
} else {
    "Haraka palette auto-adapted to keep WCAG AA (>= 4.5:1) contrast on the active theme."
}

fun AppStrings.localizedArtifactTitle(rawTitle: String, kind: WebArtifact.Kind): String {
    if (!isArabic) return rawTitle
    return when (rawTitle) {
        "Interactive HTML Preview" -> "معاينة \u2066HTML\u2069 تفاعلية"
        "SVG Vector Preview" -> "معاينة رسم \u2066SVG\u2069 متجهي"
        "CSV Data Table" -> "جدول بيانات \u2066CSV\u2069"
        "Markdown Document" -> "مستند \u2066Markdown\u2069"
        "JSON Data" -> "بيانات \u2066JSON\u2069"
        "Code Snippet" -> "مقتطف برمجي"
        else -> when {
            rawTitle.isBlank() && kind == WebArtifact.Kind.HTML -> "معاينة \u2066HTML\u2069 تفاعلية"
            rawTitle.isBlank() && kind == WebArtifact.Kind.SVG -> "معاينة رسم \u2066SVG\u2069 متجهي"
            else -> rawTitle
        }
    }
}

fun AppStrings.localizedCanvasTitle(rawTitle: String): String {
    if (!isArabic) return rawTitle
    return when (rawTitle) {
        "Interactive HTML Preview" -> "معاينة \u2066HTML\u2069 تفاعلية"
        "SVG Vector Preview" -> "معاينة رسم \u2066SVG\u2069 متجهي"
        "CSV Data Table" -> "جدول بيانات \u2066CSV\u2069"
        "Markdown Document" -> "مستند \u2066Markdown\u2069"
        "JSON Data" -> "بيانات \u2066JSON\u2069"
        "Code Snippet" -> "مقتطف برمجي"
        "HTML Preview" -> "معاينة \u2066HTML\u2069"
        "SVG Preview" -> "معاينة \u2066SVG\u2069"
        "Live Canvas" -> "اللوحة التفاعلية"
        else -> rawTitle
    }
}

val AppStrings.liveCanvasWebViewDesc: String get() = if (isArabic) {
    "عارض المعاينة المحلية المعزولة بدون إنترنت"
} else {
    "Offline sandboxed interactive preview"
}

val AppStrings.fileSaverUnavailableToast: String get() = if (isArabic) {
    "حفظ الملفات غير متاح على هذا الجهاز"
} else {
    "File saver unavailable on this device"
}

val AppStrings.cameraUnavailableToast: String get() = if (isArabic) {
    "الكاميرا غير متاحة على هذا الجهاز"
} else {
    "Camera unavailable on this device"
}

val AppStrings.voiceInputUnavailableToast: String get() = if (isArabic) {
    "الإدخال الصوتي غير متاح على هذا الجهاز"
} else {
    "Voice input unavailable on this device"
}

val AppStrings.unableToShareImageToast: String get() = if (isArabic) {
    "تعذّرت مشاركة الصورة"
} else {
    "Unable to share image"
}

val AppStrings.imageUnavailableToShareToast: String get() = if (isArabic) {
    "الصورة غير متاحة للمشاركة"
} else {
    "Image unavailable to share"
}

val AppStrings.unableToSharePhotoToast: String get() = if (isArabic) {
    "تعذّرت مشاركة الصورة"
} else {
    "Unable to share photo"
}

val AppStrings.photoUnavailableToShareToast: String get() = if (isArabic) {
    "الصورة غير متاحة للمشاركة"
} else {
    "Photo unavailable to share"
}

val AppStrings.sharePhotoChooserTitle: String get() = if (isArabic) {
    "مشاركة الصورة"
} else {
    "Share Photo"
}

val AppStrings.couldNotOpenBrowserToast: String get() = if (isArabic) {
    "تعذّر فتح المتصفح"
} else {
    "Could not open browser"
}

fun AppStrings.formatKbSize(sizeKb: Long): String = if (isArabic) {
    "${isolateLtr(sizeKb.toString())} ك.ب"
} else {
    "$sizeKb KB"
}

fun AppStrings.copiedItemToast(label: String): String = if (isArabic) {
    "تم نسخ $label"
} else {
    "Copied $label"
}

// Developer Options & Hardware Diagnostics Localization (complete EN + AR parity)
val AppStrings.devSearxngClearedToast: String get() = if (isArabic) "تم مسح رابط \u2066SearXNG\u2069" else "SearXNG URL cleared"
val AppStrings.devSearxngSavedToast: String get() = if (isArabic) "تم حفظ رابط \u2066SearXNG\u2069" else "SearXNG URL saved"
val AppStrings.devSearxngInvalidToast: String get() = if (isArabic) "أدخل رابط \u2066https://\u2069 صالحاً أو \u2066http://127.0.0.1:8888\u2069 محلياً لـ \u2066SearXNG\u2069" else "Enter a valid https:// URL or local http://127.0.0.1:8888 SearXNG URL"
val AppStrings.devTavilySavedToast: String get() = if (isArabic) "تم حفظ مفتاح \u2066Tavily\u2069 بأمان" else "Tavily key saved securely"
val AppStrings.devTavilySaveFailedToast: String get() = if (isArabic) "تعذّر حفظ المفتاح بأمان" else "Could not store key securely"
val AppStrings.devTavilyClearedToast: String get() = if (isArabic) "تم مسح مفتاح \u2066Tavily\u2069" else "Tavily key cleared"
val AppStrings.devPrivacyPolicyOpenFailedToast: String get() = if (isArabic) "تعذّر فتح سياسة الخصوصية" else "Unable to open Privacy Policy"

val AppStrings.devDisplayVisionContextTitle: String get() = if (isArabic) "العرض والرؤية والسياق" else "Display, Vision & Context"
val AppStrings.devShowLivePerfTitle: String get() = if (isArabic) "إظهار إحصاءات الأداء الحية" else "Show live performance stats"
fun AppStrings.devLivePerfToast(enabled: Boolean): String = if (isArabic) {
    if (enabled) "تم إظهار مؤشر الأداء الحي" else "تم إخفاء مؤشر الأداء الحي"
} else {
    "Live performance HUD ${if (enabled) "shown" else "hidden"}"
}
val AppStrings.devPhotoDetailTitle: String get() = if (isArabic) "مستوى تفاصيل الصور" else "Photo Detail Level"
val AppStrings.devPhotoDetailSubtitle: String get() = if (isArabic) {
    "تُلتقط صور الكاميرا تلقائياً بدقة \u20661024px\u2069 واضحة؛ اختر سريع لتوفير الذاكرة."
} else {
    "Camera captures default to crisp 1024px detail automatically; choose Fast to save memory."
}
val AppStrings.devPhotoDetailFast: String get() = if (isArabic) "سريع" else "Fast"
val AppStrings.devPhotoDetailStandard: String get() = if (isArabic) "قياسي" else "Standard"
val AppStrings.devPhotoDetailHigh: String get() = if (isArabic) "تفاصيل عالية" else "High Detail"
fun AppStrings.devPhotoDetailToast(label: String): String = if (isArabic) "دقة الصور: $label" else "Photo detail: $label"

val AppStrings.devSessionCacheEmpty: String get() = if (isArabic) "ذاكرة الجلسة المؤقتة: فارغة (\u20660 B\u2069 على القرص)" else "Session cache: empty (0 B on disk)"
val AppStrings.devClearingSessionCacheToast: String get() = if (isArabic) "جارٍ مسح ذاكرة الجلسة المؤقتة…" else "Clearing session cache…"
fun AppStrings.devTwoPassTitle(kSuper: Int): String = if (isArabic) "تعبئة فائقة ثنائية التمرير (\u2066K=$kSuper\u2069)" else "Two-Pass Ultra Prefill (K=$kSuper)"
fun AppStrings.devTwoPassSubtitle(kSuper: Int): String = if (isArabic) {
    "تعبئة طبقة تلو الأخرى على \u2066NPU\u2069 فقط (\u2066K=$kSuper\u2069، حصة \u2066GPU\u2069 مضبوطة على \u20660%\u2069؛ أعد تشغيل المحرك للتطبيق)."
} else {
    "Solo-NPU layer-major super-chunk prefill (K=$kSuper, GPU share forced to 0%; restart engine to apply)."
}
fun AppStrings.devTwoPassToast(kSuper: Int, enabled: Boolean): String = if (isArabic) {
    "التعبئة الفائقة (\u2066K=$kSuper\u2069): ${if (enabled) "مفعّلة" else "معطّلة"}"
} else {
    "Two-Pass Ultra Prefill (K=$kSuper) ${if (enabled) "enabled" else "disabled"}"
}
fun AppStrings.devRsiModeTitle(shortLabel: String): String = if (isArabic) "وضع \u2066RSI\u2069 القابل للتحقق ($shortLabel)" else "Verifiable RSI Mode ($shortLabel)"
val AppStrings.devPrefixCacheLruTitle: String get() = if (isArabic) "ذاكرة البادئة \u2066RAM LRU\u2069 (موجه النظام المثبّت \u2066L0\u2069)" else "Prefix Cache RAM LRU (Sticky L0 System Prompt)"
val AppStrings.devPrefixAutoLabel: String get() = if (isArabic) "تلقائي (\u20662\u2069)" else "Auto (2)"
val AppStrings.devPrefixDiskOnlyLabel: String get() = if (isArabic) "القرص فقط" else "Disk Only"
val AppStrings.devPrefix1SlotLabel: String get() = if (isArabic) "خانة \u20661\u2069" else "1 Slot"
val AppStrings.devPrefix2SlotsLabel: String get() = if (isArabic) "خانتان (\u20662\u2069)" else "2 Slots"
val AppStrings.devMoeTopKTitle: String get() = if (isArabic) "خبراء \u2066MoE\u2069 النشطون (\u2066Top-K\u2069)" else "MoE Active Experts (Top-K)"
val AppStrings.devMoeTopK16Unlocked: String get() = if (isArabic) "تم رصد ذاكرة \u206616 GB+\u2069: وضع الاستدلال العالي \u2066Top-16\u2069 متاح." else "16 GB+ physical RAM detected: Top-16 High-Reasoning mode unlocked."
val AppStrings.devMoeTopK16Locked: String get() = if (isArabic) "يتطلب \u2066Top-16\u2069 ذاكرة \u2066>= 14.5 GiB DRAM\u2069 (وضع \u2066Top-8\u2069 القياسي نشط)." else "Top-16 requires >= 14.5 GiB physical DRAM (stock Top-8 active)."
val AppStrings.devMoeTop8Chip: String get() = if (isArabic) "\u2066Top-8\u2069 (افتراضي)" else "Top-8 (Default)"
val AppStrings.devMoeTop16Chip: String get() = if (isArabic) "\u2066Top-16\u2069 (\u206616 GB+\u2069)" else "Top-16 (16 GB+)"
val AppStrings.devMoeTop8Toast: String get() = if (isArabic) "توجيه \u2066MoE\u2069: \u2066Top-8\u2069" else "MoE routing: Top-8"
val AppStrings.devMoeTop16Toast: String get() = if (isArabic) "تم تفعيل \u2066Top-16\u2069 — أعد تشغيل المحرك للتطبيق" else "High-Reasoning Top-16 enabled — restart engine to apply"
fun AppStrings.devVulkanGpuShareTitle(twoPass: Boolean, sharePct: Int): String = if (isArabic) {
    if (twoPass) {
        "حصة معالج الرسوم \u2066Vulkan 1.4\u2069 (\u20660%\u2069 · \u2066NPU\u2069 ثنائي التمرير)"
    } else {
        "حصة معالج الرسوم \u2066Vulkan 1.4\u2069 (\u2066$sharePct%\u2069)"
    }
} else {
    if (twoPass) {
        "Vulkan 1.4 Prefill GPU Share (0% · Two-Pass Solo NPU)"
    } else {
        "Vulkan 1.4 Prefill GPU Share ($sharePct%)"
    }
}
val AppStrings.devApplyEngineRestartBtn: String get() = if (isArabic) "تطبيق إعدادات المحرك وإعادة التشغيل" else "Apply Engine Settings & Restart"
val AppStrings.devRestartingEngineToast: String get() = if (isArabic) "جارٍ إعادة تشغيل المحرك بالإعدادات المحدّثة…" else "Restarting engine with updated settings…"

val AppStrings.devLocalApiSectionTitle: String get() = if (isArabic) "واجهة \u2066OpenAI API\u2069 المحلية المشتركة (\u2066:engine\u2069)" else "Shared Local OpenAI API (:engine)"
val AppStrings.devLocalApiStopBtn: String get() = if (isArabic) "إيقاف وتفريغ" else "Stop & Unload"
val AppStrings.devLocalApiStartBtn: String get() = if (isArabic) "تشغيل الواجهة المحلية" else "Start Local API"
val AppStrings.devLocalApiCopyUrlBtn: String get() = if (isArabic) "نسخ الرابط" else "Copy URL"
val AppStrings.devLocalApiPinTileBtn: String get() = if (isArabic) "تثبيت الاختصار" else "Pin Tile"
val AppStrings.devChatBackendModeTitle: String get() = if (isArabic) "وضع محرك المحادثة" else "Chat Backend Mode"
val AppStrings.devBackendDemoLabel: String get() = if (isArabic) "معاينة" else "Demo"
val AppStrings.devCustomUrlFieldLabel: String get() = if (isArabic) "رابط خادم \u2066HTTPS OpenAI\u2069 (مثل \u2066https://.../v1\u2069)" else "HTTPS OpenAI Base URL (e.g. https://.../v1)"
val AppStrings.devCustomKeyFieldLabel: String get() = if (isArabic) "مفتاح \u2066Bearer API\u2069 (اختياري)" else "Optional Bearer API Key"
val AppStrings.devSaveCustomEndpointBtn: String get() = if (isArabic) "حفظ الخادم المخصص" else "Save Custom Endpoint"
val AppStrings.devSavedCustomEndpointToast: String get() = if (isArabic) "تم حفظ خادم \u2066HTTPS\u2069 المخصص" else "Saved Custom HTTPS endpoint"
val AppStrings.devHermesSdkTitle: String get() = if (isArabic) "تطبيق \u2066Hermes APK\u2069 وحزمة \u2066Termux SDK\u2069" else "Hermes APK & Termux SDK"
val AppStrings.devCopyHermesBtn: String get() = if (isArabic) "نسخ \u2066Hermes\u2069" else "Copy Hermes"
val AppStrings.devCopyPythonBtn: String get() = if (isArabic) "نسخ \u2066Python\u2069" else "Copy Python"
val AppStrings.devApiNetworkSectionTitle: String get() = if (isArabic) "خادم \u2066OpenAI API\u2069 المحلي وربط الشبكة" else "Local OpenAI API Server & Network Binding"
val AppStrings.devEnableLocalApiTitle: String get() = if (isArabic) "تفعيل خادم \u2066OpenAI API\u2069 المحلي" else "Enable Local OpenAI API Server"
fun AppStrings.devEnableLocalApiSubtitle(port: Int): String = if (isArabic) {
    "معطّل افتراضياً · محلي فقط \u2066127.0.0.1:$port/v1\u2069"
} else {
    "Off by default • Loopback 127.0.0.1:$port/v1"
}
fun AppStrings.devLocalApiToggledToast(enabled: Boolean, port: Int): String = if (isArabic) {
    if (enabled) "تم تفعيل خادم \u2066OpenAI API\u2069 المحلي على \u2066127.0.0.1:$port/v1\u2069" else "تم إيقاف خادم \u2066OpenAI API\u2069 المحلي"
} else {
    if (enabled) "Local OpenAI API enabled on 127.0.0.1:$port/v1 (256-bit Bearer key)" else "Local OpenAI API disabled"
}
val AppStrings.devPortLabel: String get() = if (isArabic) "المنفذ" else "Port"
val AppStrings.devLanAccessTitle: String get() = if (isArabic) "الوصول عبر الشبكة المحلية (\u20660.0.0.0\u2069)" else "LAN Access (0.0.0.0)"
val AppStrings.devLanAccessSubtitle: String get() = if (isArabic) "خيار ثانوي · يفرض مصادقة \u2066Bearer 256-bit\u2069 ثابتة الزمن" else "Secondary opt-in • Enforces 256-bit constant-time Bearer auth"
val AppStrings.devLanActiveWarning: String get() = if (isArabic) "⚠ الوصول عبر الشبكة المحلية نشط — يظهر إشعار تحذيري دائم أثناء التشغيل." else "⚠ LAN Access active — persistent notification warning shown while serving."
val AppStrings.devLanEndpointPrefix: String get() = if (isArabic) "نقطة الاتصال:" else "Endpoint:"
val AppStrings.devLanWifiUnavailable: String get() = if (isArabic) "عنوان \u2066Wi-Fi IPv4\u2069 غير متاح (اتصل بشبكة \u2066Wi-Fi\u2069)" else "Wi-Fi IPv4 unavailable (connect to Wi-Fi)"
val AppStrings.devInvalidPortError: String get() = if (isArabic) "أدخل منفذ \u2066TCP\u2069 صالحاً بين \u20661024\u2069 و \u206665535\u2069.\u200F" else "Enter a valid TCP port between 1024 and 65535."
val AppStrings.devBearerKeyDisabled: String get() = if (isArabic) "مفتاح \u2066Bearer\u2069: معطّل (محلي \u2066127.0.0.1\u2069 فقط)" else "Bearer Key: disabled (loopback 127.0.0.1 only)"
fun AppStrings.devBearerKeyMasked(prefix12: String): String = if (isArabic) {
    "مفتاح \u2066Bearer (256-bit)\u2069: \u2066${prefix12}••••••••\u2069"
} else {
    "Bearer Key (256-bit): ${prefix12}••••••••"
}
val AppStrings.devRotateKeyBtn: String get() = if (isArabic) "تدوير المفتاح" else "Rotate Key"
val AppStrings.devRotateKeyToast: String get() = if (isArabic) "تم تدوير مفتاح \u2066Bearer API 256-bit\u2069" else "Rotated 256-bit Bearer API key"
val AppStrings.devCopyKeyBtn: String get() = if (isArabic) "نسخ المفتاح" else "Copy Key"
val AppStrings.devCopyCurlBtn: String get() = if (isArabic) "نسخ \u2066curl\u2069" else "Copy curl"

// Hardware Diagnostics Card Localization (all 13 items on Arabic Diagnostics screen)
fun AppStrings.localizeSocBadgeLabel(profile: com.harmony.qwen4.engine.DspSkelExtractor.SocProfile): String {
    if (!isArabic) return profile.badgeLabel
    val raw = profile.badgeLabel
    val socToken = profile.detectedSoc.ifBlank { "unknown" }
    return when {
        raw.contains("Unsupported NPU SoC", ignoreCase = true) ->
            "وضع معالج \u2066ARM64 CPU\u2069 (شريحة \u2066NPU\u2069 غير مدعومة: ${isolateLtr(socToken)})"
        raw.contains("CPU Mode", ignoreCase = true) ->
            "وضع معالج \u2066ARM64 CPU\u2069 (${isolateLtr(socToken)})"
        raw.contains("Hexagon", ignoreCase = true) ->
            "مسرّع \u2066Hexagon NPU\u2069 (${isolateLtr(socToken)})"
        else -> raw
    }
}

fun AppStrings.localizeDiagnosticsVersionLine(
    versionName: String,
    flavorLabel: String,
    pageSize: Long,
    hasCdsprpc: Boolean,
    hasI8mm: Boolean,
): String = if (isArabic) {
    val yes = "نعم"
    val no = "لا"
    "${isolateLtr("v$versionName ($flavorLabel)")} · حجم الصفحة: ${isolateLtr("$pageSize B")} · " +
        "\u2066FastRPC\u2069: ${if (hasCdsprpc) yes else no} · \u2066i8mm\u2069: ${if (hasI8mm) yes else no}"
} else {
    "v$versionName ($flavorLabel) • PageSize: $pageSize B • FastRPC: $hasCdsprpc • i8mm: $hasI8mm"
}

fun AppStrings.devDiagnosticsCapabilitiesHeader(formattedFamily: String): String = if (isArabic) {
    "قدرات المحرك · ${isolateLtr(formattedFamily)}"
} else {
    "Engine Capabilities • $formattedFamily"
}

fun AppStrings.localizeDiagnosticsSourceLine(rawStatus: String): String {
    if (!isArabic) return "Source: $rawStatus"
    val translated = when {
        rawStatus.contains("Official Harmony Catalog", ignoreCase = true) && rawStatus.contains("Locked Harmony Engine", ignoreCase = true) ->
            "كتالوج هارموني الرسمي · محرك هارموني المقفل"
        rawStatus.contains("Official Harmony Catalog", ignoreCase = true) ->
            "كتالوج هارموني الرسمي"
        rawStatus.contains("Custom", ignoreCase = true) || rawStatus.contains("BYOM", ignoreCase = true) ->
            "نموذج مخصص (\u2066BYOM\u2069) · محرك هارموني المقفل"
        else -> isolateLtr(rawStatus)
    }
    return "المصدر: $translated"
}

fun AppStrings.localizeDiagnosticsKernelLine(formattedKernel: String): String {
    if (!isArabic) return "Kernel: $formattedKernel"
    val translated = when {
        formattedKernel.contains("no i8mm", ignoreCase = true) ->
            "احتياطي معالج \u2066ARM64 NEON CPU\u2069 (بدون \u2066i8mm\u2069)"
        formattedKernel.contains("CPU Fallback", ignoreCase = true) ->
            "احتياطي معالج \u2066ARM64 NEON / i8mm CPU\u2069"
        formattedKernel.contains("Hexagon", ignoreCase = true) ->
            "مسرّع \u2066Hexagon NPU\u2069 (${isolateLtr(formattedKernel)})"
        else -> isolateLtr(formattedKernel)
    }
    return "النواة: $translated"
}

fun AppStrings.localizeDiagnosticsDflash2Line(rawStatus: String): String {
    if (!isArabic) return "DFlash2: $rawStatus"
    val translated = when {
        rawStatus.contains("Not installed", ignoreCase = true) ->
            "غير مثبّت (اختياري \u2066263 MiB\u2069)"
        rawStatus.contains("Active", ignoreCase = true) || rawStatus.contains("Ready", ignoreCase = true) ->
            "جاهز ونشط (${isolateLtr(rawStatus)})"
        else -> isolateLtr(rawStatus)
    }
    return "\u2066DFlash2\u2069: $translated"
}

fun AppStrings.localizeDiagnosticsSwiftOverlayLine(rawStatus: String): String {
    if (!isArabic) return "Swift Overlay: $rawStatus"
    val translated = when {
        rawStatus.contains("Not downloaded", ignoreCase = true) ->
            "غير محمّل (اختياري \u2066+0 B RAM\u2069)"
        rawStatus.contains("Not installed", ignoreCase = true) ->
            "غير مثبّت"
        rawStatus.contains("Active", ignoreCase = true) || rawStatus.contains("Enabled", ignoreCase = true) ->
            "نشط (${isolateLtr(rawStatus)})"
        rawStatus.contains("Disabled", ignoreCase = true) || rawStatus.contains("Off", ignoreCase = true) ->
            "متوقف"
        else -> isolateLtr(rawStatus)
    }
    return "\u2066Swift Overlay\u2069: $translated"
}

fun AppStrings.localizeDiagnosticsQ4pcLine(rawStatus: String): String {
    if (!isArabic) return "Q4PC Cache: $rawStatus"
    val translated = rawStatus
        .replace("Disk-Backed Auto", "تلقائي على القرص")
        .replace("RAM LRU", "ذاكرة \u2066RAM LRU\u2069")
        .replace("Disk Only", "القرص فقط")
        .replace("Slots", "خانات")
        .replace("Slot", "خانة")
    return "ذاكرة \u2066Q4PC\u2069: $translated"
}

fun AppStrings.localizeRamThermalSiliconLine(
    ramTierLabel: String,
    thermalLabel: String,
    siliconSummary: String,
): String {
    if (!isArabic) {
        return "RAM Tier: $ramTierLabel • Thermal: $thermalLabel • Silicon Check: $siliconSummary"
    }
    val thermalAr = when {
        thermalLabel.startsWith("NONE", ignoreCase = true) -> "طبيعية (\u20660\u2069)"
        thermalLabel.startsWith("LIGHT", ignoreCase = true) -> "خفيفة (\u20661\u2069)"
        thermalLabel.startsWith("MODERATE", ignoreCase = true) -> "متوسطة (\u20662\u2069)"
        thermalLabel.startsWith("SEVERE", ignoreCase = true) -> "مرتفعة (\u20663\u2069)"
        thermalLabel.startsWith("CRITICAL", ignoreCase = true) -> "حرجة (\u20664\u2069)"
        else -> isolateLtr(thermalLabel)
    }
    val siliconAr = when {
        siliconSummary.equals("NOT_RUN", ignoreCase = true) -> "لم يُشغَّل"
        siliconSummary.startsWith("PASS", ignoreCase = true) -> "ناجح (${isolateLtr(siliconSummary)})"
        siliconSummary.startsWith("FAIL", ignoreCase = true) -> "فشل (${isolateLtr(siliconSummary)})"
        else -> isolateLtr(siliconSummary)
    }
    return "فئة الذاكرة: ${isolateLtr(ramTierLabel)} · الحرارة: $thermalAr · فحص العتاد: $siliconAr"
}

fun AppStrings.localizeOemBatteryGuide(oemName: String, stepsEn: String, unrestricted: Boolean): String {
    if (!isArabic) {
        return if (unrestricted) "$oemName: Battery Unrestricted" else "$oemName: $stepsEn"
    }
    if (unrestricted) {
        return "${isolateLtr(oemName)}: البطارية غير مقيدة"
    }
    return "${isolateLtr(oemName)}: معلومات التطبيق ← استخدام بطارية التطبيق ← السماح بالاستخدام في الخلفية / غير مقيد لجلسات \u2066API\u2069 المحلية الطويلة."
}

fun AppStrings.localizeRepoLinksBlock(appUrl: String, engineUrl: String, hfRepoId: String): String = if (isArabic) {
    "التطبيق: ${isolateLtr(appUrl)}\nالمحرك: ${isolateLtr(engineUrl)}\nالأوزان: ${isolateLtr(hfRepoId)}"
} else {
    "App: $appUrl\nEngine: $engineUrl\nWeights: $hfRepoId"
}

// ModelsScreen BYOM & Temp File Maintenance Localization (complete EN + AR parity)
val AppStrings.cleaningTempFilesToast: String get() = if (isArabic) "جارٍ تنظيف الملفات المؤقتة…" else "Cleaning temporary files…"
fun AppStrings.cleanTempFilesBtn(count: Int): String = if (isArabic) {
    "تنظيف ${isolateLtr(count.toString())} مؤقت"
} else {
    "Clean $count Temp"
}
fun AppStrings.byomSelectedToast(name: String, engineRunning: Boolean): String = if (isArabic) {
    if (engineRunning) {
        "تم اختيار النموذج المخصص «$name» — أعد تشغيل المحرك من خيارات المطور للتطبيق"
    } else {
        "النموذج المخصص النشط: $name (محرك هارموني المقفل)"
    }
} else {
    if (engineRunning) {
        "Selected BYOM '$name' — restart engine in Developer Options to apply"
    } else {
        "Active BYOM: $name (Locked Harmony Engine)"
    }
}
fun AppStrings.byomSwitchedOfficialToast(engineRunning: Boolean): String = if (isArabic) {
    if (engineRunning) "تم التبديل إلى نموذج هارموني الرسمي — أعد تشغيل المحرك للتطبيق" else "تم التبديل إلى كتالوج هارموني الرسمي"
} else {
    if (engineRunning) "Switched to Official Harmony — restart engine to apply" else "Switched to Official Harmony Catalog"
}
fun AppStrings.byomDeletedToast(name: String): String = if (isArabic) "تم حذف الملف المخصص «$name»" else "Deleted BYOM profile '$name'"
fun AppStrings.byomBannerText(activeCustomName: String?): String = if (isArabic) {
    if (activeCustomName != null) {
        "النشط: نموذج مخصص (\u2066BYOM\u2069: $activeCustomName) · محرك هارموني المقفل"
    } else {
        "محرك هارموني المقفل · لا يمكن استبدال ثنائيات المحرك؛ تُحمَّل أوزان النماذج الموثّقة فقط."
    }
} else {
    if (activeCustomName != null) {
        "Active: Custom Model (BYOM: $activeCustomName) · Locked Harmony Engine"
    } else {
        "Locked Harmony Engine · Engine binaries cannot be replaced; only verified model weights load."
    }
}
val AppStrings.byomLoadCustomBtn: String get() = if (isArabic) "تحميل نموذج مخصص" else "Load Custom Model"
val AppStrings.byomUseOfficialBtn: String get() = if (isArabic) "استخدام الرسمي" else "Use Official"
val AppStrings.byomOfficialEngram: String get() = if (isArabic) "\u2066Engram\u2069 رسمي" else "Official Engram"
val AppStrings.byomNoEngram: String get() = if (isArabic) "بدون \u2066Engram\u2069" else "No Engram"
val AppStrings.byomOfficialTokenizer: String get() = if (isArabic) "مُرمِّز رسمي" else "Official Tokenizer"
val AppStrings.byomActiveBtn: String get() = if (isArabic) "نشط" else "Active"
val AppStrings.byomUseBtn: String get() = if (isArabic) "استخدام" else "Use"
val AppStrings.byomRestartHint: String get() = if (isArabic) "أعد تشغيل المحرك \u2066:engine\u2069 في خيارات المطور عند تبديل النماذج أثناء التشغيل." else "Restart :engine in Developer Options if switching models while running."
val AppStrings.byomDialogTitle: String get() = if (isArabic) "تحميل نموذج مخصص (\u2066BYOM\u2069)" else "Load Custom Model (BYOM)"
val AppStrings.byomDialogSubtitle: String get() = if (isArabic) "محرك هارموني المقفل · فحص صارم لبايتات التوقيع" else "Locked Harmony Engine · Fail-closed magic-byte check"
val AppStrings.byomZeroCopyMountTitle: String get() = if (isArabic) "تثبيت مباشر بدون نسخ (\u20660-copy SAF\u2069)" else "Mount in-place (0-copy SAF)"
val AppStrings.byomZeroCopyMountSubtitle: String get() = if (isArabic) {
    "يقرأ ملفات \u2066.q4rm/.q4e/.q4t/.q4d\u2069 الخارجية مباشرةً للقراءة فقط — يوفّر \u206610–25 GB\u2069 من التخزين"
} else {
    "Reads external .q4rm/.q4e/.q4t/.q4d directly read-only — saves 10–25 GB of flash storage"
}
val AppStrings.byomZeroCopyBadge: String get() = if (isArabic) "بدون نسخ \u2066SAF\u2069" else "0-copy SAF"
val AppStrings.byomZeroCopyOverlayCopyNote: String get() = if (isArabic) {
    "الطبقة الإضافية \u2066.q4sc\u2069 تتطلب ملف \u2066.json\u2069 مجاوراً فتُنسخ محلياً."
} else {
    ".q4sc overlays require a sibling .json manifest and always copy locally."
}
val AppStrings.jumpToLatestLabel: String get() = if (isArabic) "الأحدث" else "Jump to latest"
val AppStrings.byomRawGgufTitle: String get() = if (isArabic) "تم رصد ملف \u2066GGUF\u2069 خام — يلزم إعادة التعبئة" else "Raw GGUF Detected — Repack Required"
val AppStrings.byomRawGgufBody: String get() = if (isArabic) "يشغّل محرك \u2066Hexagon\u2069 المقفل في هارموني حاويات مُعاد تعبئتها بدون فقدان:" else "Harmony's locked Hexagon engine runs lossless repacked containers:"
val AppStrings.byomCopyRepackBtn: String get() = if (isArabic) "نسخ أوامر التعبئة" else "Copy Repack Commands"
val AppStrings.byomProfileNameLabel: String get() = if (isArabic) "اسم الملف التعريفي" else "Profile Name"
val AppStrings.byomSlot1Title: String get() = if (isArabic) "1. جذع النموذج (\u2066.q4rm\u2069 · مطلوب)" else "1. Model Trunk (.q4rm · Required)"
val AppStrings.byomSlot2Title: String get() = if (isArabic) "2. استخدام ذاكرة \u2066Engram\u2069 الرسمية" else "2. Use Official Harmony Engram"
val AppStrings.byomSlot2Subtitle: String get() = if (isArabic) "أوقف التشغيل لتحميل ملف \u2066.q4e\u2069 أو \u2066.q4e2\u2069 مخصص" else "Turn OFF to load custom .q4e or .q4e2"
val AppStrings.byomSlot2CustomTitle: String get() = if (isArabic) "ذاكرة \u2066Engram\u2069 مخصصة (\u2066.q4e / .q4e2\u2069)" else "Custom Engram (.q4e / .q4e2)"
val AppStrings.byomSlot3Title: String get() = if (isArabic) "3. استخدام مُرمِّز هارموني الرسمي" else "3. Use Official Harmony Tokenizer"
val AppStrings.byomSlot3Subtitle: String get() = if (isArabic) "موصى به (يعيد استخدام \u2066tokenizer.q4t\u2069)" else "Recommended (reuses Harmony tokenizer.q4t)"
val AppStrings.byomSlot3CustomTitle: String get() = if (isArabic) "مُرمِّز مخصص (\u2066.q4t\u2069)" else "Custom Tokenizer (.q4t)"
val AppStrings.byomSlot4Title: String get() = if (isArabic) "4. مسرّع \u2066DFlash2\u2069 اختياري (\u2066.q4d\u2069)" else "4. Optional DFlash2 Drafter (.q4d)"
val AppStrings.byomSlot5Title: String get() = if (isArabic) "5. طبقة إضافية اختيارية (\u2066.q4sc + .q4sc.json\u2069)" else "5. Optional Dense Overlay (.q4sc + .q4sc.json)"
val AppStrings.byomSaveActivateBtn: String get() = if (isArabic) "حفظ وتفعيل" else "Save & Activate"
fun AppStrings.byomActivatedToast(name: String): String = if (isArabic) "تم تفعيل النموذج المخصص «$name» (محرك هارموني المقفل)" else "Activated BYOM '$name' (Locked Harmony Engine)"
val AppStrings.byomPickFileBtn: String get() = if (isArabic) "اختيار ملف" else "Pick File"
val AppStrings.byomVerifyPathBtn: String get() = if (isArabic) "تحقق من المسار" else "Verify Path"
val AppStrings.byomLocalPathLabel: String get() = if (isArabic) "مسار الملف المحلي (يُملأ تلقائياً بعد الاختيار)" else "Local file path (auto-filled after Pick)"
val AppStrings.byomDirectUrlLabel: String get() = if (isArabic) "أو رابط \u2066HTTPS / HF\u2069 مباشر" else "Or direct HTTPS / HF URL"
val AppStrings.byomDownloadUrlDesc: String get() = if (isArabic) "تنزيل من الرابط" else "Download from URL"
fun AppStrings.byomDownloadingToast(filename: String): String = if (isArabic) {
    "جارٍ تنزيل ${isolateLtr(filename)} عبر \u2066HTTPS\u2069 بـ \u20668\u2069 مسارات… اضغط تحقق من المسار بعد الانتهاء."
} else {
    "Downloading $filename via 8-stream HTTPS… tap Verify Path when complete."
}
val AppStrings.sideloadExternalFolderTitle: String get() = if (isArabic) "إصدار التحميل الجانبي: مجلد نماذج خارجي دون نسخ" else "Sideload Flavor: Zero-Copy External Model Folder"
val AppStrings.sideloadExternalFolderLabel: String get() = if (isArabic) "مسار المجلد الخارجي (اختياري)" else "Optional external directory path"
val AppStrings.sideloadScanExternalBtn: String get() = if (isArabic) "فحص المجلد الخارجي" else "Scan External Folder"
val AppStrings.sideloadUpdatedExternalToast: String get() = if (isArabic) "تم تحديث مجلد الفحص الخارجي" else "Updated external scan directory"

// =============================================================================
// v4.1 Wave-D2 Pocket-Agent Compose UX Bilingual Copy (EN + AR RTL)
// =============================================================================
val AppStrings.sendNextLabel: String get() = if (isArabic) "إرسال تالياً" else "Send Next"
val AppStrings.steerNowLabel: String get() = if (isArabic) "توجيه الآن" else "Steer Now"
val AppStrings.queuedPromptsHeader: String get() = if (isArabic) "في قائمة الانتظار" else "Queued next"
val AppStrings.editQueuedDesc: String get() = if (isArabic) "تعديل الرسالة المنتظرة" else "Edit queued message"
val AppStrings.removeQueuedDesc: String get() = if (isArabic) "إزالة من قائمة الانتظار" else "Remove queued message"
val AppStrings.quoteMessageDesc: String get() = if (isArabic) "اقتباس" else "Quote"
val AppStrings.quotingAssistantLabel: String get() = if (isArabic) "اقتباس من الرد" else "Quoting reply"
val AppStrings.quotingUserLabel: String get() = if (isArabic) "اقتباس من رسالتك" else "Quoting your message"
val AppStrings.removeQuoteDesc: String get() = if (isArabic) "إزالة الاقتباس" else "Remove quote"
val AppStrings.expandDraftDesc: String get() = if (isArabic) "توسيع المسودة بملء الشاشة" else "Expand draft full screen"
val AppStrings.fullScreenDraftTitle: String get() = if (isArabic) "تحرير الرسالة" else "Draft Message"
val AppStrings.fullScreenDraftDoneBtn: String get() = if (isArabic) "تم" else "Done"
fun AppStrings.draftLineAndCharCount(lines: Int, chars: Int): String = if (isArabic) {
    "${isolateLtr(lines.toString())} أسطر · ${isolateLtr(chars.toString())} حرفاً"
} else {
    "$lines lines · $chars chars"
}
val AppStrings.drawerBadgeGenerating: String get() = if (isArabic) "جارٍ التوليد…" else "Generating…"
val AppStrings.drawerBadgeUnread: String get() = if (isArabic) "رد غير مقروء" else "Unread reply"
val AppStrings.drawerBadgeNeedsAction: String get() = if (isArabic) "يتطلب إجراء" else "Needs action"
val AppStrings.drawerBadgeDraft: String get() = if (isArabic) "مسودة" else "Draft"
val AppStrings.drawerFilterAll: String get() = if (isArabic) "الكل" else "All"
val AppStrings.drawerFilterActive: String get() = if (isArabic) "نشطة" else "Active"
val AppStrings.drawerFilterNeedsAction: String get() = if (isArabic) "تتطلب إجراء" else "Needs action"
val AppStrings.backgroundStreamContinuingToast: String get() = if (isArabic) "يكمل الرد في الخلفية — سيظهر تنبيه عند اكتماله" else "Reply finishing in background — badge will update when ready"
val AppStrings.autoApprovingRevokedToast: String get() = if (isArabic) "تم إيقاف الموافقة التلقائية لهذه الجلسة" else "Turned off session auto-approval"
val AppStrings.revokeAutoApproveDesc: String get() = if (isArabic) "إيقاف الموافقة التلقائية للجلسة" else "Turn off session auto-approving"
val AppStrings.failureDetailsShowLabel: String get() = if (isArabic) "التفاصيل" else "Details"
val AppStrings.failureDetailsHideLabel: String get() = if (isArabic) "إخفاء التفاصيل" else "Hide details"
fun AppStrings.bannerOverflowPillLabel(extraCount: Int): String = if (isArabic) {
    "+${isolateLtr(extraCount.toString())}"
} else {
    "+$extraCount"
}
fun AppStrings.bannerOverflowPillDesc(extraCount: Int): String = if (isArabic) {
    "عرض ${isolateLtr(extraCount.toString())} تنبيهات إضافية"
} else {
    "Show $extraCount more notices"
}
val AppStrings.devOpsSearchPlaceholder: String get() = if (isArabic) "بحث خيارات المطوّر (تشكيل، منفذ، MCP…)" else "Search Dev Options (NPU, MCP, port…)"
val AppStrings.devOpsSearchClearDesc: String get() = if (isArabic) "مسح البحث" else "Clear search"
val AppStrings.devOpsSearchEmptyTitle: String get() = if (isArabic) "لا توجد إعدادات مطابقة لبحثك" else "No matching developer options"
val AppStrings.devOpsSearchResetBtn: String get() = if (isArabic) "إظهار جميع الخيارات" else "Show all options"
fun AppStrings.contextUsagePercentDesc(percent: Int): String = if (isArabic) {
    "امتلاء السياق ${isolateLtr("$percent%")}"
} else {
    "Context window $percent% full"
}
val AppStrings.streamingNewOutputDesc: String get() = if (isArabic) "التمرير للأسفل — يتدفق رد جديد" else "Scroll to bottom — new output streaming"
val AppStrings.turnProcessReasoningSection: String get() = if (isArabic) "التفكير" else "Thinking"
val AppStrings.turnProcessStepsSection: String get() = if (isArabic) "الخطوات" else "Steps"
val AppStrings.turnProcessToolsSection: String get() = if (isArabic) "الأدوات" else "Tools"

// =============================================================================
// v4.2 Gate-Zero BYOM, Engine Accelerators & Creative Studio Bilingual Parity (#201, #204)
// =============================================================================
val AppStrings.byomCardTitle: String get() = if (isArabic) "نموذج مخصص (\u2066BYOM\u2069)" else "Custom Model (BYOM)"
val AppStrings.byomCardSubtitle: String get() = if (isArabic) {
    "أحضر حزمك المُعاد تعبئتها \u2066.q4rm / .q4e / .q4d / .q4sc\u2069"
} else {
    "Bring your own repacked .q4rm / .q4e / .q4d / .q4sc"
}
val AppStrings.byomInvalidUrlError: String get() = if (isArabic) "رابط غير صالح" else "Invalid URL"
val AppStrings.byomDefaultTrunkBadge: String get() = if (isArabic) "جذع \u2066Q4RM\u2069" else "Q4RM Trunk"

fun AppStrings.localizeByomUrlValidationError(rawError: String?): String {
    val msg = rawError?.trim().orEmpty()
    if (msg.isEmpty()) return byomInvalidUrlError
    if (!isArabic) return msg
    return when {
        msg.contains("Enter a direct HTTPS", ignoreCase = true) -> "أدخل رابط تنزيل HTTPS مباشر."
        msg.contains("Malformed URL", ignoreCase = true) -> "رابط غير صالح."
        msg.contains("valid hostname", ignoreCase = true) -> "يجب أن يتضمن الرابط اسم مضيف صالحاً."
        msg.contains("Only HTTPS URLs", ignoreCase = true) -> "يُسمح فقط بروابط HTTPS (أو العنوان المحلي http://127.0.0.1)."
        msg.contains("Invalid URL path", ignoreCase = true) -> "مسار الرابط غير صالح."
        else -> msg
    }
}

val AppStrings.devEngineAcceleratorsTitle: String get() = if (isArabic) {
    "مسرّعات المحرك (الأمواج \u206612–15\u2069)"
} else {
    "Engine Accelerators (Waves 12–15)"
}
val AppStrings.devAdaptiveSpecTitle: String get() = if (isArabic) {
    "عمق التخميني المتكيّف (\u2066K=4/6/8\u2069)"
} else {
    "Adaptive Speculative Depth (K=4/6/8)"
}
val AppStrings.devAdaptiveSpecSubtitle: String get() = if (isArabic) {
    "يضبط عمق مسوّدة \u2066DFlash2\u2069 تلقائياً ضمن \u2066{4,6,8}\u2069 حسب متوسط القبول الفوري (الافتراضي: إيقاف)."
} else {
    "Dynamically tunes DFlash2 draft depth K ∈ {4,6,8} from live acceptance EMA (default: Off)."
}
fun AppStrings.devAdaptiveSpecStatsSubtitle(compactStats: String): String = if (isArabic) {
    "عمق \u2066DFlash2\u2069 متكيّف · ${isolateLtr(compactStats)}"
} else {
    "EMA-adaptive DFlash2 depth · $compactStats"
}
val AppStrings.devSpineTreeTitle: String get() = if (isArabic) {
    "التخمين الشجري العمودي (تفرّعات \u2066K=8\u2069)"
} else {
    "Spine-Tree Speculation (K=8 Forks)"
}
val AppStrings.devSpineTreeSubtitle: String get() = if (isArabic) {
    "شجرة تخمين بـ 1–2 تفرّع حسب الثقة (\u2066+0 B DDR\u2069)؛ تعود تلقائياً للتخمين الخطي (الافتراضي: تشغيل)."
} else {
    "Confidence-adaptive 1–2 fork K=8 spine tree (+0 B DDR); auto-falls back to linear K (default: On)."
}
fun AppStrings.devSpineTreeStatsSubtitle(compactStats: String): String = if (isArabic) {
    "1–2 تفرّع متكيّف (\u2066+0 B DDR\u2069) · ${isolateLtr(compactStats)}"
} else {
    "1–2 confidence-adaptive forks (+0 B DDR) · $compactStats"
}
val AppStrings.devTypingPrewarmTitle: String get() = if (isArabic) {
    "التسخين المسبق أثناء الكتابة (ذاكرة RAM فقط)"
} else {
    "Typing Pre-Warm (RAM-Only)"
}
val AppStrings.devTypingPrewarmSubtitle: String get() = if (isArabic) {
    "\u20660 B\u2069 كتابة على التخزين · يجهّز المسودات بعد \u2066350 ms\u2069 (24 حرفاً فأكثر) في ذاكرة \u2066RAM\u2069 ويلغى فوراً عند الإرسال."
} else {
    "0 B flash wear · Prefills idle drafts after 350 ms (>=24 chars) into L1 RAM LRU; cancels immediately on Send."
}
val AppStrings.devStateCacheTitle: String get() = if (isArabic) {
    "استئناف الجلسة الفوري (كاش \u2066.q4state\u2069)"
} else {
    "Instant Session Resume (.q4state Cache)"
}
val AppStrings.devStateCacheSubtitle: String get() = if (isArabic) {
    "مفعّل افتراضياً عند توفر \u2066>= 4 GiB\u2069؛ عطّله لمنع الكتابة على التخزين (أعد تشغيل المحرك للتطبيق)."
} else {
    "Enabled by default (>= 4 GiB free storage); disable for 0 B disk writes (restart engine to apply)."
}
fun AppStrings.devSessionCacheSummary(
    totalFiles: Int,
    stateCount: Int,
    prefixCount: Int,
    totalMb: Double,
): String = if (isArabic) {
    val sizeStr = String.format(Locale.US, "%.1f MiB", totalMb)
    "ذاكرة الجلسات: $totalFiles ملف (${isolateLtr("$stateCount .q4state")}, ${isolateLtr("$prefixCount .q4pc")} · ${isolateLtr(sizeStr)})"
} else {
    String.format(
        Locale.US,
        "Session cache: %d file(s) (%d .q4state, %d .q4pc · %.1f MiB)",
        totalFiles,
        stateCount,
        prefixCount,
        totalMb,
    )
}
fun AppStrings.devToggleStateToast(featureName: String, enabled: Boolean): String = if (isArabic) {
    "$featureName: ${if (enabled) "مفعّل" else "متوقف"}"
} else {
    "$featureName: ${if (enabled) "ON" else "OFF"}"
}
val AppStrings.studioSlideStatusReconstructing: String get() = if (isArabic) {
    "جارٍ إعادة بناء الخلفية النظيفة وملف \u2066.pptx\u2069 القابل للتعديل…"
} else {
    "Reconstructing clean background & editable .pptx…"
}
val AppStrings.studioSlideDecodeError: String get() = if (isArabic) {
    "تعذّرت قراءة صورة الشريحة المختارة."
} else {
    "Unable to decode selected slide image."
}
val AppStrings.studioSlideCompileFailed: String get() = if (isArabic) {
    "فشل تحويل الشريحة إلى عرض تقديمي."
} else {
    "Slide compilation failed"
}
fun AppStrings.studioSlideReadySummary(
    textBoxes: Int,
    nativeShapes: Int,
    croppedAssets: Int,
): String = if (isArabic) {
    "ملف \u2066.pptx\u2069 القابل للتعديل جاهز • $textBoxes مربعات نص، $nativeShapes أشكال، $croppedAssets أصول مقصوصة"
} else {
    "Editable .pptx ready • $textBoxes text boxes, $nativeShapes shapes, $croppedAssets cropped assets"
}

// =========================================================================
// Harmony v5.0 PR-3 Bilingual Localization:
// TinyASR 12-Dialect Arabic, Cohere 10 ms CTC Timestamps & Hotwords,
// TAEF2 Live Step Preview & 4x Image Studio Upscaler
// =========================================================================

val AppStrings.devV5AsrEngineTitle: String get() = if (isArabic) {
    "محرك التعرف على الكلام المحلي (ASR)"
} else {
    "Offline Speech Recognition Engine (ASR)"
}

val AppStrings.devV5AsrEngineSubtitle: String get() = if (isArabic) {
    "اختر بين \u2066Cohere 2.0 Nano\u2069 ثنائي اللغة (عربي/إنجليزي) أو \u2066TinyASR\u2069 فائق الخفة (\u206638.8 MiB\u2069، 12 لهجة عربية)."
} else {
    "Choose between bilingual Cohere 2.0 Nano (AR/EN) or ultra-light TinyASR (38.8 MiB, 12 Arabic dialects)."
}

fun AppStrings.asrEnginePrefLabel(pref: com.harmony.qwen4.data.OfflineAsrEnginePreference): String = when (pref) {
    com.harmony.qwen4.data.OfflineAsrEnginePreference.AUTO -> if (isArabic) "تلقائي" else "Auto"
    com.harmony.qwen4.data.OfflineAsrEnginePreference.COHERE_NANO -> if (isArabic) "Cohere 2.0 Nano" else "Cohere 2.0 Nano"
    com.harmony.qwen4.data.OfflineAsrEnginePreference.TINYASR_AR -> if (isArabic) "TinyASR (12 لهجة)" else "TinyASR (12-Dialect AR)"
}

val AppStrings.devV5WordTimestampsTitle: String get() = if (isArabic) {
    "توقيت الكلمات بدقة \u206610 ms CTC\u2069"
} else {
    "10 ms CTC Word Timestamps"
}

val AppStrings.devV5WordTimestampsSubtitle: String get() = if (isArabic) {
    "يعرض توقيتاً دقيقاً لكل كلمة في الملاحظات الصوتية لسهولة البحث والقفز الصوتي الفوري (\u2066+0 B RAM\u2069)."
} else {
    "Attaches 10 ms CTC word-level timestamps to voice notes for instant tap-to-seek search (+0 B RAM)."
}

val AppStrings.devV5HotwordsTitle: String get() = if (isArabic) {
    "تعزيز الكلمات المخصّصة (\u2066Aho-Corasick\u2069)"
} else {
    "Custom Arabic & Quranic Hotword Biasing"
}

val AppStrings.devV5HotwordsSubtitle: String get() = if (isArabic) {
    "يحسّن دقة أسماء السور والمصطلحات القرآنية أو الخاصة بك محلياً أثناء التفريغ الصوتي."
} else {
    "Boosts recognition of Surah names, Tajweed terms, or your custom vocabulary locally during ASR."
}

fun AppStrings.asrHotwordPresetLabel(preset: com.harmony.qwen4.data.AsrHotwordPreset): String = when (preset) {
    com.harmony.qwen4.data.AsrHotwordPreset.OFF -> if (isArabic) "متوقف" else "Off"
    com.harmony.qwen4.data.AsrHotwordPreset.QURAN_ARABIC -> if (isArabic) "قرآني وعربي" else "Quran & Arabic"
    com.harmony.qwen4.data.AsrHotwordPreset.CUSTOM -> if (isArabic) "مخصّص" else "Custom"
}

val AppStrings.devV5HotwordsPlaceholder: String get() = if (isArabic) {
    "مثال: الفاتحة، تجويد، هارموني، المصحف (مفصولة بفواصل)"
} else {
    "e.g. Al-Fatihah, Tajweed, Harmony, Riyadh (comma-separated)"
}

val AppStrings.voiceNoteCopyWithTimestampsBtn: String get() = if (isArabic) {
    "نسخ مع التوقيت"
} else {
    "Copy with timestamps"
}

val AppStrings.devV5Taef2PreviewTitle: String get() = if (isArabic) {
    "معاينة مباشرة خطوة بخطوة"
} else {
    "Live Step-by-Step Image Preview"
}

val AppStrings.devV5Taef2PreviewSubtitle: String get() = if (isArabic) {
    "يعرض معاينة واضحة لكل خطوة أثناء توليد الصور عند التثبيت."
} else {
    "Streams clear step-by-step previews during offline image generation when installed."
}

val AppStrings.imageLivePreviewTaef2Badge: String get() = if (isArabic) {
    "معاينة"
} else {
    "Preview"
}

// B28: Flagship 2x2 Welcome Screen starter tiles (extension properties keep AppStrings < 255 JVM constructor args)
val AppStrings.starterPptxTitle: String get() = if (isArabic) {
    "إنشاء عرض \u2066PowerPoint\u2069"
} else {
    "Create PowerPoint"
}

val AppStrings.starterPptxSubtitle: String get() = if (isArabic) {
    "أنشئ شرائح \u2066PowerPoint\u2069 بدون إنترنت"
} else {
    "Build offline .pptx slides in seconds"
}

val AppStrings.starterPptxPrefix: String get() = if (isArabic) {
    "أنشئ عرض PowerPoint (.pptx) عن "
} else {
    "Create a PowerPoint presentation (.pptx) about "
}

val AppStrings.starterDocsTitle: String get() = if (isArabic) {
    "إنشاء \u2066PDF\u2069 أو \u2066Word\u2069 أو \u2066Excel\u2069"
} else {
    "Create PDF, Word & Excel"
}

val AppStrings.starterDocsSubtitle: String get() = if (isArabic) {
    "أنشئ ملفات \u2066.pdf\u2069 و\u2066.docx\u2069 و\u2066.xlsx\u2069 محلياً"
} else {
    "Generate .pdf, .docx & .xlsx offline"
}

val AppStrings.starterDocsPrefix: String get() = if (isArabic) {
    "أنشئ ملف PDF عن "
} else {
    "Create a PDF document about "
}

val AppStrings.starterQuranTitle: String get() = if (isArabic) {
    "القرآن والتسميع"
} else {
    "Quran & Hifz"
}

val AppStrings.starterQuranSubtitle: String get() = if (isArabic) {
    "مصحف وتجويد وتسميع حافظ بدون إنترنت"
} else {
    "Offline Mushaf, Tajweed & Hifz check"
}

val AppStrings.starterImageTitle: String get() = if (isArabic) {
    "توليد صورة"
} else {
    "Create Image"
}

val AppStrings.starterImageSubtitle: String get() = if (isArabic) {
    "ولّد وعدّل الصور بالذكاء الاصطناعي محلياً"
} else {
    "Generate & edit art 100% offline"
}

val AppStrings.starterImagePrefix: String get() = if (isArabic) {
    "ارسم صورة "
} else {
    "Create an image of "
}

val AppStrings.devV5UpscalerTitle: String get() = if (isArabic) {
    "مكبّر الصور الذكي \u20664×\u2069 (داخل التطبيق)"
} else {
    "4× Image Studio Upscaler"
}

val AppStrings.devV5UpscalerSubtitle: String get() = if (isArabic) {
    "تكبير فائق الدقة \u20664×\u2069 محلياً بالكامل عبر \u2066QuickSRNetLarge\u2069 (\u20660.90 MiB\u2069، \u2066BSD-3-Clause\u2069)."
} else {
    "On-device 4× super-resolution via QuickSRNetLarge (0.90 MiB, BSD-3-Clause, scratch DIV2K)."
}

fun AppStrings.imageUpscalerChoiceLabel(choice: com.harmony.qwen4.image.ImageUpscalerModelChoice): String = when (choice) {
    com.harmony.qwen4.image.ImageUpscalerModelChoice.AUTO -> if (isArabic) "تلقائي (QuickSRNet)" else "Auto (QuickSRNet)"
    com.harmony.qwen4.image.ImageUpscalerModelChoice.QUICKSRNET_LARGE_4X -> if (isArabic) "QuickSRNet 4×" else "QuickSRNet 4×"
}

val AppStrings.devV5AutoUpscaleTitle: String get() = if (isArabic) {
    "تكبير \u20664×\u2069 تلقائي بعد التوليد (\u2066QuickSRNetLarge\u2069)"
} else {
    "Auto 4× Upscale After Generation (QuickSRNetLarge)"
}

val AppStrings.devV5AutoUpscaleSubtitle: String get() = if (isArabic) {
    "اختياري (\u20660.90 MiB\u2069، \u2066BSD-3-Clause\u2069): يكبّر الصور المولّدة تلقائياً \u20664×\u2069 فور اكتمالها؛ يمكنك دائماً الضغط على زر \u20664×\u2069 على أي صورة."
} else {
    "Optional (0.90 MiB, BSD-3-Clause): automatically 4× upscales finished images; you can always tap 4× Upscale on any generated image."
}

val AppStrings.imageActionUpscale4xLabel: String get() = if (isArabic) {
    "تكبير 4×"
} else {
    "4× Upscale"
}

val AppStrings.imageUpscalingInProgressLabel: String get() = if (isArabic) {
    "جارٍ التكبير 4×…"
} else {
    "Upscaling 4×…"
}

val AppStrings.imageUpscalerPackMissingToast: String get() = if (isArabic) {
    "حزمة مكبّر الصور 4× غير مثبّتة بعد في النماذج."
} else {
    "4× Upscaler pack is not installed in Image Studio yet."
}

val AppStrings.imageUpscaleSuccessToast: String get() = if (isArabic) {
    "تم تكبير الصورة 4× محلياً بنجاح"
} else {
    "Image upscaled 4× locally"
}

// Visible In-App Live Browser CUA (powered by local Qwen4-35B + @page-agent/page-controller, MIT)
val AppStrings.liveBrowserEntryTitle: String get() = if (isArabic) {
    "متصفح الوكيل المباشر"
} else {
    "Live Web Agent"
}

val AppStrings.liveBrowserEntrySubtitle: String get() = if (isArabic) {
    "تصفّح تفاعلي مرئي يديره Qwen4 محلياً مع تحكم كامل وإمكانية تولّي القيادة فوراً."
} else {
    "Visible interactive browser driven locally by Qwen4 with live cursor & instant Take Over."
}

val AppStrings.liveBrowserTitle: String get() = if (isArabic) {
    "متصفح الوكيل المباشر"
} else {
    "Live Web Agent"
}

val AppStrings.liveBrowserEmptySubtitle: String get() = if (isArabic) {
    "اكتب مهمة أو رابط HTTPS ليتصفح الوكيل أمامك، مع إيقاف تلقائي عند تسجيل الدخول أو التحقق."
} else {
    "Enter a task or HTTPS URL to watch Qwen4 browse live — pauses automatically on sign-in or CAPTCHA."
}

val AppStrings.liveBrowserInputPlaceholder: String get() = if (isArabic) {
    "اطلب مهمة ويب أو أدخل رابط HTTPS…"
} else {
    "Describe a web task or enter an HTTPS URL…"
}

val AppStrings.liveBrowserRunBtn: String get() = if (isArabic) "تشغيل" else "Run"
val AppStrings.liveBrowserModeAuto: String get() = if (isArabic) "تلقائي" else "Auto"
val AppStrings.liveBrowserModeGuide: String get() = if (isArabic) "إرشاد فقط" else "Guide"
val AppStrings.liveBrowserTakeOverBtn: String get() = if (isArabic) "تحكّم" else "Take Over"
val AppStrings.liveBrowserResumeBtn: String get() = if (isArabic) "استئناف" else "Resume"
val AppStrings.liveBrowserStopBtn: String get() = if (isArabic) "إيقاف" else "Stop"
val AppStrings.liveBrowserApproveBtn: String get() = if (isArabic) "موافقة" else "Approve"
val AppStrings.liveBrowserDenyBtn: String get() = if (isArabic) "رفض" else "Deny"
val AppStrings.liveBrowserNextStepBtn: String get() = if (isArabic) "الخطوة التالية" else "Next Step"
val AppStrings.liveBrowserResultHeader: String get() = if (isArabic) "نتيجة التصفح المباشر" else "Live Web Agent Result"
val AppStrings.liveBrowserErrorHeader: String get() = if (isArabic) "تنبيه متصفح الوكيل" else "Live Web Agent Notice"
val AppStrings.liveBrowserPostToChatBtn: String get() = if (isArabic) "إرسال إلى المحادثة" else "Post to Chat"

val AppStrings.liveBrowserPostedToChatToast: String get() = if (isArabic) {
    "تمت إضافة نتيجة الوكيل مع الروابط إلى المحادثة"
} else {
    "Added Live Web Agent result & sources to chat"
}

val AppStrings.liveBrowserHandoffDefault: String get() = if (isArabic) {
    "دورك الآن — أكمل تسجيل الدخول أو التحقق ثم اضغط استئناف."
} else {
    "Your turn — complete sign-in or verification, then tap Resume."
}

val AppStrings.liveBrowserIncognitoBlockedToast: String get() = if (isArabic) {
    "متصفح الوكيل المباشر معطّل في وضع المحادثة المؤقتة."
} else {
    "Live Web Agent is disabled in Temporary Chat."
}

// Unified AppStrings entries for FULL_DUPLEX_MIC consent copy (#344)
val AppStrings.consentFullDuplexMicTitle: String get() = if (isArabic) {
    "تفعيل الميكروفون المحلي للمقاطعة الفورية؟"
} else {
    FeatureConsentType.FULL_DUPLEX_MIC.title
}

val AppStrings.consentFullDuplexMicBody: String get() = if (isArabic) {
    "100% على جهازك — صوتك لا يغادر هذا الهاتف أبداً. تستخدم هارموني الميكروفون فقط أثناء فتح شاشة الصوت الحي في الواجهة الأمامية لتمكين المقاطعة الفورية وعزل الصدى العتادي، وتُحرره فوراً عند المغادرة أو الإغلاق. دون أي تسجيل في الخلفية أو رفع سحابي. عند الرفض، يعمل الصوت الحي تلقائياً بوضع الضغط للتحدث بدون صلاحية ميكروفون."
} else {
    FeatureConsentType.FULL_DUPLEX_MIC.disclosure
}

val AppStrings.consentFullDuplexMicConfirm: String get() = if (isArabic) {
    "السماح بالميكروفون المحلي"
} else {
    FeatureConsentType.FULL_DUPLEX_MIC.positiveLabel
}

val AppStrings.consentFullDuplexMicDecline: String get() = if (isArabic) {
    "استخدام الضغط للتحدث"
} else {
    FeatureConsentType.FULL_DUPLEX_MIC.negativeLabel
}

val AppStrings.liveBrowserVoicePillOn: String get() = if (isArabic) "صوت حر: مفعل" else "Hands-Free On"
val AppStrings.liveBrowserVoicePillOff: String get() = if (isArabic) "صوت حر" else "Hands-Free"
val AppStrings.liveBrowserVoiceListening: String get() = if (isArabic) "يستمع…" else "Listening…"
val AppStrings.liveBrowserVoiceSpeaking: String get() = if (isArabic) "يتحدث…" else "Speaking…"
val AppStrings.liveBrowserVoiceHeardPrefix: String get() = if (isArabic) "المسموع: " else "Heard: "
val AppStrings.liveBrowserVoiceMuteDesc: String get() = if (isArabic) "كتم السرد الصوتي" else "Mute voice narration"
val AppStrings.liveBrowserVoiceUnmuteDesc: String get() = if (isArabic) "تشغيل السرد الصوتي" else "Unmute voice narration"
val AppStrings.liveBrowserVoiceMicNeededToast: String get() = if (isArabic) {
    "يلزم إذن الميكروفون للتوجيه الصوتي الحر."
} else {
    "Microphone permission is required for hands-free voice control."
}
val AppStrings.liveBrowserVoiceMicDeniedToast: String get() = if (isArabic) {
    "يمكنك تفعيل إذن الميكروفون من إعدادات التطبيق للتوجيه الصوتي الحر."
} else {
    "Enable Microphone permission in App Settings to use hands-free voice browsing."
}
val AppStrings.liveBrowserVoiceHintBanner: String get() = if (isArabic) {
    "قل «توقف» أو «تحكم» أو «أكمل» أو وجّه الوكيل بصوتك."
} else {
    "Say \"Stop\", \"Pause\", \"Resume\", or speak a new goal anytime."
}

private val DYNAMIC_BIDI_FENCED_CODE_RE = Regex("```[\\s\\S]*?```")

/**
 * Unicode UAX #9 first-strong BiDi character direction detector for text inputs and chat bubbles:
 * skips leading whitespace, digits (`0-9`, `٠-٩`), punctuation, and neutral symbols, returning
 * `true` iff the first strong directional code point is RTL (Arabic/Hebrew/etc.).
 */
internal fun containsFirstStrongRtl(text: CharSequence): Boolean {
    var i = 0
    val len = text.length
    while (i < len) {
        val cp = Character.codePointAt(text, i)
        when (Character.getDirectionality(cp)) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_EMBEDDING,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_OVERRIDE,
            -> return true
            Character.DIRECTIONALITY_LEFT_TO_RIGHT,
            Character.DIRECTIONALITY_LEFT_TO_RIGHT_EMBEDDING,
            Character.DIRECTIONALITY_LEFT_TO_RIGHT_OVERRIDE,
            -> return false
        }
        i += Character.charCount(cp)
    }
    return false
}

/**
 * Resolves dynamic [LayoutDirection] for a live text field:
 * - First strong RTL char -> [LayoutDirection.Rtl]
 * - First strong LTR char -> [LayoutDirection.Ltr]
 * - Empty or neutral-only text (e.g. blank, digits, punctuation) -> [fallback] (outer UI direction)
 */
internal fun resolveDynamicInputLayoutDirection(
    text: CharSequence,
    fallback: LayoutDirection,
): LayoutDirection {
    var i = 0
    val len = text.length
    while (i < len) {
        val cp = Character.codePointAt(text, i)
        when (Character.getDirectionality(cp)) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_EMBEDDING,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_OVERRIDE,
            -> return LayoutDirection.Rtl
            Character.DIRECTIONALITY_LEFT_TO_RIGHT,
            Character.DIRECTIONALITY_LEFT_TO_RIGHT_EMBEDDING,
            Character.DIRECTIONALITY_LEFT_TO_RIGHT_OVERRIDE,
            -> return LayoutDirection.Ltr
        }
        i += Character.charCount(cp)
    }
    return fallback
}

/**
 * Returns `true` when [text] is Arabic prose (starts with a strong RTL character outside fenced
 * code blocks, or contains at least 4 Arabic letters with Arabic letters >= Latin letters outside
 * fenced code blocks). Drives Arabic follow-up chips even when the app UI is in English.
 */
internal fun isArabicContent(text: CharSequence): Boolean {
    if (text.isBlank()) return false
    val prose = DYNAMIC_BIDI_FENCED_CODE_RE.replace(text, " ")
    if (containsFirstStrongRtl(prose)) return true
    var arabicLetters = 0
    var latinLetters = 0
    var i = 0
    val len = prose.length
    while (i < len) {
        val cp = Character.codePointAt(prose, i)
        if (Character.getDirectionality(cp) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC &&
            Character.isLetter(cp)
        ) {
            arabicLetters++
        } else if (cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code) {
            latinLetters++
        }
        i += Character.charCount(cp)
    }
    return arabicLetters >= 4 && arabicLetters >= latinLetters
}

internal fun resolveFollowUpPreferArabic(
    isArabicUi: Boolean,
    assistantContent: String,
    previousUserContent: String = "",
): Boolean = isArabicUi || isArabicContent(assistantContent) || isArabicContent(previousUserContent)

internal fun dynamicTextStyleForDirection(
    baseStyle: TextStyle,
    direction: LayoutDirection,
): TextStyle = baseStyle.copy(
    textDirection = if (direction == LayoutDirection.Rtl) TextDirection.Rtl else TextDirection.Ltr,
    textAlign = TextAlign.Start,
)

@Composable
internal fun dynamicInputTextStyle(
    direction: LayoutDirection,
    baseStyle: TextStyle = LocalTextStyle.current,
): TextStyle = dynamicTextStyleForDirection(baseStyle, direction)

/**
 * Wraps user-facing Compose text inputs so typing Arabic immediately switches BOTH
 * [LocalLayoutDirection] and `TextStyle(textDirection = Rtl, textAlign = Start)` to true RTL
 * even in English app UI, while cleanly inheriting the outer layout direction when empty.
 */
@Composable
internal fun DynamicBidiInputScope(
    text: CharSequence,
    content: @Composable (resolvedDirection: LayoutDirection) -> Unit,
) {
    val outerDir = LocalLayoutDirection.current
    val resolvedDir = resolveDynamicInputLayoutDirection(text, fallback = outerDir)
    CompositionLocalProvider(LocalLayoutDirection provides resolvedDir) {
        content(resolvedDir)
    }
}
