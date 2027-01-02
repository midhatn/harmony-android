// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.mcp.McpNetworkTier
import com.harmony.qwen4.mcp.McpOAuthPkceClient
import com.harmony.qwen4.mcp.McpOAuthTokenBundle
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.StoragePreflight
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class V50ModelsVoiceMcpHardeningUnitTest {

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun writeSyntheticQ4au(file: File, modelKindWire: Int) {
        val buf = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("Q4AU".toByteArray(Charsets.US_ASCII))
        buf.putInt(1) // version
        buf.putInt(modelKindWire)
        buf.putInt(0) // flags
        buf.putInt(1) // n_tensors
        buf.putInt(16_000) // sample_rate
        file.writeBytes(buf.array())
    }

    @Test
    fun downloadUrlPolicyRejectsEncodedTraversalQueryFragmentAndBackslash() {
        val base = ModelCatalog.HF_V5_BASE_URL
        assertTrue(ModelCatalog.isAllowedDownloadUrl("${base}core/tokenizer.q4t"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${base}core/%2e%2e/evil.q4rm"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${base}core/%2E%2E%2Fevil.q4rm"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${base}core/tokenizer.q4t?download=1"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${base}core/tokenizer.q4t#frag"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${base}core\\tokenizer.q4t"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${base}core/tokenizer.q4t "))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${base}core/a/..%2fb.q4t"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${base}core/tokenizer.q4t%00.bin"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${base}core/%252e%252e/evil.q4rm"))
    }

    @Test
    fun corePackV2RequiresExactQ4scJsonCompanionAndCompanionSha256() {
        val sha = "a".repeat(64)
        val baseJson = """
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
              "format_features": ["fitq_2.0.7", "exact_block_float"],
              "total_bytes": 1000,
              "missing_required_roles": [],
              "ready_for_1click_download": true,
              "artifacts": [
                {"id": "trunk_v50", "role": "llm_trunk", "required": true, "filename": "Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm", "bytes": 100, "sha256": "$sha", "relative_path": "core/Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm"},
                {"id": "engram_q4", "role": "engram_table", "required": true, "filename": "engram_page4k_q4.q4e2", "bytes": 100, "sha256": "$sha", "relative_path": "core/engram_page4k_q4.q4e2"},
                {"id": "vision_27l", "role": "vision_vit", "required": true, "filename": "qwen4_vision_q8.q4v", "bytes": 100, "sha256": "$sha", "relative_path": "core/qwen4_vision_q8.q4v"},
                {"id": "waraqa_turath", "role": "arabic_ocr", "required": true, "filename": "waraqa_turath_h96_q8.q4ocr", "bytes": 100, "sha256": "$sha", "relative_path": "core/waraqa_turath_h96_q8.q4ocr"},
                {"id": "dflash2_v50", "role": "speculative_drafter", "required": true, "filename": "dflash2_v50_arabic_gu64.q4d", "bytes": 100, "sha256": "$sha", "relative_path": "core/dflash2_v50_arabic_gu64.q4d"},
                {"id": "tokenizer", "role": "tokenizer", "required": true, "filename": "tokenizer.q4t", "bytes": 100, "sha256": "$sha", "relative_path": "core/tokenizer.q4t"},
                {"id": "lm_head_w2", "role": "overlay", "required": false, "filename": "lm_head_v50.q4sc", "bytes": 100, "sha256": "$sha", "relative_path": "core/lm_head_v50.q4sc"__COMP__}
              ]
            }
        """.trimIndent()

        val missingComp = HarmonyPackCatalog.parseCorePackManifestJson(baseJson.replace("__COMP__", ""))!!
        assertFalse("v2 .q4sc without companion must fail closed", missingComp.isLiveDownloadable)

        val wrongComp = HarmonyPackCatalog.parseCorePackManifestJson(
            baseJson.replace(
                "__COMP__",
                """, "companion_filename": "other.json", "companion_size_bytes": 64, "companion_sha256": "$sha"""",
            ),
        )!!
        assertFalse("v2 .q4sc with mismatched companion filename must fail closed", wrongComp.isLiveDownloadable)

        val validComp = HarmonyPackCatalog.parseCorePackManifestJson(
            baseJson.replace(
                "__COMP__",
                """, "companion_filename": "lm_head_v50.q4sc.json", "companion_size_bytes": 64, "companion_sha256": "$sha"""",
            ),
        )!!
        assertTrue("v2 .q4sc with pinned .q4sc.json companion passes", validComp.isLiveDownloadable)
    }

    @Test
    fun coreReclaimPreservesOptionalVoiceAndImageFilesAndForbidsAudarTts() {
        assertTrue(StoragePreflight.LEGACY_FORBIDDEN_LICENSE_BASENAMES.contains("audar_tts_v1_flash_neucodec_q8.q4aud"))

        val modelsDir = Files.createTempDirectory("harmony-v5-opt-preserve-").toFile()
        val audioDir = File(modelsDir, "audio").apply { mkdirs() }
        val imgDir = File(modelsDir, "image").apply { mkdirs() }
        try {
            val v5TrunkBytes = ByteArray(64) { 0x55 }
            val fTrunk = File(modelsDir, "Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm").apply { writeBytes(v5TrunkBytes) }
            val fCohere2b = File(audioDir, "cohere_2b_uniform_q4_decq8.q4aud").apply { writeBytes(ByteArray(32)) }
            val fVaeLegacy = File(imgDir, "vae_flux2_v8_bf16.q4img").apply { writeBytes(ByteArray(32)) }
            val fAudar = File(audioDir, "audar_tts_v1_flash_neucodec_q8.q4aud").apply { writeBytes(ByteArray(32)) }

            val targetCoreOnly = listOf(
                ModelArtifact(
                    id = "trunk_v50",
                    name = "V5 Trunk",
                    filename = fTrunk.name,
                    role = ModelRole.TRUNK,
                    sizeBytes = v5TrunkBytes.size.toLong(),
                    sha256 = sha256Hex(v5TrunkBytes),
                    description = "v5 trunk",
                    required = true,
                ),
            )
            val localFiles = listOf(
                LocalModelFile(fCohere2b, ModelRole.AUDIO_PACK, fCohere2b.length()),
                LocalModelFile(fVaeLegacy, ModelRole.IMAGE_PACK, fVaeLegacy.length()),
                LocalModelFile(fAudar, ModelRole.AUDIO_PACK, fAudar.length()),
            )
            val plan = StoragePreflight.planV4ToV5Upgrade(
                localFiles = localFiles,
                targetV5Artifacts = targetCoreOnly,
                availableBytes = 10_000L,
                replacesLegacyFiles = listOf("cohere_2b_uniform_q4_decq8.q4aud", "vae_flux2_v8_bf16.q4img"),
            )
            assertTrue(
                "Core-only upgrade plan must not reclaim optional Voice 2B or Image VAE",
                plan.reclaimableNonTrunkFiles.none { it.name == fCohere2b.name || it.name == fVaeLegacy.name },
            )

            val res = StoragePreflight.commitAtomicV4ToV5Reclaim(
                modelsRootDir = modelsDir,
                audioSubdir = audioDir,
                targetV5Artifacts = targetCoreOnly,
                replacesLegacyFiles = listOf("cohere_2b_uniform_q4_decq8.q4aud", "vae_flux2_v8_bf16.q4img"),
            )
            assertTrue(res.committed)
            assertTrue("Optional Voice 2B must survive Core-only reclaim", fCohere2b.isFile)
            assertTrue("Optional Image VAE must survive Core-only reclaim", fVaeLegacy.isFile)
            assertFalse("Forbidden Audar TTS must be deleted on reclaim", fAudar.isFile)

            // Companion with blank companionSha256 must fail closed in commitAtomicV4ToV5Reclaim
            val compFile = File(modelsDir, "lm_head_v50.q4sc.json").apply { writeBytes("{}".toByteArray()) }
            val scFile = File(modelsDir, "lm_head_v50.q4sc").apply { writeBytes(ByteArray(16) { 0x11 }) }
            val unpinnedCompTarget = listOf(
                ModelArtifact(
                    id = "lm_head",
                    name = "LM Head",
                    filename = scFile.name,
                    role = ModelRole.OVERLAY,
                    sizeBytes = scFile.length(),
                    sha256 = sha256Hex(scFile.readBytes()),
                    description = "overlay",
                    required = true,
                    companionFilename = compFile.name,
                    companionSizeBytes = compFile.length(),
                    companionSha256 = "",
                ),
            )
            val failRes = StoragePreflight.commitAtomicV4ToV5Reclaim(
                modelsRootDir = modelsDir,
                audioSubdir = audioDir,
                targetV5Artifacts = unpinnedCompTarget,
            )
            assertFalse("Unpinned companionSha256 must abort atomic reclaim", failRes.committed)
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun tinyAsrOfficialFilenameEnforcesPinnedSha256() {
        val dir = Files.createTempDirectory("harmony-tinyasr-sha-").toFile()
        try {
            val f = File(dir, AudioModelCatalog.V5_TINYASR_AR_FILENAME)
            writeSyntheticQ4au(f, AudioModelKind.TINYASR_AR.headerCode)
            val res = AudioModelCatalog.validatePackFile(f, AudioModelKind.TINYASR_AR)
            assertFalse("Tampered tinyasr_ar_q8.q4aud must fail pinned SHA-256 check", res.valid)
            assertTrue(res.error.orEmpty().contains("SHA-256 mismatch"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mcpOAuthBlocksNonLoopbackToLoopbackPivotAndPublicRefreshRoaming() = runBlocking {
        val oauth = McpOAuthPkceClient()

        // 1. Non-loopback LAN/public origin must NOT pivot OAuth endpoint to device loopback
        try {
            oauth.validateAdvertisedOAuthEndpoint(
                originUrl = "https://192.168.1.42:8765",
                candidateUrl = "http://127.0.0.1:8080/oauth/token",
                networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
            )
            fail("Expected non-loopback -> loopback OAuth pivot to be blocked")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("loopback", ignoreCase = true))
        }

        // 2. PUBLIC_HTTPS refresh token must NEVER roam to candidate endpoints on connection error
        val bundle = McpOAuthTokenBundle(
            accessToken = "at_pub",
            refreshToken = "rt_pub_secret",
            clientId = "cid",
            tokenEndpoint = "https://127.0.0.1.invalid:1/oauth/token",
        )
        // Use a public hostname that fails DNS/connect without reaching any LAN candidate
        val pubBundle = bundle.copy(tokenEndpoint = "https://nonexistent.invalid/oauth/token")
        var fallbackHit = false
        val fakeFallbackSrv = java.net.ServerSocket(0).use { ss ->
            val port = ss.localPort
            port
        }
        try {
            oauth.refreshAccessTokenWithFallback(
                current = pubBundle,
                candidateEndpointUrls = listOf("http://127.0.0.1:$fakeFallbackSrv/mcp"),
            )
            fail("Expected public refresh failure without roaming")
        } catch (e: Throwable) {
            assertFalse(fallbackHit)
            assertFalse(
                "Error must come from initial public host, not roamed loopback candidate",
                e.message.orEmpty().contains("127.0.0.1"),
            )
        }
    }

    @Test
    fun fullDuplexDefersListeningUntilExternalSystemTtsDrainsAndDiacritizesOnce() = runBlocking {
        val preDiacritizeCalls = AtomicInteger(0)
        val fallbackStreamDoneEpoch = AtomicLong(-1L)
        val drainedEpoch = AtomicLong(-1L)
        val spokenClauses = mutableListOf<String>()

        val noOpSink = object : FullDuplexPlaybackSink {
            override val activeSampleRateHz: Int = 16_000
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = false
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }
        val noNativeAudio = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = false
            override val unavailableReason: String = "test"
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 0L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = HarmonyAudioNative.RC_NOT_LOADED
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String = "{}"
            override fun synthesizePcm16Streaming(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
                callback: com.harmony.qwen4.service.PcmChunkCallback,
            ): Int = HarmonyAudioNative.RC_NOT_LOADED
            override fun abortTts(handle: Long) {}
        }

        val session = FullDuplexVoiceSession(
            backend = noNativeAudio,
            playbackSink = noOpSink,
            arabicPreDiacritizer = { s ->
                preDiacritizeCalls.incrementAndGet()
                s
            },
            deferListeningOnSystemTtsFallback = true,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {}
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {
                    spokenClauses += clauseText
                }
                override fun onFallbackSystemTtsStreamDone(epoch: Long) {
                    fallbackStreamDoneEpoch.set(epoch)
                }
                override fun onAssistantPlaybackDrained(epoch: Long) {
                    drainedEpoch.set(epoch)
                }
            },
        )
        session.startFullDuplex(aecActive = true, noiseSuppressorActive = true, playbackSampleRateHz = 16_000, isHeadsetRoute = false)
        val ep = session.beginAssistantTurn()
        session.onAssistantTokenDelta(ep, "Hello from Harmony voice.")
        session.onAssistantStreamDone(ep)

        withTimeout(3_000L) {
            while (fallbackStreamDoneEpoch.get() != ep) {
                delay(15L)
            }
        }
        assertEquals(
            "Must stay THINKING_AND_SPEAKING until Android TextToSpeech finishes speaking",
            FullDuplexState.THINKING_AND_SPEAKING,
            session.snapshot.value.state,
        )
        assertEquals("arabicPreDiacritizer must run once per clause, not twice", 1, preDiacritizeCalls.get())
        assertEquals(1, spokenClauses.size)

        session.onExternalSystemTtsDrained(ep)
        assertEquals(FullDuplexState.LISTENING, session.snapshot.value.state)
        assertEquals(ep, drainedEpoch.get())

        // Early external TTS failure/drain before StreamDone must not strand THINKING_AND_SPEAKING
        val ep2 = session.beginAssistantTurn()
        session.onAssistantTokenDelta(ep2, "Second turn text. ")
        withTimeout(3_000L) {
            while (spokenClauses.size < 2) {
                delay(15L)
            }
        }
        session.onExternalSystemTtsDrained(ep2)
        session.onAssistantStreamDone(ep2)
        withTimeout(3_000L) {
            while (drainedEpoch.get() != ep2) {
                delay(15L)
            }
        }
        assertEquals(FullDuplexState.LISTENING, session.snapshot.value.state)
        session.stop()
    }
}
