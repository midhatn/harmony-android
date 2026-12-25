// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.graphics.Color
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineCapabilities
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.engine.HardwareCompatibilityTier
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.socTierColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.roundToLong

class FlagshipSocSupportV110UnitTest {

    private fun gib(value: Double): Long = (value * 1024.0 * 1024.0 * 1024.0).roundToLong()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun sm8975AllSkusAndCodenamesRouteToBetaSm8975V81() {
        val cases = listOf(
            Triple("SM8975", "SM8975", ""),
            Triple("SM8975-AC", "", ""),
            Triple("QTI SM8975", "", ""),
            Triple("Snapdragon 8 Elite Extreme Gen 6", "", ""),
            Triple("Snapdragon 8 Elite Gen 6 Extreme", "", ""),
            Triple("Snapdragon 8 Elite Gen 6 Pro", "", ""),
            Triple("Snapdragon 8 Elite Pro Gen 6", "", ""),
            Triple("", "", "hawi"),
            Triple("", "", "qti_hawi"),
            Triple("", "", "hawi_v1"),
            Triple("", "", "art"),
            Triple("", "", "qti_art"),
            Triple("", "", "art_v1"),
        )
        for ((soc, roSoc, board) in cases) {
            val profile = DspSkelExtractor.resolveSocProfile(soc, roSoc, board)
            assertEquals("Expected BETA_SM8975 for ($soc, $roSoc, $board)", DspSkelExtractor.SupportTier.BETA_SM8975, profile.tier)
            assertEquals("v81", profile.targetArch)
            assertTrue("Expected SM8975 v81+ badge for ($soc, $roSoc, $board)", profile.badgeLabel.contains("SM8975") && profile.badgeLabel.contains("v81+"))
            assertTrue(profile.betaNote.contains("SM8975"))
        }
    }

    @Test
    fun sm8950AllSkusAndCodenamesRouteToBetaSm8950V81AndNeverFallBackToV79() {
        val cases = listOf(
            Triple("SM8950", "SM8950", ""),
            Triple("SM8950-AB", "", ""),
            Triple("QTI SM8950", "", ""),
            Triple("Snapdragon 8 Elite Gen 6", "", ""),
            Triple("", "Snapdragon 8 Elite Gen 6", ""),
            Triple("", "", "pebble"),
            Triple("", "", "qti_pebble"),
            Triple("", "", "maili"),
            Triple("", "", "qti_maili"),
        )
        for ((soc, roSoc, board) in cases) {
            val profile = DspSkelExtractor.resolveSocProfile(soc, roSoc, board)
            assertEquals("Expected BETA_SM8950 for ($soc, $roSoc, $board)", DspSkelExtractor.SupportTier.BETA_SM8950, profile.tier)
            assertEquals("v81", profile.targetArch)
            assertNotEquals("v79", profile.targetArch)
            assertTrue(profile.badgeLabel.contains("SM8950") && profile.badgeLabel.contains("v81+"))
            assertTrue(profile.betaNote.contains("SM8950"))
        }
    }

    @Test
    fun sm8835Snapdragon8sGen5RoutesToBetaSm8835V81() {
        for (sku in listOf("SM8835", "SM8835-AB", "QTI SM8835", "Snapdragon 8s Gen 5", "8s Gen 5")) {
            val profile = DspSkelExtractor.resolveSocProfile(sku, sku, "")
            assertEquals("Expected BETA_SM8835 for '$sku'", DspSkelExtractor.SupportTier.BETA_SM8835, profile.tier)
            assertEquals("v81", profile.targetArch)
            assertTrue(profile.badgeLabel.contains("SM8835") && profile.badgeLabel.contains("v81"))
            assertTrue(profile.betaNote.contains("SM8835"))
        }
    }

    @Test
    fun futureFlagshipsRouteForwardCompatiblyToBetaFutureFlagshipV81() {
        val futureCases = listOf(
            Triple("SM8925", "", ""),
            Triple("SM8999", "", ""),
            Triple("SM9050", "", ""),
            Triple("SM9050-AC", "", ""),
            Triple("", "qti_sm9050", ""),
            Triple("SM9150-AB", "", ""),
            Triple("", "", "v83"),
            Triple("", "", "v85"),
            Triple("", "", "qti_v85"),
            Triple("Snapdragon 8 Elite Gen 7", "", ""),
            Triple("Snapdragon 8 Elite Extreme Gen 8", "", ""),
            Triple("Snapdragon 8 Elite Gen 9", "", ""),
            Triple("Snapdragon 8 Gen 6", "", ""),
        )
        for ((soc, roSoc, board) in futureCases) {
            val profile = DspSkelExtractor.resolveSocProfile(soc, roSoc, board)
            assertEquals("Expected BETA_FUTURE_FLAGSHIP for ($soc, $roSoc, $board)", DspSkelExtractor.SupportTier.BETA_FUTURE_FLAGSHIP, profile.tier)
            assertEquals("v81", profile.targetArch)
            assertNotEquals("v79", profile.targetArch)
            assertTrue(profile.badgeLabel.contains("v81+") && profile.badgeLabel.contains("Zero-Day Beta"))
        }
    }

    @Test
    fun artAndCodenameWordBoundariesNeverFalseMatchUnrelatedSubstrings() {
        val falsePositiveTraps = listOf(
            "smart",
            "start",
            "smartphone",
            "smartwatch",
            "artemis",
            "cart",
            "hearth",
            "part",
            "martin",
            "quarter",
            "hawaii",
            "pebbledash",
            "mailin",
            "XSM9050",
            "SM90501",
        )
        for (trap in falsePositiveTraps) {
            val profile = DspSkelExtractor.resolveSocProfile(trap, trap, trap)
            assertEquals("Trap string '$trap' must NOT match any flagship tier", DspSkelExtractor.SupportTier.UNSUPPORTED, profile.tier)
            assertNull("Trap string '$trap' must have null targetArch", profile.targetArch)
        }
    }

    @Test
    fun olderV75V73AndNonQualcommSocsRemainStrictlyUnsupported() {
        val unsupported = listOf(
            "SM8735",
            "Snapdragon 8s Gen 4",
            "SM8650",
            "Snapdragon 8 Gen 3",
            "SM8550",
            "Snapdragon 8 Gen 2",
            "SM8635",
            "Snapdragon 8s Gen 3",
            "SM8475",
            "SM7675",
            "Exynos 2500",
            "Exynos 2600",
            "MT6991",
            "Dimensity 9400",
            "Tensor G5",
        )
        for (soc in unsupported) {
            val profile = DspSkelExtractor.resolveSocProfile(soc, soc, "")
            assertEquals("Older/non-Qualcomm SoC '$soc' must remain UNSUPPORTED", DspSkelExtractor.SupportTier.UNSUPPORTED, profile.tier)
            assertNull("Older/non-Qualcomm SoC '$soc' must never select a Hexagon skeleton", profile.targetArch)
        }
    }

    @Test
    fun existingSm8850Sm8845AndSm8750TiersRemainExactAndIsolated() {
        val sm8850 = DspSkelExtractor.resolveSocProfile("Snapdragon 8 Elite Gen 5")
        assertEquals(DspSkelExtractor.SupportTier.VERIFIED_SM8850, sm8850.tier)
        assertEquals("v81", sm8850.targetArch)

        val sm8845 = DspSkelExtractor.resolveSocProfile("Snapdragon 8 Gen 5")
        assertEquals(DspSkelExtractor.SupportTier.BETA_SM8845, sm8845.tier)
        assertEquals("v81", sm8845.targetArch)

        for (v79Alias in listOf("SM8750", "SM8750-AB", "Snapdragon 8 Elite", "Snapdragon 8 Elite for Galaxy", "Pakala")) {
            val profile = DspSkelExtractor.resolveSocProfile(v79Alias)
            assertEquals("Expected BETA_SM8750 for '$v79Alias'", DspSkelExtractor.SupportTier.BETA_SM8750, profile.tier)
            assertEquals("v79", profile.targetArch)
        }

        // Gen 5/6/7/Extreme must NEVER misclassify into v79 SM8750
        for (newerElite in listOf(
            "Snapdragon 8 Elite Gen 5",
            "Snapdragon 8 Elite Gen 6",
            "Snapdragon 8 Elite Extreme Gen 6",
            "Snapdragon 8 Elite Gen 7",
            "Snapdragon 8 Elite Extreme",
        )) {
            val profile = DspSkelExtractor.resolveSocProfile(newerElite)
            assertNotEquals("Newer Elite '$newerElite' must NEVER misclassify as BETA_SM8750", DspSkelExtractor.SupportTier.BETA_SM8750, profile.tier)
            assertNotEquals("Newer Elite '$newerElite' must NEVER select v79", "v79", profile.targetArch)
        }
    }

    @Test
    fun sm8975PriorityOverridesGen6BaseWhenBoardPlatformIsArtOrHawi() {
        val artProfile = DspSkelExtractor.resolveSocProfile("Snapdragon 8 Elite Gen 6", "", "art")
        assertEquals(DspSkelExtractor.SupportTier.BETA_SM8975, artProfile.tier)
        assertEquals("v81", artProfile.targetArch)

        val hawiProfile = DspSkelExtractor.resolveSocProfile("Snapdragon 8 Elite Gen 6", "", "hawi")
        assertEquals(DspSkelExtractor.SupportTier.BETA_SM8975, hawiProfile.tier)
        assertEquals("v81", hawiProfile.targetArch)
    }

    @Test
    fun newFlagshipsWith12GbOrMoreClassifyAsTier1Ready() {
        val socs = listOf("SM8975", "SM8950", "SM8835", "SM9050")
        val ramSamples = listOf(gib(10.8) to "~12 GB", gib(15.2) to "~16 GB", gib(22.5) to "~24 GB")
        for (soc in socs) {
            val profile = DspSkelExtractor.resolveSocProfile(soc)
            for ((ramBytes, expectedLabel) in ramSamples) {
                val report = HardwareCompatibility.classify(ramBytes, profile)
                assertEquals("Expected TIER1_READY for $soc @ $expectedLabel", HardwareCompatibilityTier.TIER1_READY, report.tier)
                assertEquals(expectedLabel, report.detectedRamGbLabel)
                assertTrue(report.allowsDirectDownload)
                assertFalse(report.blocksOfficial35bDownload)
                assertFalse(report.requiresSlowCpuConfirmation)
            }
        }
    }

    @Test
    fun newFlagshipsWith8GbRamUseAutomaticElasticCoreAndGateImageGenWhile6GbBlocks() {
        val socs = listOf("SM8975", "SM8950", "SM8835", "SM9050")
        for (soc in socs) {
            val profile = DspSkelExtractor.resolveSocProfile(soc)
            val report8Gb = HardwareCompatibility.classify(gib(7.5), profile)
            assertEquals("8 GB trim on $soc must allow automatic elastic Core AI", HardwareCompatibilityTier.TIER1_READY, report8Gb.tier)
            assertEquals("~8 GB", report8Gb.detectedRamGbLabel)
            assertTrue(report8Gb.allowsDirectDownload)
            assertTrue(report8Gb.usesAutomatic8GbElasticProfile)
            assertFalse(report8Gb.blocksOfficial35bDownload)
            assertTrue("8 GB trim on $soc must unlock local Image Gen via Path-A-strict", report8Gb.supportsImageGeneration)
            assertTrue("8 GB trim on $soc must enforce Path-A-strict automatically", report8Gb.usesImagePathAStrict)

            val report6Gb = HardwareCompatibility.classify(gib(5.5), profile)
            assertEquals("6 GB trim on $soc must block as INSUFFICIENT_RAM", HardwareCompatibilityTier.INSUFFICIENT_RAM, report6Gb.tier)
            assertTrue(report6Gb.blocksOfficial35bDownload)
            assertFalse("6 GB trim on $soc must remain guarded for Image Gen", report6Gb.supportsImageGeneration)
        }
    }

    @Test
    fun exactRamFloorsApplyToAllNewFlagships() {
        val socs = listOf("SM8975", "SM8950", "SM8835", "SM9050")
        for (soc in socs) {
            val profile = DspSkelExtractor.resolveSocProfile(soc)
            val below = HardwareCompatibility.classify(HardwareCompatibility.MIN_REQUIRED_RAM_BYTES - 1L, profile)
            assertEquals(HardwareCompatibilityTier.INSUFFICIENT_RAM, below.tier)
            assertTrue(below.blocksOfficial35bDownload)
            assertFalse(below.supportsImageGeneration)

            val atCoreFloor = HardwareCompatibility.classify(HardwareCompatibility.MIN_REQUIRED_RAM_BYTES, profile)
            assertEquals(HardwareCompatibilityTier.TIER1_READY, atCoreFloor.tier)
            assertTrue(atCoreFloor.allowsDirectDownload)
            assertTrue(atCoreFloor.supportsImageGeneration)
            assertTrue(atCoreFloor.usesImagePathAStrict)

            val atImgFloor = HardwareCompatibility.classify(HardwareCompatibility.IMAGE_GEN_MIN_RAM_BYTES, profile)
            assertEquals(HardwareCompatibilityTier.TIER1_READY, atImgFloor.tier)
            assertTrue(atImgFloor.supportsImageGeneration)
        }
    }

    @Test
    fun hardwareCompatibilityIsTier1NpuMatchesEverySupportTierExplicitly() {
        for (tier in DspSkelExtractor.SupportTier.entries) {
            val expected = tier != DspSkelExtractor.SupportTier.UNSUPPORTED
            assertEquals("Unexpected isTier1Npu result for $tier", expected, HardwareCompatibility.isTier1Npu(tier))
        }
    }

    @Test
    fun engineCapabilitiesAndThemeSocTierColorCoverAllNewFlagshipTiers() {
        val betaColor = Color(0xFF0284C7)
        val expectedSubstrings = mapOf(
            DspSkelExtractor.SupportTier.BETA_SM8975 to "SM8975 Hexagon v81+",
            DspSkelExtractor.SupportTier.BETA_SM8950 to "SM8950 Hexagon v81+",
            DspSkelExtractor.SupportTier.BETA_SM8835 to "SM8835 Hexagon v81",
            DspSkelExtractor.SupportTier.BETA_FUTURE_FLAGSHIP to "Snapdragon Flagship Hexagon v81+",
        )
        for ((tier, expectedMarker) in expectedSubstrings) {
            val caps = EngineCapabilities.resolve(
                socTier = tier,
                telemetry = EngineTelemetry(running = false, dspAvailable = false),
                installedTrunkFilename = ModelCatalog.V5A_TRUNK_FILENAME,
                installedDrafterFilename = "",
                overlayInstalledReady = false,
                swiftOverlayEnabled = false,
                prefixCacheRamSlots = HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
                prefixCacheDiskFiles = 0,
                memTotalMb = 15_872L,
            )
            assertTrue("Expected '$expectedMarker' in '${caps.fitqKernelStatus}'", caps.fitqKernelStatus.contains(expectedMarker))
            assertFalse("Must not fall back to CPU label for $tier", caps.fitqKernelStatus.contains("CPU Fallback"))
            assertEquals("Expected Zero-Day Beta color for $tier", betaColor, socTierColor(tier))
        }
    }

    @Test
    fun zeroRamFallbackOnNewFlagshipsNeverFalseLocksOut() {
        for (soc in listOf("SM8975", "SM8950", "SM8835", "SM9050")) {
            val report = HardwareCompatibility.classify(0L, DspSkelExtractor.resolveSocProfile(soc))
            assertEquals(HardwareCompatibilityTier.TIER1_READY, report.tier)
            assertTrue(report.ramUnknownFallback)
            assertFalse(report.blocksOfficial35bDownload)
        }
        for (older in listOf("SM8735", "SM8650", "SM8550")) {
            val report = HardwareCompatibility.classify(0L, DspSkelExtractor.resolveSocProfile(older))
            assertEquals(HardwareCompatibilityTier.CPU_ONLY_SLOW, report.tier)
            assertTrue(report.ramUnknownFallback)
            assertTrue(report.requiresSlowCpuConfirmation)
        }
    }

    @Test
    fun bilingualHardwareCopyMentionsGen6AndExtremeAndStaysConsumerPlain() {
        assertTrue(EnglishStrings.hwCpuSlowNoticeBody.contains("Gen 6"))
        assertTrue(EnglishStrings.hwCpuSlowNoticeBody.contains("Extreme"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hwCpuSlowNoticeBody))
        assertTrue(ArabicStrings.hwCpuSlowNoticeBody.contains("Gen 6"))
        assertTrue(ArabicStrings.hwCpuSlowNoticeBody.contains("Extreme"))

        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        assertTrue(enXml.contains("Gen 6") && enXml.contains("Extreme"))
        assertTrue(arXml.contains("Gen 6") && arXml.contains("Extreme"))
    }

    @Test
    fun v85SkelConstantsAndArchEligibilityMatchNativeFastRpcSelector() {
        assertEquals("hexagon/v85/libq4_dsp_skel_v85.so", DspSkelExtractor.ASSET_PATH_V85)
        assertEquals("libq4_dsp_skel_v85.so", DspSkelExtractor.SKEL_V85_FILE_NAME)

        // Exact mirror of q4_arch_is_v85(uint32_t arch_ver) in src/fastrpc_bridge.c
        assertTrue(DspSkelExtractor.isV85HexagonArch(0x85))
        assertTrue(DspSkelExtractor.isV85HexagonArch(0x8085))
        assertTrue(DspSkelExtractor.isV85HexagonArch(0x8089))
        assertTrue(DspSkelExtractor.isV85HexagonArch(85))
        assertTrue(DspSkelExtractor.isV85HexagonArch(90))
        assertFalse(DspSkelExtractor.isV85HexagonArch(0))
        assertFalse(DspSkelExtractor.isV85HexagonArch(79))
        assertFalse(DspSkelExtractor.isV85HexagonArch(81))
        assertFalse(DspSkelExtractor.isV85HexagonArch(0x79))
        assertFalse(DspSkelExtractor.isV85HexagonArch(0x81))
        assertFalse(DspSkelExtractor.isV85HexagonArch(0x8081))

        // SM8975 / SM8950 / SM89xx / SM9xxx / v85+ qualify for dual v85+v81 extraction
        for (soc in listOf("SM8975", "SM8950", "SM8999", "SM9050", "qti_v85")) {
            val profile = DspSkelExtractor.resolveSocProfile(soc, soc, soc)
            assertTrue("Expected v85 dual extraction for $soc", DspSkelExtractor.shouldExtractV85Skel(profile))
        }
        // SM8850 (v81), SM8845 (v81), SM8835 (v81), SM8750 (v79), and UNSUPPORTED stay single-skel unless arch >= 0x85
        for (soc in listOf("SM8850", "SM8845", "SM8835", "SM8750", "SM8650")) {
            val profile = DspSkelExtractor.resolveSocProfile(soc, soc, "")
            assertFalse("Expected NO v85 extraction on $soc", DspSkelExtractor.shouldExtractV85Skel(profile))
            assertTrue(
                "Probed arch=0x85 must enable v85 extraction even if SoC string is generic",
                DspSkelExtractor.shouldExtractV85Skel(profile, probedHexagonArch = 0x85),
            )
        }
    }

    @Test
    fun v85DualSkelExtractionWritesBothSkelsWithIndependentStampsAndPreservesV81V79Paths() {
        val v85Bytes = "HEXAGON_V85_12MB_VTCM_SKEL_ELF".toByteArray()
        val v81Bytes = "HEXAGON_V81_8MB_VTCM_SKEL_ELF".toByteArray()
        val v79Bytes = "HEXAGON_V79_SKEL_ELF".toByteArray()
        val assetMap = mapOf(
            DspSkelExtractor.ASSET_PATH_V85 to v85Bytes,
            DspSkelExtractor.ASSET_PATH_V81 to v81Bytes,
            DspSkelExtractor.ASSET_PATH_V79 to v79Bytes,
        )

        val tempDir = Files.createTempDirectory("harmony_v85_skel_test").toFile()
        try {
            // 1. SM8975 extracts BOTH libq4_dsp_skel_v85.so AND libq4_dsp_skel.so with independent SHA-256 stamps
            val sm8975 = DspSkelExtractor.resolveSocProfile("SM8975")
            val first = DspSkelExtractor.extractDspSkelsToDir(tempDir, sm8975, openAsset = { assetMap[it] })
            assertTrue(first.skelPresent)
            assertTrue(first.v85SkelPresent)
            assertTrue(first.extractedFresh)
            assertEquals("v85", first.selectedArch)
            assertEquals(DspSkelExtractor.sha256Hex(v81Bytes), first.sha256)
            assertEquals(DspSkelExtractor.sha256Hex(v85Bytes), first.v85Sha256)
            assertTrue(File(tempDir, DspSkelExtractor.SKEL_FILE_NAME).readBytes().contentEquals(v81Bytes))
            assertTrue(File(tempDir, DspSkelExtractor.SKEL_V85_FILE_NAME).readBytes().contentEquals(v85Bytes))
            assertEquals("v81:${first.sha256}", File(tempDir, "skel.sha256").readText().trim())
            assertEquals("v85:${first.v85Sha256}", File(tempDir, "skel_v85.sha256").readText().trim())

            // 2. Second invocation is a clean stamp cache hit (extractedFresh = false)
            val cached = DspSkelExtractor.extractDspSkelsToDir(tempDir, sm8975, openAsset = { assetMap[it] })
            assertTrue(cached.skelPresent)
            assertTrue(cached.v85SkelPresent)
            assertFalse("Cached SHA-256 stamps must skip rewrite", cached.extractedFresh)
            assertEquals("v85", cached.selectedArch)

            // 3. When v85 asset is absent on an SM8950 build, falls back gracefully to v81 and clears stale v85 file
            val sm8950 = DspSkelExtractor.resolveSocProfile("SM8950")
            val noV85Map = mapOf(DspSkelExtractor.ASSET_PATH_V81 to v81Bytes)
            val fallback = DspSkelExtractor.extractDspSkelsToDir(tempDir, sm8950, openAsset = { noV85Map[it] })
            assertTrue(fallback.skelPresent)
            assertFalse(fallback.v85SkelPresent)
            assertEquals("v81", fallback.selectedArch)
            assertFalse("Stale v85 skel must be removed when v85 asset is missing", File(tempDir, DspSkelExtractor.SKEL_V85_FILE_NAME).exists())
            assertTrue(File(tempDir, DspSkelExtractor.SKEL_FILE_NAME).isFile)

            // 4. Re-extract on SM8975 then switch to SM8850 (v81) -> clears v85 cleanly, keeps v81 intact
            DspSkelExtractor.extractDspSkelsToDir(tempDir, sm8975, openAsset = { assetMap[it] })
            assertTrue(File(tempDir, DspSkelExtractor.SKEL_V85_FILE_NAME).isFile)
            val sm8850 = DspSkelExtractor.resolveSocProfile("SM8850")
            val v81Res = DspSkelExtractor.extractDspSkelsToDir(tempDir, sm8850, openAsset = { assetMap[it] })
            assertTrue(v81Res.skelPresent)
            assertFalse(v81Res.v85SkelPresent)
            assertEquals("v81", v81Res.selectedArch)
            assertFalse(File(tempDir, DspSkelExtractor.SKEL_V85_FILE_NAME).exists())

            // 5. SM8750 (v79) extracts ONLY v79 skel and never leaves v85 or v81 behind
            val sm8750 = DspSkelExtractor.resolveSocProfile("SM8750")
            val v79Res = DspSkelExtractor.extractDspSkelsToDir(tempDir, sm8750, openAsset = { assetMap[it] })
            assertTrue(v79Res.skelPresent)
            assertFalse(v79Res.v85SkelPresent)
            assertEquals("v79", v79Res.selectedArch)
            assertTrue(File(tempDir, DspSkelExtractor.SKEL_FILE_NAME).readBytes().contentEquals(v79Bytes))
            assertFalse(File(tempDir, DspSkelExtractor.SKEL_V85_FILE_NAME).exists())

            // 6. UNSUPPORTED SoC clears all skeletons and fails closed
            val unsupported = DspSkelExtractor.resolveSocProfile("SM8650")
            val failClosed = DspSkelExtractor.extractDspSkelsToDir(tempDir, unsupported, openAsset = { assetMap[it] })
            assertFalse(failClosed.skelPresent)
            assertFalse(failClosed.v85SkelPresent)
            assertNull(failClosed.selectedArch)
            assertFalse(File(tempDir, DspSkelExtractor.SKEL_FILE_NAME).exists())
            assertFalse(File(tempDir, DspSkelExtractor.SKEL_V85_FILE_NAME).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
