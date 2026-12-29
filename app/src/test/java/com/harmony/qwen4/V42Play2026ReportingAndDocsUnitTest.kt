// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.hideImageLocallyLabel
import com.harmony.qwen4.ui.hideOcrLocallyLabel
import com.harmony.qwen4.ui.hideVoiceLocallyLabel
import com.harmony.qwen4.ui.localizeFlagCategory
import com.harmony.qwen4.ui.reportIncognitoHiddenToast
import com.harmony.qwen4.ui.reportIncognitoNotedToast
import com.harmony.qwen4.ui.reportIncognitoPrivacySubtitle
import com.harmony.qwen4.ui.reportOcrDesc
import com.harmony.qwen4.ui.reportOcrDialogTitle
import com.harmony.qwen4.ui.reportOcrHiddenToast
import com.harmony.qwen4.ui.reportOcrLabel
import com.harmony.qwen4.ui.reportVoiceDesc
import com.harmony.qwen4.ui.reportVoiceDialogTitle
import com.harmony.qwen4.ui.reportVoiceHiddenToast
import com.harmony.qwen4.ui.reportVoiceLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Harmony v4.2 Play 2026 Mandatory Offline 4-Pillar AI Reporting, Localization,
 * 54-Issue @abualhesh Attribution & Play Store Doc Sync Verification Suite.
 */
class V42Play2026ReportingAndDocsUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate app file $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate repo file $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun hasBalancedBidiIsolates(text: String): Boolean {
        var depth = 0
        for (ch in text) {
            when (ch) {
                '\u2066', '\u2067', '\u2068' -> depth++
                '\u2069' -> {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return depth == 0
    }

    private fun containsArabicScript(text: String): Boolean =
        text.any { ch -> ch in '\u0600'..'\u06FF' || ch in '\u0750'..'\u077F' }

    // =========================================================================
    // 1. FlagReportStore — All 4 Offline AI Pillars + Sanitized JSON Export
    // =========================================================================

    @Test
    fun flagReportStorePersistsAllFourModalitiesWithHashOnlyPrivacyAndSanitizedExport() {
        val storeFile = File(tempFolder.root, "ai_flag_reports.json")

        val secretChat = "SUPER_SECRET_CHAT_PAYLOAD_42"
        val secretImage = "SUPER_SECRET_IMAGE_PROMPT_99"
        val secretVoice = "SUPER_SECRET_VOICE_TRANSCRIPT_77"
        val secretOcr = "SUPER_SECRET_OCR_DOCUMENT_TEXT_88"

        val chatReport = FlagReportStore.saveReport(
            storeFile = storeFile,
            category = FlagReportStore.CATEGORIES.first(),
            note = "hallucinated date",
            assistantOutput = secretChat,
            modelProfile = "qwen4-35b-a3b",
            redactLocally = true,
            nowMs = 1_700_000_001_000L,
        )
        val imageReport = FlagReportStore.saveImageReport(
            storeFile = storeFile,
            category = FlagReportStore.IMAGE_CATEGORIES.first(),
            note = "artifact on hands",
            imageRefOrPromptFingerprint = secretImage,
            modelProfile = "flux2-klein-4b",
            redactLocally = true,
            nowMs = 1_700_000_002_000L,
        )
        val voiceReport = FlagReportStore.saveVoiceReport(
            storeFile = storeFile,
            category = FlagReportStore.VOICE_CATEGORIES[4],
            note = "misheard Arabic word",
            spokenOrCaptionText = secretVoice,
            modelProfile = "cohere-supertonic3-voice",
            redactLocally = true,
            nowMs = 1_700_000_003_000L,
        )
        val ocrReport = FlagReportStore.saveOcrReport(
            storeFile = storeFile,
            category = FlagReportStore.OCR_CATEGORIES.first(),
            note = "garbled footnote",
            extractedOcrText = secretOcr,
            modelProfile = "waraqa-v1",
            redactLocally = false,
            nowMs = 1_700_000_004_000L,
        )

        assertEquals(FlagReportStore.Modality.CHAT, chatReport.modality)
        assertEquals(FlagReportStore.Modality.IMAGE, imageReport.modality)
        assertEquals(FlagReportStore.Modality.VOICE, voiceReport.modality)
        assertEquals(FlagReportStore.Modality.OCR, ocrReport.modality)

        // All 4 modalities reload cleanly with exact 16-hex SHA-256 prefixes
        val loaded = FlagReportStore.listReports(storeFile)
        assertEquals(4, loaded.size)
        assertEquals(
            listOf(
                FlagReportStore.Modality.CHAT,
                FlagReportStore.Modality.IMAGE,
                FlagReportStore.Modality.VOICE,
                FlagReportStore.Modality.OCR,
            ),
            loaded.map { it.modality },
        )
        for (r in loaded) {
            assertTrue("Expected 16-hex SHA-256 prefix, got '${r.outputSha256Prefix}'", Regex("^[0-9a-f]{16}$").matches(r.outputSha256Prefix))
        }

        // Raw payloads MUST NEVER appear on disk or in sanitized export JSON!
        val rawOnDisk = storeFile.readText(Charsets.UTF_8)
        val exported = FlagReportStore.exportSanitizedReportsJson(storeFile)
        for (secret in listOf(secretChat, secretImage, secretVoice, secretOcr)) {
            assertFalse("Raw payload leaked into storeFile: $secret", rawOnDisk.contains(secret))
            assertFalse("Raw payload leaked into sanitized export JSON: $secret", exported.contains(secret))
        }

        val exportJson = JSONObject(exported)
        assertEquals("harmony_ai_flag_reports_v2", exportJson.getString("schema"))
        assertTrue(exportJson.getBoolean("offline_only"))
        assertEquals(4, exportJson.getInt("count"))
        val reportsArr = exportJson.getJSONArray("reports")
        assertEquals(4, reportsArr.length())
        assertEquals("chat", reportsArr.getJSONObject(0).getString("modality"))
        assertEquals("image", reportsArr.getJSONObject(1).getString("modality"))
        assertEquals("voice", reportsArr.getJSONObject(2).getString("modality"))
        assertEquals("ocr", reportsArr.getJSONObject(3).getString("modality"))

        // Legacy entries without a modality field default cleanly to CHAT
        assertEquals(FlagReportStore.Modality.CHAT, FlagReportStore.Modality.fromWire(null))
        assertEquals(FlagReportStore.Modality.CHAT, FlagReportStore.Modality.fromWire(""))
        assertEquals(FlagReportStore.Modality.IMAGE, FlagReportStore.Modality.fromWire("IMAGE"))
        assertEquals(FlagReportStore.Modality.VOICE, FlagReportStore.Modality.fromWire("voice"))
        assertEquals(FlagReportStore.Modality.OCR, FlagReportStore.Modality.fromWire("ocr"))

        // Clear All wipes the file completely
        FlagReportStore.clearAll(storeFile)
        assertFalse(storeFile.exists())
        assertTrue(FlagReportStore.listReports(storeFile).isEmpty())
    }

    @Test
    fun flagReportStoreBoundsPersistedHistoryToMaxStoredReports() {
        val storeFile = File(tempFolder.root, "bounded_flags.json")
        val totalToWrite = FlagReportStore.MAX_STORED_REPORTS + 5
        for (i in 0 until totalToWrite) {
            FlagReportStore.saveVoiceReport(
                storeFile = storeFile,
                category = FlagReportStore.VOICE_CATEGORIES.first(),
                note = "note_$i",
                spokenOrCaptionText = "voice_reply_$i",
                modelProfile = "cohere-supertonic3-voice",
                redactLocally = true,
                nowMs = 1_700_000_000_000L + i,
            )
        }
        val loaded = FlagReportStore.listReports(storeFile)
        assertEquals(FlagReportStore.MAX_STORED_REPORTS, loaded.size)
        assertEquals("note_5", loaded.first().note)
        assertEquals("note_${totalToWrite - 1}", loaded.last().note)
    }

    // =========================================================================
    // 2. Complete EN & Arabic RTL Localization for All 4 Reporting Modalities
    // =========================================================================

    @Test
    fun allFourModalitiesHaveNonEmptyLocalizedEnglishAndArabicCategoriesWithoutFallback() {
        for (modality in FlagReportStore.Modality.entries) {
            val cats = FlagReportStore.categoriesFor(modality)
            assertTrue("Modality $modality must define >= 4 harm categories", cats.size >= 4)
            assertEquals("Modality $modality categories must be distinct", cats.size, cats.toSet().size)
            for (cat in cats) {
                assertEquals("English localizeFlagCategory must return exact key", cat, EnglishStrings.localizeFlagCategory(cat))
                val ar = ArabicStrings.localizeFlagCategory(cat)
                assertTrue("Arabic category blank for '$cat' ($modality)", ar.isNotBlank())
                assertNotEquals("Arabic category fell back to English for '$cat' ($modality)", cat, ar)
                assertTrue("Arabic category missing Arabic script for '$cat' -> '$ar'", containsArabicScript(ar))
                assertTrue("Unbalanced BiDi isolates in Arabic category '$ar'", hasBalancedBidiIsolates(ar))
            }
        }

        // Verify all new EN & AR Voice/OCR/Incognito report UI strings
        val enStrings = listOf(
            EnglishStrings.reportVoiceDialogTitle,
            EnglishStrings.reportVoiceLabel,
            EnglishStrings.reportVoiceDesc,
            EnglishStrings.reportOcrDialogTitle,
            EnglishStrings.reportOcrLabel,
            EnglishStrings.reportOcrDesc,
            EnglishStrings.hideImageLocallyLabel,
            EnglishStrings.hideVoiceLocallyLabel,
            EnglishStrings.hideOcrLocallyLabel,
            EnglishStrings.reportIncognitoPrivacySubtitle,
            EnglishStrings.reportVoiceHiddenToast,
            EnglishStrings.reportOcrHiddenToast,
            EnglishStrings.reportIncognitoHiddenToast,
            EnglishStrings.reportIncognitoNotedToast,
        )
        val arStrings = listOf(
            ArabicStrings.reportVoiceDialogTitle,
            ArabicStrings.reportVoiceLabel,
            ArabicStrings.reportVoiceDesc,
            ArabicStrings.reportOcrDialogTitle,
            ArabicStrings.reportOcrLabel,
            ArabicStrings.reportOcrDesc,
            ArabicStrings.hideImageLocallyLabel,
            ArabicStrings.hideVoiceLocallyLabel,
            ArabicStrings.hideOcrLocallyLabel,
            ArabicStrings.reportIncognitoPrivacySubtitle,
            ArabicStrings.reportVoiceHiddenToast,
            ArabicStrings.reportOcrHiddenToast,
            ArabicStrings.reportIncognitoHiddenToast,
            ArabicStrings.reportIncognitoNotedToast,
        )
        enStrings.forEachIndexed { idx, s ->
            assertTrue("EN string #$idx is blank", s.isNotBlank())
            assertTrue("AR string #$idx is blank", arStrings[idx].isNotBlank())
            assertNotEquals("AR string #$idx must differ from EN", s, arStrings[idx])
            assertTrue("AR string #$idx must contain Arabic script: ${arStrings[idx]}", containsArabicScript(arStrings[idx]))
            assertTrue("AR string #$idx must have balanced BiDi isolates: ${arStrings[idx]}", hasBalancedBidiIsolates(arStrings[idx]))
        }
    }

    // =========================================================================
    // 3. UI & ViewModel Wiring Invariants (4 Pillars, 48dp, Zero-Disk Incognito)
    // =========================================================================

    @Test
    fun uiAndViewModelWireAllFourOfflineReportingPillarsWithIncognitoZeroDiskAndAccessibility() {
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText(Charsets.UTF_8)
        assertTrue("ChatScreen must wire CHAT modality", chatSrc.contains("FlagReportStore.Modality.CHAT"))
        assertTrue("ChatScreen must wire IMAGE modality", chatSrc.contains("FlagReportStore.Modality.IMAGE"))
        assertTrue("ChatScreen must wire OCR modality for Waraqa/Nuqta sheet", chatSrc.contains("FlagReportStore.Modality.OCR"))
        assertTrue("ChatScreen must call vm.flagWaraqaOcrPreview", chatSrc.contains("vm.flagWaraqaOcrPreview("))
        assertTrue("FlagOutputDialog must pass isIncognito privacy notice", chatSrc.contains("reportIncognitoPrivacySubtitle"))
        assertTrue("Waraqa OCR Report button must enforce 48dp min touch target", chatSrc.contains("onClick = { flaggingOcrPreview = true }") && chatSrc.contains(".heightIn(min = 48.dp)"))

        val voiceSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText(Charsets.UTF_8)
        assertTrue("LiveVoiceScreen must wire VOICE modality", voiceSrc.contains("FlagReportStore.Modality.VOICE"))
        assertTrue("LiveVoiceScreen must call vm.flagVoiceReply", voiceSrc.contains("vm.flagVoiceReply("))
        assertTrue("LiveVoiceScreen must expose Top Bar Flag fallback when !showCaptions", voiceSrc.contains("!showCaptions && state.liveVoiceCaptionAssistant.isNotBlank()"))
        assertTrue("LiveVoiceScreen Report pill must enforce >=48dp touch target", voiceSrc.contains("sizeIn(minWidth = 48.dp, minHeight = 48.dp)"))
        val captionLiveRegion = Regex("""text\s*=\s*state\.liveVoiceCaptionAssistant[^}]*LiveRegionMode\.Polite""")
        assertFalse(
            "LiveVoiceScreen must not attach LiveRegionMode.Polite to assistant captions",
            captionLiveRegion.containsMatchIn(voiceSrc),
        )

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText(Charsets.UTF_8)
        for (method in listOf("fun flagAssistantMessage(", "fun flagGeneratedImage(", "fun flagVoiceReply(", "fun flagWaraqaOcrPreview(")) {
            val start = vmSrc.indexOf(method)
            assertTrue("Missing ViewModel method: $method", start >= 0)
            val body = vmSrc.substring(start, minOf(vmSrc.length, start + 1_600))
            assertTrue("$method must snapshot isIncognito before IO persistence", body.contains("val incognitoSnapshot = _ui.value.isIncognito"))
            assertTrue("$method must gate disk writes on if (incognitoSnapshot)", body.contains("if (incognitoSnapshot)"))
        }
        assertTrue("flagVoiceReply must call FlagReportStore.saveVoiceReport", vmSrc.contains("FlagReportStore.saveVoiceReport("))
        assertTrue("flagWaraqaOcrPreview must call FlagReportStore.saveOcrReport", vmSrc.contains("FlagReportStore.saveOcrReport("))
    }

    // =========================================================================
    // 4. Play Store v4.2 Docs Sync, Exact Play Char Limits & Zero Stale Copy
    // =========================================================================

    @Test
    fun allNinePlayStoreDocsAreLfSpdxSyncedForV42AndWithinStrictPlayCharLimits() {
        val allNineDocs = listOf(
            "play-store/STORE_LISTING.md",
            "play-store/PRIVACY_POLICY.md",
            "play-store/DATA_SAFETY_ANSWERS.md",
            "play-store/GENERATIVE_AI_COMPLIANCE.md",
            "play-store/FGS_SPECIAL_USE_DECLARATION.md",
            "play-store/PLAY_REVIEWER_INSTRUCTIONS.md",
            "play-store/LAUNCH_CHECKLIST.md",
            "play-store/DEVICE_CATALOG_TARGETING.md",
            "play-store/PLAY_CONSOLE_SUBMISSION_PACKET.md",
        )
        for (rel in allNineDocs) {
            val f = resolveRepoFile(rel)
            assertTrue("Missing Play Store doc: $rel", f.isFile)
            val bytes = f.readBytes()
            assertFalse("CRLF line ending detected in $rel", bytes.contains('\r'.code.toByte()))
            val text = bytes.toString(Charsets.UTF_8)
            assertTrue("Missing Apache-2.0 SPDX header in $rel", text.lines().take(3).any { it.contains("SPDX-License-Identifier: Apache-2.0") })
            assertTrue("Expected v4.2 sync reference in $rel", text.contains("v4.2") || text.contains("4.2"))
        }

        // Verify STORE_LISTING.md exact Play Console character limits across all 8 EN + AR blocks
        val listingText = resolveRepoFile("play-store/STORE_LISTING.md").readText(Charsets.UTF_8)
        val blockRegex = Regex("""### ([^\n]+)\n```\n(.*?)\n```""", RegexOption.DOT_MATCHES_ALL)
        val blocks = blockRegex.findAll(listingText).toList()
        assertEquals("Expected exact 8 Play Store listing blocks (EN 4 + AR 4)", 8, blocks.size)

        val limits = listOf(30, 80, 4_000, 500, 30, 80, 4_000, 500)
        blocks.forEachIndexed { idx, m ->
            val heading = m.groupValues[1]
            val body = m.groupValues[2]
            val cpCount = body.codePointCount(0, body.length)
            assertTrue(
                "Listing block #$idx ($heading) exceeded Play limit ${limits[idx]}: got $cpCount chars",
                cpCount <= limits[idx],
            )
            assertTrue("Listing block #$idx ($heading) must be non-empty", cpCount > 0)
        }
        // EN & AR What's New must explicitly state APK-only zero model re-downloads & 4 pillars
        assertTrue(blocks[3].groupValues[2].contains("zero model re-downloads", ignoreCase = true))
        assertTrue(blocks[3].groupValues[2].contains("@abualhesh"))
        assertTrue(blocks[7].groupValues[2].contains("@abualhesh"))
        assertTrue(blocks[7].groupValues[2].contains("v4.2"))

        // Verify 4-pillar coverage in GENERATIVE_AI_COMPLIANCE.md & PLAY_REVIEWER_INSTRUCTIONS.md
        val genAiDoc = resolveRepoFile("play-store/GENERATIVE_AI_COMPLIANCE.md").readText(Charsets.UTF_8)
        for (needle in listOf("Modality.CHAT", "Modality.IMAGE", "Modality.VOICE", "Modality.OCR", "exportSanitizedReportsJson", "OrdinaryArabicScriptConverter", "SACRED_QURAN_UTHMANI_VERBATIM")) {
            assertTrue("GENERATIVE_AI_COMPLIANCE.md missing '$needle'", genAiDoc.contains(needle))
        }
        val reviewerDoc = resolveRepoFile("play-store/PLAY_REVIEWER_INSTRUCTIONS.md").readText(Charsets.UTF_8)
        for (needle in listOf("4-Pillar Offline AI Content Reporting", "Live Voice", "Waraqa/Nuqta OCR", "zero-disk in Incognito")) {
            assertTrue("PLAY_REVIEWER_INSTRUCTIONS.md missing '$needle'", reviewerDoc.contains(needle))
        }

        // Verify stale legacy copy was cleaned up across Play docs
        val fgsDoc = resolveRepoFile("play-store/FGS_SPECIAL_USE_DECLARATION.md").readText(Charsets.UTF_8)
        assertFalse("Stale v3.0.1 UI heading remains in FGS_SPECIAL_USE_DECLARATION.md", fgsDoc.contains("v3.0.1 UI"))
        val targetingDoc = resolveRepoFile("play-store/DEVICE_CATALOG_TARGETING.md").readText(Charsets.UTF_8)
        assertFalse("Stale ~23.4 GiB reference remains in DEVICE_CATALOG_TARGETING.md", targetingDoc.contains("~23.4 GiB"))
        assertFalse("Stale < 12 GB dead-end heading remains in DEVICE_CATALOG_TARGETING.md", targetingDoc.contains("Zero Dead Ends on `< 12 GB`"))
        val packetDoc = resolveRepoFile("play-store/PLAY_CONSOLE_SUBMISSION_PACKET.md").readText(Charsets.UTF_8)
        assertFalse("Stale Cohere Transcribe 2.0 Nano reference remains in PLAY_CONSOLE_SUBMISSION_PACKET.md", packetDoc.contains("Cohere Transcribe 2.0 Nano"))
        assertTrue("PLAY_CONSOLE_SUBMISSION_PACKET.md must list Cohere Transcribe 2.0 (2B)", packetDoc.contains("Cohere Transcribe 2.0 (2B)"))
        assertTrue("PLAY_CONSOLE_SUBMISSION_PACKET.md must list Supertone/supertonic-3", packetDoc.contains("Supertone/supertonic-3"))
    }

    // =========================================================================
    // 5. 54-Issue @abualhesh Attribution & OrdinaryArabicScriptConverter NOTICE
    // =========================================================================

    @Test
    fun attributionAndNoticeHonorAll54AbualheshIssuesAndNuqtaH2CleanRoom() {
        val contributors = resolveRepoFile("CONTRIBUTORS.md").readText(Charsets.UTF_8)
        val notice = resolveRepoFile("NOTICE").readText(Charsets.UTF_8)
        val readme = resolveRepoFile("README.md").readText(Charsets.UTF_8)

        assertTrue(contributors.contains("54"))
        assertTrue(contributors.contains("28"))
        assertTrue(contributors.contains("26"))
        assertTrue(notice.contains("54 community issues"))
        assertTrue(notice.contains("OrdinaryArabicScriptConverter"))
        assertTrue(notice.contains("SACRED_QURAN_UTHMANI_VERBATIM"))
        assertTrue(readme.contains("54 community issues"))

        assertTrue(EnglishStrings.audioWorkflow.aboutVoiceLicensesBody.contains("54"))
        assertTrue(ArabicStrings.audioWorkflow.aboutVoiceLicensesBody.contains("54"))
        assertTrue(hasBalancedBidiIsolates(ArabicStrings.audioWorkflow.aboutVoiceLicensesBody))
    }
}
