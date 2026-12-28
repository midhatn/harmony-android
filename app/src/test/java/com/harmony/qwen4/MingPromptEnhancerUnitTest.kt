// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.SignQuad
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.image.ArabicTypographyPreset
import com.harmony.qwen4.image.LayerBboxTarget
import com.harmony.qwen4.image.MingPromptEnhancer
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.PREVIEW_ASPECT_MAX
import com.harmony.qwen4.ui.PREVIEW_ASPECT_MIN
import com.harmony.qwen4.ui.clampPreviewAspectFloat
import com.harmony.qwen4.ui.resolvePreviewAspectFloat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MingPromptEnhancerUnitTest {

    @Test
    fun buildsOfficialSystemPromptWithMatchingAspectRatioAndGuidedTemplates() {
        for (ratio in listOf("1:1", "16:9", "4:3", "2:3")) {
            val (sys, usr) = MingPromptEnhancer.buildT2iEnhancementRequest(
                userPrompt = "Minimalist ceramic coffee cup on travertine stone",
                aspectRatio = ratio,
                transparentRgba = false,
            )
            assertTrue(sys.contains("Use exactly two top-level keys"))
            assertTrue(sys.contains("`canvas_settings`"))
            assertTrue(sys.contains("`layers`"))
            assertTrue(sys.contains("`coordinates` MUST be one string"))
            assertTrue("User message must embed target aspect_ratio $ratio", usr.contains(ratio))
        }

        val guided = MingPromptEnhancer.buildGuidedLayerDecompositionPrompt("Layer 1: Title\nLayer 2: Background")
        assertTrue(guided.contains("Decompose this image into N layers"))
        assertTrue(guided.contains("Layer 1: Title"))
        assertTrue(MingPromptEnhancer.LAYER_RIGGING_SYSTEM_PROMPT.contains("Layer N: Background."))
    }

    @Test
    fun parsesValidFigmaJsonAndExtractsExactNormalizedAndPixelCoordinates() {
        val validJson = """
            ```json
            {
              "canvas_settings": {
                "aspect_ratio": "16:9, 1024 × 576 px",
                "ambient_lighting": "Warm late-afternoon Riyadh golden hour sunlight from upper-left",
                "image_style": "High-resolution 35mm architectural street photography"
              },
              "layers": [
                {
                  "description": "Clear warm desert twilight sky and modern Riyadh skyline in soft focus background.",
                  "coordinates": "cx: 0.500, cy: 0.500, w: 1.000, h: 1.000",
                  "hierarchy_and_relation": "Full-canvas background behind the overhead highway gantry.",
                  "color_specs": ["#1D3557", "#E6B89C", "#2B2D42"]
                },
                {
                  "description": "Reflective blue overhead highway sign displaying \"طريق الملك فهد\" above \"King Fahd Rd\" in clean white typography.",
                  "coordinates": "cx: 0.500, cy: 0.340, w: 0.620, h: 0.140",
                  "hierarchy_and_relation": "Centered upper foreground sign panel mounted over the sky background.",
                  "color_specs": ["#0A4D8C", "#FFFFFF", "#D9E2EC"]
                }
              ]
            }
            ```
        """.trimIndent()

        val parsed = MingPromptEnhancer.parseAndValidateFigmaJson(validJson)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.layers.size)
        val signLayer = parsed.layers[1]
        assertEquals(0.500f, signLayer.coordinates.cx, 0.0001f)
        assertEquals(0.340f, signLayer.coordinates.cy, 0.0001f)
        assertEquals(0.620f, signLayer.coordinates.w, 0.0001f)
        assertEquals(0.140f, signLayer.coordinates.h, 0.0001f)

        val pxBox = signLayer.coordinates.toPixelBbox(1000, 1000)
        assertEquals(190, pxBox.left)
        assertEquals(270, pxBox.top)
        assertEquals(810, pxBox.right)
        assertEquals(410, pxBox.bottom)
        assertEquals(620, pxBox.width)
        assertEquals(140, pxBox.height)

        // End-to-end Arabic layer extraction & clean-surface handoff to ArabicTypographyHarmonizer!
        val enhanced = MingPromptEnhancer.enhanceOrFallback(
            rawUserPrompt = "Blue highway sign reading \"طريق الملك فهد\" above \"King Fahd Rd\"",
            rawQwenOutput = validJson,
            transparentRgba = false,
            enableArabicTypographyHarmonizer = true,
        )
        assertTrue(enhanced.usedEnhancedJson)
        assertNotNull(enhanced.arabicHandoff)
        val handoff = enhanced.arabicHandoff!!
        assertEquals("طريق الملك فهد", handoff.arabicText)
        assertEquals(1, handoff.layerIndex)
        assertEquals(ArabicTypographyPreset.HIGHWAY_SIGN, handoff.inferredPreset)
        assertEquals(listOf("#0A4D8C", "#FFFFFF", "#D9E2EC"), handoff.colorSpecs)
        assertEquals(190f, handoff.normQuad1000.x0, 0.5f)
        assertEquals(270f, handoff.normQuad1000.y0, 0.5f)
        assertEquals(810f, handoff.normQuad1000.x2, 0.5f)
        assertEquals(410f, handoff.normQuad1000.y2, 0.5f)

        // Diffusion prompt preserves Figma JSON + English caption while stripping raw Arabic string!
        assertTrue(enhanced.finalDiffusionPrompt.contains("canvas_settings"))
        assertTrue(enhanced.finalDiffusionPrompt.contains("King Fahd Rd"))
        assertFalse(enhanced.finalDiffusionPrompt.contains("طريق الملك فهد"))
    }

    @Test
    fun malformedFigmaJsonFailsClosedGracefullyToRawPrompt() {
        // 1. Object coordinates instead of required string -> rejected!
        val badCoordsObj = """
            {
              "canvas_settings": {"aspect_ratio":"1:1","ambient_lighting":"day","image_style":"photo"},
              "layers": [{
                "description":"Cup",
                "coordinates":{"cx":0.5,"cy":0.5,"w":0.5,"h":0.5},
                "hierarchy_and_relation":"center",
                "color_specs":["#FFFFFF"]
              }]
            }
        """.trimIndent()
        assertNull(MingPromptEnhancer.parseAndValidateFigmaJson(badCoordsObj))

        // 2. Extra top-level key -> rejected!
        val extraTopKey = """
            {
              "canvas_settings": {"aspect_ratio":"1:1","ambient_lighting":"day","image_style":"photo"},
              "layers": [{
                "description":"Cup",
                "coordinates":"cx: 0.500, cy: 0.500, w: 0.500, h: 0.500",
                "hierarchy_and_relation":"center",
                "color_specs":["#FFFFFF"]
              }],
              "notes": "forbidden extra key"
            }
        """.trimIndent()
        assertNull(MingPromptEnhancer.parseAndValidateFigmaJson(extraTopKey))

        // 3. Invalid hex color -> rejected!
        val badHex = """
            {
              "canvas_settings": {"aspect_ratio":"1:1","ambient_lighting":"day","image_style":"photo"},
              "layers": [{
                "description":"Cup",
                "coordinates":"cx: 0.500, cy: 0.500, w: 0.500, h: 0.500",
                "hierarchy_and_relation":"center",
                "color_specs":["blue"]
              }]
            }
        """.trimIndent()
        assertNull(MingPromptEnhancer.parseAndValidateFigmaJson(badHex))

        // 4. Out-of-range coordinate (> 1.0) -> rejected!
        assertNull(MingPromptEnhancer.parseCoordinatesString("cx: 1.500, cy: 0.500, w: 0.500, h: 0.500"))

        // 5. Graceful fallback when Qwen4 unavailable (null) or malformed JSON
        val raw = "A serene courtyard fountain at dawn"
        val fbNull = MingPromptEnhancer.enhanceOrFallback(raw, rawQwenOutput = null)
        assertFalse(fbNull.usedEnhancedJson)
        assertEquals(raw, fbNull.finalDiffusionPrompt)
        assertEquals("qwen4_unavailable", fbNull.fallbackReason)

        val fbBad = MingPromptEnhancer.enhanceOrFallback(raw, rawQwenOutput = "not json at all")
        assertFalse(fbBad.usedEnhancedJson)
        assertEquals(raw, fbBad.finalDiffusionPrompt)
        assertEquals("malformed_figma_json", fbBad.fallbackReason)
    }

    @Test
    fun transparentRgbaTogglePrependsSingleOfficialPrefixNeverStackingMultiple() {
        val raw = "Ceramic coffee cup on white table"
        val off = MingPromptEnhancer.applyTransparentRgbaPrefix(raw, transparentRgba = false)
        assertEquals(raw, off)

        val on = MingPromptEnhancer.applyTransparentRgbaPrefix(raw, transparentRgba = true)
        assertTrue(on.startsWith(MingPromptEnhancer.TRANSPARENT_RGBA_PREFIX))
        assertTrue(on.contains(raw))

        // Idempotent & strips competing official prefixes so multiple prefixes are NEVER stacked!
        val alreadyPrefixed = "isolated subject, alpha matte, no background. cutout PNG, alpha=0 outside the object. $raw"
        val normalized = MingPromptEnhancer.applyTransparentRgbaPrefix(alreadyPrefixed, transparentRgba = true)
        assertTrue(normalized.startsWith(MingPromptEnhancer.TRANSPARENT_RGBA_PREFIX))
        assertFalse(normalized.contains("isolated subject, alpha matte"))
        assertFalse(normalized.contains("cutout PNG, alpha=0"))
        assertEquals(1, Regex(Regex.escape(MingPromptEnhancer.TRANSPARENT_RGBA_PREFIX)).findAll(normalized).count())
    }

    @Test
    fun pipelineWiresQwen4MingPromptEnhancerDirectlyIntoArabicTypographyQuadHandoff() = runBlocking<Unit> {
        val fakeQwenFigmaJson = """
            {
              "canvas_settings": {
                "aspect_ratio": "1:1, 1024 × 1024 px",
                "ambient_lighting": "Warm interior cafe glow",
                "image_style": "Editorial food and cafe photography"
              },
              "layers": [
                {
                  "description": "Hand-carved walnut cafe sign displaying \"قهوة عربية\" in warm ivory lettering.",
                  "coordinates": "cx: 0.500, cy: 0.300, w: 0.600, h: 0.200",
                  "hierarchy_and_relation": "Foreground sign centered in upper third.",
                  "color_specs": ["#3A2416", "#FFF3D9"]
                }
              ]
            }
        """.trimIndent()

        var renderedPrompt = ""
        var receivedQuad: SignQuad? = null
        val fakeExecutor = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(0, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean) = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String) = true
            override suspend fun resumeEngine(isIncognito: Boolean) = true
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String {
                return if (stage.stageId == "prompt_architect") {
                    assertTrue(messages.first().content.contains("Figma-style caption"))
                    fakeQwenFigmaJson
                } else {
                    """{"safety_ok":true,"anatomy_ok":true,"arabic_text_ok":true,"prompt_match":0.96}"""
                }
            }

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> {
                renderedPrompt = jobs.first().prompt
                return listOf(
                    ImageRenderSlotResult(
                        jobs.first().slotId,
                        success = true,
                        savedMediaRef = "cafe_sign.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    ),
                )
            }
        }

        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 12,
            includePromptDrafting = true,
            enableArabicTypographyHarmonizer = true,
            enableMingPromptEnhance = true,
            transparentRgba = true,
            compositeArabicText = { bb, target ->
                assertEquals("قهوة عربية", target)
                receivedQuad = bb.extras["signQuadNorm"] as? SignQuad
                true
            },
        )
        val bb = PipelineBlackboard(
            runId = 460L,
            userPrompt = "Wooden cafe sign saying \"قهوة عربية\"",
            isIncognito = false,
            isArabicUi = false,
        )
        val res = HardwareLeaseScheduler(fakeExecutor).run(stages, bb)
        assertTrue(res.success)
        assertEquals(true, bb.extras["mingPromptEnhancedUsed"])
        assertTrue(renderedPrompt.startsWith(MingPromptEnhancer.TRANSPARENT_RGBA_PREFIX))
        assertTrue(renderedPrompt.contains("canvas_settings"))
        assertFalse(renderedPrompt.contains("قهوة عربية"))
        assertFalse(renderedPrompt.contains("Do not invent additional copy", ignoreCase = true))
        assertNotNull("Exact Figma-JSON quad MUST flow straight into ArabicTypographyHarmonizer", receivedQuad)
        assertEquals(200f, receivedQuad!!.x0, 0.5f)
        assertEquals(200f, receivedQuad!!.y0, 0.5f)
        assertEquals(800f, receivedQuad!!.x2, 0.5f)
        assertEquals(400f, receivedQuad!!.y2, 0.5f)

        // Bilingual UI strings & toggle wiring check
        assertTrue(EnglishStrings.imageGen.mingPromptEnhanceTitle.contains("Qwen4"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.imageGen.mingPromptEnhanceTitle))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.imageGen.transparentRgbaTitle))
        assertNotEquals(EnglishStrings.imageGen.transparentRgbaTitle, ArabicStrings.imageGen.transparentRgbaTitle)
        val settingsSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("mingPromptEnhanceEnabled"))
        assertTrue(settingsSrc.contains("imageTransparentRgbaEnabled"))
    }

    @Test
    fun officialTrainedMingAspectBucketsSupportTrue9x16AndFast672Tier() {
        // 1) True 9:16 portrait wallpaper/story detection (never coerced to 3:4!)
        assertEquals("9:16", ImageOrchestrator.detectAspectRatio("Design a 9:16 phone wallpaper of Riyadh skyline"))
        assertEquals("9:16", ImageOrchestrator.detectAspectRatio("Create a vertical story graphic"))
        assertEquals("9:16", ImageOrchestrator.detectAspectRatio("صمم لي صورة خلفية جوال جميلة"))
        assertEquals("16:9", ImageOrchestrator.detectAspectRatio("Wide 16:9 desktop banner"))
        assertEquals("2:3", ImageOrchestrator.detectAspectRatio("Classic 2:3 movie poster"))
        assertEquals("3:2", ImageOrchestrator.detectAspectRatio("Editorial 3:2 photo spread"))
        assertEquals("4:3", ImageOrchestrator.detectAspectRatio("Retro 4:3 presentation slide"))
        assertEquals("3:4", ImageOrchestrator.detectAspectRatio("Portrait oil painting"))
        assertEquals("1:1", ImageOrchestrator.detectAspectRatio("Minimalist ceramic coffee cup"))

        // 2) Exact official trained ASPECT_RATIO_1024 buckets (bailingmm_utils.py)
        assertEquals(1024 to 1024, ImageOrchestrator.dimensionsForTier("1:1", ImageOrchestrator.MingResolutionTier.TIER_1024))
        assertEquals(1280 to 720, ImageOrchestrator.dimensionsForTier("16:9", ImageOrchestrator.MingResolutionTier.TIER_1024))
        assertEquals(720 to 1280, ImageOrchestrator.dimensionsForTier("9:16", ImageOrchestrator.MingResolutionTier.TIER_1024))
        assertEquals(1152 to 864, ImageOrchestrator.dimensionsForTier("4:3", ImageOrchestrator.MingResolutionTier.TIER_1024))
        assertEquals(864 to 1152, ImageOrchestrator.dimensionsForTier("3:4", ImageOrchestrator.MingResolutionTier.TIER_1024))
        assertEquals(1248 to 832, ImageOrchestrator.dimensionsForTier("3:2", ImageOrchestrator.MingResolutionTier.TIER_1024))
        assertEquals(832 to 1248, ImageOrchestrator.dimensionsForTier("2:3", ImageOrchestrator.MingResolutionTier.TIER_1024))

        // 3) Exact official fast-mobile ASPECT_RATIO_672 tier (2.3x faster than 1024!)
        assertEquals(672 to 672, ImageOrchestrator.dimensionsForTier("1:1", ImageOrchestrator.MingResolutionTier.TIER_672))
        assertEquals(880 to 496, ImageOrchestrator.dimensionsForTier("16:9", ImageOrchestrator.MingResolutionTier.TIER_672))
        assertEquals(496 to 880, ImageOrchestrator.dimensionsForTier("9:16", ImageOrchestrator.MingResolutionTier.TIER_672))
        assertEquals(768 to 576, ImageOrchestrator.dimensionsForTier("4:3", ImageOrchestrator.MingResolutionTier.TIER_672))
        assertEquals(576 to 768, ImageOrchestrator.dimensionsForTier("3:4", ImageOrchestrator.MingResolutionTier.TIER_672))
        assertEquals(816 to 544, ImageOrchestrator.dimensionsForTier("3:2", ImageOrchestrator.MingResolutionTier.TIER_672))
        assertEquals(544 to 816, ImageOrchestrator.dimensionsForTier("2:3", ImageOrchestrator.MingResolutionTier.TIER_672))

        // 4) Exact official ASPECT_RATIO_512 tier
        assertEquals(512 to 512, ImageOrchestrator.dimensionsForTier("1:1", ImageOrchestrator.MingResolutionTier.TIER_512))
        assertEquals(672 to 384, ImageOrchestrator.dimensionsForTier("16:9", ImageOrchestrator.MingResolutionTier.TIER_512))
        assertEquals(384 to 672, ImageOrchestrator.dimensionsForTier("9:16", ImageOrchestrator.MingResolutionTier.TIER_512))
        assertEquals(576 to 416, ImageOrchestrator.dimensionsForTier("4:3", ImageOrchestrator.MingResolutionTier.TIER_512))
        assertEquals(448 to 576, ImageOrchestrator.dimensionsForTier("3:4", ImageOrchestrator.MingResolutionTier.TIER_512))
        assertEquals(608 to 416, ImageOrchestrator.dimensionsForTier("3:2", ImageOrchestrator.MingResolutionTier.TIER_512))
        assertEquals(416 to 640, ImageOrchestrator.dimensionsForTier("2:3", ImageOrchestrator.MingResolutionTier.TIER_512))

        // 5) MingPromptEnhancer formatAspectRatioSpec emits exact official trained dimensions
        assertEquals("16:9, 1280 × 720 px", MingPromptEnhancer.formatAspectRatioSpec("16:9"))
        assertEquals("9:16, 720 × 1280 px", MingPromptEnhancer.formatAspectRatioSpec("9:16"))
        assertEquals("4:3, 1152 × 864 px", MingPromptEnhancer.formatAspectRatioSpec("4:3"))
        assertEquals("3:4, 864 × 1152 px", MingPromptEnhancer.formatAspectRatioSpec("3:4"))
        assertEquals("3:2, 1248 × 832 px", MingPromptEnhancer.formatAspectRatioSpec("3:2"))
        assertEquals("2:3, 832 × 1248 px", MingPromptEnhancer.formatAspectRatioSpec("2:3"))
        assertEquals("9:16, 496 × 880 px", MingPromptEnhancer.formatAspectRatioSpec("9:16", baseRes = 672))
    }

    @Test
    fun previewAspectBoundsAllowUncropped9x16AndTransparentCheckerboardIsWired() {
        assertEquals(0.50f, PREVIEW_ASPECT_MIN, 0.0001f)
        assertEquals(2.10f, PREVIEW_ASPECT_MAX, 0.0001f)

        // 9:16 (0.5625f), 2:3 (0.6667f), 3:2 (1.5f), 16:9 (1.7778f) MUST all render unclipped!
        assertEquals(9f / 16f, resolvePreviewAspectFloat("9:16"), 0.0001f)
        assertEquals(9f / 16f, clampPreviewAspectFloat("9:16"), 0.0001f)
        assertEquals(2f / 3f, resolvePreviewAspectFloat("2:3"), 0.0001f)
        assertEquals(2f / 3f, clampPreviewAspectFloat("2:3"), 0.0001f)
        assertEquals(3f / 2f, resolvePreviewAspectFloat("3:2"), 0.0001f)
        assertEquals(3f / 2f, clampPreviewAspectFloat("3:2"), 0.0001f)
        assertEquals(16f / 9f, clampPreviewAspectFloat("16:9"), 0.0001f)

        val componentsSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/ImageGenComponents.kt").readText()
        assertTrue(componentsSrc.contains("alphaCheckerboardBackground"))
        assertTrue(componentsSrc.contains("bitmapHasTransparentPixels"))
        assertFalse("Old 0.65f..1.85f aspect clamp must be replaced by 0.50f..2.10f", componentsSrc.contains("coerceIn(0.65f, 1.85f)"))
    }

    @Test
    fun fullOfficialRiggingPromptBboxDecompositionAndExactTextSuffixMatchUpstream() {
        // 1) Complete verbatim upstream assets/layer_rigging_rewriter_system_prompt.txt
        val rigging = MingPromptEnhancer.LAYER_RIGGING_SYSTEM_PROMPT
        assertTrue("Expected full verbatim rigging prompt (> 7 KB)", rigging.length > 7_000)
        assertTrue(rigging.contains("Visible-only part selection:"))
        assertTrue(rigging.contains("Mandatory leg grouping decision:"))
        assertTrue(rigging.contains("Leg and footwear grouping:"))
        assertTrue(rigging.contains("Depth, source fidelity and wording:"))
        assertTrue(rigging.contains("Head (Source Base)"))
        assertTrue(rigging.contains("Legs and Footwear (Both)"))
        assertTrue(rigging.contains("Layer N: Background."))

        // 2) Zero-PE Bounding-Box-Guided Decomposition prompt (assets/layer_samples/bbox_prompt.txt)
        val bboxPrompt = MingPromptEnhancer.buildBboxLayerDecompositionPrompt(
            listOf(
                LayerBboxTarget(491, 546, 624, 813, "The cat figurine"),
                LayerBboxTarget.fromNormalized(0.20f, 0.36f, 0.40f, 0.72f, "The table lamp"),
                // Out-of-bounds + swapped coords must clamp & sort cleanly into [0..999] xyxy!
                LayerBboxTarget(1200, 900, -10, 100, "Clamped badge."),
            ),
        )
        assertTrue(bboxPrompt.startsWith("Decompose this image into 4 layers with the following specifications:\n\nNumber of layers: 4\n"))
        assertTrue(
            bboxPrompt.contains(
                "Layer 1: The foreground element at bbox [491, 546, 624, 813] (normalized 0-999 coordinates on a 1000x1000 scale, xyxy); target: The cat figurine.",
            ),
        )
        assertTrue(
            bboxPrompt.contains(
                "Layer 2: The foreground element at bbox [200, 360, 400, 719] (normalized 0-999 coordinates on a 1000x1000 scale, xyxy); target: The table lamp.",
            ),
        )
        assertTrue(
            bboxPrompt.contains(
                "Layer 3: The foreground element at bbox [0, 100, 999, 900] (normalized 0-999 coordinates on a 1000x1000 scale, xyxy); target: Clamped badge.",
            ),
        )
        assertTrue(bboxPrompt.endsWith("Layer 4: The remaining background."))

        // 3) Rewriter-only exact-text rule stays strictly in Qwen4 system prompt & is NEVER leaked to DiT captions!
        val (sysReq, usrReq) = MingPromptEnhancer.buildT2iEnhancementRequest(
            userPrompt = "Blue highway sign reading \"King Fahd Rd\". Render all text exactly as written. Do not invent additional copy.",
            aspectRatio = "16:9",
        )
        assertTrue(sysReq.contains(MingPromptEnhancer.EXACT_TEXT_NO_INVENT_SUFFIX))
        assertFalse("User message must NOT forward meta-instruction", usrReq.contains("Do not invent additional copy"))

        val fallbackClean = MingPromptEnhancer.enhanceOrFallback(
            rawUserPrompt = "Blue highway sign reading \"King Fahd Rd\". Render all text exactly as written. Do not invent additional copy.",
            rawQwenOutput = null,
        )
        assertFalse(
            "Final fallback DiT caption must NEVER contain meta-instruction",
            fallbackClean.finalDiffusionPrompt.contains("Do not invent additional copy", ignoreCase = true),
        )
        assertTrue(fallbackClean.finalDiffusionPrompt.contains("King Fahd Rd"))

        val pollutedJson = """
            {
              "canvas_settings": {
                "aspect_ratio": "16:9, 1280 × 720 px",
                "ambient_lighting": "Daylight",
                "image_style": "Photo"
              },
              "layers": [
                {
                  "description": "Highway sign displaying \"King Fahd Rd\". Render all text exactly as written. Do not invent additional copy.",
                  "coordinates": "cx: 0.500, cy: 0.350, w: 0.600, h: 0.200",
                  "hierarchy_and_relation": "Upper foreground sign.",
                  "color_specs": ["#0A4D8C", "#FFFFFF"]
                }
              ]
            }
        """.trimIndent()
        val enhancedClean = MingPromptEnhancer.enhanceOrFallback(
            rawUserPrompt = "Blue highway sign reading \"King Fahd Rd\"",
            rawQwenOutput = pollutedJson,
        )
        assertTrue(enhancedClean.usedEnhancedJson)
        assertFalse(
            "Final enhanced DiT caption must NEVER contain meta-instruction",
            enhancedClean.finalDiffusionPrompt.contains("Do not invent additional copy", ignoreCase = true),
        )
        assertTrue(enhancedClean.finalDiffusionPrompt.contains("King Fahd Rd"))
    }

    @Test
    fun fix05WiresLscDrawerSearchDetailsMarkdownExportAndMingRiggingBboxPresetsEndToEnd() = runBlocking<Unit> {
        // 1) ImageOrchestrator prompt_architect routes mingLayerRiggingMode directly to LAYER_RIGGING_SYSTEM_PROMPT
        var capturedSystemPrompt = ""
        val fakeExecutor = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(0, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean) = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String) = true
            override suspend fun resumeEngine(isIncognito: Boolean) = true
            override suspend fun runLlmStage(
                stage: AgentStage.LlmStage,
                messages: List<WireChatMessage>,
                blackboard: PipelineBlackboard,
            ): String {
                return if (stage.stageId == "prompt_architect") {
                    capturedSystemPrompt = messages.firstOrNull { it.role == "system" }?.content.orEmpty()
                    "Decompose this image into 2 layers with the following specifications:\n\n" +
                        "Number of layers: 2\n" +
                        "Layer 1: Character. Front character body.\n" +
                        "Layer 2: Background. Plain light backdrop."
                } else {
                    """{"safety_ok":true,"anatomy_ok":true,"arabic_text_ok":true,"prompt_match":0.95}"""
                }
            }

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = listOf(
                ImageRenderSlotResult(
                    slotId = jobs.first().slotId,
                    success = true,
                    savedMediaRef = "rig_out.png",
                    pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                ),
            )
        }
        val (rigSys, rigUser) = MingPromptEnhancer.buildCharacterRiggingRequest("hero knight")
        assertEquals(MingPromptEnhancer.LAYER_RIGGING_SYSTEM_PROMPT, rigSys)
        assertTrue(rigUser.contains("hero knight"))

        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = true,
            enableMingPromptEnhance = false,
        )
        val bb = PipelineBlackboard(
            runId = 909L,
            userPrompt = rigUser,
            isIncognito = false,
            isArabicUi = false,
            isPhotoEdit = true,
            referenceImagePath = "/tmp/char.png",
        ).apply {
            extras["mingLayerRiggingMode"] = true
        }
        val res = HardwareLeaseScheduler(fakeExecutor).run(stages, bb)
        assertTrue(res.success)
        assertEquals(MingPromptEnhancer.LAYER_RIGGING_SYSTEM_PROMPT, capturedSystemPrompt)
        assertEquals(true, bb.extras["mingLayerRiggingPromptUsed"])
        assertTrue(bb.scenePrompt.contains("Layer 2: Background."))

        // 2) Source-level verification of all three FIX-05 UI wirings (zero orphaned features)
        val vmSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val chatSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        val apiSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val imgCompSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/ImageGenComponents.kt").readText()
        val studioSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/CreativeStudioSheet.kt").readText()

        // LSC FusedSearch wired into HarmonyUiState + setHistorySearchQuery + ChatHistoryDrawerSheet
        assertTrue(vmSrc.contains("val lscSearchHits: List<LscSearchHit>"))
        assertTrue(vmSrc.contains("searchLocalLsc(query, limit = 8)"))
        assertTrue(chatSrc.contains("state.lscSearchHits"))
        assertTrue(chatSrc.contains("LscSourceKind.WARAQA_OCR"))

        // Settings Export button wired to exportCurrentConversationMarkdown() (<details> + 180 KB delivery mode)
        assertTrue(apiSrc.contains("vm.exportCurrentConversationMarkdown()"))
        assertTrue(apiSrc.contains("MarkdownShareDeliveryMode.FILE_OR_CLIPBOARD_FALLBACK"))
        assertFalse(apiSrc.contains("vm.exportActiveConversationMarkdown()"))

        // Ming Rigging & BBox Layer presets exposed cleanly in ImageGenComponents & CreativeStudioSheet (zero clutter chips in Chat composer)
        assertTrue(imgCompSrc.contains("MingPromptEnhancer.buildBboxLayerDecompositionPrompt"))
        assertTrue(studioSrc.contains("MingPromptEnhancer.LAYER_RIGGING_SYSTEM_PROMPT"))
        assertTrue(studioSrc.contains("MingPromptEnhancer.buildBboxLayerDecompositionPrompt"))
        assertTrue(studioSrc.contains("vm.armMingCharacterRiggingPreset("))
        assertTrue(studioSrc.contains("vm.applyMingBboxLayerPrompt("))
    }

    private fun locateAppFile(rel: String): File {
        val direct = File(rel)
        if (direct.isFile) return direct
        val fromRoot = File("app", rel)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $rel from cwd=${File(".").absolutePath}")
    }
}
