// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ui.HarmonyViewModel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class V400CatalogAndComplianceUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun le32Bytes(magic: Int, extraBytes: Int = 28): ByteArray {
        val out = ByteArray(4 + extraBytes)
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(0, magic)
        return out
    }

    @Test
    fun allV400CatalogUrlsPointExclusivelyToHarmonyV4WithZeroLegacyRepoUrls() {
        assertEquals("MidhatN/Harmony-v4", ModelCatalog.HF_REPO_ID)
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4/resolve/main/", ModelCatalog.HF_BASE_URL)
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4/resolve/main/manifest.json", ModelCatalog.MANIFEST_URL)
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4/resolve/main/manifests/SHA256SUMS.json", ModelCatalog.SHA256SUMS_URL)

        val allPackArtifacts = HarmonyPackCatalog.USER_VISIBLE_PACKS.flatMap { pack ->
            HarmonyPackCatalog.resolvePackArtifacts(pack.id)
        }
        val combined = (ModelCatalog.defaultArtifacts + allPackArtifacts).distinctBy { it.filename }
        assertEquals("Expected exact 28 primary catalog artifacts (13 Core + 9 Voice/AV/Tilawa + 6 Image, plus 1 .q4sc.json companion = 29 files)", 28, combined.size)
        assertTrue("HarmonyPackCatalog.CORE_PACK must be 100% live downloadable", HarmonyPackCatalog.CORE_PACK.isLiveDownloadable)

        val trunk = combined.firstOrNull { it.filename == "Qwen4-35B-A3B-Harmony-V41-2.02bpw-srow180.q4rm" }
        assertNotNull("Expected live v4.1 2.02 bpw s_row-180 trunk in MidhatN/Harmony-v4 catalog", trunk)
        assertEquals(9_683_927_040L, trunk!!.sizeBytes)
        assertEquals("b47cce1a99540b466700001396a8f04a9cad02eecd5c49ecd2a8454003d5c764", trunk.sha256)

        val drafter = combined.firstOrNull { it.filename == "oceanz_dflash2_v41_gu64.q4d" }
        assertNotNull("Expected live v4.1 OceanZ GU64 DFlash2 drafter in MidhatN/Harmony-v4 catalog", drafter)
        assertEquals(275_714_048L, drafter!!.sizeBytes)
        assertEquals("a783a778cdd03400963f01e26417c84f2876486be606f7f33406d4d1820e0a30", drafter.sha256)

        val lmHead = combined.firstOrNull { it.filename == "lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc" }
        assertNotNull("Expected live v4.1 canonical W2 LM-head sidecar in MidhatN/Harmony-v4 catalog", lmHead)
        assertEquals(127_636_480L, lmHead!!.sizeBytes)
        assertEquals("967cd3ec124868f0e72122d2e697959b95558d981146866b893b91edb5d520b8", lmHead.sha256)
        assertEquals(1_152L, lmHead.companionArtifact?.sizeBytes)
        assertEquals("1cb810fff4a424095407478e54912a0c5cbd9ed0401ac955e8c1d3df1fcbd848", lmHead.companionArtifact?.sha256)

        val expertPerm = combined.firstOrNull { it.filename == "expert_perm_bpw20_srow180.q4ep" }
        assertNotNull("Expected live v4.1 .q4ep sidecar in MidhatN/Harmony-v4 catalog", expertPerm)
        assertEquals(81_984L, expertPerm!!.sizeBytes)
        assertEquals("2a350380f9e95e88ea07d206316853c023bafc4865a903d71b0a5db6452ee070", expertPerm.sha256)

        val expertFreq = combined.firstOrNull { it.filename == "expert_freq_bpw20_srow180.q4p" }
        assertNotNull("Expected live v4.1 .q4p sidecar in MidhatN/Harmony-v4 catalog", expertFreq)
        assertEquals(123_136L, expertFreq!!.sizeBytes)
        assertEquals("1e0b767e8731c27affa8c49a40ec62cc52c50b23831f16d7bb61d1e34daca306", expertFreq.sha256)

        val aceGsp = combined.firstOrNull { it.filename == "q4ac_v7_gsp.bin" }
        assertNotNull("Expected live v4.1 q4ac_v7_gsp.bin in MidhatN/Harmony-v4 catalog", aceGsp)
        assertEquals(20_736L, aceGsp!!.sizeBytes)
        assertEquals("4de25983f9978b960b3ef49cf3f93680f4a65d8bc9eaa45ebed11eff2ef37672", aceGsp.sha256)

        val frspec = combined.firstOrNull { it.filename == "frspec_vocab_perm_65536.q4vp" }
        assertNotNull("Expected live 424/424 Uthmani FR-Spec .q4vp in MidhatN/Harmony-v4 catalog", frspec)
        assertEquals(1_986_624L, frspec!!.sizeBytes)
        assertEquals("a2369e7830c09116c8481cee3cb9bcc7e81cb34dfddb4d71569a2beaeaf8e338", frspec.sha256)

        val warmseed = combined.firstOrNull { it.filename == "ple_warmseed_226k.bin" }
        assertNotNull("Expected live CRC32-fixed Q4WS warmseed in MidhatN/Harmony-v4 catalog", warmseed)
        assertEquals(906_816L, warmseed!!.sizeBytes)
        assertEquals("17d64ae01cf2a011221f764f6c562e4f35f79ea0b823991db9201d50e3bbb331", warmseed.sha256)

        val hex64 = Regex("^[0-9a-f]{64}$")
        for (art in combined) {
            assertTrue(
                "Catalog artifact MUST use official allowlisted Harmony-v5 or Harmony-v4 URL: ${art.downloadUrl}",
                art.downloadUrl.startsWith("https://huggingface.co/MidhatN/Harmony-v5/resolve/main/") ||
                    art.downloadUrl.startsWith("https://huggingface.co/MidhatN/Harmony-v4/resolve/main/"),
            )
            assertTrue(
                "Catalog artifact downloadUrl must pass ModelCatalog.isAllowedDownloadUrl: ${art.downloadUrl}",
                ModelCatalog.isAllowedDownloadUrl(art.downloadUrl),
            )
            assertFalse(
                "Catalog artifact MUST NEVER reference legacy Qwen4-35B-A3B-HexagonV81 repo: ${art.downloadUrl}",
                art.downloadUrl.contains("Qwen4-35B-A3B-HexagonV81"),
            )
            assertTrue("Expected positive byte size for ${art.filename}", art.sizeBytes > 0L)
            assertTrue("Expected 64-hex SHA-256 for ${art.filename}", hex64.matches(art.sha256))
            art.companionArtifact?.let { comp ->
                assertTrue(
                    "Companion MUST use official allowlisted Harmony-v5 or Harmony-v4 URL: ${comp.downloadUrl}",
                    comp.downloadUrl.startsWith("https://huggingface.co/MidhatN/Harmony-v5/resolve/main/") ||
                        comp.downloadUrl.startsWith("https://huggingface.co/MidhatN/Harmony-v4/resolve/main/"),
                )
                assertTrue("Companion size must be positive: ${comp.filename}", comp.sizeBytes > 0L)
                assertTrue("Companion SHA-256 must be 64-hex: ${comp.filename}", hex64.matches(comp.sha256))
            }
        }

        // Verify BuildConfig HF_BASE_URL in app/build.gradle.kts
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("https://huggingface.co/MidhatN/Harmony-v5/resolve/main/"))
        assertFalse(gradle.contains("Qwen4-35B-A3B-HexagonV81"))
    }

    @Test
    fun parseManifestJsonSupportsHarmonyV4Sha256SumsObjectFormat() {
        val sha256SumsJson = """
            {
              "schema": "harmony_v4_sha256sums_v1",
              "repo": "MidhatN/Harmony-v4",
              "files": {
                "core/engram_page4k_q4.q4e2": {
                  "bytes": 10570530816,
                  "sha256": "7926b93a8ccf9d64a3ef31b3ee267b645a1dd3e8d3d8a71597b378cc5dd9fd38"
                },
                "core/expert_perm_v7.q4ep": {
                  "pack": "core",
                  "bytes": 81984,
                  "sha256": "92e401b72629d5b1ec48e77a168d41308919f34b97fdd59194785e03dc4b92d0"
                },
                "core/hqur_v1.q4qr": {
                  "size": 321532,
                  "sha256": "035ffbbcb29868a53572f36710c57ae895e885fbbb21f9076b31ed3300260dfd"
                },
                "voice/smart_turn_v32_i8.q4st": {
                  "size": 8289280,
                  "sha256": "2f000ecd8adcd964efd01f54f4a73b99f721f2f43922803ebaf9c716260fed0d"
                },
                "image/flux2_klein_4b_dit_photo_mixed_svd.q4img": {
                  "size": 2892984320,
                  "sha256": "3f51b93c6dd4b7804f012456bd10e28bbda1b95e9c98732728630a49d11742c4"
                },
                "image/flux2_klein_4b_dit_photo_mixed_svd.q4img.json": {
                  "size": 145917,
                  "sha256": "c7bd64a9fbc43091f58e29729a661b8a9194f88d738b5dce511161039f7c9144"
                }
              }
            }
        """.trimIndent()

        val parsed = ModelCatalog.parseManifestJson(sha256SumsJson)
        assertEquals(5, parsed.size)
        val q4ep = parsed.firstOrNull { it.filename == "expert_perm_v7.q4ep" }
        assertNotNull("Remote .q4ep sidecar MUST be preserved by parseManifestJson (#198 P1-3)", q4ep)
        assertEquals(ModelRole.PROFILE, q4ep!!.role)
        val hqur = parsed.firstOrNull { it.filename == "hqur_v1.q4qr" }
        assertNotNull(hqur)
        assertEquals(ModelRole.QURAN_DB, hqur!!.role)
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4/resolve/main/core/hqur_v1.q4qr", hqur.downloadUrl)

        val st = parsed.firstOrNull { it.filename == "smart_turn_v32_i8.q4st" }
        assertNotNull(st)
        assertEquals(ModelRole.AUDIO_PACK, st!!.role)
        assertEquals("https://huggingface.co/MidhatN/Harmony-v4/resolve/main/voice/smart_turn_v32_i8.q4st", st.downloadUrl)

        val dit = parsed.firstOrNull { it.filename == "flux2_klein_4b_dit_photo_mixed_svd.q4img" }
        assertNotNull(dit)
        assertEquals(ModelRole.IMAGE_PACK, dit!!.role)
        assertEquals("flux2_klein_4b_dit_photo_mixed_svd.q4img.json", dit.companionArtifact?.filename)
        assertEquals(
            "https://huggingface.co/MidhatN/Harmony-v4/resolve/main/image/flux2_klein_4b_dit_photo_mixed_svd.q4img.json",
            dit.companionArtifact?.downloadUrl,
        )
    }

    @Test
    fun failClosedMagicValidatorsEnforceAllV400ContainerFormatsAndRejectElf() {
        val elf = le32Bytes(HarmonyBinaryValidator.MAGIC_ELF)
        val badMagic = le32Bytes(0xDEADBEEF.toInt())

        // Q4OCR (.q4ocr — Harmony v5.0 pure-C11 Waraqa Turath single OCR container; Nuqta Q4VO purged)
        val q4ocrHeader = ("Q4OCR001" + "\u0000".repeat(24)).toByteArray(Charsets.US_ASCII)
        assertTrue(HarmonyBinaryValidator.validateBytes(q4ocrHeader, "waraqa_turath_h96_q8.q4ocr", ModelRole.OCR_PACK).valid)
        assertFalse(HarmonyBinaryValidator.validateBytes(badMagic, "waraqa_turath_h96_q8.q4ocr", ModelRole.OCR_PACK).valid)
        assertTrue(HarmonyBinaryValidator.validateBytes(elf, "waraqa_turath_h96_q8.q4ocr", ModelRole.OCR_PACK).isBlockedEngineBinary)
        assertTrue(ModelRepository.validateSafImportBytes(q4ocrHeader, "waraqa_turath_h96_q8.q4ocr").valid)
        assertFalse(HarmonyBinaryValidator.validateBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_Q4VO), "nuqta.q4vo", ModelRole.OCR_PACK).valid)

        // HQUR (.q4qr)
        assertTrue(HarmonyBinaryValidator.validateBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_HQUR), "hqur_v1.q4qr", ModelRole.QURAN_DB).valid)
        assertFalse(HarmonyBinaryValidator.validateBytes(badMagic, "hqur_v1.q4qr", ModelRole.QURAN_DB).valid)
        assertTrue(HarmonyBinaryValidator.validateBytes(elf, "hqur_v1.q4qr", ModelRole.QURAN_DB).isBlockedEngineBinary)
        assertTrue(ModelRepository.validateSafImportBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_HQUR), "hqur_v1.q4qr").valid)

        // Q4WS (ple_warmseed_226k.bin)
        assertTrue(HarmonyBinaryValidator.validateBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_Q4WS), "ple_warmseed_226k.bin", ModelRole.WARMSEED).valid)
        assertFalse(HarmonyBinaryValidator.validateBytes(badMagic, "ple_warmseed_226k.bin", ModelRole.WARMSEED).valid)
        assertTrue(HarmonyBinaryValidator.validateBytes(elf, "ple_warmseed_226k.bin", ModelRole.WARMSEED).isBlockedEngineBinary)
        assertTrue(ModelRepository.validateSafImportBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_Q4WS), "ple_warmseed_226k.bin").valid)

        // Q4VP (.q4vp)
        assertTrue(HarmonyBinaryValidator.validateBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_Q4VP), "frspec_vocab_perm_65536.q4vp", ModelRole.PROFILE).valid)
        assertFalse(HarmonyBinaryValidator.validateBytes(badMagic, "frspec_vocab_perm_65536.q4vp", ModelRole.PROFILE).valid)
        assertTrue(ModelRepository.validateSafImportBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_Q4VP), "frspec_vocab_perm_65536.q4vp").valid)

        // Q4ST (.q4st)
        assertTrue(HarmonyBinaryValidator.validateBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_Q4ST), "smart_turn_v32_i8.q4st", ModelRole.AUDIO_PACK).valid)
        assertFalse(HarmonyBinaryValidator.validateBytes(badMagic, "smart_turn_v32_i8.q4st", ModelRole.AUDIO_PACK).valid)
        assertTrue(ModelRepository.validateSafImportBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_Q4ST), "smart_turn_v32_i8.q4st").valid)
        assertTrue(HarmonyViewModel.isAudioPackFilename("smart_turn_v32_i8.q4st"))
        assertTrue(HarmonyViewModel.isAudioPackFilename("supertonic3_q8.q4aud"))
        assertTrue(HarmonyViewModel.isAudioPackFilename("cohere_2b_uniform_q4_decq8.q4aud"))
    }

    @Test
    fun harmonyV8CoreArtifactsResolveAndWireEnvVarsCleanly() {
        val dir = tempFolder.newFolder("v8_core_env")
        val trunk = File(dir, "Qwen4-35B-A3B-Harmony-V8_fitq2.q4rm").apply { writeBytes(ByteArray(32)) }
        val tok = File(dir, ModelCatalog.TOKENIZER_FILENAME).apply { writeBytes(ByteArray(16)) }
        val engram = File(dir, ModelCatalog.ENGRAM_Q4_FILENAME).apply { writeBytes(ByteArray(32)) }
        val quran = File(dir, ModelCatalog.V8_QURAN_DB_FILENAME).apply { writeBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_HQUR)) }
        val warmseed = File(dir, ModelCatalog.V8_PLE_WARMSEED_FILENAME).apply { writeBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_Q4WS)) }
        val vocab = File(dir, ModelCatalog.V8_FRSPEC_VOCAB_FILENAME).apply { writeBytes(le32Bytes(HarmonyBinaryValidator.MAGIC_Q4VP)) }

        val scanned = ModelRepository.scanLocalModelFiles(dir)
        assertTrue(scanned.any { it.role == ModelRole.QURAN_DB && it.file.name == quran.name })
        assertTrue(scanned.any { it.role == ModelRole.WARMSEED && it.file.name == warmseed.name })
        assertTrue(scanned.any { it.role == ModelRole.PROFILE && it.file.name == vocab.name })

        val paired = ModelRepository.resolvePairedLocalArtifacts(scanned)
        assertEquals(ModelGeneration.V8, paired.trunkGeneration)
        assertEquals(quran.absolutePath, paired.quranDb?.file?.absolutePath)
        assertEquals(warmseed.absolutePath, paired.warmseed?.file?.absolutePath)
        assertEquals(vocab.absolutePath, paired.frspecVocab?.file?.absolutePath)

        val cfg = HarmonyEngineService.StartConfig(
            modelPath = trunk.absolutePath,
            engramPath = engram.absolutePath,
            tokenizerPath = tok.absolutePath,
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 32_768,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
            quranDbPath = quran.absolutePath,
            engramWarmseedPath = warmseed.absolutePath,
            frspecVocabPath = vocab.absolutePath,
        )
        val env = HarmonyEngineService.buildV11EnvPlan(cfg, memTotalMb = 16_384L)
        assertEquals(quran.absolutePath, env[HarmonyEngineService.ENV_QURAN_DB])
        assertEquals(warmseed.absolutePath, env[HarmonyEngineService.ENV_ENGRAM_WARMSEED])
        assertEquals(vocab.absolutePath, env[HarmonyEngineService.ENV_FRSPEC_VOCAB])
    }

    @Test
    fun noticeBundledBigScienceRailMLicenseAndEngineVersionV400AreComplete() {
        val notice = resolveRepoFile("NOTICE").readText(Charsets.UTF_8)
        for (required in listOf(
            "MidhatN/Harmony-v5",
            "MidhatN/Harmony-v4",
            "36deff031bc65f950c41e49f4f0c4ae97432efce",
            "Qwen4-35B-A3B",
            "Qwen/Qwen3-4B",
            "FLUX.2-klein-4B",
            "CohereLabs/cohere-transcribe-2.0",
            "pipecat-ai/smart-turn-v3",
            "BSD 2-Clause",
            "metrika-labs/FaceDetector-small",
            "FLUX.2-small-decoder",
            "yazinsai/tilawa",
            "tanzil.net",
            "CC BY 3.0",
            "ieasybooks/poetry-kitab",
            "MIT License",
        )) {
            assertTrue("NOTICE must cover '$required'", notice.contains(required))
        }
        assertFalse("NOTICE must not reference purged Supertone/supertonic-3", notice.contains("Supertone/supertonic-3"))
        assertFalse("NOTICE must not reference purged BIGSCIENCE_OPEN_RAIL_M.txt", notice.contains("BIGSCIENCE_OPEN_RAIL_M.txt"))
        assertFalse("NOTICE must not point official hub at legacy Qwen4-35B-A3B-HexagonV81", notice.contains("Qwen4-35B-A3B-HexagonV81"))

        val railmExists = File("src/main/assets/licenses/BIGSCIENCE_OPEN_RAIL_M.txt").exists() ||
            File("app/src/main/assets/licenses/BIGSCIENCE_OPEN_RAIL_M.txt").exists()
        assertFalse("OpenRAIL-M BIGSCIENCE_OPEN_RAIL_M.txt must be purged from APK assets in Harmony v5.0", railmExists)

        val evRoot = resolveRepoFile("ENGINE_VERSION.json").readText(Charsets.UTF_8)
        val evAsset = resolveAppFile("src/main/assets/ENGINE_VERSION.json").readText(Charsets.UTF_8)
        assertEquals("ENGINE_VERSION.json and assets/ENGINE_VERSION.json must be byte-identical", evRoot, evAsset)
        val ev = JSONObject(evRoot)
        assertEquals("v5.0.0", ev.getString("engine_release_tag"))
        assertEquals("36deff031bc65f950c41e49f4f0c4ae97432efce", ev.getString("engine_commit"))
        assertEquals("https://huggingface.co/MidhatN/Harmony-v5", ev.getString("model_hub"))
    }
}
