// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.ElasticRegrowChurnGuard
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.reflex.ReflexBackend
import com.harmony.qwen4.reflex.ReflexNativeEngine
import com.harmony.qwen4.studio.AssetGateOutcome
import com.harmony.qwen4.studio.GeneratedWebCodePayload
import com.harmony.qwen4.studio.MaterialRasterRegion
import com.harmony.qwen4.studio.PictureToCodeEngine
import com.harmony.qwen4.studio.PictureToCodePath
import com.harmony.qwen4.studio.PixelRect
import com.harmony.qwen4.studio.PreImplementationAnalysis
import com.harmony.qwen4.studio.PreviewViewportPreset
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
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

/**
 * v4.1 Anti-Hardcoding Regression Suite covering `[CRIT-1]` and `[HIGH-1..6]` in `midhatn/harmony-android`:
 * (a) `PictureToCodeEngine` & `runVisualFirstPromptToCode` NEVER emit fake boilerplate or accept dummy `IntArray(4)`.
 * (b) `HarmonyApiClient` NEVER returns canned `17 x 23 = 391`, fake `call_demo_0`, or fabricated `42.0/250.0` tok/s.
 * (c) `ReflexNativeEngine` default seed uses live runtime entropy while preserving explicit deterministic seeds.
 * (d) `DeviceMemoryTierPolicy` / `ElasticRegrowChurnGuard` NEVER permanently locks out by OEM brand name.
 * (e) `SideloadCuaController` & `SideloadAdbShizukuDriver` feed live `WindowMetrics`/`DisplayMetrics` dimensions.
 * (f) Single-source-of-truth catalog pack sizes, active FLUX.2 flag fallback, removed `V7_TARGET_PLACEHOLDER`, and
 *     centralized `ModelCatalog.resolveDefaultLocalPaths` in `HarmonyEngineService`.
 */
class V41NoHardcodesAndroidUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relPath: String): File {
        val candidates = listOf(File(relPath), File("app", relPath))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relPath from ${File(".").absolutePath}")
    }

    // -------------------------------------------------------------------------
    // (a) [CRIT-1] PictureToCodeEngine & Visual-First live Qwen4 + FLUX.2 gate
    // -------------------------------------------------------------------------

    @Test
    fun crit1_pictureToCodeRejectsDummyPixelsAndMissingLiveModelOutputWithZeroBoilerplate() {
        val dummyAnalysis = PreImplementationAnalysis(
            layoutRegions = listOf("Hero"),
            headingCopy = "Test App",
            bodyCopy = "Body",
            ctaLabel = "Go",
        )

        // 1. Dummy 2x2 IntArray(4) buffer MUST be rejected
        val dummyPixelsRes = PictureToCodeEngine.compileWebProject(
            path = PictureToCodePath.VISUAL_FIRST_TEXT_TO_CODE,
            analysis = dummyAnalysis,
            sourcePixels = IntArray(4),
            canvasWidth = 2,
            canvasHeight = 2,
            generatedCode = GeneratedWebCodePayload(
                title = "Fake",
                indexHtml = "<!DOCTYPE html><html><body><h1>Hi</h1></body></html>",
            ),
        )
        assertFalse("Dummy 2x2 IntArray(4) must fail closed", dummyPixelsRes.ok)
        assertNull(dummyPixelsRes.bundle)
        assertNull(dummyPixelsRes.zipBytes)

        // 2. Real canvas pixels WITHOUT live model output MUST fail closed (never emit boilerplate!)
        val w = 128
        val h = 128
        val pixels = IntArray(w * h) { 0xFF1E293B.toInt() }
        val noModelRes = PictureToCodeEngine.compileWebProject(
            path = PictureToCodePath.PICTURE_TO_CODE,
            analysis = dummyAnalysis,
            sourcePixels = pixels,
            canvasWidth = w,
            canvasHeight = h,
            generatedCode = null,
        )
        assertFalse("Omitting live Qwen4 model output must fail closed", noModelRes.ok)
        assertNull(noModelRes.bundle)

        // 3. Parsing live Qwen4 JSON output compiles genuine model-authored HTML/CSS/JS with zero boilerplate
        val liveJson = """
            ```json
            {
              "title": "Invoice Tracker",
              "is_rtl_arabic": false,
              "asset_regions": [
                {"slot_name": "logo", "description": "Brand mark", "bbox": [8, 8, 48, 48], "fit": "contain", "is_full_bleed_background": false}
              ],
              "index_html": "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"UTF-8\" /><title>Invoice Tracker</title></head><body><main><h1>Invoice Tracker</h1><img src=\"assets/logo.png\" alt=\"logo\" /><table id=\"inv\"></table></main></body></html>",
              "styles_css": "body { background: #0f172a; color: #f8fafc; }",
              "app_js": "document.getElementById('inv').dataset.loaded = 'true';"
            }
            ```
        """.trimIndent()
        val parsed = PictureToCodeEngine.parseLiveModelWebOutput(liveJson, canvasWidth = w, canvasHeight = h)
        assertNotNull(parsed)
        assertEquals("Invoice Tracker", parsed!!.title)
        assertEquals(1, parsed.assetRegions.size)
        assertTrue(parsed.indexHtml.contains("styles.css"))
        assertTrue(parsed.indexHtml.contains("app.js"))

        val compiled = PictureToCodeEngine.compileWebProject(
            path = PictureToCodePath.PICTURE_TO_CODE,
            analysis = PreImplementationAnalysis(
                layoutRegions = emptyList(),
                headingCopy = parsed.title,
                bodyCopy = "",
                ctaLabel = "",
                assetRegions = parsed.assetRegions,
            ),
            sourcePixels = pixels,
            canvasWidth = w,
            canvasHeight = h,
            generatedCode = parsed,
        )
        assertTrue("Live model output should compile cleanly: ${compiled.error}", compiled.ok)
        val bundle = compiled.bundle!!
        assertTrue(bundle.indexHtml.contains("<table id=\"inv\">"))
        assertFalse("Hardcoded boilerplate string must never exist", bundle.appJs.contains("Interactive ready"))
        assertFalse("Hardcoded Arabic boilerplate string must never exist", bundle.appJs.contains("جاهز للتفاعل"))
        assertTrue(bundle.assets.containsKey("assets/logo.png"))

        // 4. Empty or non-HTML model output fails closed
        assertNull(PictureToCodeEngine.parseLiveModelWebOutput("Sorry, I cannot help with that.", w, h))
        assertNull(PictureToCodeEngine.parseLiveModelWebOutput("", w, h))

        // 5. Source-level guard: zero fake boilerplate or IntArray(4) in engine or ViewModel
        val engineSrc = resolveAppFile("src/main/java/com/harmony/qwen4/studio/PictureToCodeEngine.kt").readText()
        assertFalse(engineSrc.contains("Interactive ready"))
        assertFalse(engineSrc.contains("جاهز للتفاعل"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertFalse("Dummy IntArray(4) must be removed from HarmonyViewModel", vmSrc.contains("IntArray(4)"))
        assertFalse("Fake Ming-Image progress theater must be removed", vmSrc.contains("Preparing visual-first Ming-Image direction"))
        assertTrue("runVisualFirstPromptToCode must invoke live AgentStage.ImageT2iStage", vmSrc.contains("AgentStage.ImageT2iStage("))
        assertTrue("Picture-to-Code must call live buildPreImplementationAnalysisPrompt", vmSrc.contains("PictureToCodeEngine.buildPreImplementationAnalysisPrompt("))
        assertTrue("Picture-to-Code must invoke live runVisualValidationLoop", vmSrc.contains("PictureToCodeEngine.runVisualValidationLoop("))

        val sheetSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/CreativeStudioSheet.kt").readText()
        assertFalse("CreativeStudioSheet must not claim offline layout preview for Visual-First", sheetSrc.contains("offline layout preview"))
    }

    // -------------------------------------------------------------------------
    // (b) [HIGH-1] Zero canned 17x23=391 or fabricated 42.0/250.0 tok/s telemetry
    // -------------------------------------------------------------------------

    @Test
    fun high1_previewModeNeverEmitsCannedMathHtmlFakeToolsOrFabricatedTps() = runBlocking {
        val client = HarmonyApiClient()
        val events = client.streamDemoPreview(
            messages = listOf(
                WireChatMessage(
                    role = "user",
                    content = "What is 17 times 23? Show HTML website preview.",
                    attachments = listOf(MediaAttachment(MediaAttachment.Kind.IMAGE, "Photo", listOf("data:image/png;base64,AA=="))),
                ),
            ),
            reasoningEffort = "high",
            delayMs = 0L,
        ).toList()

        val text = events.filterIsInstance<ChatStreamEvent.ContentDelta>().joinToString("") { it.text }
        assertFalse("Must NOT return canned 391 answer", text.contains("391"))
        assertFalse("Must NOT emit canned HTML document", text.contains("<!DOCTYPE html>", ignoreCase = true))
        assertFalse("Must NOT reference stale 21 GB copy", text.contains("21 GB"))
        assertFalse("Must NOT emit fake call_demo_0 tool call", events.any { it is ChatStreamEvent.ToolCallDelta })
        assertFalse("Must NOT emit fake reasoning trace", events.any { it is ChatStreamEvent.ReasoningDelta })

        val tel = events.filterIsInstance<ChatStreamEvent.TelemetryUpdate>().single().telemetry
        assertFalse(tel.running)
        assertFalse(tel.modelLoaded)
        assertEquals(0.0, tel.lastWriteTps, 0.0001)
        assertEquals(0.0, tel.lastReadTps, 0.0001)

        val usage = events.filterIsInstance<ChatStreamEvent.UsageUpdate>().single()
        assertEquals(0, usage.promptTokens)
        assertEquals(0, usage.completionTokens)
        assertEquals(0, usage.totalTokens)

        // SerialAgentRunner Deep Research in DEMO_REPLAY fails honestly without fake query replay
        val deepTurn = SerialAgentRunner.prepareDeepResearch(
            userPrompt = "Explain quantum error correction",
            api = client,
            endpoint = EndpointConfig(mode = EndpointMode.DEMO_REPLAY),
            model = "preview",
            customSearchEndpoint = "",
            baseDirective = "",
            isOffline = false,
        ) { _, _ -> }
        assertTrue(deepTurn.sources.isEmpty())
        assertTrue(deepTurn.summaryLabel.contains("No local model loaded"))

        // enterPreviewDemoMode must not pre-fill canned "17 times 23" prompt
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertFalse(vmSrc.contains("What is 17 times 23?"))
    }

    // -------------------------------------------------------------------------
    // (c) [HIGH-2] Live runtime entropy seed in ReflexNativeEngine
    // -------------------------------------------------------------------------

    @Test
    fun high2_reflexNativeEngineDefaultSeedIsDynamicEntropyWhileExplicitSeedIsDeterministic() {
        val observedStepSeeds = mutableListOf<Long>()
        val observedGenSeeds = mutableListOf<Long>()
        val backend = object : ReflexBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(q4rfPath: String, numThreads: Int, maxCtx: Int, coreMask: Long, busPaceMaxTokS: Float, verifySha256: Boolean): Long = 101L
            override fun reset(handle: Long) = Unit
            override fun setBusPace(handle: Long, maxTokS: Float): Int = 0
            override fun setCoreAffinity(handle: Long, coreMask: Long): Long = coreMask
            override fun cancel(handle: Long) = Unit
            override fun clearCancel(handle: Long) = Unit
            override fun prefill(handle: Long, tokenIds: IntArray): Int = 0
            override fun step(handle: Long, tokenId: Int, temperature: Float, topK: Int, topP: Float, seed: Long): Int {
                observedStepSeeds += seed
                return 7
            }
            override fun generate(handle: Long, promptIds: IntArray, maxNewTokens: Int, temperature: Float, topK: Int, topP: Float, seed: Long): IntArray {
                observedGenSeeds += seed
                return intArrayOf(7, 8)
            }
            override fun getStatsJson(handle: Long): String = "{}"
            override fun close(handle: Long) = Unit
            override fun slotCreate(handle: Long): Int = 0
            override fun slotReset(handle: Long, slotId: Int): Int = 0
            override fun slotSelect(handle: Long, slotId: Int): Int = 0
            override fun slotDestroy(handle: Long, slotId: Int): Int = 0
            override fun setTpsCap(handle: Long, maxTps: Float): Int = 0
            override fun routeIntentJson(handle: Long, promptIds: IntArray, routeTokenIds: IntArray, handleTokenIds: IntArray, enforceNoneForLocal: Boolean): String = "{}"
        }

        val engine = ReflexNativeEngine(backend)
        val modelFile = tempFolder.newFile("reflex_entropy.q4rf").apply { writeBytes(ByteArray(64) { 1 }) }
        assertTrue(engine.openIfAvailable(modelFile))

        repeat(6) {
            engine.step(tokenId = 10, temperature = 0.7f, topK = 40, topP = 0.9f)
            engine.generate(promptIds = intArrayOf(10, 20), maxNewTokens = 4, temperature = 0.7f)
        }
        assertTrue("Default step() seeds must vary via runtime entropy", observedStepSeeds.toSet().size > 1)
        assertTrue("Default generate() seeds must vary via runtime entropy", observedGenSeeds.toSet().size > 1)
        assertFalse("Default step() seeds must not all be hardcoded 42L", observedStepSeeds.all { it == 42L })
        assertFalse("Default generate() seeds must not all be hardcoded 42L", observedGenSeeds.all { it == 42L })

        // Explicit caller seed stays 100% deterministic for tests
        observedStepSeeds.clear()
        observedGenSeeds.clear()
        engine.step(tokenId = 10, seed = 987654321L)
        engine.generate(promptIds = intArrayOf(10), seed = 123456789L)
        assertEquals(listOf(987654321L), observedStepSeeds)
        assertEquals(listOf(123456789L), observedGenSeeds)
        engine.close()

        val reflexSrc = resolveAppFile("src/main/java/com/harmony/qwen4/reflex/ReflexNativeEngine.kt").readText()
        assertFalse("seed: Long = 42L must not exist in ReflexNativeEngine", reflexSrc.contains("seed: Long = 42L"))
    }

    // -------------------------------------------------------------------------
    // (d) [HIGH-3] Zero OEM brand-name permanent lockout in DeviceMemoryTierPolicy
    // -------------------------------------------------------------------------

    @Test
    fun high3_deviceMemoryTierPolicyUsesTelemetryNotOemBrandLockout() {
        var now = 10_000L
        val clock = { now }
        for ((mfg, brand) in listOf("Xiaomi" to "houji", "Xiaomi" to "Redmi", "POCO" to "vermeer", "BlackShark" to "bs")) {
            val guard = ElasticRegrowChurnGuard(
                clockMs = clock,
                standardCooldownMs = 60_000L,
                eightGbCooldownMs = 120_000L,
                oemManufacturer = mfg,
                oemBrand = brand,
            )

            // Routine proactive handoff shrink with healthy memory MUST NOT permanently lock out regrow
            guard.recordProactiveLeaseShrink(
                reason = "vision_handoff",
                nowMs = now,
                memAvailMb = 4_000L,
                swapTotalMb = 4_096L,
                swapFreeMb = 3_500L,
                lowMemory = false,
            )
            assertFalse("$mfg/$brand proactive shrink must not permanently lock session", guard.isSessionCeilingLocked())
            val healthyRegrow = guard.canRegrow(
                nowMs = now,
                memAvailMb = 4_000L,
                swapTotalMb = 4_096L,
                swapFreeMb = 3_500L,
                ramTier = DeviceRamTier.TIER_16GB_PLUS,
            )
            assertTrue("$mfg/$brand must safely regrow when headroom is healthy", healthyRegrow.allowed)

            // Observed swap exhaustion during proactive shrink applies bounded cooldown, then recovers!
            guard.recordProactiveLeaseShrink(
                reason = "vision_handoff_tight_swap",
                nowMs = now,
                memAvailMb = 1_500L,
                swapTotalMb = 4_096L,
                swapFreeMb = 128L,
                lowMemory = false,
            )
            assertFalse(guard.canRegrow(nowMs = now + 5_000L, memAvailMb = 3_000L, swapTotalMb = 4_096L, swapFreeMb = 3_000L, ramTier = DeviceRamTier.TIER_12GB).allowed)
            now += 65_000L
            assertTrue(
                "$mfg/$brand must recover regrow once cooldown elapses and SwapFree/MemAvailable recover",
                guard.canRegrow(nowMs = now, memAvailMb = 3_000L, swapTotalMb = 4_096L, swapFreeMb = 3_000L, ramTier = DeviceRamTier.TIER_12GB).allowed,
            )
        }

        val policySrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/DeviceMemoryTierPolicy.kt").readText()
        assertFalse(policySrc.contains("isXiaomiHyperOsFamily"))
        assertFalse(policySrc.contains("hyperOsProactiveShrinkLocked"))
    }

    // -------------------------------------------------------------------------
    // (e) [HIGH-4] Sideload CUA driver feeds live WindowMetrics/DisplayMetrics
    // -------------------------------------------------------------------------

    @Test
    fun high4_sideloadCuaDriverRemovesHardcoded1080x2400AndUsesLiveDisplayMetrics() {
        val driverSrc = resolveAppFile("src/sideload/java/com/harmony/app/cua/SideloadAdbShizukuDriver.kt").readText()
        assertFalse("Hardcoded { 1080 } width must be removed", driverSrc.contains("{ 1080 }"))
        assertFalse("Hardcoded { 2400 } height must be removed", driverSrc.contains("{ 2400 }"))
        assertTrue(driverSrc.contains("resolveLiveDisplaySizePx"))

        val controllerSrc = resolveAppFile("src/sideload/java/com/harmony/app/cua/SideloadCuaController.kt").readText()
        assertTrue(controllerSrc.contains("currentWindowMetrics"))
        assertTrue(controllerSrc.contains("displayMetrics"))
        assertTrue(controllerSrc.contains("resolveLiveDisplaySizePx"))
    }

    // -------------------------------------------------------------------------
    // (f) [HIGH-5] & [HIGH-6] Single-source-of-truth catalog sizes & clean defaults
    // -------------------------------------------------------------------------

    @Test
    fun high5AndHigh6_catalogSizesAreConsistentAndStaleLegacyDefaultsRemoved() {
        val coreBytes = HarmonyPackCatalog.CORE_PACK.totalBytes
        assertEquals(ModelCatalog.V8_CORE_TOTAL_BYTES, coreBytes)
        val expectedCoreGib = "~${HarmonyPackCatalog.formatPackGib(coreBytes)}"
        val expectedVoiceGib = "~${HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.VOICE_DESCRIPTOR.defaultSizeBytes)}"
        val expectedImageGib = "~${HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.IMAGE_GENERATION_DESCRIPTOR.defaultSizeBytes)}"

        // 3-Option Model Catalog strictly preserved
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)

        // ImageModelCatalog.computeOnboardingDownloadPlan uses dynamic byte formatting (no >=20 GiB -> "~21 GB" override)
        val plan = ImageModelCatalog.computeOnboardingDownloadPlan(qwen4BundleBytes = coreBytes, includeImagePack = false)
        assertNotEquals("~21 GB", plan.qwen4SizeLabel)
        assertEquals("~${ImageModelCatalog.formatPackSizeGb(coreBytes)}", plan.qwen4SizeLabel)

        // EngramChoice & Localization match actual live catalog GiB consistently
        assertTrue(EngramChoice.Q4_FAST.label.contains(expectedCoreGib))
        assertTrue(EngramChoice.Q4_FAST.chipLabel.contains(expectedCoreGib))
        assertTrue(EnglishStrings.onboardingSubtitle.contains(expectedCoreGib))
        assertTrue(EnglishStrings.onboardingSubtitle.contains(expectedVoiceGib))
        assertTrue(EnglishStrings.onboardingSubtitle.contains(expectedImageGib))
        assertTrue(ArabicStrings.onboardingSubtitle.contains(expectedCoreGib))
        assertTrue(ArabicStrings.onboardingSubtitle.contains(expectedVoiceGib))
        assertTrue(ArabicStrings.onboardingSubtitle.contains(expectedImageGib))

        // Zero contradictory legacy pack sizes or stale 96.02%/95.49% in strings.xml, ModelsScreen, Localization
        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        for (xml in listOf(enXml, arXml)) {
            assertFalse("Stale ~22.4 GiB must not appear in strings.xml", xml.contains("~22.4 GiB"))
            assertFalse("Stale ~16.1 GiB must not appear in strings.xml", xml.contains("~16.1 GiB"))
            assertFalse("Stale ~1.0 GiB must not appear in strings.xml", xml.contains("~1.0 GiB"))
        }
        val modelsScreenSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertFalse(modelsScreenSrc.contains("~22.4 GiB"))

        val locSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyLocalization.kt").readText()
        assertFalse("Stale 96.02% metric must not appear in HarmonyLocalization", locSrc.contains("96.02%"))
        assertFalse("Stale 95.49% metric must not appear in HarmonyLocalization", locSrc.contains("95.49%"))
        assertFalse("Hardcoded ~21 GB must not appear in HarmonyLocalization", locSrc.contains("~21 GB"))
        assertFalse("Hardcoded ~32 GB must not appear in HarmonyLocalization", locSrc.contains("~32 GB"))

        // [HIGH-6] FlagReportStore defaults to active FLUX.2 pack ID, never stale ming-image-0.2-design
        val flagFile = File(tempFolder.root, "flags.json")
        val saved = FlagReportStore.saveImageReport(
            storeFile = flagFile,
            category = FlagReportStore.IMAGE_CATEGORIES.first(),
            note = "test",
            imageRefOrPromptFingerprint = "img_ref_1",
            modelProfile = "",
            redactLocally = true,
        )
        assertEquals(ImageModelCatalog.defaultOfficialPack().id, saved.modelProfile)
        assertNotEquals("ming-image-0.2-design", saved.modelProfile)

        // [HIGH-6] V7_TARGET_PLACEHOLDER removed from HarmonyPackCatalog
        val packCatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/models/HarmonyPackCatalog.kt").readText()
        assertFalse(packCatSrc.contains("V7_TARGET_PLACEHOLDER"))

        // [HIGH-6] HarmonyEngineService routes default artifact paths cleanly through ModelCatalog
        val engineSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engineSvcSrc.contains("ModelCatalog.resolveDefaultLocalPaths("))
        assertFalse(engineSvcSrc.contains("Qwen4-35B-A3B-Harmony-V6B_fitq_10g_ac.q4rm"))
        assertFalse(engineSvcSrc.contains("dflash2_oceanz_hvx_w4q8.q4d"))

        // ModelCatalog.resolveDefaultLocalPaths prefers V8 over legacy when present
        val fakeModelsDir = tempFolder.newFolder("models_resolve")
        File(fakeModelsDir, ModelCatalog.V5A_TRUNK_FILENAME).writeBytes(byteArrayOf(1))
        val legacyResolved = ModelCatalog.resolveDefaultLocalPaths(fakeModelsDir)
        assertTrue(legacyResolved.modelPath.endsWith(ModelCatalog.V5A_TRUNK_FILENAME))
        File(fakeModelsDir, ModelCatalog.V8_TRUNK_FILENAME).writeBytes(byteArrayOf(2))
        val v8Resolved = ModelCatalog.resolveDefaultLocalPaths(fakeModelsDir)
        assertTrue(v8Resolved.modelPath.endsWith(ModelCatalog.V8_TRUNK_FILENAME))
    }
}
