// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyUiState
import com.harmony.qwen4.ui.shouldShowFirstTimeModelSetup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OnboardingEngramChoiceV072UnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun default10GbAnd20GbBundlesAlwaysIncludeAllInOneDayOneBuiltInSuiteAndChosenEngram() {
        val compactBundle = ModelCatalog.defaultBundleArtifacts(
            engramChoice = EngramChoice.Q4_FAST,
            catalog = ModelCatalog.defaultArtifacts,
        )
        assertEquals(8, compactBundle.size)
        assertTrue(compactBundle.any { it.role == ModelRole.TRUNK && it.filename == ModelCatalog.V6B_TRUNK_FILENAME })
        assertTrue(compactBundle.any { it.role == ModelRole.TOKENIZER && it.filename == ModelCatalog.TOKENIZER_FILENAME })
        assertTrue(compactBundle.any { it.role == ModelRole.OVERLAY && it.filename == ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME })
        assertTrue(compactBundle.any { it.role == ModelRole.DFLASH2 && it.filename == ModelCatalog.V6B_DFLASH2_FILENAME })
        assertTrue(compactBundle.any { it.role == ModelRole.VISION && it.filename == ModelCatalog.VISION_FILENAME })
        assertTrue(compactBundle.any { it.role == ModelRole.ENGRAM && it.filename == ModelCatalog.ENGRAM_Q4_FILENAME })
        assertTrue(compactBundle.any { it.role == ModelRole.REFLEX && it.filename == ModelCatalog.REFLEX_QWEN35_FILENAME })
        assertTrue(compactBundle.any { it.role == ModelRole.OCR_PACK && it.filename == ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME })
        // Simplified 3-Pack UX: Image Generation (Pack #2) and Voice (Pack #3) are separate optional 1-click packs
        assertFalse(compactBundle.any { it.role == ModelRole.IMAGE_PACK })
        assertFalse(compactBundle.any { it.role == ModelRole.AUDIO_PACK })
        assertFalse(compactBundle.any { it.filename == ModelCatalog.ENGRAM_I8_FILENAME })
        assertFalse(compactBundle.any { it.filename == ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME })

        val optInWithImage = ModelCatalog.defaultBundleArtifacts(
            engramChoice = EngramChoice.Q4_FAST,
            catalog = ModelCatalog.defaultArtifacts,
            includeImagePack = true,
        )
        assertEquals(12, optInWithImage.size)
        assertTrue(optInWithImage.any { it.role == ModelRole.IMAGE_PACK && it.filename == ModelCatalog.IMG_MING_DIT_FILENAME })

        val optInWithVoice = ModelCatalog.defaultBundleArtifacts(
            engramChoice = EngramChoice.Q4_FAST,
            catalog = ModelCatalog.defaultArtifacts,
            includeVoicePack = true,
        )
        assertEquals(10, optInWithVoice.size)
        assertTrue(optInWithVoice.any { it.role == ModelRole.AUDIO_PACK && it.filename == ModelCatalog.AUDIO_COHERE_NANO_FILENAME })
        assertTrue(optInWithVoice.any { it.role == ModelRole.AUDIO_PACK && it.filename == ModelCatalog.AUDIO_AUDAR_TTS_Q8_FILENAME })

        // Legacy I8_MAX compat when an existing catalog supplies ENGRAM_I8_FILENAME
        val legacyI8Catalog = ModelCatalog.defaultArtifacts + com.harmony.qwen4.models.ModelArtifact(
            id = "engram_q4e2_legacy",
            name = "Legacy INT8 Engram",
            filename = ModelCatalog.ENGRAM_I8_FILENAME,
            role = ModelRole.ENGRAM,
            sizeBytes = 21_140_000_000L,
            sha256 = "f".repeat(64),
            description = "Legacy compat",
            recommended = false,
        )
        val maxBundle = ModelCatalog.defaultBundleArtifacts(
            engramChoice = EngramChoice.I8_MAX,
            catalog = legacyI8Catalog,
        )
        assertEquals(8, maxBundle.size)
        assertTrue(maxBundle.any { it.role == ModelRole.TRUNK })
        assertTrue(maxBundle.any { it.role == ModelRole.TOKENIZER && it.filename == ModelCatalog.TOKENIZER_FILENAME })
        assertTrue(maxBundle.any { it.role == ModelRole.OVERLAY && it.filename == ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME })
        assertTrue(maxBundle.any { it.role == ModelRole.DFLASH2 })
        assertTrue(maxBundle.any { it.role == ModelRole.VISION && it.filename == ModelCatalog.VISION_FILENAME })
        assertTrue(maxBundle.any { it.role == ModelRole.ENGRAM && it.filename == ModelCatalog.ENGRAM_I8_FILENAME })
        assertFalse(maxBundle.any { it.filename == ModelCatalog.ENGRAM_Q4_FILENAME })
        assertFalse(maxBundle.any { it.filename == ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME })

        // Boolean overload matches enum overload 1:1
        assertEquals(
            compactBundle.map { it.filename },
            ModelCatalog.defaultBundleArtifacts(preferMaxQuality = false).map { it.filename },
        )
        assertEquals(
            maxBundle.map { it.filename },
            ModelCatalog.defaultBundleArtifacts(preferMaxQuality = true, catalog = legacyI8Catalog).map { it.filename },
        )
    }

    @Test
    fun defaultOnboardingSelectionIs10GbCompactWithVisionAndDflash2Enabled() {
        val initial = HarmonyUiState()
        assertEquals(EngramChoice.Q4_FAST, initial.onboardingEngram)
        assertTrue(initial.onboardingIncludeVision)
        assertTrue(initial.onboardingIncludeDflash2)
        assertFalse(initial.onboardingDismissed)
        assertFalse(HarmonyPreferences.DEFAULT_ONBOARDING_DISMISSED)
        assertEquals(ModelCatalog.ENGRAM_Q4_FILENAME, ModelCatalog.engramFilenameFor(EngramChoice.Q4_FAST))
        assertEquals(ModelCatalog.ENGRAM_I8_FILENAME, ModelCatalog.engramFilenameFor(EngramChoice.I8_MAX))
        // Even NONE normalizes safely to 10 GB in defaultBundleArtifacts
        assertTrue(
            ModelCatalog.defaultBundleArtifacts(EngramChoice.NONE).any {
                it.filename == ModelCatalog.ENGRAM_Q4_FILENAME
            },
        )
    }

    @Test
    fun exactMeasuredAccuracyMetricsAppearInCatalogAndBothEnglishAndArabicStrings() {
        assertEquals("95.49%", ModelCatalog.ENGRAM_Q4_MATCH_PCT)
        assertEquals("96.02%", ModelCatalog.ENGRAM_I8_MATCH_PCT)
        assertEquals("+0.53%", ModelCatalog.ENGRAM_MATCH_DELTA_PCT)
        assertEquals("10.6 GB", ModelCatalog.ENGRAM_STORAGE_DELTA_GB)

        // English strings
        assertEquals("All-In-One Harmony Setup", EnglishStrings.onboardingTitle)
        assertTrue(EnglishStrings.includedCoreAiChip.contains("Qwen4-35B"))
        assertTrue(EnglishStrings.includedFastBoostChip.contains("DFlash2"))
        assertTrue(EnglishStrings.qualityRecommendedMetric.contains("95.49%"))
        assertTrue(EnglishStrings.qualityStudioMetric.contains("96.02%"))
        assertTrue(EnglishStrings.qualityStudioMetric.contains("+0.53%"))
        assertTrue(EnglishStrings.qualityRecommendedSubtitle.contains("10.6 GB"))
        assertTrue(EnglishStrings.qualityStudioSubtitle.contains("+0.53%"))
        assertTrue(EnglishStrings.onboardingReassuranceNote.contains("0.53%"))
        assertTrue(EnglishStrings.onboardingReassuranceNote.contains("96.02%"))
        assertTrue(EnglishStrings.onboardingReassuranceNote.contains("95.49%"))
        assertTrue(EnglishStrings.downloadAndStart21GbCta.contains("~21 GB"))
        assertTrue(EnglishStrings.knowledgeMemoryAdd20Gb.contains("+0.53%"))

        // Arabic strings
        assertEquals("إعداد هارموني المتكامل", ArabicStrings.onboardingTitle)
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.onboardingSubtitle))
        assertTrue(ArabicStrings.qualityRecommendedMetric.contains("95.49%"))
        assertTrue(ArabicStrings.qualityStudioMetric.contains("96.02%"))
        assertTrue(ArabicStrings.qualityStudioMetric.contains("+0.53%"))
        assertTrue(ArabicStrings.onboardingReassuranceNote.contains("0.53%"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.includedVisionChip))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.includedVoiceChip))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.includedFastBoostChip))
        assertTrue(ArabicStrings.downloadAndStart21GbCta.contains("~21 GB"))
        assertTrue(ArabicStrings.knowledgeMemoryAdd20Gb.contains("+0.53%"))
    }

    @Test
    fun firstTimeModelSetupGateHandlesFreshInstallReturningInstallDownloadAndDemoMode() {
        // 1. Fresh install -> show First-Time Setup Screen immediately
        assertTrue(
            shouldShowFirstTimeModelSetup(
                hasRequiredModelFiles = false,
                onboardingDismissed = false,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false,
                localFilesLoaded = false,
                disclaimerAccepted = false,
            ),
        )
        // 2. Returning user with models already installed -> skip setup screen
        assertFalse(
            shouldShowFirstTimeModelSetup(
                hasRequiredModelFiles = true,
                onboardingDismissed = false,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false,
                localFilesLoaded = true,
                disclaimerAccepted = true,
            ),
        )
        // 3. Returning user before initial IO scan finishes -> no launch flash
        assertFalse(
            shouldShowFirstTimeModelSetup(
                hasRequiredModelFiles = false,
                onboardingDismissed = false,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false,
                localFilesLoaded = false,
                disclaimerAccepted = true,
            ),
        )
        // 4. Play Store reviewer tapped "Preview demo first" -> dismiss setup screen
        assertFalse(
            shouldShowFirstTimeModelSetup(
                hasRequiredModelFiles = false,
                onboardingDismissed = true,
                endpointMode = EndpointMode.DEMO_REPLAY,
                engineRunning = false,
                localFilesLoaded = true,
                disclaimerAccepted = true,
            ),
        )
        // 5. Active first-time bundle download stays on setup screen even after trunk finishes before Engram/Vision
        assertTrue(
            shouldShowFirstTimeModelSetup(
                hasRequiredModelFiles = true,
                onboardingDismissed = false,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false,
                localFilesLoaded = true,
                disclaimerAccepted = true,
                onboardingDownloadActive = true,
            ),
        )
    }

    @Test
    fun pairedLocalArtifactResolverSupports10GbAnd20GbActiveEngramSwitchingAndFallback() {
        val dir = tempFolder.newFolder("engram_switch_test")
        val fTrunk = LocalModelFile(File(dir, ModelCatalog.V4_TRUNK_FILENAME), ModelRole.TRUNK, 1024L, false)
        val fTok = LocalModelFile(File(dir, ModelCatalog.TOKENIZER_FILENAME), ModelRole.TOKENIZER, 256L, false)
        val fQ4 = LocalModelFile(File(dir, ModelCatalog.ENGRAM_Q4_FILENAME), ModelRole.ENGRAM, 10_570_530_816L, false)
        val fI8 = LocalModelFile(File(dir, ModelCatalog.ENGRAM_I8_FILENAME), ModelRole.ENGRAM, 21_141_057_536L, false)
        val fVision = LocalModelFile(File(dir, ModelCatalog.VISION_FILENAME), ModelRole.VISION, 480_382_976L, false)

        val bothFiles = listOf(fTrunk, fTok, fQ4, fI8, fVision)

        // Default (empty preference) prefers 10 GB Q4
        val defaultPaired = ModelRepository.resolvePairedLocalArtifacts(bothFiles, selectedTrunkFilename = "", selectedEngramFilename = "")
        assertEquals(ModelCatalog.ENGRAM_Q4_FILENAME, defaultPaired.engram?.file?.name)
        assertNotNull(defaultPaired.vision)

        // Explicit switch to 20 GB INT8 selects I8 cleanly
        val switchedTo20 = ModelRepository.resolvePairedLocalArtifacts(
            files = bothFiles,
            selectedTrunkFilename = ModelCatalog.V4_TRUNK_FILENAME,
            selectedEngramFilename = ModelCatalog.ENGRAM_I8_FILENAME,
        )
        assertEquals(ModelCatalog.ENGRAM_I8_FILENAME, switchedTo20.engram?.file?.name)

        // Explicit switch back to 10 GB Q4 selects Q4 cleanly
        val switchedBackTo10 = ModelRepository.resolvePairedLocalArtifacts(
            files = bothFiles,
            selectedTrunkFilename = ModelCatalog.V4_TRUNK_FILENAME,
            selectedEngramFilename = ModelCatalog.ENGRAM_Q4_FILENAME,
        )
        assertEquals(ModelCatalog.ENGRAM_Q4_FILENAME, switchedBackTo10.engram?.file?.name)

        // If active Engram was removed, falls back smoothly to the remaining installed Engram
        val onlyI8Remaining = ModelRepository.resolvePairedLocalArtifacts(
            files = listOf(fTrunk, fTok, fI8, fVision),
            selectedTrunkFilename = ModelCatalog.V4_TRUNK_FILENAME,
            selectedEngramFilename = ModelCatalog.ENGRAM_Q4_FILENAME,
        )
        assertEquals(ModelCatalog.ENGRAM_I8_FILENAME, onlyI8Remaining.engram?.file?.name)
    }

    @Test
    fun firstTimeSetupIsZeroDecisionOneTap21GbWhileModelsScreenExposesOptional20GbUpgrade() {
        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("FirstTimeModelSetupContent("))
        assertTrue(appSrc.contains("HarmonyEmblem("))
        assertTrue(appSrc.contains("widthIn(max = 560.dp)"))
        assertTrue(appSrc.contains("safeDrawingPadding()"))
        assertTrue(appSrc.contains("IncludedFeatureBadge("))
        assertTrue(appSrc.contains("packCoreDownloadCta("))
        assertTrue(appSrc.contains("startRecommendedDownload(preferMaxQuality = false)"))
        assertTrue(appSrc.contains("tryPreviewFirstCta"))
        assertTrue(appSrc.contains("privacyPolicyLabel"))
        assertTrue(appSrc.contains("disclosureNonAffiliation"))
        // Screen #1 MUST have ZERO 10 GB vs 20 GB choice cards and ZERO Vision/DFlash2 checkboxes!
        assertFalse("Screen #1 must not show RadioButton choice cards", appSrc.contains("RadioButton("))
        assertFalse("Screen #1 must not show 20 GB I8_MAX choice", appSrc.contains("EngramChoice.I8_MAX"))
        assertFalse("Screen #1 must not show Vision/DFlash2 checkboxes", appSrc.contains("Checkbox("))

        // Models & Storage exposes strictly the 3 clean 1-click packs (no legacy 20 GB switcher clutter!)
        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertTrue(modelsSrc.contains("HarmonyPackCatalog.USER_VISIBLE_PACKS"))
        assertTrue(modelsSrc.contains("HarmonyThreePackCard("))
        assertFalse(modelsSrc.contains("KnowledgeMemorySwitcherCard("))

        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(Regex("versionCode\\s*=\\s*(9|[1-9]\\d+)").containsMatchIn(gradle))
        assertTrue(Regex("versionName\\s*=\\s*\"(0\\.([7-9]|[1-9]\\d+)|[1-9]\\d*\\.\\d+)\\.\\d+\"").containsMatchIn(gradle))
    }

    @Test
    fun v5aManifestDefaultBundleAlwaysIncludesVisionUnifiedDrafterAndChosenEngram() {
        val v5aCatalog = ModelCatalog.defaultArtifacts.map { art ->
            if (art.filename == ModelCatalog.V6B_TRUNK_FILENAME) art.copy(recommended = false) else art
        } + listOf(
            com.harmony.qwen4.models.ModelArtifact(
                id = "trunk_v5a_synthetic",
                name = "V5-A Test Trunk",
                filename = ModelCatalog.V5A_TRUNK_FILENAME,
                role = ModelRole.TRUNK,
                sizeBytes = ModelCatalog.V5A_TRUNK_SIZE_BYTES,
                sha256 = "a".repeat(64),
                description = "Synthetic V5-A manifest entry for migration coverage.",
                recommended = true,
                generation = com.harmony.qwen4.models.ModelGeneration.V5A,
            ),
            com.harmony.qwen4.models.ModelArtifact(
                id = "dflash2_v5a_synthetic",
                name = "V5-A Test Drafter",
                filename = ModelCatalog.V5A_DFLASH2_FILENAME,
                role = ModelRole.DFLASH2,
                sizeBytes = ModelCatalog.V5A_DFLASH2_SIZE_BYTES,
                sha256 = "b".repeat(64),
                description = "Synthetic V5-A drafter for migration coverage.",
                recommended = true,
                generation = com.harmony.qwen4.models.ModelGeneration.V5A,
            ),
        )
        val v5aBundle = ModelCatalog.defaultBundleArtifacts(engramChoice = EngramChoice.Q4_FAST, catalog = v5aCatalog)
        assertEquals(7, v5aBundle.size) // V5-A trunk (no V6-B W2 LM-Head) + Core AI companions (optional Image & Voice excluded!)
        assertTrue(v5aBundle.any { it.filename == ModelCatalog.V5A_TRUNK_FILENAME })
        assertTrue(v5aBundle.any { it.filename == ModelCatalog.V5A_DFLASH2_FILENAME })
        assertTrue(v5aBundle.any { it.filename == ModelCatalog.VISION_FILENAME })
        assertTrue(v5aBundle.any { it.filename == ModelCatalog.TOKENIZER_FILENAME })
        assertTrue(v5aBundle.any { it.filename == ModelCatalog.ENGRAM_Q4_FILENAME })
        assertFalse(v5aBundle.any { it.role == ModelRole.OVERLAY })
        assertFalse(v5aBundle.any { it.role == ModelRole.IMAGE_PACK })
        assertFalse(v5aBundle.any { it.role == ModelRole.AUDIO_PACK })
    }

    @Test
    fun viewModelPersistsEngramSelectionAndUsesDefaultBundleWithVision() {
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("ModelCatalog.defaultBundleArtifacts("))
        assertTrue(vmSrc.contains("fun startRecommendedDownload("))
        assertTrue(vmSrc.contains("fun selectActiveEngram("))
        assertTrue(vmSrc.contains("fun dismissOnboarding("))
        assertTrue(vmSrc.contains("prefs.selectedEngramFile"))
        assertTrue(vmSrc.contains("prefs.onboardingDismissed"))

        val repoSrc = resolveAppFile("src/main/java/com/harmony/qwen4/models/ModelRepository.kt").readText()
        assertTrue(repoSrc.contains("selectedEngramFilename = prefs.selectedEngramFile"))
    }

    @Test
    fun chatScreenWelcomeOnboardingDelegatesToZeroCheckboxFirstTimeSetup() {
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("FirstTimeModelSetupContent("))
        assertFalse(chatSrc.contains("Include Speed Booster"))
        assertFalse(chatSrc.contains("Include Camera & Photo Vision"))
    }

    @Test
    fun networkMonitorClassifiesWifiMeteredCellularAndOfflineAndGuardsLargeDownloads() {
        // Wi-Fi unmetered -> WIFI_UNMETERED
        assertEquals(
            NetworkStatus.WIFI_UNMETERED,
            NetworkMonitor.classifyNetworkCapabilities(hasInternet = true, hasWifi = true, isNotMetered = true),
        )
        // Metered Wi-Fi hotspot (hasWifi = true, isNotMetered = false) -> CELLULAR_OR_METERED (never bypass 21-39 GB warning!)
        assertEquals(
            NetworkStatus.CELLULAR_OR_METERED,
            NetworkMonitor.classifyNetworkCapabilities(hasInternet = true, hasWifi = true, isNotMetered = false),
        )
        // Unmetered non-Wi-Fi (e.g. Ethernet) -> WIFI_UNMETERED
        assertEquals(
            NetworkStatus.WIFI_UNMETERED,
            NetworkMonitor.classifyNetworkCapabilities(hasInternet = true, hasWifi = false, isNotMetered = true),
        )
        // Cellular 5G (hasInternet = true, hasWifi = false, isNotMetered = false) -> CELLULAR_OR_METERED
        assertEquals(
            NetworkStatus.CELLULAR_OR_METERED,
            NetworkMonitor.classifyNetworkCapabilities(hasInternet = true, hasWifi = false, isNotMetered = false),
        )
        // Offline -> OFFLINE
        assertEquals(
            NetworkStatus.OFFLINE,
            NetworkMonitor.classifyNetworkCapabilities(hasInternet = false, hasWifi = false, isNotMetered = false),
        )
        assertEquals(
            NetworkStatus.OFFLINE,
            NetworkMonitor.classifyNetworkCapabilities(hasInternet = false, hasWifi = true, isNotMetered = true),
        )

        // Large-download guard (>= 500 MiB on cellular requires confirmation; small tokenizer or Wi-Fi does not)
        assertTrue(NetworkMonitor.shouldConfirmMobileDataDownload(NetworkStatus.CELLULAR_OR_METERED, 21_141_057_536L))
        assertTrue(NetworkMonitor.shouldConfirmMobileDataDownload(NetworkStatus.CELLULAR_OR_METERED, NetworkMonitor.LARGE_DOWNLOAD_WARN_BYTES))
        assertFalse(NetworkMonitor.shouldConfirmMobileDataDownload(NetworkStatus.CELLULAR_OR_METERED, 6_074_368L))
        assertFalse(NetworkMonitor.shouldConfirmMobileDataDownload(NetworkStatus.WIFI_UNMETERED, 21_141_057_536L))
        assertFalse(NetworkMonitor.shouldConfirmMobileDataDownload(NetworkStatus.OFFLINE, 21_141_057_536L))

        assertEquals("~20 GB", NetworkMonitor.formatApproximateDownloadSize(21_141_057_536L))
        assertEquals("~10 GB", NetworkMonitor.formatApproximateDownloadSize(10_570_530_816L))
    }

    @Test
    fun wifiNoticeAndMobileDataWarningStringsExistInEnglishAndArabicAndAreWiredLive() {
        // English strings
        assertTrue(EnglishStrings.networkWifiConnected21Gb.contains("~21 GB"))
        assertTrue(EnglishStrings.networkWifiConnected21Gb.contains("Wi-Fi"))
        assertTrue(EnglishStrings.networkCellularWarning21Gb.contains("~21 GB"))
        assertTrue(EnglishStrings.networkCellularWarning21Gb.contains("Wi-Fi"))
        assertTrue(EnglishStrings.networkOfflineNotice21Gb.contains("~21 GB"))
        assertEquals("Not on Wi-Fi — Download ~21 GB?", EnglishStrings.mobileDataDialogTitle("~21 GB"))
        assertEquals("Not on Wi-Fi — Download ~20 GB?", EnglishStrings.mobileDataDialogTitle("~20 GB"))
        assertTrue(EnglishStrings.mobileDataDialogBody.contains("Wi-Fi"))
        assertEquals("Wait for Wi-Fi", EnglishStrings.mobileDataWaitForWifiBtn)
        assertEquals("Download on Mobile Data", EnglishStrings.mobileDataProceedAnywayBtn)

        // Arabic strings
        assertTrue(ArabicStrings.networkWifiConnected21Gb.contains("~21 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.networkWifiConnected21Gb))
        assertTrue(ArabicStrings.networkCellularWarning21Gb.contains("~21 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.networkCellularWarning21Gb))
        assertTrue(ArabicStrings.networkOfflineNotice21Gb.contains("~21 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.networkOfflineNotice21Gb))
        assertEquals("لست متصلاً بـ Wi-Fi — تحميل ~21 GB؟", ArabicStrings.mobileDataDialogTitle("~21 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.mobileDataDialogBody))
        assertEquals("الانتظار حتى Wi-Fi", ArabicStrings.mobileDataWaitForWifiBtn)
        assertEquals("التحميل عبر بيانات الجوال", ArabicStrings.mobileDataProceedAnywayBtn)

        // Live wiring in HarmonyApp, ModelsScreen, and non-dangerous ACCESS_NETWORK_STATE in manifest
        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("rememberLiveNetworkStatus()"))
        assertTrue(appSrc.contains("MobileDataDownloadDialog("))

        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertTrue(modelsSrc.contains("rememberLiveNetworkStatus()"))
        assertTrue(modelsSrc.contains("MobileDataDownloadDialog("))
        assertTrue(modelsSrc.contains("NetworkMonitor.shouldConfirmMobileDataDownload("))

        val manifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.ACCESS_NETWORK_STATE"))
    }
}
