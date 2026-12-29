// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.ImageDitCacheMode
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.image.Flux2BrushPoint
import com.harmony.qwen4.image.Flux2BrushStroke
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
}
