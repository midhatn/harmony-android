// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.engine.HardwareCompatibilityTier
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.roundToLong

class HardwareCompatibilityTest {

    private fun gib(value: Double): Long = (value * 1024.0 * 1024.0 * 1024.0).roundToLong()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate repo file $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun galaxyS23Plus8GbSm8550RunsElasticCoreWithCpuNoticeWhile6GbBlocksAsInsufficientRam() {
        val soc = DspSkelExtractor.resolveSocProfile("SM8550")
        assertEquals(DspSkelExtractor.SupportTier.UNSUPPORTED, soc.tier)

        // 8 GB phone: first-class Core AI elastic support AND Path-A-strict Image Gen unlocked!
        val report8Gb = HardwareCompatibility.classify(
            totalRamBytes = gib(7.4),
            socProfile = soc,
        )
        assertEquals(HardwareCompatibilityTier.CPU_ONLY_SLOW, report8Gb.tier)
        assertEquals(DeviceRamTier.TIER_8GB, report8Gb.ramTier)
        assertEquals("~8 GB", report8Gb.detectedRamGbLabel)
        assertTrue(report8Gb.requiresSlowCpuConfirmation)
        assertTrue(report8Gb.usesAutomatic8GbElasticProfile)
        assertFalse(report8Gb.blocksOfficial35bDownload)
        assertTrue("8 GB phone must unlock Image Generation via Path-A-strict", report8Gb.supportsImageGeneration)
        assertTrue("8 GB phone must automatically enable Path-A-strict for Image Generation", report8Gb.usesImagePathAStrict)
        assertFalse(report8Gb.ramUnknownFallback)

        // 6 GB phone (< 6,144 MiB kernel totalMem): still blocked as INSUFFICIENT_RAM
        val report6Gb = HardwareCompatibility.classify(
            totalRamBytes = gib(5.5),
            socProfile = soc,
        )
        assertEquals(HardwareCompatibilityTier.INSUFFICIENT_RAM, report6Gb.tier)
        assertEquals(DeviceRamTier.SUB_8GB, report6Gb.ramTier)
        assertEquals("~6 GB", report6Gb.detectedRamGbLabel)
        assertTrue(report6Gb.blocksOfficial35bDownload)
        assertFalse(report6Gb.allowsDirectDownload)
        assertFalse(report6Gb.requiresSlowCpuConfirmation)
        assertFalse(report6Gb.supportsImageGeneration)
    }

    @Test
    fun galaxyS23Ultra12GbSm8550ClassifiesAsCpuOnlySlow() {
        val soc = DspSkelExtractor.resolveSocProfile("SM8550")
        assertEquals(DspSkelExtractor.SupportTier.UNSUPPORTED, soc.tier)

        val report = HardwareCompatibility.classify(
            totalRamBytes = gib(11.1),
            socProfile = soc,
        )
        assertEquals(HardwareCompatibilityTier.CPU_ONLY_SLOW, report.tier)
        assertEquals("~12 GB", report.detectedRamGbLabel)
        assertTrue(report.requiresSlowCpuConfirmation)
        assertFalse(report.blocksOfficial35bDownload)
        assertFalse(report.allowsDirectDownload)
        assertFalse(report.ramUnknownFallback)
    }

    @Test
    fun tier1KernelFloor12GbSm8750ClassifiesAsTier1Ready() {
        val soc = DspSkelExtractor.resolveSocProfile("SM8750-AB")
        assertEquals(DspSkelExtractor.SupportTier.BETA_SM8750, soc.tier)

        val report = HardwareCompatibility.classify(
            totalRamBytes = gib(10.6),
            socProfile = soc,
        )
        assertEquals(HardwareCompatibilityTier.TIER1_READY, report.tier)
        assertEquals("~12 GB", report.detectedRamGbLabel)
        assertTrue(report.allowsDirectDownload)
        assertFalse(report.requiresSlowCpuConfirmation)
        assertFalse(report.blocksOfficial35bDownload)
    }

    @Test
    fun flagship16GbSm8850And12GbSm8845ClassifyAsTier1Ready() {
        val sm8850 = DspSkelExtractor.resolveSocProfile("SM8850-AC")
        assertEquals(DspSkelExtractor.SupportTier.VERIFIED_SM8850, sm8850.tier)
        val r8850 = HardwareCompatibility.classify(gib(15.2), sm8850)
        assertEquals(HardwareCompatibilityTier.TIER1_READY, r8850.tier)
        assertEquals("~16 GB", r8850.detectedRamGbLabel)
        assertTrue(r8850.allowsDirectDownload)

        val sm8845 = DspSkelExtractor.resolveSocProfile("SM8845")
        assertEquals(DspSkelExtractor.SupportTier.BETA_SM8845, sm8845.tier)
        val r8845 = HardwareCompatibility.classify(gib(11.0), sm8845)
        assertEquals(HardwareCompatibilityTier.TIER1_READY, r8845.tier)
        assertEquals("~12 GB", r8845.detectedRamGbLabel)
        assertTrue(r8845.allowsDirectDownload)
    }

    @Test
    fun eightGbBaseTrimOnTier1SocRunsElasticCoreAutomaticallyAndGatesImageGeneration() {
        // 8 GB trims of Tier-1 phones/tablets run Core AI elastic + Path-A-strict Image Gen automatically,
        // while still blocking 6 GB (< 8 GB) phones!
        val sm8850 = DspSkelExtractor.resolveSocProfile("SM8850")
        val report8Gb = HardwareCompatibility.classify(gib(7.5), sm8850)
        assertEquals(HardwareCompatibilityTier.TIER1_READY, report8Gb.tier)
        assertEquals(DeviceRamTier.TIER_8GB, report8Gb.ramTier)
        assertEquals("~8 GB", report8Gb.detectedRamGbLabel)
        assertTrue(report8Gb.allowsDirectDownload)
        assertTrue(report8Gb.usesAutomatic8GbElasticProfile)
        assertFalse(report8Gb.blocksOfficial35bDownload)
        assertTrue(report8Gb.supportsImageGeneration)
        assertTrue(report8Gb.usesImagePathAStrict)

        val report6Gb = HardwareCompatibility.classify(gib(5.5), sm8850)
        assertEquals(HardwareCompatibilityTier.INSUFFICIENT_RAM, report6Gb.tier)
        assertTrue(report6Gb.blocksOfficial35bDownload)
        assertFalse(report6Gb.supportsImageGeneration)
    }

    @Test
    fun exactRamBoundariesSeparateSub8Gb8GbAnd12GbImageGenCleanly() {
        assertEquals(6_442_450_944L, HardwareCompatibility.MIN_REQUIRED_RAM_BYTES) // 6,144 MiB (8 GB Core floor)
        assertEquals(6_442_450_944L, HardwareCompatibility.IMAGE_GEN_MIN_RAM_BYTES) // 6,144 MiB (8 GB Image Gen floor)
        val sm8850 = DspSkelExtractor.resolveSocProfile("SM8850")

        val belowCore = HardwareCompatibility.classify(
            totalRamBytes = HardwareCompatibility.MIN_REQUIRED_RAM_BYTES - 1L,
            socProfile = sm8850,
        )
        assertEquals(HardwareCompatibilityTier.INSUFFICIENT_RAM, belowCore.tier)
        assertFalse(belowCore.supportsImageGeneration)

        val at8GbFloor = HardwareCompatibility.classify(
            totalRamBytes = HardwareCompatibility.MIN_REQUIRED_RAM_BYTES,
            socProfile = sm8850,
        )
        assertEquals(HardwareCompatibilityTier.TIER1_READY, at8GbFloor.tier)
        assertEquals(DeviceRamTier.TIER_8GB, at8GbFloor.ramTier)
        assertTrue(at8GbFloor.supportsImageGeneration)
        assertTrue(at8GbFloor.usesImagePathAStrict)

        val justBelow12Gb = HardwareCompatibility.classify(
            totalRamBytes = 10_000L * 1024L * 1024L - 1L,
            socProfile = sm8850,
        )
        assertEquals(HardwareCompatibilityTier.TIER1_READY, justBelow12Gb.tier)
        assertEquals(DeviceRamTier.TIER_8GB, justBelow12Gb.ramTier)
        assertTrue(justBelow12Gb.supportsImageGeneration)
        assertTrue(justBelow12Gb.usesImagePathAStrict)

        val at12GbFloor = HardwareCompatibility.classify(
            totalRamBytes = 10_000L * 1024L * 1024L,
            socProfile = sm8850,
        )
        assertEquals(HardwareCompatibilityTier.TIER1_READY, at12GbFloor.tier)
        assertEquals(DeviceRamTier.TIER_12GB, at12GbFloor.ramTier)
        assertTrue(at12GbFloor.supportsImageGeneration)
        assertFalse(at12GbFloor.usesImagePathAStrict)
    }

    @Test
    fun zeroOrNegativeTotalMemUsesDefensiveFallbackWithoutFalseRamLockout() {
        val sm8850 = DspSkelExtractor.resolveSocProfile("SM8850")
        val unknownZero = HardwareCompatibility.classify(0L, sm8850)
        assertEquals(HardwareCompatibilityTier.TIER1_READY, unknownZero.tier)
        assertTrue(unknownZero.ramUnknownFallback)
        assertEquals("", unknownZero.detectedRamGbLabel)
        assertFalse(unknownZero.blocksOfficial35bDownload)

        val unsupportedNeg = HardwareCompatibility.classify(-1L, DspSkelExtractor.resolveSocProfile("SM8550"))
        assertEquals(HardwareCompatibilityTier.CPU_ONLY_SLOW, unsupportedNeg.tier)
        assertTrue(unsupportedNeg.ramUnknownFallback)
        assertEquals("", unsupportedNeg.detectedRamGbLabel)
        assertFalse(unsupportedNeg.blocksOfficial35bDownload)
        assertTrue(unsupportedNeg.requiresSlowCpuConfirmation)
    }

    @Test
    fun bilingualEnglishAndArabicStringsAndXmlResourcesExistAndStayConsumerPlain() {
        // In-app reactive AppStrings (English + Arabic RTL)
        assertEquals("8 GB RAM Required", EnglishStrings.hwRamRequiredTitle)
        assertTrue(EnglishStrings.hwRamRequiredBody("~6 GB").contains("~6 GB"))
        assertTrue(EnglishStrings.hwRamRequiredBody("").contains("8 GB"))
        assertEquals("Try Interactive Demo", EnglishStrings.hwTryInteractiveDemoCta)
        assertEquals("Load a smaller custom model", EnglishStrings.hwLoadSmallerCustomModelLink)
        assertTrue(EnglishStrings.hwCpuSlowNoticeBody.contains("Snapdragon"))
        assertTrue(EnglishStrings.hwCpuSlowDialogBody.contains("Harmony V8 Core"))

        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwRamRequiredTitle))
        assertTrue(ArabicStrings.hwRamRequiredTitle.contains("8 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwRamRequiredBody("~6 GB")))
        assertTrue(ArabicStrings.hwRamRequiredBody("~6 GB").contains("~6 GB"))
        assertTrue(ArabicStrings.hwRamRequiredBody("").contains("8 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwTryInteractiveDemoCta))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwLoadSmallerCustomModelLink))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwCpuSlowNoticeTitle))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwCpuSlowNoticeBody))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwCpuSlowDialogTitle))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwCpuSlowDialogBody))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwCpuSlowProceedAnywayBtn))

        // Consumer-plain copy: no hex/ISA/kernel jargon in Screen #1 compatibility text
        val consumerStrings = listOf(
            EnglishStrings.hwRamRequiredTitle,
            EnglishStrings.hwRamRequiredBody("~8 GB"),
            EnglishStrings.hwCpuSlowNoticeTitle,
            EnglishStrings.hwCpuSlowNoticeBody,
            EnglishStrings.hwCpuSlowDialogTitle,
            EnglishStrings.hwCpuSlowDialogBody,
            ArabicStrings.hwRamRequiredTitle,
            ArabicStrings.hwRamRequiredBody("~8 GB"),
            ArabicStrings.hwCpuSlowNoticeTitle,
            ArabicStrings.hwCpuSlowNoticeBody,
        )
        for (txt in consumerStrings) {
            assertFalse("Consumer copy should avoid ISA jargon: $txt", txt.contains("HVX"))
            assertFalse("Consumer copy should avoid kernel jargon: $txt", txt.contains("lmkd"))
            assertFalse("Consumer copy should avoid hex codes: $txt", txt.contains("0x"))
        }

        // XML resources parity in values/strings.xml and values-ar/strings.xml
        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        val requiredKeys = listOf(
            "hw_gate_ram_required_title",
            "hw_gate_ram_required_body",
            "hw_gate_try_demo_cta",
            "hw_gate_load_smaller_model_link",
            "hw_gate_cpu_slow_title",
            "hw_gate_cpu_slow_body",
            "hw_gate_cpu_slow_dialog_title",
            "hw_gate_cpu_slow_dialog_body",
            "hw_gate_cpu_slow_confirm_btn",
        )
        for (key in requiredKeys) {
            assertTrue("Missing $key in values/strings.xml", enXml.contains("name=\"$key\""))
            assertTrue("Missing $key in values-ar/strings.xml", arXml.contains("name=\"$key\""))
        }
    }

    @Test
    fun screenOneWiringAndPlayConsoleTargetingDocAreComplete() {
        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("HardwareCompatibilityNoticeCard("))
        assertTrue(appSrc.contains("CpuSlowDownloadConfirmDialog("))
        assertTrue(appSrc.contains("hwTryInteractiveDemoCta"))
        assertTrue(appSrc.contains("hwLoadSmallerCustomModelLink"))
        assertTrue(appSrc.contains("onOpenCustomModels"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("HardwareCompatibility.classify("))
        assertTrue(vmSrc.contains("HardwareCompatibility.readTotalPhysicalRamBytes("))

        val doc = resolveRepoFile("play-store/DEVICE_CATALOG_TARGETING.md").readText()
        assertTrue(doc.contains("SPDX-License-Identifier: Apache-2.0"))
        assertTrue(doc.contains("12 GB"))
        assertTrue(doc.contains("INSUFFICIENT_RAM"))
        assertTrue(doc.contains("CPU_ONLY_SLOW"))
        assertTrue(doc.contains("TIER1_READY"))
        assertTrue(doc.contains("Try Interactive Demo"))
    }
}
