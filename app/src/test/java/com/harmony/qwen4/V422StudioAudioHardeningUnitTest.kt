// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.BargeInFrameCounter
import com.harmony.qwen4.data.BoundedEpochPcmQueue
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsTurnCoordinator
import com.harmony.qwen4.data.PngProvenanceWriter
import com.harmony.qwen4.data.SafeThreadResourceReleaser
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.image.ArabicTypographyHarmonizer
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.studio.AssetGateOutcome
import com.harmony.qwen4.studio.MaterialRasterRegion
import com.harmony.qwen4.studio.PictureToCodeEngine
import com.harmony.qwen4.studio.PixelRect
import com.harmony.qwen4.studio.SlideAssetAndBgProcessor
import com.harmony.qwen4.studio.SlideBackground
import com.harmony.qwen4.studio.SlideBboxPx
import com.harmony.qwen4.studio.SlideCanvas
import com.harmony.qwen4.studio.SlideImageNode
import com.harmony.qwen4.studio.SlideSceneDocument
import com.harmony.qwen4.studio.SlideShapeNode
import com.harmony.qwen4.studio.SlideTextNode
import com.harmony.qwen4.studio.SlideTextStyle
import com.harmony.qwen4.studio.SlideToPptxEngine
import com.harmony.qwen4.studio.UiAssetCropper
import com.harmony.qwen4.studio.WebProjectZipExporter
import com.harmony.qwen4.studio.WebUiProjectBundle
import com.harmony.qwen4.video.AdaptiveVideoKeyframeSelector
import com.harmony.qwen4.video.CandidateVideoFrame
import com.harmony.qwen4.video.FrameVisualSignature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Unit regression suite for v4.2.2 Android Batch A-3:
 * - #240.4 OfflineTtsController: API 23+ onStop, listener-before-initialized, generation guards, serialized completion
 * - #240.5 SlideToPptxEngine / SlideAssetAndBgProcessor: 64-bit pixel/PNG cap <= 64 MiB, finite bbox, canvas rescale,
 *          >2048px downscale, delete invalid .pptx on validation failure, Arabic RTL fallback geometry
 * - #240.6 PictureToCodeEngine / UiAssetCropper / WebProjectZipExporter: strip <think>, cap asset_regions,
 *          disambiguate non-ASCII/Arabic slot names, replace existing dir=, inline ./styles.css ./app.js ./assets/...
 * - #240.7 PngProvenanceWriter: require IDAT, 64 MiB cap, rethrow CancellationException/Error, atomic move without
 *          destructive overwrite, strip legacy tEXt/zTXt XMP, DOM/NS XMP verify vs CDATA/namespace spoof, surrogate-safe take(64)
 * - #242.4 OfflineAudioOrchestrator.parsePcm16Wav: 64-bit Long chunk arithmetic preventing Int.MAX_VALUE wrap
 * - #242.10 WaraqaOcrService: rethrow CancellationException in ocrLeasePrepareHook & both recognizePdf overloads
 * - #242.11 + #354 + #356 FullDuplexVoiceSession: barge-in frame counter serialization, atomic poll+busy drain guard,
 *          deferred release when worker thread outlives join timeout
 * - #243.7 + #323 ImageOrchestrator & ArabicTypographyHarmonizer: suspend F2 OCR callbacks & fellBackToHarfBuzz honesty
 * - #241.4 AdaptiveVideoKeyframeSelector & MediaEncoder: overflow-safe durationMs * 1_000L, NaN guards, 0x0 guards, try/finally recycle
 */
class V422StudioAudioHardeningUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun writePngChunk(dos: DataOutputStream, type: String, data: ByteArray) {
        dos.writeInt(data.size)
        val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
        dos.write(typeBytes)
        dos.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        dos.writeInt(crc)
    }

    private fun buildTestPng(
        includeIdat: Boolean = true,
        extraChunksBeforeIdat: List<Pair<String, ByteArray>> = emptyList(),
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val dos = DataOutputStream(out)
        dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        writePngChunk(dos, "IHDR", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0))
        for ((type, data) in extraChunksBeforeIdat) {
            writePngChunk(dos, type, data)
        }
        if (includeIdat) {
            val def = Deflater().apply {
                setInput(byteArrayOf(0, 0x10, 0x20, 0x30))
                finish()
            }
            val buf = ByteArray(64)
            val n = def.deflate(buf)
            def.end()
            writePngChunk(dos, "IDAT", buf.copyOf(n))
        }
        writePngChunk(dos, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun buildRawItxtXmpPayload(xmpText: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(PngProvenanceWriter.XMP_ITXT_KEYWORD.toByteArray(Charsets.ISO_8859_1))
        out.write(0) // keyword NUL
        out.write(0) // compression flag = 0
        out.write(0) // compression method = 0
        out.write(0) // lang tag NUL
        out.write(0) // translated keyword NUL
        out.write(xmpText.toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    // =========================================================================
    // 1. #240.4 OfflineTtsController: onStop, listener-before-init, generations, serialized completion
    // =========================================================================

    @Test
    fun offlineTtsCoordinatorPreventsStaleInitRaceAndSerializesCompletionExactlyOnce() {
        val coord = OfflineTtsTurnCoordinator()

        // Cold enqueue creates engine gen 1 and keeps initialized == false until listener attaches
        val turn1 = coord.beginTurn(messageId = "msg-1", streamEnded = false)
        val plan1 = coord.enqueueOrReserve(
            expectedTurnGen = turn1,
            messageId = "msg-1",
            spoken = "Hello world.",
            flushFirst = false,
            splitChunks = { listOf(it) },
        )
        assertTrue(plan1 is OfflineTtsTurnCoordinator.EnqueuePlan.QueuedPendingInit)
        val gen1 = (plan1 as OfflineTtsTurnCoordinator.EnqueuePlan.QueuedPendingInit).engineGeneration
        assertTrue(plan1.shouldCreateEngine)
        assertFalse("Must stay uninitialized until listener is attached", coord.isInitialized)

        // Shutdown before gen1 init finishes -> stale onInit MUST be rejected and never publish initialized=true
        coord.shutdownEngine()
        val stalePublish = coord.publishInitializedAfterListenerAttached(gen1) { listOf(it) }
        assertTrue(stalePublish is OfflineTtsTurnCoordinator.InitPublishResult.StaleEngine)
        assertFalse(coord.isInitialized)
        assertFalse("Stale onInitFailed must be ignored", coord.onInitFailed(gen1))

        // Start a fresh streaming turn on engine gen 2 and test concurrent completion serialization
        val turn2 = coord.beginTurn(messageId = "live-2", streamEnded = false)
        val plan2 = coord.enqueueOrReserve(
            expectedTurnGen = turn2,
            messageId = "live-2",
            spoken = "Sentence one.",
            flushFirst = false,
            splitChunks = { listOf(it) },
        ) as OfflineTtsTurnCoordinator.EnqueuePlan.QueuedPendingInit
        val gen2 = plan2.engineGeneration
        assertNotEquals(gen1, gen2)

        val ready = coord.publishInitializedAfterListenerAttached(gen2) { listOf(it) }
        assertTrue(ready is OfflineTtsTurnCoordinator.InitPublishResult.Ready)
        val readyState = ready as OfflineTtsTurnCoordinator.InitPublishResult.Ready
        assertTrue(coord.isInitialized)
        assertEquals(1, readyState.utterances.size)
        assertFalse(readyState.shouldCompleteTurnNow)
        val uttId = readyState.utterances.single().utteranceId

        // Stale engine gen1 callback for the same utteranceId MUST be ignored
        assertFalse(coord.onUtteranceFinished(uttId, gen1))
        assertEquals(1, coord.pendingUtteranceCount)

        // Concurrent race between markStreamingTurnComplete() and onUtteranceFinished() (including onStop)
        // MUST trigger completion EXACTLY ONCE across 200 iterations!
        repeat(200) { iter ->
            val raceCoord = OfflineTtsTurnCoordinator()
            val t = raceCoord.beginTurn(messageId = "race-$iter", streamEnded = false)
            val initPlan = raceCoord.enqueueOrReserve(t, "race-$iter", "Chunk $iter", false) { listOf(it) }
                as OfflineTtsTurnCoordinator.EnqueuePlan.QueuedPendingInit
            val pub = raceCoord.publishInitializedAfterListenerAttached(initPlan.engineGeneration) { listOf(it) }
                as OfflineTtsTurnCoordinator.InitPublishResult.Ready
            val id = pub.utterances.single().utteranceId

            val gate = CountDownLatch(1)
            val completions = AtomicInteger(0)
            val t1 = Thread {
                gate.await()
                if (raceCoord.markStreamingTurnComplete()) completions.incrementAndGet()
            }
            val t2 = Thread {
                gate.await()
                if (raceCoord.onUtteranceFinished(id, initPlan.engineGeneration)) completions.incrementAndGet()
            }
            t1.start()
            t2.start()
            gate.countDown()
            t1.join(1_000L)
            t2.join(1_000L)
            assertEquals("Iteration $iter must fire onAllSpoken exactly once", 1, completions.get())
        }

        // Source-level contract checks on OfflineTtsController.kt
        val ttsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/OfflineTtsController.kt").readText()
        assertTrue(
            "OfflineTtsController must override API 23+ onStop(utteranceId, interrupted)",
            ttsSrc.contains("override fun onStop(utteranceId: String?, interrupted: Boolean)"),
        )
        val listenerIdx = ttsSrc.indexOf("eng.setOnUtteranceProgressListener(")
        val publishIdx = ttsSrc.indexOf("turnCoordinator.publishInitializedAfterListenerAttached(")
        assertTrue(
            "UtteranceProgressListener must be registered BEFORE publishing initialized = true",
            listenerIdx > 0 && publishIdx > listenerIdx,
        )
    }

    // =========================================================================
    // 2. #240.5 SlideToPptxEngine & SlideAssetAndBgProcessor Hardening
    // =========================================================================

    @Test
    fun slideToPptxEnforces64BitCapFiniteBboxCanvasRescaleInvalidFileCleanupAndRtlFallback() {
        // 1) 64-bit pixel & 64 MiB raw PNG cap catches Int32 overflow (65536*65536 == 0 in Int32!)
        assertNull(SlideAssetAndBgProcessor.computeCheckedPixelCount(65536, 65536))
        assertNull(SlideAssetAndBgProcessor.computeCheckedRawPngBytes(4096, 4096)) // 67,112,960 > 64 MiB
        assertNotNull(SlideAssetAndBgProcessor.computeCheckedRawPngBytes(2048, 2048))

        try {
            SlideAssetAndBgProcessor.encodeRgbaPng(IntArray(4), 65536, 65536)
            fail("Expected IllegalArgumentException for Int32-overflowing PNG dimensions")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // 2) >2048px downscaling math
        assertEquals(2048 to 1024, SlideToPptxEngine.computeBoundedSlideDimensions(4096, 2048))
        assertEquals(1024 to 2048, SlideToPptxEngine.computeBoundedSlideDimensions(1500, 3000))
        assertEquals(1280 to 720, SlideToPptxEngine.computeBoundedSlideDimensions(1280, 720))

        // 3) Finite SlideBboxPx guard never crashes on NaN / Infinity
        val nanRect = SlideToPptxEngine.bboxToPixelRect(
            SlideBboxPx(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e300),
            w = 320,
            h = 180,
            pad = 4,
        )
        assertTrue(nanRect.left in 0 until 320)
        assertTrue(nanRect.top in 0 until 180)
        assertTrue(nanRect.right in (nanRect.left + 1)..320)
        assertTrue(nanRect.bottom in (nanRect.top + 1)..180)

        // 4) Rescaling scene.canvas (1920x1080) -> actual source pixels (320x180)
        val w = 320
        val h = 180
        val pixels = IntArray(w * h) { 0xFFF8FAFC.toInt() }
        val scaledScene = SlideSceneDocument(
            version = 1,
            title = "Rescaled Slide",
            canvas = SlideCanvas(1920.0, 1080.0),
            background = SlideBackground(colorHex = "F8FAFC"),
            nodes = listOf(
                SlideShapeNode(
                    id = "card",
                    shape = "roundRect",
                    bbox = SlideBboxPx(120.0, 120.0, 960.0, 360.0),
                    z = 10.0,
                ),
                SlideTextNode(
                    id = "headline",
                    bbox = SlideBboxPx(180.0, 180.0, 840.0, 240.0),
                    z = 100.0,
                    text = "Scaled Headline",
                    style = SlideTextStyle(fontSizePx = 48.0),
                ),
                SlideImageNode(
                    id = "thumb",
                    asset = "assets/foreground/thumb.png",
                    bbox = SlideBboxPx(1200.0, 180.0, 480.0, 480.0),
                    z = 50.0,
                ),
            ),
        )
        val scaledRes = SlideToPptxEngine.reconstructFromPixels(
            sourcePixels = pixels,
            width = w,
            height = h,
            scene = scaledScene,
            requireText = 1,
            requireShapes = 1,
            requireImages = 1,
        )
        assertTrue("Rescaled scene reconstruction failed: ${scaledRes.error}", scaledRes.ok)
        val outText = scaledRes.scene!!.nodes.filterIsInstance<SlideTextNode>().single()
        assertEquals(30.0, outText.bbox.x, 1.0) // 180 / 6
        assertEquals(30.0, outText.bbox.y, 1.0) // 180 / 6
        assertEquals(140.0, outText.bbox.width, 1.0) // 840 / 6

        // 5) Invalid .pptx file MUST be deleted from disk when !valReport.ok
        val invalidOutFile = Files.createTempFile("harmony_invalid_slide", ".pptx").toFile()
        try {
            val failedRes = SlideToPptxEngine.reconstructFromPixels(
                sourcePixels = pixels,
                width = w,
                height = h,
                scene = scaledScene,
                outputFile = invalidOutFile,
                requireText = 5, // scene only has 1 text node -> validator fails
            )
            assertFalse(failedRes.ok)
            assertNull(failedRes.outputFile)
            assertFalse("Invalid .pptx MUST be deleted when !valReport.ok", invalidOutFile.exists())
        } finally {
            invalidOutFile.delete()
        }

        // 6) Arabic RTL fallback layout puts body card/text on the RIGHT and visual on the LEFT
        val rtlFallback = SlideToPptxEngine.buildDeterministicFallbackScene(
            width = 1280,
            height = 720,
            title = "عرض عربي",
            ocrText = "العنوان الرئيسي\nالنقطة الأولى من الشرح العربي",
        )
        val bodyCard = rtlFallback.nodes.filterIsInstance<SlideShapeNode>().first { it.id == "body-card" }
        val bodyText = rtlFallback.nodes.filterIsInstance<SlideTextNode>().first { it.id == "slide-body" }
        val visual = rtlFallback.nodes.filterIsInstance<SlideImageNode>().first { it.id == "slide-visual" }
        assertTrue("RTL body-card must sit to the right of slide-visual", bodyCard.bbox.x > visual.bbox.x + visual.bbox.width)
        assertTrue("RTL slide-body must sit inside right-hand body-card", bodyText.bbox.x > bodyCard.bbox.x)
        assertTrue("RTL slide-visual must sit on the left half", visual.bbox.x < 1280.0 * 0.2)
    }

    // =========================================================================
    // 3. #240.6 PictureToCodeEngine, UiAssetCropper, WebProjectZipExporter
    // =========================================================================

    @Test
    fun pictureToCodeStripsThinkCapsRegionsDisambiguatesArabicSlotsReplacesDirAndInlinesDotSlash() {
        // 1) Strip <think>{...}</think> before JSON extraction
        val rawWithThink = """
            <think>
            Let's plan the layout: {"draft": true, "notes": "ignore this brace block"}
            </think>
            ```json
            {
              "title": "تطبيق القهوة",
              "is_rtl_arabic": true,
              "index_html": "<!DOCTYPE html><html dir=\"ltr\"><head><link rel=\"stylesheet\" href=\"./styles.css\" /></head><body><main><h1>قهوة مختصة</h1><img src=\"./assets/hero.png\" /></main><script src=\"./app.js\"></script></body></html>",
              "styles_css": "body { background: url('./assets/hero.png'); }",
              "app_js": "console.log('ok');",
              "asset_regions": [
                ${(1..45).joinToString(",") { i -> """{"slot_name":"card-$i","bbox":[10,10,80,80],"fit":"cover"}""" }}
              ]
            }
            ```
        """.trimIndent()
        val parsed = PictureToCodeEngine.parseLiveModelWebOutput(rawWithThink, 400, 800)
        assertNotNull("Must parse JSON cleanly even when <think> contains braces", parsed)
        assertEquals("تطبيق القهوة", parsed!!.title)
        // 2) Capped asset_regions
        assertEquals(PictureToCodeEngine.MAX_ASSET_REGIONS, parsed.assetRegions.size)
        // 3) Replaced dir="ltr" -> dir="rtl" without duplicating dir=
        assertTrue(parsed.indexHtml.contains("dir=\"rtl\""))
        assertFalse("Must replace existing dir=\"ltr\" instead of duplicating", parsed.indexHtml.contains("dir=\"ltr\""))
        val dirAttrCount = Regex("""\bdir\s*=""", RegexOption.IGNORE_CASE).findAll(parsed.indexHtml).count()
        assertEquals("Expected single dir attribute on <html>", 1, dirAttrCount)

        // 4) Arabic / non-ASCII slot names disambiguate cleanly instead of colliding as "asset"
        val arSlot1 = UiAssetCropper.sanitizeSlotName("صورة رئيسية")
        val arSlot2 = UiAssetCropper.sanitizeSlotName("شعار المتجر")
        val arMixed1 = UiAssetCropper.sanitizeSlotName("بطاقة 1")
        val arMixed2 = UiAssetCropper.sanitizeSlotName("صورة 1")
        assertNotEquals(arSlot1, arSlot2)
        assertNotEquals(arMixed1, arMixed2)
        assertTrue(arSlot1.matches(Regex("[a-z0-9_-]+")))
        assertTrue(arSlot2.matches(Regex("[a-z0-9_-]+")))

        val pixels = IntArray(400 * 400) { 0xFF334155.toInt() }
        val arGate = UiAssetCropper.evaluateAssetGateAndCrop(
            sourcePixels = pixels,
            canvasWidth = 400,
            canvasHeight = 400,
            regions = listOf(
                MaterialRasterRegion("صورة رئيسية", "Hero", PixelRect(10, 10, 120, 120), outcome = AssetGateOutcome.ACCEPTED),
                MaterialRasterRegion("شعار المتجر", "Logo", PixelRect(150, 10, 260, 120), outcome = AssetGateOutcome.ACCEPTED),
            ),
        )
        assertTrue("Distinct Arabic slots must NOT collide as 'asset': ${arGate.blockingReasons}", arGate.passed)
        assertEquals(2, arGate.resolvedAssets.size)

        // 5) ./styles.css, ./app.js, and ./assets/hero.png inlining in preview HTML
        val preview = WebProjectZipExporter.buildSandboxedWebViewPreviewHtml(
            WebUiProjectBundle(
                title = "Preview",
                isRtlArabic = true,
                indexHtml = parsed.indexHtml,
                stylesCss = parsed.stylesCss,
                appJs = parsed.appJs,
                assets = mapOf("assets/hero.png" to buildTestPng()),
            ),
        )
        assertTrue("Must inline ./styles.css", preview.contains("<style>"))
        assertTrue("Must inline ./app.js", preview.contains("<script>"))
        assertFalse("Must NOT leave broken ./data:image/png;base64 prefix", preview.contains("./data:image/png;base64,"))
        assertTrue("Must inline ./assets/hero.png cleanly", preview.contains("src=\"data:image/png;base64,"))
        assertTrue("Must inline CSS ./assets/hero.png cleanly", preview.contains("url('data:image/png;base64,"))
    }

    // =========================================================================
    // 4. #240.7 PngProvenanceWriter Hardening
    // =========================================================================

    @Test
    fun pngProvenanceWriterRequiresIdatStripsLegacyXmpBlocksSpoofsAndPreservesSurrogates() {
        // 1) Header-only PNG (IHDR + IEND, zero IDAT) MUST be rejected
        val noIdatPng = buildTestPng(includeIdat = false)
        assertFalse(PngProvenanceWriter.verifyPngProvenance(noIdatPng).validPng)
        try {
            PngProvenanceWriter.injectTrainedAlgorithmicMedia(noIdatPng)
            fail("Expected IllegalArgumentException for PNG without IDAT")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // 2) Legacy tEXt and zTXt XMP chunks are stripped on injection
        val legacyTextPayload = (PngProvenanceWriter.XMP_ITXT_KEYWORD + "\u0000legacy-xmp").toByteArray(Charsets.ISO_8859_1)
        val legacyZtxtPayload = (PngProvenanceWriter.XMP_ITXT_KEYWORD + "\u0000\u0000fake-z").toByteArray(Charsets.ISO_8859_1)
        val pngWithLegacy = buildTestPng(
            includeIdat = true,
            extraChunksBeforeIdat = listOf(
                "tEXt" to legacyTextPayload,
                "zTXt" to legacyZtxtPayload,
            ),
        )
        val stamped = PngProvenanceWriter.injectTrainedAlgorithmicMedia(pngWithLegacy, modelLabel = "FLUX.2")
        val verified = PngProvenanceWriter.verifyPngProvenance(stamped)
        assertTrue(verified.validPng)
        assertTrue(verified.hasTrainedAlgorithmicMediaXmp)
        assertEquals(listOf("IHDR", "iTXt", "IDAT", "IEND"), verified.chunkTypes)

        // 3) CDATA spoof, comment spoof, spoofed namespace, and DOCTYPE MUST fail verification
        val cdataSpoofXmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
             <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
              <rdf:Description rdf:about="" xmlns:dc="http://purl.org/dc/elements/1.1/">
               <dc:description><![CDATA[iptcExt:DigitalSourceType="${PngProvenanceWriter.IPTC_DIGITAL_SOURCE_TYPE_AI}"]]></dc:description>
              </rdf:Description>
             </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        val cdataSpoofPng = buildTestPng(extraChunksBeforeIdat = listOf("iTXt" to buildRawItxtXmpPayload(cdataSpoofXmp)))
        val cdataRes = PngProvenanceWriter.verifyPngProvenance(cdataSpoofPng)
        assertTrue(cdataRes.validPng)
        assertFalse("CDATA spoof MUST NOT pass XMP provenance check", cdataRes.hasTrainedAlgorithmicMediaXmp)

        val spoofedNsXmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
             <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
              <rdf:Description rdf:about="" xmlns:iptcExt="http://evil.invalid/ns/"
               iptcExt:DigitalSourceType="${PngProvenanceWriter.IPTC_DIGITAL_SOURCE_TYPE_AI}"/>
             </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        val nsSpoofPng = buildTestPng(extraChunksBeforeIdat = listOf("iTXt" to buildRawItxtXmpPayload(spoofedNsXmp)))
        assertFalse("Spoofed namespace MUST NOT pass XMP provenance check", PngProvenanceWriter.verifyPngProvenance(nsSpoofPng).hasTrainedAlgorithmicMediaXmp)

        val doctypeXmp = """<!DOCTYPE foo [<!ENTITY xxe "bar">]><x:xmpmeta xmlns:x="adobe:ns:meta/"/>"""
        assertFalse(PngProvenanceWriter.verifyXmpHasTrainedAlgorithmicMedia(doctypeXmp))

        // Valid alternate prefix bound to real IPTC_EXT_NAMESPACE passes cleanly
        val altPrefixXmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
             <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
              <rdf:Description rdf:about="" xmlns:ie="${PngProvenanceWriter.IPTC_EXT_NAMESPACE}">
               <ie:DigitalSourceType>${PngProvenanceWriter.IPTC_DIGITAL_SOURCE_TYPE_AI}</ie:DigitalSourceType>
              </rdf:Description>
             </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        assertTrue(PngProvenanceWriter.verifyXmpHasTrainedAlgorithmicMedia(altPrefixXmp))

        // 4) Surrogate-safe take(64) + stripping 0xFFFE, 0xFFFF, and lone surrogates
        val emoji = "\uD83D\uDE80" // rocket emoji (2 UTF-16 code units)
        val boundaryLabel = "a".repeat(63) + emoji + "tail"
        val truncated = PngProvenanceWriter.takeUtf16Safe(boundaryLabel, 64)
        assertEquals(63, truncated.length)
        assertFalse(Character.isHighSurrogate(truncated.last()))

        val xmpWithBadChars = PngProvenanceWriter.buildXmpPacket(
            creatorTool = "Tool\uFFFE\uFFFF\uD800\uDC00Valid",
            modelLabel = boundaryLabel + "\uFFFE\uFFFF",
        )
        assertFalse(xmpWithBadChars.contains('\uFFFE'))
        assertFalse(xmpWithBadChars.contains('\uFFFF'))
        assertTrue("Escaped XMP must remain valid namespace-verified XML 1.0", PngProvenanceWriter.verifyXmpHasTrainedAlgorithmicMedia(xmpWithBadChars))

        // 5) Failed atomic move never truncates/destroys destination PNG
        val destFile = Files.createTempFile("harmony_prov_keep", ".png").toFile()
        val missingTmp = File(destFile.parentFile, "${destFile.name}.nonexistent.tmp")
        try {
            val orig = buildTestPng()
            destFile.writeBytes(orig)
            assertFalse(PngProvenanceWriter.moveAtomicallyWithoutDestructiveOverwrite(missingTmp, destFile))
            assertArrayEquals("Original PNG bytes must remain untouched on failed move", orig, destFile.readBytes())

            assertTrue(PngProvenanceWriter.injectTrainedAlgorithmicMediaInPlace(destFile, modelLabel = "FLUX.2"))
            assertTrue(PngProvenanceWriter.verifyPngProvenance(destFile.readBytes()).hasTrainedAlgorithmicMediaXmp)
        } finally {
            destFile.delete()
        }

        // Source-level verification of 64 MiB cap and CancellationException/Error rethrow
        val provSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/PngProvenanceWriter.kt").readText()
        assertTrue(provSrc.contains("len > MAX_PNG_BYTES"))
        assertTrue(provSrc.contains("catch (ce: CancellationException)"))
        assertTrue(provSrc.contains("catch (err: Error)"))
    }

    // =========================================================================
    // 5. #242.4 OfflineAudioOrchestrator.parsePcm16Wav 64-bit Overflow Guard
    // =========================================================================

    @Test
    fun parsePcm16WavRejectsInt32OverflowChunkSizesWithoutCrash() {
        // 1) Unknown chunk claiming chunkSize = Int.MAX_VALUE (0x7FFFFFFF) wraps negative in 32-bit arithmetic
        val badChunkWav = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(56)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("JUNK".toByteArray(Charsets.US_ASCII))
            putInt(Int.MAX_VALUE) // bodyStart(20) + 0x7FFFFFFF overflows Int32!
        }.array()
        assertNull(OfflineAudioOrchestrator.parsePcm16Wav(badChunkWav))

        // 2) Valid fmt chunk + data chunk claiming chunkSize = Int.MAX_VALUE (dataOffset + dataLength overflows Int32!)
        val badDataWav = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(56)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(16_000)
            putInt(32_000)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(Int.MAX_VALUE)
        }.array()
        assertNull(OfflineAudioOrchestrator.parsePcm16Wav(badDataWav))

        // 3) Valid PCM16 WAV still parses cleanly
        val goodWav = OfflineAudioOrchestrator.encodePcm16MonoToWavBytes(shortArrayOf(100, -100, 200, -200), 16_000)
        val parsed = OfflineAudioOrchestrator.parsePcm16Wav(goodWav)
        assertNotNull(parsed)
        assertEquals(16_000, parsed!!.sampleRateHz)
        assertEquals(8, parsed.dataLength)
    }

    // =========================================================================
    // 6. #242.10 WaraqaOcrService CancellationException Propagation
    // =========================================================================

    @Test
    fun waraqaOcrServiceRethrowsCancellationExceptionInLeaseHookAndBothRecognizePdfOverloads() = runBlocking {
        try {
            WaraqaOcrService.setOcrLeaseHooks(
                prepare = { _ -> throw CancellationException("simulated-lease-cancel") },
                complete = null,
            )
            var caughtCancel = false
            try {
                WaraqaOcrService.recognizeVlocrRgba(
                    vlocrModelPath = "/nonexistent/vlocr.q4vlocr",
                    rgbaBytes = ByteArray(16),
                    width = 2,
                    height = 2,
                )
            } catch (ce: CancellationException) {
                caughtCancel = ce.message == "simulated-lease-cancel"
            }
            assertTrue("recognizeVlocrRgba MUST propagate CancellationException from ocrLeasePrepareHook", caughtCancel)
        } finally {
            WaraqaOcrService.setOcrLeaseHooks(prepare = null, complete = null)
        }

        val ocrSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ocr/WaraqaOcrService.kt").readText()
        val pfdPdfSection = ocrSrc.substringAfter("pfd: ParcelFileDescriptor,").substringBefore("pdfFile: File,")
        val filePdfSection = ocrSrc.substringAfter("pdfFile: File,").substringBefore("fun exportSearchablePdf(")
        assertTrue(
            "recognizePdf(Context, ParcelFileDescriptor) must rethrow CancellationException",
            pfdPdfSection.contains("catch (ce: CancellationException)") && pfdPdfSection.contains("throw ce"),
        )
        assertTrue(
            "recognizePdf(Context, File) must rethrow CancellationException",
            filePdfSection.contains("catch (ce: CancellationException)") && filePdfSection.contains("throw ce"),
        )
    }

    // =========================================================================
    // 7. #242.11 + #354 + #356 FullDuplexVoiceSession Concurrency Hardening
    // =========================================================================

    @Test
    fun fullDuplexVoiceHardensBargeInFrameAccountingDrainBusyRaceAndStalledThreadRelease() {
        // #242.11: Barge-in flush zeroes totalFramesWritten and rejects stale post-flush write accounting
        val counter = BargeInFrameCounter()
        val gen0 = counter.currentFlushGeneration
        assertTrue(counter.recordWrittenIfCurrent(320, gen0))
        assertEquals(320L, counter.totalFramesWritten)

        // Simulate playback thread captured writeGen = gen0 before blocking track.write(), then barge-in fires:
        val gen1 = counter.flushAndReset { /* stopForBargeInImmediate */ }
        assertEquals(0L, counter.totalFramesWritten)
        assertNotEquals(gen0, gen1)
        // Blocked track.write() unblocks with partial written=160 from pre-flush gen0 -> MUST NOT drift counter!
        assertFalse(counter.recordWrittenIfCurrent(160, gen0))
        assertEquals("Stale pre-flush write must not drift totalFramesWritten above 0", 0L, counter.totalFramesWritten)
        // New turn write on gen1 accounts cleanly
        assertTrue(counter.recordWrittenIfCurrent(320, gen1))
        assertEquals(320L, counter.totalFramesWritten)

        // #354: Atomic pollForPlayback marks busy BEFORE releasing lock so isDrained NEVER flickers true mid-chunk
        val q = BoundedEpochPcmQueue(capacity = 8)
        val busyFlag = AtomicBoolean(false)
        assertTrue(q.offerBlocking(epoch = 1L, pcm = shortArrayOf(1, 2, 3)) { true })
        assertFalse(q.isDrained)

        val item = q.pollForPlayback(50L) { busyFlag.set(true) }
        assertNotNull(item)
        assertTrue("Queue itself is now empty", q.isEmpty)
        assertTrue("playbackBusy must already be true immediately upon poll", busyFlag.get())
        assertFalse("isDrained MUST remain false while dequeued chunk is in-flight", q.isDrained)

        q.finishPlaybackChunk { busyFlag.set(false) }
        assertFalse(busyFlag.get())
        assertTrue("isDrained becomes true only after chunk write finishes", q.isDrained)

        // #356: SafeThreadResourceReleaser defers release into worker finally if worker outlives join timeout
        val releaseCount = AtomicInteger(0)
        val workerEntered = CountDownLatch(1)
        val allowWorkerExit = CountDownLatch(1)
        val workerExited = CountDownLatch(1)
        val releaser = SafeThreadResourceReleaser { releaseCount.incrementAndGet() }

        val stalledWorker = Thread {
            try {
                workerEntered.countDown()
                allowWorkerExit.await(2, TimeUnit.SECONDS)
            } finally {
                releaser.onWorkerFinally()
                workerExited.countDown()
            }
        }.apply { start() }

        assertTrue(workerEntered.await(1, TimeUnit.SECONDS))
        stalledWorker.join(20L) // simulated join timeout while worker is still stalled in HAL IPC
        assertTrue(stalledWorker.isAlive)
        assertFalse("Must defer release while worker thread is still alive", releaser.releaseAfterJoin(stalledWorker))
        assertEquals("Must NOT release native handle concurrently while worker is alive", 0, releaseCount.get())

        allowWorkerExit.countDown()
        assertTrue(workerExited.await(1, TimeUnit.SECONDS))
        stalledWorker.join(1_000L)
        assertEquals("Deferred release MUST run exactly once in worker finally", 1, releaseCount.get())
        assertTrue(releaser.isReleased)
        // Subsequent releaseAfterJoin is an idempotent no-op
        assertTrue(releaser.releaseAfterJoin(stalledWorker))
        assertEquals(1, releaseCount.get())
    }

    // =========================================================================
    // 8. #243.7 + #323 ImageOrchestrator Suspend OCR & fellBackToHarfBuzz Honesty
    // =========================================================================

    @Test
    fun imageOrchestratorSupportsSuspendOcrCallbacksAndVerifiesHonestFellBackToHarfBuzz() = runBlocking {
        // #323: fellBackToHarfBuzz is TRUE only when fallback PNG bytes are actually non-empty
        val failedWithoutFallbackBytes = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "طريق الملك فهد",
            expectedEnglishTexts = listOf("King Fahd Rd"),
            ocrObservedText = "طريق الملك فهذ\nKing Fahd Rd",
        )
        assertFalse(failedWithoutFallbackBytes.accepted)
        assertFalse(
            "fellBackToHarfBuzz MUST be false when no fallback PNG bytes were supplied",
            failedWithoutFallbackBytes.fellBackToHarfBuzz,
        )
        assertEquals(0, failedWithoutFallbackBytes.finalPngBytes.size)

        val fallbackPng = "REAL_HARFBUZZ_PNG".toByteArray()
        val failedWithFallbackBytes = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "طريق الملك فهد",
            expectedEnglishTexts = listOf("King Fahd Rd"),
            ocrObservedText = "طريق الملك فهذ\nKing Fahd Rd",
            harfBuzzFallbackPngBytes = fallbackPng,
        )
        assertFalse(failedWithFallbackBytes.accepted)
        assertTrue(
            "fellBackToHarfBuzz MUST be true when real fallback PNG bytes are returned",
            failedWithFallbackBytes.fellBackToHarfBuzz,
        )
        assertArrayEquals(fallbackPng, failedWithFallbackBytes.finalPngBytes)

        // #243.7: ImageOrchestrator.buildImageStudioPipeline accepts true suspend OCR callbacks (zero runBlocking!)
        var suspendCallbackExecuted = false
        val mockExecutor = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(0, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean) = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String) = true
            override suspend fun resumeEngine(isIncognito: Boolean) = true
            override suspend fun runLlmStage(
                stage: AgentStage.LlmStage,
                messages: List<WireChatMessage>,
                blackboard: PipelineBlackboard,
            ): String = """{"safety_ok":true,"anatomy_ok":true,"arabic_text_ok":true,"prompt_match":0.95}"""

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = jobs.map { job ->
                ImageRenderSlotResult(
                    slotId = job.slotId,
                    success = true,
                    savedMediaRef = "f2_suspend_test.png",
                    pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                )
            }
        }
        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            renderArabicReferenceCard = { _, _, _, _ -> "/tmp/ref_card.png" },
            verifyF2ArabicWithOcr = { _, targetArabic ->
                // True suspending body switching dispatchers without runBlocking!
                withContext(Dispatchers.Default) {
                    delay(5L)
                    suspendCallbackExecuted = true
                    targetArabic == "طريق الملك فهد"
                }
            },
        )
        val bb = PipelineBlackboard(
            runId = 42201L,
            userPrompt = """Saudi highway sign reading "طريق الملك فهد" above "King Fahd Rd"""",
            isIncognito = false,
            isArabicUi = false,
        )
        val res = HardwareLeaseScheduler(mockExecutor).run(stages, bb)
        assertTrue(res.success)
        assertTrue("Suspend verifyF2ArabicWithOcr must have executed", suspendCallbackExecuted)
        assertEquals(true, bb.extras["arabicF2OcrAccepted"])

        // Also verify arabic_f2_ocr_verify stage itself propagates CancellationException from suspend OCR callback
        var cancelPropagated = false
        val cancelStages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            renderArabicReferenceCard = { _, _, _, _ -> "/tmp/ref_card.png" },
            verifyF2BilingualWithOcr = { _, _, _ ->
                withContext(Dispatchers.Default) {
                    delay(1L)
                    throw CancellationException("ocr-verify-cancelled")
                }
            },
        )
        val verifyStage = cancelStages
            .filterIsInstance<AgentStage.NetworkCpuStage>()
            .single { it.stageId == "arabic_f2_ocr_verify" }
        val cancelBb = PipelineBlackboard(
            runId = 42202L,
            userPrompt = """Saudi highway sign reading "طريق الملك فهد" above "King Fahd Rd"""",
            isIncognito = false,
            isArabicUi = false,
        ).apply {
            expectedArabicText = "طريق الملك فهد"
            extras["arabicF2NativeEditUsed"] = true
        }
        try {
            verifyStage.execute(cancelBb, com.harmony.qwen4.engine.StepProgressSink { _, _, _ -> })
        } catch (ce: CancellationException) {
            cancelPropagated = ce.message == "ocr-verify-cancelled"
        }
        assertTrue("CancellationException from suspend OCR callback must propagate", cancelPropagated)
    }

    // =========================================================================
    // 9. #241.4 AdaptiveVideoKeyframeSelector & MediaEncoder Hardening
    // =========================================================================

    @Test
    fun adaptiveVideoKeyframeSelectorAndMediaEncoderGuardOverflowNaNAndZeroDimBitmaps() {
        // 1) Signed Long overflow on durationMs * 1_000L
        val planned = AdaptiveVideoKeyframeSelector.planCandidateTimestampsUs(
            durationMs = Long.MAX_VALUE,
            targetFrameCount = 12,
        )
        assertTrue(planned.size >= 12)
        assertTrue("All timestamps must be non-negative", planned.all { it >= 0L })
        assertTrue("Final timestamp must not collapse to 0 on Long.MAX_VALUE duration", planned.last() > 0L)
        for (i in 1 until planned.size) {
            assertTrue("Timestamps must remain ascending", planned[i] >= planned[i - 1])
        }

        val samplingPlan = MediaEncoder.computeAdaptiveVideoSamplingPlan(Long.MAX_VALUE)
        assertTrue(samplingPlan.timestampsUs.all { it >= 0L })
        assertTrue(samplingPlan.timestampsUs.last() > 0L)

        // 2) Float.NaN / Infinity never poison lumaGrid, delta, or keyframe selection
        val nanGrid = FloatArray(AdaptiveVideoKeyframeSelector.LUMA_GRID_PIXELS) { idx ->
            when (idx % 3) {
                0 -> Float.NaN
                1 -> Float.POSITIVE_INFINITY
                else -> 0.5f
            }
        }
        val sigA = AdaptiveVideoKeyframeSelector.computeSignatureFromLumaGrid(nanGrid)
        assertTrue(sigA.lumaGrid.all { it.isFinite() && it in 0f..1f })
        assertTrue(sigA.lumaHistogram.all { it.isFinite() && it >= 0f })

        // Even a raw FrameVisualSignature constructed directly with NaN values produces finite delta
        val rawNanSig = FrameVisualSignature(
            lumaGrid = FloatArray(AdaptiveVideoKeyframeSelector.LUMA_GRID_PIXELS) { Float.NaN },
            lumaHistogram = FloatArray(AdaptiveVideoKeyframeSelector.HISTOGRAM_BINS) { Float.NaN },
            fingerprint64 = 1L,
        )
        val delta = AdaptiveVideoKeyframeSelector.computeSceneChangeDelta(sigA, rawNanSig)
        assertTrue("Scene delta must be finite in [0, 1], got $delta", delta.isFinite() && delta in 0f..1f)

        val selection = AdaptiveVideoKeyframeSelector.selectKeyframes(
            candidates = listOf(
                CandidateVideoFrame(0, 0L, sigA),
                CandidateVideoFrame(1, 500_000L, rawNanSig),
                CandidateVideoFrame(2, 1_000_000L, sigA),
                CandidateVideoFrame(3, 1_500_000L, rawNanSig),
            ),
            targetCount = 4,
            durationMs = Long.MAX_VALUE,
            coverageWeight = Float.NaN,
            staticDuplicateThreshold = Float.NaN,
        )
        assertTrue(selection.selected.size >= 2)
        assertTrue(selection.selected.all { it.totalScore.isFinite() })

        // 3) 0x0 bitmap guards NEVER call pixelAt(0, 0)
        val emptySig = AdaptiveVideoKeyframeSelector.computeSignatureFromArgb(0, 0) { _, _ ->
            throw AssertionError("computeSignatureFromArgb must NOT call pixelAt on 0x0 bitmap")
        }
        assertEquals(AdaptiveVideoKeyframeSelector.LUMA_GRID_PIXELS, emptySig.lumaGrid.size)

        val emptyFp = MediaEncoder.computeFrameFingerprintFromDimensions(0, 0) { _, _ ->
            throw AssertionError("computeFrameFingerprintFromDimensions must NOT call pixelAt on 0x0 bitmap")
        }
        assertEquals(MediaEncoder.computeFrameFingerprintFromSamples(0, 0, IntArray(0)), emptyFp)

        // 4) Source guard confirming thumb.recycle() is inside try/finally in MediaEncoder.encodeVideoFrames
        val mediaSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaEncoder.kt").readText()
        val encodeVideoSection = mediaSrc.substringAfter("suspend fun encodeVideoFrames(")
            .substringBefore("suspend fun encodeVideo4Frames(")
        assertTrue(
            "MediaEncoder.encodeVideoFrames must recycle Stage-1 thumb inside try/finally",
            encodeVideoSection.contains("if (!thumb.isRecycled) thumb.recycle()"),
        )
    }
}
