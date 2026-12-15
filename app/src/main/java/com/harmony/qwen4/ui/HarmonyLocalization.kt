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
) {
    fun onboardingDownloadCta(
        isArabic: Boolean,
        includeImagePack: Boolean,
        totalSizeLabel: String,
        default21GbCta: String,
    ): String {
        if (!includeImagePack) return default21GbCta
        return if (isArabic) {
            "تحميل Qwen4 + استوديو الصور ($totalSizeLabel)"
        } else {
            "Download Qwen4 + Image Studio ($totalSizeLabel)"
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
    // Pre-download hardware compatibility gate (< 12 GB RAM / CPU-only SoC)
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
            "يحتوي جهازك على ذاكرة $clean. يحتاج الذكاء الاصطناعي الكامل في هارموني إلى 12 GB RAM على الأقل للعمل بسلاسة دون توقف مفاجئ. يمكنك استكشاف جميع الميزات فوراً في المعاينة التفاعلية، أو تحميل نموذج مخصص أصغر."
        } else {
            "Your phone has $clean of memory. Harmony's full offline AI needs at least 12 GB of RAM to run smoothly without closing unexpectedly. You can explore every feature right now in the interactive demo, or load a smaller custom model."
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
    onboardingTitle = "Download Harmony AI",
    onboardingSubtitle = "Private AI that runs 100% offline on your phone — zero cloud uploads, zero accounts.",
    qualityRecommendedTitle = "10 GB Memory · Default",
    qualityRecommendedBadge = "Recommended · Fastest",
    qualityRecommendedMetric = "95.49% full-model match",
    qualityRecommendedSubtitle = "Downloads ~2× faster and saves 10.6 GB of storage with nearly identical intelligence.",
    qualityStudioTitle = "20 GB Max-Precision (Optional)",
    qualityStudioBadge = "Power User",
    qualityStudioMetric = "96.02% match (+0.53% higher)",
    qualityStudioSubtitle = "Optional 20 GB Max-Precision pack gives +0.53% higher full-model match (96.02% vs 95.49%) for +10.6 GB extra storage.",
    onboardingReassuranceNote = "Optional 20 GB Max-Precision pack adds +0.53% full-model match (96.02% vs 95.49%) for +10.6 GB extra storage.",
    includedAutomaticallyLabel = "Included automatically",
    includedCoreAiChip = "Core AI (Qwen4-35B)",
    includedVisionChip = "Vision (Camera & Photos)",
    includedVoiceChip = "Voice & Live Chat",
    includedFastBoostChip = "Fast Boost (DFlash2)",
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
    hwRamRequiredTitle = "12 GB RAM Required",
    hwRamRequiredBodyFallback = "Harmony's full offline AI needs at least 12 GB of RAM to run smoothly without closing unexpectedly. You can explore every feature right now in the interactive demo, or load a smaller custom model.",
    hwTryInteractiveDemoCta = "Try Interactive Demo",
    hwLoadSmallerCustomModelLink = "Load a smaller custom model",
    hwCpuSlowNoticeTitle = "CPU-Only Mode (Slower Replies)",
    hwCpuSlowNoticeBody = "A supported Snapdragon 8 Elite or 8 Gen 5 AI chip is recommended. On this device, Harmony runs on the main processor and replies will be noticeably slower — try the interactive demo first before downloading ~21 GB.",
    hwCpuSlowDialogTitle = "Download ~21 GB for CPU Mode?",
    hwCpuSlowDialogBody = "Without a supported Snapdragon AI accelerator, generating answers on the main processor is significantly slower and uses more battery. Preview the interactive demo first, or continue downloading ~21 GB.",
    hwCpuSlowProceedAnywayBtn = "Download Anyway (~21 GB)",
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
        contentPlaceholder = "e.g., Keep answers concise and use SAR (⃁) for prices",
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
        installPackCardBody = "Install the optional Harmony Image Studio pack (Ming-Image-0.2-Design, MIT) to create and edit images 100% locally — zero cloud uploads.",
        installPackWifiHint = "Recommended over Wi-Fi (~16.1 GB, SHA-256 verified)",
        downloadImagePackBtn = "Open Models to Download",
        importByomImagePackBtn = "Import Local .q4img (BYOM)",
        editPinnedToast = "Pinned image for editing — describe the changes you want",
        onboardingImagePackTitle = "Harmony Image Studio",
        onboardingImagePackBadge = "Optional",
        onboardingImagePackSubtitle = "Optional extra download — skip now and add anytime later after trying Qwen4!",
        onboardingImagePackSelectedHint = "Included in setup — create & edit images 100% locally on your phone.",
        modelsImageStudioSectionTitle = "Harmony Image Studio (Optional)",
        modelsImageStudioInstalledBadge = "Installed · Offline",
        modelsImageStudioInstallBtnPrefix = "Download Image Studio",
        modelsImageStudioPendingNotice = "Official Image Studio weights unlock automatically when published in manifest.json — or import a local .q4img pack below.",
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
    clearAllDialogBody = "This permanently deletes all saved chat history, full-text search indexes, and cached photos stored locally on your phone. Downloaded AI model weights are kept untouched.",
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
    onboardingTitle = "تحميل ذكاء هارموني",
    onboardingSubtitle = "ذكاء اصطناعي خاص يعمل 100% بدون إنترنت على هاتفك — دون سحابة ودون حساب.",
    qualityRecommendedTitle = "ذاكرة 10 GB · الافتراضية",
    qualityRecommendedBadge = "موصى به · الأسرع",
    qualityRecommendedMetric = "تطابق 95.49% مع النموذج الكامل",
    qualityRecommendedSubtitle = "تحميل أسرع بمرتين ويوفر 10.6 GB بنفس الذكاء تقريباً.",
    qualityStudioTitle = "ذاكرة 20 GB عالية الدقة (اختياري)",
    qualityStudioBadge = "للمستخدمين المتقدمين",
    qualityStudioMetric = "تطابق 96.02% · أعلى بـ +0.53% فقط",
    qualityStudioSubtitle = "الحزمة الاختيارية 20 GB تمنح تطابقاً أعلى بـ +0.53% فقط (96.02% مقابل 95.49%) مقابل +10.6 GB إضافية.",
    onboardingReassuranceNote = "الحزمة الاختيارية 20 GB عالية الدقة تمنح تطابقاً أعلى بـ +0.53% (96.02% مقابل 95.49%) مقابل +10.6 GB إضافية.",
    includedAutomaticallyLabel = "مُضمن تلقائياً",
    includedCoreAiChip = "الذكاء الأساسي (Qwen4-35B)",
    includedVisionChip = "الرؤية والكاميرا",
    includedVoiceChip = "الصوت والمحادثة المباشرة",
    includedFastBoostChip = "التسريع الذكي (DFlash2)",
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
    hwRamRequiredTitle = "يتطلب ذاكرة 12 GB RAM",
    hwRamRequiredBodyFallback = "يحتاج الذكاء الاصطناعي الكامل في هارموني إلى 12 GB RAM على الأقل للعمل بسلاسة دون توقف مفاجئ. يمكنك استكشاف جميع الميزات فوراً في المعاينة التفاعلية، أو تحميل نموذج مخصص أصغر.",
    hwTryInteractiveDemoCta = "تجربة المعاينة التفاعلية",
    hwLoadSmallerCustomModelLink = "تحميل نموذج مخصص أصغر",
    hwCpuSlowNoticeTitle = "وضع المعالج فقط (ردود أبطأ)",
    hwCpuSlowNoticeBody = "يُنصح بجهاز مزوّد بشريحة Snapdragon 8 Elite أو 8 Gen 5 للذكاء الاصطناعي. على هذا الجهاز سيعمل هارموني على المعالج الرئيسي وستكون الردود أبطأ بشكل ملحوظ — جرّب المعاينة التفاعلية أولاً قبل تحميل ~21 GB.",
    hwCpuSlowDialogTitle = "تحميل ~21 GB لوضع المعالج؟",
    hwCpuSlowDialogBody = "بدون مسرّع الذكاء الاصطناعي المدعوم من Snapdragon، سيكون توليد الإجابات على المعالج الرئيسي أبطأ بشكل ملحوظ ويستهلك طاقة أكبر. يمكنك تجربة المعاينة التفاعلية أولاً أو المتابعة لتحميل ~21 GB.",
    hwCpuSlowProceedAnywayBtn = "متابعة التحميل (~21 GB)",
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
        contentPlaceholder = "مثال: اجعل الردود مختصرة واستخدم الريال السعودي (⃁)",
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
        attachFileSubtitle = "PDF وMarkdown وHTML وWord وExcel وPowerPoint وEPUB وكود",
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
        installPackCardBody = "ثبّت حزمة استوديو صور هارموني الاختيارية (Ming-Image-0.2-Design · MIT) لإنشاء الصور وتعديلها محلياً 100% دون رفعها للسحابة.",
        installPackWifiHint = "يُوصى بالتنزيل عبر Wi-Fi (~16.1 GB مع تحقق SHA-256)",
        downloadImagePackBtn = "فتح النماذج للتنزيل",
        importByomImagePackBtn = "استيراد ملف .q4img محلي",
        editPinnedToast = "تم تثبيت الصورة للتعديل — اكتب التغييرات المطلوبة",
        onboardingImagePackTitle = "استوديو صور هارموني",
        onboardingImagePackBadge = "اختياري",
        onboardingImagePackSubtitle = "تنزيل إضافي اختياري — يمكنك تخطيه الآن وإضافته لاحقاً بعد تجربة Qwen4!",
        onboardingImagePackSelectedHint = "مُضمن في الإعداد — أنشئ وعدّل الصور 100% محلياً على هاتفك.",
        modelsImageStudioSectionTitle = "استوديو صور هارموني (اختياري)",
        modelsImageStudioInstalledBadge = "مثبّت · بدون إنترنت",
        modelsImageStudioInstallBtnPrefix = "تحميل استوديو الصور",
        modelsImageStudioPendingNotice = "تتوفر أوزان استوديو الصور الرسمية تلقائياً عند نشرها في manifest.json — أو يمكنك استيراد ملف .q4img محلياً بالأسفل.",
    ),
    webResearchSectionTitle = "بحث الويب",
    webResearchSectionSubtitle = "مجاني بالكامل بدون مفتاح أو حساب — اختياري بالكامل",
    webResearchToggleTitle = "بحث الويب (DuckDuckGo + Wikipedia · مجاني)",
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
    serialTeamWebTitle = "السماح لفريق الوكلاء (/team) بالبحث في الويب",
    serialTeamWebSubtitle = "يدعم المخطط والمدقق بمصادر حية مع الحفاظ على ذاكرة البادئة المحلية",
    serialTeamWebNeedsConsent = "يبقى بدون إنترنت بالكامل حتى تفعيل موافقة بحث الويب",
    privacyLegalTitle = "الخصوصية والأذونات والقانونية",
    privacyLegalSubtitle = "دون حسابات، دون تتبع، ودون وصول للكاميرا أو الميكروفون في الخلفية.",
    openPrivacyPolicyBtn = "فتح سياسة الخصوصية",
    resetConsentsBtn = "إعادة ضبط موافقات الميزات",
    clearAllDataBtn = "مسح جميع المحادثات والصور المحلية",
    clearAllDialogTitle = "مسح جميع المحادثات والصور المحلية؟",
    clearAllDialogBody = "سيؤدي هذا إلى حذف سجل المحادثات وفهرس البحث والصور المخزنة محلياً على هاتفك نهائياً. تبقى أوزان النماذج المحمّلة دون تغيير.",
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
