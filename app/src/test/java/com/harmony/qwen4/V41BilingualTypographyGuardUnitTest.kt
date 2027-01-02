// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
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
import com.harmony.qwen4.image.OcrVerificationDecision
import com.harmony.qwen4.image.PaperWritingSurface
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the v4.1 FLUX.2-klein-4B bilingual Arabic + English typography guard:
 * 1. Bilingual `Waraqa` OCR `CER == 0%` gate rejecting single-character Arabic dot/letter OR
 *    English subtitle drift (`Arabic Coffiee`, `Exit 35 Riyalh`, `EID MBARAK 2026`,
 *    `EIID IUBARAK 2026`, `ممرح ٣٥ الرياض`) while accepting exact bilingual renders.
 * 2. Stronger HarfBuzz `ReferenceCardLayout` geometry (`>= 42 px` / `~8.5%` English subtitle
 *    floor on `512px` card, bold weight + positive letter spacing on all-caps subtitles, and
 *    generous vertical clearance around Arabic descenders & dots).
 * 3. Front-facing / gentle-perspective fidelity & bilingual verbatim preservation directive in
 *    `ArabicPromptTypographyParser.buildNativeF2EditPrompt()`.
 * 4. End-to-end `ImageOrchestrator` `arabic_f2_ocr_verify` stage rejecting English-only and
 *    Arabic-only drift and triggering deterministic 2D HarfBuzz bilingual repair.
 */
class V41BilingualTypographyGuardUnitTest {

    @Test
    fun bilingualOcrVerifierRejectsAllAuditedEnglishAndArabicDefectsAndAcceptsExactBilingual() {
        val candidatePng = "FLUX2_F2_CANDIDATE_PNG".toByteArray()
        val harfBuzzPng = "HARFBUZZ_2D_REPAIR_PNG".toByteArray()

        // 1. Exact bilingual match: Saudi Highway Sign ("طريق الملك فهد" + "King Fahd Rd") -> ACCEPT
        val exactHighway = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "طريق الملك فهد",
            expectedEnglishTexts = listOf("King Fahd Rd"),
            ocrObservedText = "طريق الملك فهد\nKing Fahd Rd",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertTrue("Exact bilingual highway sign must be accepted", exactHighway.accepted)
        assertTrue(exactHighway.arabicAccepted)
        assertTrue(exactHighway.englishAccepted)
        assertFalse(exactHighway.fellBackToHarfBuzz)
        assertEquals(0.0f, exactHighway.cer, 0.0001f)
        assertEquals(0.0f, exactHighway.arabicCer, 0.0001f)
        assertEquals(0.0f, exactHighway.englishCer, 0.0001f)
        assertTrue(exactHighway.failedEnglishSubtitles.isEmpty())
        assertArrayEquals(candidatePng, exactHighway.finalPngBytes)

        // Case-insensitive exact English match ("KING FAHD RD") -> ACCEPT
        val caseInsensitiveOk = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "طريق الملك فهد",
            expectedEnglishTexts = listOf("King Fahd Rd"),
            ocrObservedText = "طريق الملك فهد\nKING FAHD RD",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertTrue("Case-insensitive exact English match must pass CER == 0%", caseInsensitiveOk.accepted)
        assertEquals(0.0f, caseInsensitiveOk.englishCer, 0.0001f)

        // All 6 exact audited scenes pass CER == 0%
        val exactAuditScenes = listOf(
            Triple("طريق الملك فهد", listOf("King Fahd Rd"), "طريق الملك فهد\nKing Fahd Rd"),
            Triple("قهوة عربية", listOf("Arabic Coffee"), "قهوة عربية\nArabic Coffee"),
            Triple("الرياض ٢٠٢٦", listOf("Riyadh 2026"), "الرياض ٢٠٢٦\nRiyadh 2026"),
            Triple("هارموني", listOf("Harmony"), "هارموني\nHarmony"),
            Triple("مخرج ٣٥ الرياض", listOf("Exit 35 Riyadh"), "مخرج ٣٥ الرياض\nExit 35 Riyadh"),
            Triple("عيد مبارك ٢٠٢٦", listOf("EID MUBARAK 2026"), "عيد مبارك ٢٠٢٦\nEID MUBARAK 2026"),
        )
        for ((ar, enList, obs) in exactAuditScenes) {
            val dec = ArabicTypographyHarmonizer.verifyBilingualF2Text(
                expectedArabic = ar,
                expectedEnglishTexts = enList,
                ocrObservedText = obs,
                candidatePngBytes = candidatePng,
                harfBuzzFallbackPngBytes = harfBuzzPng,
            )
            assertTrue("Exact scene ($ar / $enList) must be accepted", dec.accepted)
            assertEquals(0.0f, dec.cer, 0.0001f)
        }

        // 2. REJECT "Arabic Coffiee" even when Arabic "قهوة عربية" is 100% exact!
        val coffieeReject = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "قهوة عربية",
            expectedEnglishTexts = listOf("Arabic Coffee"),
            ocrObservedText = "قهوة عربية\nArabic Coffiee",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertFalse("Must REJECT stray 'i' in 'Arabic Coffiee'", coffieeReject.accepted)
        assertTrue("Arabic headline itself was exact", coffieeReject.arabicAccepted)
        assertFalse("English subtitle drifted and must fail", coffieeReject.englishAccepted)
        assertTrue(coffieeReject.englishCer > 0.0f)
        assertTrue(coffieeReject.cer > 0.0f)
        assertTrue(coffieeReject.fellBackToHarfBuzz)
        assertEquals(listOf("Arabic Coffee"), coffieeReject.failedEnglishSubtitles)
        assertArrayEquals(harfBuzzPng, coffieeReject.finalPngBytes)

        // 3. REJECT "Exit 35 Riyalh" (oblique 3D tilt d -> l)
        val riyalhReject = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "مخرج ٣٥ الرياض",
            expectedEnglishTexts = listOf("Exit 35 Riyadh"),
            ocrObservedText = "مخرج ٣٥ الرياض\nExit 35 Riyalh",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertFalse("Must REJECT 'Exit 35 Riyalh'", riyalhReject.accepted)
        assertFalse(riyalhReject.englishAccepted)
        assertTrue(riyalhReject.englishCer > 0.0f)
        assertEquals(listOf("Exit 35 Riyadh"), riyalhReject.failedEnglishSubtitles)
        assertArrayEquals(harfBuzzPng, riyalhReject.finalPngBytes)

        // 4. REJECT "EID MBARAK 2026" (BF16 thin small-caps collapse)
        val mbarakReject = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "عيد مبارك ٢٠٢٦",
            expectedEnglishTexts = listOf("EID MUBARAK 2026"),
            ocrObservedText = "عيد مبارك ٢٠٢٦\nEID MBARAK 2026",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertFalse("Must REJECT 'EID MBARAK 2026'", mbarakReject.accepted)
        assertTrue(mbarakReject.arabicAccepted)
        assertFalse(mbarakReject.englishAccepted)
        assertTrue(mbarakReject.englishCer > 0.0f)
        assertEquals(listOf("EID MUBARAK 2026"), mbarakReject.failedEnglishSubtitles)
        assertArrayEquals(harfBuzzPng, mbarakReject.finalPngBytes)

        // 5. REJECT "EIID IUBARAK 2026" (V8_ETN2 thin small-caps collapse)
        val iubarakReject = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "عيد مبارك ٢٠٢٦",
            expectedEnglishTexts = listOf("EID MUBARAK 2026"),
            ocrObservedText = "عيد مبارك ٢٠٢٦\nEIID IUBARAK 2026",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertFalse("Must REJECT 'EIID IUBARAK 2026'", iubarakReject.accepted)
        assertTrue(iubarakReject.arabicAccepted)
        assertFalse(iubarakReject.englishAccepted)
        assertTrue(iubarakReject.englishCer > 0.0f)
        assertArrayEquals(harfBuzzPng, iubarakReject.finalPngBytes)

        // 6. REJECT missing/corrupted Arabic dot ("ممرح ٣٥ الرياض" & "محرج ٣٥ الرياض") even when English is exact!
        val missingDotReject = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "مخرج ٣٥ الرياض",
            expectedEnglishTexts = listOf("Exit 35 Riyadh"),
            ocrObservedText = "ممرح ٣٥ الرياض\nExit 35 Riyadh",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertFalse("Must REJECT missing dot 'ممرح ٣٥ الرياض'", missingDotReject.accepted)
        assertFalse(missingDotReject.arabicAccepted)
        assertTrue(missingDotReject.englishAccepted)
        assertTrue(missingDotReject.arabicCer > 0.0f)
        assertArrayEquals(harfBuzzPng, missingDotReject.finalPngBytes)

        val singleDotDropReject = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "مخرج ٣٥ الرياض",
            expectedEnglishTexts = listOf("Exit 35 Riyadh"),
            ocrObservedText = "محرج ٣٥ الرياض\nExit 35 Riyadh",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertFalse("Must REJECT dropped dot on خ ('محرج')", singleDotDropReject.accepted)
        assertFalse(singleDotDropReject.arabicAccepted)

        val mingDotHallucinationReject = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "عيد مبارك ٢٠٢٦",
            expectedEnglishTexts = listOf("EID MUBARAK 2026"),
            ocrObservedText = "غيد مبارك ٢٠٢٦\nEID MUBARAK 2026",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertFalse("Must REJECT hallucinated dot turning ع into غ ('غيد')", mingDotHallucinationReject.accepted)
        assertFalse(mingDotHallucinationReject.arabicAccepted)

        // 7. REJECT missing Western English digits even when Arabic Eastern numerals exist!
        val missingEnYearReject = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "الرياض ٢٠٢٦",
            expectedEnglishTexts = listOf("Riyadh 2026"),
            ocrObservedText = "الرياض ٢٠٢٦\nRiyadh",
            candidatePngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
        )
        assertFalse("Eastern Arabic ٢٠٢٦ must NEVER mask missing ASCII 2026 in English subtitle", missingEnYearReject.accepted)
        assertTrue(missingEnYearReject.arabicAccepted)
        assertFalse(missingEnYearReject.englishAccepted)

        // 8. REJECT stray attached characters on either Arabic or English (bounded match enforcement!)
        val strayEnLetter = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "قهوة عربية",
            expectedEnglishTexts = listOf("Arabic Coffee"),
            ocrObservedText = "قهوة عربية\nArabic Coffeee",
        )
        assertFalse("Stray trailing 'e' must fail bounded token match", strayEnLetter.accepted)

        val strayArDigit = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "عيد مبارك ٢٠٢٦",
            expectedEnglishTexts = listOf("EID MUBARAK 2026"),
            ocrObservedText = "عيد مبارك ٢٠٢٦٠\nEID MUBARAK 2026",
        )
        assertFalse("Stray trailing Arabic digit must fail bounded Arabic match", strayArDigit.accepted)

        // 9. Multi-subtitle guard: ALL non-empty preservedEnglishTexts must match CER == 0%
        val multiOk = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "طريق الملك فهد",
            expectedEnglishTexts = listOf("King Fahd Rd", "Exit 35"),
            ocrObservedText = "طريق الملك فهد\nKing Fahd Rd\nExit 35",
        )
        assertTrue(multiOk.accepted)

        val multiPartialFail = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "طريق الملك فهد",
            expectedEnglishTexts = listOf("King Fahd Rd", "Exit 35"),
            ocrObservedText = "طريق الملك فهد\nKing Fahd Rd\nExit 36",
        )
        assertFalse(multiPartialFail.accepted)
        assertEquals(listOf("Exit 35"), multiPartialFail.failedEnglishSubtitles)

        // 10. evaluateOcrRelightGuard forwards expectedEnglishTexts cleanly
        val relightEnFail = ArabicTypographyHarmonizer.evaluateOcrRelightGuard(
            expectedArabic = "قهوة عربية",
            ocrObservedText = "قهوة عربية\nArabic Coffiee",
            relightPngBytes = candidatePng,
            harfBuzzFallbackPngBytes = harfBuzzPng,
            expectedEnglishTexts = listOf("Arabic Coffee"),
        )
        assertFalse(relightEnFail.accepted)
        assertArrayEquals(harfBuzzPng, relightEnFail.finalPngBytes)
    }

    @Test
    fun referenceCardLayoutEnforcesLegibleEnglishSubtitleFloorBoldAllCapsTrackingAndDotClearance() {
        val eidPlan = ArabicPromptTypographyParser.parseAndRewrite(
            "Emerald cotton cardstock Eid greeting card reading \"عيد مبارك ٢٠٢٦\" above \"EID MUBARAK 2026\"",
        )
        assertEquals(ArabicTypographyPreset.CLASSIC_NASKH, eidPlan.inferredPreset)
        assertEquals("عيد مبارك ٢٠٢٦", eidPlan.requestedArabicText)
        assertEquals(listOf("EID MUBARAK 2026"), eidPlan.preservedEnglishTexts)

        val eidLayout = ArabicTypographyHarmonizer.computeReferenceCardLayout(eidPlan, 512, 512)
        assertTrue(
            "512px card English subtitle (${eidLayout.englishFontSizePx}px) must be >= 42px (>= ~8.2% of card height)",
            eidLayout.englishFontSizePx >= 42f,
        )
        assertTrue(
            "English subtitle must stay strictly smaller than Arabic headline",
            eidLayout.arabicFontSizePx > eidLayout.englishFontSizePx,
        )
        assertTrue("English subtitle must use bold weight even on CLASSIC_NASKH", eidLayout.englishBoldWeight)
        assertTrue(
            "All-caps English subtitle must use positive letterSpacing in [0.04f, 0.06f], got ${eidLayout.englishLetterSpacingEm}",
            eidLayout.englishLetterSpacingEm in 0.04f..0.06f,
        )
        assertTrue(
            "Generous top dot clearance (>= 12px) prevents خ/ة/ق dots nearing border",
            eidLayout.arabicDotClearanceTopPx >= 12f,
        )
        assertTrue(
            "Generous bottom dot clearance (>= 14px) prevents ج/ي descenders & dots nearing divider",
            eidLayout.arabicDotClearanceBottomPx >= 14f,
        )
        assertTrue(
            "Generous bilingual divider gap (>= 22px) separates Arabic dots from divider & subtitle",
            eidLayout.dividerGapPx >= 22f,
        )

        // Verify ALL 7 presets at 512x512 satisfy the >= 42px English subtitle floor, dot margins & WCAG >= 4.5:1
        val mixedPlanBase = ArabicPromptTypographyParser.parseAndRewrite(
            "Sign reading \"مخرج ٣٥ الرياض\" above \"Exit 35 Riyadh\"",
        )
        for (preset in ArabicTypographyPreset.entries) {
            val layout = ArabicTypographyHarmonizer.computeReferenceCardLayout(
                plan = mixedPlanBase.copy(inferredPreset = preset),
                width = 512,
                height = 512,
            )
            assertTrue(
                "Preset $preset 512px English subtitle (${layout.englishFontSizePx}px) must be >= 42px",
                layout.englishFontSizePx >= 42f,
            )
            assertTrue("Preset $preset Arabic headline must exceed English subtitle", layout.arabicFontSizePx > layout.englishFontSizePx)
            assertTrue("Preset $preset must force bold subtitle weight", layout.englishBoldWeight)
            assertEquals(
                "Mixed-case subtitle should use gentle positive tracking",
                ArabicTypographyHarmonizer.MIXED_CASE_ENGLISH_LETTER_SPACING_EM,
                layout.englishLetterSpacingEm,
                0.0001f,
            )
            assertTrue(layout.arabicDotClearanceTopPx >= 12f)
            assertTrue(layout.arabicDotClearanceBottomPx >= 14f)
            assertTrue(layout.dividerGapPx >= 22f)
            assertTrue(layout.palette.contrastRatio >= 4.5f)
            assertTrue(
                ArabicTextOverlayCompositor.contrastRatio(layout.palette.subtitleInkArgb, layout.palette.panelBgArgb) >= 4.5f,
            )
        }

        // Arabic-only card has zero English subtitle, zero letter spacing, zero divider gap, and intact dot margins
        val arOnlyPlan = ArabicPromptTypographyParser.parseAndRewrite("Wooden cafe sign saying \"قهوة عربية\"")
        val arOnlyLayout = ArabicTypographyHarmonizer.computeReferenceCardLayout(arOnlyPlan, 512, 512)
        assertEquals("", arOnlyLayout.englishSubtitle)
        assertEquals(0f, arOnlyLayout.englishFontSizePx, 0.0001f)
        assertEquals(0f, arOnlyLayout.englishLetterSpacingEm, 0.0001f)
        assertEquals(0f, arOnlyLayout.dividerGapPx, 0.0001f)
        assertFalse(arOnlyLayout.englishBoldWeight)
        assertTrue(arOnlyLayout.arabicDotClearanceTopPx >= 12f)
        assertTrue(arOnlyLayout.arabicDotClearanceBottomPx >= 14f)

        // All-caps detector edge cases
        assertTrue(ArabicTypographyHarmonizer.isAllCapsEnglishSubtitle("EID MUBARAK 2026"))
        assertTrue(ArabicTypographyHarmonizer.isAllCapsEnglishSubtitle("EXIT 35 RIYADH"))
        assertFalse(ArabicTypographyHarmonizer.isAllCapsEnglishSubtitle("King Fahd Rd"))
        assertFalse(ArabicTypographyHarmonizer.isAllCapsEnglishSubtitle("Arabic Coffee"))
        assertFalse(ArabicTypographyHarmonizer.isAllCapsEnglishSubtitle("2026"))
    }

    @Test
    fun buildNativeF2EditPromptEnforcesFrontFacingGentleAngleAndBilingualVerbatimPreservation() {
        val hostileScene =
            "Extreme 3D tilt oblique angled tilted dutch angle calligraphy sign reading \"مخرج ٣٥ الرياض\" above \"Exit 35 Riyadh\""
        val forbidden = listOf("calligraphy", "ornate lettering", "hand-lettered", "angled", "tilted", "slanted", "skewed", "oblique", "dutch angle")

        val bilingualPlan = ArabicPromptTypographyParser.parseAndRewrite(
            "Overhead highway gantry sign reading \"مخرج ٣٥ الرياض\" above \"Exit 35 Riyadh\"",
        )
        assertEquals(ArabicTypographyPreset.HIGHWAY_SIGN, bilingualPlan.inferredPreset)
        assertEquals(listOf("Exit 35 Riyadh"), bilingualPlan.preservedEnglishTexts)

        for (preset in ArabicTypographyPreset.entries) {
            val prompt = ArabicPromptTypographyParser.buildNativeF2EditPrompt(
                plan = bilingualPlan.copy(inferredPreset = preset),
                userScenePrompt = hostileScene,
            )
            assertTrue(prompt.startsWith(ArabicPromptTypographyParser.F2_RULE_A_LOCK_PREFIX))
            val lower = prompt.lowercase()
            assertTrue("Prompt must enforce front-facing alignment: $prompt", lower.contains("front-facing"))
            assertTrue("Prompt must specify gentle near-parallel camera plane: $prompt", lower.contains("gentle near-parallel"))
            assertTrue("Prompt must reject harsh 3D foreshortening: $prompt", lower.contains("zero harsh 3d foreshortening"))
            assertTrue("Prompt must require verbatim Arabic & English preservation: $prompt", lower.contains("verbatim"))
            assertTrue("Prompt must explicitly lock Arabic dots and numerals: $prompt", lower.contains("dot") && lower.contains("numeral"))
            assertTrue("Prompt must preserve the exact English subtitle text: $prompt", prompt.contains("\"Exit 35 Riyadh\""))
            for (bad in forbidden) {
                assertFalse("Preset $preset must NEVER emit trigger '$bad': $prompt", lower.contains(bad))
            }
        }
    }

    @Test
    fun imageOrchestratorBilingualF2OcrGateAcceptsExactAndRepairsEitherArabicOrEnglishDrift() = runBlocking<Unit> {
        val refCardPath = "/cache/exports/arabic_ref_bilingual.png"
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
            ): String = """{"safety_ok":true,"anatomy_ok":true,"arabic_text_ok":true,"prompt_match":0.96}"""

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = listOf(
                ImageRenderSlotResult(
                    jobs.first().slotId,
                    success = true,
                    savedMediaRef = "f2_bilingual.png",
                    pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                ),
            )
        }

        // Case 1: Exact Arabic + exact English -> ACCEPT directly, skip 2D HarfBuzz paste
        var compositeCalled1 = false
        val stages1 = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            compositeArabicText = { _, _ ->
                compositeCalled1 = true
                true
            },
            renderArabicReferenceCard = { _, _, _, _ -> refCardPath },
            readF2OcrText = { "طريق الملك فهد\nKing Fahd Rd" },
        )
        val bb1 = PipelineBlackboard(
            runId = 2001L,
            userPrompt = "Blue Riyadh highway sign reading \"طريق الملك فهد\" above \"King Fahd Rd\"",
            isIncognito = false,
            isArabicUi = false,
        )
        val res1 = HardwareLeaseScheduler(mockExecutor).run(stages1, bb1)
        assertTrue(res1.success)
        assertEquals(true, bb1.extras["arabicF2OcrAccepted"])
        assertEquals(true, bb1.extras["arabicF2BilingualOcrAccepted"])
        assertEquals(true, bb1.extras["arabicF2OcrArabicAccepted"])
        assertEquals(true, bb1.extras["arabicF2OcrEnglishAccepted"])
        assertFalse("2D HarfBuzz repair must NOT overwrite exact bilingual F=2 render", compositeCalled1)

        // Case 2: Arabic exact ("قهوة عربية"), English drifted ("Arabic Coffiee") -> MUST trigger 2D HarfBuzz bilingual repair!
        var compositeCalled2 = false
        var repairArabic2 = ""
        var repairSubtitle2 = ""
        val stages2 = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            compositeArabicText = { bb, targetAr ->
                compositeCalled2 = true
                repairArabic2 = targetAr
                repairSubtitle2 = (bb.extras["arabicFallbackSubtitleEn"] as? String).orEmpty()
                true
            },
            renderArabicReferenceCard = { _, _, _, _ -> refCardPath },
            readF2OcrText = { "قهوة عربية\nArabic Coffiee" },
        )
        val bb2 = PipelineBlackboard(
            runId = 2002L,
            userPrompt = "Carved wooden cafe sign saying \"قهوة عربية\" above \"Arabic Coffee\"",
            isIncognito = false,
            isArabicUi = false,
        )
        val res2 = HardwareLeaseScheduler(mockExecutor).run(stages2, bb2)
        assertTrue(res2.success)
        assertEquals(true, bb2.extras["arabicF2OcrFallbackTriggered"])
        assertEquals(true, bb2.extras["arabicNeedsCleanPlateInpaint"])
        assertEquals(true, bb2.extras["arabicF2OcrArabicAccepted"])
        assertEquals(false, bb2.extras["arabicF2OcrEnglishAccepted"])
        assertTrue("English typo 'Arabic Coffiee' MUST trigger deterministic 2D HarfBuzz repair", compositeCalled2)
        assertEquals("قهوة عربية", repairArabic2)
        assertEquals("Arabic Coffee", repairSubtitle2)

        // Case 3: Gold-foil Eid card with exact Arabic + "EIID IUBARAK 2026" -> MUST trigger 2D HarfBuzz repair with exact subtitle!
        var compositeCalled3 = false
        var capturedDecision3: OcrVerificationDecision? = null
        val stages3 = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            compositeArabicText = { _, _ ->
                compositeCalled3 = true
                true
            },
            renderArabicReferenceCard = { _, _, _, _ -> refCardPath },
            verifyF2BilingualWithOcr = { _, expAr, expEn ->
                ArabicTypographyHarmonizer.verifyBilingualF2Text(
                    expectedArabic = expAr,
                    expectedEnglishTexts = expEn,
                    ocrObservedText = "عيد مبارك ٢٠٢٦\nEIID IUBARAK 2026",
                ).also { capturedDecision3 = it }
            },
        )
        val bb3 = PipelineBlackboard(
            runId = 2003L,
            userPrompt = "Emerald Eid greeting card reading \"عيد مبارك ٢٠٢٦\" above \"EID MUBARAK 2026\"",
            isIncognito = false,
            isArabicUi = false,
        )
        val res3 = HardwareLeaseScheduler(mockExecutor).run(stages3, bb3)
        assertTrue(res3.success)
        val decision3 = requireNotNull(capturedDecision3)
        assertTrue(decision3.arabicAccepted)
        assertFalse(decision3.englishAccepted)
        assertEquals(listOf("EID MUBARAK 2026"), decision3.failedEnglishSubtitles)
        assertTrue("Gold-foil 'EIID IUBARAK 2026' MUST trigger 2D HarfBuzz bilingual repair", compositeCalled3)
        assertEquals("EID MUBARAK 2026", bb3.extras["arabicFallbackSubtitleEn"])

        // Case 4: Missing dot "ممرح ٣٥ الرياض" + "Exit 35 Riyalh" -> MUST trigger 2D HarfBuzz bilingual repair!
        var compositeCalled4 = false
        val stages4 = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            compositeArabicText = { _, _ ->
                compositeCalled4 = true
                true
            },
            renderArabicReferenceCard = { _, _, _, _ -> refCardPath },
            readF2OcrText = { "ممرح ٣٥ الرياض\nExit 35 Riyalh" },
        )
        val bb4 = PipelineBlackboard(
            runId = 2004L,
            userPrompt = "Overhead highway gantry sign reading \"مخرج ٣٥ الرياض\" above \"Exit 35 Riyadh\"",
            isIncognito = false,
            isArabicUi = false,
        )
        val res4 = HardwareLeaseScheduler(mockExecutor).run(stages4, bb4)
        assertTrue(res4.success)
        assertEquals(false, bb4.extras["arabicF2OcrArabicAccepted"])
        assertEquals(false, bb4.extras["arabicF2OcrEnglishAccepted"])
        assertEquals(true, bb4.extras["arabicF2OcrFallbackTriggered"])
        assertEquals("Exit 35 Riyadh", bb4.extras["arabicFallbackSubtitleEn"])
        assertTrue(compositeCalled4)
    }

    @Test
    fun calligraphyAndHandwritingOnPaperPromptsRouteToModeBHarfBuzzCreamParchmentEdit() = runBlocking<Unit> {
        // 1. English hand-writing calligraphy prompt ("hand writing Arabic calligraphy 'بسم الله'")
        val qalamPrompt = "Close-up of a hand writing Arabic calligraphy 'بسم الله' on cream parchment paper with a bamboo qalam"
        val qalamPlan = ArabicPromptTypographyParser.parseAndRewrite(qalamPrompt)
        assertTrue("Calligraphy writing prompt MUST extract Arabic text for Mode B", qalamPlan.hasRequestedArabicText)
        assertEquals("بسم الله", qalamPlan.requestedArabicText)
        assertEquals(ArabicTypographyPreset.CLASSIC_NASKH, qalamPlan.inferredPreset)
        assertEquals(PaperWritingSurface.HAND_QALAM_PAPER, ArabicPromptTypographyParser.detectPaperWritingSurface(qalamPrompt))

        // Crisp black HarfBuzz ink on warm cream parchment card (WCAG >= 10:1!)
        val qalamLayout = ArabicTypographyHarmonizer.computeReferenceCardLayout(qalamPlan, 512, 512)
        assertTrue(
            "Parchment card panel must be light cream (luma > 0.80)",
            ArabicTextOverlayCompositor.relativeLuminance(qalamLayout.palette.panelBgArgb) > 0.80f,
        )
        assertTrue(
            "Parchment card ink must be crisp black (luma < 0.05)",
            ArabicTextOverlayCompositor.relativeLuminance(qalamLayout.palette.primaryInkArgb) < 0.05f,
        )
        assertTrue("Black-on-cream parchment contrast must be >= 10:1", qalamLayout.palette.contrastRatio >= 10.0f)

        val qalamF2Prompt = ArabicPromptTypographyParser.buildNativeF2EditPrompt(qalamPlan, qalamPrompt)
        assertTrue(qalamF2Prompt.startsWith(ArabicPromptTypographyParser.F2_RULE_A_LOCK_PREFIX))
        val qalamLower = qalamF2Prompt.lowercase()
        assertTrue("Must keep realistic hand + single bamboo qalam pen: $qalamF2Prompt", qalamLower.contains("single bamboo qalam"))
        assertTrue("Must specify cream parchment paper: $qalamF2Prompt", qalamLower.contains("cream parchment paper"))
        assertTrue("Must require unobstructed crystal-clear letters & dots: $qalamF2Prompt", qalamLower.contains("unobstructed"))
        assertFalse("Must never emit diffusion text-rewriting trigger 'calligraphy'", qalamLower.contains("calligraphy"))

        // 2. Explicit literal-marker Arabic handwriting prompts ("يد تكتب: بسم الله على ورق", "يد تكتب عبارة بسم الله على ورق")
        val arWritePlan = ArabicPromptTypographyParser.parseAndRewrite("يد تكتب: بسم الله على ورق")
        assertTrue(arWritePlan.hasRequestedArabicText)
        assertEquals("بسم الله", arWritePlan.requestedArabicText)
        assertEquals(ArabicTypographyPreset.CLASSIC_NASKH, arWritePlan.inferredPreset)
        assertEquals(PaperWritingSurface.HAND_QALAM_PAPER, ArabicPromptTypographyParser.detectPaperWritingSurface(arWritePlan.originalPrompt))

        val arWritePhrasePlan = ArabicPromptTypographyParser.parseAndRewrite("يد تكتب عبارة العلم نور على ورق")
        assertTrue(arWritePhrasePlan.hasRequestedArabicText)
        assertEquals("العلم نور", arWritePhrasePlan.requestedArabicText)
        assertEquals(PaperWritingSurface.HAND_QALAM_PAPER, ArabicPromptTypographyParser.detectPaperWritingSurface(arWritePhrasePlan.originalPrompt))

        // 3. Explicit literal-marker Arabic calligraphy phrase ("خط عربي: بسم الله الرحمن الرحيم على ورق عتيق")
        val arCalligPlan = ArabicPromptTypographyParser.parseAndRewrite("خط عربي: بسم الله الرحمن الرحيم على ورق عتيق")
        assertTrue(arCalligPlan.hasRequestedArabicText)
        assertEquals("بسم الله الرحمن الرحيم", arCalligPlan.requestedArabicText)
        assertEquals(ArabicTypographyPreset.CLASSIC_NASKH, arCalligPlan.inferredPreset)
        assertEquals(PaperWritingSurface.PARCHMENT_PAPER, ArabicPromptTypographyParser.detectPaperWritingSurface(arCalligPlan.originalPrompt))

        // 4. Whiteboard, chalkboard & notebook writing prompts route cleanly to Mode B with surface-appropriate palettes
        val whiteboardPlan = ArabicPromptTypographyParser.parseAndRewrite("Classroom whiteboard reading \"أهلاً بكم\" above \"Welcome\"")
        assertTrue(whiteboardPlan.hasRequestedArabicText)
        assertEquals("أهلاً بكم", whiteboardPlan.requestedArabicText)
        assertEquals(listOf("Welcome"), whiteboardPlan.preservedEnglishTexts)
        assertEquals(PaperWritingSurface.WHITEBOARD, ArabicPromptTypographyParser.detectPaperWritingSurface(whiteboardPlan.originalPrompt))
        val wbLayout = ArabicTypographyHarmonizer.computeReferenceCardLayout(whiteboardPlan, 512, 512)
        assertTrue(wbLayout.palette.contrastRatio >= 10.0f)
        assertTrue(ArabicPromptTypographyParser.buildNativeF2EditPrompt(whiteboardPlan).lowercase().contains("whiteboard"))

        val chalkboardPlan = ArabicPromptTypographyParser.parseAndRewrite("Cafe chalkboard saying \"قهوة طازجة\" above \"Fresh Coffee\"")
        assertTrue(chalkboardPlan.hasRequestedArabicText)
        assertEquals(PaperWritingSurface.CHALKBOARD, ArabicPromptTypographyParser.detectPaperWritingSurface(chalkboardPlan.originalPrompt))
        val cbLayout = ArabicTypographyHarmonizer.computeReferenceCardLayout(chalkboardPlan, 512, 512)
        assertTrue(ArabicTextOverlayCompositor.relativeLuminance(cbLayout.palette.panelBgArgb) < 0.08f)
        assertTrue(ArabicTextOverlayCompositor.relativeLuminance(cbLayout.palette.primaryInkArgb) > 0.85f)
        assertTrue(ArabicPromptTypographyParser.buildNativeF2EditPrompt(chalkboardPlan).lowercase().contains("chalkboard"))

        val notebookPlan = ArabicPromptTypographyParser.parseAndRewrite("Open notebook page reading \"صباح الخير\"")
        assertTrue(notebookPlan.hasRequestedArabicText)
        assertEquals(PaperWritingSurface.NOTEBOOK, ArabicPromptTypographyParser.detectPaperWritingSurface(notebookPlan.originalPrompt))
        assertTrue(ArabicPromptTypographyParser.buildNativeF2EditPrompt(notebookPlan).lowercase().contains("notebook"))

        // 5. Generic non-literal writing scene ("صورة يد تكتب على ورق") must NOT hallucinate "على ورق" as rendered text!
        val genericNoPhrase = ArabicPromptTypographyParser.parseAndRewrite("صورة يد تكتب على ورق")
        assertFalse("Generic writing scene with no target Arabic phrase must stay untouched", genericNoPhrase.hasRequestedArabicText)

        // 6. End-to-end ImageOrchestrator Mode B routing for hand writing Arabic calligraphy on paper
        val refCardPath = "/cache/exports/arabic_ref_qalam.png"
        var capturedJob: ImageRenderJob? = null
        var renderedPlanText = ""
        val exec = object : HardwareLeaseExecutor {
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
                capturedJob = jobs.first()
                return listOf(
                    ImageRenderSlotResult(
                        jobs.first().slotId,
                        success = true,
                        savedMediaRef = "qalam_f2.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    ),
                )
            }
        }
        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            renderArabicReferenceCard = { _, plan, _, _ ->
                renderedPlanText = plan.requestedArabicText
                refCardPath
            },
            readF2OcrText = { "بسم الله" },
        )
        val bb = PipelineBlackboard(
            runId = 2005L,
            userPrompt = qalamPrompt,
            isIncognito = false,
            isArabicUi = false,
        )
        val res = HardwareLeaseScheduler(exec).run(stages, bb)
        assertTrue(res.success)
        assertEquals("بسم الله", renderedPlanText)
        assertEquals(refCardPath, capturedJob?.refImagePath)
        assertEquals(true, capturedJob?.isPhotoEdit)
        assertEquals(true, bb.extras["arabicF2NativeEditUsed"])
        assertEquals(true, bb.extras["arabicF2BilingualOcrAccepted"])
        assertTrue(capturedJob?.prompt?.lowercase()?.contains("single bamboo qalam") == true)
    }

    @Test
    fun buildNativeF2EditPromptPreservesRichCustomSceneDetailsAndUses768pxReferenceCardTier() = runBlocking<Unit> {
        val forbidden = listOf("calligraphy", "calligrapher", "ornate lettering", "hand-lettered", "angled", "tilted", "slanted", "skewed", "oblique", "dutch angle")

        // 1. Bakery storefront with fresh bread in the window
        val bakeryPrompt =
            "Warm bakery storefront with striped awning and fresh bread in the window, wooden sign reading \"مخبز الياسمين\" above \"Jasmine Bakery\", tilted oblique shot"
        val bakeryPlan = ArabicPromptTypographyParser.parseAndRewrite(bakeryPrompt)
        assertEquals("مخبز الياسمين", bakeryPlan.requestedArabicText)
        assertEquals(listOf("Jasmine Bakery"), bakeryPlan.preservedEnglishTexts)
        val bakeryF2 = ArabicPromptTypographyParser.buildNativeF2EditPrompt(bakeryPlan, bakeryPrompt)
        assertTrue(bakeryF2.startsWith(ArabicPromptTypographyParser.F2_RULE_A_LOCK_PREFIX))
        assertTrue("Custom bakery storefront context must survive: $bakeryF2", bakeryF2.contains("bakery storefront", ignoreCase = true))
        assertTrue("Custom bread window display must survive: $bakeryF2", bakeryF2.contains("fresh bread in the window", ignoreCase = true))
        assertTrue("Exact English subtitle must be locked: $bakeryF2", bakeryF2.contains("\"Jasmine Bakery\""))
        for (bad in forbidden) {
            assertFalse("Bakery prompt must strip trigger '$bad': $bakeryF2", bakeryF2.lowercase().contains(bad))
        }

        // 2. Modern Riyadh coffee shop storefront with limestone facade and people inside
        val roasteryPrompt =
            "Modern Riyadh coffee shop storefront with limestone facade and people inside, sign reading \"محمصة الرياض\" above \"Riyadh Roastery\""
        val roasteryPlan = ArabicPromptTypographyParser.parseAndRewrite(roasteryPrompt)
        val roasteryF2 = ArabicPromptTypographyParser.buildNativeF2EditPrompt(roasteryPlan, roasteryPrompt)
        assertTrue(roasteryF2.startsWith(ArabicPromptTypographyParser.F2_RULE_A_LOCK_PREFIX))
        assertTrue("Limestone facade must survive: $roasteryF2", roasteryF2.contains("limestone facade", ignoreCase = true))
        assertTrue("People inside must survive: $roasteryF2", roasteryF2.contains("people inside", ignoreCase = true))
        assertTrue(roasteryF2.contains("\"Riyadh Roastery\""))

        // 3. Hand holding a bamboo qalam pen writing unquoted Arabic on cream paper
        val qalamUnquoted =
            "Close-up of a calligrapher's hand holding a bamboo qalam pen writing السلام عليكم on cream paper, oblique skewed angle"
        val qalamPlan = ArabicPromptTypographyParser.parseAndRewrite(qalamUnquoted)
        assertTrue("Unquoted writing directive must extract Arabic text", qalamPlan.hasRequestedArabicText)
        assertEquals("السلام عليكم", qalamPlan.requestedArabicText)
        val qalamF2 = ArabicPromptTypographyParser.buildNativeF2EditPrompt(qalamPlan, qalamUnquoted)
        assertTrue(qalamF2.startsWith(ArabicPromptTypographyParser.F2_RULE_A_LOCK_PREFIX))
        assertTrue("Hand holding bamboo qalam pen must survive: $qalamF2", qalamF2.contains("hand holding a bamboo qalam pen", ignoreCase = true))
        assertTrue("Cream paper setting must survive: $qalamF2", qalamF2.contains("cream paper", ignoreCase = true))
        assertTrue("Single bamboo qalam guard must be present: $qalamF2", qalamF2.contains("single bamboo qalam", ignoreCase = true))
        for (bad in forbidden) {
            assertFalse("Qalam prompt must strip trigger '$bad': $qalamF2", qalamF2.lowercase().contains(bad))
        }

        // 4. ImageOrchestrator uses 768x768 reference card for >=768 targets (and 16-aligned 768-tier aspect ratios)
        assertEquals(768 to 768, ImageOrchestrator.referenceCardDimensionsForTarget("1:1", 1024, 1024))
        assertEquals(768 to 768, ImageOrchestrator.referenceCardDimensionsForTarget("1:1", 768, 768))
        assertEquals(1024 to 576, ImageOrchestrator.referenceCardDimensionsForTarget("16:9", 1280, 720))
        assertEquals(576 to 1024, ImageOrchestrator.referenceCardDimensionsForTarget("9:16", 720, 1280))
        assertEquals(512 to 512, ImageOrchestrator.referenceCardDimensionsForTarget("1:1", 512, 512))

        // End-to-end check: ImageOrchestrator passes default 512x512 bucket to renderArabicReferenceCard on 1:1 target!
        var seenRefW = 0
        var seenRefH = 0
        val exec = object : HardwareLeaseExecutor {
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
            ): List<ImageRenderSlotResult> = listOf(
                ImageRenderSlotResult(
                    jobs.first().slotId,
                    success = true,
                    savedMediaRef = "bakery_512.png",
                    pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                ),
            )
        }
        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            renderArabicReferenceCard = { _, _, w, h ->
                seenRefW = w
                seenRefH = h
                "/cache/exports/arabic_ref_512.png"
            },
            readF2OcrText = { "مخبز الياسمين\nJasmine Bakery" },
        )
        val bb = PipelineBlackboard(
            runId = 2006L,
            userPrompt = bakeryPrompt,
            isIncognito = false,
            isArabicUi = false,
        )
        val res = HardwareLeaseScheduler(exec).run(stages, bb)
        assertTrue(res.success)
        assertEquals(512, seenRefW)
        assertEquals(512, seenRefH)
        assertEquals(true, bb.extras["arabicF2BilingualOcrAccepted"])
    }

    @Test
    fun crit2AntiHardcodeGuardRemovesDemoOverfittedRegexesAndDerivesDynamicRoadSignColors() {
        // 1. Demo-overfitted street/holiday phrases alone (with NO generic sign/card surface keyword)
        // must NOT trigger hardcoded presets!
        assertEquals(
            ArabicTypographyPreset.MODERN_POSTER,
            ArabicPromptTypographyParser.inferPreset("Artistic illustration with \"طريق الملك فهد\""),
        )
        assertEquals(
            ArabicTypographyPreset.MODERN_POSTER,
            ArabicPromptTypographyParser.inferPreset("Minimalist digital banner reading \"عيد مبارك\""),
        )
        assertEquals(
            ArabicTypographyPreset.MODERN_POSTER,
            ArabicPromptTypographyParser.inferPreset("Minimalist digital banner reading \"رمضان كريم\""),
        )
        assertEquals(
            com.harmony.qwen4.data.ArabicOverlayStyle.SUBTLE_CAPTION,
            ArabicTextOverlayCompositor.inferOverlayStyle("Scenic skyline with \"طريق الملك\""),
        )
        assertEquals(
            com.harmony.qwen4.data.ArabicOverlayStyle.SUBTLE_CAPTION,
            ArabicTextOverlayCompositor.inferOverlayStyle("Lanterns saying eid mubarak at night"),
        )
        assertEquals(
            com.harmony.qwen4.data.ArabicOverlayStyle.SUBTLE_CAPTION,
            ArabicTextOverlayCompositor.inferOverlayStyle("Moonlit sky saying ramadan kareem"),
        )

        // 2. Genuine generic surface types still classify accurately!
        assertEquals(
            ArabicTypographyPreset.HIGHWAY_SIGN,
            ArabicPromptTypographyParser.inferPreset("لوحة طريق سريع مكتوب عليها المطار"),
        )
        assertEquals(
            ArabicTypographyPreset.CLASSIC_NASKH,
            ArabicPromptTypographyParser.inferPreset("بطاقة تهنئة مكتوب عليها ألف مبروك"),
        )
        assertEquals(
            com.harmony.qwen4.data.ArabicOverlayStyle.ROAD_SIGN,
            ArabicTextOverlayCompositor.inferOverlayStyle("Highway sign reading Exit 12"),
        )
        assertEquals(
            com.harmony.qwen4.data.ArabicOverlayStyle.GREETING_CARD,
            ArabicTextOverlayCompositor.inferOverlayStyle("Greeting card saying Congratulations"),
        )

        // 3. Road sign plate color is NEVER hardcoded to one country green; adapts to image pixels or prompt color
        val neutralSpec = ArabicTextOverlayCompositor.computeLayoutSpec(512, 512, "طريق المطار", "Highway sign")
        assertFalse("Neutral road sign must not hardcode Saudi emerald green", neutralSpec.plateColorArgb == 0xEB006C35.toInt())
        val blueSpec = ArabicTextOverlayCompositor.computeLayoutSpec(512, 512, "طريق المطار", "Blue highway sign")
        assertEquals(0xEB0A4D8C.toInt(), blueSpec.plateColorArgb)
        val greenSpec = ArabicTextOverlayCompositor.computeLayoutSpec(512, 512, "طريق المطار", "Green road sign")
        assertEquals(0xEB006C35.toInt(), greenSpec.plateColorArgb)
        val sampledBrown = ArabicTextOverlayCompositor.computeLayoutSpec(
            imageWidth = 512,
            imageHeight = 512,
            arabicText = "البلدة القديمة",
            userPrompt = "Road sign",
            sampledSurfaceArgb = 0xFF6B4226.toInt(),
        )
        assertEquals(0xEB6B4226.toInt(), sampledBrown.plateColorArgb)
    }

    @Test
    fun round2AuditRegressionFixesDescriptiveScenesPresetPrecedenceWcagMidLumaAndFigmaJsonGuard() = runBlocking<Unit> {
        // 1. Everyday descriptive Arabic scenes with NO literal requested text MUST stay 100% untouched!
        val descriptiveScenes = listOf(
            "صورة طالب يكتب واجبه في الدفتر",
            "صورة فتاة تكتب رسالة على ورق",
            "شاعر يكتب قصيدة عند الغروب",
            "صورة مسجد مزين بخط عربي جميل على الجدران",
        )
        for (scene in descriptiveScenes) {
            val plan = ArabicPromptTypographyParser.parseAndRewrite(scene)
            assertFalse("Descriptive scene '$scene' must NOT hijack into rendered Arabic text (got '${plan.requestedArabicText}')", plan.hasRequestedArabicText)
            assertEquals(scene, plan.diffusionPrompt)
        }

        // 2. Explicit non-paper sign presets MUST NOT be hijacked into parchment cards by "بخط عربي", "بورق الشجر", or "handwritten"!
        val neonWithCalligStyle = "لافتة مقهى نيون مكتوب عليها \"قهوة عربية\" بخط عربي"
        val neonPlan = ArabicPromptTypographyParser.parseAndRewrite(neonWithCalligStyle)
        assertEquals(ArabicTypographyPreset.NEON_SIGN, neonPlan.inferredPreset)
        assertEquals(PaperWritingSurface.NONE, ArabicPromptTypographyParser.detectPaperWritingSurface(neonWithCalligStyle))
        assertTrue(ArabicPromptTypographyParser.buildNativeF2EditPrompt(neonPlan).lowercase().contains("neon"))

        val highwayWithCalligStyle = "لوحة طريق زرقاء مكتوب عليها \"الرياض\" بخط عربي"
        val highwayPlan = ArabicPromptTypographyParser.parseAndRewrite(highwayWithCalligStyle)
        assertEquals(ArabicTypographyPreset.HIGHWAY_SIGN, highwayPlan.inferredPreset)
        assertEquals(PaperWritingSurface.NONE, ArabicPromptTypographyParser.detectPaperWritingSurface(highwayWithCalligStyle))

        val woodHandwritten = "Wooden cafe sign with handwritten \"قهوة عربية\""
        val woodPlan = ArabicPromptTypographyParser.parseAndRewrite(woodHandwritten)
        assertEquals(ArabicTypographyPreset.WOOD_CAFE, woodPlan.inferredPreset)
        assertEquals(PaperWritingSurface.NONE, ArabicPromptTypographyParser.detectPaperWritingSurface(woodHandwritten))
        assertFalse(ArabicPromptTypographyParser.buildNativeF2EditPrompt(woodPlan).lowercase().contains("parchment"))

        val woodTreeLeaves = "لافتة خشبية مزينة بورق الشجر مكتوب عليها \"قهوة عربية\""
        val leavesPlan = ArabicPromptTypographyParser.parseAndRewrite(woodTreeLeaves)
        assertEquals(ArabicTypographyPreset.WOOD_CAFE, leavesPlan.inferredPreset)
        assertEquals(PaperWritingSurface.NONE, ArabicPromptTypographyParser.detectPaperWritingSurface(woodTreeLeaves))

        // 3. Mid-luminance sampled road signs (#4CAF50 green, #9E9E9E grey, #B09B7C sandstone, #767676 exact crossover)
        // MUST maximize WCAG contrastRatio >= 4.5:1 (never picking 2.5:1 white text on L in (0.183, 0.45]!)
        val midLuminanceSamples = listOf(
            0xFF4CAF50.toInt(), // Material green (L ~ 0.36) -> dark ink ~7.1:1
            0xFF9E9E9E.toInt(), // Mid grey (L ~ 0.34) -> dark ink ~6.7:1
            0xFFB09B7C.toInt(), // Sandstone (L ~ 0.35) -> dark ink ~6.8:1
            0xFF767676.toInt(), // Crossover grey (L ~ 0.18) -> white ink ~4.54:1
            0xFF0A4D8C.toInt(), // Deep highway blue -> white ink ~8.9:1
        )
        for (bg in midLuminanceSamples) {
            val spec = ArabicTextOverlayCompositor.computeLayoutSpec(
                imageWidth = 512,
                imageHeight = 512,
                arabicText = "مخرج ١٢",
                userPrompt = "Highway sign",
                sampledSurfaceArgb = bg,
            )
            val opaquePlate = (0xFF shl 24) or (spec.plateColorArgb and 0x00FFFFFF)
            val ratio = ArabicTextOverlayCompositor.contrastRatio(spec.textColorArgb, opaquePlate)
            assertTrue(
                "Sampled surface 0x${bg.toUInt().toString(16)} MUST achieve WCAG >= 4.5:1, got $ratio",
                ratio >= 4.5f,
            )
        }

        // 4A. Non-greedy F2_BLANK_SURFACE_BOILERPLATE_RE preserves trailing custom scene clauses (e.g. "on cream paper")!
        val unquotedQalam = "Close-up of a hand holding a bamboo qalam pen writing السلام عليكم on cream paper"
        val rewrittenPlan = ArabicPromptTypographyParser.parseAndRewrite(unquotedQalam)
        assertTrue(rewrittenPlan.diffusionPrompt.contains("on cream paper"))
        val extractedFromRewritten = ArabicPromptTypographyParser.extractSafeCustomSceneContext(
            rawScenePrompt = rewrittenPlan.diffusionPrompt,
            plan = rewrittenPlan,
        )
        assertTrue(
            "Trailing 'on cream paper' after blank-surface clause MUST survive: '$extractedFromRewritten'",
            extractedFromRewritten.contains("on cream paper", ignoreCase = true),
        )
        assertFalse("Blank-surface boilerplate must be stripped", extractedFromRewritten.contains("blank empty", ignoreCase = true))

        // 4B. Raw Figma JSON bb.scenePrompt MUST NEVER leak into buildNativeF2EditPrompt (both direct guard & ImageOrchestrator!)
        val figmaJson = """{"image_description":"A modern bakery storefront with pastries","layers":[{"type":"background","description":"Warm limestone storefront with striped awning and fresh bread display in the window"},{"type":"text","description":"A clean blank empty panel for Arabic lettering"}]}"""
        val bakeryUserPrompt = "Modern bakery storefront with striped awning and fresh bread in the window, sign reading \"مخبز الياسمين\" above \"Jasmine Bakery\""
        val bakeryPlan = ArabicPromptTypographyParser.parseAndRewrite(bakeryUserPrompt)
        val fromFigmaF2 = ArabicPromptTypographyParser.buildNativeF2EditPrompt(bakeryPlan, figmaJson)
        assertFalse("Raw JSON braces must NEVER leak into F=2 prompt: $fromFigmaF2", fromFigmaF2.contains("{") || fromFigmaF2.contains("}"))
        assertFalse("Raw JSON keys must NEVER leak into F=2 prompt: $fromFigmaF2", fromFigmaF2.contains("\"layers\"") || fromFigmaF2.contains("\"image_description\""))
        assertTrue("Clean user prose storefront must survive fallback: $fromFigmaF2", fromFigmaF2.contains("fresh bread in the window", ignoreCase = true))

        // End-to-end ImageOrchestrator check with mingPromptEnhancedUsed=true + canonical Figma JSON in bb.scenePrompt
        var capturedF2Prompt = ""
        val exec = object : HardwareLeaseExecutor {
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
                capturedF2Prompt = jobs.first().prompt
                return listOf(
                    ImageRenderSlotResult(
                        jobs.first().slotId,
                        success = true,
                        savedMediaRef = "figma_guard.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    ),
                )
            }
        }
        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            renderArabicReferenceCard = { _, _, _, _ -> "/cache/exports/arabic_ref_figma.png" },
            readF2OcrText = { "مخبز الياسمين\nJasmine Bakery" },
        )
        val bb = PipelineBlackboard(
            runId = 2007L,
            userPrompt = bakeryUserPrompt,
            isIncognito = false,
            isArabicUi = false,
        ).apply {
            scenePrompt = figmaJson
            extras["mingPromptEnhancedUsed"] = true
        }
        val res = HardwareLeaseScheduler(exec).run(stages, bb)
        assertTrue(res.success)
        assertFalse("ImageOrchestrator must NOT feed Figma JSON into F=2 prompt: $capturedF2Prompt", capturedF2Prompt.contains("{") || capturedF2Prompt.contains("\"layers\""))
        assertTrue("ImageOrchestrator must preserve user prose bakery scene: $capturedF2Prompt", capturedF2Prompt.contains("fresh bread in the window", ignoreCase = true))
    }
}
