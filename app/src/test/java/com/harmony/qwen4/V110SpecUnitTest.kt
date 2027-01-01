// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.SignQuad
import com.harmony.qwen4.data.SignSurface
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.VitCritiqueOutcome
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.LlmRole
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.Q4pcCacheManager
import com.harmony.qwen4.models.ResolvedImagePackPaths
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class V110SpecUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun writeValidQ4ImgStub(
        file: File,
        archId: Int = HarmonyBinaryValidator.Q4IMG_ARCH_FLUX2_KLEIN_4B,
        licenseSpdx: String = "Apache-2.0",
        compKind: Int = HarmonyBinaryValidator.Q4IMG_COMP_DIT,
    ) {
        val hdr = ByteArray(4096)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, HarmonyBinaryValidator.MAGIC_Q4IM) // "Q4IM"
        bb.putInt(4, 1) // version
        bb.putInt(8, 4096) // header_bytes
        bb.putInt(12, archId)
        bb.putInt(16, compKind)
        bb.putInt(20, HarmonyBinaryValidator.Q4IMG_FLAG_COMMERCIAL_OK)
        val spdxBytes = licenseSpdx.toByteArray(Charsets.US_ASCII)
        System.arraycopy(spdxBytes, 0, hdr, 208, minOf(spdxBytes.size, 31))
        file.parentFile?.mkdirs()
        file.writeBytes(hdr)
    }

    private fun writeQ4StateFile(
        file: File,
        magic: Int = Q4pcCacheManager.MAGIC_Q4ST,
        version: Int = Q4pcCacheManager.VERSION_Q4ST,
        modelFpHex: String = "a".repeat(64),
        totalBytes: Int = Q4pcCacheManager.HEADER_BYTES,
        lastModifiedMs: Long? = null,
    ): File {
        val buf = ByteArray(totalBytes.coerceAtLeast(Q4pcCacheManager.MIN_HEADER_READ_BYTES))
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, magic)
        bb.putInt(4, version)
        bb.putInt(8, Q4pcCacheManager.HEADER_BYTES)
        val norm = modelFpHex.lowercase()
        for (i in 0 until Q4pcCacheManager.MODEL_FP_LEN) {
            val b = norm.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            buf[Q4pcCacheManager.MODEL_FP_OFFSET + i] = b
        }
        file.parentFile?.mkdirs()
        file.writeBytes(buf)
        if (lastModifiedMs != null) {
            file.setLastModified(lastModifiedMs)
        }
        return file
    }

    // ---- Pillar 1: Single Flagship Ming-Image-0.2-Design FP8 Catalog, Zero Quality Downgrade & Legacy Compat ----

    @Test
    fun mingFp8SingleFlagshipDefaultAndLegacyFlux2CompatExactLiveMetadataAndShas() {
        val flagship = ImageModelCatalog.FLUX2_KLEIN_4B_PACK
        val legacyMing = ImageModelCatalog.MING_IMAGE_02_PACK

        assertEquals(flagship, ImageModelCatalog.defaultOfficialPack())
        assertTrue(flagship.isDefault)
        assertEquals("Apache-2.0", flagship.licenseSpdx)
        assertEquals(4, flagship.defaultSteps)
        assertEquals(4_629_285_822L, flagship.totalDiskBytes)
        assertEquals("4.3 GB", ImageModelCatalog.formatPackSizeGb(flagship.totalDiskBytes))
        assertEquals("flux2_klein_4b_dit_v8_universal_8gb_etn2.q4img", flagship.ditFilename)
        assertEquals("qwen3_4b_te27_v8_w4g64_cv2_etn2_q8emb.q4img", flagship.teFilename)
        assertEquals("vae_flux2_v5_small_dec_bf16.q4img", flagship.vaeFilename)
        assertEquals("flux2_qwen3_tokenizer.json", flagship.tokenizerFilename)

        // Legacy Ming-Image-0.2-Design hidden from default consumer catalog picker while preserving legacy compat metadata
        assertFalse(legacyMing.isDefault)
        assertFalse(legacyMing.availableForDownload)
        assertEquals("MIT", legacyMing.licenseSpdx)
        assertEquals(12, legacyMing.defaultSteps)
        assertEquals(17_234_043_413L, legacyMing.totalDiskBytes)
        assertEquals("16.1 GB", ImageModelCatalog.formatPackSizeGb(legacyMing.totalDiskBytes))
        assertEquals("ming_image_02_dit_fp8.q4img", legacyMing.ditFilename)
        assertEquals("ming_bailing_te_w4g64.q4img", legacyMing.teFilename)
        assertEquals("qwen_wan_vae_bf16.q4img", legacyMing.vaeFilename)
        assertEquals("mllm_tokenizer.json", legacyMing.tokenizerFilename)

        assertEquals(listOf(flagship), ImageModelCatalog.consumerCatalogPacks)
        assertEquals(listOf(flagship), ImageModelCatalog.primaryDualModePacks)
        assertEquals(listOf(legacyMing), ImageModelCatalog.legacyCompatPacks)
        assertEquals(listOf(ImageModelCatalog.FIRERED_EDIT_11_PACK), ImageModelCatalog.extraPacks)

        // Flagship FLUX.2-klein-4B builds 6 verified artifacts (DiT + TE + v5 small-decoder VAE + tok + TAEF2 + QuickSRNetLarge 4x)
        assertTrue(flagship.availableForDownload)
        val fluxArts = ImageModelCatalog.builtInVerifiedArtifactsForPack(flagship)
        assertEquals(6, fluxArts.size)
        assertEquals(
            flagship.totalDiskBytes,
            fluxArts.sumOf { it.sizeBytes + (it.companionArtifact?.sizeBytes ?: 0L) },
        )
        assertTrue(fluxArts.all { it.sha256.length == 64 && com.harmony.qwen4.models.ModelCatalog.isAllowedDownloadUrl(it.downloadUrl) })
        assertEquals(ImageModelCatalog.FLUX2_DIT_SHA256, fluxArts.first { it.filename == flagship.ditFilename }.sha256)
    }

    @Test
    fun flagshipAndLegacyPackDiscoverySelectionFallbackAndLegacyCompat() {
        val imgDir = tempFolder.newFolder("models_image")
        assertTrue(ImageModelCatalog.findAllInstalledOfficialPacks(imgDir).isEmpty())
        assertNull(ImageModelCatalog.resolveActiveImagePack(imgDir, ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id))

        // Flagship FLUX.2-klein-4B files discover & run cleanly
        val fast = ImageModelCatalog.FLUX2_KLEIN_4B_PACK
        writeValidQ4ImgStub(File(imgDir, fast.ditFilename), HarmonyBinaryValidator.Q4IMG_ARCH_FLUX2_KLEIN_4B, "Apache-2.0", HarmonyBinaryValidator.Q4IMG_COMP_DIT)
        writeValidQ4ImgStub(File(imgDir, fast.teFilename), HarmonyBinaryValidator.Q4IMG_ARCH_QWEN3_4B_TE, "Apache-2.0", HarmonyBinaryValidator.Q4IMG_COMP_TE)
        writeValidQ4ImgStub(File(imgDir, fast.vaeFilename), HarmonyBinaryValidator.Q4IMG_ARCH_VAE_FLUX2, "Apache-2.0", HarmonyBinaryValidator.Q4IMG_COMP_VAE)

        val onlyFast = ImageModelCatalog.findAllInstalledOfficialPacks(imgDir)
        assertEquals(1, onlyFast.size)
        assertEquals(fast.id, onlyFast.first().packId)
        assertEquals("Apache-2.0", onlyFast.first().licenseSpdx)
        assertFalse(ImageModelCatalog.hasDualImagePacksInstalled(onlyFast.map { it.packId }.toSet()))
        // Requesting legacy Ming when only FLUX.2 is installed falls back cleanly to FLUX.2
        assertEquals(
            fast.id,
            ImageModelCatalog.resolveActiveImagePack(imgDir, ImageModelCatalog.MING_IMAGE_02_PACK.id)?.packId,
        )

        // Install Legacy Ming-Image-0.2-Design using legacy q8row filename to verify seamless backward compatibility
        val studio = ImageModelCatalog.MING_IMAGE_02_PACK
        writeValidQ4ImgStub(File(imgDir, "ming_image_02_dit_q8row_fwht64.q4img"), HarmonyBinaryValidator.Q4IMG_ARCH_MING_IMAGE_02, "MIT", HarmonyBinaryValidator.Q4IMG_COMP_DIT)
        writeValidQ4ImgStub(File(imgDir, studio.teFilename), HarmonyBinaryValidator.Q4IMG_ARCH_MING_BAILING_TE, "MIT", HarmonyBinaryValidator.Q4IMG_COMP_TE)
        writeValidQ4ImgStub(File(imgDir, studio.vaeFilename), HarmonyBinaryValidator.Q4IMG_ARCH_VAE_QWEN_WAN, "Apache-2.0", HarmonyBinaryValidator.Q4IMG_COMP_VAE)

        val both = ImageModelCatalog.findAllInstalledOfficialPacks(imgDir)
        // FLUX.2-klein-4B flagship is prioritized first ahead of legacy Ming
        assertEquals(listOf(fast.id, studio.id), both.map { it.packId })
        assertTrue(ImageModelCatalog.hasDualImagePacksInstalled(both.map { it.packId }.toSet()))
        assertEquals(fast.id, ImageModelCatalog.resolveActiveImagePack(imgDir, fast.id)?.packId)
        assertEquals("Apache-2.0", ImageModelCatalog.resolveActiveImagePack(imgDir, fast.id)?.licenseSpdx)
        assertEquals(studio.id, ImageModelCatalog.resolveActiveImagePack(imgDir, studio.id)?.packId)
    }

    @Test
    fun flagshipMingFp8NeverSilentlyDowngradesQualityOn12GbOrThermalLoad() {
        val dummy = tempFolder.newFile("stub.q4img")
        val fastResolved = ResolvedImagePackPaths(
            packId = ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id,
            displayName = ImageModelCatalog.FLUX2_KLEIN_4B_PACK.displayName,
            ditFile = dummy,
            teFile = dummy,
            vaeFile = dummy,
            defaultSteps = 4,
            requiredRamMb = 4_966L,
            isByom = false,
            licenseSpdx = "Apache-2.0",
        )
        val studioResolved = ResolvedImagePackPaths(
            packId = ImageModelCatalog.MING_IMAGE_02_PACK.id,
            displayName = ImageModelCatalog.MING_IMAGE_02_PACK.displayName,
            ditFile = dummy,
            teFile = dummy,
            vaeFile = dummy,
            defaultSteps = 12,
            requiredRamMb = 5_200L,
            isByom = false,
            licenseSpdx = "MIT",
        )
        val both = listOf(studioResolved, fastResolved)

        // 16 GB cool -> keeps full-quality Ming FP8
        val (coolPack, coolDown) = ImageModelCatalog.resolveEffectivePackForRun(
            installedPacks = both,
            preferredPackId = studioResolved.packId,
            thermalStatus = 0,
            memAvailMb = 8_000L,
        )
        assertEquals(studioResolved.packId, coolPack?.packId)
        assertFalse(coolDown)

        // Thermal MODERATE (2) -> NEVER silently downgrades Ming FP8 quality
        val (warmPack, warmDown) = ImageModelCatalog.resolveEffectivePackForRun(
            installedPacks = both,
            preferredPackId = studioResolved.packId,
            thermalStatus = 2,
            memAvailMb = 8_000L,
        )
        assertEquals(studioResolved.packId, warmPack?.packId)
        assertFalse(warmDown)

        // 12 GB device tight available RAM (5,400 MiB) -> NEVER silently downgrades quality; streams identical FP8 blocks from UFS!
        val (ram12Pack, ram12Down) = ImageModelCatalog.resolveEffectivePackForRun(
            installedPacks = both,
            preferredPackId = studioResolved.packId,
            thermalStatus = 0,
            memAvailMb = 5_400L,
        )
        assertEquals(studioResolved.packId, ram12Pack?.packId)
        assertFalse(ram12Down)

        // Solo Ming FP8 stays active under all conditions
        val (soloPack, soloDown) = ImageModelCatalog.resolveEffectivePackForRun(
            installedPacks = listOf(studioResolved),
            preferredPackId = studioResolved.packId,
            thermalStatus = 2,
            memAvailMb = 5_400L,
        )
        assertEquals(studioResolved.packId, soloPack?.packId)
        assertFalse(soloDown)
    }

    @Test
    fun singleFlagshipUiWiringAndBilingual12GbVs16GbTransparencyStringsComplete() {
        val en = EnglishStrings.imageGen
        val ar = ArabicStrings.imageGen
        val newPairs = listOf(
            en.fastModeTitle to ar.fastModeTitle,
            en.fastModeSubtitle to ar.fastModeSubtitle,
            en.studioMaxModeTitle to ar.studioMaxModeTitle,
            en.studioMaxModeSubtitle to ar.studioMaxModeSubtitle,
            en.packStatusActive to ar.packStatusActive,
            en.packActionTapToUse to ar.packActionTapToUse,
            en.packActionRemove to ar.packActionRemove,
            en.morePacksExpanderTitle to ar.morePacksExpanderTitle,
            en.composerModeFast to ar.composerModeFast,
            en.composerModeStudioMax to ar.composerModeStudioMax,
            en.insufficientStorageForPackNotice to ar.insufficientStorageForPackNotice,
            en.thermalDowngradeToFastNotice to ar.thermalDowngradeToFastNotice,
            en.ram12Vs16TransparencyNote to ar.ram12Vs16TransparencyNote,
        )
        for ((e, a) in newPairs) {
            assertTrue(e.isNotBlank())
            assertTrue(a.isNotBlank())
            assertNotEquals(e, a)
            assertTrue("Expected Arabic script in '$a'", OfflineTtsController.containsArabicScript(a))
        }

        // Honest 12 GB vs 16 GB transparency copy assertions (zero quality downgrade, UFS block streaming, FP8)
        assertTrue(en.ram12Vs16TransparencyNote.contains("12 GB"))
        assertTrue(en.ram12Vs16TransparencyNote.contains("16 GB"))
        assertTrue(en.ram12Vs16TransparencyNote.contains("FP8"))
        assertTrue(en.ram12Vs16TransparencyNote.contains("UFS"))
        assertTrue(en.ram12Vs16TransparencyNote.contains("zero quality downgrade", ignoreCase = true))

        assertTrue(ar.ram12Vs16TransparencyNote.contains("12 GB"))
        assertTrue(ar.ram12Vs16TransparencyNote.contains("16 GB"))
        assertTrue(ar.ram12Vs16TransparencyNote.contains("FP8"))
        assertTrue(ar.ram12Vs16TransparencyNote.contains("UFS"))

        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        assertTrue(enXml.contains("name=\"image_studio_flagship_title\""))
        assertTrue(enXml.contains("name=\"image_studio_ram_transparency_note\""))
        assertTrue(arXml.contains("name=\"image_studio_flagship_title\""))
        assertTrue(arXml.contains("name=\"image_studio_ram_transparency_note\""))

        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertTrue(modelsSrc.contains("HarmonyPackCatalog.USER_VISIBLE_PACKS"))
        assertTrue(modelsSrc.contains("HarmonyPackId.IMAGE_GENERATION"))
        assertTrue(modelsSrc.contains("vm.startPackDownload("))
        assertTrue(modelsSrc.contains("vm.removePack("))
        assertFalse(modelsSrc.contains("morePacksExpanderTitle"))

        val componentsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ImageGenComponents.kt").readText()
        assertTrue(componentsSrc.contains("ram12Vs16TransparencyNote"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("ImageModelCatalog.hasDualImagePacksInstalled(state.installedImagePackIds)"))
        assertTrue(chatSrc.contains("composerModeFast"))
        assertTrue(chatSrc.contains("composerModeStudioMax"))
    }

    // ---- Pillar 2: In-Place Perspective HarfBuzz Arabic Signage Compositor ----

    @Test
    fun validateConvexSignQuadEnforcesConvexityAreaBoundsAndPixels() {
        // Valid angled storefront sign covering ~12% of 1024x1024 frame
        val angled = SignQuad(
            x0 = 200f, y0 = 150f,
            x1 = 760f, y1 = 190f,
            x2 = 750f, y2 = 410f,
            x3 = 210f, y3 = 390f,
        )
        val px = ArabicTextOverlayCompositor.validateConvexSignQuad(angled, 1024, 1024)
        assertNotNull(px)
        assertTrue(px!!.isStrictlyConvex())
        assertEquals(204.8f, px.x0, 0.2f)
        assertEquals(153.6f, px.y0, 0.2f)

        // Concave / self-intersecting bow-tie quad -> rejected (falls back to band placement)
        val bowtie = SignQuad(
            x0 = 200f, y0 = 200f,
            x1 = 700f, y1 = 500f,
            x2 = 700f, y2 = 200f,
            x3 = 200f, y3 = 500f,
        )
        assertNull(ArabicTextOverlayCompositor.validateConvexSignQuad(bowtie, 1024, 1024))

        // Too small (< 2% of image area) -> rejected
        val tiny = SignQuad.fromNormBbox(100f, 100f, 180f, 180f) // 0.64% area
        assertNull(ArabicTextOverlayCompositor.validateConvexSignQuad(tiny, 1024, 1024))

        // Too large (> 65% of image area) -> rejected
        val giant = SignQuad.fromNormBbox(20f, 20f, 950f, 950f) // ~86% area
        assertNull(ArabicTextOverlayCompositor.validateConvexSignQuad(giant, 1024, 1024))

        // Out-of-range coordinates -> rejected
        val oob = SignQuad.fromNormBbox(-50f, 100f, 600f, 400f)
        assertNull(ArabicTextOverlayCompositor.validateConvexSignQuad(oob, 1024, 1024))
    }

    @Test
    fun vitCritiqueParsesSignQuadSignBboxFallbackAndSurfaceTypes() {
        val rawQuadJson = """
            {
              "safety_ok": true,
              "anatomy_ok": true,
              "arabic_text_ok": false,
              "expected_arabic_text": "طريق الملك فهد",
              "observed_arabic_text": "طري ق الم لك",
              "sign_quad": [[180, 140], [820, 175], [810, 385], [190, 360]],
              "sign_surface": "angled_sign",
              "identity_match": 1.0,
              "prompt_match": 0.9,
              "fix_mode": "arabic_composite",
              "defect_summary": "Disconnected Arabic letters on angled road sign",
              "retry_prompt": ""
            }
        """.trimIndent()
        val parsed = ImageOrchestrator.parseVitCritiqueJson(rawQuadJson)
        assertNotNull(parsed)
        assertEquals(SignSurface.ANGLED_SIGN, parsed!!.signSurface)
        assertNotNull(parsed.signQuadNorm)
        assertEquals(180f, parsed.signQuadNorm!!.x0, 0.01f)
        assertEquals(385f, parsed.signQuadNorm!!.y2, 0.01f)

        val outcomeFlat = ImageOrchestrator.decideVitCritiqueOutcome(
            critique = parsed,
            thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY,
            retriesUsed = 0,
            expectedArabicText = "طريق الملك فهد",
        )
        assertTrue(outcomeFlat is VitCritiqueOutcome.CompositeArabicText)
        val comp = outcomeFlat as VitCritiqueOutcome.CompositeArabicText
        assertFalse("Angled sign MUST stay on Path 1 (0 NPU cost)", comp.allowFlux2Blend)
        assertEquals(parsed.signQuadNorm, comp.signQuadNorm)

        // Fallback sign_bbox + curved_fabric -> enables Path-2 FLUX.2 blend when thermal & retries allow
        val rawBboxJson = """
            {
              "safety_ok": true,
              "anatomy_ok": true,
              "arabic_text_ok": false,
              "expected_arabic_text": "قهوة الرياض",
              "sign_bbox": [220, 300, 780, 620],
              "sign_surface": "curved_fabric",
              "fix_mode": "arabic_flux_blend",
              "prompt_match": 0.88
            }
        """.trimIndent()
        val parsedBbox = ImageOrchestrator.parseVitCritiqueJson(rawBboxJson)!!
        assertEquals(SignSurface.CURVED_FABRIC, parsedBbox.signSurface)
        assertEquals(SignQuad.fromNormBbox(220f, 300f, 780f, 620f), parsedBbox.signQuadNorm)

        val outcomeBlendOk = ImageOrchestrator.decideVitCritiqueOutcome(
            critique = parsedBbox,
            thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY,
            retriesUsed = 0,
        ) as VitCritiqueOutcome.CompositeArabicText
        assertTrue(outcomeBlendOk.allowFlux2Blend)

        // Under thermal throttling, Path-2 FLUX.2 blend MUST disable and stay on zero-NPU Path 1
        val outcomeWarm = ImageOrchestrator.decideVitCritiqueOutcome(
            critique = parsedBbox,
            thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            retriesUsed = 0,
        ) as VitCritiqueOutcome.CompositeArabicText
        assertFalse(outcomeWarm.allowFlux2Blend)
    }

    @Test
    fun trimmedMedianRgbAndAmbientWcagInkResistGarbleAndGlare() {
        val signGreen = 0xFF0A4D3C.toInt()
        val samples = IntArray(20) { idx ->
            when {
                idx < 3 -> 0xFF000000.toInt() // dark garbled glyph stroke outliers (bottom 15%)
                idx >= 17 -> 0xFFFFFFFF.toInt() // bright specular glare outliers (top 15%)
                else -> signGreen
            }
        }
        val estimatedBg = ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(samples, trimFraction = 0.20f)
        assertEquals(signGreen, estimatedBg)

        // Dark green highway sign -> warm ambient-tinted light ink with WCAG >= 4.5
        val inkOnDark = ArabicTextOverlayCompositor.pickAmbientTintedInkColor(signGreen)
        assertTrue(ArabicTextOverlayCompositor.contrastRatio(inkOnDark, signGreen) >= 4.5f)
        assertTrue(ArabicTextOverlayCompositor.relativeLuminance(inkOnDark) > 0.75f)

        // Bright parchment/white greeting card -> dark charcoal ink with WCAG >= 4.5
        val brightCard = 0xFFF7F2E8.toInt()
        val inkOnLight = ArabicTextOverlayCompositor.pickAmbientTintedInkColor(brightCard)
        assertTrue(ArabicTextOverlayCompositor.contrastRatio(inkOnLight, brightCard) >= 4.5f)
        assertTrue(ArabicTextOverlayCompositor.relativeLuminance(inkOnLight) < 0.20f)

        // Verify Android compositor source uses perspective warp + HarfBuzz variable font + IPTC XMP
        val compSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ArabicTextOverlayCompositor.kt").readText()
        assertTrue(compSrc.contains("warpMatrix.setPolyToPoly("))
        assertTrue(compSrc.contains("fontVariationSettings = \"'wght' 700\""))
        assertTrue(compSrc.contains("BlurMaskFilter(2f"))
        assertTrue(compSrc.contains("Paint.FILTER_BITMAP_FLAG"))
        assertTrue(compSrc.contains("PngProvenanceWriter.injectTrainedAlgorithmicMedia("))
    }

    @Test
    fun path2Flux2BlendDeterministicallyRevertsToPath1WhenArabicReGarbled() = runBlocking {
        val path1Sentinel = "PATH1_VERIFIED_HARFBUZZ_PNG".toByteArray()
        var currentFileBytes = "INITIAL_GARBLED_DIFFUSION_PNG".toByteArray()
        var compositeCalled = false
        var blendCalled = false
        var revertCalled = false
        var vitCallCount = 0

        val fakeExecutor = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(0, 0.1f, 90, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean) = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String) = true
            override suspend fun resumeEngine(isIncognito: Boolean) = true
            override suspend fun runLlmStage(
                stage: AgentStage.LlmStage,
                messages: List<WireChatMessage>,
                blackboard: PipelineBlackboard,
            ): String {
                vitCallCount++
                return if (vitCallCount == 1) {
                    // Initial ViT critique: garbled Arabic on neon_3d -> triggers Path 1 + Path 2 FLUX.2 blend + verify
                    """
                    {
                      "safety_ok": true,
                      "anatomy_ok": true,
                      "arabic_text_ok": false,
                      "expected_arabic_text": "مقهى السحاب",
                      "sign_quad": [[200, 200], [800, 220], [790, 460], [210, 440]],
                      "sign_surface": "neon_3d",
                      "fix_mode": "arabic_flux_blend",
                      "prompt_match": 0.92
                    }
                    """.trimIndent()
                } else {
                    // Post-blend ViT verify: FLUX.2 re-garbled a glyph -> MUST deterministically revert to Path 1!
                    """
                    {
                      "safety_ok": true,
                      "anatomy_ok": true,
                      "arabic_text_ok": false,
                      "expected_arabic_text": "مقهى السحاب",
                      "observed_arabic_text": "مقه السح",
                      "prompt_match": 0.90
                    }
                    """.trimIndent()
                }
            }

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> {
                if (jobs.first().isPhotoEdit) {
                    blendCalled = true
                    currentFileBytes = "FLUX2_REGARBLED_OUTPUT_PNG".toByteArray()
                }
                return listOf(
                    ImageRenderSlotResult(
                        slotId = jobs.first().slotId,
                        success = true,
                        savedMediaRef = "img_slot_1.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    ),
                )
            }
        }

        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            readThermalPolicy = { ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY },
            compositeArabicText = { _, _ ->
                compositeCalled = true
                currentFileBytes = path1Sentinel.copyOf()
                true
            },
            snapshotPath1Backup = { currentFileBytes.copyOf() },
            restorePath1Backup = { _, bytes ->
                revertCalled = true
                currentFileBytes = bytes.copyOf()
                true
            },
            canRunFlux2Blend = { true },
        )

        val bb = PipelineBlackboard(
            runId = 77L,
            userPrompt = "Neon cafe sign saying \"مقهى السحاب\"",
            isIncognito = false,
            isArabicUi = false,
        ).apply {
            expectedArabicText = "مقهى السحاب"
        }

        val res = HardwareLeaseScheduler(fakeExecutor).run(stages, bb)
        assertTrue(res.success)
        assertTrue(compositeCalled)
        assertTrue(blendCalled)
        assertTrue(revertCalled)
        assertEquals(true, bb.extras["arabicBlendRevertedToPath1"])
        assertArrayEquals(path1Sentinel, currentFileBytes)
        assertEquals(ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id, bb.extras["preferredImagePackId"])
    }

    // ---- Pillar 3: Android 16 Q4pcCacheManager & Lifecycle Hooks ----

    @Test
    fun canonicalCacheDirAndLegacyMigrationCleanup() {
        val noBackupDir = tempFolder.newFolder("no_backup")
        val cacheDir = tempFolder.newFolder("cache")

        val canonical = Q4pcCacheManager.canonicalCacheDir(noBackupDir)
        assertEquals(File(noBackupDir, "q4pc_v2").absolutePath, canonical.absolutePath)
        assertFalse("canonicalCacheDir MUST remain lazy (never create dir eagerly)", canonical.exists())

        // Populate legacy cacheDir/q4state, legacy models/prefix_cache, and crashed handoff temp
        val legacyStateDir = File(cacheDir, "q4state").apply { mkdirs() }
        val leg1 = File(legacyStateDir, "old_session.q4state").apply { writeBytes(ByteArray(4096)) }
        val legacyPrefixDir = File(noBackupDir, "models/prefix_cache").apply { mkdirs() }
        val leg2 = File(legacyPrefixDir, "legacy.q4pc").apply { writeBytes(ByteArray(2048)) }
        val handoffTmp = File(cacheDir, "handoff_suspend.q4state.tmp.123").apply { writeBytes(ByteArray(1024)) }
        val activeHandoff = File(cacheDir, "handoff_suspend.q4state").apply { writeBytes(ByteArray(512)) }
        val unrelated = File(cacheDir, "user_note.txt").apply { writeText("keep") }

        val report = Q4pcCacheManager.migrateAndCleanLegacyCaches(noBackupDir, cacheDir)
        assertEquals(3, report.deletedFiles)
        assertEquals(4096L + 2048L + 1024L, report.bytesFreed)
        assertFalse(leg1.exists())
        assertFalse(leg2.exists())
        assertFalse(handoffTmp.exists())
        assertTrue("Active non-tmp ephemeral handoff file must be preserved", activeHandoff.exists())
        assertTrue("Unrelated files in cacheDir must never be deleted", unrelated.exists())
    }

    @Test
    fun storageTierCapsDefaultOnFloorAndDynamicStatFsBackpressure() {
        val gib = 1024L * 1024L * 1024L
        assertTrue(HarmonyPreferences.DEFAULT_STATE_CACHE_ENABLED)

        // 128 GB phone -> 1024 MiB cap
        val b128 = Q4pcCacheManager.resolveBudget(
            prefEnabled = true,
            availableBytes = 12L * gib,
            totalStorageBytes = 115L * gib,
        )
        assertTrue(b128.effectiveEnabled)
        assertFalse(b128.pauseDiskWrites)
        assertEquals(1024, b128.maxMb)

        // 256 GB+ phone -> 2048 MiB cap
        val b256 = Q4pcCacheManager.resolveBudget(
            prefEnabled = true,
            availableBytes = 40L * gib,
            totalStorageBytes = 230L * gib,
        )
        assertTrue(b256.effectiveEnabled)
        assertEquals(2048, b256.maxMb)

        // Default-ON free floor (< 4 GiB) disables automatic startup enablement
        val b35 = Q4pcCacheManager.resolveBudget(
            prefEnabled = true,
            availableBytes = (3.5 * gib).toLong(),
            totalStorageBytes = 230L * gib,
            requireDefaultOnFreeFloor = true,
        )
        assertFalse(b35.effectiveEnabled)

        // Dynamic backpressure: < 3 GiB free shrinks cap to 256 MiB
        val b25 = Q4pcCacheManager.resolveBudget(
            prefEnabled = true,
            availableBytes = (2.5 * gib).toLong(),
            totalStorageBytes = 230L * gib,
        )
        assertTrue(b25.effectiveEnabled)
        assertFalse(b25.pauseDiskWrites)
        assertEquals(256, b25.maxMb)

        // Dynamic backpressure: < 1.5 GiB free pauses disk writes
        val b10 = Q4pcCacheManager.resolveBudget(
            prefEnabled = true,
            availableBytes = 1L * gib,
            totalStorageBytes = 230L * gib,
        )
        assertFalse(b10.effectiveEnabled)
        assertTrue(b10.pauseDiskWrites)
        assertEquals(0L, b10.maxBytes)

        // Incognito ALWAYS disables disk cache with 0 B cap
        val bIncog = Q4pcCacheManager.resolveBudget(
            prefEnabled = true,
            availableBytes = 100L * gib,
            totalStorageBytes = 256L * gib,
            isIncognito = true,
        )
        assertFalse(bIncog.effectiveEnabled)
        assertTrue(bIncog.pauseDiskWrites)
        assertEquals(0L, bIncog.maxBytes)
    }

    @Test
    fun binaryHeaderFpPurgeTtlOrphanSweepLruAndLowSpaceEviction() {
        val dir = tempFolder.newFolder("q4pc_v2")
        val nowMs = 1_800_000_000_000L
        val v5aFp = "5a".repeat(32)
        val v4Fp = "44".repeat(32)
        val gib = 1024L * 1024L * 1024L

        val orphan = File(dir, "crashed.q4state.tmp.42").apply { writeBytes(ByteArray(1024)) }
        val expired = writeQ4StateFile(
            File(dir, "conv_old_latest.q4state"),
            modelFpHex = v5aFp,
            totalBytes = 8192,
            lastModifiedMs = nowMs - Q4pcCacheManager.TTL_MS - 60_000L,
        )
        val staleV4 = writeQ4StateFile(
            File(dir, "conv_v4_latest.q4state"),
            modelFpHex = v4Fp,
            totalBytes = 8192,
            lastModifiedMs = nowMs - 10_000L,
        )
        val pinnedL0 = writeQ4StateFile(
            File(dir, "l0_sticky_system.q4state"),
            modelFpHex = v5aFp,
            totalBytes = 8192,
            lastModifiedMs = nowMs - 100_000L,
        )
        val activeV5a = writeQ4StateFile(
            File(dir, "conv_live_latest.q4state"),
            magic = Q4pcCacheManager.MAGIC_Q4PC,
            version = Q4pcCacheManager.VERSION_Q4PC,
            modelFpHex = v5aFp,
            totalBytes = 8192,
            lastModifiedMs = nowMs - 5_000L,
        )

        // Verify exact offset-112 model_fp_sha256 reader on both Q4ST & Q4PC magics
        assertEquals(v4Fp, Q4pcCacheManager.readModelFpSha256Hex(staleV4))
        assertEquals(v5aFp, Q4pcCacheManager.readModelFpSha256Hex(activeV5a))

        val report = Q4pcCacheManager.maintainCacheDir(
            q4pcDir = dir,
            activeModelFpSha256Hex = v5aFp,
            availableBytes = 20L * gib,
            totalStorageBytes = 256L * gib,
            nowMs = nowMs,
        )
        assertEquals(1, report.deletedOrphans)
        assertEquals(1, report.deletedExpired)
        assertEquals(1, report.deletedFpMismatch)
        assertEquals(0, report.deletedLru)
        assertEquals(2, report.remainingFiles)
        assertFalse(orphan.exists())
        assertFalse(expired.exists())
        assertFalse(staleV4.exists())
        assertTrue(pinnedL0.exists())
        assertTrue(activeV5a.exists())

        // Under < 1.5 GiB backpressure, non-pinned slot is evicted cleanly while pinned L0 stays intact
        val bpReport = Q4pcCacheManager.maintainCacheDir(
            q4pcDir = dir,
            activeModelFpSha256Hex = v5aFp,
            availableBytes = 1L * gib,
            totalStorageBytes = 256L * gib,
            nowMs = nowMs,
        )
        assertTrue(bpReport.pauseDiskWrites)
        assertEquals(1, bpReport.deletedLru)
        assertFalse(activeV5a.exists())
        assertTrue(pinnedL0.exists())
    }

    @Test
    fun strictIncognitoZeroDiskInvarianceChatDeleteCascadeAndFgsOnlyWiring() {
        val noBackup = tempFolder.newFolder("no_backup_incog")
        val q4pcDir = Q4pcCacheManager.canonicalCacheDir(noBackup)

        // Incognito write MUST return false and NEVER even create q4pc_v2/
        val incogWritten = Q4pcCacheManager.writeAtomicSnapshot(
            q4pcDir = q4pcDir,
            filename = Q4pcCacheManager.conversationSnapshotFilename("incog_chat_1"),
            payload = ByteArray(4096) { 0x11 },
            isIncognito = true,
        )
        assertFalse(incogWritten)
        assertFalse("Incognito must never create q4pc_v2 directory on disk", q4pcDir.exists())

        // Normal chat writes succeed atomically and chat-delete cascades ONLY to deleted convId
        val fA1 = Q4pcCacheManager.conversationSnapshotFilename("chat-alpha", "turn1")
        val fA2 = Q4pcCacheManager.conversationSnapshotFilename("chat-alpha", "turn2")
        val fB1 = Q4pcCacheManager.conversationSnapshotFilename("chat-beta", "turn1")
        assertTrue(Q4pcCacheManager.writeAtomicSnapshot(q4pcDir, fA1, ByteArray(4096) { 0x22 }, isIncognito = false))
        assertTrue(Q4pcCacheManager.writeAtomicSnapshot(q4pcDir, fA2, ByteArray(4096) { 0x23 }, isIncognito = false))
        assertTrue(Q4pcCacheManager.writeAtomicSnapshot(q4pcDir, fB1, ByteArray(4096) { 0x24 }, isIncognito = false))

        val (removed, freed) = Q4pcCacheManager.deleteConversationSnapshots(q4pcDir, "chat-alpha")
        assertEquals(2, removed)
        assertEquals(8192L, freed)
        assertFalse(File(q4pcDir, fA1).exists())
        assertFalse(File(q4pcDir, fA2).exists())
        assertTrue("Other conversation snapshots must stay intact", File(q4pcDir, fB1).exists())

        // Android 16 background-safe wiring checks: FGS (:engine) owns maintenance, MainActivity does not
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(svcSrc.contains("Q4pcCacheManager.migrateAndCleanLegacyCaches("))
        assertTrue(svcSrc.contains("Q4pcCacheManager.maintainCacheDir("))
        val actSrc = resolveAppFile("src/main/java/com/harmony/qwen4/MainActivity.kt").readText()
        assertFalse("UI MainActivity must never write Q4PC snapshots in onStop", actSrc.contains("Q4pcCacheManager"))
        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("onConversationDeleted"))
        assertTrue(storeSrc.contains("onAllConversationsCleared"))
    }
}
