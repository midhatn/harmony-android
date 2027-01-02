// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.LayoutDirection
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.SlashCommand
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.engine.AceGspVerifier
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.image.Flux2InpaintCanvasPlanner
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.ModelTransferJobService
import com.harmony.qwen4.models.StoragePreflight
import com.harmony.qwen4.models.V4ToV5UpgradeStrategy
import com.harmony.qwen4.quran.QuranWordSpanMapper
import com.harmony.qwen4.quran.TajweedPaletteTheme
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.containsFirstStrongRtl
import com.harmony.qwen4.ui.devSearxngInvalidToast
import com.harmony.qwen4.ui.isArabicContent
import com.harmony.qwen4.ui.packCoreSubtitle
import com.harmony.qwen4.ui.packVoiceSubtitle
import com.harmony.qwen4.ui.resolveDynamicInputLayoutDirection
import com.harmony.qwen4.ui.resolveFollowUpPreferArabic
import com.harmony.qwen4.ui.resolveImagePromptDraftingPolicy
import com.harmony.qwen4.ui.sanitizeManifestNotice
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class V50ReleaseManifestUpgradeAndGateUnitTest {

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test
    fun dualRepoAllowlistAcceptsHarmonyV5AndImmutableV4AndRejectsUntrustedOrLegacyV3() {
        assertEquals("MidhatN/Harmony-v5", ModelCatalog.HF_V5_REPO_ID)
        assertEquals("MidhatN/Harmony-v4", ModelCatalog.HF_V4_LEGACY_REPO_ID)
        assertTrue(ModelCatalog.isAllowedHfRepo("MidhatN/Harmony-v5"))
        assertTrue(ModelCatalog.isAllowedHfRepo("MidhatN/Harmony-v4"))
        assertFalse(ModelCatalog.isAllowedHfRepo("MidhatN/Qwen4-35B-A3B-HexagonV81"))
        assertFalse(ModelCatalog.isAllowedHfRepo("EvilOrg/Harmony-v5"))

        val v5Url = "${ModelCatalog.HF_V5_BASE_URL}core/Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm"
        val v4Url = "${ModelCatalog.HF_V4_LEGACY_BASE_URL}core/${ModelCatalog.V8_TRUNK_FILENAME}"
        assertTrue(ModelCatalog.isAllowedDownloadUrl(v5Url))
        assertTrue(ModelCatalog.isAllowedDownloadUrl(v4Url))
        assertTrue(ModelCatalog.isAllowedDownloadUrl("${ModelCatalog.HF_V5_MIRROR_BASE_URL}voice/cohere_transcribe_2_nano_q4q8.q4aud"))
        assertTrue(ModelCatalog.isAllowedDownloadUrl("${ModelCatalog.HF_V4_LEGACY_MIRROR_BASE_URL}core/tokenizer.q4t"))

        assertEquals(
            "${ModelCatalog.HF_V5_MIRROR_BASE_URL}core/Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm",
            ModelCatalog.deriveHfMirrorUrl(v5Url),
        )
        assertEquals(
            "${ModelCatalog.HF_V4_LEGACY_MIRROR_BASE_URL}core/${ModelCatalog.V8_TRUNK_FILENAME}",
            ModelCatalog.deriveHfMirrorUrl(v4Url),
        )
        assertNull(ModelCatalog.deriveHfMirrorUrl("https://evil.example.com/core/model.q4rm"))

        assertFalse(ModelCatalog.isAllowedDownloadUrl("https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81/resolve/main/a.q4rm"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("https://huggingface.co/MidhatN/Harmony-v5/resolve/main/../escape.q4rm"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("http://huggingface.co/MidhatN/Harmony-v5/resolve/main/a.q4rm"))

        // Tilawa v3.2.0 audio pack recognition in ModelRole.fromWire
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("tilawa_stream", "tilawa_v6_stream_int8.tflite"))
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", "tilawa_v6_verifier_multi_int8.tflite"))
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", "tilawa_ref_v6_45.json"))
    }

    @Test
    fun harmonyCorePackManifestV2EnforcesMinEngineVersionFormatFeaturesAndDualRepo() {
        val sha = "c".repeat(64)
        val validV2Json = """
            {
              "schema": "harmony_core_pack_manifest_v2",
              "pack_id": "core_ai_v5_harmony",
              "pack_tier": "mandatory_core",
              "display_name": "Harmony v5.0 Core",
              "version": "v5.0.0",
              "fitq_version": "2.0.7-feed-heal",
              "hf_repo": "MidhatN/Harmony-v5",
              "hf_revision": "main",
              "min_engine_version": "5.0.0",
              "format_features": ["fitq_2.0.7", "exact_block_float", "q4ep_v1", "q4pr_v1", "dflash2_gu64", "q4ocr_v1"],
              "replaces_legacy_files": [
                "Qwen4-35B-A3B-Harmony-V41-2.02bpw-srow180.q4rm",
                "oceanz_dflash2_v41_gu64.q4d",
                "supertonic3_q8.q4aud"
              ],
              "total_bytes": 21100000000,
              "missing_required_roles": [],
              "ready_for_1click_download": true,
              "artifacts": [
                {"id": "trunk_v50", "role": "llm_trunk", "required": true, "filename": "Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm", "bytes": 9683927040, "sha256": "$sha", "relative_path": "core/Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm"},
                {"id": "engram_q4", "role": "engram_table", "required": true, "filename": "engram_page4k_q4.q4e2", "bytes": 10570530816, "sha256": "$sha", "relative_path": "core/engram_page4k_q4.q4e2"},
                {"id": "vision_27l", "role": "vision_vit", "required": true, "filename": "qwen4_vision_q8.q4v", "bytes": 480382976, "sha256": "$sha", "relative_path": "core/qwen4_vision_q8.q4v"},
                {"id": "waraqa_turath", "role": "arabic_ocr", "required": true, "filename": "waraqa_turath_h96_q8.q4ocr", "bytes": 35021728, "sha256": "$sha", "relative_path": "core/waraqa_turath_h96_q8.q4ocr"},
                {"id": "dflash2_v50", "role": "speculative_drafter", "required": true, "filename": "dflash2_v50_arabic_gu64.q4d", "bytes": 275714048, "sha256": "$sha", "relative_path": "core/dflash2_v50_arabic_gu64.q4d"},
                {"id": "tokenizer", "role": "tokenizer", "required": true, "filename": "tokenizer.q4t", "bytes": 6074368, "sha256": "$sha", "relative_path": "core/tokenizer.q4t"}
              ]
            }
        """.trimIndent()

        val spec = HarmonyPackCatalog.parseCorePackManifestJson(validV2Json)
        assertNotNull(spec)
        assertEquals(HarmonyPackCatalog.CORE_PACK_MANIFEST_SCHEMA_V2, spec!!.schema)
        assertEquals("MidhatN/Harmony-v5", spec.hfRepo)
        assertEquals("5.0.0", spec.minEngineVersion)
        assertTrue(spec.isLiveDownloadable)
        assertEquals(3, spec.replacesLegacyFiles.size)

        val resolved = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.CORE_AI, v7CorePackOverride = spec)
        assertEquals(6, resolved.size)
        val trunk = resolved.first { it.role == ModelRole.TRUNK }
        assertEquals(ModelGeneration.V50, ModelCatalog.detectGeneration(trunk.filename))
        assertEquals(
            "${ModelCatalog.HF_V5_BASE_URL}core/Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm",
            trunk.downloadUrl,
        )
        // Legacy V5A filename MUST still classify as V5A (never misclassified as V50!)
        assertEquals(ModelGeneration.V5A, ModelCatalog.detectGeneration(ModelCatalog.V5A_TRUNK_FILENAME))
        assertEquals(ModelGeneration.V5A, ModelCatalog.detectGeneration(ModelCatalog.V5A_DFLASH2_FILENAME))

        // Fail-closed: future min_engine_version ("5.1.0") disables live download & falls back to v4.1 CORE_PACK
        val futureEngine = HarmonyPackCatalog.parseCorePackManifestJson(
            validV2Json.replace("\"min_engine_version\": \"5.0.0\"", "\"min_engine_version\": \"5.1.0\""),
        )
        assertNotNull(futureEngine)
        assertFalse("Manifest requiring engine 5.1.0 must fail closed on 5.0.0", futureEngine!!.isLiveDownloadable)
        val fallback = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.CORE_AI, v7CorePackOverride = futureEngine)
        assertTrue("Fallback must preserve live v4.1 trunk", fallback.any { it.filename == ModelCatalog.V8_TRUNK_FILENAME })

        // Fail-closed: unknown format_feature rejects live download
        val unknownFeat = HarmonyPackCatalog.parseCorePackManifestJson(
            validV2Json.replace("\"q4ocr_v1\"", "\"unknown_quant_v99\""),
        )
        assertNotNull(unknownFeat)
        assertFalse("Unknown format_feature must fail closed", unknownFeat!!.isLiveDownloadable)

        // Fail-closed: missing format_features on v2 fails closed
        val emptyFeat = HarmonyPackCatalog.parseCorePackManifestJson(
            validV2Json.replace(
                "\"format_features\": [\"fitq_2.0.7\", \"exact_block_float\", \"q4ep_v1\", \"q4pr_v1\", \"dflash2_gu64\", \"q4ocr_v1\"]",
                "\"format_features\": []",
            ),
        )
        assertNotNull(emptyFeat)
        assertFalse("Empty format_features on v2 must fail closed", emptyFeat!!.isLiveDownloadable)

        // Fail-closed: untrusted repo rejected outright
        assertNull(HarmonyPackCatalog.parseCorePackManifestJson(validV2Json.replace("MidhatN/Harmony-v5", "Attacker/Harmony-v5")))
    }

    @Test
    fun v41TrunkFallbackRemainsRunnableAndV50TrunkTakesPriorityWhenInstalled() {
        val dir = Files.createTempDirectory("harmony-v5-fallback-").toFile()
        try {
            val v41Trunk = File(dir, ModelCatalog.V8_TRUNK_FILENAME).apply { writeBytes(ByteArray(32)) }
            val v41Drafter = File(dir, ModelCatalog.V8_DFLASH2_FILENAME).apply { writeBytes(ByteArray(16)) }
            val tok = File(dir, ModelCatalog.TOKENIZER_FILENAME).apply { writeBytes(ByteArray(8)) }
            val engram = File(dir, ModelCatalog.ENGRAM_Q4_FILENAME).apply { writeBytes(ByteArray(16)) }

            val v41Only = listOf(
                LocalModelFile(v41Trunk, ModelRole.TRUNK, v41Trunk.length()),
                LocalModelFile(v41Drafter, ModelRole.DFLASH2, v41Drafter.length()),
                LocalModelFile(tok, ModelRole.TOKENIZER, tok.length()),
                LocalModelFile(engram, ModelRole.ENGRAM, engram.length()),
            )
            val pairedV41 = ModelRepository.resolvePairedLocalArtifacts(v41Only)
            assertEquals(ModelCatalog.V8_TRUNK_FILENAME, pairedV41.trunk?.file?.name)
            assertEquals(ModelGeneration.V8, pairedV41.trunkGeneration)
            assertEquals(ModelCatalog.V8_DFLASH2_FILENAME, pairedV41.dflash2?.file?.name)

            // Once v5.0 trunk + drafter are verified on disk alongside v4.1, v5.0 takes priority
            val v50Trunk = File(dir, "Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm").apply { writeBytes(ByteArray(32)) }
            val v50Drafter = File(dir, "dflash2_v50_arabic_gu64.q4d").apply { writeBytes(ByteArray(16)) }
            val dual = v41Only + listOf(
                LocalModelFile(v50Trunk, ModelRole.TRUNK, v50Trunk.length()),
                LocalModelFile(v50Drafter, ModelRole.DFLASH2, v50Drafter.length()),
            )
            val pairedV50 = ModelRepository.resolvePairedLocalArtifacts(dual)
            assertEquals("Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm", pairedV50.trunk?.file?.name)
            assertEquals(ModelGeneration.V50, pairedV50.trunkGeneration)
            assertEquals("dflash2_v50_arabic_gu64.q4d", pairedV50.dflash2?.file?.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun atomicV4ToV5UpgradeReusesSharedFilesAvoids41GibCliffAndFailsClosedBeforeReclaim() {
        val modelsDir = Files.createTempDirectory("harmony-v5-upgrade-").toFile()
        val audioDir = File(modelsDir, "audio").apply { mkdirs() }
        try {
            // Seed existing v4.2.2 installation (shared unchanged files + superseded v4.1 files + forbidden OpenRAIL-M)
            val engramBytes = "ENGRAM_SHARED_Q4".toByteArray()
            val visionBytes = "VISION_27L_SHARED".toByteArray()
            val tokBytes = "TOKENIZER_SHARED".toByteArray()
            val v41TrunkBytes = ByteArray(1024) { 0x41 }
            val nuqtaBytes = ByteArray(400) { 0x4E }
            val supertonicBytes = ByteArray(200) { 0x53 }

            val fEngram = File(modelsDir, ModelCatalog.ENGRAM_Q4_FILENAME).apply { writeBytes(engramBytes) }
            val fVision = File(modelsDir, ModelCatalog.VISION_FILENAME).apply { writeBytes(visionBytes) }
            val fTok = File(modelsDir, ModelCatalog.TOKENIZER_FILENAME).apply { writeBytes(tokBytes) }
            val fV41Trunk = File(modelsDir, ModelCatalog.V8_TRUNK_FILENAME).apply { writeBytes(v41TrunkBytes) }
            val fNuqta = File(modelsDir, "nuqta_08b_harmony_v8_uthmani_v6_q8.q4vo").apply { writeBytes(nuqtaBytes) }
            val fSupertonic = File(audioDir, "supertonic3_q8.q4aud").apply { writeBytes(supertonicBytes) }
            val fCohereNano = File(audioDir, "cohere_transcribe_2_nano_q4q8.q4aud").apply { writeBytes("NANO_OK".toByteArray()) }

            val v5TrunkBytes = ByteArray(1000) { 0x50 }
            val targetV5 = listOf(
                ModelArtifact(
                    id = "trunk_v50",
                    name = "V5.0 Trunk",
                    filename = "Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm",
                    role = ModelRole.TRUNK,
                    sizeBytes = v5TrunkBytes.size.toLong(),
                    sha256 = sha256Hex(v5TrunkBytes),
                    description = "v5.0 trunk",
                    required = true,
                    hfRepoId = ModelCatalog.HF_V5_REPO_ID,
                ),
                ModelArtifact(
                    id = "engram_q4",
                    name = "Shared Engram",
                    filename = ModelCatalog.ENGRAM_Q4_FILENAME,
                    role = ModelRole.ENGRAM,
                    sizeBytes = engramBytes.size.toLong(),
                    sha256 = sha256Hex(engramBytes),
                    description = "shared engram",
                    required = true,
                    hfRepoId = ModelCatalog.HF_V5_REPO_ID,
                ),
                ModelArtifact(
                    id = "vision_27l",
                    name = "Shared Vision",
                    filename = ModelCatalog.VISION_FILENAME,
                    role = ModelRole.VISION,
                    sizeBytes = visionBytes.size.toLong(),
                    sha256 = sha256Hex(visionBytes),
                    description = "shared vision",
                    required = true,
                    hfRepoId = ModelCatalog.HF_V5_REPO_ID,
                ),
                ModelArtifact(
                    id = "tokenizer",
                    name = "Shared Tokenizer",
                    filename = ModelCatalog.TOKENIZER_FILENAME,
                    role = ModelRole.TOKENIZER,
                    sizeBytes = tokBytes.size.toLong(),
                    sha256 = sha256Hex(tokBytes),
                    description = "shared tokenizer",
                    required = true,
                    hfRepoId = ModelCatalog.HF_V5_REPO_ID,
                ),
            )

            val localFiles = listOf(
                LocalModelFile(fEngram, ModelRole.ENGRAM, fEngram.length()),
                LocalModelFile(fVision, ModelRole.VISION, fVision.length()),
                LocalModelFile(fTok, ModelRole.TOKENIZER, fTok.length()),
                LocalModelFile(fV41Trunk, ModelRole.TRUNK, fV41Trunk.length()),
                LocalModelFile(fNuqta, ModelRole.OCR_PACK, fNuqta.length()),
                LocalModelFile(fSupertonic, ModelRole.AUDIO_PACK, fSupertonic.length()),
                LocalModelFile(fCohereNano, ModelRole.AUDIO_PACK, fCohereNano.length()),
            )

            // 1. Plenty of free space -> SHADOW_DOWNLOAD_THEN_ATOMIC_RECLAIM (reuses 3 shared files, downloads only v5 trunk!)
            val shadowPlan = StoragePreflight.planV4ToV5Upgrade(
                localFiles = localFiles,
                targetV5Artifacts = targetV5,
                availableBytes = 5_000L,
                headroomBytes = 256L,
            )
            assertEquals(V4ToV5UpgradeStrategy.SHADOW_DOWNLOAD_THEN_ATOMIC_RECLAIM, shadowPlan.strategy)
            assertEquals(3, shadowPlan.reusableUnchangedFilenames.size)
            assertEquals(1, shadowPlan.deltaDownloadArtifacts.size)
            assertEquals(1000L, shadowPlan.deltaDownloadBytes)
            assertEquals(600L, shadowPlan.reclaimableNonTrunkBytes)
            assertEquals(1024L, shadowPlan.reclaimableLegacyTrunkBytes)

            // 2. Tight space where reclaiming retired non-trunk (Nuqta + Supertonic = 600 B) covers delta -> PRE_RECLAIM_NON_TRUNK_THEN_SHADOW
            val preReclaimPlan = StoragePreflight.planV4ToV5Upgrade(
                localFiles = localFiles,
                targetV5Artifacts = targetV5,
                availableBytes = 800L,
                headroomBytes = 256L,
            )
            assertEquals(V4ToV5UpgradeStrategy.PRE_RECLAIM_NON_TRUNK_THEN_SHADOW, preReclaimPlan.strategy)

            // 3. Very tight space needing v4.1 trunk reclaim -> CONFIRM_TRUNK_RECLAIM_BEFORE_DOWNLOAD (never silent!)
            val confirmTrunkPlan = StoragePreflight.planV4ToV5Upgrade(
                localFiles = localFiles,
                targetV5Artifacts = targetV5,
                availableBytes = 200L,
                headroomBytes = 256L,
            )
            assertEquals(V4ToV5UpgradeStrategy.CONFIRM_TRUNK_RECLAIM_BEFORE_DOWNLOAD, confirmTrunkPlan.strategy)

            // 4. Fail-closed atomic commit BEFORE v5 trunk is present -> 0 legacy files deleted!
            val aborted = StoragePreflight.commitAtomicV4ToV5Reclaim(
                modelsRootDir = modelsDir,
                audioSubdir = audioDir,
                targetV5Artifacts = targetV5,
            )
            assertFalse("Commit MUST abort while v5 trunk is missing", aborted.committed)
            assertTrue("v4.1 trunk MUST survive aborted upgrade", fV41Trunk.isFile)
            assertTrue(aborted.missingOrCorruptTargetFilenames.contains("Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm"))

            // 5. Fail-closed atomic commit with CORRUPT v5 trunk SHA-256 -> 0 legacy files deleted!
            val fV5Trunk = File(modelsDir, "Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm").apply {
                writeBytes(ByteArray(1000) { 0x00 })
            }
            val corruptAbort = StoragePreflight.commitAtomicV4ToV5Reclaim(
                modelsRootDir = modelsDir,
                audioSubdir = audioDir,
                targetV5Artifacts = targetV5,
            )
            assertFalse("Commit MUST abort on SHA-256 mismatch", corruptAbort.committed)
            assertTrue("v4.1 trunk MUST survive SHA-256 mismatch", fV41Trunk.isFile)

            // 6. Write verified v5 trunk -> atomic commit deletes superseded v4 + OpenRAIL-M while preserving ALL shared files & Cohere Nano!
            fV5Trunk.writeBytes(v5TrunkBytes)
            val committed = StoragePreflight.commitAtomicV4ToV5Reclaim(
                modelsRootDir = modelsDir,
                audioSubdir = audioDir,
                targetV5Artifacts = targetV5,
            )
            assertTrue("Verified v5.0 upgrade MUST commit", committed.committed)
            assertFalse("Superseded v4.1 trunk must be reclaimed", fV41Trunk.isFile)
            assertFalse("Dropped Nuqta-0.8B must be reclaimed", fNuqta.isFile)
            assertFalse("Legacy OpenRAIL-M Supertonic-3 must be reclaimed", fSupertonic.isFile)
            assertTrue("Verified v5.0 trunk must remain", fV5Trunk.isFile)
            assertTrue("Shared Q4 Engram must be preserved", fEngram.isFile)
            assertTrue("Shared Vision must be preserved", fVision.isFile)
            assertTrue("Shared Tokenizer must be preserved", fTok.isFile)
            assertTrue("Apache-2.0 Cohere Nano must be preserved", fCohereNano.isFile)
            assertEquals(1024L + 400L + 200L, committed.reclaimedBytes)
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun legacyForbiddenLicenseAutoCleanupRemovesSupertonic3AndOpenRailMAndPreservesApacheModels() {
        val rootDir = Files.createTempDirectory("harmony-v5-lic-clean-").toFile()
        val modelsDir = File(rootDir, "models").apply { mkdirs() }
        val audioDir = File(modelsDir, "audio").apply { mkdirs() }
        try {
            val st3 = File(audioDir, "supertonic3_q8.q4aud").apply { writeBytes(ByteArray(128)) }
            val st3Part = File(audioDir, "supertonic3_q8.q4aud.part").apply { writeBytes(ByteArray(64)) }
            val st3Meta = File(audioDir, "supertonic3_q8.q4aud.part.meta").apply { writeBytes(ByteArray(32)) }
            val st3Json = File(audioDir, "supertonic3_q8.q4aud.json").apply { writeBytes(ByteArray(16)) }
            val yunet = File(audioDir, "yunet_q8.q4aud").apply { writeBytes(ByteArray(48)) }
            val railTxt = File(rootDir, "BIGSCIENCE_OPEN_RAIL_M.txt").apply { writeText("OpenRAIL-M") }
            val cohereNano = File(audioDir, "cohere_transcribe_2_nano_q4q8.q4aud").apply { writeBytes(ByteArray(256)) }
            val smartTurn = File(audioDir, "smart_turn_v32_i8.q4st").apply { writeBytes(ByteArray(256)) }

            val report = StoragePreflight.purgeLegacyForbiddenLicenseArtifacts(
                modelsRootDir = modelsDir,
                audioSubdir = audioDir,
                extraWritableDirs = listOf(rootDir),
            )
            assertEquals(6, report.deletedFilenames.size)
            assertFalse(st3.exists())
            assertFalse(st3Part.exists())
            assertFalse(st3Meta.exists())
            assertFalse(st3Json.exists())
            assertFalse(yunet.exists())
            assertFalse(railTxt.exists())
            assertTrue("Apache-2.0 Cohere Nano must survive cleanup", cohereNano.isFile)
            assertTrue("BSD-2-Clause Smart Turn must survive cleanup", smartTurn.isFile)

            // Verify ModelRepository.listLocalFiles() runs one-shot cold-start auto-purge on v4 -> v5 upgrade
            val repoSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/models/ModelRepository.kt").readText(Charsets.UTF_8)
            assertTrue(
                "ModelRepository must guard one-shot startup license cleanup with AtomicBoolean",
                repoSrc.contains("startupLicenseCleanupDone.compareAndSet(false, true)"),
            )
            assertTrue(
                "ModelRepository.listLocalFiles() must invoke runV5LicenseCleanup() on cold start",
                repoSrc.contains("runV5LicenseCleanup()") && repoSrc.contains("HarmonyV5Upgrade"),
            )
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun packagingGatesAndEngineVersionAarPinsAreWiredFailClosed() {
        val evJson = JSONObject(resolveRepoFile("ENGINE_VERSION.json").readText())
        val aarLibs = evJson.getJSONObject("aar_native_libs")
        assertTrue(aarLibs.has("androidx_graphics_path"))
        assertTrue(aarLibs.has("litert_runtime"))
        assertTrue(aarLibs.has("litert_jni"))
        assertTrue(aarLibs.getJSONObject("androidx_graphics_path").getBoolean("required"))
        assertTrue(aarLibs.getJSONObject("litert_runtime").getBoolean("required"))
        assertTrue(aarLibs.getJSONObject("litert_jni").getBoolean("required"))
        assertEquals(
            "95c3d829dfa8ce0a64761f939129cbb348b5ec32e242c2f0eaaa4d432a96e2fa",
            aarLibs.getJSONObject("litert_runtime").getString("sha256"),
        )
        assertEquals(
            "62ec6fa2d7128e4d8e3e1c5c5e71f15c329af8268052ecd1500027b067df3ca0",
            aarLibs.getJSONObject("litert_jni").getString("sha256"),
        )
        val cmakeLibs = evJson.getJSONObject("cmake_native_libs")
        assertEquals("libtilawa.so", cmakeLibs.getJSONObject("tilawa_jni").getString("filename"))
        assertTrue(cmakeLibs.getJSONObject("tilawa_jni").getBoolean("required"))

        val buildGradle = resolveRepoFile("app/build.gradle.kts").readText()
        assertTrue("app/build.gradle.kts must register verifyPackagedNativeLibs", buildGradle.contains("tasks.register(\"verifyPackagedNativeLibs\")"))
        assertTrue("app/build.gradle.kts must verify 16 KB PT_LOAD alignment (0x4000)", buildGradle.contains("0x4000L"))
        assertTrue("app/build.gradle.kts must audit DT_NEEDED & ban libc++_shared", buildGradle.contains("libc++_shared"))
        assertTrue("app/build.gradle.kts must enforce License Firewall in packaged archives", buildGradle.contains("AUDARAI_OPEN_LICENSE_1_0.txt") && buildGradle.contains("BIGSCIENCE_OPEN_RAIL_M.txt"))
        assertTrue("app/build.gradle.kts must wire per-variant APK native lib verification", buildGradle.contains("PackagedApkNativeLibs"))
        assertTrue("app/build.gradle.kts must wire per-variant AAB native lib verification", buildGradle.contains("PackagedBundleNativeLibs"))

        val androidCi = resolveRepoFile(".github/workflows/android-ci.yml").readText()
        assertTrue("android-ci.yml must invoke verify_packaged_apk_elf.py on Play Debug APK", androidCi.contains("app-play-debug.apk") && androidCi.contains("verify_packaged_apk_elf.py"))
        assertTrue("android-ci.yml must invoke verify_packaged_apk_elf.py on Sideload Debug APK", androidCi.contains("app-sideload-debug.apk"))

        val buildSh = resolveRepoFile("build_apk.sh").readText()
        assertTrue("build_apk.sh must fail-closed on missing zipalign (#313)", buildSh.contains("zipalign not found"))
        assertTrue("build_apk.sh must invoke verify_packaged_apk_elf.py", buildSh.contains("verify_packaged_apk_elf.py"))

        val buildPs1 = resolveRepoFile("build_apk.ps1").readText()
        assertTrue("build_apk.ps1 must fail-closed on missing zipalign", buildPs1.contains("zipalign.exe not found"))
        assertTrue("build_apk.ps1 must invoke verify_packaged_apk_elf.py", buildPs1.contains("verify_packaged_apk_elf.py"))

        val notice = resolveRepoFile("NOTICE").readText(Charsets.UTF_8)
        assertTrue("NOTICE must credit midhatn/harmony_mcp v1.2.2", notice.contains("v1.2.2") && notice.contains("ba88c4ef02cd6ae3df5073a341d92932f6fbabf2"))
        assertTrue("NOTICE must credit LiteRT 2.5.0", notice.contains("com.google.ai.edge.litert:litert:2.5.0"))
        assertTrue("NOTICE must credit QuickJS", notice.contains("bellard/quickjs"))
        assertFalse("NOTICE must not reference removed libharmony_reflex_engine.so", notice.contains("libharmony_reflex_engine.so"))
        assertFalse("NOTICE must not reference removed AppFunctions", notice.contains("AppFunctions"))
        assertFalse("NOTICE must not reference removed local @me MCP server", notice.contains("local `@me` MCP"))
        assertFalse("NOTICE must not reference dropped Nuqta-Arabic-OCR-0.8B", notice.contains("Nuqta-Arabic-OCR-0.8B"))
        assertFalse("NOTICE must not reference dropped Qwen/Qwen3.5-0.8B", notice.contains("Qwen/Qwen3.5-0.8B"))
        assertFalse("NOTICE must not reference dropped Shisuiki v2", notice.contains("Shisuiki v2"))
        assertFalse("NOTICE must not claim bundled Day-One waraqa_v1_q8.q4ocr", notice.contains("Bundled Day-One"))

        assertTrue(resolveRepoFile("scripts/verify_packaged_apk_elf.py").isFile)
        assertTrue(resolveRepoFile("scripts/generate_harmony_v5_hub_manifests.py").isFile)
    }

    private fun buildSyntheticQ4acTable(fillByte: Byte = 0x3C): ByteArray {
        val bytes = ByteArray(AceGspVerifier.EXPECTED_FILE_BYTES.toInt())
        for (i in AceGspVerifier.HEADER_BYTES until bytes.size) {
            bytes[i] = fillByte
        }
        val payloadCrc = AceGspVerifier.crc32Ieee(
            bytes,
            AceGspVerifier.HEADER_BYTES,
            AceGspVerifier.GSP_PAYLOAD_BYTES,
        )
        val bb = ByteBuffer.wrap(bytes, 0, AceGspVerifier.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, AceGspVerifier.MAGIC_Q4AC)
        bb.putInt(4, AceGspVerifier.VERSION_V1)
        bb.putInt(8, AceGspVerifier.HEADER_BYTES)
        bb.putInt(12, AceGspVerifier.FLAG_HAS_CRC32)
        bb.putShort(16, AceGspVerifier.NUM_LAYERS.toShort())
        bb.putShort(18, AceGspVerifier.NUM_EXPERTS.toShort())
        bb.putShort(20, AceGspVerifier.ENC_FP16.toShort())
        bytes[22] = 4
        bytes[23] = 2
        bb.putInt(24, 0)
        bb.putInt(28, payloadCrc)
        bb.putInt(32, AceGspVerifier.GSP_PAYLOAD_BYTES)
        val hdrCrc = AceGspVerifier.crc32Ieee(bytes, 0, AceGspVerifier.HEADER_BYTES)
        bb.putInt(24, hdrCrc)
        return bytes
    }

    private fun writeMagicHeader(dir: File, name: String, magic: Int, size: Int): File {
        val f = File(dir, name)
        val data = ByteArray(size)
        ByteBuffer.wrap(data, 0, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(magic)
        f.writeBytes(data)
        return f
    }

    @Test
    fun v50CoreSidecarsQ4acGspAndLmHeadCompanionJsonWireEndToEnd() {
        val dir = Files.createTempDirectory("harmony-v5-sidecars-").toFile()
        try {
            // 1. Seed BOTH legacy v4.1 and v5.0 sidecars in the same models directory (upgrade coexistence).
            val v41Trunk = File(dir, ModelCatalog.V8_TRUNK_FILENAME).apply { writeBytes(ByteArray(128)) }
            val v50Trunk = File(dir, ModelCatalog.V50_TRUNK_FILENAME).apply { writeBytes(ByteArray(128)) }
            val v41Perm = writeMagicHeader(dir, ModelCatalog.V8_EXPERT_PERM_FILENAME, HarmonyBinaryValidator.MAGIC_Q4EP, 128)
            val v50Perm = writeMagicHeader(dir, ModelCatalog.V50_EXPERT_PERM_FILENAME, HarmonyBinaryValidator.MAGIC_Q4EP, 128)
            val v41Freq = writeMagicHeader(dir, ModelCatalog.V8_EXPERT_FREQ_FILENAME, HarmonyBinaryValidator.MAGIC_Q4PR, 512)
            val v50Freq = writeMagicHeader(dir, ModelCatalog.V50_EXPERT_FREQ_FILENAME, HarmonyBinaryValidator.MAGIC_Q4PR, 512)
            val v41Frspec = writeMagicHeader(dir, ModelCatalog.V8_FRSPEC_VOCAB_FILENAME, HarmonyBinaryValidator.MAGIC_Q4VP, 128)
            val v50Frspec = writeMagicHeader(dir, ModelCatalog.V50_FRSPEC_VOCAB_FILENAME, HarmonyBinaryValidator.MAGIC_Q4VP, 128)
            val v41LmHead = File(dir, ModelCatalog.V8_LM_HEAD_OVERLAY_FILENAME).apply { writeBytes(ByteArray(128)) }
            File(dir, ModelCatalog.V8_LM_HEAD_COMPANION_FILENAME).apply { writeText("""{"format":"w2_fwht128"}""") }
            val v50LmHead = File(dir, ModelCatalog.V50_LM_HEAD_OVERLAY_FILENAME).apply { writeBytes(ByteArray(128)) }

            // 2. .q4sc MUST fail closed (isOverlayReady == false) without sibling .q4sc.json!
            assertFalse(
                "lm_head_2bit_fwht128_v50.q4sc must fail closed without .q4sc.json",
                ModelRepository.isOverlayReady(v50LmHead),
            )
            val v50LmJson = File(dir, ModelCatalog.V50_LM_HEAD_COMPANION_FILENAME).apply {
                writeText("""{"format":"w2_fwht128","version":5}""")
            }
            assertTrue(
                "lm_head_2bit_fwht128_v50.q4sc must pass isOverlayReady once .q4sc.json is present",
                ModelRepository.isOverlayReady(v50LmHead),
            )
            assertTrue(v50LmJson.isFile)

            // 3. resolveTrunkSidecarPaths & resolvePairedLocalArtifacts MUST prefer v5.0 sidecars for v5.0 trunk!
            val discoveredSidecars = ModelCatalog.resolveTrunkSidecarPaths(v50Trunk)
            assertEquals(v50Perm.absolutePath, discoveredSidecars.expertPermPath)
            assertEquals(v50Freq.absolutePath, discoveredSidecars.expertProfilePath)
            val defaultPaths = ModelCatalog.resolveDefaultLocalPaths(dir)
            assertEquals(v50Trunk.absolutePath, defaultPaths.modelPath)

            val localFiles = listOf(
                LocalModelFile(v41Trunk, ModelRole.TRUNK, v41Trunk.length(), false),
                LocalModelFile(v50Trunk, ModelRole.TRUNK, v50Trunk.length(), false),
                LocalModelFile(v41Perm, ModelRole.PROFILE, v41Perm.length(), false),
                LocalModelFile(v50Perm, ModelRole.PROFILE, v50Perm.length(), false),
                LocalModelFile(v41Freq, ModelRole.PROFILE, v41Freq.length(), false),
                LocalModelFile(v50Freq, ModelRole.PROFILE, v50Freq.length(), false),
                LocalModelFile(v41Frspec, ModelRole.PROFILE, v41Frspec.length(), false),
                LocalModelFile(v50Frspec, ModelRole.PROFILE, v50Frspec.length(), false),
                LocalModelFile(v41LmHead, ModelRole.OVERLAY, v41LmHead.length(), false),
                LocalModelFile(v50LmHead, ModelRole.OVERLAY, v50LmHead.length(), false),
            )
            val paired = ModelRepository.resolvePairedLocalArtifacts(localFiles)
            assertEquals(ModelGeneration.V50, paired.trunkGeneration)
            assertEquals(ModelCatalog.V50_TRUNK_FILENAME, paired.trunk?.file?.name)
            assertEquals(ModelCatalog.V50_EXPERT_PERM_FILENAME, paired.expertPerm?.file?.name)
            assertEquals(ModelCatalog.V50_EXPERT_FREQ_FILENAME, paired.expertProfile?.file?.name)
            assertEquals(ModelCatalog.V50_FRSPEC_VOCAB_FILENAME, paired.frspecVocab?.file?.name)
            assertEquals(ModelCatalog.V50_LM_HEAD_OVERLAY_FILENAME, paired.lmHeadW2Overlay?.file?.name)

            // 4. Q4AC-GSP v5.0 verification + Auto PD-LRU shipping default (Q4_CECAR_MODE unset, Q4_ACE_GSP_* exported)
            assertEquals(MoeCacheMode.LOSSLESS, HarmonyPreferences.DEFAULT_MOE_CACHE_MODE)
            assertTrue(HarmonyPreferences.DEFAULT_ACE_COLD_MISS_SKIP)
            assertEquals(
                AceGspVerifier.V50_EXPECTED_SHA256,
                AceGspVerifier.expectedSha256ForFilename(AceGspVerifier.V50_FILENAME),
            )
            assertEquals(
                AceGspVerifier.EXPECTED_SHA256,
                AceGspVerifier.expectedSha256ForFilename(AceGspVerifier.FILENAME),
            )
            val q4acBytes = buildSyntheticQ4acTable(0x3D)
            val q4acSha = AceGspVerifier.sha256Hex(q4acBytes)
            val q4acV50File = File(dir, AceGspVerifier.V50_FILENAME).apply { writeBytes(q4acBytes) }

            val envV50Ace = HarmonyEngineService.buildV11EnvPlan(
                HarmonyEngineService.StartConfig(
                    modelPath = v50Trunk.absolutePath,
                    engramPath = "",
                    tokenizerPath = "",
                    dflash2Path = "",
                    visionPath = "",
                    bindHost = "127.0.0.1",
                    port = 8080,
                    apiKey = "",
                    maxContext = 32_768,
                    ramBudgetMb = 2800,
                    enableShortlist = true,
                    moeTier2Mode = "dma40",
                    lmHeadW2Path = v50LmHead.absolutePath,
                    frspecVocabPath = v50Frspec.absolutePath,
                    expertPermPath = v50Perm.absolutePath,
                    expertProfilePath = v50Freq.absolutePath,
                    aceGspPath = q4acV50File.absolutePath,
                    aceGspExpectedSha256 = q4acSha,
                ),
                memTotalMb = 8_192L,
            )
            assertEquals(q4acV50File.absolutePath, envV50Ace[HarmonyEngineService.ENV_ACE_GSP_PATH])
            assertEquals(q4acSha, envV50Ace[HarmonyEngineService.ENV_ACE_GSP_SHA256])
            assertNull(
                "Default shipping mode keeps Q4_CECAR_MODE unset so native q4_engine_attach_ace_gsp auto-enables PD-LRU",
                envV50Ace[HarmonyEngineService.ENV_CECAR_MODE],
            )
            assertEquals(v50LmHead.absolutePath, envV50Ace[HarmonyEngineService.ENV_LM_HEAD_W2_PATH])
            assertEquals(v50Perm.absolutePath, envV50Ace[HarmonyEngineService.ENV_EXPERT_PERM])
            assertEquals(v50Freq.absolutePath, envV50Ace[HarmonyEngineService.ENV_EXPERT_PROFILE])
            assertEquals(v50Frspec.absolutePath, envV50Ace[HarmonyEngineService.ENV_FRSPEC_VOCAB])

            // 5. Generation isolation: v4.1 q4ac_v7_gsp.bin MUST NOT satisfy strict v5.0 lookup
            val onlyV4Dir = Files.createTempDirectory("harmony-v4-gsp-only-").toFile()
            try {
                File(onlyV4Dir, AceGspVerifier.FILENAME).writeBytes(q4acBytes)
                val v50Strict = AceGspVerifier.locateVerifiedOfficialInDirs(
                    dirs = listOf(onlyV4Dir),
                    preferV50 = true,
                    requireGenerationMatch = true,
                )
                assertFalse("v4.1 q4ac_v7_gsp.bin must never be cross-applied onto a v5.0 trunk", v50Strict.verified)
            } finally {
                onlyV4Dir.deleteRecursively()
            }

            // 5b. Fail-closed unknown GSP filename & clean empty default SHA (PR #407 audit regression)
            val unknownGspFile = File(dir, "custom_unpinned_gsp.bin").apply { writeBytes(q4acBytes) }
            val defaultCfg = HarmonyEngineService.StartConfig(
                modelPath = v50Trunk.absolutePath,
                engramPath = "",
                tokenizerPath = "",
                dflash2Path = "",
                visionPath = "",
                bindHost = "127.0.0.1",
                port = 8080,
                apiKey = "",
                maxContext = 32_768,
                ramBudgetMb = 2800,
                enableShortlist = true,
                moeTier2Mode = "dma40",
                aceGspPath = unknownGspFile.absolutePath,
            )
            assertEquals("", defaultCfg.aceGspExpectedSha256)
            val envUnknownGsp = HarmonyEngineService.buildV11EnvPlan(defaultCfg, memTotalMb = 8_192L)
            assertNull(
                "Unknown GSP filename with empty expected SHA MUST fail closed (never bypass SHA-256)",
                envUnknownGsp[HarmonyEngineService.ENV_ACE_GSP_PATH],
            )
            assertNull(envUnknownGsp[HarmonyEngineService.ENV_ACE_GSP_SHA256])
            val defaultLkg = com.harmony.qwen4.engine.EngineLkgConfigSnapshot(
                modelPath = v50Trunk.absolutePath,
                engramPath = "",
                tokenizerPath = "",
                dflash2Path = "",
                visionPath = "",
                maxContext = 32_768,
                ramBudgetMb = 2800,
                enableShortlist = true,
                moeTier2Mode = "dma40",
            )
            assertEquals("", defaultLkg.aceGspExpectedSha256)

            // 5c. Partial v5.0 install MUST NOT cross-load legacy v7 .q4ep / .q4p sidecars
            val partialV50Dir = Files.createTempDirectory("harmony-v5-partial-").toFile()
            try {
                val partialV50Trunk = File(partialV50Dir, ModelCatalog.V50_TRUNK_FILENAME).apply { writeBytes(ByteArray(128)) }
                val legacyV7Perm = writeMagicHeader(partialV50Dir, "expert_perm_v7.q4ep", HarmonyBinaryValidator.MAGIC_Q4EP, 128)
                val legacyV7Freq = writeMagicHeader(partialV50Dir, "expert_freq_v7_40x256.q4p", HarmonyBinaryValidator.MAGIC_Q4PR, 512)
                val partialSidecars = ModelCatalog.resolveTrunkSidecarPaths(partialV50Trunk)
                assertEquals("", partialSidecars.expertPermPath)
                assertEquals("", partialSidecars.expertProfilePath)
                val partialPaired = ModelRepository.resolvePairedLocalArtifacts(
                    listOf(
                        LocalModelFile(partialV50Trunk, ModelRole.TRUNK, partialV50Trunk.length(), false),
                        LocalModelFile(legacyV7Perm, ModelRole.PROFILE, legacyV7Perm.length(), false),
                        LocalModelFile(legacyV7Freq, ModelRole.PROFILE, legacyV7Freq.length(), false),
                    ),
                )
                assertEquals(ModelGeneration.V50, partialPaired.trunkGeneration)
                assertNull("Partial v5.0 install must never leak expert_perm_v7.q4ep", partialPaired.expertPerm)
                assertNull("Partial v5.0 install must never leak expert_freq_v7_40x256.q4p", partialPaired.expertProfile)
            } finally {
                partialV50Dir.deleteRecursively()
            }

            // 6. Verify StoragePreflight supersedes v4.1 GSP & FR-Spec sidecars on v5.0 upgrade
            assertTrue(ModelCatalog.V8_ACE_GSP_FILENAME in StoragePreflight.LEGACY_V4_SUPERSEDED_CORE_FILENAMES)
            assertTrue(ModelCatalog.V8_FRSPEC_VOCAB_FILENAME in StoragePreflight.LEGACY_V4_SUPERSEDED_CORE_FILENAMES)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v50BuiltInCorePackPinsAll14FrozenArtifactsAndArm2Dflash2() {
        val spec = HarmonyPackCatalog.V50_CORE_PACK
        assertTrue("HarmonyPackCatalog.V50_CORE_PACK must be 100% live downloadable", spec.isLiveDownloadable)
        assertEquals(HarmonyPackCatalog.CORE_PACK_MANIFEST_SCHEMA_V2, spec.schema)
        assertEquals(ModelCatalog.HF_V5_REPO_ID, spec.hfRepo)
        assertEquals("v5.0.0", spec.version)
        assertEquals("5.0.0", spec.minEngineVersion)
        assertEquals(13, spec.artifacts.size)
        assertEquals(ModelCatalog.V50_CORE_TOTAL_BYTES, spec.totalBytes)
        assertTrue(spec.formatFeatures.containsAll(listOf("q4v_27l", "q4e2_page4k_q4", "q4sc_w2_fwht128", "q4vp_frspec", "q4ac_v1")))

        val resolved = HarmonyPackCatalog.resolvePackArtifacts(
            HarmonyPackId.CORE_AI,
            v7CorePackOverride = spec,
        )
        assertEquals(13, resolved.size)
        val byName = resolved.associateBy { it.filename }

        // Verify all 8 frozen v5.0 Core trunk/drafter/sidecar SHA-256s + byte sizes
        val trunk = byName[ModelCatalog.V50_TRUNK_FILENAME]!!
        assertEquals(9_687_793_664L, trunk.sizeBytes)
        assertEquals("532415b56da61f0ddf7d67f842eead210c21692726ea796b1ac2b8a379e9c1be", trunk.sha256)
        assertEquals("${ModelCatalog.HF_V5_BASE_URL}core/Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm", trunk.downloadUrl)

        val drafter = byName[ModelCatalog.V50_DFLASH2_FILENAME]!!
        assertEquals("dflash2_harmony_v50_ar_w4q8.q4d", drafter.filename)
        assertEquals(275_714_048L, drafter.sizeBytes)
        assertEquals("3f678913a7f31d29aa7469317a0c476d1f11ff93cc839b17fd9b9d598eece6a7", drafter.sha256)
        assertEquals("${ModelCatalog.HF_V5_BASE_URL}core/dflash2_harmony_v50_ar_w4q8.q4d", drafter.downloadUrl)

        val perm = byName[ModelCatalog.V50_EXPERT_PERM_FILENAME]!!
        assertEquals(81_984L, perm.sizeBytes)
        assertEquals("c9abddfa31fa6682d2670e51f43c75841516ca203159c70817cb366699514238", perm.sha256)

        val freq = byName[ModelCatalog.V50_EXPERT_FREQ_FILENAME]!!
        assertEquals(123_136L, freq.sizeBytes)
        assertEquals("9fd9b0c35e5e13e91fb6229249e52d46428aca3ecf8a849f805b4de40d8e760e", freq.sha256)

        val gsp = byName[ModelCatalog.V50_ACE_GSP_FILENAME]!!
        assertEquals(20_736L, gsp.sizeBytes)
        assertEquals("8d675b59084c27fddf6f25b16592985a1601cab4bb129f9239f4ac81cf33ac79", gsp.sha256)

        val frspec = byName[ModelCatalog.V50_FRSPEC_VOCAB_FILENAME]!!
        assertEquals(1_986_624L, frspec.sizeBytes)
        assertEquals("a2369e7830c09116c8481cee3cb9bcc7e81cb34dfddb4d71569a2beaeaf8e338", frspec.sha256)

        val lmHead = byName[ModelCatalog.V50_LM_HEAD_OVERLAY_FILENAME]!!
        assertEquals(127_636_480L, lmHead.sizeBytes)
        assertEquals("0ca136f529cb7afb7a897c8eb6f9efd2d52e4be22a912132a329d7ce4d61dd2e", lmHead.sha256)
        assertEquals(ModelCatalog.V50_LM_HEAD_COMPANION_FILENAME, lmHead.companionFilename)
        assertEquals(1_152L, lmHead.companionSizeBytes)
        assertEquals("83387b612c6dbefb9b3510251d05ffdbc7abb321018131fc7ef4fb1fce69b99a", lmHead.companionSha256)

        // Verify local discovery & pairing prefer winning Arm 2 dflash2_harmony_v50_ar_w4q8.q4d
        val tmpDir = Files.createTempDirectory("harmony-v50-df2-").toFile()
        try {
            val fTrunk = File(tmpDir, ModelCatalog.V50_TRUNK_FILENAME).apply { writeBytes(ByteArray(64)) }
            val fLegacyDf = File(tmpDir, ModelCatalog.V8_DFLASH2_FILENAME).apply { writeBytes(ByteArray(64)) }
            val fV50Df = File(tmpDir, ModelCatalog.V50_DFLASH2_FILENAME).apply { writeBytes(ByteArray(64)) }
            assertEquals(fV50Df.absolutePath, ModelCatalog.resolveDefaultLocalPaths(tmpDir).dflash2Path)
            val paired = ModelRepository.resolvePairedLocalArtifacts(
                listOf(
                    LocalModelFile(fTrunk, ModelRole.TRUNK, fTrunk.length(), false),
                    LocalModelFile(fLegacyDf, ModelRole.DFLASH2, fLegacyDf.length(), false),
                    LocalModelFile(fV50Df, ModelRole.DFLASH2, fV50Df.length(), false),
                ),
            )
            assertEquals(ModelCatalog.V50_DFLASH2_FILENAME, paired.dflash2?.file?.name)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun v50PartialImageManifestMergesAll6Flux2ArtifactsAcrossV5AndV4() {
        val v5ManifestJson = """
            {
              "schema": "harmony_v5_manifest_v2",
              "repository": "MidhatN/Harmony-v5",
              "files": [
                {
                  "id": "img_vae_flux2_v5_small_dec_bf16",
                  "filename": "${ImageModelCatalog.FLUX2_VAE_RELPATH}",
                  "role": "image_pack",
                  "pack": "image",
                  "size_bytes": ${ImageModelCatalog.FLUX2_VAE_SIZE_BYTES},
                  "sha256": "${ImageModelCatalog.FLUX2_VAE_SHA256}"
                },
                {
                  "id": "img_taef2_flux2_dec_bf16",
                  "filename": "${ImageModelCatalog.V5_TAEF2_PREVIEW_RELPATH}",
                  "role": "image_pack",
                  "pack": "image",
                  "size_bytes": ${ImageModelCatalog.V5_TAEF2_PREVIEW_SIZE_BYTES},
                  "sha256": "${ImageModelCatalog.V5_TAEF2_PREVIEW_SHA256}"
                },
                {
                  "id": "img_upscaler_quicksrnet_large_4x_bf16",
                  "filename": "${ImageModelCatalog.V5_UPSCALER_QUICKSRNET_RELPATH}",
                  "role": "image_pack",
                  "pack": "image",
                  "size_bytes": ${ImageModelCatalog.V5_UPSCALER_QUICKSRNET_SIZE_BYTES},
                  "sha256": "${ImageModelCatalog.V5_UPSCALER_QUICKSRNET_SHA256}"
                }
              ]
            }
        """.trimIndent()

        val parsed = ModelCatalog.parseManifestJson(v5ManifestJson, fallbackHfRepoId = ModelCatalog.HF_V5_REPO_ID)
        assertEquals(3, parsed.size)

        val pack = ImageModelCatalog.defaultOfficialPack()
        val merged = ImageModelCatalog.resolveMergedArtifactsForPack(pack, parsed)
        val viaPackCatalog = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.IMAGE_GENERATION, parsed)
        val viaOnboarding = ModelCatalog.defaultBundleArtifacts(catalog = parsed, includeImagePack = true)
            .filter { it.role == ModelRole.IMAGE_PACK }

        for (list in listOf(merged, viaPackCatalog, viaOnboarding)) {
            assertEquals("Must resolve all 6/6 FLUX.2 image pack files", 6, list.size)
            val byName = list.associateBy { it.filename }
            assertEquals(ModelCatalog.HF_V5_REPO_ID, byName[ImageModelCatalog.FLUX2_VAE_FILENAME]?.hfRepoId)
            assertEquals(ModelCatalog.HF_V5_REPO_ID, byName[ImageModelCatalog.V5_TAEF2_PREVIEW_FILENAME]?.hfRepoId)
            assertEquals(ModelCatalog.HF_V5_REPO_ID, byName[ImageModelCatalog.V5_UPSCALER_QUICKSRNET_FILENAME]?.hfRepoId)
            assertEquals(ModelCatalog.HF_V4_LEGACY_REPO_ID, byName[ImageModelCatalog.FLUX2_DIT_FILENAME]?.hfRepoId)
            assertEquals(ModelCatalog.HF_V4_LEGACY_REPO_ID, byName[ImageModelCatalog.FLUX2_TE_FILENAME]?.hfRepoId)
            assertEquals(ModelCatalog.HF_V4_LEGACY_REPO_ID, byName[ImageModelCatalog.FLUX2_TOK_FILENAME]?.hfRepoId)
            assertTrue(list.all { ModelCatalog.isAllowedDownloadUrl(it.downloadUrl) && it.sha256.length == 64 })
        }
    }

    @Test
    fun v50CorePackFilenamesAndJobIdsCoverAll14ArtifactsIncludingArm2Dflash2() {
        val v50Names = HarmonyPackCatalog.V50_CORE_PACK.artifacts.flatMap { art ->
            buildList {
                add(ModelCatalog.sanitizeFilename(art.filename))
                if (art.companionFilename.isNotBlank()) add(ModelCatalog.sanitizeFilename(art.companionFilename))
            }
        }
        assertEquals(14, v50Names.size)
        assertTrue(ModelCatalog.V50_DFLASH2_FILENAME in v50Names)
        assertTrue(ModelCatalog.V50_LM_HEAD_COMPANION_FILENAME in v50Names)

        val assignedIds = HashSet<Int>()
        for (fname in v50Names) {
            assertTrue("corePackFilenames missing $fname", fname in ModelTransferJobService.corePackFilenames)
            val id = ModelTransferJobService.catalogJobIds[fname]
            assertNotNull("catalogJobIds missing $fname", id)
            assertTrue("Duplicate JobId for $fname", assignedIds.add(id!!))
        }
    }

    @Test
    fun resumableDownloadCatalogIncludesV50CorePackAndCompanionsOffline() {
        // Offline / pre-manifest catalog still resolves paused v5.0 Core .part downloads (incl. companion)
        val resumableCatalog = HarmonyPackCatalog.buildResumableDownloadCatalog(
            coreSpec = HarmonyPackCatalog.V50_CORE_PACK,
            catalog = ModelCatalog.defaultArtifacts,
        )
        val tmpDir = Files.createTempDirectory("harmony-v50-resume-").toFile()
        try {
            val pausedFiles = listOf(
                ModelCatalog.V50_TRUNK_FILENAME,
                ModelCatalog.V50_DFLASH2_FILENAME,
                ModelCatalog.V50_LM_HEAD_COMPANION_FILENAME,
            )
            for (fname in pausedFiles) {
                File(tmpDir, "$fname.part").writeBytes(ByteArray(128) { 0x42 })
            }
            val found = ModelRepository.scanPausedResumableDownloads(
                dirs = listOf(tmpDir),
                catalog = resumableCatalog,
                activeFilenames = emptySet(),
            )
            assertEquals(3, found.size)
            val byName = found.associateBy { it.filename }
            for (fname in pausedFiles) {
                val entry = byName[fname]
                assertNotNull("Paused entry missing for $fname", entry)
                val art = entry!!.artifact
                assertNotNull("Resolved artifact missing for paused v5.0 file $fname", art)
                assertEquals(ModelCatalog.HF_V5_REPO_ID, art!!.hfRepoId)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun manifestRedirectAllowlistAllowsHfCdnAndBlocksDowngradeSpoofAndSsrf() {
        // Real Hugging Face 307 / CDN redirect targets must pass (incl. verbatim live resolve-cache query)
        assertTrue(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://huggingface.co/api/resolve-cache/models/MidhatN/Harmony-v5/94a316646e509c1eacdfaefabb1ca871c3f1b272/manifest.json?%2FMidhatN%2FHarmony-v5%2Fresolve%2Fmain%2Fmanifest.json=&etag=%225ef7080ab1fd96f68a7b675fd5cabc0ac8884f0d%22",
            ),
        )
        assertTrue(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://cas-bridge.xethub.hf.co/xet-bridge-us/manifest.json",
            ),
        )
        assertTrue(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://cdn-lfs-us-1.hf.co/repos/MidhatN/Harmony-v5/manifest.json",
            ),
        )
        assertTrue(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://cdn-lfs.huggingface.co/repos/MidhatN/Harmony-v5/manifest.json",
            ),
        )
        assertTrue(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://hf-mirror.com/MidhatN/Harmony-v5/resolve/main/manifest.json",
            ),
        )

        // Unsafe / SSRF / cleartext / spoofed redirect targets must fail closed
        assertFalse(
            ModelRepository.isAllowedManifestRedirectUrl(
                "http://huggingface.co/MidhatN/Harmony-v5/resolve/main/manifest.json",
            ),
        )
        assertFalse(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://huggingface.co.evil.example/manifest.json",
            ),
        )
        assertFalse(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://huggingface.co./MidhatN/Harmony-v5/resolve/main/manifest.json",
            ),
        )
        assertFalse(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://evil.example/manifest.json",
            ),
        )
        assertFalse(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://127.0.0.1/manifest.json",
            ),
        )
        assertFalse(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://169.254.169.254/latest/meta-data/",
            ),
        )
        assertFalse(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://10.1.2.3/manifest.json",
            ),
        )
        assertFalse(
            ModelRepository.isAllowedManifestRedirectUrl(
                "https://user:pass@huggingface.co/manifest.json",
            ),
        )
    }

    @Test
    fun manifestFetcherFollowsHttp307RedirectChainTo200AndRejectsExcessiveHops() {
        val manifestBody = """
            {
              "schema": "harmony_v5_manifest_v2",
              "repository": "MidhatN/Harmony-v5",
              "files": [
                {
                  "id": "trunk_v50_202bpw",
                  "filename": "${ModelCatalog.V50_TRUNK_RELPATH}",
                  "role": "trunk",
                  "pack": "core",
                  "size_bytes": ${ModelCatalog.V50_TRUNK_SIZE_BYTES},
                  "sha256": "${ModelCatalog.V50_TRUNK_SHA256}"
                }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                try {
                    sock.soTimeout = 3_000
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                    val reqLine = reader.readLine().orEmpty()
                    while (true) {
                        val hdr = reader.readLine()
                        if (hdr.isNullOrEmpty()) break
                    }
                    val reqPath = reqLine.split(' ').getOrNull(1).orEmpty()
                    val out = sock.getOutputStream()
                    val responseBytes: ByteArray = when {
                        reqPath.startsWith("/MidhatN/Harmony-v5/resolve/main/manifest.json") ->
                            (
                                "HTTP/1.1 307 Temporary Redirect\r\n" +
                                    "Location: /api/resolve-cache/models/MidhatN/Harmony-v5/rev1/manifest.json?etag=test\r\n" +
                                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
                                ).toByteArray(Charsets.ISO_8859_1)
                        reqPath.startsWith("/api/resolve-cache/models/MidhatN/Harmony-v5/rev1/manifest.json") ->
                            (
                                "HTTP/1.1 302 Found\r\n" +
                                    "Location: /cdn/final/manifest.json\r\n" +
                                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
                                ).toByteArray(Charsets.ISO_8859_1)
                        reqPath.startsWith("/cdn/final/manifest.json") ->
                            (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/json\r\n" +
                                    "Content-Length: ${manifestBody.size}\r\nConnection: close\r\n\r\n"
                                ).toByteArray(Charsets.ISO_8859_1) + manifestBody
                        reqPath.startsWith("/loop") ->
                            (
                                "HTTP/1.1 307 Temporary Redirect\r\n" +
                                    "Location: /loop\r\n" +
                                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
                                ).toByteArray(Charsets.ISO_8859_1)
                        reqPath.startsWith("/unsafe-redirect") ->
                            (
                                "HTTP/1.1 307 Temporary Redirect\r\n" +
                                    "Location: https://evil.example/manifest.json\r\n" +
                                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
                                ).toByteArray(Charsets.ISO_8859_1)
                        else ->
                            "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(Charsets.ISO_8859_1)
                    }
                    out.write(responseBytes)
                    out.flush()
                } catch (_: Throwable) {
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val port = server.localPort
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

            val (code, body) = ModelRepository.fetchManifestBodyWithValidatedRedirects(
                client = client,
                initialUrl = "http://127.0.0.1:$port/MidhatN/Harmony-v5/resolve/main/manifest.json",
                allowLoopback = true,
            )
            assertEquals(200, code)
            assertNotNull(body)
            val parsed = ModelCatalog.parseManifestJson(body!!, fallbackHfRepoId = ModelCatalog.HF_V5_REPO_ID)
            assertEquals(1, parsed.size)
            assertEquals(ModelCatalog.V50_TRUNK_FILENAME, parsed[0].filename)
            assertEquals(ModelCatalog.HF_V5_REPO_ID, parsed[0].hfRepoId)

            val (loopCode, loopBody) = ModelRepository.fetchManifestBodyWithValidatedRedirects(
                client = client,
                initialUrl = "http://127.0.0.1:$port/loop",
                allowLoopback = true,
            )
            assertEquals(307, loopCode)
            assertNull(loopBody)

            val (unsafeCode, unsafeBody) = ModelRepository.fetchManifestBodyWithValidatedRedirects(
                client = client,
                initialUrl = "http://127.0.0.1:$port/unsafe-redirect",
                allowLoopback = true,
            )
            assertEquals(-1, unsafeCode)
            assertNull(unsafeBody)
        } finally {
            running.set(false)
            runCatching { server.close() }
            runCatching { serverThread.join(1_000) }
        }
    }

    @Test
    fun consumerUiStringsHaveZeroStalePurgedModelNames() {
        val enStrings = listOf(
            EnglishStrings.packCoreSubtitle,
            EnglishStrings.onboardingSubtitle,
            EnglishStrings.includedFastBoostChip,
            EnglishStrings.audioWorkflow.wfScanToPcDesc,
            EnglishStrings.studio.visualFirstToggleSubtitle,
        )
        val arStrings = listOf(
            ArabicStrings.packCoreSubtitle,
            ArabicStrings.onboardingSubtitle,
            ArabicStrings.includedFastBoostChip,
            ArabicStrings.audioWorkflow.wfScanToPcDesc,
            ArabicStrings.studio.visualFirstToggleSubtitle,
        )
        val bannedEn = listOf("Nuqta", "Supertonic", "Reflex", "YuNet", "BigScience", "RAIL-M", "Ming-Image")
        for (s in enStrings) {
            for (bad in bannedEn) {
                assertFalse("Stale '$bad' found in EN UI string: $s", s.contains(bad, ignoreCase = true))
            }
        }
        val bannedAr = listOf("نقطة", "سوبرتونيك", "Supertonic", "Reflex", "YuNet", "BigScience", "RAIL-M", "Ming-Image")
        for (s in arStrings) {
            for (bad in bannedAr) {
                assertFalse("Stale '$bad' found in AR UI string: $s", s.contains(bad, ignoreCase = true))
            }
        }
        assertTrue(EnglishStrings.packCoreSubtitle.contains("Waraqa Arabic/Uthmani OCR"))
        assertTrue(ArabicStrings.packCoreSubtitle.contains("ورقة"))
        assertTrue(EnglishStrings.onboardingSubtitle.contains("Waraqa Arabic/Uthmani OCR"))
        assertTrue(ArabicStrings.onboardingSubtitle.contains("ورقة"))

        // B7/B9: SearXNG invalid URL toast reflects https:// + local http://127.0.0.1:8888 (never Play-sensitive Termux copy)
        assertTrue(EnglishStrings.devSearxngInvalidToast.contains("https://"))
        assertTrue(EnglishStrings.devSearxngInvalidToast.contains("http://127.0.0.1:8888"))
        assertTrue(ArabicStrings.devSearxngInvalidToast.contains("https://"))
        assertTrue(ArabicStrings.devSearxngInvalidToast.contains("http://127.0.0.1:8888"))
        for (copy in listOf(
            EnglishStrings.devSearxngInvalidToast,
            ArabicStrings.devSearxngInvalidToast,
            EnglishStrings.searxngUrlHelper,
            ArabicStrings.searxngUrlHelper,
            EnglishStrings.webResearchToggleSubtitle,
            ArabicStrings.webResearchToggleSubtitle,
            EnglishStrings.advancedSearchProvidersSubtitle,
            ArabicStrings.advancedSearchProvidersSubtitle,
        )) {
            assertFalse("Play-neutral copy must not mention Termux: $copy", copy.contains("Termux", ignoreCase = true))
            assertFalse("Play-neutral copy must not mention F-Droid: $copy", copy.contains("F-Droid", ignoreCase = true))
        }

        // B10/B11: Arabic Models & Storage copy, localized manifest fallback notice, and concise /hifz EN subtitle
        assertTrue(ArabicStrings.packCoreSubtitle.contains("ورقة"))
        assertTrue(ArabicStrings.packCoreSubtitle.contains("Waraqa"))
        assertTrue(ArabicStrings.packVoiceSubtitle.contains("(\u200F\u2066Cohere"))
        assertTrue(ArabicStrings.disclosureNonAffiliation.contains("\u2066Hugging Face\u2069\u200F."))
        assertEquals("Live offline Quran recitation & Hifz check", SlashCommand.HIFZ.subtitle)
        val localizedAr307 = sanitizeManifestNotice("Manifest HTTP 307; using built-in catalog.", isArabic = true)
        assertFalse("Arabic manifest notice must not leak raw English: $localizedAr307", localizedAr307.contains("using built-in catalog"))
        assertTrue(localizedAr307.contains("HTTP 307"))
    }

    @Test
    fun searxngLocalLoopbackHtmlFallbackAndEnginePortProtection() {
        // 1. Safe local loopback SearXNG validation vs strict :engine (8080) & SSRF blocking
        assertTrue(WebResearchEngine.isSafeLocalLoopbackSearxngUrl("http://127.0.0.1:8888"))
        assertTrue(WebResearchEngine.isSafeLocalLoopbackSearxngUrl("http://localhost:8888"))
        assertFalse(WebResearchEngine.isSafeLocalLoopbackSearxngUrl("http://127.0.0.1:8080"))
        assertFalse(WebResearchEngine.isSafeLocalLoopbackSearxngUrl("http://localhost:8080"))
        assertFalse(WebResearchEngine.isSafeLocalLoopbackSearxngUrl("http://10.20.30.40:8888"))
        assertFalse(WebResearchEngine.isSafeLocalLoopbackSearxngUrl("http://169.254.169.254:8888"))
        assertFalse(WebResearchEngine.isSafeLocalLoopbackSearxngUrl("http://0.0.0.0:8888"))
        assertFalse(WebResearchEngine.isSafeLocalLoopbackSearxngUrl("http://127.0.0.1:8888", blockedEnginePort = 8888))

        // 2. Stock SearXNG HTML <article class="result"> parser (EN + AR + strict SSRF filter on results!)
        val stockSearxngHtml = """
            <html><body><div id="urls">
              <article class="result result-default category-general">
                <h3><a href="https://en.wikipedia.org/wiki/Snapdragon">Snapdragon <b>8 Elite</b></a></h3>
                <p class="content">Qualcomm flagship mobile SoC with Hexagon NPU.</p>
              </article>
              <article class="result result-default category-general">
                <h3><a href="http://127.0.0.1:8080/v1/models">Blocked Loopback Result</a></h3>
                <p class="content">Must never leak into sources.</p>
              </article>
              <article class="result result-default category-general">
                <h3><a href="https://ar.wikipedia.org/wiki/%D8%A7%D9%84%D8%B1%D9%8A%D8%A7%D8%B6">الرياض — ويكيبيديا</a></h3>
                <p class="content">عاصمة المملكة العربية السعودية وأكبر مدنها.</p>
              </article>
            </div></body></html>
        """.trimIndent()
        val htmlHits = WebResearchEngine.parseSearxngHtml(stockSearxngHtml, maxResults = 5)
        assertEquals(2, htmlHits.size)
        assertEquals("https://en.wikipedia.org/wiki/Snapdragon", htmlHits[0].url)
        assertEquals("Snapdragon 8 Elite", htmlHits[0].title)
        assertTrue(htmlHits[0].snippet.contains("Hexagon NPU"))
        assertEquals("https://ar.wikipedia.org/wiki/%D8%A7%D9%84%D8%B1%D9%8A%D8%A7%D8%B6", htmlHits[1].url)
        assertEquals("الرياض — ويكيبيديا", htmlHits[1].title)
        assertTrue(htmlHits[1].snippet.contains("المملكة العربية السعودية"))

        // 3. End-to-end loopback stock SearXNG stub: 403 on format=json -> automatic HTML fallback -> 200 parsed!
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val htmlBytes = stockSearxngHtml.toByteArray(Charsets.UTF_8)
        val srvThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                try {
                    sock.soTimeout = 3_000
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                    val reqLine = reader.readLine().orEmpty()
                    while (true) {
                        val hdr = reader.readLine()
                        if (hdr.isNullOrEmpty()) break
                    }
                    val reqPath = reqLine.split(' ').getOrNull(1).orEmpty()
                    val out = sock.getOutputStream()
                    if (reqPath.contains("format=json")) {
                        out.write(
                            "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(Charsets.ISO_8859_1),
                        )
                    } else {
                        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${htmlBytes.size}\r\nConnection: close\r\n\r\n"
                        out.write(headers.toByteArray(Charsets.ISO_8859_1))
                        out.write(htmlBytes)
                    }
                    out.flush()
                } catch (_: Throwable) {
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val localUrl = "http://127.0.0.1:${server.localPort}"
            kotlinx.coroutines.runBlocking {
                assertTrue(WebResearchEngine.probeLocalSearxngReachable(localUrl))
                val results = WebResearchEngine.searchSearxng(localUrl, "Snapdragon")
                assertEquals(2, results.size)
                assertEquals("https://en.wikipedia.org/wiki/Snapdragon", results[0].url)

                // Zero-config searchHybrid uses live local SearXNG automatically
                val outcome = WebResearchEngine.searchHybrid(
                    query = "Snapdragon",
                    provider = WebSearchProvider.AUTO,
                    customSearchEndpoint = "",
                    localSearxngUrl = localUrl,
                    ddgExecutor = { _, _, _ -> emptyList() },
                )
                assertEquals(WebResearchEngine.PROVIDER_SEARXNG, outcome.activeProvider)
                assertEquals(2, outcome.sources.size)
            }
        } finally {
            running.set(false)
            runCatching { server.close() }
            runCatching { srvThread.join(1_000) }
        }
    }

    @Test
    fun flux2SkipsLegacyMingPromptEnhancerAndPromptDraftingByDefault() {
        // Standard FLUX.2 prompt: even with mingPromptEnhanceSetting=true and NPU running, NEVER run Ming Figma-JSON!
        val flux2Default = resolveImagePromptDraftingPolicy(
            packId = "flux2_klein_4b",
            isLocalNpuRunning = true,
            isPhotoEdit = false,
            isMingRiggingRun = false,
            expectedArabicText = "",
            mingPromptEnhanceSetting = true,
        )
        assertFalse("FLUX.2 must skip prompt_architect drafting on normal prompts", flux2Default.includePromptDrafting)
        assertFalse("FLUX.2 must NEVER invoke legacy Ming Figma-JSON enhancer", flux2Default.enableMingPromptEnhance)

        // FLUX.2 with explicit Arabic sign typography: runs light drafting for clean surface, still ZERO Ming Figma-JSON!
        val flux2ArabicSign = resolveImagePromptDraftingPolicy(
            packId = "flux2_klein_4b",
            isLocalNpuRunning = true,
            isPhotoEdit = false,
            isMingRiggingRun = false,
            expectedArabicText = "أهلاً بكم",
            mingPromptEnhanceSetting = true,
        )
        assertTrue(flux2ArabicSign.includePromptDrafting)
        assertFalse(flux2ArabicSign.enableMingPromptEnhance)

        // FLUX.2 with 2D rigging mode: runs rigging prompt drafting, still ZERO Ming Figma-JSON!
        val flux2Rigging = resolveImagePromptDraftingPolicy(
            packId = "flux2_klein_4b",
            isLocalNpuRunning = true,
            isPhotoEdit = false,
            isMingRiggingRun = true,
            expectedArabicText = "",
            mingPromptEnhanceSetting = true,
        )
        assertTrue(flux2Rigging.includePromptDrafting)
        assertFalse(flux2Rigging.enableMingPromptEnhance)

        // Legacy Ming pack keeps Ming prompt enhancement when enabled and not photo edit
        val legacyMing = resolveImagePromptDraftingPolicy(
            packId = "ming_image_02_design",
            isLocalNpuRunning = true,
            isPhotoEdit = false,
            isMingRiggingRun = false,
            expectedArabicText = "",
            mingPromptEnhanceSetting = true,
        )
        assertTrue(legacyMing.includePromptDrafting)
        assertTrue(legacyMing.enableMingPromptEnhance)

        val legacyMingPhotoEdit = resolveImagePromptDraftingPolicy(
            packId = "ming_image_02_design",
            isLocalNpuRunning = true,
            isPhotoEdit = true,
            isMingRiggingRun = false,
            expectedArabicText = "",
            mingPromptEnhanceSetting = true,
        )
        assertTrue(legacyMingPhotoEdit.includePromptDrafting)
        assertFalse(legacyMingPhotoEdit.enableMingPromptEnhance)

        // Verify pipeline constructed with flux2Default has ZERO prompt_architect LLM stage before render_initial
        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 4,
            includePromptDrafting = flux2Default.includePromptDrafting,
            enableArabicTypographyHarmonizer = false,
            enableMingPromptEnhance = flux2Default.enableMingPromptEnhance,
            transparentRgba = false,
        )
        assertTrue(stages.none { it is AgentStage.LlmStage && it.stageId == "prompt_architect" })
        assertTrue(stages.first() is AgentStage.ImageT2iStage)
        assertEquals("render_initial", stages.first().stageId)
    }

    @Test
    fun flux2DefaultResolutionIs512AndPipelineBudgetIs240s() {
        assertEquals(512, DeviceMemoryTierPolicy.IMAGE_GEN_DEFAULT_BASE_RESOLUTION)
        assertEquals(512 to 512, ImageOrchestrator.dimensionsForAspectRatio("1:1"))
        assertEquals(672 to 384, ImageOrchestrator.dimensionsForAspectRatio("16:9"))
        assertEquals(576 to 416, ImageOrchestrator.dimensionsForAspectRatio("4:3"))

        val spec1x1 = Flux2InpaintCanvasPlanner.resolveTargetSpec(1024, 1024)
        assertEquals("1:1", spec1x1.aspectRatio)
        assertEquals(512, spec1x1.targetWidth)
        assertEquals(512, spec1x1.targetHeight)

        val spec4x3 = Flux2InpaintCanvasPlanner.resolveTargetSpec(1000, 750)
        assertEquals("4:3", spec4x3.aspectRatio)
        assertEquals(576, spec4x3.targetWidth)
        assertEquals(416, spec4x3.targetHeight)

        assertEquals(240_000L, HardwareLeaseScheduler.DEFAULT_IMAGE_PIPELINE_BUDGET_MS)
        assertEquals(240_000L, HardwareLeaseScheduler.recommendedImagePipelineBudgetMs(steps = 4))
        assertEquals(360_000L, HardwareLeaseScheduler.recommendedImagePipelineBudgetMs(steps = 8))
    }

    @Test
    fun dynamicBidiDirectionDetectsArabicWithLeadingPunctuationAndFallsBackCleanly() {
        assertTrue(containsFirstStrongRtl("مرحبا"))
        assertTrue(containsFirstStrongRtl("   123. (مرحباً بكم)"))
        assertTrue(containsFirstStrongRtl("«سورة الإخلاص»"))
        assertFalse(containsFirstStrongRtl("Hello مرحبا"))
        assertFalse(containsFirstStrongRtl("12345 !@#"))
        assertFalse(containsFirstStrongRtl(""))

        // Typing Arabic in English (LTR) UI immediately flips to LayoutDirection.Rtl
        assertEquals(LayoutDirection.Rtl, resolveDynamicInputLayoutDirection("مرحبا", LayoutDirection.Ltr))
        assertEquals(LayoutDirection.Rtl, resolveDynamicInputLayoutDirection("1. أهلاً", LayoutDirection.Ltr))
        // Typing English in Arabic (RTL) UI immediately flips to LayoutDirection.Ltr
        assertEquals(LayoutDirection.Ltr, resolveDynamicInputLayoutDirection("Hello world", LayoutDirection.Rtl))
        // Empty or neutral-only inputs inherit outer app UI layout direction
        assertEquals(LayoutDirection.Ltr, resolveDynamicInputLayoutDirection("", LayoutDirection.Ltr))
        assertEquals(LayoutDirection.Rtl, resolveDynamicInputLayoutDirection("", LayoutDirection.Rtl))
        assertEquals(LayoutDirection.Ltr, resolveDynamicInputLayoutDirection("12345", LayoutDirection.Ltr))
        assertEquals(LayoutDirection.Rtl, resolveDynamicInputLayoutDirection("١٢٣٤٥", LayoutDirection.Rtl))

        // Static wiring check across all key user-facing text input screens
        for (relPath in listOf(
            "app/src/main/java/com/harmony/qwen4/ui/ChatScreen.kt",
            "app/src/main/java/com/harmony/qwen4/ui/PocketAgentUxComponents.kt",
            "app/src/main/java/com/harmony/qwen4/ui/LiveBrowserCuaSheet.kt",
            "app/src/main/java/com/harmony/qwen4/ui/Flux2InpaintEditorSheet.kt",
            "app/src/main/java/com/harmony/qwen4/ui/ImageGenComponents.kt",
            "app/src/main/java/com/harmony/qwen4/ui/CreativeStudioSheet.kt",
            "app/src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt",
            "app/src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt",
        )) {
            val src = resolveRepoFile(relPath).readText(Charsets.UTF_8)
            assertTrue("$relPath must wire DynamicBidiInputScope", src.contains("DynamicBidiInputScope("))
        }
    }

    @Test
    fun followUpChipsLocalizeToArabicForArabicConversationInEnglishUi() {
        assertTrue(isArabicContent("مرحباً، إليك الشرح بالتفصيل."))
        assertTrue(isArabicContent("Kotlin هي لغة برمجة حديثة لتطوير تطبيقات أندرويد."))
        assertTrue(isArabicContent("```python\ndef add(a, b):\n    return a + b\n```\nهذه الدالة تجمع رقمين."))
        assertFalse(isArabicContent("What does مرحبا mean in English?"))
        assertFalse(isArabicContent("Here is a concise explanation in English."))
        assertFalse(isArabicContent(""))

        assertTrue(resolveFollowUpPreferArabic(isArabicUi = false, assistantContent = "إجابة عربية مفصلة", previousUserContent = "Hello"))
        assertTrue(resolveFollowUpPreferArabic(isArabicUi = false, assistantContent = "Short English reply", previousUserContent = "اشرح لي هذا المفهوم"))
        assertFalse(resolveFollowUpPreferArabic(isArabicUi = false, assistantContent = "Short English reply", previousUserContent = "Explain this concept"))
        assertTrue(resolveFollowUpPreferArabic(isArabicUi = true, assistantContent = "Short English reply", previousUserContent = "Explain this concept"))

        val expectedArabicMap = mapOf(
            "Translate any text" to "ترجم النص",
            "Tell me more" to "أخبرني المزيد",
            "Improve the design" to "حسّن التصميم",
            "Add dark mode" to "أضف الوضع الداكن",
            "Explain this code" to "اشرح هذا الكود",
            "Add error handling" to "أضف معالجة الأخطاء",
            "Make it shorter" to "اختصر الإجابة",
            "Explain simpler" to "اشرح ببساطة",
        )
        for ((en, ar) in expectedArabicMap) {
            assertEquals(en, EnglishStrings.localizeFollowUp(en, forceArabic = false))
            assertEquals(ar, EnglishStrings.localizeFollowUp(en, forceArabic = true))
            assertEquals(ar, ArabicStrings.localizeFollowUp(en, forceArabic = false))
        }
    }

    @Test
    fun quranHifzRendersAyahEndMarkerWithoutMutatingUthmaniWordRanges() {
        assertEquals("١", QuranWordSpanMapper.toArabicIndicDigits(1))
        assertEquals("٥", QuranWordSpanMapper.toArabicIndicDigits(5))
        assertEquals("٢٨٦", QuranWordSpanMapper.toArabicIndicDigits(286))
        assertEquals(" \u06DD\u0665", QuranWordSpanMapper.formatAyahEndMarker(5))
        assertEquals("", QuranWordSpanMapper.formatAyahEndMarker(0))

        val uthmani = "تَنزِيلَ الْعَزِيزِ الرَّحِيمِ"
        val origRanges = QuranWordSpanMapper.lexicalWordRanges(uthmani)
        assertEquals(3, origRanges.size)

        val goldColor = Color(0xFFD4AF37)
        val activeBg = Color(0x4010B981)
        val rendered = QuranWordSpanMapper.renderLiveRecitationAyah(
            uthmaniText = uthmani,
            tajweedSpans = emptyList(),
            theme = TajweedPaletteTheme.DARK,
            baseColor = Color(0xFFF8FAFC),
            activeWordIndex1Based = 2,
            completedUpToWord1Based = 1,
            mistakeWordIndices1Based = setOf(3),
            activeHighlightBg = activeBg,
            ayahNumber = 5,
            ayahMarkerColor = goldColor,
        )

        // Exact verbatim Uthmani prefix preserved + gold " ۝٥" appended strictly after word ranges
        assertTrue(rendered.text.startsWith(uthmani))
        assertEquals("$uthmani \u06DD\u0665", rendered.text)
        assertEquals(origRanges, QuranWordSpanMapper.lexicalWordRanges(rendered.text))

        val word2Range = origRanges[1]
        assertTrue(
            "Active word 2 highlight range must stay exact on uthmaniText",
            rendered.spanStyles.any {
                it.start == word2Range.first &&
                    it.end == word2Range.last + 1 &&
                    it.item.background == activeBg
            },
        )
        assertTrue(
            "End-of-ayah marker must be styled in gold strictly after uthmaniText",
            rendered.spanStyles.any {
                it.start == uthmani.length &&
                    it.end == rendered.text.length &&
                    it.item.color == goldColor
            },
        )
        // Without ayahNumber -> exact original Uthmani string with zero marker
        val withoutMarker = QuranWordSpanMapper.renderLiveRecitationAyah(
            uthmaniText = uthmani,
            tajweedSpans = emptyList(),
            theme = TajweedPaletteTheme.DARK,
            baseColor = Color(0xFFF8FAFC),
            activeWordIndex1Based = null,
        )
        assertEquals(uthmani, withoutMarker.text)
    }
}
