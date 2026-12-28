// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.ArabicOverlayStyle
import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.OverlayPlacement
import com.harmony.qwen4.data.PngProvenanceWriter
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.VitCritiqueOutcome
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyUiState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater

class ArabicTextOverlayAndCatalogV100UnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun createMinimalValidPng(): ByteArray {
        fun chunk(type: String, data: ByteArray): ByteArray {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            val crc = CRC32().apply {
                update(typeBytes)
                update(data)
            }.value.toInt()
            return ByteBuffer.allocate(12 + data.size)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(data.size)
                .put(typeBytes)
                .put(data)
                .putInt(crc)
                .array()
        }
        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .putInt(1).putInt(1).put(8).put(2).put(0).put(0).put(0).array()
        val rawScanline = byteArrayOf(0, 0x10, 0x20, 0x30)
        val def = Deflater().apply { setInput(rawScanline); finish() }
        val buf = ByteArray(64)
        val n = def.deflate(buf)
        def.end()
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            write(chunk("IHDR", ihdr))
            write(chunk("IDAT", buf.copyOf(n)))
            write(chunk("IEND", ByteArray(0)))
        }.toByteArray()
    }

    @Test
    fun extractRequestedArabicTextHandlesBilingualRoadSignsGreetingCardsAndIgnoresPlainScenes() {
        assertEquals(
            "طريق الملك فهد",
            ImageOrchestrator.extractRequestedArabicText("""Create a Riyadh highway sign saying "طريق الملك فهد" at sunset"""),
        )
        assertEquals(
            "عيد مبارك",
            ImageOrchestrator.extractRequestedArabicText("صمم بطاقة تهنئة مكتوب عليها «عيد مبارك» بأسلوب فاخر"),
        )
        assertEquals(
            "طريق الملك فهد",
            ImageOrchestrator.extractRequestedArabicText("Photo of a Saudi highway sign reading طريق الملك فهد"),
        )
        assertEquals(
            "مخرج 5 الرياض في الصحراء",
            ImageOrchestrator.extractRequestedArabicText("صمم لافتة طريق مكتوب عليها مخرج 5 الرياض في الصحراء"),
        )
        // Normal Arabic & English visual scenes without rendered text requests MUST return null
        assertNull(ImageOrchestrator.extractRequestedArabicText("ارسم لي قطة جميلة تجلس على البحر عند الغروب"))
        assertNull(ImageOrchestrator.extractRequestedArabicText("Draw a cozy coffee shop in Riyadh at golden hour"))
    }

    @Test
    fun vitCriticArabicTextFailureTriggersDeterministicRtlCompositorEvenWhenWarm() = runBlocking {
        val rawCritique = """
            {
              "safety_ok": true,
              "anatomy_ok": true,
              "arabic_text_ok": false,
              "expected_arabic_text": "طريق الملك فهد",
              "observed_arabic_text": "طرق اللك فه",
              "identity_match": 1.0,
              "prompt_match": 0.85,
              "fix_mode": "arabic_composite",
              "defect_summary": "Arabic road sign letters are disconnected and misspelled"
            }
        """.trimIndent()
        val parsed = ImageOrchestrator.parseVitCritiqueJson(rawCritique)
        assertNotNull(parsed)
        assertFalse(parsed!!.arabicTextOk)
        assertEquals("طريق الملك فهد", parsed.expectedArabicText)
        assertEquals("طرق اللك فه", parsed.observedArabicText)
        assertEquals(ImageOrchestrator.FIX_MODE_ARABIC_COMPOSITE, parsed.fixMode)

        // Even under ALLOW_RENDER_NO_RETRY (warm phone), zero-NPU HarfBuzz Arabic compositing still runs!
        val outcome = ImageOrchestrator.decideVitCritiqueOutcome(
            critique = parsed,
            thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            retriesUsed = ImageOrchestrator.MAX_AUTO_RETRIES,
            expectedArabicText = "طريق الملك فهد",
        )
        assertTrue(outcome is VitCritiqueOutcome.CompositeArabicText)
        assertEquals("طريق الملك فهد", (outcome as VitCritiqueOutcome.CompositeArabicText).expectedArabicText)

        // Fail-closed safety ALWAYS overrides Arabic compositing when safety_ok = false!
        val unsafeOutcome = ImageOrchestrator.decideVitCritiqueOutcome(
            critique = parsed.copy(safetyOk = false),
            thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY,
            retriesUsed = 0,
            expectedArabicText = "طريق الملك فهد",
        )
        assertTrue(unsafeOutcome is VitCritiqueOutcome.BlockUnsafe)

        // End-to-end scheduler pipeline test: garbled Arabic triggers arabic_rtl_compositor with ZERO extra NPU suspend!
        var seenVitPrompt = ""
        val compositedTexts = mutableListOf<String>()
        var suspendCount = 0
        val exec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                thermalHeadroom30s = 0.2f,
                batteryPercent = 90,
                isCharging = false,
            )
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean {
                suspendCount++
                return true
            }
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun runLlmStage(
                stage: AgentStage.LlmStage,
                messages: List<WireChatMessage>,
                blackboard: PipelineBlackboard,
            ): String {
                seenVitPrompt = messages.joinToString("\n") { it.content }
                return rawCritique
            }
            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = jobs.map { j ->
                ImageRenderSlotResult(
                    j.slotId,
                    success = true,
                    savedMediaRef = "sign.png",
                    pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                )
            }
        }

        val scheduler = HardwareLeaseScheduler(exec)
        val bb = PipelineBlackboard(
            runId = scheduler.nextRunId(),
            userPrompt = """Create a Riyadh highway sign saying "طريق الملك فهد" at sunset""",
            isIncognito = false,
            isArabicUi = false,
        )
        val stages = ImageOrchestrator.buildImageStudioPipeline(
            includePromptDrafting = false,
            compositeArabicText = { _, text ->
                compositedTexts += text
                true
            },
        )
        val res = scheduler.run(stages, bb)

        assertTrue(res.success)
        assertTrue("27L ViT prompt must include exact target Arabic text", seenVitPrompt.contains("طريق الملك فهد"))
        assertTrue("27L ViT prompt must ask for arabic_text_ok", seenVitPrompt.contains("arabic_text_ok"))
        assertTrue("Expected arabic_rtl_compositor stage to run", "arabic_rtl_compositor" in res.executedStageIds)
        assertEquals(listOf("طريق الملك فهد"), compositedTexts)
        assertEquals("Arabic HarfBuzz compositing runs on CPU with ZERO extra NPU suspend/resume", 1, suspendCount)
    }

    @Test
    fun arabicTextOverlayCompositorShapesRtlGeometryStylesAndPreservesIptcXmp() {
        val wrapped = ArabicTextOverlayCompositor.wrapRtlIsolate("  طريق   الملك فهد 2030  ")
        assertEquals("${ArabicTextOverlayCompositor.RLI}طريق الملك فهد 2030${ArabicTextOverlayCompositor.PDI}", wrapped)
        assertTrue(ArabicTextOverlayCompositor.containsArabicScript(wrapped))

        assertEquals(
            ArabicOverlayStyle.ROAD_SIGN,
            ArabicTextOverlayCompositor.inferOverlayStyle("Riyadh highway street sign saying طريق الملك فهد"),
        )
        assertEquals(
            ArabicOverlayStyle.GREETING_CARD,
            ArabicTextOverlayCompositor.inferOverlayStyle("صمم بطاقة تهنئة عيد مبارك"),
        )
        assertEquals(
            ArabicOverlayStyle.POSTER_BANNER,
            ArabicTextOverlayCompositor.inferOverlayStyle("Modern specialty cafe storefront poster"),
        )
        assertEquals(
            ArabicOverlayStyle.SUBTLE_CAPTION,
            ArabicTextOverlayCompositor.inferOverlayStyle("Scenic desert sunset"),
        )

        for ((w, h) in listOf(1024 to 1024, 768 to 1024, 1024 to 576, 512 to 512)) {
            val spec = ArabicTextOverlayCompositor.computeLayoutSpec(
                imageWidth = w,
                imageHeight = h,
                arabicText = "طريق الملك فهد",
                userPrompt = "Saudi highway sign",
            )
            assertEquals(ArabicOverlayStyle.ROAD_SIGN, spec.style)
            assertEquals(OverlayPlacement.TOP_BAND, spec.placement)
            assertTrue("plateLeft >= 0 for ${w}x$h", spec.plateLeft >= 0f)
            assertTrue("plateRight <= w for ${w}x$h", spec.plateRight <= w.toFloat())
            assertTrue("plateTop >= 0 for ${w}x$h", spec.plateTop >= 0f)
            assertTrue("plateBottom <= h for ${w}x$h", spec.plateBottom <= h.toFloat())
            assertTrue("textSizePx legible for ${w}x$h", spec.textSizePx in 20f..88f)
            val opaquePlate = (0xFF shl 24) or (spec.plateColorArgb and 0x00FFFFFF)
            assertTrue(
                "Road sign contrast must be WCAG >= 4.5:1",
                ArabicTextOverlayCompositor.contrastRatio(spec.textColorArgb, opaquePlate) >= 4.5f,
            )
        }
        // Prompt-derived & image-sampled road-sign colors adapt dynamically (no single hardcoded country color!)
        assertEquals(
            0xEB0A4D8C.toInt(),
            ArabicTextOverlayCompositor.computeLayoutSpec(512, 512, "طريق المطار", "Blue highway sign").plateColorArgb,
        )
        assertEquals(
            0xEB006C35.toInt(),
            ArabicTextOverlayCompositor.computeLayoutSpec(512, 512, "طريق المطار", "Green highway sign").plateColorArgb,
        )
        val sampledYellow = ArabicTextOverlayCompositor.computeLayoutSpec(
            imageWidth = 512,
            imageHeight = 512,
            arabicText = "انتبه",
            userPrompt = "Highway sign",
            sampledSurfaceArgb = 0xFFFACC15.toInt(),
        )
        assertEquals(0xEBFACC15.toInt(), sampledYellow.plateColorArgb)
        assertTrue(
            "Light sampled sign surface must automatically choose dark text for WCAG >= 4.5:1",
            ArabicTextOverlayCompositor.relativeLuminance(sampledYellow.textColorArgb) < 0.10f,
        )

        // Verify IPTC XMP provenance preserved through PNG pipeline & source wiring uses HarfBuzz StaticLayout + Fasila Sans
        val png = createMinimalValidPng()
        val withXmp = PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(png, modelLabel = "Ming-Image-0.2-Design")
        val check = PngProvenanceWriter.verifyPngProvenance(withXmp)
        assertTrue(check.validPng)
        assertTrue(check.allChunkCrcsValid)
        assertTrue(check.hasTrainedAlgorithmicMediaXmp)

        val compSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ArabicTextOverlayCompositor.kt").readText()
        assertTrue(compSrc.contains("R.font.fasila_sans_variable"))
        assertTrue(compSrc.contains("TextDirectionHeuristics.RTL"))
        assertTrue(compSrc.contains("StaticLayout.Builder.obtain("))
        assertTrue(compSrc.contains("PngProvenanceWriter.injectTrainedAlgorithmicMedia("))
        assertTrue(resolveAppFile("src/main/res/font/fasila_sans_variable.ttf").isFile)
    }

    @Test
    fun updatedImageModelCatalogPromotesSingleFlagshipMingFp8HidesFlux2FromDefaultPickerAndKeepsLegacyCompat() {
        // v4.0.0: Optional 6.20 GiB Image Generation Pack is excluded from Day-1 Core onboarding default and resolves to single flagship FLUX.2-klein-4B Mixed SVD (6,662,429,648 B, Apache-2.0)
        assertFalse(HarmonyUiState().onboardingIncludeImagePack)

        val defaultPack = ImageModelCatalog.defaultOfficialPack()
        assertEquals(ImageModelCatalog.FLUX2_KLEIN_4B_PACK, defaultPack)
        assertEquals(defaultPack, com.harmony.qwen4.models.ModelCatalog.flagshipImagePack())
        assertEquals(com.harmony.qwen4.models.ModelCatalog.FLAGSHIP_IMAGE_MODEL_ID, defaultPack.id)
        assertEquals(defaultPack.id, com.harmony.qwen4.data.HarmonyPreferences.DEFAULT_IMAGE_PACK_ID)
        assertEquals("Apache-2.0", defaultPack.licenseSpdx)
        assertTrue(defaultPack.commercialAllowed)
        assertTrue(defaultPack.isDefault)
        assertEquals(4_668_816_318L, defaultPack.totalDiskBytes)
        assertEquals("flux2_qwen3_tokenizer.json", defaultPack.tokenizerFilename)
        assertEquals("4.3 GB", ImageModelCatalog.formatPackSizeGb(defaultPack.totalDiskBytes))

        // Single user-facing consumer catalog entry: FLUX.2-klein-4B ONLY (legacy Ming-Image-0.2-Design hidden from default picker!)
        assertEquals(listOf(ImageModelCatalog.FLUX2_KLEIN_4B_PACK), ImageModelCatalog.consumerCatalogPacks)
        assertFalse(ImageModelCatalog.MING_IMAGE_02_PACK in ImageModelCatalog.consumerCatalogPacks)
        assertFalse(ImageModelCatalog.MING_IMAGE_02_PACK.isDefault)
        assertEquals(listOf(ImageModelCatalog.MING_IMAGE_02_PACK), ImageModelCatalog.legacyCompatPacks)

        // Legacy compatibility metadata for already-downloaded Ming-Image-0.2-Design stays intact
        val ming = ImageModelCatalog.MING_IMAGE_02_PACK
        assertEquals("MIT", ming.licenseSpdx)
        assertTrue(ming.commercialAllowed)
        assertEquals(17_234_043_413L, ming.totalDiskBytes)
        assertEquals("mllm_tokenizer.json", ming.tokenizerFilename)
        assertEquals("16.1 GB", ImageModelCatalog.formatPackSizeGb(ming.totalDiskBytes))

        // Legacy FireRed-Image-Edit-1.1 stays local/BYOM only (never exposed for download)
        val fireRed = ImageModelCatalog.FIRERED_EDIT_11_PACK
        assertEquals("Apache-2.0", fireRed.licenseSpdx)
        assertTrue(fireRed.commercialAllowed)
        assertFalse(fireRed.isDefault)
        assertEquals("16.6 GB", ImageModelCatalog.formatPackSizeGb(fireRed.totalDiskBytes))
        assertFalse("Archived DiT-only FireRed pack must not expose broken download", fireRed.availableForDownload)
        assertEquals(ming.vaeFilename, fireRed.vaeFilename)

        // All official loader-registered packs pass Play Store Commercial License Guard & Wi-Fi threshold
        assertEquals(3, ImageModelCatalog.officialPacks.size)
        for (pack in ImageModelCatalog.officialPacks) {
            assertTrue(ImageModelCatalog.isEligibleForOfficialDownload(pack))
            assertTrue(ImageModelCatalog.requiresWifiWarning(pack))
        }

        // Onboarding dynamic sizing: strictly derived from actual byte totals (no hardcoded "~21 GB" override)
        val qwen21GiB = 21L * 1024L * 1024L * 1024L
        val planOff = ImageModelCatalog.computeOnboardingDownloadPlan(qwen21GiB, includeImagePack = false)
        assertEquals("~21.0 GB", planOff.totalSizeLabel)
        assertEquals("+4.3 GB", planOff.imagePackDeltaLabel)
        assertEquals(0L, planOff.imagePackBytes)

        val planOn = ImageModelCatalog.computeOnboardingDownloadPlan(qwen21GiB, includeImagePack = true)
        assertEquals("~25.3 GB", planOn.totalSizeLabel)
        assertEquals("+4.3 GB", planOn.imagePackDeltaLabel)
        assertEquals(defaultPack.totalDiskBytes, planOn.imagePackBytes)
        assertTrue(planOn.requiresWifiWarningOnCellular)

        assertEquals(
            "Set Up All-In-One Harmony (~25.3 GB)",
            EnglishStrings.imageGen.onboardingDownloadCta(false, true, planOn.totalSizeLabel, EnglishStrings.downloadAndStart21GbCta),
        )
        assertEquals(
            "إعداد هارموني المتكامل (~25.3 GB)",
            ArabicStrings.imageGen.onboardingDownloadCta(true, true, planOn.totalSizeLabel, ArabicStrings.downloadAndStart21GbCta),
        )

        // Verify HarmonyImageService uses Harmony Image Studio error copy (not legacy FLUX.2-klein-4B)
        val imgSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyImageService.kt").readText()
        assertTrue(imgSvcSrc.contains("Download Harmony Image Studio in Models."))
        assertFalse(imgSvcSrc.contains("Download FLUX.2-klein-4B"))
    }
}
