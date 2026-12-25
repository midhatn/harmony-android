// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.HarmonyPackStatus
import com.harmony.qwen4.models.HarmonyPackTransferSnapshot
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.packActionDownload
import com.harmony.qwen4.ui.packActionPause
import com.harmony.qwen4.ui.packActionRemove
import com.harmony.qwen4.ui.packActionResume
import com.harmony.qwen4.ui.packBadgeInstalled
import com.harmony.qwen4.ui.packBadgeOptional
import com.harmony.qwen4.ui.packBadgeRequired
import com.harmony.qwen4.ui.packCoreDownloadCta
import com.harmony.qwen4.ui.packCoreSubtitle
import com.harmony.qwen4.ui.packCoreTitle
import com.harmony.qwen4.ui.packImageLowRamBadge
import com.harmony.qwen4.ui.packImageLowRamNotice
import com.harmony.qwen4.ui.packImageSubtitle
import com.harmony.qwen4.ui.packImageTitle
import com.harmony.qwen4.ui.packVoiceSubtitle
import com.harmony.qwen4.ui.packVoiceTitle
import com.harmony.qwen4.ui.packsOverviewCaption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SimplifiedThreePackUxUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun catalogExposesExactlyThreeDisjointVerifiedOneClickPacks() {
        val packs = HarmonyPackCatalog.USER_VISIBLE_PACKS
        assertEquals(HarmonyPackCatalog.EXPECTED_USER_VISIBLE_PACK_COUNT, packs.size)
        assertEquals(
            listOf(HarmonyPackId.CORE_AI, HarmonyPackId.IMAGE_GENERATION, HarmonyPackId.VOICE),
            packs.map { it.id },
        )
        assertTrue("Pack 1 (Core AI) must be mandatory/required", packs[0].required)
        assertFalse("Pack 2 (Image Generation) must be optional", packs[1].required)
        assertFalse("Pack 3 (Voice) must be optional", packs[2].required)

        val core = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.CORE_AI)
        val image = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.IMAGE_GENERATION)
        val voice = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.VOICE)

        // Core AI (8 primary files): LLM + Tokenizer + W2 LM-Head + DFlash2 + Engram + Vision + Reflex + Arabic OCR
        assertEquals(8, core.size)
        assertTrue(core.any { it.role == ModelRole.TRUNK })
        assertTrue(core.any { it.role == ModelRole.TOKENIZER })
        assertTrue(core.any { it.role == ModelRole.ENGRAM })
        assertTrue(core.any { it.role == ModelRole.VISION })
        assertTrue(core.any { it.role == ModelRole.DFLASH2 })
        assertTrue(core.any { it.role == ModelRole.OCR_PACK })
        assertTrue(core.any { it.role == ModelRole.REFLEX })
        assertTrue(core.any { it.role == ModelRole.OVERLAY && it.filename == ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME })
        assertFalse("Core AI must NOT include Image Generation files", core.any { it.role == ModelRole.IMAGE_PACK })
        assertFalse("Core AI must NOT include Voice files", core.any { it.role == ModelRole.AUDIO_PACK })

        // Image Generation (4 files): complete Ming-Image-0.2-Design FP8 pack
        assertEquals(4, image.size)
        assertTrue(image.all { it.role == ModelRole.IMAGE_PACK })
        assertEquals(
            setOf(
                ModelCatalog.IMG_MING_DIT_FILENAME,
                ModelCatalog.IMG_MING_TE_FILENAME,
                ModelCatalog.IMG_WAN_VAE_FILENAME,
                ModelCatalog.IMG_MING_TOKENIZER_FILENAME,
            ),
            image.map { it.filename }.toSet(),
        )

        // Voice (2 files): complete Full-Duplex ASR + TTS bundled atomically (zero Pro Pack / SILMA sub-options)
        assertEquals(2, voice.size)
        assertTrue(voice.all { it.role == ModelRole.AUDIO_PACK })
        assertEquals(
            setOf(
                ModelCatalog.AUDIO_COHERE_NANO_FILENAME,
                ModelCatalog.AUDIO_AUDAR_TTS_Q8_FILENAME,
            ),
            voice.map { it.filename }.toSet(),
        )
        assertFalse(voice.any { it.filename == AudioModelCatalog.BYOM_COHERE_2B_FILENAME })

        // Strict pairwise disjointness across all 3 packs (zero duplicates / zero overlap)
        val coreNames = core.map { it.filename.lowercase() }.toSet()
        val imageNames = image.map { it.filename.lowercase() }.toSet()
        val voiceNames = voice.map { it.filename.lowercase() }.toSet()
        assertTrue((coreNames intersect imageNames).isEmpty())
        assertTrue((coreNames intersect voiceNames).isEmpty())
        assertTrue((imageNames intersect voiceNames).isEmpty())

        // Every artifact across all 3 packs has live allowlisted HTTPS URL, exact size > 0, and 64-hex SHA-256
        val hex64 = Regex("^[0-9a-f]{64}$")
        for (art in core + image + voice) {
            assertTrue("Expected positive size for ${art.filename}", art.sizeBytes > 0L)
            assertTrue("Expected 64-hex sha256 for ${art.filename}", hex64.matches(art.sha256))
            assertTrue("Expected allowlisted official URL for ${art.filename}", ModelCatalog.isAllowedDownloadUrl(art.downloadUrl))
        }
    }

    @Test
    fun v7CorePackManifestHookParsesSchemaAndFailsClosedUntilLiveWeightsPublished() {
        // Active centralized CORE_PACK is live and downloadable today (zero 404 URLs)
        assertTrue(HarmonyPackCatalog.CORE_PACK.isLiveDownloadable)
        assertEquals(HarmonyPackCatalog.CORE_PACK_MANIFEST_SCHEMA, HarmonyPackCatalog.CORE_PACK.schema)
        assertEquals(HarmonyPackCatalog.MANDATORY_CORE_TIER, HarmonyPackCatalog.CORE_PACK.packTier)

        // V7 placeholder stays dormant until real V7 weights publish
        assertFalse(HarmonyPackCatalog.V7_TARGET_PLACEHOLDER.isLiveDownloadable)
        assertEquals(
            HarmonyPackCatalog.CORE_PACK.artifacts.map { it.filename },
            HarmonyPackCatalog.resolvePackArtifacts(
                packId = HarmonyPackId.CORE_AI,
                v7CorePackOverride = HarmonyPackCatalog.V7_TARGET_PLACEHOLDER,
            ).map { it.filename },
        )

        // Parsing a valid complete harmony_v7_core_pack.json switches Core AI cleanly in 1 swap
        val sha = "a".repeat(64)
        val validV7Json = """
            {
              "schema": "harmony_core_pack_manifest_v1",
              "pack_id": "core_ai_v7",
              "pack_tier": "mandatory_core",
              "display_name": "Core AI (Harmony V7)",
              "version": "v7.0-fitq2",
              "fitq_version": "2.0.0",
              "hf_repo": "MidhatN/Qwen4-35B-A3B-HexagonV81",
              "hf_revision": "main",
              "max_trunk_q4rm_bytes": 12168454144,
              "total_bytes": 23500000000,
              "fitq2_weights_sha256": "$sha",
              "missing_required_roles": [],
              "ready_for_1click_download": true,
              "artifacts": [
                {"id": "v7_trunk", "role": "llm_trunk", "required": true, "filename": "Qwen4-35B-A3B-Harmony-V7_fitq2.q4rm", "bytes": 11800000000, "sha256": "$sha", "relative_path": "Qwen4-35B-A3B-Harmony-V7_fitq2.q4rm"},
                {"id": "v7_engram", "role": "engram_table", "required": true, "filename": "engram_page4k_q4.q4e2", "bytes": 10570530816, "sha256": "$sha", "relative_path": "engram_page4k_q4.q4e2"},
                {"id": "v7_vision", "role": "vision_vit", "required": true, "filename": "qwen4_vision_q8.q4v", "bytes": 480382976, "sha256": "$sha", "relative_path": "qwen4_vision_q8.q4v"},
                {"id": "v7_ocr", "role": "arabic_ocr", "required": true, "filename": "waraqa_turath_h96_q8.q4ocr", "bytes": 35021728, "sha256": "$sha", "relative_path": "waraqa_turath_h96_q8.q4ocr"},
                {"id": "v7_drafter", "role": "speculative_drafter", "required": true, "filename": "dflash2_harmony_v7_fitq2.q4d", "bytes": 270000000, "sha256": "$sha", "relative_path": "dflash2_harmony_v7_fitq2.q4d"},
                {"id": "v7_tok", "role": "tokenizer", "required": true, "filename": "tokenizer.q4t", "bytes": 6074368, "sha256": "$sha", "relative_path": "tokenizer.q4t"},
                {"id": "v7_frspec", "role": "frspec_vocab", "required": false, "filename": "harmony_v7_frspec.q4vp", "bytes": 524288, "sha256": "$sha", "relative_path": "harmony_v7_frspec.q4vp"}
              ]
            }
        """.trimIndent()

        val parsedV7 = HarmonyPackCatalog.parseCorePackManifestJson(validV7Json)
        assertNotNull(parsedV7)
        assertTrue("Valid complete V7 manifest should be live downloadable", parsedV7!!.isLiveDownloadable)
        assertEquals(7, parsedV7.artifacts.size)
        val swapped = HarmonyPackCatalog.resolvePackArtifacts(
            packId = HarmonyPackId.CORE_AI,
            v7CorePackOverride = parsedV7,
        )
        assertEquals(7, swapped.size)
        assertEquals("Qwen4-35B-A3B-Harmony-V7_fitq2.q4rm", swapped.first().filename)
        assertEquals(ModelGeneration.V7, ModelCatalog.detectGeneration(swapped.first().filename))

        // Fail-closed: untrusted repo or path traversal rejected completely
        val evilJson = validV7Json.replace("MidhatN/Qwen4-35B-A3B-HexagonV81", "EvilOrg/TrojanRepo")
        assertNull(HarmonyPackCatalog.parseCorePackManifestJson(evilJson))

        val traversalJson = validV7Json.replace("\"relative_path\": \"tokenizer.q4t\"", "\"relative_path\": \"../evil.q4t\"")
        assertNull(HarmonyPackCatalog.parseCorePackManifestJson(traversalJson))

        // Fail-closed: ready_for_1click_download=false keeps active live CORE_PACK
        val notReadyJson = validV7Json.replace("\"ready_for_1click_download\": true", "\"ready_for_1click_download\": false")
        val parsedNotReady = HarmonyPackCatalog.parseCorePackManifestJson(notReadyJson)
        assertNotNull(parsedNotReady)
        assertFalse(parsedNotReady!!.isLiveDownloadable)
        assertEquals(
            HarmonyPackCatalog.CORE_PACK.artifacts.map { it.filename },
            HarmonyPackCatalog.resolvePackArtifacts(
                packId = HarmonyPackId.CORE_AI,
                v7CorePackOverride = parsedNotReady,
            ).map { it.filename },
        )
    }

    @Test
    fun unifiedPackProgressComputesNotInstalledDownloadingPausedAndInstalledAccurately() {
        val voiceArts = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.VOICE)
        val total = voiceArts.sumOf { it.sizeBytes }
        val asr = voiceArts[0]
        val tts = voiceArts[1]

        // 1. Not installed
        val pNone = HarmonyPackCatalog.computePackProgress(
            packId = HarmonyPackId.VOICE,
            artifacts = voiceArts,
            installedSizesByFilename = emptyMap(),
        )
        assertEquals(HarmonyPackStatus.NOT_INSTALLED, pNone.status)
        assertEquals(0, pNone.percent)
        assertEquals(total, pNone.remainingBytes)

        // 2. Actively downloading (ASR done + TTS 50% at 10 MB/s)
        val halfTts = tts.sizeBytes / 2L
        val pDl = HarmonyPackCatalog.computePackProgress(
            packId = HarmonyPackId.VOICE,
            artifacts = voiceArts,
            installedSizesByFilename = mapOf(asr.filename to asr.sizeBytes),
            activeTransfersByFilename = mapOf(
                tts.filename to HarmonyPackTransferSnapshot(
                    filename = tts.filename,
                    state = "RUNNING",
                    bytesDone = halfTts,
                    bytesTotal = tts.sizeBytes,
                    speedBps = 10L * 1024L * 1024L,
                ),
            ),
        )
        assertEquals(HarmonyPackStatus.DOWNLOADING, pDl.status)
        assertEquals(asr.sizeBytes + halfTts, pDl.downloadedBytes)
        assertTrue(pDl.percent in 60..66)
        assertTrue(pDl.etaSeconds > 0L)

        // 3. Paused partial (ASR done, TTS paused with partial chunk)
        val pPaused = HarmonyPackCatalog.computePackProgress(
            packId = HarmonyPackId.VOICE,
            artifacts = voiceArts,
            installedSizesByFilename = mapOf(asr.filename to asr.sizeBytes),
            partialSizesByFilename = mapOf(tts.filename to 100_000_000L),
        )
        assertEquals(HarmonyPackStatus.PAUSED_PARTIAL, pPaused.status)
        assertEquals(asr.sizeBytes + 100_000_000L, pPaused.downloadedBytes)
        assertEquals(total - (asr.sizeBytes + 100_000_000L), pPaused.remainingBytes)

        // 4. Installed (both files present)
        val pDone = HarmonyPackCatalog.computePackProgress(
            packId = HarmonyPackId.VOICE,
            artifacts = voiceArts,
            installedSizesByFilename = mapOf(asr.filename to asr.sizeBytes, tts.filename to tts.sizeBytes),
        )
        assertEquals(HarmonyPackStatus.INSTALLED, pDone.status)
        assertEquals(100, pDone.percent)
        assertEquals(0L, pDone.remainingBytes)
    }

    @Test
    fun uiScreensEnforceThreePackOnlyDownloadsWithZeroSubPickersOrStrayButtons() {
        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertTrue(modelsSrc.contains("HarmonyPackCatalog.USER_VISIBLE_PACKS"))
        assertTrue(modelsSrc.contains("HarmonyThreePackCard("))
        assertTrue(modelsSrc.contains("vm.startPackDownload("))
        assertTrue(modelsSrc.contains("vm.pausePackDownload("))
        assertTrue(modelsSrc.contains("vm.removePack("))
        // Zero legacy multi-card/sub-pack clutter in ModelsScreen!
        assertFalse("ModelsScreen must not render per-file ModelArtifactCard list", modelsSrc.contains("ModelArtifactCard("))
        assertFalse("ModelsScreen must not render 10GB vs 20GB KnowledgeMemorySwitcherCard", modelsSrc.contains("KnowledgeMemorySwitcherCard("))
        assertFalse("ModelsScreen must not expose More Packs expander", modelsSrc.contains("morePacksExpanderTitle"))
        assertFalse("ModelsScreen must not expose optionalLayerPacks download cards", modelsSrc.contains("optionalLayerPacks"))
        assertFalse("ModelsScreen must not expose separate Voice Ears/Mouth sub-cards", modelsSrc.contains("voiceEarsLabel"))
        assertFalse("ModelsScreen must not expose separate Voice Ears/Mouth sub-cards", modelsSrc.contains("voiceMouthLabel"))
        assertFalse("ModelsScreen must not expose Voice Pro Pack picker", modelsSrc.contains("PRO_OPTIONAL_PACKS"))

        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.CORE_AI"))
        assertTrue(appSrc.contains("packCoreDownloadCta("))
        assertFalse("First-run setup must not spam per-file download chips", appSrc.contains("for (art in dayOneCoreBundle)"))

        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertFalse("Settings must not have stray Swift overlay download button", settingsSrc.contains("downloadMatchingSwiftOverlay("))
        assertFalse("Settings must not have stray Turath/Reflex download buttons", settingsSrc.contains("downloadOptionalCatalogPack("))
        assertFalse("Settings must not have separate download confirmation boilerplate", settingsSrc.contains("requestSettingsPackDownload"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertFalse("Chat AnswerStyleSheet must not have stray Swift download button", chatSrc.contains("downloadMatchingSwiftOverlay("))
        assertFalse("Chat composer must not show cryptic Rigging/BBox chips on casual photos", chatSrc.contains("onArmMingRiggingPreset"))

        val imgCompSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ImageGenComponents.kt").readText()
        assertFalse("Inline image install prompt must not duplicate BYOM button", imgCompSrc.contains("importByomImagePackBtn"))
        assertTrue("Inline image prompt must support < 10 GB low-RAM notice with zero extra buttons", imgCompSrc.contains("lowRamNotice"))
        assertTrue("ModelsScreen must apply < 10 GB RAM notice to Pack #2 Image Generation", modelsSrc.contains("isImageGenerationSupportedForRam"))
        assertEquals(ImageModelCatalog.MING_IMAGE_02_PACK, ImageModelCatalog.defaultOfficialPack())
    }

    @Test
    fun eightGbRamPhonesSupportCoreAiAndVoiceWhileShowingCleanImageGenNotice() {
        // Unknown telemetry fails open so devices with unreadable RAM are never falsely locked out
        assertTrue(HarmonyPackCatalog.isImageGenerationSupportedForRam(0L))
        assertTrue(HarmonyPackCatalog.isImageGenerationSupportedForRam(-1L))
        // 8 GB phones (~7.0–7.7 GiB usable MemTotal) show clean < 10 GB Image Gen notice
        assertFalse(HarmonyPackCatalog.isImageGenerationSupportedForRam(6_000L * 1024L * 1024L))
        assertFalse(HarmonyPackCatalog.isImageGenerationSupportedForRam(7_500L * 1024L * 1024L))
        assertFalse(HarmonyPackCatalog.isImageGenerationSupportedForRam(HarmonyPackCatalog.IMAGE_GEN_MIN_RAM_BYTES - 1L))
        // 12 GB+ phones (>= 10_000 MiB kernel MemTotal) enable Image Generation 1-click download
        assertTrue(HarmonyPackCatalog.isImageGenerationSupportedForRam(HarmonyPackCatalog.IMAGE_GEN_MIN_RAM_BYTES))
        assertTrue(HarmonyPackCatalog.isImageGenerationSupportedForRam(11_200L * 1024L * 1024L))
        assertTrue(HarmonyPackCatalog.isImageGenerationSupportedForRam(15_200L * 1024L * 1024L))

        val enNotice = EnglishStrings.packImageLowRamNotice("~8 GB")
        val arNotice = ArabicStrings.packImageLowRamNotice("~8 GB")
        assertTrue(enNotice.contains("12 GB+"))
        assertTrue(enNotice.contains("~8 GB"))
        assertTrue(enNotice.contains("8 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(arNotice))
        assertTrue(arNotice.contains("~8 GB"))
        assertTrue(EnglishStrings.packImageLowRamBadge.contains("12 GB+"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.packImageLowRamBadge))
    }

    @Test
    fun bilingualEnglishAndArabicThreePackCopyIsCompleteAndDistinct() {
        val pairs = listOf(
            EnglishStrings.packCoreTitle to ArabicStrings.packCoreTitle,
            EnglishStrings.packCoreSubtitle to ArabicStrings.packCoreSubtitle,
            EnglishStrings.packImageTitle to ArabicStrings.packImageTitle,
            EnglishStrings.packImageSubtitle to ArabicStrings.packImageSubtitle,
            EnglishStrings.packVoiceTitle to ArabicStrings.packVoiceTitle,
            EnglishStrings.packVoiceSubtitle to ArabicStrings.packVoiceSubtitle,
            EnglishStrings.packBadgeRequired to ArabicStrings.packBadgeRequired,
            EnglishStrings.packBadgeOptional to ArabicStrings.packBadgeOptional,
            EnglishStrings.packBadgeInstalled to ArabicStrings.packBadgeInstalled,
            EnglishStrings.packActionDownload to ArabicStrings.packActionDownload,
            EnglishStrings.packActionResume to ArabicStrings.packActionResume,
            EnglishStrings.packActionPause to ArabicStrings.packActionPause,
            EnglishStrings.packActionRemove to ArabicStrings.packActionRemove,
            EnglishStrings.packsOverviewCaption to ArabicStrings.packsOverviewCaption,
            EnglishStrings.packCoreDownloadCta("~22.4 GiB") to ArabicStrings.packCoreDownloadCta("~22.4 GiB"),
        )
        for ((en, ar) in pairs) {
            assertTrue("English string must not be blank", en.isNotBlank())
            assertTrue("Arabic string must not be blank", ar.isNotBlank())
            assertNotEquals("Arabic translation must differ from English: $en", en, ar)
            assertTrue("Expected Arabic script in '$ar'", OfflineTtsController.containsArabicScript(ar))
        }
    }
}
