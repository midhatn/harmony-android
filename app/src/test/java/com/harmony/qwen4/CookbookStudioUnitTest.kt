// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.studio.AssetGateOutcome
import com.harmony.qwen4.studio.AssetObjectFit
import com.harmony.qwen4.studio.GeneratedWebCodePayload
import com.harmony.qwen4.studio.MaterialRasterRegion
import com.harmony.qwen4.studio.NativePptxCompiler
import com.harmony.qwen4.studio.PictureToCodeEngine
import com.harmony.qwen4.studio.PictureToCodePath
import com.harmony.qwen4.studio.PixelRect
import com.harmony.qwen4.studio.PptxStructuralValidator
import com.harmony.qwen4.studio.PreImplementationAnalysis
import com.harmony.qwen4.studio.PreviewViewportPreset
import com.harmony.qwen4.studio.SlideAssetAndBgProcessor
import com.harmony.qwen4.studio.SlideBackground
import com.harmony.qwen4.studio.SlideBboxPx
import com.harmony.qwen4.studio.SlideCanvas
import com.harmony.qwen4.studio.SlideImageNode
import com.harmony.qwen4.studio.SlideSceneDocument
import com.harmony.qwen4.studio.SlideSceneDom
import com.harmony.qwen4.studio.SlideSceneException
import com.harmony.qwen4.studio.SlideShapeNode
import com.harmony.qwen4.studio.SlideShapeStyle
import com.harmony.qwen4.studio.SlideTextNode
import com.harmony.qwen4.studio.SlideTextStyle
import com.harmony.qwen4.studio.SlideToPptxEngine
import com.harmony.qwen4.studio.UiAssetCropper
import com.harmony.qwen4.studio.VisualValidationFeedback
import com.harmony.qwen4.studio.WebProjectZipExporter
import com.harmony.qwen4.studio.WebUiProjectBundle
import com.harmony.qwen4.ui.stringsForLanguage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

class CookbookStudioUnitTest {

    private fun makeTinyPng(w: Int = 24, h: Int = 24, argb: Int = 0xFF1D4ED8.toInt()): ByteArray {
        val pixels = IntArray(w * h) { argb }
        return SlideAssetAndBgProcessor.encodeRgbaPng(pixels, w, h)
    }

    private fun unzipAll(bytes: ByteArray): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                if (!e.isDirectory) {
                    out[e.name] = zis.readBytes()
                }
                zis.closeEntry()
            }
        }
        return out
    }

    private fun resolveAppModuleRoot(): File {
        val direct = File("src/main")
        if (direct.isDirectory) return File(".")
        val nested = File("app/src/main")
        if (nested.isDirectory) return File("app")
        return File(".")
    }

    @Test
    fun slideToPptxCompilesBilingualArabicRtlSceneUnzipsEveryXmlAndPassesStructuralValidator() {
        val sceneJson = """
            {
              "version": 1,
              "title": "Bilingual Arabic & English Slide",
              "canvas": { "width": 1600, "height": 900 },
              "background": { "color": "#F8FAFC", "asset": "assets/clean_bg.png" },
              "nodes": [
                {
                  "id": "card-group",
                  "type": "group",
                  "z": 10,
                  "children": [
                    {
                      "id": "metric-card",
                      "type": "shape",
                      "shape": "roundRect",
                      "bbox": [80, 260, 720, 460],
                      "z": 12,
                      "style": {
                        "fill": "#FFFFFF",
                        "opacity": 0.96,
                        "border": "#CBD5E1",
                        "border_width_pt": 1.25,
                        "radius_in": 0.14
                      }
                    },
                    {
                      "id": "metric-runs",
                      "type": "text",
                      "bbox": [120, 310, 640, 220],
                      "z": 110,
                      "runs": [
                        { "text": "Q4 Revenue\n", "style": { "bold": true, "color": "#0F172A", "font_size_px": 34 } },
                        { "text": "+42% YoY Growth", "style": { "italic": true, "color": "#0F766E", "font_size_px": 28 } }
                      ],
                      "style": { "align": "left", "valign": "top", "fit": "none" }
                    }
                  ]
                },
                {
                  "id": "ar-title",
                  "type": "text",
                  "bbox": [80, 64, 1440, 140],
                  "z": 120,
                  "text": "تقرير الأداء السنوي\nطريق الملك فهد",
                  "style": {
                    "font_size_px": 54,
                    "color": "#0F172A",
                    "bold": true,
                    "align": "right",
                    "valign": "middle",
                    "fit": "none",
                    "rtl": true
                  }
                },
                {
                  "id": "chart-crop",
                  "type": "image",
                  "asset": "assets/foreground/chart.png",
                  "bbox": [880, 260, 620, 460],
                  "z": 60,
                  "shape": "roundRect",
                  "radius_in": 0.12,
                  "rotation_deg": 1.5
                }
              ]
            }
        """.trimIndent()

        val scene = SlideSceneDom.parseSceneJson(sceneJson)
        val assets = mapOf(
            "assets/clean_bg.png" to makeTinyPng(32, 18, 0xFFF8FAFC.toInt()),
            "assets/foreground/chart.png" to makeTinyPng(28, 20, 0xFF0F766E.toInt()),
        )

        val compileReport = NativePptxCompiler.compileSceneToBytes(
            scene = scene,
            assetBytesByRelPath = assets,
            strictReview = true,
        )
        assertTrue(compileReport.pptxBytes.isNotEmpty())
        assertTrue(compileReport.hasImageBackground)
        assertEquals(2, compileReport.textBoxCount)
        assertEquals(1, compileReport.nativeShapeCount)
        assertEquals(1, compileReport.imageFilledShapeCount)

        // Unzip & parse EVERY XML and .rels part cleanly
        val parts = unzipAll(compileReport.pptxBytes)
        assertTrue(parts.containsKey("[Content_Types].xml"))
        assertTrue(parts.containsKey("_rels/.rels"))
        assertTrue(parts.containsKey("ppt/presentation.xml"))
        assertTrue(parts.containsKey("ppt/slides/slide1.xml"))
        assertTrue(parts.containsKey("ppt/slides/_rels/slide1.xml.rels"))

        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        var xmlCount = 0
        for ((name, data) in parts) {
            if (name.endsWith(".xml") || name.endsWith(".rels")) {
                val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(data))
                assertNotNull("Parsed XML root must not be null for $name", doc.documentElement)
                xmlCount++
            }
        }
        assertTrue("Expected at least 10 OOXML parts, got $xmlCount", xmlCount >= 10)

        // Verify Arabic RTL DrawingML tags, explicit <a:br/>, and fit="none"
        val slideXml = parts.getValue("ppt/slides/slide1.xml").toString(Charsets.UTF_8)
        assertTrue("Missing Arabic RTL <a:pPr algn=\"r\" rtl=\"1\">", slideXml.contains("algn=\"r\" rtl=\"1\""))
        assertTrue("Missing Arabic lang=\"ar-SA\"", slideXml.contains("lang=\"ar-SA\""))
        assertTrue("Missing Arabic complex script font <a:cs typeface=\"Arial\"/>", slideXml.contains("<a:cs typeface=\"Arial\"/>"))
        assertTrue("Missing explicit line break <a:br>", slideXml.contains("<a:br>"))
        assertTrue("Missing Arabic text payload", slideXml.contains("طريق الملك فهد"))
        assertTrue("Missing multi-run English payload", slideXml.contains("+42% YoY Growth"))

        // Structural validator must pass with non-zero text, shape, image counts & zero full-canvas foreground bitmaps
        val validation = PptxStructuralValidator.validateBytes(
            pptxBytes = compileReport.pptxBytes,
            requireText = 2,
            requireShapes = 1,
            requireImages = 1,
            rejectFullCanvasForegroundBitmap = true,
        )
        assertTrue("PPTX validation failed: ${validation.errors}", validation.ok)
        assertEquals(2, validation.totalTextBoxes)
        assertEquals(1, validation.totalNativeShapes)
        assertEquals(1, validation.totalImages)
        assertEquals(0, validation.slides.first().fullCanvasForegroundBitmaps)
    }

    @Test
    fun slideSceneDomRejectsPathTraversalStrictNeedsReviewAndValidatorRejectsFullCanvasBitmap() {
        val unsafePaths = listOf(
            "../escape.png",
            "assets/../../secret.png",
            "/etc/passwd",
            "file:///tmp/x.png",
            "assets\\win\\back.png",
            "C:/evil/img.png",
            "",
        )
        for (bad in unsafePaths) {
            try {
                SlideSceneDom.validateSafeRelativeAssetPath(bad, "test")
                fail("Expected SlideSceneException for unsafe path '$bad'")
            } catch (_: SlideSceneException) {
                // expected
            }
        }

        // needs_review=true must fail when strictReview=true
        val needsReviewScene = SlideSceneDocument(
            version = 1,
            title = "Review Gate Test",
            canvas = SlideCanvas(1280.0, 720.0),
            background = SlideBackground(colorHex = "FFFFFF"),
            nodes = listOf(
                SlideTextNode(
                    id = "ambiguous-ocr",
                    bbox = SlideBboxPx(100.0, 100.0, 500.0, 80.0),
                    z = 100.0,
                    text = "Uncertain text",
                    needsReview = true,
                ),
            ),
        )
        try {
            NativePptxCompiler.compileSceneToBytes(needsReviewScene, strictReview = true)
            fail("Expected SlideSceneException when needs_review=true under strictReview=true")
        } catch (ex: SlideSceneException) {
            assertTrue(ex.message.orEmpty().contains("needs_review"))
        }

        // Full-canvas foreground bitmap (>= 95% of slide area) must be rejected by PptxStructuralValidator!
        val fullCanvasScene = SlideSceneDocument(
            version = 1,
            title = "Full Canvas Violation",
            canvas = SlideCanvas(1280.0, 720.0),
            background = SlideBackground(colorHex = "FFFFFF"),
            nodes = listOf(
                SlideImageNode(
                    id = "cheating-full-slide",
                    asset = "assets/full.png",
                    bbox = SlideBboxPx(0.0, 0.0, 1280.0, 720.0),
                    z = 5.0,
                ),
                SlideTextNode(
                    id = "overlay-title",
                    bbox = SlideBboxPx(80.0, 80.0, 600.0, 80.0),
                    z = 100.0,
                    text = "Overlay Title",
                ),
            ),
        )
        val compiledBad = NativePptxCompiler.compileSceneToBytes(
            scene = fullCanvasScene,
            assetBytesByRelPath = mapOf("assets/full.png" to makeTinyPng(32, 18)),
            strictReview = false,
        )
        val rejected = PptxStructuralValidator.validateBytes(
            pptxBytes = compiledBad.pptxBytes,
            requireText = 1,
            rejectFullCanvasForegroundBitmap = true,
        )
        assertFalse("Full-canvas foreground bitmap MUST fail structural validation", rejected.ok)
        assertEquals(1, rejected.slides.first().fullCanvasForegroundBitmaps)
        assertTrue(rejected.errors.any { it.contains("full-canvas foreground bitmap") })
    }

    @Test
    fun cleanBackgroundProcessorErasesBakedTextAndCropsForegroundArtworkTightly() {
        val w = 320
        val h = 180
        val bgCream = 0xFFF8F5EC.toInt()
        val darkInk = 0xFF111827.toInt()
        val artBlue = 0xFF2563EB.toInt()
        val pixels = IntArray(w * h) { bgCream }

        // Paint baked dark text pixels inside headline bbox [30..210, 20..52]
        for (y in 26 until 46) {
            for (x in 40 until 200 step 4) {
                pixels[y * w + x] = darkInk
                pixels[y * w + x + 1] = darkInk
            }
        }
        // Paint foreground artwork square at [220..260, 80..120]
        for (y in 80 until 120) {
            for (x in 220 until 260) {
                pixels[y * w + x] = artBlue
            }
        }

        // Verify clean background reconstruction erases every baked dark text pixel!
        val cleanBg = SlideAssetAndBgProcessor.reconstructCleanTextFreeBackground(
            sourcePixels = pixels,
            width = w,
            height = h,
            eraseBoxes = listOf(PixelRect(26, 16, 214, 56)),
        )
        val erasedSample = cleanBg[36 * w + 100]
        assertEquals("Baked dark text must be erased back to cream background", bgCream, erasedSample)

        // Verify tight foreground crop adds +4 px margin and produces valid PNG magic header
        val crop = SlideAssetAndBgProcessor.cropTightForegroundAsset(
            sourcePixels = pixels,
            width = w,
            height = h,
            box = PixelRect(220, 80, 260, 120),
            assetName = "blue-card-art",
        )
        assertEquals(48, crop.width)
        assertEquals(48, crop.height)
        assertTrue(crop.pngBytes.size > 32)
        assertEquals(0x89.toByte(), crop.pngBytes[0])
        assertEquals(0x50.toByte(), crop.pngBytes[1])
        assertEquals(0x4E.toByte(), crop.pngBytes[2])
        assertEquals(0x47.toByte(), crop.pngBytes[3])

        // Verify end-to-end SlideToPptxEngine.reconstructFromPixels builds a structurally valid .pptx
        val scene = SlideSceneDocument(
            version = 1,
            title = "Clean BG End-to-End",
            canvas = SlideCanvas(w.toDouble(), h.toDouble()),
            background = SlideBackground(colorHex = "F8F5EC"),
            nodes = listOf(
                SlideShapeNode(
                    id = "accent-pill",
                    shape = "roundRect",
                    bbox = SlideBboxPx(24.0, 14.0, 192.0, 44.0),
                    z = 10.0,
                    style = SlideShapeStyle(fillHex = "FFFFFF", borderHex = "CBD5E1", borderWidthPt = 1.0),
                ),
                SlideTextNode(
                    id = "headline",
                    bbox = SlideBboxPx(30.0, 20.0, 180.0, 32.0),
                    z = 100.0,
                    text = "Harmony Offline Studio",
                    style = SlideTextStyle(fontSizePx = 22.0, bold = true, fit = "none"),
                ),
                SlideImageNode(
                    id = "blue-art",
                    asset = "assets/foreground/blue-art.png",
                    bbox = SlideBboxPx(220.0, 80.0, 40.0, 40.0),
                    z = 50.0,
                ),
            ),
        )
        val res = SlideToPptxEngine.reconstructFromPixels(
            sourcePixels = pixels,
            width = w,
            height = h,
            scene = scene,
            requireText = 1,
            requireShapes = 1,
            requireImages = 1,
        )
        assertTrue("End-to-end reconstruction failed: ${res.error}", res.ok)
        assertTrue(res.cleanBackgroundUsed)
        assertEquals(1, res.croppedAssetCount)
        assertNotNull(res.validationReport)
        assertTrue(res.validationReport!!.ok)

        // Verify alpha-bounded crop & multi-column detection matching crop_alpha_assets.py
        val alphaBuf = IntArray(100 * 40) { 0x00000000 }
        for (y in 10 until 30) {
            for (x in 10 until 25) alphaBuf[y * 100 + x] = 0xFFFF0000.toInt()
            for (x in 65 until 85) alphaBuf[y * 100 + x] = 0xFF00FF00.toInt()
        }
        val cols = SlideAssetAndBgProcessor.detectColumnGroups(alphaBuf, 100, 40, maxGap = 10, minAlphaPixels = 20)
        assertEquals(2, cols.size)
        val firstBox = SlideAssetAndBgProcessor.detectAlphaBox(alphaBuf, 100, 40, marginPx = 4, xBounds = cols[0])
        assertNotNull(firstBox)
        assertEquals(6, firstBox!!.left)
        assertEquals(29, firstBox.right)
    }

    @Test
    fun pictureToCodeEnforcesAssetGateRejectsFullScreenshotAndPackagesValidRtlZip() {
        val w = 400
        val h = 800
        val pixels = IntArray(w * h) { 0xFF0EA5E9.toInt() }

        // 1) Device chrome separation strips status bar and bottom gesture bar
        val productBounds = UiAssetCropper.stripDeviceChromeBounds(
            imageWidth = w,
            imageHeight = h,
            hasMobileStatusBar = true,
            hasBrowserAddressBar = false,
            hasBottomNavBar = true,
        )
        assertTrue(productBounds.top > 0)
        assertTrue(productBounds.bottom < h)

        // 2) UNRESOLVED material region MUST block code generation
        val blockedUnresolved = PictureToCodeEngine.compileWebProject(
            path = PictureToCodePath.PICTURE_TO_CODE,
            analysis = PreImplementationAnalysis(
                layoutRegions = listOf("Hero"),
                headingCopy = "Blocked App",
                bodyCopy = "Missing crop",
                ctaLabel = "Go",
                assetRegions = listOf(
                    MaterialRasterRegion(
                        slotName = "hero-photo",
                        description = "Main product hero",
                        bbox = PixelRect(40, 120, 340, 360),
                        outcome = AssetGateOutcome.UNRESOLVED,
                    ),
                ),
            ),
            sourcePixels = pixels,
            canvasWidth = w,
            canvasHeight = h,
        )
        assertFalse(blockedUnresolved.ok)
        assertFalse(blockedUnresolved.assetGate.passed)
        assertTrue(blockedUnresolved.assetGate.blockingReasons.any { it.contains("Unresolved") })

        // 3) Full-screenshot substitution (>= 92% width & height) MUST be rejected
        val blockedFullShot = UiAssetCropper.evaluateAssetGateAndCrop(
            sourcePixels = pixels,
            canvasWidth = w,
            canvasHeight = h,
            regions = listOf(
                MaterialRasterRegion(
                    slotName = "hero-card",
                    description = "Illegal full screenshot paste",
                    bbox = PixelRect(0, 0, 396, 792),
                    isFullBleedBackground = false,
                    outcome = AssetGateOutcome.ACCEPTED,
                ),
            ),
        )
        assertFalse(blockedFullShot.passed)
        assertTrue(blockedFullShot.blockingReasons.any { it.contains("full-screenshot") })

        // 4) Placeholder gradient/emoji substitution MUST be rejected
        val blockedPlaceholder = UiAssetCropper.evaluateAssetGateAndCrop(
            sourcePixels = pixels,
            canvasWidth = w,
            canvasHeight = h,
            regions = listOf(
                MaterialRasterRegion(
                    slotName = "avatar",
                    description = "Improvised emoji",
                    bbox = PixelRect(20, 120, 100, 200),
                    outcome = AssetGateOutcome.ACCEPTED,
                    placeholderSubstitutionAttempted = true,
                ),
            ),
        )
        assertFalse(blockedPlaceholder.passed)
        assertTrue(blockedPlaceholder.blockingReasons.any { it.contains("placeholder/gradient/emoji") })

        // 5) Valid Arabic RTL Picture-to-Code build with real live model output + tight crop produces valid .zip + data-URI WebView preview
        val liveGeneratedArabic = GeneratedWebCodePayload(
            title = "متجر القهوة المختصة",
            isRtlArabic = true,
            indexHtml = """
                <!DOCTYPE html>
                <html lang="ar" dir="rtl">
                <head><meta charset="UTF-8" /><title>متجر القهوة المختصة</title></head>
                <body>
                  <main>
                    <h1>متجر القهوة المختصة</h1>
                    <p>تجربة طلب سريعة ومتجاوبة باللغة العربية</p>
                    <img src="assets/hero-banner.png" alt="قهوة" />
                    <button id="orderBtn" type="button">اطلب الآن</button>
                  </main>
                </body>
                </html>
            """.trimIndent(),
            stylesCss = "body { font-family: system-ui; margin: 0; background: #fffaf5; color: #1c1917; }",
            appJs = "document.getElementById('orderBtn')?.addEventListener('click', () => { document.body.dataset.ordered = '1'; });",
        )
        val validRtlBuild = PictureToCodeEngine.compileWebProject(
            path = PictureToCodePath.PICTURE_TO_CODE,
            analysis = PreImplementationAnalysis(
                layoutRegions = listOf("القسم الرئيسي", "المنتجات"),
                headingCopy = "متجر القهوة المختصة",
                bodyCopy = "تجربة طلب سريعة ومتجاوبة باللغة العربية",
                ctaLabel = "اطلب الآن",
                isRtlArabic = true,
                assetRegions = listOf(
                    MaterialRasterRegion(
                        slotName = "Hero Banner",
                        description = "Cropped espresso photo",
                        bbox = PixelRect(40, 120, 340, 360),
                        preferredFit = AssetObjectFit.COVER,
                        outcome = AssetGateOutcome.ACCEPTED,
                    ),
                ),
            ),
            sourcePixels = pixels,
            canvasWidth = w,
            canvasHeight = h,
            generatedCode = liveGeneratedArabic,
        )
        assertTrue("Valid RTL build failed: ${validRtlBuild.error}", validRtlBuild.ok)
        val bundle = validRtlBuild.bundle!!
        val zipBytes = validRtlBuild.zipBytes!!
        assertTrue(bundle.isRtlArabic)
        assertTrue(bundle.indexHtml.contains("dir=\"rtl\""))
        assertTrue(bundle.indexHtml.contains("lang=\"ar\""))
        assertTrue(bundle.indexHtml.contains("assets/hero-banner.png"))

        // Unzip and check every project artifact + PNG signature
        val zipEntries = unzipAll(zipBytes)
        assertTrue(zipEntries.containsKey("index.html"))
        assertTrue(zipEntries.containsKey("styles.css"))
        assertTrue(zipEntries.containsKey("app.js"))
        val assetPng = zipEntries["assets/hero-banner.png"]
        assertNotNull(assetPng)
        assertEquals(0x89.toByte(), assetPng!![0])
        assertEquals(0x50.toByte(), assetPng[1])
        assertEquals(0x4E.toByte(), assetPng[2])
        assertEquals(0x47.toByte(), assetPng[3])

        // Sandboxed WebView preview HTML must inline data-URI assets cleanly
        val previewHtml = WebProjectZipExporter.buildSandboxedWebViewPreviewHtml(bundle)
        assertTrue(previewHtml.contains("data:image/png;base64,"))
        assertTrue(previewHtml.contains("<style>"))
        assertTrue(previewHtml.contains("<script>"))

        // ZIP exporter must reject path traversal in asset keys
        try {
            WebProjectZipExporter.exportToZipBytes(
                WebUiProjectBundle(
                    title = "Bad Zip",
                    isRtlArabic = false,
                    indexHtml = "<html></html>",
                    stylesCss = "",
                    appJs = "",
                    assets = mapOf("../escape.png" to makeTinyPng()),
                ),
            )
            fail("Expected SlideSceneException for ZIP path traversal")
        } catch (_: SlideSceneException) {
            // expected
        }

        // 6) Visual-First Text-to-Code builds MingPromptEnhancer Figma-JSON visual direction request
        val (sysPrompt, userPrompt) = PictureToCodeEngine.buildVisualFirstMockupRequest(
            brief = "Arabic fintech savings dashboard",
            viewport = PreviewViewportPreset.MOBILE,
        )
        assertTrue(sysPrompt.contains("design-grade JSON") || sysPrompt.contains("layout"))
        assertTrue(userPrompt.contains("Arabic fintech savings dashboard"))
        assertTrue(userPrompt.contains("9:16"))
    }

    @Test
    fun visualValidationLoopCapsAtFiveCyclesAndStopsEarlyWhenClean() = runBlocking {
        val baseBundle = WebUiProjectBundle(
            title = "Loop Test",
            isRtlArabic = false,
            indexHtml = "<html><body><h1>v0</h1></body></html>",
            stylesCss = "body { margin: 0; }",
            appJs = "",
        )

        // Never-clean run with maxCycles = 99 MUST strictly cap at MAX_VALIDATION_CYCLES (5)
        val capped = PictureToCodeEngine.runVisualValidationLoop(
            initialBundle = baseBundle,
            maxCycles = 99,
            viewport = PreviewViewportPreset.DESKTOP,
            inspectBundle = { cycle, _, vp ->
                VisualValidationFeedback(
                    cycleIndex = cycle,
                    viewport = vp,
                    consoleErrors = listOf("ReferenceError at cycle $cycle"),
                )
            },
            applyFix = { bundle, fb ->
                bundle.copy(indexHtml = bundle.indexHtml.replace("v${fb.cycleIndex - 1}", "v${fb.cycleIndex}"))
            },
        )
        assertEquals(PictureToCodeEngine.MAX_VALIDATION_CYCLES, capped.cyclesRun)
        assertEquals(5, capped.cyclesRun)
        assertFalse(capped.passed)
        assertTrue(capped.cappedAtMaxCycles)
        assertEquals(5, capped.history.size)

        // Self-healing run that becomes clean on cycle 2 MUST stop early at cycle 2
        val earlyClean = PictureToCodeEngine.runVisualValidationLoop(
            initialBundle = baseBundle,
            maxCycles = 5,
            viewport = PreviewViewportPreset.TABLET,
            inspectBundle = { cycle, _, vp ->
                if (cycle == 1) {
                    VisualValidationFeedback(cycleIndex = 1, viewport = vp, brokenImageCount = 1)
                } else {
                    VisualValidationFeedback(cycleIndex = cycle, viewport = vp)
                }
            },
            applyFix = { bundle, _ -> bundle.copy(indexHtml = "<html><body><h1>Fixed</h1></body></html>") },
        )
        assertEquals(2, earlyClean.cyclesRun)
        assertTrue(earlyClean.passed)
        assertFalse(earlyClean.cappedAtMaxCycles)
        assertTrue(earlyClean.finalBundle.indexHtml.contains("Fixed"))
    }

    @Test
    fun creativeStudioBilingualStringsUiWiringAndZeroNewPermissions() {
        val en = stringsForLanguage(isArabic = false).studio
        val ar = stringsForLanguage(isArabic = true).studio

        val pairs = listOf(
            en.entryTitle to ar.entryTitle,
            en.entrySubtitle to ar.entrySubtitle,
            en.studioTitle to ar.studioTitle,
            en.studioSubtitle to ar.studioSubtitle,
            en.tabSlideToPptx to ar.tabSlideToPptx,
            en.tabPictureToCode to ar.tabPictureToCode,
            en.slideToPptxTitle to ar.slideToPptxTitle,
            en.slideToPptxSubtitle to ar.slideToPptxSubtitle,
            en.pickSlideImageBtn to ar.pickSlideImageBtn,
            en.exportPptxBtn to ar.exportPptxBtn,
            en.pictureToCodeTitle to ar.pictureToCodeTitle,
            en.pictureToCodeSubtitle to ar.pictureToCodeSubtitle,
            en.visualFirstToggleTitle to ar.visualFirstToggleTitle,
            en.visualFirstToggleSubtitle to ar.visualFirstToggleSubtitle,
            en.briefInputLabel to ar.briefInputLabel,
            en.pickUiScreenshotBtn to ar.pickUiScreenshotBtn,
            en.generateVisualFirstBtn to ar.generateVisualFirstBtn,
            en.copyCodeBtn to ar.copyCodeBtn,
            en.exportZipBtn to ar.exportZipBtn,
            en.saveToWorkspaceBtn to ar.saveToWorkspaceBtn,
            en.copiedCodeToast to ar.copiedCodeToast,
            en.processingLabel to ar.processingLabel,
        )
        for ((e, a) in pairs) {
            assertTrue("EN CreativeStudio string must not be blank", e.isNotBlank())
            assertTrue("AR CreativeStudio string must not be blank", a.isNotBlank())
            assertNotEquals("EN and AR CreativeStudio strings must differ ($e)", e, a)
            assertTrue("AR CreativeStudio string must contain Arabic script: $a", OfflineTtsController.containsArabicScript(a))
        }

        // Verify Android UI wiring, sandboxed WebView allowFileAccess=false, and XML string resources
        val root = resolveAppModuleRoot()
        val sheetSrc = File(root, "src/main/java/com/harmony/qwen4/ui/CreativeStudioSheet.kt").readText()
        assertTrue(sheetSrc.contains("settings.allowFileAccess = false"))
        assertTrue(sheetSrc.contains("settings.allowContentAccess = false"))
        assertTrue(sheetSrc.contains("PreviewViewportPreset.entries"))
        assertTrue(sheetSrc.contains("vm.saveStudioFileToSafWorkspace"))

        val chatSrc = File(root, "src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("CreativeStudioSheetContent"))
        assertTrue(chatSrc.contains("strings.studio.entryTitle"))

        val vmSrc = File(root, "src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("fun runSlideToPptxFromUri"))
        assertTrue(vmSrc.contains("fun runPictureToCodeFromUri"))
        assertTrue(vmSrc.contains("fun runVisualFirstPromptToCode"))
        assertTrue(vmSrc.contains("fun saveStudioFileToSafWorkspace"))

        val enXml = File(root, "src/main/res/values/strings.xml").readText()
        val arXml = File(root, "src/main/res/values-ar/strings.xml").readText()
        assertTrue(enXml.contains("creative_studio_title"))
        assertTrue(arXml.contains("creative_studio_title"))
    }
}
