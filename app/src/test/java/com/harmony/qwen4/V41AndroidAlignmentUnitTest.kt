// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.DiagnosticReportBuilder
import com.harmony.qwen4.data.DiagnosticsReportBuilder
import com.harmony.qwen4.data.DiagnosticsSnapshot
import com.harmony.qwen4.engine.AdaptiveSpecCounters
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.EngineLkgConfigSnapshot
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Harmony v4.1 alignment regression suite:
 * 1. 16 GB RAM smooth headroom alignment (`1280 MiB` floor matching Engine PR `#269`) across
 *    6 GB / 8 GB / 12 GB / 16 GB tiers.
 * 2. 6 GB reject EN & AR copy consistency (`8 GB`, zero stale `12 GB RAM Required`).
 * 3. v4.1 Core `.q4rm` + `.q4ep` + `.q4p` sidecar discovery, fail-closed validation, env wiring,
 *    and 3-Option catalog/manifest readiness (`9.02 GiB` Core, locked `Cohere uniform_q4_decq8`,
 *    `14.394 MiB` AV Video Pack, `4.3375 GiB` `FLUX.2`).
 * 4. PR `#274`/`#280` `adaptive_spec` counters (`k0_steps`, `k0_sam`, `reprobes`, `conf_trims`)
 *    strictly in Developer Diagnostics parser/output with zero Consumer UX drift.
 */
class V41AndroidAlignmentUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("app/$relativePath"))
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("..", relativePath))
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun writeMagicFile(dir: File, name: String, magic: Int, sizeBytes: Int): File {
        val bytes = ByteArray(sizeBytes)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(0, magic)
        return File(dir, name).apply { writeBytes(bytes) }
    }

    private fun hasBalancedBidiIsolates(text: String): Boolean {
        var depth = 0
        for (ch in text) {
            when (ch) {
                '\u2066', '\u2067', '\u2068' -> depth++
                '\u2069' -> {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return depth == 0
    }

    // =========================================================================
    // 1. MemoryGuard 6 GB / 8 GB / 12 GB / 16 GB Smooth Headroom Alignment
    // =========================================================================

    @Test
    fun memoryGuardAligns16GbSmoothlyTo1280MibWhilePreserving6Gb8Gb12GbSafety() {
        val v41TrunkBytes = 9_685_151_744L // ~9.02 GiB (2.02 bpw s_row-180)

        // 6 GB tier: hard-blocked even with +8 GB OEM RAM Plus swap
        val tier6Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 4_200L,
            modelBytes = v41TrunkBytes,
            memTotalMb = 5_632L,
            swapTotalMb = 8_192L,
            allow8GbElasticMode = true,
        )
        assertFalse("6 GB device must remain hard-blocked", tier6Gb.allowed)
        assertTrue(tier6Gb.reason.contains("Physical RAM too low"))

        // 8 GB tier: conservative 640 MiB headroom + strict <= 3,072 MiB elastic cap
        assertEquals(640L, MemoryGuard.computeOsHeadroomMb(memTotalMb = 7_680L, memAvailMb = 4_000L))
        val tier8Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 4_000L,
            modelBytes = v41TrunkBytes,
            memTotalMb = 7_680L,
            swapTotalMb = 4_096L,
            allow8GbElasticMode = true,
        )
        assertTrue(tier8Gb.allowed)
        assertEquals(3_072, tier8Gb.recommendedRamBudgetMb)

        // 12 GB tier: conservative 1,536 MiB headroom + strict <= 6,656 MiB cap (never lowered to 1280!)
        assertEquals(1536L, MemoryGuard.computeOsHeadroomMb(memTotalMb = 11_776L, memAvailMb = 9_200L))
        assertEquals(1536L, MemoryGuard.computeOsHeadroomMb(memTotalMb = 13_312L, memAvailMb = 10_000L))
        val tier12Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 9_200L,
            modelBytes = v41TrunkBytes,
            memTotalMb = 11_776L,
            swapTotalMb = 4_096L,
            allow8GbElasticMode = true,
        )
        assertTrue(tier12Gb.allowed)
        assertEquals(6_656, tier12Gb.recommendedRamBudgetMb)

        // 16 GB tier: smooth monotonic linear ramp across 8,000..8,500 MiB -> 1,280 MiB at >= 8,500 MiB
        assertEquals(1536L, MemoryGuard.computeOsHeadroomMb(memTotalMb = 15_872L, memAvailMb = 7_500L))
        assertEquals(1536L, MemoryGuard.computeOsHeadroomMb(memTotalMb = 15_872L, memAvailMb = 8_000L))
        assertEquals(1408L, MemoryGuard.computeOsHeadroomMb(memTotalMb = 15_872L, memAvailMb = 8_250L))
        assertEquals(1280L, MemoryGuard.computeOsHeadroomMb(memTotalMb = 15_872L, memAvailMb = 8_500L))
        assertEquals(1280L, MemoryGuard.computeOsHeadroomMb(memTotalMb = 15_872L, memAvailMb = 11_000L))

        // Verify strict monotonic non-decreasing safe budget across the 8,000..8,600 MiB ramp
        var prevSafeBudget = 0L
        for (avail in 8_000L..8_600L step 50L) {
            val h = MemoryGuard.computeOsHeadroomMb(memTotalMb = 15_872L, memAvailMb = avail)
            val safe = avail - h
            assertTrue("Expected monotonic budget across 16 GB ramp at avail=$avail", safe >= prevSafeBudget)
            prevSafeBudget = safe
        }

        // 16 GB phone with 9,000 MiB MemAvailable gets 9,000 - 1,280 = 7,720 MiB (+256 MiB vs old 7,464 MiB)
        val tier16Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 9_000L,
            modelBytes = v41TrunkBytes,
            memTotalMb = 15_872L,
            swapTotalMb = 4_096L,
            allow8GbElasticMode = true,
        )
        assertTrue(tier16Gb.allowed)
        assertEquals(7_720, tier16Gb.recommendedRamBudgetMb)

        // Pressured 16 GB phone (<= 8,000 MiB avail) retains conservative 1,536 MiB OS headroom
        val tier16GbPressured = MemoryGuard.evaluatePreflight(
            memAvailMb = 7_500L,
            modelBytes = v41TrunkBytes,
            memTotalMb = 15_872L,
            swapTotalMb = 4_096L,
            allow8GbElasticMode = true,
        )
        assertTrue(tier16GbPressured.allowed)
        assertEquals(7_500 - 1_536, tier16GbPressured.recommendedRamBudgetMb)
    }

    // =========================================================================
    // 2. 6 GB Reject String Copy Audit (EN + AR XML & Compose + Play Docs)
    // =========================================================================

    @Test
    fun sixGbRejectCopyUses8GbConsistentlyAcrossEnglishArabicAndPlayDocs() {
        assertEquals("8 GB RAM Required", EnglishStrings.hwRamRequiredTitle)
        assertTrue(EnglishStrings.hwRamRequiredBody("~6 GB").contains("8 GB"))
        assertFalse(EnglishStrings.hwRamRequiredBody("~6 GB").contains("12 GB"))

        assertEquals("يتطلب ذاكرة 8 GB RAM", ArabicStrings.hwRamRequiredTitle)
        assertTrue(ArabicStrings.hwRamRequiredBody("~6 GB").contains("8 GB"))
        assertFalse(ArabicStrings.hwRamRequiredBody("~6 GB").contains("12 GB"))
        assertTrue(hasBalancedBidiIsolates(ArabicStrings.hwRamRequiredBody("~6 GB")))

        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        val enTitle = Regex("""name="hw_gate_ram_required_title">([^<]+)<""").find(enXml)?.groupValues?.get(1)
        val enBody = Regex("""name="hw_gate_ram_required_body">([^<]+)<""").find(enXml)?.groupValues?.get(1)
        val arTitle = Regex("""name="hw_gate_ram_required_title">([^<]+)<""").find(arXml)?.groupValues?.get(1)
        val arBody = Regex("""name="hw_gate_ram_required_body">([^<]+)<""").find(arXml)?.groupValues?.get(1)

        assertEquals("8 GB RAM Required", enTitle)
        assertNotNull(enBody)
        assertTrue(enBody!!.contains("8 GB"))
        assertFalse(enBody.contains("12 GB"))

        assertNotNull(arTitle)
        assertTrue(arTitle!!.contains("8 GB"))
        assertFalse(arTitle.contains("12 GB"))
        assertTrue(hasBalancedBidiIsolates(arTitle))

        assertNotNull(arBody)
        assertTrue(arBody!!.contains("8 GB"))
        assertFalse(arBody.contains("12 GB"))
        assertTrue(hasBalancedBidiIsolates(arBody))

        val reviewerDoc = resolveRepoFile("play-store/PLAY_REVIEWER_INSTRUCTIONS.md").readText()
        assertTrue(reviewerDoc.contains("8 GB RAM Required"))
        assertFalse(reviewerDoc.contains("12 GB RAM Required"))

        val targetingDoc = resolveRepoFile("play-store/DEVICE_CATALOG_TARGETING.md").readText()
        assertTrue(targetingDoc.contains("8 GB RAM Required"))
        assertFalse(targetingDoc.contains("12 GB RAM Required"))
    }

    // =========================================================================
    // 3. v4.1 Core .q4rm + .q4ep + .q4p Sidecars & Catalog Readiness
    // =========================================================================

    @Test
    fun v41TrunkGenerationSidecarDiscoveryValidationAndEnvWiringWorkFailClosed() {
        val v41TrunkName = "Qwen4-35B-A3B-Harmony-V41-srow180.q4rm"
        assertTrue(ModelCatalog.isV41GenerationFilename(v41TrunkName))
        assertEquals(
            "V41 trunk must classify as modern V8 (never legacy V4!)",
            ModelGeneration.V8,
            ModelCatalog.detectGeneration(v41TrunkName),
        )
        assertEquals(ModelGeneration.V4, ModelCatalog.detectGeneration(ModelCatalog.V4_TRUNK_FILENAME))
        assertEquals(ModelRole.PROFILE, ModelRole.fromWire("expert_perm", "expert_perm_v7.q4ep"))
        assertEquals(ModelRole.PROFILE, ModelRole.fromWire("expert_profile", "expert_freq_v7_40x256.q4p"))
        assertEquals(ModelRole.PROFILE, ModelRole.fromWire("", "Qwen4-35B-A3B-Harmony-V41-srow180.q4ep"))

        // Binary magic validation: Q4EP & Q4PR accept valid headers and fail-closed on ELF / bad magic
        val dir = tempFolder.newFolder("v41_sidecars")
        val trunkFile = writeMagicFile(dir, v41TrunkName, HarmonyBinaryValidator.MAGIC_Q4RM, 1024)
        val stemPerm = writeMagicFile(dir, "Qwen4-35B-A3B-Harmony-V41-srow180.q4ep", HarmonyBinaryValidator.MAGIC_Q4EP, 128)
        val stemProf = writeMagicFile(dir, "Qwen4-35B-A3B-Harmony-V41-srow180.q4p", HarmonyBinaryValidator.MAGIC_Q4PR, 512)
        val fallbackPerm = writeMagicFile(dir, "expert_perm_v7.q4ep", HarmonyBinaryValidator.MAGIC_Q4EP, 128)
        val fallbackProf = writeMagicFile(dir, "expert_freq_v7_40x256.q4p", HarmonyBinaryValidator.MAGIC_Q4PR, 512)
        val badElfPerm = writeMagicFile(dir, "malicious.q4ep", HarmonyBinaryValidator.MAGIC_ELF, 128)
        val badMagicProf = writeMagicFile(dir, "corrupt.q4p", 0xDEADBEEF.toInt(), 512)

        assertTrue(HarmonyBinaryValidator.validateFile(stemPerm, ModelRole.PROFILE).valid)
        assertTrue(HarmonyBinaryValidator.validateFile(stemProf, ModelRole.PROFILE).valid)
        assertFalse(HarmonyBinaryValidator.validateFile(badElfPerm, ModelRole.PROFILE).valid)
        assertTrue(HarmonyBinaryValidator.validateFile(badElfPerm, ModelRole.PROFILE).isBlockedEngineBinary)
        assertFalse(HarmonyBinaryValidator.validateFile(badMagicProf, ModelRole.PROFILE).valid)

        // resolveDefaultLocalPaths prefers V41 trunk over older V7/legacy trunks
        writeMagicFile(dir, ModelCatalog.V7_TRUNK_FILENAME, HarmonyBinaryValidator.MAGIC_Q4RM, 1024)
        val resolvedDefaults = ModelCatalog.resolveDefaultLocalPaths(dir)
        assertEquals(trunkFile.absolutePath, resolvedDefaults.modelPath)

        // resolveTrunkSidecarPaths prefers exact <stem>.q4ep / <stem>.q4p before fallbacks
        val sidecars = ModelCatalog.resolveTrunkSidecarPaths(trunkFile)
        assertEquals(stemPerm.absolutePath, sidecars.expertPermPath)
        assertEquals(stemProf.absolutePath, sidecars.expertProfilePath)

        // Deleting stem sidecars falls back cleanly to expert_perm_v7.q4ep / expert_freq_v7_40x256.q4p
        assertTrue(stemPerm.delete())
        assertTrue(stemProf.delete())
        val fallbackSidecars = ModelCatalog.resolveTrunkSidecarPaths(trunkFile)
        assertEquals(fallbackPerm.absolutePath, fallbackSidecars.expertPermPath)
        assertEquals(fallbackProf.absolutePath, fallbackSidecars.expertProfilePath)

        // resolvePairedLocalArtifacts pairs V41 trunk with bilingual drafter + sidecars
        val dflashFile = writeMagicFile(dir, ModelCatalog.V8_DFLASH2_FILENAME, HarmonyBinaryValidator.MAGIC_Q4DF, 128)
        val paired = ModelRepository.resolvePairedLocalArtifacts(
            listOf(
                LocalModelFile(trunkFile, ModelRole.TRUNK, trunkFile.length()),
                LocalModelFile(dflashFile, ModelRole.DFLASH2, dflashFile.length()),
                LocalModelFile(fallbackPerm, ModelRole.PROFILE, fallbackPerm.length()),
                LocalModelFile(fallbackProf, ModelRole.PROFILE, fallbackProf.length()),
            ),
        )
        assertEquals(trunkFile.name, paired.trunk?.file?.name)
        assertEquals(ModelGeneration.V8, paired.trunkGeneration)
        assertEquals(dflashFile.name, paired.dflash2?.file?.name)
        assertEquals(fallbackPerm.name, paired.expertPerm?.file?.name)
        assertEquals(fallbackProf.name, paired.expertProfile?.file?.name)

        // HarmonyEngineService.buildV11EnvPlan exports Q4_EXPERT_PERM & Q4_EXPERT_PROFILE
        val cfg = HarmonyEngineService.StartConfig(
            modelPath = trunkFile.absolutePath,
            engramPath = "",
            tokenizerPath = File(dir, "tokenizer.q4t").absolutePath,
            dflash2Path = dflashFile.absolutePath,
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 32_768,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
            expertPermPath = fallbackPerm.absolutePath,
            expertProfilePath = fallbackProf.absolutePath,
        )
        val envPlan = HarmonyEngineService.buildV11EnvPlan(cfg, memTotalMb = 15_872L)
        assertEquals(fallbackPerm.absolutePath, envPlan[HarmonyEngineService.ENV_EXPERT_PERM])
        assertEquals(fallbackProf.absolutePath, envPlan[HarmonyEngineService.ENV_EXPERT_PROFILE])

        // LKG snapshot preserves sidecar paths through JSON round-trip
        val lkg = EngineLkgConfigSnapshot.fromStartConfig(cfg)
        val lkgRestored = EngineLkgConfigSnapshot.fromJson(lkg.toJson())
        assertNotNull(lkgRestored)
        assertEquals(fallbackPerm.absolutePath, lkgRestored!!.expertPermPath)
        assertEquals(fallbackProf.absolutePath, lkgRestored.expertProfilePath)
    }

    @Test
    fun v41CatalogManifestReadinessPreservesThreePacksAndPinnedOptionDefaults() {
        // Strict 3-Option Model Catalog invariant
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)
        assertEquals(
            listOf(HarmonyPackId.CORE_AI, HarmonyPackId.VOICE, HarmonyPackId.IMAGE_GENERATION),
            HarmonyPackCatalog.USER_VISIBLE_PACKS.map { it.id },
        )

        // Option 2 locked v5.0 defaults: Cohere 2.0 Nano + exact 14.42 MiB AV Video Pack (FaceDetector-small) + Tilawa v3.2.0
        assertEquals("cohere_transcribe_2_nano_q4q8.q4aud", AudioModelCatalog.V5_COHERE_NANO_FILENAME)
        assertEquals(15_116_608L, AudioModelCatalog.AV_VIDEO_PACK_TOTAL_BYTES)
        val voiceArts = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.VOICE)
        assertTrue(voiceArts.any { it.filename == AudioModelCatalog.V5_COHERE_NANO_FILENAME })
        assertTrue(voiceArts.any { it.filename == AudioModelCatalog.V41_AV_CED_TINY_FILENAME })
        assertTrue(voiceArts.any { it.filename == AudioModelCatalog.V41_AV_CAMPP_FILENAME })
        assertTrue(voiceArts.any { it.filename == AudioModelCatalog.V5_AV_FACEDET_FILENAME })
        assertTrue(voiceArts.any { it.filename == AudioModelCatalog.V41_AV_LRASD_FILENAME })

        // v4.1 Core pack manifest (~9.02 GiB 2.02 bpw s_row-180 .q4rm + .q4ep + .q4p) parses as live downloadable
        val fakeSha = "a".repeat(64)
        val v41CoreManifestJson = """
            {
              "schema": "harmony_core_pack_manifest_v1",
              "pack_id": "core_ai_v41_harmony",
              "pack_tier": "mandatory_core",
              "display_name": "Harmony v4.1 Core",
              "version": "v4.1.0",
              "fitq_version": "2.02-srow180",
              "hf_repo": "MidhatN/Harmony-v4",
              "hf_revision": "main",
              "max_trunk_q4rm_bytes": 9685151744,
              "ready_for_1click_download": true,
              "missing_required_roles": [],
              "artifacts": [
                {"id": "trunk_v41", "role": "llm_trunk", "filename": "Qwen4-35B-A3B-Harmony-V41-srow180.q4rm", "relative_path": "core/Qwen4-35B-A3B-Harmony-V41-srow180.q4rm", "bytes": 9685151744, "sha256": "$fakeSha"},
                {"id": "perm_v41", "role": "expert_perm", "filename": "Qwen4-35B-A3B-Harmony-V41-srow180.q4ep", "relative_path": "core/Qwen4-35B-A3B-Harmony-V41-srow180.q4ep", "bytes": 81984, "sha256": "$fakeSha"},
                {"id": "prof_v41", "role": "expert_profile", "filename": "Qwen4-35B-A3B-Harmony-V41-srow180.q4p", "relative_path": "core/Qwen4-35B-A3B-Harmony-V41-srow180.q4p", "bytes": 41216, "sha256": "$fakeSha"},
                {"id": "engram", "role": "engram_table", "filename": "engram_page4k_q4.q4e2", "relative_path": "core/engram_page4k_q4.q4e2", "bytes": 10570530816, "sha256": "$fakeSha"},
                {"id": "vision", "role": "vision_vit", "filename": "qwen4_vision_q8.q4v", "relative_path": "core/qwen4_vision_q8.q4v", "bytes": 480382976, "sha256": "$fakeSha"},
                {"id": "ocr", "role": "arabic_ocr", "filename": "nuqta_08b_harmony_v8_uthmani_v6_q8.q4vo", "relative_path": "core/nuqta_08b_harmony_v8_uthmani_v6_q8.q4vo", "bytes": 952755712, "sha256": "$fakeSha"},
                {"id": "drafter", "role": "speculative_drafter", "filename": "dflash2_harmony_v7_bilingual.q4d", "relative_path": "core/dflash2_harmony_v7_bilingual.q4d", "bytes": 275714048, "sha256": "$fakeSha"},
                {"id": "tok", "role": "tokenizer", "filename": "tokenizer.q4t", "relative_path": "core/tokenizer.q4t", "bytes": 6074368, "sha256": "$fakeSha"}
              ]
            }
        """.trimIndent()
        val parsedCore = HarmonyPackCatalog.parseCorePackManifestJson(v41CoreManifestJson)
        assertNotNull(parsedCore)
        assertTrue(parsedCore!!.isLiveDownloadable)
        val coreArtifacts = HarmonyPackCatalog.resolvePackArtifacts(
            packId = HarmonyPackId.CORE_AI,
            v7CorePackOverride = parsedCore,
        )
        assertTrue(coreArtifacts.any { it.filename == "Qwen4-35B-A3B-Harmony-V41-srow180.q4rm" && it.role == ModelRole.TRUNK })
        assertTrue(coreArtifacts.any { it.filename == "Qwen4-35B-A3B-Harmony-V41-srow180.q4ep" && it.role == ModelRole.PROFILE })
        assertTrue(coreArtifacts.any { it.filename == "Qwen4-35B-A3B-Harmony-V41-srow180.q4p" && it.role == ModelRole.PROFILE })

        // Option 3 FLUX.2 manifest update (e.g. 4.3375 GiB compact FLUX.2 bundle) resolves cleanly via manifest.json
        val flux433Manifest = """
            {
              "schema": "harmony_v4_sha256sums_v1",
              "files": {
                "image/${ImageModelCatalog.FLUX2_DIT_FILENAME}": {"bytes": 2147483648, "sha256": "$fakeSha"},
                "image/${ImageModelCatalog.FLUX2_TE_FILENAME}": {"bytes": 2329714176, "sha256": "$fakeSha"},
                "image/${ImageModelCatalog.FLUX2_VAE_FILENAME}": {"bytes": 168734720, "sha256": "$fakeSha"},
                "image/${ImageModelCatalog.FLUX2_TOK_FILENAME}": {"bytes": 11422654, "sha256": "$fakeSha"}
              }
            }
        """.trimIndent()
        val remoteCatalog = ModelCatalog.parseManifestJson(flux433Manifest)
        val resolvedImg = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.IMAGE_GENERATION, remoteCatalog)
        // 3 unchanged v4 artifacts (DiT, TE, Tok) pick up remote overrides while v5.0 Harmony-v5 artifacts
        // (small-decoder VAE, TAEF2 live preview, QuickSRNetLarge 4x) stay pinned to MidhatN/Harmony-v5!
        assertEquals(6, resolvedImg.size)
        val expectedBytes =
            2_147_483_648L +
                2_329_714_176L +
                ImageModelCatalog.FLUX2_VAE_SIZE_BYTES +
                11_422_654L +
                ImageModelCatalog.V5_TAEF2_PREVIEW_SIZE_BYTES +
                ImageModelCatalog.V5_UPSCALER_QUICKSRNET_SIZE_BYTES
        assertEquals(expectedBytes, resolvedImg.sumOf { it.sizeBytes })
    }

    // =========================================================================
    // 4. PR #274/#280 adaptive_spec Counters in Developer Diagnostics ONLY
    // =========================================================================

    @Test
    fun adaptiveSpecCountersParseFromLogAndJsonAndRenderStrictlyInDeveloperDiagnostics() {
        // Native C q4_adaptive_spec_format_summary() stderr line
        val logLine = "[q4-npu] adaptive_spec: downshifts=3 upshifts=1 tree_off_steps=14 final_k=4 " +
            "k0_steps=12 k0_sam=5 reprobes=2 conf_trims=4"
        val fromLog = AdaptiveSpecCounters.parseLogLine(logLine)
        assertNotNull(fromLog)
        assertEquals(3L, fromLog!!.downshifts)
        assertEquals(1L, fromLog.upshifts)
        assertEquals(14L, fromLog.treeOffSteps)
        assertEquals(4, fromLog.finalK)
        assertEquals(12L, fromLog.k0Steps)
        assertEquals(5L, fromLog.k0Sam)
        assertEquals(2L, fromLog.reprobes)
        assertEquals(4L, fromLog.confTrims)
        assertNull(AdaptiveSpecCounters.parseLogLine("[q4-npu] unrelated log line"))

        // JSON parsing (flat & nested)
        val jsonPayload = """
            {
              "status": "ok",
              "running": true,
              "backend": "hexagon-v81",
              "adaptive_k4_cycles": 10,
              "adaptive_k6_cycles": 4,
              "adaptive_k8_cycles": 20,
              "ema_p_hat": 0.78,
              "adaptive_spec": {
                "downshifts": 2,
                "upshifts": 1,
                "tree_off_steps": 6,
                "final_k": 8,
                "k0_steps": 7,
                "k0_sam": 3,
                "reprobes": 1,
                "conf_trims": 5
              }
            }
        """.trimIndent()
        val tel = EngineTelemetry.fromJson(jsonPayload)
        assertTrue(tel.hasAdaptiveStats)
        assertEquals(7L, tel.adaptiveSpec.k0Steps)
        assertEquals(3L, tel.adaptiveSpec.k0Sam)
        assertEquals(1L, tel.adaptiveSpec.reprobes)
        assertEquals(5L, tel.adaptiveSpec.confTrims)

        // Developer Diagnostics strings contain all 4 new PR #274/#280 counters
        val devDiag = tel.formatAdaptiveDiagnostics()
        assertTrue(devDiag.contains("k0_steps=7"))
        assertTrue(devDiag.contains("k0_sam=3"))
        assertTrue(devDiag.contains("reprobes=1"))
        assertTrue(devDiag.contains("conf_trims=5"))

        // Compact chat telemetry stays uncluttered (no k0_steps/reprobes noise)
        val compact = tel.formatAdaptiveCompact()
        assertFalse(compact.contains("k0_steps"))
        assertFalse(compact.contains("conf_trims"))

        val redacted = DiagnosticReportBuilder.buildRedactedReport(
            appVersion = "4.1.0",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(hasCdsprpc = true, hasI8mm = true, memAvailMb = 10_000L, pageSize = 16_384L),
            telemetry = tel,
            memAvailMb = 10_000L,
            installedCount = 9,
            modelsUsedMb = 21_000L,
            storageFreeMb = 120_000L,
        )
        assertTrue(redacted.contains("k0_steps=7"))
        assertTrue(redacted.contains("k0_sam=3"))
        assertTrue(redacted.contains("reprobes=1"))
        assertTrue(redacted.contains("conf_trims=5"))

        val vmDiag = HarmonyViewModel.buildDiagnosticsText(
            appVersion = "4.1.0",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(hasCdsprpc = true, hasI8mm = true, memAvailMb = 10_000L, pageSize = 16_384L),
            telemetry = tel,
            memAvailMb = 10_000L,
            installedCount = 9,
            modelsUsedMb = 21_000L,
            storageFreeMb = 120_000L,
        )
        assertTrue(vmDiag.contains("k0_steps=7"))
        assertTrue(vmDiag.contains("conf_trims=5"))

        val mdReport = DiagnosticsReportBuilder.buildMarkdownReport(
            DiagnosticsSnapshot(
                appVersionName = "4.1.0",
                appVersionCode = 20L,
                flavorLabel = "play",
                androidApi = 36,
                androidRelease = "16",
                buildId = "BP2A.250605",
                socModel = "SM8850",
                hardware = "qcom",
                supportedAbis = listOf("arm64-v8a"),
                socTierLabel = "VERIFIED_SM8850 (v81)",
                totalRamMb = 15_872L,
                availRamMb = 10_000L,
                ramTier = DeviceRamTier.TIER_16GB_PLUS,
                thermalStatusCode = 0,
                engineBuildId = "v4.1.0",
                engineRunning = true,
                engineBackend = "hexagon-v81",
                adaptiveSpec = tel.adaptiveSpec,
            ),
        )
        assertTrue(mdReport.contains("k0_steps=7"))
        assertTrue(mdReport.contains("k0_sam=3"))
        assertTrue(mdReport.contains("reprobes=1"))
        assertTrue(mdReport.contains("conf_trims=5"))
    }

    // =========================================================================
    // 5. PR #194: Verified MidhatN/Harmony-v4 (7756796c) v4.1.0 Catalog,
    //    Backwards-Compat, Download Validators & PR #193 P2-1 / P2-2 Fixes
    // =========================================================================

    @Test
    fun pr194_lockedV41HfCatalogHashesBackwardsCompatValidatorsAndP2Polish() {
        // (a) Exact Option 1 Core AI v4.1.0 locked hashes (HEAD 7756796c) + TashkeelKitab + Waraqa Turath H=96
        assertEquals("Qwen4-35B-A3B-Harmony-V41-2.02bpw-srow180.q4rm", ModelCatalog.V8_TRUNK_FILENAME)
        assertEquals(9_683_927_040L, ModelCatalog.V8_TRUNK_SIZE_BYTES)
        assertEquals("b47cce1a99540b466700001396a8f04a9cad02eecd5c49ecd2a8454003d5c764", ModelCatalog.V8_TRUNK_SHA256)
        assertEquals("expert_perm_bpw20_srow180.q4ep", ModelCatalog.V8_EXPERT_PERM_FILENAME)
        assertEquals(81_984L, ModelCatalog.V8_EXPERT_PERM_SIZE_BYTES)
        assertEquals("2a350380f9e95e88ea07d206316853c023bafc4865a903d71b0a5db6452ee070", ModelCatalog.V8_EXPERT_PERM_SHA256)
        assertEquals("expert_freq_bpw20_srow180.q4p", ModelCatalog.V8_EXPERT_FREQ_FILENAME)
        assertEquals(123_136L, ModelCatalog.V8_EXPERT_FREQ_SIZE_BYTES)
        assertEquals("1e0b767e8731c27affa8c49a40ec62cc52c50b23831f16d7bb61d1e34daca306", ModelCatalog.V8_EXPERT_FREQ_SHA256)
        assertEquals("oceanz_dflash2_v41_gu64.q4d", ModelCatalog.V8_DFLASH2_FILENAME)
        assertEquals(275_714_048L, ModelCatalog.V8_DFLASH2_SIZE_BYTES)
        assertEquals("a783a778cdd03400963f01e26417c84f2876486be606f7f33406d4d1820e0a30", ModelCatalog.V8_DFLASH2_SHA256)
        assertEquals("lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc", ModelCatalog.V8_LM_HEAD_OVERLAY_FILENAME)
        assertEquals(127_636_480L, ModelCatalog.V8_LM_HEAD_OVERLAY_SIZE_BYTES)
        assertEquals("967cd3ec124868f0e72122d2e697959b95558d981146866b893b91edb5d520b8", ModelCatalog.V8_LM_HEAD_OVERLAY_SHA256)
        assertEquals("q4ac_v7_gsp.bin", ModelCatalog.V8_ACE_GSP_FILENAME)
        assertEquals(20_736L, ModelCatalog.V8_ACE_GSP_SIZE_BYTES)
        assertEquals("4de25983f9978b960b3ef49cf3f93680f4a65d8bc9eaa45ebed11eff2ef37672", ModelCatalog.V8_ACE_GSP_SHA256)
        assertEquals("core/TashkeelKitab-Harmony.ttf", com.harmony.qwen4.arabic.TashkeelFontFormat.TTF.remoteRelativePath)
        assertEquals("ee906ff98eb7c6a86cd3558fad1f78141844a688188850b6941bca8e41e0e4c5", com.harmony.qwen4.arabic.TashkeelFontFormat.TTF.expectedSha256)
        assertEquals("core/TashkeelKitab-Harmony.woff2", com.harmony.qwen4.arabic.TashkeelFontFormat.WOFF2.remoteRelativePath)
        assertEquals("505102fa0715edbb0c5ca4c96c32f600655f7b4434b7b0961fb3778c5c2fcb19", com.harmony.qwen4.arabic.TashkeelFontFormat.WOFF2.expectedSha256)
        assertEquals("core/waraqa_turath_h96_q8.q4ocr", ModelCatalog.OCR_WARAQA_TURATH_H96_RELPATH)
        assertEquals(35_021_728L, ModelCatalog.OCR_WARAQA_TURATH_H96_SIZE_BYTES)
        assertEquals("6b8d8d601236dd9d661088a679f8458e712b909cf7f998d035165f10cd14b6a8", ModelCatalog.OCR_WARAQA_TURATH_H96_SHA256)

        // (b) PR #193 P2-2: resolvePairedLocalArtifacts deterministically prefers v4.1 trunk over legacy V8/V7 regardless of list order
        val dir = tempFolder.newFolder("pr194_p2_pairing")
        val legacyV8Trunk = writeMagicFile(dir, "Qwen4-35B-A3B-Harmony-V8-legacy.q4rm", HarmonyBinaryValidator.MAGIC_Q4RM, 1024)
        val v7Trunk = writeMagicFile(dir, ModelCatalog.V7_TRUNK_FILENAME, HarmonyBinaryValidator.MAGIC_Q4RM, 1024)
        val v41Trunk = writeMagicFile(dir, ModelCatalog.V8_TRUNK_FILENAME, HarmonyBinaryValidator.MAGIC_Q4RM, 1024)
        val v41Perm = writeMagicFile(dir, ModelCatalog.V8_EXPERT_PERM_FILENAME, HarmonyBinaryValidator.MAGIC_Q4EP, 128)
        val v41Freq = writeMagicFile(dir, ModelCatalog.V8_EXPERT_FREQ_FILENAME, HarmonyBinaryValidator.MAGIC_Q4PR, 512)
        val v7Perm = writeMagicFile(dir, "expert_perm_v7.q4ep", HarmonyBinaryValidator.MAGIC_Q4EP, 128)
        val v41Df2 = writeMagicFile(dir, ModelCatalog.V8_DFLASH2_FILENAME, HarmonyBinaryValidator.MAGIC_Q4DF, 128)
        val v7Df2 = writeMagicFile(dir, ModelCatalog.V7_DFLASH2_FILENAME, HarmonyBinaryValidator.MAGIC_Q4DF, 128)
        val v41LmHead = File(dir, ModelCatalog.V8_LM_HEAD_OVERLAY_FILENAME).apply { writeBytes(ByteArray(128)) }

        val forwardPaired = ModelRepository.resolvePairedLocalArtifacts(
            listOf(
                LocalModelFile(legacyV8Trunk, ModelRole.TRUNK, 1024L),
                LocalModelFile(v7Trunk, ModelRole.TRUNK, 1024L),
                LocalModelFile(v41Trunk, ModelRole.TRUNK, 1024L),
                LocalModelFile(v7Perm, ModelRole.PROFILE, 128L),
                LocalModelFile(v41Perm, ModelRole.PROFILE, 128L),
                LocalModelFile(v41Freq, ModelRole.PROFILE, 512L),
                LocalModelFile(v7Df2, ModelRole.DFLASH2, 128L),
                LocalModelFile(v41Df2, ModelRole.DFLASH2, 128L),
                LocalModelFile(v41LmHead, ModelRole.OVERLAY, 128L),
            ),
        )
        assertEquals(ModelCatalog.V8_TRUNK_FILENAME, forwardPaired.trunk?.file?.name)
        assertEquals(ModelCatalog.V8_EXPERT_PERM_FILENAME, forwardPaired.expertPerm?.file?.name)
        assertEquals(ModelCatalog.V8_EXPERT_FREQ_FILENAME, forwardPaired.expertProfile?.file?.name)
        assertEquals(ModelCatalog.V8_DFLASH2_FILENAME, forwardPaired.dflash2?.file?.name)
        assertEquals(ModelCatalog.V8_LM_HEAD_OVERLAY_FILENAME, forwardPaired.lmHeadW2Overlay?.file?.name)

        // Backwards-compat: existing v4.0.0 V7-FITQ2 user without v4.1 trunk still resolves V7-FITQ2 + V7 drafter seamlessly
        val v7OnlyDir = tempFolder.newFolder("pr194_v7_compat")
        val existingV7Trunk = writeMagicFile(v7OnlyDir, ModelCatalog.V7_TRUNK_FILENAME, HarmonyBinaryValidator.MAGIC_Q4RM, 1024)
        val existingV7Df2 = writeMagicFile(v7OnlyDir, ModelCatalog.V7_DFLASH2_FILENAME, HarmonyBinaryValidator.MAGIC_Q4DF, 128)
        val v7Defaults = ModelCatalog.resolveDefaultLocalPaths(v7OnlyDir)
        assertEquals(existingV7Trunk.absolutePath, v7Defaults.modelPath)
        assertEquals(existingV7Df2.absolutePath, v7Defaults.dflash2Path)

        // (c) Backwards-compat: existing v4.0.0 FLUX.2 Mixed SVD files remain discoverable under FLUX2_KLEIN_4B_PACK
        val legacyImgDir = tempFolder.newFolder("pr194_legacy_flux2")
        fun writeQ4Img(name: String, archId: Int, compKind: Int) {
            val buf = ByteArray(4096)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, HarmonyBinaryValidator.MAGIC_Q4IM)
            bb.putInt(4, HarmonyBinaryValidator.Q4IMG_FMT_VERSION)
            bb.putInt(8, HarmonyBinaryValidator.Q4IMG_HEADER_BYTES)
            bb.putInt(12, archId)
            bb.putInt(16, compKind)
            bb.putInt(20, HarmonyBinaryValidator.Q4IMG_FLAG_COMMERCIAL_OK)
            "Apache-2.0".toByteArray(Charsets.US_ASCII).copyInto(buf, 208)
            File(legacyImgDir, name).writeBytes(buf)
        }
        writeQ4Img(ImageModelCatalog.LEGACY_V40_FLUX2_DIT_FILENAME, HarmonyBinaryValidator.Q4IMG_ARCH_FLUX2_KLEIN_4B, HarmonyBinaryValidator.Q4IMG_COMP_DIT)
        writeQ4Img(ImageModelCatalog.LEGACY_V40_FLUX2_TE_FILENAME, HarmonyBinaryValidator.Q4IMG_ARCH_QWEN3_4B_TE, HarmonyBinaryValidator.Q4IMG_COMP_TE)
        writeQ4Img(ImageModelCatalog.LEGACY_V40_FLUX2_VAE_FILENAME, HarmonyBinaryValidator.Q4IMG_ARCH_VAE_FLUX2, HarmonyBinaryValidator.Q4IMG_COMP_VAE)
        val legacyDiscovered = ImageModelCatalog.findInstalledOfficialPack(legacyImgDir)
        assertNotNull("Already-downloaded v4.0.0 FLUX.2 pack must stay discoverable on upgrade", legacyDiscovered)
        assertEquals(ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id, legacyDiscovered!!.packId)
        assertEquals(ImageModelCatalog.LEGACY_V40_FLUX2_DIT_FILENAME, legacyDiscovered.ditFile.name)

        // (d) Download validators accept q4ac_v7_gsp.bin (Q4AC) and yunet_q8.q4aud (Q4AU model_kind=8, sampleRate=0)
        val q4acFile = writeMagicFile(dir, ModelCatalog.V8_ACE_GSP_FILENAME, HarmonyBinaryValidator.MAGIC_Q4AC, 256)
        assertEquals(ModelRole.PROFILE, ModelRole.fromWire("", q4acFile.name))
        assertTrue(HarmonyBinaryValidator.validateFile(q4acFile, ModelRole.PROFILE).valid)
        assertTrue(com.harmony.qwen4.models.ModelDownloadWorker.validateDownloadedArtifact(q4acFile, ModelRole.PROFILE).valid)
        assertTrue(ModelRepository.scanLocalModelFiles(dir).any { it.file.name == ModelCatalog.V8_ACE_GSP_FILENAME && it.role == ModelRole.PROFILE })

        val faceDetBytes = ByteArray(64)
        val ybb = ByteBuffer.wrap(faceDetBytes).order(ByteOrder.LITTLE_ENDIAN)
        ybb.putInt(0, HarmonyBinaryValidator.MAGIC_Q4AU)
        ybb.putInt(4, AudioModelCatalog.Q4AU_VERSION_1)
        ybb.putInt(8, com.harmony.qwen4.models.AudioModelKind.AV_FACEDET.headerCode)
        ybb.putInt(12, 11) // Q8_0
        ybb.putInt(16, 106) // n_tensors
        ybb.putInt(20, 0) // sampleRate == 0 for FaceDetector-small visual detector
        val faceDetFile = File(dir, AudioModelCatalog.V5_AV_FACEDET_FILENAME).apply { writeBytes(faceDetBytes) }
        assertTrue(
            "ModelDownloadWorker must accept facedet_metrika_small_q8.q4aud with sampleRate=0",
            com.harmony.qwen4.models.ModelDownloadWorker.validateDownloadedArtifact(faceDetFile, ModelRole.AUDIO_PACK).valid,
        )

        // (e) PR #193 P2-1 source guard: StartConfig.fromIntent skips resolveTrunkSidecarPaths when both extras are supplied
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(svcSrc.contains("if (!hasPermExtra || !hasProfileExtra)"))

        // (f) Onboarding guard: resolveOnboardingBundle ALWAYS picks locked v4.1 2.02 bpw trunk even if legacy V7-FITQ2 appears first as recommended
        val legacyFirstCatalog = listOf(
            com.harmony.qwen4.models.ModelArtifact(
                id = "trunk_v8_fitq2",
                name = "Legacy V7 FITQ2",
                filename = ModelCatalog.V7_TRUNK_FILENAME,
                role = ModelRole.TRUNK,
                sizeBytes = ModelCatalog.V7_TRUNK_SIZE_BYTES,
                sha256 = ModelCatalog.V7_TRUNK_SHA256,
                description = "Legacy v4.0.0 V7 trunk",
                required = true,
                recommended = true,
                remoteRelativePath = ModelCatalog.V7_TRUNK_RELPATH,
            ),
            com.harmony.qwen4.models.ModelArtifact(
                id = "dflash2_v7_bilingual",
                name = "Legacy V7 DFlash2",
                filename = ModelCatalog.V7_DFLASH2_FILENAME,
                role = ModelRole.DFLASH2,
                sizeBytes = ModelCatalog.V7_DFLASH2_SIZE_BYTES,
                sha256 = ModelCatalog.V7_DFLASH2_SHA256,
                description = "Legacy v4.0.0 DFlash2",
                required = true,
                recommended = true,
                remoteRelativePath = ModelCatalog.V7_DFLASH2_RELPATH,
            ),
        ) + ModelCatalog.defaultArtifacts
        val bundle = ModelCatalog.resolveOnboardingBundle(
            catalog = legacyFirstCatalog,
            engramChoice = com.harmony.qwen4.models.EngramChoice.Q4_FAST,
            includeImagePack = true,
        )
        assertEquals(
            "resolveOnboardingBundle must prioritize locked v4.1 2.02 bpw trunk over legacy V7-FITQ2",
            ModelCatalog.V8_TRUNK_FILENAME,
            bundle.firstOrNull { it.role == ModelRole.TRUNK }?.filename,
        )
        assertEquals(
            "resolveOnboardingBundle must pair locked v4.1 OceanZ GU64 drafter with v4.1 2.02 bpw trunk",
            ModelCatalog.V8_DFLASH2_FILENAME,
            bundle.firstOrNull { it.role == ModelRole.DFLASH2 }?.filename,
        )
    }
}
