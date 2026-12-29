// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.PngProvenanceWriter
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.ImageDitCacheMode
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.image.Flux2BrushPoint
import com.harmony.qwen4.image.Flux2BrushStroke
import com.harmony.qwen4.image.Flux2InpaintCanvasPlanner
import com.harmony.qwen4.image.Flux2MaskRasterizer
import com.harmony.qwen4.image.Flux2SnapbackCompositor
import com.harmony.qwen4.image.Flux2StudioConfig
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.service.HarmonyImageService
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Clean-room JVM regression suite for `v4.2` FLUX.2 Mobile Image Studio UI & Runtime Bridge
 * (PR `#308` parity: Snapback zero-mask lock `PSNR = +inf`, brush-mask inpainting `--canvas`/
 * `--mask`/`--denoise`/`--mask-feather`/`--diff-diffusion`, `--facefix`, `--stream-2slot`,
 * `--vae-tiled-bpb`/`--vae-tile-px`, EN + Arabic RTL, and 3-Pack / 5-Setting / 12-Perm invariants).
 */
class V42Flux2StudioUiUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relPath: String): File {
        val candidates = listOf(File(relPath), File("app", relPath))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate app file '$relPath' from ${File(".").absolutePath}")
    }

    @Test
    fun flux2StudioConfig_failClosedValidationMatchesEnginePr308() {
        val valid = Flux2StudioConfig(
            snapbackBackgroundLock = true,
            canvasImagePath = "/cache/canvas.png",
            maskImagePath = "/cache/mask.png",
            denoiseStrength = 0.75f,
            diffDiffusion = true,
            maskFeatherPx = 16,
            facefixEnabled = true,
            facefixDenoise = 0.40f,
            stream2SlotEnabled = true,
            vaeTiledBpbEnabled = true,
            vaeTilePx = 256,
        )
        assertNull("Valid FLUX.2 config must pass validation", valid.validate())

        // Non-finite, negative, or > 1.0 denoise / facefixDenoise MUST fail closed
        assertNotNull(valid.copy(denoiseStrength = Float.NaN).validate())
        assertNotNull(valid.copy(denoiseStrength = Float.POSITIVE_INFINITY).validate())
        assertNotNull(valid.copy(denoiseStrength = -0.1f).validate())
        assertNotNull(valid.copy(denoiseStrength = 1.05f).validate())

        assertNotNull(valid.copy(facefixDenoise = Float.NaN).validate())
        assertNotNull(valid.copy(facefixDenoise = Float.NEGATIVE_INFINITY).validate())
        assertNotNull(valid.copy(facefixDenoise = -0.01f).validate())
        assertNotNull(valid.copy(facefixDenoise = 1.5f).validate())

        // Mask without canvas MUST fail closed
        assertNotNull(valid.copy(canvasImagePath = "", maskImagePath = "/cache/mask.png").validate())

        // Invalid feather / tile sizes MUST fail closed
        assertNotNull(valid.copy(maskFeatherPx = -1).validate())
        assertNotNull(valid.copy(maskFeatherPx = 128).validate())
        assertNotNull(valid.copy(vaeTilePx = 123).validate())
    }

    @Test
    fun flux2StudioConfig_cliArgsAndRuntimeEnvPlanExactPr308Parity() {
        val cfg = Flux2StudioConfig(
            snapbackBackgroundLock = true,
            canvasImagePath = "/data/cache/c.png",
            maskImagePath = "/data/cache/m.png",
            denoiseStrength = 0.65f,
            diffDiffusion = true,
            maskFeatherPx = 12,
            facefixEnabled = true,
            facefixDenoise = 0.35f,
            stream2SlotEnabled = true,
            vaeTiledBpbEnabled = true,
            vaeTilePx = 256,
        )

        val args = cfg.buildCliArgs()
        assertEquals(
            listOf(
                "--canvas", "/data/cache/c.png",
                "--mask", "/data/cache/m.png",
                "--mask-feather", "12",
                "--denoise", "0.65",
                "--diff-diffusion",
                "--facefix",
                "--facefix-denoise", "0.35",
                "--stream-2slot",
                "--vae-tiled-bpb",
                "--vae-tile-px", "256",
            ),
            args,
        )

        // Env plan forces HARMONY_IMG_DIT_CACHE_MB="-1" whenever --stream-2slot is enabled!
        val envPlan = HarmonyImageService.buildImageRuntimeEnvPlan(
            ditCacheMb = 0,
            enableGpuVae = true,
            flux2Config = cfg,
            width = 1024,
            height = 1024,
            memTotalMb = 16_384L,
        )
        assertEquals("-1", envPlan[HarmonyImageService.ENV_IMG_DIT_CACHE_MB])
        assertNull(envPlan[HarmonyImageService.ENV_IMG_DISABLE_GPU_VAE])
        assertEquals("/data/cache/c.png", envPlan[Flux2StudioConfig.ENV_IMG_CANVAS_PATH])
        assertEquals("/data/cache/m.png", envPlan[Flux2StudioConfig.ENV_IMG_MASK_PATH])
        assertEquals("1", envPlan[Flux2StudioConfig.ENV_IMG_SNAPBACK_LOCK])
        assertEquals("0.650", envPlan[Flux2StudioConfig.ENV_IMG_DENOISE])
        assertEquals("1", envPlan[Flux2StudioConfig.ENV_IMG_DIFF_DIFFUSION])
        assertEquals("12", envPlan[Flux2StudioConfig.ENV_IMG_MASK_FEATHER_PX])
        assertEquals("1", envPlan[Flux2StudioConfig.ENV_IMG_FACEFIX])
        assertEquals("0.350", envPlan[Flux2StudioConfig.ENV_IMG_FACEFIX_DENOISE])
        assertEquals("1", envPlan[Flux2StudioConfig.ENV_IMG_STREAM_2SLOT])
        assertEquals("1", envPlan[Flux2StudioConfig.ENV_IMG_VAE_TILED_BPB])
        assertEquals("256", envPlan[Flux2StudioConfig.ENV_IMG_VAE_TILE_PX])

        // Explicit snapbackBackgroundLock = false must emit HARMONY_IMG_SNAPBACK_LOCK = "0" (Option A ABI contract)
        val unlockedPlan = HarmonyImageService.buildImageRuntimeEnvPlan(
            ditCacheMb = 0,
            enableGpuVae = true,
            flux2Config = cfg.copy(snapbackBackgroundLock = false),
            width = 1024,
            height = 1024,
            memTotalMb = 16_384L,
        )
        assertEquals("0", unlockedPlan[Flux2StudioConfig.ENV_IMG_SNAPBACK_LOCK])

        // Auto-enable --vae-tiled-bpb on low-RAM phones (<= 10 GiB) when output > 512px
        val lowRamAuto = HarmonyImageService.buildImageRuntimeEnvPlan(
            ditCacheMb = ImageDitCacheMode.PATH_A_STRICT.ditCacheMb,
            enableGpuVae = true,
            flux2Config = Flux2StudioConfig(vaeTiledBpbEnabled = false),
            width = 768,
            height = 768,
            memTotalMb = 8_192L,
        )
        assertEquals("1", lowRamAuto[Flux2StudioConfig.ENV_IMG_VAE_TILED_BPB])
        assertNull(lowRamAuto[Flux2StudioConfig.ENV_IMG_FACEFIX])
        assertNull(lowRamAuto[Flux2StudioConfig.ENV_IMG_STREAM_2SLOT])

        // 16 GB phone with vaeTiledBpbEnabled=false keeps HARMONY_IMG_VAE_TILED_BPB unset (null)
        val highRamOff = HarmonyImageService.buildImageRuntimeEnvPlan(
            ditCacheMb = 0,
            enableGpuVae = true,
            flux2Config = Flux2StudioConfig(vaeTiledBpbEnabled = false),
            width = 1024,
            height = 1024,
            memTotalMb = 16_384L,
        )
        assertNull(highRamOff[Flux2StudioConfig.ENV_IMG_VAE_TILED_BPB])
    }

    @Test
    fun flux2MaskRasterizer_paintCapsuleAndEraserRestoreZeroLock() {
        val w = 64
        val h = 64
        val paintStroke = Flux2BrushStroke(
            points = listOf(Flux2BrushPoint(0.25f, 0.50f), Flux2BrushPoint(0.75f, 0.50f)),
            radiusNorm = 0.12f,
            isEraser = false,
        )
        val painted = Flux2MaskRasterizer.rasterizeMaskBytes(w, h, listOf(paintStroke))
        assertTrue("Painted mask must have non-zero pixels", Flux2MaskRasterizer.hasPaintedPixels(painted))
        val cov = Flux2MaskRasterizer.computeMaskedCoverageFraction(painted)
        assertTrue("Expected reasonable coverage (got $cov)", cov in 0.08f..0.45f)

        // Center of stroke must be 255; corners must remain exact 0 (Snapback locked)
        assertEquals(255, painted[32 * w + 32].toInt() and 0xFF)
        assertEquals(0, painted[0].toInt() and 0xFF)
        assertEquals(0, painted[w - 1].toInt() and 0xFF)
        assertEquals(0, painted[(h - 1) * w].toInt() and 0xFF)

        // Eraser over center restores exact 0!
        val eraseStroke = Flux2BrushStroke(
            points = listOf(Flux2BrushPoint(0.50f, 0.50f)),
            radiusNorm = 0.12f,
            isEraser = true,
        )
        val erased = Flux2MaskRasterizer.rasterizeMaskBytes(w, h, listOf(paintStroke, eraseStroke))
        assertEquals("Eraser must restore exact 0 (Snapback locked)", 0, erased[32 * w + 32].toInt() and 0xFF)
        assertEquals("Endpoints outside eraser stay painted", 255, erased[32 * w + 16].toInt() and 0xFF)
    }

    @Test
    fun flux2SnapbackCompositor_guaranteesBitExactPsnrInfinityOnZeroMaskPixels() {
        val w = 48
        val h = 48
        val count = w * h
        val original = ByteArray(count * 3) { i -> ((i * 37 + 19) and 0xFF).toByte() }
        // Adversarial edited output alters EVERY single pixel across the entire canvas
        val edited = ByteArray(count * 3) { i -> (((original[i].toInt() and 0xFF) + 91) and 0xFF).toByte() }
        val stroke = Flux2BrushStroke(
            points = listOf(Flux2BrushPoint(0.5f, 0.5f)),
            radiusNorm = 0.18f,
            isEraser = false,
        )
        val mask = Flux2MaskRasterizer.rasterizeMaskBytes(w, h, listOf(stroke))

        // Hard edge (featherPx = 0) AND feathered edge (featherPx = 6) MUST both lock mask==0 at PSNR = +inf!
        for (feather in listOf(0, 6)) {
            val out = Flux2SnapbackCompositor.applySnapbackLockRgb(
                originalRgb = original,
                editedRgb = edited,
                maskGray = mask,
                width = w,
                height = h,
                featherPx = feather,
            )
            val metrics = Flux2SnapbackCompositor.verifyBackgroundLockRgb(original, out, mask)
            assertTrue("Expected locked background pixels > 0", metrics.backgroundPixelCount > 0)
            assertTrue("Snapback background MUST be bit-exact (feather=$feather): $metrics", metrics.isBitExact)
            assertEquals(0, metrics.maxAbsDiff)
            assertEquals(0.0, metrics.mse, 0.0)
            assertEquals(Double.POSITIVE_INFINITY, metrics.psnrDb, 0.0)

            // Center of painted disc (deep inside mask) MUST reflect the edited pixel values
            val centerOff = (24 * w + 24) * 3
            assertEquals(edited[centerOff], out[centerOff])
            assertEquals(edited[centerOff + 1], out[centerOff + 1])
            assertEquals(edited[centerOff + 2], out[centerOff + 2])
        }
    }

    @Test
    fun flux2SnapbackCompositor_pathConfinementBlocksTraversalOutsideAllowedDirs() {
        val cacheDir = tempFolder.newFolder("app_cache")
        val outsideDir = tempFolder.newFolder("outside_secret")
        val okFile = File(cacheDir, "mask.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val evilFile = File(outsideDir, "secret.png").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }

        assertTrue(Flux2SnapbackCompositor.isSafeConfinedImageFile(okFile.absolutePath, listOf(cacheDir)))
        assertFalse(Flux2SnapbackCompositor.isSafeConfinedImageFile(evilFile.absolutePath, listOf(cacheDir)))
        assertFalse(
            Flux2SnapbackCompositor.isSafeConfinedImageFile(
                File(cacheDir, "../outside_secret/secret.png").path,
                listOf(cacheDir),
            ),
        )
    }

    @Test
    fun imageOrchestrator_propagatesFlux2StudioConfigIntoImageRenderJob() {
        val cfg = Flux2StudioConfig(
            snapbackBackgroundLock = true,
            canvasImagePath = "/cache/base.png",
            maskImagePath = "/cache/mask.png",
            denoiseStrength = 0.70f,
            diffDiffusion = true,
            maskFeatherPx = 8,
            facefixEnabled = true,
            stream2SlotEnabled = true,
            vaeTiledBpbEnabled = true,
            vaeTilePx = 512,
        )
        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            requiredMemMb = 2048L,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = false,
            enableMingPromptEnhance = false,
            transparentRgba = false,
        )
        val t2iStage = stages.filterIsInstance<AgentStage.ImageT2iStage>().first()
        val bb = PipelineBlackboard(
            runId = 42L,
            userPrompt = "Replace jacket with wool coat",
            isIncognito = false,
            isArabicUi = false,
            aspectRatio = "1:1",
            isPhotoEdit = true,
            referenceImagePath = "/cache/base.png",
        ).apply {
            extras["flux2StudioConfig"] = cfg
        }
        val jobs = t2iStage.slotsProvider(bb)
        assertEquals(1, jobs.size)
        assertEquals(cfg, jobs.first().flux2StudioConfig)
        assertTrue(jobs.first().isPhotoEdit)
    }

    @Test
    fun flux2StudioUi_bilingualArabicRtlAndCoreUxInvariantsIntact() {
        val en = EnglishStrings.imageGen
        val ar = ArabicStrings.imageGen

        val arStrings = listOf(
            ar.flux2InpaintActionLabel,
            ar.flux2InpaintTitle,
            ar.flux2InpaintSubtitle,
            ar.flux2BrushLabel,
            ar.flux2EraserLabel,
            ar.flux2UndoLabel,
            ar.flux2ClearMaskLabel,
            ar.flux2SnapbackTitle,
            ar.flux2SnapbackSubtitle,
            ar.flux2DenoiseLabel,
            ar.flux2FeatherLabel,
            ar.flux2FacefixTitle,
            ar.flux2Stream2SlotTitle,
            ar.flux2VaeTiledBpbTitle,
            ar.flux2DiffDiffusionTitle,
            ar.flux2ApplyInpaintBtn,
            ar.flux2MaskCoverageBadge(isArabic = true, maskedPct = 18, snapbackLocked = true),
        )
        for (s in arStrings) {
            assertTrue("Arabic FLUX.2 string must contain Arabic letters: '$s'", s.any { it in '\u0600'..'\u06FF' })
        }

        // LTR isolation around percentages and PSNR = ∞ in Arabic RTL badge
        val arBadge = ar.flux2MaskCoverageBadge(isArabic = true, maskedPct = 22, snapbackLocked = true)
        assertTrue("Arabic badge must isolate percentage LTR: $arBadge", arBadge.contains("\u206622%\u2069"))
        assertTrue("Arabic badge must isolate PSNR = ∞ LTR: $arBadge", arBadge.contains("\u2066PSNR = ∞\u2069"))
        assertTrue(en.flux2MaskCoverageBadge(isArabic = false, maskedPct = 22, snapbackLocked = true).contains("78% Snapback locked"))

        // Strict 3-Option Models UX invariant untouched
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)

        // Zero new Android permissions added (manifest untouched)
        val manifestSrc = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertFalse(manifestSrc.contains("READ_MEDIA_IMAGES"))
        assertFalse(manifestSrc.contains("READ_EXTERNAL_STORAGE"))
    }

    @Test
    fun flux2InpaintCanvasPlanner_matchesImageOrchestratorExactBucketDimensionsForArbitraryAndLowResSources() {
        // Arbitrary gallery photo sizes, chat JPEGs, and 512/672 generated images MUST all map to exact
        // ImageOrchestrator.dimensionsForAspectRatio(spec.aspectRatio) buckets so Engine q4_img_runtime.c
        // always receives cw == mw == dec_w and ch == mh == dec_h (no Q4_IMG_ERR_ARG).
        val sampleSizes = listOf(
            1000 to 750,   // non-bucket 4:3 gallery photo
            756 to 1008,   // non-bucket 3:4 portrait phone photo
            1440 to 810,   // non-bucket 16:9 screenshot
            720 to 1560,   // tall 9:16 portrait
            1500 to 1000,  // DSLR 3:2 landscape
            900 to 1350,   // DSLR 2:3 portrait
            512 to 512,    // 512px generated image
            672 to 672,    // 672px generated image
            1024 to 1024,  // 1024px generated image
        )
        for ((srcW, srcH) in sampleSizes) {
            val spec = Flux2InpaintCanvasPlanner.resolveTargetSpec(srcW, srcH)
            val (decW, decH) = ImageOrchestrator.dimensionsForAspectRatio(spec.aspectRatio)
            assertEquals("Target width must equal Engine dec_w for ${srcW}x${srcH}", decW, spec.targetWidth)
            assertEquals("Target height must equal Engine dec_h for ${srcW}x${srcH}", decH, spec.targetHeight)
            assertTrue("Target width must be multiple of 16", spec.targetWidth % 16 == 0)
            assertTrue("Target height must be multiple of 16", spec.targetHeight % 16 == 0)
        }
    }

    @Test
    fun flux2InpaintCanvasPlanner_stagesUserGalleryPhotoInCacheWithoutAiProvenanceXmp() {
        val cacheDir = tempFolder.newFolder("cache_root")
        val stagingDir = File(cacheDir, Flux2InpaintCanvasPlanner.STAGING_SUBDIR)
        // Minimal valid 1x1 PNG (no XMP / no trainedAlgorithmicMedia chunk)
        val rawMinimalPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53, 0xDE.toByte(),
            0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41, 0x54,
            0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(), 0x00, 0x00, 0x03, 0x01, 0x01, 0x00,
            0x18, 0xDD.toByte(), 0x8D.toByte(), 0xB0.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
            0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        val ref = Flux2InpaintCanvasPlanner.stageRawUserPhotoBytesToStagingDir(stagingDir, rawMinimalPng)
        assertNotNull("Expected valid staged ref", ref)
        assertTrue(Flux2InpaintCanvasPlanner.isStagedCanvasRef(ref!!))

        val stagedFile = Flux2InpaintCanvasPlanner.resolveStagedCanvasFileInDirs(cacheDir, ref)
        assertNotNull("Staged photo must resolve strictly inside cacheDir/image_staging", stagedFile)
        assertTrue(stagedFile!!.isFile)

        // Unedited gallery photo MUST NOT be stamped with trainedAlgorithmicMedia AI XMP!
        val prov = PngProvenanceWriter.verifyPngProvenance(stagedFile.readBytes())
        assertTrue("Staged bytes must be valid PNG", prov.validPng)
        assertFalse(
            "Unedited gallery photo MUST NOT have trainedAlgorithmicMedia AI stamp",
            prov.hasTrainedAlgorithmicMediaXmp,
        )

        // Path traversal refs must be rejected fail-closed
        assertFalse(Flux2InpaintCanvasPlanner.isStagedCanvasRef("flux2_staged:../escape.png"))
        assertNull(Flux2InpaintCanvasPlanner.resolveStagedCanvasFileInDirs(cacheDir, "flux2_staged:../escape.png"))
        assertFalse(Flux2InpaintCanvasPlanner.isStagedCanvasRef("regular_media.png"))
    }

    @Test
    fun imageOrchestrator_locksInpaintAspectRatioAgainstPromptDraftingOverride() {
        val spec = Flux2InpaintCanvasPlanner.resolveTargetSpec(1000, 750)
        assertEquals("4:3", spec.aspectRatio)
        val cfg = Flux2StudioConfig(
            snapbackBackgroundLock = true,
            canvasImagePath = "/cache/flux2_canvas.png",
            maskImagePath = "/cache/flux2_mask.png",
            denoiseStrength = 0.75f,
        )
        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            requiredMemMb = 2048L,
            includePromptDrafting = true,
            enableArabicTypographyHarmonizer = false,
            enableMingPromptEnhance = false,
            transparentRgba = false,
        )
        val llmStage = stages.filterIsInstance<AgentStage.LlmStage>().first()
        val t2iStage = stages.filterIsInstance<AgentStage.ImageT2iStage>().first()
        val bb = PipelineBlackboard(
            runId = 99L,
            userPrompt = "Replace jacket with wool coat",
            isIncognito = false,
            isArabicUi = false,
            aspectRatio = spec.aspectRatio,
            isPhotoEdit = true,
            referenceImagePath = "/cache/flux2_canvas.png",
        ).apply {
            extras["flux2StudioConfig"] = cfg
        }
        // Simulate Qwen4 prompt drafter attempting to change aspect_ratio to 1:1
        val directive = llmStage.onComplete(
            bb,
            """```json
{"tool":"edit_image","prompt":"Wool coat in warm light","aspect_ratio":"1:1"}
```""",
        )
        assertEquals("4:3", bb.aspectRatio)
        assertEquals(com.harmony.qwen4.engine.StageDirective.Continue, directive)

        val jobs = t2iStage.slotsProvider(bb)
        assertEquals(1, jobs.size)
        assertEquals(spec.targetWidth, jobs.first().width)
        assertEquals(spec.targetHeight, jobs.first().height)
    }

    @Test
    fun flux2InpaintCanvasPlanner_adapts1024MaskTo512ClampedSlotPreservingBinarySnapbackLock() {
        // Simulates 8 GB Path-A-Strict or SERENO thermal clamping shrinking a 1024x1024 inpaint job to 512x512
        val stroke = Flux2BrushStroke(
            points = listOf(Flux2BrushPoint(0.50f, 0.50f)),
            radiusNorm = 0.14f,
            isEraser = false,
        )
        val mask1024 = Flux2MaskRasterizer.rasterizeMaskBytes(1024, 1024, listOf(stroke))
        val mask512 = Flux2InpaintCanvasPlanner.resampleBinaryMaskNearest(mask1024, 1024, 1024, 512, 512)
        assertEquals(512 * 512, mask512.size)

        // Every pixel MUST remain strictly binary {0, 255} (no gray bleed onto locked background!)
        for (b in mask512) {
            val v = b.toInt() and 0xFF
            assertTrue("Resampled mask must stay strictly binary 0/255, got $v", v == 0 || v == 255)
        }
        assertEquals(255, mask512[256 * 512 + 256].toInt() and 0xFF)
        assertEquals(0, mask512[0].toInt() and 0xFF)
        assertEquals(0, mask512[511].toInt() and 0xFF)
        assertEquals(0, mask512[511 * 512 + 511].toInt() and 0xFF)

        // Verify Snapback lock at clamped 512x512 maintains bit-exact PSNR = +inf on all background pixels
        val orig512 = ByteArray(512 * 512 * 3) { i -> ((i * 29 + 7) and 0xFF).toByte() }
        val edit512 = ByteArray(512 * 512 * 3) { i -> (((orig512[i].toInt() and 0xFF) + 77) and 0xFF).toByte() }
        val locked512 = Flux2SnapbackCompositor.applySnapbackLockRgb(orig512, edit512, mask512, 512, 512, featherPx = 4)
        val metrics = Flux2SnapbackCompositor.verifyBackgroundLockRgb(orig512, locked512, mask512)
        assertTrue("Clamped 512x512 Snapback background must stay bit-exact: $metrics", metrics.isBitExact)
        assertEquals(0, metrics.maxAbsDiff)
        assertEquals(Double.POSITIVE_INFINITY, metrics.psnrDb, 0.0)
    }

    @Test
    fun flux2InpaintCanvasPlanner_ihdrDimensionParserAndExactSlotNoOp() {
        // Synthesize minimal 24-byte PNG headers with exact 512x512 IHDR dimensions
        fun makePngHeader(w: Int, h: Int): ByteArray = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            ((w ushr 24) and 0xFF).toByte(), ((w ushr 16) and 0xFF).toByte(),
            ((w ushr 8) and 0xFF).toByte(), (w and 0xFF).toByte(),
            ((h ushr 24) and 0xFF).toByte(), ((h ushr 16) and 0xFF).toByte(),
            ((h ushr 8) and 0xFF).toByte(), (h and 0xFF).toByte(),
        )
        val dir = tempFolder.newFolder("ihdr_check")
        val canvas512 = File(dir, "c512.png").apply { writeBytes(makePngHeader(512, 512)) }
        val mask512 = File(dir, "m512.png").apply { writeBytes(makePngHeader(512, 512)) }
        val jpegFile = File(dir, "photo.jpg").apply { writeBytes(ByteArray(32) { 0xFF.toByte() }) }

        assertEquals(512 to 512, Flux2InpaintCanvasPlanner.readPngIhdrDimensions(canvas512))
        assertNull("Non-PNG JPEG header must return null", Flux2InpaintCanvasPlanner.readPngIhdrDimensions(jpegFile))

        val cfg = Flux2StudioConfig(
            canvasImagePath = canvas512.absolutePath,
            maskImagePath = mask512.absolutePath,
            denoiseStrength = 0.75f,
        )
        val temps = mutableListOf<File>()
        val adapted = Flux2InpaintCanvasPlanner.adaptCanvasAndMaskToSlotDimensions(
            config = cfg,
            slotWidth = 512,
            slotHeight = 512,
            tempDir = dir,
            onCreatedTempFile = { temps += it },
        )
        assertEquals("Matching 512x512 PNGs must be a zero-copy no-op", cfg, adapted)
        assertTrue("No temp files should be created when dimensions already match", temps.isEmpty())
    }
}
