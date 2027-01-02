// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.SignQuad
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.image.ArabicPromptTypographyParser
import com.harmony.qwen4.image.ArabicTypographyHarmonizer
import com.harmony.qwen4.image.ArabicTypographyPreset
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ArabicTypographyHarmonizerUnitTest {

    @Test
    fun extractsArabicTextAndEasternWesternNumeralsAndPreservesEnglishUntouched() {
        // 1. Mixed bilingual Riyadh highway sign ("King Fahd Rd" + "طريق الملك فهد")
        val mixedPrompt = "Photorealistic blue Riyadh highway sign reading \"طريق الملك فهد\" above \"King Fahd Rd\" at sunset"
        val mixedPlan = ArabicPromptTypographyParser.parseAndRewrite(mixedPrompt)
        assertTrue(mixedPlan.hasRequestedArabicText)
        assertEquals("طريق الملك فهد", mixedPlan.requestedArabicText)
        assertEquals(listOf("King Fahd Rd"), mixedPlan.preservedEnglishTexts)
        assertEquals(ArabicTypographyPreset.HIGHWAY_SIGN, mixedPlan.inferredPreset)
        assertTrue("English text MUST be preserved verbatim", mixedPlan.diffusionPrompt.contains("\"King Fahd Rd\""))
        assertFalse("Raw Arabic lettering MUST be stripped from Stage-1 diffusion pass", mixedPlan.diffusionPrompt.contains("طريق الملك فهد"))
        assertTrue(mixedPlan.diffusionPrompt.contains("blank", ignoreCase = true))

        // 2. Saudi wooden café sign with Arabic text
        val cafePlan = ArabicPromptTypographyParser.parseAndRewrite("Warm wooden cafe sign saying \"قهوة عربية\" with golden lantern lighting")
        assertTrue(cafePlan.hasRequestedArabicText)
        assertEquals("قهوة عربية", cafePlan.requestedArabicText)
        assertEquals(ArabicTypographyPreset.WOOD_CAFE, cafePlan.inferredPreset)
        assertFalse(cafePlan.diffusionPrompt.contains("قهوة عربية"))

        // 3. Arabic text + Eastern Arabic numerals (٢٠٢٦)
        val numPlan = ArabicPromptTypographyParser.parseAndRewrite("Modern event poster titled \"هارموني ٢٠٢٦\" in Riyadh")
        assertTrue(numPlan.hasRequestedArabicText)
        assertEquals("هارموني ٢٠٢٦", numPlan.requestedArabicText)
        assertEquals(ArabicTypographyPreset.MODERN_POSTER, numPlan.inferredPreset)

        // 4. Arabic directive ("مكتوب عليه ...") preserves natural prepositional phrases like "في الرياض" (#116)
        val arDirPlan = ArabicPromptTypographyParser.parseAndRewrite("لوحة طريق زرقاء مكتوب عليه طريق الملك فهد في الرياض")
        assertTrue(arDirPlan.hasRequestedArabicText)
        assertEquals("طريق الملك فهد في الرياض", arDirPlan.requestedArabicText)
        assertEquals(ArabicTypographyPreset.HIGHWAY_SIGN, arDirPlan.inferredPreset)

        // 5. Unquoted English directive ("sign reading ...")
        val enDirPlan = ArabicPromptTypographyParser.parseAndRewrite("Photo of a street sign reading مخرج 14 at sunset")
        assertTrue(enDirPlan.hasRequestedArabicText)
        assertEquals("مخرج 14", enDirPlan.requestedArabicText)
    }

    @Test
    fun leavesNonArabicTextPrompts100PercentUntouched() {
        val enOnly = "Photorealistic golden-hour camel caravan crossing Riyadh dunes, 35mm film"
        val planEn = ArabicPromptTypographyParser.parseAndRewrite(enOnly)
        assertFalse(planEn.hasRequestedArabicText)
        assertEquals(enOnly, planEn.diffusionPrompt)

        val arSceneNoText = "صورة واقعية لفنجان قهوة عربية على طاولة خشبية وقت الغروب"
        val planArScene = ArabicPromptTypographyParser.parseAndRewrite(arSceneNoText)
        assertFalse("Arabic scene descriptions with NO lettering directive must stay untouched", planArScene.hasRequestedArabicText)
        assertEquals(arSceneNoText, planArScene.diffusionPrompt)
    }

    @Test
    fun contrastAwareInkSelectionAdaptsToBlueHighwayDarkWoodAndLightPaper() {
        val w = 64
        val h = 64
        val quad = SignQuad(8f, 8f, 56f, 8f, 56f, 56f, 8f, 56f)

        // Blue highway sign -> crisp white ink with WCAG >= 4.5:1
        val bluePixels = IntArray(w * h) { 0xFF0A4D8C.toInt() }
        val blueLight = ArabicTypographyHarmonizer.sampleSurfaceLightingModel(bluePixels, w, h, quad)
        val blueInk = ArabicTypographyHarmonizer.selectContrastAwareInk(blueLight, ArabicTypographyPreset.HIGHWAY_SIGN)
        assertTrue(blueInk.contrastRatio >= 4.5f)
        assertTrue(ArabicTextOverlayCompositor.relativeLuminance(blueInk.inkArgb) > 0.80f)

        // Dark warm wooden café sign -> warm ivory ink with WCAG >= 4.5:1
        val woodPixels = IntArray(w * h) { 0xFF3A2416.toInt() }
        val woodLight = ArabicTypographyHarmonizer.sampleSurfaceLightingModel(woodPixels, w, h, quad)
        val woodInk = ArabicTypographyHarmonizer.selectContrastAwareInk(woodLight, ArabicTypographyPreset.WOOD_CAFE)
        assertTrue(woodInk.contrastRatio >= 4.5f)
        assertTrue(ArabicTextOverlayCompositor.relativeLuminance(woodInk.inkArgb) > 0.75f)
        assertTrue("Wood café lighting should register positive warmth", woodLight.colorTempWarmth > 0f)

        // Light beige paper -> dark charcoal/espresso ink with WCAG >= 4.5:1
        val beigePixels = IntArray(w * h) { 0xFFF2E9DC.toInt() }
        val beigeLight = ArabicTypographyHarmonizer.sampleSurfaceLightingModel(beigePixels, w, h, quad)
        val beigeInk = ArabicTypographyHarmonizer.selectContrastAwareInk(beigeLight, ArabicTypographyPreset.CLASSIC_NASKH)
        assertTrue(beigeInk.contrastRatio >= 4.5f)
        assertTrue(ArabicTextOverlayCompositor.relativeLuminance(beigeInk.inkArgb) < 0.15f)
    }

    @Test
    fun surfaceLightingModulationRespondsToDirectionalGradientAndWarmth() {
        val w = 64
        val h = 64
        // Top brighter warm surface -> bottom darker shadow surface
        val gradPixels = IntArray(w * h) { idx ->
            val y = idx / w
            if (y < h / 2) 0xFF8C5A34.toInt() else 0xFF2E1C10.toInt()
        }
        val quad = SignQuad(4f, 4f, 60f, 4f, 60f, 60f, 4f, 60f)
        val lighting = ArabicTypographyHarmonizer.sampleSurfaceLightingModel(gradPixels, w, h, quad)
        val baseInk = 0xFFE6E6E6.toInt()

        val topPixel = ArabicTypographyHarmonizer.modulateInkPixelForSurface(
            inkArgb = baseInk,
            alpha = 255,
            u = 0.5f,
            v = 0.05f,
            surfacePixelArgb = 0xFF8C5A34.toInt(),
            lighting = lighting,
            x = 20,
            y = 10,
        )
        val botPixel = ArabicTypographyHarmonizer.modulateInkPixelForSurface(
            inkArgb = baseInk,
            alpha = 255,
            u = 0.5f,
            v = 0.95f,
            surfacePixelArgb = 0xFF2E1C10.toInt(),
            lighting = lighting,
            x = 20,
            y = 54,
        )
        assertEquals(0xFF, (topPixel ushr 24) and 0xFF)
        assertTrue(
            "Upper lit surface glyph pixel must be brighter than lower shadowed pixel",
            ArabicTextOverlayCompositor.relativeLuminance(topPixel) > ArabicTextOverlayCompositor.relativeLuminance(botPixel),
        )
        // Zero alpha stays transparent
        assertEquals(
            0,
            ArabicTypographyHarmonizer.modulateInkPixelForSurface(baseInk, 0, 0.5f, 0.5f, 0xFF000000.toInt(), lighting, 1, 1),
        )
    }

    @Test
    fun dominantPlanarSurfaceDetectionAndQuadBoundsClamping() {
        val w = 120
        val h = 120
        // Noisy background with a clean solid blue highway sign panel at x=[20..100], y=[16..52]
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x in 20..100 && y in 16..52) {
                0xFF0B4F8A.toInt()
            } else {
                val n = ((x * 73 + y * 137) and 0xFF)
                (0xFF shl 24) or (n shl 16) or (((n * 3) and 0xFF) shl 8) or ((n * 7) and 0xFF)
            }
        }
        val detected = ArabicTypographyHarmonizer.detectDominantPlanarQuad(pixels, w, h, ArabicTypographyPreset.HIGHWAY_SIGN)
        assertTrue(detected.isStrictlyConvex())
        assertTrue(detected.x0 >= 4f && detected.x1 <= w - 4f)
        assertTrue(detected.y0 >= 4f && detected.y2 <= h - 4f)
        // Center of detected quad should land inside the clean upper highway sign zone
        val centerY = (detected.y0 + detected.y2) * 0.5f
        assertTrue("Expected detected panel centerY in upper half, got $centerY", centerY < h * 0.55f)

        // Out-of-bounds / NaN / extreme drag shift clamps strictly inside image bounds
        val oob = SignQuad(-120f, -50f, 1500f, -20f, 1400f, 1300f, -10f, 1200f)
        val clamped = ArabicTypographyHarmonizer.clampQuadToBounds(oob, 1024, 1024, marginPx = 8f)
        assertTrue(clamped.x0 >= 8f && clamped.x1 <= 1016f)
        assertTrue(clamped.y0 >= 8f && clamped.y2 <= 1016f)

        val shifted = ArabicTypographyHarmonizer.shiftQuadByOffset(
            quad = SignQuad(200f, 200f, 800f, 200f, 800f, 400f, 200f, 400f),
            dxNorm = 0.45f,
            dyNorm = -0.45f,
            imageWidth = 1024,
            imageHeight = 1024,
            marginPx = 8f,
        )
        assertTrue(shifted.x0 >= 8f && shifted.x1 <= 1016f)
        assertTrue(shifted.y0 >= 8f && shifted.y2 <= 1016f)
    }

    @Test
    fun waraqaOcrRelightGuardRevertsToHarfBuzzWhenDiffusionAltersEvenOneLetter() = runBlocking<Unit> {
        val harfBuzzPng = "HARFBUZZ_EXACT_ARABIC_PNG".toByteArray()
        val relitGoodPng = "RELIT_EXACT_ARABIC_PNG".toByteArray()
        val relitGarbledPng = "RELIT_GARBLED_ARABIC_PNG".toByteArray()

        // Exact match (including Eastern vs Western year normalization & diacritics) -> CER == 0.0 -> accepted
        assertEquals(0.0f, ArabicTypographyHarmonizer.computeNormalizedArabicCer("طريق الملك فهد", "طريق الملك فهد"), 0.0001f)
        assertEquals(0.0f, ArabicTypographyHarmonizer.computeNormalizedArabicCer("هارموني ٢٠٢٦", "هارموني 2026"), 0.0001f)

        val acceptDecision = ArabicTypographyHarmonizer.evaluateOcrRelightGuard(
            expectedArabic = "طريق الملك فهد",
            ocrObservedText = "طريق الملك فهد\nKing Fahd Rd",
            relightPngBytes = relitGoodPng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertTrue(acceptDecision.accepted)
        assertFalse(acceptDecision.fellBackToHarfBuzz)
        assertEquals(0.0f, acceptDecision.cer, 0.0001f)
        assertArrayEquals(relitGoodPng, acceptDecision.finalPngBytes)

        // Simulated diffusion altering 1 character ("طريق الملك فهذ") -> CER > 0 -> MUST revert to HarfBuzz!
        val revertDecision = ArabicTypographyHarmonizer.evaluateOcrRelightGuard(
            expectedArabic = "طريق الملك فهد",
            ocrObservedText = "طريق الملك فهذ",
            relightPngBytes = relitGarbledPng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertFalse(revertDecision.accepted)
        assertTrue(revertDecision.fellBackToHarfBuzz)
        assertTrue(revertDecision.cer > 0.0f)
        assertArrayEquals(harfBuzzPng, revertDecision.finalPngBytes)

        // Pipeline integration check: Stage-1 blank-surface prompt + automatic HarfBuzz pass + Waraqa OCR revert
        var capturedRenderPrompt = ""
        var currentPng = "BLANK_SIGN_STAGE1".toByteArray()
        var compositeCalled = false
        val fakeExecutor = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(0, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean) = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String) = true
            override suspend fun resumeEngine(isIncognito: Boolean) = true
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String =
                """{"safety_ok":true,"anatomy_ok":true,"arabic_text_ok":true,"prompt_match":0.95}"""

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> {
                capturedRenderPrompt = jobs.first().prompt
                return listOf(
                    ImageRenderSlotResult(
                        jobs.first().slotId,
                        success = true,
                        savedMediaRef = "ar_sign.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    ),
                )
            }
        }

        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 12,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            compositeArabicText = { _, target ->
                assertEquals("طريق الملك فهد", target)
                compositeCalled = true
                currentPng = harfBuzzPng.copyOf()
                true
            },
        )
        val bb = PipelineBlackboard(
            runId = 456L,
            userPrompt = "Blue highway sign reading \"طريق الملك فهد\" above \"King Fahd Rd\"",
            isIncognito = false,
            isArabicUi = false,
        )
        val res = HardwareLeaseScheduler(fakeExecutor).run(stages, bb)
        assertTrue(res.success)
        assertTrue("Stage-1 prompt must instruct clean blank space", capturedRenderPrompt.contains("blank", ignoreCase = true))
        assertTrue("Stage-1 prompt must preserve English text", capturedRenderPrompt.contains("\"King Fahd Rd\""))
        assertFalse("Stage-1 prompt must omit raw Arabic text", capturedRenderPrompt.contains("طريق الملك فهد"))
        assertTrue("HarfBuzz harmonizer stage must run automatically after Stage-1 blank render", compositeCalled)
        assertArrayEquals(harfBuzzPng, currentPng)
    }

    @Test
    fun bilingualEnAndArStringsAndUiWiringComplete() {
        val en = EnglishStrings.imageGen
        val ar = ArabicStrings.imageGen
        val pairs = listOf(
            en.arabicTypographyToggleTitle to ar.arabicTypographyToggleTitle,
            en.arabicTypographyToggleSubtitle to ar.arabicTypographyToggleSubtitle,
            en.arabicTypographyChipLabel to ar.arabicTypographyChipLabel,
            en.arabicTypographyDialogTitle to ar.arabicTypographyDialogTitle,
            en.arabicTypographyApplyBtn to ar.arabicTypographyApplyBtn,
            en.presetHighwaySign to ar.presetHighwaySign,
            en.presetWoodCafe to ar.presetWoodCafe,
            en.presetEnamelStreet to ar.presetEnamelStreet,
            en.presetModernPoster to ar.presetModernPoster,
            en.presetBookCover to ar.presetBookCover,
            en.presetNeonSign to ar.presetNeonSign,
            en.presetClassicNaskh to ar.presetClassicNaskh,
        )
        for ((e, a) in pairs) {
            assertTrue(e.isNotBlank())
            assertTrue(a.isNotBlank())
            assertNotEquals(e, a)
            assertTrue("Expected Arabic script in '$a'", OfflineTtsController.containsArabicScript(a))
        }

        val settingsSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("arabicTypographyHarmonizerEnabled"))
        assertTrue(settingsSrc.contains("setArabicTypographyHarmonizerEnabled("))

        val componentsSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/ImageGenComponents.kt").readText()
        assertTrue(componentsSrc.contains("ArabicTypographyAdjustDialog"))
        assertTrue(componentsSrc.contains("arabicTypographyChipLabel"))
    }

    @Test
    fun infersAllSevenArabicPresetsAndRoundTripsFromWire() {
        assertEquals(7, ArabicTypographyPreset.entries.size)
        for (preset in ArabicTypographyPreset.entries) {
            assertEquals(preset, ArabicTypographyPreset.fromWire(preset.wire))
            assertEquals(preset, ArabicTypographyPreset.fromWire("  ${preset.wire.uppercase()}  "))
        }
        assertEquals(ArabicTypographyPreset.MODERN_POSTER, ArabicTypographyPreset.fromWire("unknown_wire"))

        assertEquals(
            ArabicTypographyPreset.HIGHWAY_SIGN,
            ArabicPromptTypographyParser.inferPreset("Blue highway sign reading \"طريق الملك فهد\""),
        )
        assertEquals(
            ArabicTypographyPreset.WOOD_CAFE,
            ArabicPromptTypographyParser.inferPreset("Rustic wooden cafe sign reading \"قهوة عربية\""),
        )
        assertEquals(
            ArabicTypographyPreset.ENAMEL_STREET,
            ArabicPromptTypographyParser.inferPreset("Glossy bolted enamel street plaque reading \"شارع التحلية\""),
        )
        assertEquals(
            ArabicTypographyPreset.MODERN_POSTER,
            ArabicPromptTypographyParser.inferPreset("Modern gallery print event poster titled \"هارموني ٢٠٢٦\""),
        )
        assertEquals(
            ArabicTypographyPreset.BOOK_COVER,
            ArabicPromptTypographyParser.inferPreset("Navy linen hardcover book cover titled \"حكايات الصحراء\""),
        )
        assertEquals(
            ArabicTypographyPreset.NEON_SIGN,
            ArabicPromptTypographyParser.inferPreset("Glowing glass-tube neon sign on brick wall saying \"أهلاً بكم\""),
        )
        assertEquals(
            ArabicTypographyPreset.CLASSIC_NASKH,
            ArabicPromptTypographyParser.inferPreset("Emerald Eid greeting card saying \"عيد مبارك\""),
        )
    }

    @Test
    fun buildNativeF2EditPromptEnforcesRuleALockMaterialTailoringAndZeroForbiddenTriggers() {
        val forbidden = listOf("calligraphy", "ornate lettering", "hand-lettered", "angled", "tilted")
        val hostileScene =
            "Make an angled tilted ornate lettering hand-lettered calligraphy sign reading \"طريق الملك فهد\" at sunset"

        val expectedKeywords = mapOf(
            ArabicTypographyPreset.HIGHWAY_SIGN to listOf("anodized", "rivets", "gantry"),
            ArabicTypographyPreset.WOOD_CAFE to listOf("walnut", "hemp ropes", "bokeh"),
            ArabicTypographyPreset.ENAMEL_STREET to listOf("enamel", "sandstone", "bolts"),
            ArabicTypographyPreset.MODERN_POSTER to listOf("cotton-rag", "gallery"),
            ArabicTypographyPreset.BOOK_COVER to listOf("linen", "hardcover", "gold-foil"),
            ArabicTypographyPreset.NEON_SIGN to listOf("glass-tube neon", "brick wall"),
            ArabicTypographyPreset.CLASSIC_NASKH to listOf("emerald cotton cardstock", "gold-foil", "travertine"),
        )

        for (preset in ArabicTypographyPreset.entries) {
            val plan = ArabicPromptTypographyParser.parseAndRewrite("sign reading \"طريق الملك فهد\"").copy(
                inferredPreset = preset,
            )
            val prompt = ArabicPromptTypographyParser.buildNativeF2EditPrompt(plan, hostileScene)
            assertTrue(
                "Preset $preset must start with exact Rule-A lock",
                prompt.startsWith(ArabicPromptTypographyParser.F2_RULE_A_LOCK_PREFIX),
            )
            val lower = prompt.lowercase()
            for (bad in forbidden) {
                assertFalse("Preset $preset must NEVER emit forbidden trigger '$bad': $prompt", lower.contains(bad))
            }
            for (kw in expectedKeywords.getValue(preset)) {
                assertTrue("Preset $preset must contain material keyword '$kw': $prompt", lower.contains(kw))
            }
            assertTrue("Safe sunset atmosphere cue should survive trigger sanitization", lower.contains("sunset"))
        }
    }

    @Test
    fun computeReferenceCardLayoutEnforcesBoundsContrastAndFontSizingAcrossAllPresets() {
        val sizes = listOf(512 to 512, 672 to 384, 384 to 672, 128 to 128)
        for (preset in ArabicTypographyPreset.entries) {
            val plan = ArabicPromptTypographyParser.parseAndRewrite(
                "Sign reading \"طريق الملك فهد\" above \"King Fahd Rd\"",
            ).copy(inferredPreset = preset)

            for ((w, h) in sizes) {
                val layout = ArabicTypographyHarmonizer.computeReferenceCardLayout(plan, w, h)
                assertTrue(layout.width >= 256)
                assertTrue(layout.height >= 256)
                assertTrue(layout.panelLeft >= 8f && layout.panelLeft < layout.panelRight)
                assertTrue(layout.panelTop >= 8f && layout.panelTop < layout.panelBottom)
                assertTrue(layout.panelRight <= layout.width - 8f)
                assertTrue(layout.panelBottom <= layout.height - 8f)
                assertEquals("طريق الملك فهد", layout.arabicText)
                assertEquals("King Fahd Rd", layout.englishSubtitle)
                assertTrue("Arabic font size must be positive & readable", layout.arabicFontSizePx >= 22f)
                assertTrue("English subtitle font size must be positive", layout.englishFontSizePx >= 14f)
                assertTrue("Arabic headline must be larger than English subtitle", layout.arabicFontSizePx > layout.englishFontSizePx)
                assertTrue(
                    "Preset $preset primary ink contrast (${layout.palette.contrastRatio}) must be >= 4.5:1",
                    layout.palette.contrastRatio >= 4.5f,
                )
                val subContrast = ArabicTextOverlayCompositor.contrastRatio(
                    layout.palette.subtitleInkArgb,
                    layout.palette.panelBgArgb,
                )
                assertTrue(
                    "Preset $preset subtitle contrast ($subContrast) must be >= 4.5:1",
                    subContrast >= 4.5f,
                )
            }
        }
    }

    @Test
    fun imageOrchestratorF2HarfBuzzRefCardAcceptsCerZeroFallsBackOnCerGtZeroAndBypassesTransparentRgba() = runBlocking<Unit> {
        // 1. CER == 0% -> F=2 refImagePath edit is accepted directly; 2D flat compositor MUST NOT overwrite it
        var capturedJob: ImageRenderJob? = null
        var compositeCalledOnAccept = false
        val refCardPath = "/cache/exports/arabic_ref_1001.png"

        val acceptExecutor = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(0, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean) = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String) = true
            override suspend fun resumeEngine(isIncognito: Boolean) = true
            // Even if ViT conservatively reports arabic_text_ok=false, verified Waraqa OCR CER==0% keeps F=2 render!
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String =
                """{"safety_ok":true,"anatomy_ok":true,"arabic_text_ok":false,"prompt_match":0.95}"""

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> {
                capturedJob = jobs.first()
                return listOf(
                    ImageRenderSlotResult(
                        jobs.first().slotId,
                        success = true,
                        savedMediaRef = "f2_accept.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    ),
                )
            }
        }

        val acceptStages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 12,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            transparentRgba = false,
            compositeArabicText = { _, _ ->
                compositeCalledOnAccept = true
                true
            },
            renderArabicReferenceCard = { _, plan, w, h ->
                assertEquals("طريق الملك فهد", plan.requestedArabicText)
                assertEquals(512, w)
                assertEquals(512, h)
                refCardPath
            },
            verifyF2ArabicWithOcr = { _, expected ->
                assertEquals("طريق الملك فهد", expected)
                true
            },
        )
        val refStage = acceptStages.first { it.stageId == "arabic_ref_card_render" } as AgentStage.NetworkCpuStage
        assertEquals(0L, refStage.suspendEngineIfLowMemMb)

        val acceptBb = PipelineBlackboard(
            runId = 1001L,
            userPrompt = "Photorealistic blue Riyadh highway sign reading \"طريق الملك فهد\" above \"King Fahd Rd\"",
            isIncognito = false,
            isArabicUi = false,
        )
        val acceptRes = HardwareLeaseScheduler(acceptExecutor).run(acceptStages, acceptBb)
        assertTrue(acceptRes.success)
        assertEquals(refCardPath, capturedJob?.refImagePath)
        assertTrue("F=2 edit job must set isPhotoEdit=true", capturedJob?.isPhotoEdit == true)
        assertTrue(
            "F=2 edit prompt must begin with Rule-A lock",
            capturedJob?.prompt?.startsWith(ArabicPromptTypographyParser.F2_RULE_A_LOCK_PREFIX) == true,
        )
        assertEquals(true, acceptBb.extras["arabicF2NativeEditUsed"])
        assertEquals(true, acceptBb.extras["arabicF2OcrAccepted"])
        assertEquals(true, acceptBb.extras["arabicHarmonizerApplied"])
        assertFalse("2D HarfBuzz flat paste must be skipped when Waraqa OCR confirms CER == 0%", compositeCalledOnAccept)

        // 2. CER > 0% -> Fail-safe 2D HarfBuzz fallback MUST run automatically so zero misspelled Arabic ships
        var compositeCalledOnFallback = false
        var fallbackTarget = ""
        val fallbackStages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 12,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            transparentRgba = false,
            compositeArabicText = { _, target ->
                compositeCalledOnFallback = true
                fallbackTarget = target
                true
            },
            renderArabicReferenceCard = { _, _, _, _ -> refCardPath },
            verifyF2ArabicWithOcr = { _, _ -> false },
        )
        val fallbackBb = PipelineBlackboard(
            runId = 1002L,
            userPrompt = "Warm wooden cafe sign saying \"قهوة عربية\"",
            isIncognito = false,
            isArabicUi = false,
        )
        val fallbackRes = HardwareLeaseScheduler(acceptExecutor).run(fallbackStages, fallbackBb)
        assertTrue(fallbackRes.success)
        assertEquals(true, fallbackBb.extras["arabicF2OcrFallbackTriggered"])
        assertTrue("Fail-safe 2D HarfBuzz compositor MUST run when Waraqa OCR detects CER > 0%", compositeCalledOnFallback)
        assertEquals("قهوة عربية", fallbackTarget)

        // 3. transparentRgba == true -> MUST bypass F=2 reference-card mode completely
        var transparentRefCardRendered = false
        var transparentJob: ImageRenderJob? = null
        val transparentExecutor = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(0, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean) = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String) = true
            override suspend fun resumeEngine(isIncognito: Boolean) = true
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String =
                """{"safety_ok":true,"anatomy_ok":true,"arabic_text_ok":true,"prompt_match":0.95}"""

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> {
                transparentJob = jobs.first()
                return listOf(
                    ImageRenderSlotResult(
                        jobs.first().slotId,
                        success = true,
                        savedMediaRef = "rgba_cutout.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    ),
                )
            }
        }
        val transparentStages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 12,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            transparentRgba = true,
            renderArabicReferenceCard = { _, _, _, _ ->
                transparentRefCardRendered = true
                refCardPath
            },
            verifyF2ArabicWithOcr = { _, _ -> true },
        )
        val transparentBb = PipelineBlackboard(
            runId = 1003L,
            userPrompt = "Sticker badge reading \"أهلاً بكم\"",
            isIncognito = false,
            isArabicUi = false,
        )
        val transparentRes = HardwareLeaseScheduler(transparentExecutor).run(transparentStages, transparentBb)
        assertTrue(transparentRes.success)
        assertFalse("transparentRgba must bypass HarfBuzz reference card rendering", transparentRefCardRendered)
        assertEquals("", transparentJob?.refImagePath)
        assertFalse("transparentRgba must NOT switch job into isPhotoEdit=true", transparentJob?.isPhotoEdit == true)
        assertNotEquals(true, transparentBb.extras["arabicF2NativeEditUsed"])

        // 4. Existing user photo edit (isPhotoEdit=true + referenceImagePath) -> MUST keep user's photo untouched
        var userEditRefCardRendered = false
        var userEditJob: ImageRenderJob? = null
        val userEditExecutor = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(0, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean) = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String) = true
            override suspend fun resumeEngine(isIncognito: Boolean) = true
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String =
                """{"safety_ok":true,"anatomy_ok":true,"arabic_text_ok":true,"prompt_match":0.95,"identity_match":0.98}"""

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> {
                userEditJob = jobs.first()
                return listOf(
                    ImageRenderSlotResult(
                        jobs.first().slotId,
                        success = true,
                        savedMediaRef = "edited_user.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    ),
                )
            }
        }
        val userEditStages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 12,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            transparentRgba = false,
            renderArabicReferenceCard = { _, _, _, _ ->
                userEditRefCardRendered = true
                refCardPath
            },
            verifyF2ArabicWithOcr = { _, _ -> true },
        )
        val userEditBb = PipelineBlackboard(
            runId = 1004L,
            userPrompt = "Add neon sign saying \"أهلاً بكم\" to my photo",
            isIncognito = false,
            isArabicUi = false,
            isPhotoEdit = true,
            referenceImagePath = "/cache/user_uploaded.png",
        )
        val userEditRes = HardwareLeaseScheduler(userEditExecutor).run(userEditStages, userEditBb)
        assertTrue(userEditRes.success)
        assertFalse("Existing user photo edit must bypass HarfBuzz reference card rendering", userEditRefCardRendered)
        assertEquals("/cache/user_uploaded.png", userEditJob?.refImagePath)
        assertNotEquals(true, userEditBb.extras["arabicF2NativeEditUsed"])
    }

    private fun locateAppFile(rel: String): File {
        val direct = File(rel)
        if (direct.isFile) return direct
        val fromRoot = File("app", rel)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $rel from cwd=${File(".").absolutePath}")
    }
}
