// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.LeaseRequirement
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.HarmonyImageNative
import com.harmony.qwen4.service.PcmChunkCallback
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Forensic Audit P0 Android Fixes (`#1703`) verification covering all 8 gaps:
 * - `GAP-A01`: Non-blocking `onAssistantTokenDelta` (`< 10 ms` return while slow TTS runs off-main)
 *   + immediate barge-in `abortTts(handle)` (`nativeTtsAbort` 11th export).
 * - `GAP-A02`: Adaptive `4..6T` (`6T` on 8-core SM8850) audio threads + `HardwareLeaseScheduler`
 *   non-evicting CPU voice telemetry (`LeaseRequirement.NONE`).
 * - `GAP-A03`: `lm_head_2bit_fwht128_v6b.q4sc` `recommended = true`, paired local resolution
 *   separate from Swift attention overlay, and `Q4_LM_HEAD_W2_PATH` env wiring.
 * - `GAP-A04`: `v3.0.0` defaults (`DEFAULT_TWO_PASS_PREFILL = true`, `K_SUPER = 2048`,
 *   `DEFAULT_DRAFT_TREE = true`, `Q4_GPU_PASS_B = "auto"`).
 * - `GAP-B03`: `HarmonyImageNative.nativeImageGenerateLayered` exact 10-arg JNI signature +
 *   `ImageModelCatalog.findAllInstalledOfficialPacks` discovers `MING_IMAGE_02_LAYER_PACK`.
 * - `GAP-B04`: Bundled verbatim `assets/licenses/AUDARAI_OPEN_LICENSE_1_0.txt` (`20,705 B`),
 *   `NOTICE` attribution, and exact pinned `SILMA` size (`186,738,368 B`) + SHA-256.
 * - `GAP-B06`: Exact `V5-A` manifest fallback SHA-256/size pins + legacy V4/V5-A -> V6-B migration.
 * - `GAP-A09`: `WaraqaNativeBridge.nativeSetUthmaniNormalize` exact JNI signature, safe fallback,
 *   and `WaraqaOcrSessionManager` propagation on init & live toggle.
 */
class ForensicAuditP0FixesUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromParent = File("..", relativePath)
        if (fromParent.exists()) return fromParent
        val fromApp = File("app", relativePath)
        if (fromApp.exists()) return fromApp
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun buildSyntheticQ4imgBytes(
        archId: Int = com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_ARCH_MING_IMAGE_02,
        compKind: Int = com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_COMP_DIT,
        licenseTag: String = "MIT",
    ): ByteArray {
        val header = ByteArray(com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_HEADER_BYTES)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, com.harmony.qwen4.models.HarmonyBinaryValidator.MAGIC_Q4IM)
        bb.putInt(4, com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_FMT_VERSION)
        bb.putInt(8, com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_HEADER_BYTES)
        bb.putInt(12, archId)
        bb.putInt(16, compKind)
        bb.putInt(20, com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_FLAG_COMMERCIAL_OK)
        val licBytes = licenseTag.toByteArray(Charsets.UTF_8)
        System.arraycopy(licBytes, 0, header, 208, minOf(licBytes.size, 32))
        return header
    }

    private fun buildSyntheticQ4auBytes(kindCode: Int, sampleRate: Int = 24_000): ByteArray {
        val out = ByteArray(128)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = 'Q'.code.toByte()
        out[1] = '4'.code.toByte()
        out[2] = 'A'.code.toByte()
        out[3] = 'U'.code.toByte()
        bb.putInt(4, 1)
        bb.putInt(8, kindCode)
        bb.putInt(12, 0)
        bb.putInt(16, 4)
        bb.putInt(20, sampleRate)
        bb.putInt(24, 0)
        bb.putInt(28, 1920)
        bb.putInt(32, 480)
        return out
    }

    @Test
    fun gapA01OnAssistantTokenDeltaIsNonBlockingAndBargeInCallsAbortTts() {
        val callerThreadName = Thread.currentThread().name
        val synthThreadNames = CopyOnWriteArrayList<String>()
        val synthStartedLatch = CountDownLatch(1)
        val abortedFlag = AtomicBoolean(false)
        val abortCalls = AtomicInteger(0)
        val abortedHandle = AtomicLong(0L)
        val synthFinishedLatch = CountDownLatch(1)

        val slowBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 42L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = 0f
            override fun vadReset(handle: Long) {}

            override fun synthesizePcm16Streaming(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
                callback: PcmChunkCallback,
            ): Int {
                synthThreadNames += Thread.currentThread().name
                synthStartedLatch.countDown()
                // Simulate a slow Audar-TTS CPU synthesis loop that polls abort_requested every 5 ms
                val deadline = System.nanoTime() + 1_500_000_000L
                while (!abortedFlag.get() && System.nanoTime() < deadline) {
                    Thread.sleep(5L)
                }
                if (!abortedFlag.get()) {
                    callback.onPcmChunk(ShortArray(320) { 100 }, outSampleRate, true)
                }
                synthFinishedLatch.countDown()
                return HarmonyAudioNative.RC_OK
            }

            override fun abortTts(handle: Long) {
                abortCalls.incrementAndGet()
                abortedHandle.set(handle)
                abortedFlag.set(true)
            }
        }

        val flushedCount = AtomicInteger(0)
        val sink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {
                flushedCount.incrementAndGet()
            }
            override fun release() {}
        }

        val bargeInCount = AtomicInteger(0)
        val session = FullDuplexVoiceSession(
            backend = slowBackend,
            playbackSink = sink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {
                    bargeInCount.incrementAndGet()
                }
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {}
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 42L },
        )

        try {
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
            val ep = session.beginAssistantTurn()

            val t0Ns = System.nanoTime()
            session.onAssistantTokenDelta(ep, "This long clause simulates a 1.5s neural Audar synthesis. ")
            val deltaElapsedMs = (System.nanoTime() - t0Ns) / 1_000_000L
            assertTrue(
                "onAssistantTokenDelta MUST return immediately (< 10 ms) without blocking Main thread, took ${deltaElapsedMs}ms",
                deltaElapsedMs < 10L,
            )

            // Wait for off-main worker to enter slow synthesis
            assertTrue("Off-main TTS worker must start synthesizing", synthStartedLatch.await(1_000L, TimeUnit.MILLISECONDS))
            assertTrue("TTS synthesis MUST run off the caller thread", synthThreadNames.none { it == callerThreadName })

            // Trigger manual barge-in -> MUST call backend.abortTts(42L) and abort slow synthesis well under 100 ms!
            val abortT0 = System.nanoTime()
            session.triggerManualInterruptOrSend()
            assertTrue("Aborted TTS loop must exit immediately", synthFinishedLatch.await(300L, TimeUnit.MILLISECONDS))
            val abortElapsedMs = (System.nanoTime() - abortT0) / 1_000_000L

            assertEquals("Barge-in must invoke backend.abortTts exactly once", 1, abortCalls.get())
            assertEquals("abortTts must receive active native handle", 42L, abortedHandle.get())
            assertEquals(1, bargeInCount.get())
            assertTrue("Playback sink must be flushed on barge-in", flushedCount.get() >= 1)
            assertTrue("Abort latency must stay tight, got ${abortElapsedMs}ms", abortElapsedMs < 250L)
            assertEquals(FullDuplexState.LISTENING, session.snapshot.value.state)
        } finally {
            session.stop()
        }

        // Verify nativeTtsAbort JNI export signature on HarmonyAudioNative (11 total exports)
        val mAbort = HarmonyAudioNative::class.java.getDeclaredMethod("nativeTtsAbort", Long::class.javaPrimitiveType)
        assertTrue(Modifier.isStatic(mAbort.modifiers) && Modifier.isNative(mAbort.modifiers))
        assertEquals(Void.TYPE, mAbort.returnType)
        assertEquals(11, HarmonyAudioNative.TOTAL_JNI_EXPORT_COUNT)
        // Safe host-JVM call must never throw
        HarmonyAudioNative.safeTtsAbort(42L)
    }

    @Test
    fun gapA02Adaptive6ThreadAudioAndNonEvictingLeaseTelemetry() {
        // SM8850 (8 cores) -> 6T, 6 cores -> 4T, 4 cores -> 4T, 12 cores -> 6T
        assertEquals(6, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(8))
        assertEquals(4, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(6))
        assertEquals(4, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(4))
        assertEquals(6, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(12))

        val audioDir = tempFolder.newFolder("audio_models_gap_a02")
        val scratchDir = tempFolder.newFolder("audio_scratch_gap_a02")
        File(audioDir, AudioModelCatalog.BYOM_AUDAR_CUSTOM_FILENAME).writeBytes(
            buildSyntheticQ4auBytes(AudioModelKind.AUDAR_TTS_NEUCODEC.headerCode),
        )

        val openedThreads = AtomicInteger(0)
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long {
                openedThreads.set(nThreads)
                return 99L
            }
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
        }

        val orchestrator = OfflineAudioOrchestrator(
            audioModelsDir = audioDir,
            scratchDir = scratchDir,
            backend = fakeBackend,
            nThreads = OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(8),
        )
        assertEquals(6, orchestrator.configuredThreads)
        assertEquals(99L, orchestrator.getOrOpenSessionHandle())
        assertEquals(6, openedThreads.get())

        val activeLease = HardwareLeaseScheduler.cpuVoiceLeaseSnapshot.value
        assertTrue("CPU voice lease telemetry must report active", activeLease.active)
        assertEquals(6, activeLease.threads)
        assertEquals("Voice lease MUST remain LeaseRequirement.NONE (zero Qwen4 NPU eviction)", LeaseRequirement.NONE, activeLease.leaseRequirement)

        orchestrator.releaseNativeSession()
        val releasedLease = HardwareLeaseScheduler.cpuVoiceLeaseSnapshot.value
        assertFalse("Releasing audio session must clear active CPU voice lease", releasedLease.active)
        assertEquals(0, releasedLease.threads)
    }

    @Test
    fun gapA03LmHeadW2RecommendedPairedResolutionAndEnvWiring() {
        val lmHeadArt = ModelCatalog.defaultArtifacts.firstOrNull {
            it.filename == ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME
        }
        assertNotNull("lm_head_2bit_fwht128_v6b.q4sc must exist in default catalog", lmHeadArt)
        assertTrue("W2_LMHEAD overlay MUST be recommended = true for V6-B", lmHeadArt!!.recommended)
        assertEquals(127_636_480L, lmHeadArt.sizeBytes)
        assertEquals("84a40e6fc0cd45d52bab0be6addab50aa8275ffff79d81ac6070abd8a8c1a136", lmHeadArt.sha256)
        assertEquals(lmHeadArt, ModelCatalog.resolveLmHeadW2OverlayForTrunk(ModelCatalog.V6B_TRUNK_FILENAME, ModelCatalog.defaultArtifacts))
        assertNull(ModelCatalog.resolveLmHeadW2OverlayForTrunk(ModelCatalog.V4_TRUNK_FILENAME, ModelCatalog.defaultArtifacts))
        assertEquals(
            ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME,
            ModelCatalog.resolveOverlayForTrunk(ModelCatalog.V6B_TRUNK_FILENAME, ModelCatalog.defaultArtifacts)?.filename,
        )

        val dir = tempFolder.newFolder("v6b_lmhead_wiring")
        val trunkFile = File(dir, ModelCatalog.V6B_TRUNK_FILENAME).apply { writeBytes(ByteArray(16)) }
        val lmHeadFile = File(dir, ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME).apply { writeBytes(ByteArray(32)) }
        val lmHeadJson = File(dir, "${ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME}.json")
        val swiftFile = File(dir, ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME).apply { writeBytes(ByteArray(32)) }
        val swiftJson = File(dir, "${ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME}.json").apply { writeText("""{"tensors":[]}""") }

        // Even when only lm_head is present (without Swift overlay), overlay stays null and lmHeadW2Overlay resolves cleanly!
        val pairedLmOnly = ModelRepository.resolvePairedLocalArtifacts(
            files = listOf(
                LocalModelFile(trunkFile, ModelRole.TRUNK, 16L, false),
                LocalModelFile(lmHeadFile, ModelRole.OVERLAY, 32L, false),
            ),
        )
        assertNull("lm_head must NEVER be conflated into Swift denseOverlayPath", pairedLmOnly.overlay)
        assertEquals(lmHeadFile, pairedLmOnly.lmHeadW2Overlay?.file)

        // When both Swift and lm_head are installed, each resolves to its dedicated slot!
        val pairedBoth = ModelRepository.resolvePairedLocalArtifacts(
            files = listOf(
                LocalModelFile(trunkFile, ModelRole.TRUNK, 16L, false),
                LocalModelFile(swiftFile, ModelRole.OVERLAY, 32L, false),
                LocalModelFile(lmHeadFile, ModelRole.OVERLAY, 32L, false),
            ),
        )
        assertEquals(swiftFile, pairedBoth.overlay?.file)
        assertEquals(lmHeadFile, pairedBoth.lmHeadW2Overlay?.file)

        // Missing companion .json -> fail-closed unset of Q4_LM_HEAD_W2_PATH
        val cfg = HarmonyEngineService.StartConfig(
            modelPath = trunkFile.absolutePath,
            engramPath = "",
            tokenizerPath = "/tmp/tokenizer.q4t",
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 32_768,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
            denseOverlayPath = swiftFile.absolutePath,
            lmHeadW2Path = lmHeadFile.absolutePath,
        )
        val planMissingCompanion = HarmonyEngineService.buildV11EnvPlan(cfg, memTotalMb = 15_872L)
        assertNull(planMissingCompanion[HarmonyEngineService.ENV_LM_HEAD_W2_PATH])
        assertEquals(swiftFile.absolutePath, planMissingCompanion[HarmonyEngineService.ENV_DENSE_OVERLAY])

        // Present companion .json -> Q4_LM_HEAD_W2_PATH populated cleanly!
        lmHeadJson.writeText("""{"tensors":[]}""")
        assertTrue(swiftJson.isFile)
        val planReady = HarmonyEngineService.buildV11EnvPlan(cfg, memTotalMb = 15_872L)
        assertEquals(lmHeadFile.absolutePath, planReady[HarmonyEngineService.ENV_LM_HEAD_W2_PATH])
    }

    @Test
    fun gapA04V300SpeedupDefaultsEnabledOutOfTheBox() {
        assertTrue(HarmonyPreferences.DEFAULT_TWO_PASS_PREFILL)
        assertEquals(2048, HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER)
        assertTrue(HarmonyPreferences.DEFAULT_DRAFT_TREE)
        assertEquals(512, HarmonyPreferences.clampTwoPassKSuper(512))
        assertEquals(1024, HarmonyPreferences.clampTwoPassKSuper(1024))
        assertEquals(2048, HarmonyPreferences.clampTwoPassKSuper(2048))
        assertEquals(2048, HarmonyPreferences.clampTwoPassKSuper(999))

        val reqJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "Hello")),
                reasoningEffort = "low",
            ),
        )
        assertTrue("draft_tree MUST default to true in v3.0.0", reqJson.getBoolean("draft_tree"))

        val defaultCfg = HarmonyEngineService.StartConfig(
            modelPath = "/tmp/v6b.q4rm",
            engramPath = "",
            tokenizerPath = "/tmp/tokenizer.q4t",
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 32_768,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
        )
        val defaultPlan = HarmonyEngineService.buildV11EnvPlan(defaultCfg, memTotalMb = 15_872L)
        assertEquals("two-pass", defaultPlan[HarmonyEngineService.ENV_PREFILL_MODE])
        assertEquals("2048", defaultPlan[HarmonyEngineService.ENV_K_SUPER])
        assertEquals("auto", defaultPlan[HarmonyEngineService.ENV_GPU_PASS_B])

        val gpuDisabledPlan = HarmonyEngineService.buildV11EnvPlan(
            defaultCfg.copy(prefillGpuShare = 0),
            memTotalMb = 15_872L,
        )
        assertEquals("0", gpuDisabledPlan[HarmonyEngineService.ENV_GPU_PASS_B])
    }

    @Test
    fun gapB03LayeredImageJniBindingAndCatalogDiscovery() {
        val mLayered = HarmonyImageNative::class.java.getDeclaredMethod(
            "nativeImageGenerateLayered",
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            String::class.java,
            HarmonyImageNative.ImageProgressCallback::class.java,
        )
        assertTrue(Modifier.isStatic(mLayered.modifiers) && Modifier.isNative(mLayered.modifiers))
        assertEquals(Int::class.javaPrimitiveType, mLayered.returnType)

        // Safe wrapper returns RC_NOT_LOADED cleanly on host JVM without crashing
        assertEquals(
            HarmonyImageNative.RC_NOT_LOADED,
            HarmonyImageNative.safeImageGenerateLayered("logo", "", 512, 512, 8, 42L, 4, true, "/tmp/out.png", null),
        )

        // findAllInstalledOfficialPacks MUST discover Ming-Image-0.2-Design-Layer when installed
        val imgDir = tempFolder.newFolder("img_layer_discovery")
        val layerPack = ImageModelCatalog.MING_IMAGE_02_LAYER_PACK
        File(imgDir, layerPack.ditFilename).writeBytes(
            buildSyntheticQ4imgBytes(
                archId = com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_ARCH_MING_IMAGE_02,
                compKind = com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_COMP_DIT,
                licenseTag = "MIT",
            ),
        )
        File(imgDir, layerPack.teFilename).writeBytes(
            buildSyntheticQ4imgBytes(
                archId = com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_ARCH_MING_BAILING_TE,
                compKind = com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_COMP_TE,
                licenseTag = "MIT",
            ),
        )
        File(imgDir, layerPack.vaeFilename).writeBytes(
            buildSyntheticQ4imgBytes(
                archId = com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_ARCH_VAE_QWEN_WAN,
                compKind = com.harmony.qwen4.models.HarmonyBinaryValidator.Q4IMG_COMP_VAE,
                licenseTag = "Apache-2.0",
            ),
        )

        val installed = ImageModelCatalog.findAllInstalledOfficialPacks(imgDir)
        assertTrue(
            "Ming-Image-0.2-Design-Layer must be discovered by findAllInstalledOfficialPacks()",
            installed.any { it.packId == layerPack.id },
        )
    }

    @Test
    fun gapB04AudarLicenseAssetNoticeAndExactSilmaPin() {
        val licenseAsset = resolveRepoFile("app/src/main/assets/licenses/AUDARAI_OPEN_LICENSE_1_0.txt")
        assertTrue("Full AudarAI Open License v1.0 must be bundled in APK assets", licenseAsset.isFile)
        assertEquals(20_705L, licenseAsset.length())
        val licenseText = licenseAsset.readText(Charsets.UTF_8)
        assertTrue(licenseText.contains("AudarAI Open License"))

        val noticeFile = resolveRepoFile("NOTICE")
        val noticeText = noticeFile.readText(Charsets.UTF_8)
        assertTrue("NOTICE must reference bundled AUDARAI_OPEN_LICENSE_1_0.txt", noticeText.contains("AUDARAI_OPEN_LICENSE_1_0.txt"))
        assertTrue("NOTICE must cite pinned SILMA SHA-256", noticeText.contains("ab2b7ca20c1c9f87be7bc93207c020681da60b7f9ab040974967cfbd1430879a"))

        assertEquals(186_738_368L, AudioModelCatalog.SILMA_TTS_V1_VOCOS_PACK.sizeBytes)
        assertEquals(
            "ab2b7ca20c1c9f87be7bc93207c020681da60b7f9ab040974967cfbd1430879a",
            AudioModelCatalog.SILMA_TTS_V1_VOCOS_PACK.expectedSha256,
        )
    }

    @Test
    fun gapB06V5aFallbackPinsAndLegacyMigrationToV6b() {
        val v5Trunk = ModelCatalog.defaultArtifacts.first { it.filename == ModelCatalog.V5A_TRUNK_FILENAME }
        assertEquals(12_168_454_144L, v5Trunk.sizeBytes)
        assertEquals("5aaeb1299e89eca57b4537d9789237ab33acf9e2293c5c57d77b31c021891b78", v5Trunk.sha256)

        val v5Dflash = ModelCatalog.defaultArtifacts.first { it.filename == ModelCatalog.V5A_DFLASH2_FILENAME }
        assertEquals(275_714_048L, v5Dflash.sizeBytes)
        assertEquals("99adf805c12945775cf376a589a4c587dddbff50035f04d429432af01ec32566", v5Dflash.sha256)

        val v5Swift = ModelCatalog.defaultArtifacts.first { it.filename == ModelCatalog.V5A_OVERLAY_FILENAME }
        assertEquals(784_688_768L, v5Swift.sizeBytes)
        assertEquals("2a6dcc46880e7e3a9d8e8900664ca45ae50eb737016bd365020abb133d854615", v5Swift.sha256)
        assertEquals(116_584L, v5Swift.companionSizeBytes)
        assertEquals("4ea760e4ef98f01778e5295e25188ff01385b69c1eee381b382a161a10a052de", v5Swift.companionSha256)

        val dir = tempFolder.newFolder("mig_v6b")
        val fV5 = LocalModelFile(File(dir, ModelCatalog.V5A_TRUNK_FILENAME), ModelRole.TRUNK, 1024L, false)
        val mig = ModelCatalog.evaluateV4Migration(listOf(fV5), ModelCatalog.defaultArtifacts)
        assertTrue(mig.showBanner)
        assertTrue(mig.v5aLiveDownloadable)
        assertEquals(ModelGeneration.V6B, ModelCatalog.detectGeneration(mig.v5aArtifact!!.filename))
        assertEquals(ModelCatalog.V6B_TRUNK_FILENAME, mig.v5aArtifact?.filename)
    }

    @Test
    fun gapA09WaraqaUthmaniNormalizeJniAndSessionPropagation() {
        val mSetUthmani = WaraqaNativeBridge::class.java.getDeclaredMethod(
            "nativeSetUthmaniNormalize",
            Long::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mSetUthmani.modifiers) && Modifier.isNative(mSetUthmani.modifiers))
        assertEquals(Void.TYPE, mSetUthmani.returnType)

        // Safe wrapper degrades cleanly on host JVM
        assertFalse(WaraqaNativeBridge.safeSetUthmaniNormalize(123L, true))
        assertFalse(HarmonyPreferences.DEFAULT_OCR_UTHMANI_NORMALIZE)

        // Session manager persists toggle before init, applies it upon handle creation, and updates live handle!
        val appliedEvents = mutableListOf<Pair<Long, Boolean>>()
        val fakeOcrBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 77L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String =
                """{"text":"السلام عليكم","lines":[{"text":"السلام عليكم","conf":0.99,"box":[0,0,10,10]}],"elapsed_ms":12.0,"backend":"arm64_i8mm"}"""
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String =
                """{"text":"السلام عليكم","lines":[],"elapsed_ms":5.0,"backend":"arm64_i8mm"}"""
            override fun setUthmaniNormalize(handle: Long, enable: Boolean): Boolean {
                appliedEvents += (handle to enable)
                return true
            }
            override fun destroy(handle: Long) {}
        }

        val mgr = WaraqaOcrSessionManager(backend = fakeOcrBackend)
        assertFalse(mgr.isUthmaniNormalizeEnabled)
        assertTrue(mgr.setUthmaniNormalize(true))
        assertTrue(mgr.isUthmaniNormalizeEnabled)
        assertTrue("No handle created yet so native setter has not been called", appliedEvents.isEmpty())

        val pageRes = mgr.recognizePageRgba(
            modelPath = "/tmp/waraqa_v1_q8.q4ocr",
            rgbaBytes = ByteArray(16),
            width = 2,
            height = 2,
        )
        assertTrue(pageRes.isSuccess)
        assertEquals(listOf(77L to true), appliedEvents)

        // Toggling live on an active handle calls nativeSetUthmaniNormalize immediately
        assertTrue(mgr.setUthmaniNormalize(false))
        assertEquals(listOf(77L to true, 77L to false), appliedEvents)
        mgr.close()
    }

    @Test
    fun directive1707AllInOneBuiltInDayOneSuiteIncludesAllModalitiesAndExcludesLegacyOverrides() {
        val bundle = ModelCatalog.defaultBundleArtifacts()
        val names = bundle.map { it.filename }.toSet()

        // All 14 built-in Day-1 All-In-One files MUST be included automatically
        val expectedBuiltIn = setOf(
            // Brain (7)
            ModelCatalog.V6B_TRUNK_FILENAME,
            ModelCatalog.TOKENIZER_FILENAME,
            ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME,
            ModelCatalog.V6B_DFLASH2_FILENAME,
            ModelCatalog.ENGRAM_Q4_FILENAME,
            ModelCatalog.VISION_FILENAME,
            ModelCatalog.REFLEX_QWEN35_FILENAME,
            // Full-Duplex Bilingual Voice (2)
            ModelCatalog.AUDIO_COHERE_NANO_FILENAME,
            ModelCatalog.AUDIO_AUDAR_TTS_Q8_FILENAME,
            // Image Generation & Editing Studio (4)
            ModelCatalog.IMG_MING_DIT_FILENAME,
            ModelCatalog.IMG_MING_TE_FILENAME,
            ModelCatalog.IMG_WAN_VAE_FILENAME,
            ModelCatalog.IMG_MING_TOKENIZER_FILENAME,
            // Arabic OCR Pro (1 + bundled APK Waraqa v1)
            ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME,
        )
        assertEquals(14, bundle.size)
        assertEquals(expectedBuiltIn, names)
        assertTrue(bundle.all { it.sha256.length == 64 && it.sizeBytes > 0L })

        // Legacy & optional overrides remain tucked out of the primary Day-1 bundle
        assertFalse(ModelCatalog.V5A_TRUNK_FILENAME in names)
        assertFalse(ModelCatalog.V4_TRUNK_FILENAME in names)
        assertFalse(ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME in names)
        assertFalse(ModelCatalog.V6B_DFLASH2_FITQ_T4_FILENAME in names)
        assertFalse(ModelCatalog.ENGRAM_I8_FILENAME in names)
        assertFalse(AudioModelCatalog.SILMA_TTS_V1_VOCOS_PACK.recommended)
        assertTrue(HarmonyPreferences.DEFAULT_NEURAL_VOICE_TTS_ENABLED)
        assertTrue(com.harmony.qwen4.ui.HarmonyUiState().onboardingIncludeImagePack)
        assertTrue(com.harmony.qwen4.ui.HarmonyUiState().neuralVoiceTtsEnabled)

        // Role typing & mergeBuiltInDayOneDefaults resilience against older minimal manifests
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", ModelCatalog.AUDIO_COHERE_NANO_FILENAME))
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", ModelCatalog.AUDIO_AUDAR_TTS_Q8_FILENAME))
        assertEquals(ModelRole.IMAGE_PACK, ModelRole.fromWire("", ModelCatalog.IMG_MING_TOKENIZER_FILENAME))

        val minimalManifest = ModelCatalog.defaultArtifacts.take(2)
        val merged = ModelCatalog.mergeBuiltInDayOneDefaults(minimalManifest)
        val mergedBundle = ModelCatalog.defaultBundleArtifacts(catalog = merged)
        assertEquals(expectedBuiltIn, mergedBundle.map { it.filename }.toSet())
    }
}
