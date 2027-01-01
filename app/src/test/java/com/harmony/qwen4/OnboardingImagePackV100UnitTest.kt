// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ImageModelPack
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OnboardingImagePackV100UnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun defaultOnboardingProvisionsCoreSuiteWithLazyOnDemandImageStudio() {
        val initial = HarmonyUiState()
        assertFalse(
            "v3.0.1: 16.05 GiB Image Studio MUST be lazy on-demand (excluded from Day-1 onboarding default)",
            initial.onboardingIncludeImagePack,
        )
        assertEquals(EngramChoice.Q4_FAST, initial.onboardingEngram)
        assertTrue(initial.onboardingIncludeVision)
        assertTrue(initial.onboardingIncludeDflash2)

        val coreDayOneBundle = ModelCatalog.defaultBundleArtifacts(EngramChoice.Q4_FAST)
        val expectedCoreCount = com.harmony.qwen4.models.HarmonyPackCatalog
            .resolvePackArtifacts(com.harmony.qwen4.models.HarmonyPackId.CORE_AI).size
        assertEquals(expectedCoreCount, coreDayOneBundle.size)
        assertFalse(
            "Default Core AI bundle MUST exclude optional Image Generation artifacts until user taps Image Generation",
            coreDayOneBundle.any { it.role == ModelRole.IMAGE_PACK },
        )
        assertFalse(
            "Default Core AI bundle MUST exclude optional Voice pack artifacts until user taps Voice",
            coreDayOneBundle.any { it.role == ModelRole.AUDIO_PACK },
        )

        val fullWithImageBundle = ModelCatalog.defaultBundleArtifacts(EngramChoice.Q4_FAST, includeImagePack = true)
        assertEquals(expectedCoreCount + 6, fullWithImageBundle.size)
        assertTrue(
            "Opt-in Image Studio bundle MUST include FLUX.2-klein-4B Image Generation artifacts",
            fullWithImageBundle.any { it.role == ModelRole.IMAGE_PACK && it.filename == ImageModelCatalog.FLUX2_DIT_FILENAME },
        )

        val coreOnlyBytes = coreDayOneBundle.sumOf { it.sizeBytes }
        val plan = ImageModelCatalog.computeOnboardingDownloadPlan(
            qwen4BundleBytes = coreOnlyBytes,
            includeImagePack = false,
        )
        assertFalse(plan.includeImagePack)
        assertEquals(coreOnlyBytes, plan.qwen4Bytes)
        assertEquals(0L, plan.imagePackBytes)
        assertEquals(coreOnlyBytes, plan.totalBytes)
        assertTrue(plan.requiresWifiWarningOnCellular)
        assertTrue(NetworkMonitor.shouldConfirmMobileDataDownload(NetworkStatus.CELLULAR_OR_METERED, plan.totalBytes))

        val enCta = EnglishStrings.imageGen.onboardingDownloadCta(
            isArabic = false,
            includeImagePack = false,
            totalSizeLabel = plan.totalSizeLabel,
            default21GbCta = EnglishStrings.downloadAndStart21GbCta,
        )
        val arCta = ArabicStrings.imageGen.onboardingDownloadCta(
            isArabic = true,
            includeImagePack = false,
            totalSizeLabel = plan.totalSizeLabel,
            default21GbCta = ArabicStrings.downloadAndStart21GbCta,
        )
        assertEquals(EnglishStrings.downloadAndStart21GbCta, enCta)
        assertEquals(ArabicStrings.downloadAndStart21GbCta, arCta)
        val expectedCoreGib = "~${com.harmony.qwen4.models.HarmonyPackCatalog.formatPackGib(com.harmony.qwen4.models.HarmonyPackCatalog.CORE_PACK.totalBytes)}"
        assertTrue(enCta.contains(expectedCoreGib))
        assertTrue(arCta.contains(expectedCoreGib))
    }

    @Test
    fun togglingOptionalImagePackDynamicallyUpdatesTotalGbCtaAndWifiThreshold() {
        val coreBytes = ModelCatalog.defaultBundleArtifacts(EngramChoice.Q4_FAST)
            .filter { it.role != ModelRole.IMAGE_PACK }
            .sumOf { it.sizeBytes }
        val defaultPack = ImageModelCatalog.defaultOfficialPack()
        val expectedDelta = "+${ImageModelCatalog.formatPackSizeGb(defaultPack.totalDiskBytes)}"
        val expectedCombined = "~${ImageModelCatalog.formatPackSizeGb(coreBytes + defaultPack.totalDiskBytes)}"

        val planOn = ImageModelCatalog.computeOnboardingDownloadPlan(
            qwen4BundleBytes = coreBytes,
            includeImagePack = true,
            imagePack = defaultPack,
        )
        assertTrue(planOn.includeImagePack)
        assertEquals(defaultPack.totalDiskBytes, planOn.imagePackBytes)
        assertEquals(coreBytes + defaultPack.totalDiskBytes, planOn.totalBytes)
        assertEquals(expectedDelta, planOn.imagePackDeltaLabel)
        assertEquals(expectedCombined, planOn.totalSizeLabel)
        assertTrue(planOn.requiresWifiWarningOnCellular)
        assertTrue(NetworkMonitor.shouldConfirmMobileDataDownload(NetworkStatus.CELLULAR_OR_METERED, defaultPack.totalDiskBytes))
        assertTrue(NetworkMonitor.shouldConfirmMobileDataDownload(NetworkStatus.CELLULAR_OR_METERED, planOn.totalBytes))

        val enCtaOn = EnglishStrings.imageGen.onboardingDownloadCta(
            isArabic = false,
            includeImagePack = true,
            totalSizeLabel = planOn.totalSizeLabel,
            default21GbCta = EnglishStrings.downloadAndStart21GbCta,
        )
        val arCtaOn = ArabicStrings.imageGen.onboardingDownloadCta(
            isArabic = true,
            includeImagePack = true,
            totalSizeLabel = planOn.totalSizeLabel,
            default21GbCta = ArabicStrings.downloadAndStart21GbCta,
        )
        assertEquals("Set Up All-In-One Harmony ($expectedCombined)", enCtaOn)
        assertEquals("إعداد هارموني المتكامل ($expectedCombined)", arCtaOn)

        // Prove sizing is strictly dynamic (not hardcoded) using a custom-sized pack (12.0 GB)
        val customPack = defaultPack.copy(
            id = "custom_test_pack",
            totalDiskBytes = 12L * 1024L * 1024L * 1024L,
        )
        val customPlan = ImageModelCatalog.computeOnboardingDownloadPlan(
            qwen4BundleBytes = 21L * 1024L * 1024L * 1024L,
            includeImagePack = true,
            imagePack = customPack,
        )
        assertEquals("+12.0 GB", customPlan.imagePackDeltaLabel)
        assertEquals("~33.0 GB", customPlan.totalSizeLabel)
        assertTrue(customPlan.requiresWifiWarningOnCellular)

        // Even standalone image pack (when Qwen4 is already installed = 0 pending bytes) enforces Wi-Fi warning
        val standaloneImgPlan = ImageModelCatalog.computeOnboardingDownloadPlan(
            qwen4BundleBytes = 0L,
            includeImagePack = true,
            imagePack = defaultPack,
        )
        assertTrue(standaloneImgPlan.requiresWifiWarningOnCellular)
        assertEquals(defaultPack.totalDiskBytes, standaloneImgPlan.totalBytes)
    }

    @Test
    fun bilingualEnglishAndArabicRtlOnboardingAndModelsStringsAreCompleteAndWired() {
        val enIg = EnglishStrings.imageGen
        val arIg = ArabicStrings.imageGen

        assertEquals("Harmony Image Studio", enIg.onboardingImagePackTitle)
        assertEquals("Built-In", enIg.onboardingImagePackBadge)
        assertTrue(enIg.onboardingImagePackSubtitle.contains("Built-in from Day 1"))
        assertTrue(enIg.onboardingImagePackSelectedHint.isNotBlank())
        assertTrue(enIg.modelsImageStudioSectionTitle.contains("Harmony Image Studio"))

        assertEquals("استوديو صور هارموني", arIg.onboardingImagePackTitle)
        assertEquals("مدمج", arIg.onboardingImagePackBadge)
        assertTrue(arIg.onboardingImagePackSubtitle.contains("مدمج"))
        assertTrue(OfflineTtsController.containsArabicScript(arIg.onboardingImagePackTitle))
        assertTrue(OfflineTtsController.containsArabicScript(arIg.onboardingImagePackSubtitle))
        assertTrue(OfflineTtsController.containsArabicScript(arIg.onboardingImagePackSelectedHint))
        assertTrue(OfflineTtsController.containsArabicScript(arIg.modelsImageStudioSectionTitle))
        assertTrue(OfflineTtsController.containsArabicScript(arIg.modelsImageStudioInstallBtnPrefix))
        assertTrue(OfflineTtsController.containsArabicScript(arIg.modelsImageStudioInstalledBadge))
        assertTrue(OfflineTtsController.containsArabicScript(arIg.modelsImageStudioPendingNotice))

        // Verify dynamic EN & AR network notices embed the exact combined size
        for (status in NetworkStatus.entries) {
            val enNet = enIg.onboardingNetworkNotice(isArabic = false, status = status, totalSizeLabel = "~39.4 GB")
            val arNet = arIg.onboardingNetworkNotice(isArabic = true, status = status, totalSizeLabel = "~39.4 GB")
            assertTrue(enNet.contains("~39.4 GB"))
            assertTrue(enNet.contains("Wi-Fi"))
            assertTrue(arNet.contains("~39.4 GB"))
            assertTrue(OfflineTtsController.containsArabicScript(arNet))
        }
        assertTrue(enIg.installPackWifiHintFor(false, "7.1 GB").contains("7.1 GB"))
        assertTrue(arIg.installPackWifiHintFor(true, "7.1 GB").contains("7.1 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(arIg.installPackWifiHintFor(true, "7.1 GB")))

        // Verify live 3-pack wiring across HarmonyApp, ModelsScreen, and ImageGenComponents (zero optional-pack switch on Screen #1!)
        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("ModelCatalog.mergeBuiltInDayOneDefaults("))
        assertTrue(appSrc.contains("packImageTitle"))
        assertTrue(appSrc.contains("packCoreDownloadCta("))
        assertFalse("Screen #1 must not expose an optional Image Studio toggle switch", appSrc.contains("setOnboardingIncludeImagePack("))

        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertTrue(modelsSrc.contains("HarmonyPackCatalog.USER_VISIBLE_PACKS"))
        assertTrue(modelsSrc.contains("vm.startPackDownload("))
        assertTrue(modelsSrc.contains("NetworkMonitor.shouldConfirmMobileDataDownload(networkStatus, neededBytes)"))

        val componentsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ImageGenComponents.kt").readText()
        assertTrue(componentsSrc.contains("ImageModelCatalog.defaultOfficialPack()"))
        assertTrue(componentsSrc.contains("installPackWifiHintFor("))
    }

    @Test
    fun catalogArtifactsForPackEnforcesCommercialGuardAndVerifiedSha256() {
        val pack = ImageModelCatalog.defaultOfficialPack()
        val validSha = "a".repeat(64)
        val catalog = listOf(
            ModelArtifact(
                id = "img_dit",
                name = "DiT",
                filename = pack.ditFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 6_175_780_864L,
                sha256 = validSha,
                description = "DiT",
            ),
            ModelArtifact(
                id = "img_tok",
                name = "Ming Tokenizer",
                filename = pack.tokenizerFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 12_210_709L,
                sha256 = "e7ff01708d504f7bf4dbf7f5815adde57bab9a40e7f563ab6ad1acace4464917",
                description = "Ming BailingMoeV2 ByteLevel BPE Tokenizer",
            ),
            ModelArtifact(
                id = "img_te_unverified",
                name = "TE Unverified",
                filename = pack.teFilename,
                role = ModelRole.IMAGE_PACK,
                sizeBytes = 10_791_755_776L,
                sha256 = "", // missing SHA-256 -> must be excluded!
                description = "TE",
            ),
        )
        val resolved = ImageModelCatalog.catalogArtifactsForPack(pack, catalog)
        assertEquals(2, resolved.size)
        assertEquals(setOf(pack.ditFilename, pack.tokenizerFilename), resolved.map { it.filename }.toSet())

        // Verify IMAGE_PACK downloads route into models/image/ so Engine v1.5.0 probe_sibling_tokenizer finds mllm_tokenizer.json
        val workerSrc = resolveAppFile("src/main/java/com/harmony/qwen4/models/ModelDownloadWorker.kt").readText()
        assertTrue(workerSrc.contains("ImageModelCatalog.IMAGE_MODELS_SUBDIR"))
        assertTrue(workerSrc.contains("ImageModelCatalog.imageModelsDir(context)"))

        val nonCommercialPack = ImageModelPack(
            id = "nc_pack",
            displayName = "Non-Commercial Research Pack",
            licenseSpdx = "FLUX-1-Dev-NC",
            commercialAllowed = false,
            isDefault = false,
            defaultSteps = 4,
            peakStageRamMb = 5_000L,
            totalDiskBytes = 7_000_000_000L,
            ditFilename = pack.ditFilename,
            teFilename = pack.teFilename,
            vaeFilename = pack.vaeFilename,
            description = "Non-commercial",
        )
        assertTrue(
            "Commercial License Guard MUST block non-commercial packs from official downloads",
            ImageModelCatalog.catalogArtifactsForPack(nonCommercialPack, catalog).isEmpty(),
        )
    }
}
