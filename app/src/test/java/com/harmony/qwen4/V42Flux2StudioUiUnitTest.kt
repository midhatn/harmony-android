// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.PngProvenanceWriter
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.ImageDitCacheMode
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.StageDirective
import com.harmony.qwen4.image.Flux2BrushPoint
import com.harmony.qwen4.image.Flux2BrushStroke
import com.harmony.qwen4.image.Flux2CenterCropRect
import com.harmony.qwen4.image.Flux2InpaintCanvasPlanner
import com.harmony.qwen4.image.Flux2MaskRasterizer
import com.harmony.qwen4.image.Flux2SnapbackCompositor
import com.harmony.qwen4.image.Flux2StudioConfig
import kotlin.math.roundToInt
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

        // LTR isolation around percentages in Arabic RTL badge & zero consumer PSNR/FLUX.2 jargon (B31)
        val arBadge = ar.flux2MaskCoverageBadge(isArabic = true, maskedPct = 22, snapbackLocked = true)
        assertTrue("Arabic badge must isolate percentage LTR: $arBadge", arBadge.contains("\u206622%\u2069"))
        assertTrue("Arabic badge must isolate unchanged percentage LTR: $arBadge", arBadge.contains("\u206678%\u2069"))
        assertFalse("Consumer badge must not expose PSNR jargon: $arBadge", arBadge.contains("PSNR"))
        assertTrue(en.flux2MaskCoverageBadge(isArabic = false, maskedPct = 22, snapbackLocked = true).contains("78% unchanged"))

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

    @Test
    fun issue225_bug1_centerCropRectMatchesContentScaleCropWithoutAnisotropicStretch() {
        // 1) Exact same aspect ratio (16:9 -> 16:9): full source rect, zero crop
        assertEquals(
            Flux2CenterCropRect(left = 0, top = 0, width = 1600, height = 900),
            Flux2InpaintCanvasPlanner.computeCenterCropRect(1600, 900, 1280, 720),
        )
        // 2) Wide panorama (2000x1000, 2:1) into 1:1 (1024x1024): horizontal center-crop -> 1000x1000
        val wideCrop = Flux2InpaintCanvasPlanner.computeCenterCropRect(2000, 1000, 1024, 1024)
        assertEquals(Flux2CenterCropRect(left = 500, top = 0, width = 1000, height = 1000), wideCrop)
        assertEquals(1.0f, wideCrop.width.toFloat() / wideCrop.height.toFloat(), 0.002f)

        // 3) Tall phone photo (720x1560) into 9:16 (720x1280): vertical center-crop -> 720x1280
        val tallCrop = Flux2InpaintCanvasPlanner.computeCenterCropRect(720, 1560, 720, 1280)
        assertEquals(Flux2CenterCropRect(left = 0, top = 140, width = 720, height = 1280), tallCrop)
        assertEquals(720f / 1280f, tallCrop.width.toFloat() / tallCrop.height.toFloat(), 0.002f)

        // Verify EXIF orientation + RGBA-preserving center-crop + BoxWithConstraints preview wiring in source
        val vmSrc = ViewModelTestSourceHelper.readCombinedViewModelSourceFromCwd()
        assertTrue(vmSrc.contains("MediaEncoder.readExifOrientationFromUri("))
        assertTrue(vmSrc.contains("MediaEncoder.applyExifOrientation("))

        val studioSrc = resolveAppFile("src/main/java/com/harmony/qwen4/image/Flux2StudioControls.kt").readText()
        assertTrue(studioSrc.contains("computeCenterCropRect("))
        assertFalse(
            "stageCanvasAsExactPng must preserve transparent RGBA cutouts instead of painting solid Color.WHITE",
            studioSrc.contains("canvas.drawColor(Color.WHITE)"),
        )

        val sheetSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/Flux2InpaintEditorSheet.kt").readText()
        assertTrue(sheetSrc.contains("BoxWithConstraints("))
        assertTrue(sheetSrc.contains("ContentScale.Crop"))
        assertFalse("Preview must never use ContentScale.FillBounds", sheetSrc.contains("ContentScale.FillBounds"))
    }

    @Test
    fun issue225_bug2_snapbackFullLumaAlphaNoDoubleFeatherHaloAndNativeClosedFirst() {
        // Full luma x alpha parity with native q4_img_inpaint_snapback.c (not red-channel-only!)
        assertEquals(255, Flux2SnapbackCompositor.computeMaskGrayLumaAlpha(0xFFFFFFFF.toInt()))
        assertEquals(0, Flux2SnapbackCompositor.computeMaskGrayLumaAlpha(0xFF000000.toInt()))
        assertEquals(77, Flux2SnapbackCompositor.computeMaskGrayLumaAlpha(0xFFFF0000.toInt()))
        assertEquals(149, Flux2SnapbackCompositor.computeMaskGrayLumaAlpha(0xFF00FF00.toInt()))
        assertEquals(29, Flux2SnapbackCompositor.computeMaskGrayLumaAlpha(0xFF0000FF.toInt()))
        assertEquals(0, Flux2SnapbackCompositor.computeMaskGrayLumaAlpha(0x00FFFFFF))
        assertEquals(128, Flux2SnapbackCompositor.computeMaskGrayLumaAlpha(0x80FFFFFF.toInt()))
        assertEquals(128, Flux2SnapbackCompositor.computeMaskGrayLumaAlpha(0xFF808080.toInt()))

        // Simulate native engine output that ALREADY applied smooth inward feathering at boundary pixels.
        // Kotlin defense-in-depth MUST run with featherPx = 0 so interior feathered pixels are preserved 1:1
        // (zero alpha -> alpha^2 halo darkening) while mask==0 remains bit-exact PSNR = +inf!
        val w = 16
        val h = 16
        val orig = ByteArray(w * h * 3) { 20.toByte() }
        val nativeFeatheredEdit = ByteArray(w * h * 3) { 200.toByte() }
        val mask = ByteArray(w * h)
        for (y in 4 until 12) {
            for (x in 4 until 12) {
                mask[y * w + x] = 255.toByte()
            }
        }
        // Boundary pixel (4,4) was already pre-blended to alpha=0.5 (110) by native engine
        val edgeIdx = 4 * w + 4
        nativeFeatheredEdit[edgeIdx * 3] = 110.toByte()
        nativeFeatheredEdit[edgeIdx * 3 + 1] = 110.toByte()
        nativeFeatheredEdit[edgeIdx * 3 + 2] = 110.toByte()

        val hardLocked = Flux2SnapbackCompositor.applySnapbackLockRgb(
            originalRgb = orig,
            editedRgb = nativeFeatheredEdit,
            maskGray = mask,
            width = w,
            height = h,
            featherPx = 0,
        )
        val metrics = Flux2SnapbackCompositor.verifyBackgroundLockRgb(orig, hardLocked, mask)
        assertTrue("Background must remain bit-exact PSNR=+inf", metrics.isBitExact)
        assertEquals(Double.POSITIVE_INFINITY, metrics.psnrDb, 0.0)
        // Native pre-feathered boundary pixel MUST NOT be re-feathered (stays exact 110, NOT squared toward 20!)
        assertEquals(110, hardLocked[edgeIdx * 3].toInt() and 0xFF)
        assertEquals(110, hardLocked[edgeIdx * 3 + 1].toInt() and 0xFF)
        assertEquals(110, hardLocked[edgeIdx * 3 + 2].toInt() and 0xFF)

        // Verify HarmonyImageService closes native session BEFORE Snapback lock, passes featherPx = 0, and checks snapbackOk!
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyImageService.kt").readText()
        val closeIdx = svcSrc.indexOf("closeNativeIfOpened()")
        val snapIdx = svcSrc.indexOf("Flux2SnapbackCompositor.applySnapbackLockToPngFile(")
        assertTrue("closeNativeIfOpened() must exist before Snapback compositing", closeIdx in 1 until snapIdx)
        val snapSnippet = svcSrc.substring(snapIdx, (snapIdx + 550).coerceAtMost(svcSrc.length))
        assertTrue("HarmonyImageService must call applySnapbackLockToPngFile with featherPx = 0", snapSnippet.contains("featherPx = 0"))
        assertTrue("HarmonyImageService must gate okSlot on snapbackOk", svcSrc.contains("val okSlot = hasOutput && snapbackOk &&"))
    }

    @Test
    fun issue225_bug3_downstreamArabicBlendAndSelfHealStripInitialInpaintMaskAndCanvas() {
        val initialCfg = Flux2StudioConfig(
            snapbackBackgroundLock = true,
            canvasImagePath = "/cache/original_unedited_canvas.png",
            maskImagePath = "/cache/original_brush_mask.png",
            denoiseStrength = 0.72f,
            diffDiffusion = true,
            maskFeatherPx = 16,
            facefixEnabled = true,
            facefixDenoise = 0.40f,
            stream2SlotEnabled = true,
            vaeTiledBpbEnabled = true,
            vaeTilePx = 256,
        )
        val stripped = initialCfg.stripInpaintCanvasAndMask()
        assertFalse(stripped.hasInpaintMask)
        assertEquals("", stripped.canvasImagePath)
        assertEquals("", stripped.maskImagePath)
        assertEquals(0.0f, stripped.denoiseStrength, 0.0f)
        assertFalse(stripped.diffDiffusion)
        assertEquals(0, stripped.maskFeatherPx)
        // Device runtime flags stay preserved
        assertTrue(stripped.facefixEnabled)
        assertEquals(0.40f, stripped.facefixDenoise, 0.001f)
        assertTrue(stripped.stream2SlotEnabled)
        assertTrue(stripped.vaeTiledBpbEnabled)
        assertEquals(256, stripped.vaeTilePx)

        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            requiredMemMb = 2048L,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = false,
            enableMingPromptEnhance = false,
            transparentRgba = false,
            canRunFlux2Blend = { true },
        )
        val criticStage = stages.filterIsInstance<AgentStage.LlmStage>()
            .first { it.stageId == "vit_anatomy_critic" }
        val renderedSlot1Path = "/cache/slot_1_edited.png"

        // Case A: arabic_scene_blend inserted by vit_anatomy_critic MUST strip initial canvas/mask
        val bbAr = PipelineBlackboard(
            runId = 2251L,
            userPrompt = "Add an Arabic sign reading \"مرحبا\" on the storefront",
            isIncognito = false,
            isArabicUi = false,
            aspectRatio = "1:1",
            isPhotoEdit = true,
            referenceImagePath = "/cache/original_unedited_canvas.png",
        ).apply {
            expectedArabicText = "مرحبا"
            extras["flux2StudioConfig"] = initialCfg
            extras["vitCriticAttachmentCount"] = 1
            renderedSlots["slot_1"] = ImageRenderSlotResult("slot_1", success = true, outPngPath = renderedSlot1Path)
        }
        val arDir = criticStage.onComplete(
            bbAr,
            """{"safety_ok":true,"arabic_text_ok":false,"anatomy_ok":true,"fix_mode":"arabic_flux_blend","sign_surface":"neon_3d","defect_summary":"garbled sign"}""",
        )
        assertTrue("Expected InsertAllNext with arabic_scene_blend", arDir is StageDirective.InsertAllNext)
        val blendStage = (arDir as StageDirective.InsertAllNext).stages
            .filterIsInstance<AgentStage.ImageEditStage>()
            .first { it.stageId == "arabic_scene_blend" }
        val blendJob = blendStage.jobProvider(bbAr)
        assertEquals(renderedSlot1Path, blendJob.refImagePath)
        val blendCfg = blendJob.flux2StudioConfig
        assertNotNull("Downstream arabic_scene_blend must carry explicit non-null stripped config", blendCfg)
        assertFalse("arabic_scene_blend MUST strip initial inpaint mask", blendCfg!!.hasInpaintMask)
        assertEquals("", blendCfg.canvasImagePath)
        assertEquals("", blendCfg.maskImagePath)
        assertTrue("Device stream2Slot flag stays preserved", blendCfg.stream2SlotEnabled)

        // Case B: self_heal_surgical_edit (FIX_MODE_EDIT) MUST strip initial canvas/mask
        val bbHeal = PipelineBlackboard(
            runId = 2252L,
            userPrompt = "Replace jacket with wool coat",
            isIncognito = false,
            isArabicUi = false,
            aspectRatio = "1:1",
            isPhotoEdit = true,
            referenceImagePath = "/cache/original_unedited_canvas.png",
        ).apply {
            extras["flux2StudioConfig"] = initialCfg
            extras["vitCriticAttachmentCount"] = 1
            renderedSlots["slot_1"] = ImageRenderSlotResult("slot_1", success = true, outPngPath = renderedSlot1Path)
        }
        val healDir = criticStage.onComplete(
            bbHeal,
            """{"safety_ok":true,"arabic_text_ok":true,"anatomy_ok":false,"fix_mode":"edit","defect_summary":"minor cuff seam","retry_prompt":"Fix wool coat cuff seam cleanly"}""",
        )
        assertTrue("Expected InsertAllNext with self_heal_surgical_edit", healDir is StageDirective.InsertAllNext)
        val healStage = (healDir as StageDirective.InsertAllNext).stages
            .filterIsInstance<AgentStage.ImageEditStage>()
            .first { it.stageId == "self_heal_surgical_edit" }
        val healJob = healStage.jobProvider(bbHeal)
        assertEquals(renderedSlot1Path, healJob.refImagePath)
        val healCfg = healJob.flux2StudioConfig
        assertNotNull("Downstream self_heal_surgical_edit must carry explicit non-null stripped config", healCfg)
        assertFalse("self_heal_surgical_edit MUST strip initial inpaint mask", healCfg!!.hasInpaintMask)
        assertEquals("", healCfg.canvasImagePath)
        assertEquals("", healCfg.maskImagePath)
    }

    @Test
    fun issue225_bug4_smallMaskUnderHalfPercentEnablesApplyAndFormatsSubOnePercentBadges() {
        // Tiny localized edit stroke (radiusNorm = 0.015f on 128x128 -> ~0.07% coverage, rounds to 0%)
        val tinyStroke = Flux2BrushStroke(
            points = listOf(Flux2BrushPoint(0.50f, 0.50f)),
            radiusNorm = 0.015f,
            isEraser = false,
        )
        val mask = Flux2MaskRasterizer.rasterizeMaskBytes(128, 128, listOf(tinyStroke))
        val covPct = (Flux2MaskRasterizer.computeMaskedCoverageFraction(mask) * 100f).roundToInt()
        assertEquals("Tiny localized stroke should round to 0%", 0, covPct)
        assertTrue("hasPaintedPixels must be TRUE for non-empty tiny mask", Flux2MaskRasterizer.hasPaintedPixels(mask))

        val enTiny = EnglishStrings.imageGen.flux2MaskCoverageBadge(
            isArabic = false,
            maskedPct = covPct,
            snapbackLocked = true,
            hasPaintedPixels = true,
        )
        assertTrue("EN tiny mask badge must display <1%, got: $enTiny", enTiny.contains("<1%"))
        assertTrue("EN tiny mask badge must display >99% locked, got: $enTiny", enTiny.contains(">99%"))

        val arTiny = ArabicStrings.imageGen.flux2MaskCoverageBadge(
            isArabic = true,
            maskedPct = covPct,
            snapbackLocked = true,
            hasPaintedPixels = true,
        )
        assertTrue("AR tiny mask badge must LTR-isolate <1%, got: $arTiny", arTiny.contains("\u2066<1%\u2069"))
        assertTrue("AR tiny mask badge must LTR-isolate >99%, got: $arTiny", arTiny.contains("\u2066>99%\u2069"))

        // Truly empty mask (hasPaintedPixels = false) still displays 0%
        val enEmpty = EnglishStrings.imageGen.flux2MaskCoverageBadge(
            isArabic = false,
            maskedPct = 0,
            snapbackLocked = true,
            hasPaintedPixels = false,
        )
        assertTrue("Empty mask must display 0%, got: $enEmpty", enEmpty.startsWith("0%"))
    }

    @Test
    fun issue225_bug5_eraserUsesOffscreenLayerWithBlendModeClearAndNoCyanOverlay() {
        val sheetSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/Flux2InpaintEditorSheet.kt").readText()
        assertTrue(sheetSrc.contains("CompositingStrategy.Offscreen"))
        assertTrue(sheetSrc.contains("BlendMode.Clear"))
        assertFalse("Eraser must not paint translucent cyan over the photo", sheetSrc.contains("0xFF00BCD4"))
    }

    @Test
    fun issue225_bug6_streamingRawPhotoSaveAvoidsBase64OomAndAiXmpAndSheetCleansUpResources() {
        val filesDir = tempFolder.newFolder("media_files")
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
        val srcFile = File(tempFolder.root, "picked_photo.png").apply { writeBytes(rawMinimalPng) }
        val savedName1 = MediaCache.saveRawUserImageFileToDirs(filesDir, srcFile, extension = "png")
        val savedName2 = MediaCache.saveRawUserImageFileToDirs(filesDir, srcFile, extension = "png")
        assertNotNull(savedName1)
        assertEquals("Content-addressed SHA-256 save must deduplicate cleanly", savedName1, savedName2)
        assertTrue(savedName1!!.endsWith(".png"))
        val savedFile = File(File(filesDir, "media"), savedName1)
        assertTrue(savedFile.isFile)
        assertTrue(savedFile.readBytes().contentEquals(rawMinimalPng))
        val prov = PngProvenanceWriter.verifyPngProvenance(savedFile.readBytes())
        assertTrue(prov.validPng)
        assertFalse("Streaming raw user photo save must NOT stamp trainedAlgorithmicMedia AI XMP", prov.hasTrainedAlgorithmicMediaXmp)

        // Verify sheet cancellation rethrow, bitmap recycle via DisposableEffect, and IO-thread temp cleanup
        val sheetSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/Flux2InpaintEditorSheet.kt").readText()
        assertTrue(sheetSrc.contains("catch (ce: CancellationException)"))
        assertTrue(sheetSrc.contains("DisposableEffect(sourceBitmap)"))
        assertTrue(sheetSrc.contains("CoroutineScope(Dispatchers.IO).launch"))

        // Verify ViewModel uses streaming raw file save + cleans up staged temp files on early exits
        val vmSrc = ViewModelTestSourceHelper.readCombinedViewModelSourceFromCwd()
        assertTrue(vmSrc.contains("MediaCache.saveRawUserImageFileToDisk("))
        assertTrue(vmSrc.contains("fun cleanupStagedFlux2TempFiles("))
    }
}
