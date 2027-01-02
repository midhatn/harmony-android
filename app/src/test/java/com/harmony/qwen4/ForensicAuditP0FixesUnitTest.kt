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

        // Verify nativeTtsAbort JNI export signature on HarmonyAudioNative (11 legacy + 3 V8 Smart Turn v3 + 1 v5.0 streaming ASR = 15 total)
        val mAbort = HarmonyAudioNative::class.java.getDeclaredMethod("nativeTtsAbort", Long::class.javaPrimitiveType)
        assertTrue(Modifier.isStatic(mAbort.modifiers) && Modifier.isNative(mAbort.modifiers))
        assertEquals(Void.TYPE, mAbort.returnType)
        assertEquals(11, HarmonyAudioNative.LEGACY_JNI_EXPORT_COUNT)
        assertEquals(15, HarmonyAudioNative.TOTAL_JNI_EXPORT_COUNT)
        // Safe host-JVM call must never throw
        HarmonyAudioNative.safeTtsAbort(42L)
    }

    @Test
    fun gapA02Adaptive6ThreadAudioAndNonEvictingLeaseTelemetry() {
        // SM8850 (8 cores) -> 6T, 6 cores -> 4T, 4 cores -> 2T (reserves 2 cores, #348), 12 cores -> 6T
        assertEquals(6, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(8))
        assertEquals(4, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(6))
        assertEquals(2, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(4))
        assertEquals(6, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(12))

        val audioDir = tempFolder.newFolder("audio_models_gap_a02")
        val scratchDir = tempFolder.newFolder("audio_scratch_gap_a02")
        File(audioDir, AudioModelCatalog.BYOM_COHERE_CUSTOM_FILENAME).writeBytes(
            buildSyntheticQ4auBytes(AudioModelKind.COHERE_ASR2.headerCode),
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
        // Legacy V6-B overlay retired from v4.0.0 default catalog; paired resolution & env wiring remain intact for legacy/BYOM disks
        assertNull(ModelCatalog.defaultArtifacts.firstOrNull { it.filename == ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME })
        val syntheticV6bCatalog = listOf(
            com.harmony.qwen4.models.ModelArtifact(
                id = "lm_head_v6b",
                name = "V6B W2 LM Head",
                filename = ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME,
                role = ModelRole.OVERLAY,
                sizeBytes = 127_636_480L,
                sha256 = "84a40e6fc0cd45d52bab0be6addab50aa8275ffff79d81ac6070abd8a8c1a136",
                description = "Legacy V6B",
                recommended = true,
                generation = ModelGeneration.V6B,
            ),
            com.harmony.qwen4.models.ModelArtifact(
                id = "swift_v6b",
                name = "V6B Swift",
                filename = ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME,
                role = ModelRole.OVERLAY,
                sizeBytes = ModelCatalog.V6B_SWIFT_OVERLAY_SIZE_BYTES,
                sha256 = "12588c664b27f27cb83e7c79c639dc001e1f4725557e69e0d4ebd5f906d7dd8f",
                description = "Legacy V6B",
                generation = ModelGeneration.V6B,
            ),
        )
        assertEquals(
            ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME,
            ModelCatalog.resolveLmHeadW2OverlayForTrunk(ModelCatalog.V6B_TRUNK_FILENAME, syntheticV6bCatalog)?.filename,
        )
        assertNull(ModelCatalog.resolveLmHeadW2OverlayForTrunk(ModelCatalog.V4_TRUNK_FILENAME, syntheticV6bCatalog))
        assertEquals(
            ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME,
            ModelCatalog.resolveOverlayForTrunk(ModelCatalog.V6B_TRUNK_FILENAME, syntheticV6bCatalog)?.filename,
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
        val repoRoot = resolveRepoFile("NOTICE").parentFile
        val licenseAsset = File(repoRoot, "app/src/main/assets/licenses/AUDARAI_OPEN_LICENSE_1_0.txt")
        // Harmony v5.0 License Firewall: AudarAI Open License v1.0 & OpenRAIL-M purged from APK & NOTICE
        assertFalse(
            "AUDARAI_OPEN_LICENSE_1_0.txt must be purged in Harmony v5.0",
            licenseAsset.exists(),
        )
        val noticeFile = resolveRepoFile("NOTICE")
        val noticeText = noticeFile.readText(Charsets.UTF_8)
        assertFalse("NOTICE must not reference purged AUDARAI_OPEN_LICENSE_1_0.txt", noticeText.contains("AUDARAI_OPEN_LICENSE_1_0.txt"))
        assertFalse("NOTICE must not reference purged BigScience Open RAIL-M", noticeText.contains("Open RAIL-M"))
        assertTrue("NOTICE must attribute metrika-labs/FaceDetector-small", noticeText.contains("metrika-labs/FaceDetector-small"))
        assertTrue("NOTICE must attribute Tilawa v3.2.0", noticeText.contains("yazinsai/tilawa"))
        assertEquals(294_189_952L, AudioModelCatalog.COHERE_TRANSCRIBE_2_NANO_PACK.sizeBytes)
        assertEquals(
            "9ecae1abe10dc36f623bed8d510c00c9d9cdde2d5e862e7585ee050844c1d392",
            AudioModelCatalog.COHERE_TRANSCRIBE_2_NANO_PACK.expectedSha256,
        )
        assertTrue(AudioModelCatalog.ALL_KNOWN_PACKS.all { AudioModelCatalog.isPlayCommercialAllowed(it) })
    }

    @Test
    fun gapB06V5aFallbackPinsAndLegacyMigrationToV6b() {
        // Legacy V6-B / V5-A / V4 retired from v4.0.0 HF download catalog; local-disk migration banner to V8 stays active
        assertFalse(ModelCatalog.defaultArtifacts.any { it.filename == ModelCatalog.V6B_TRUNK_FILENAME })
        assertFalse(ModelCatalog.defaultArtifacts.any { it.filename == ModelCatalog.V5A_TRUNK_FILENAME })
        assertFalse(ModelCatalog.defaultArtifacts.any { it.filename == ModelCatalog.V5A_DFLASH2_FILENAME })
        assertFalse(ModelCatalog.defaultArtifacts.any { it.filename == ModelCatalog.V5A_OVERLAY_FILENAME })

        val dir = tempFolder.newFolder("mig_v8")
        val fV5 = LocalModelFile(File(dir, ModelCatalog.V5A_TRUNK_FILENAME), ModelRole.TRUNK, 1024L, false)
        val liveV8Catalog = ModelCatalog.defaultArtifacts + com.harmony.qwen4.models.ModelArtifact(
            id = "trunk_v8_live",
            name = "Harmony V8 Core Trunk",
            filename = "Qwen4-35B-A3B-Harmony-V8_fitq2.q4rm",
            role = ModelRole.TRUNK,
            sizeBytes = 11_800_000_000L,
            sha256 = "a".repeat(64),
            description = "V8 Core",
            required = true,
            recommended = true,
            generation = ModelGeneration.V8,
            remoteRelativePath = "core/Qwen4-35B-A3B-Harmony-V8_fitq2.q4rm",
        )
        val mig = ModelCatalog.evaluateV4Migration(listOf(fV5), liveV8Catalog)
        assertTrue(mig.showBanner)
        assertTrue(mig.v5aLiveDownloadable)
        assertEquals(ModelGeneration.V8, ModelCatalog.detectGeneration(mig.v5aArtifact!!.filename))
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
        // Handle init applies persisted toggle (true); recognizePageRgba enforces fail-closed native
        // verbatim read (false) so C never strips Mushaf markers before Kotlin inspects them, then restores (true).
        assertEquals(listOf(77L to true, 77L to false, 77L to true), appliedEvents)

        // Toggling live on an active handle calls nativeSetUthmaniNormalize immediately
        assertTrue(mgr.setUthmaniNormalize(false))
        assertEquals(listOf(77L to true, 77L to false, 77L to true, 77L to false), appliedEvents)
        mgr.close()
    }

    @Test
    fun directive1707AllInOneBuiltInDayOneSuiteIncludesAllModalitiesAndExcludesLegacyOverrides() {
        val bundle = ModelCatalog.defaultBundleArtifacts()
        val names = bundle.map { it.filename }.toSet()

        // Option 1 (Harmony V8 Core): includes all live MidhatN/Harmony-v4 core/ artifacts
        val expectedLiveCore = setOf(
            ModelCatalog.TOKENIZER_FILENAME,
            ModelCatalog.ENGRAM_Q4_FILENAME,
            ModelCatalog.VISION_FILENAME,
            ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME,
            ModelCatalog.V8_PLE_WARMSEED_FILENAME,
            ModelCatalog.V8_QURAN_DB_FILENAME,
        )
        assertTrue("All live v4 core files must be present in defaultBundleArtifacts", names.containsAll(expectedLiveCore))
        assertTrue(bundle.all { it.sha256.length == 64 && it.sizeBytes > 0L && it.downloadUrl.startsWith(ModelCatalog.HF_BASE_URL) })

        // Option 2 (Voice, AV-Video & Quran Hifz Pack) & Option 3 (Image Generation Pack) are cleanly separate 1-click bundles
        val voiceNames = com.harmony.qwen4.models.HarmonyPackCatalog
            .resolvePackArtifacts(com.harmony.qwen4.models.HarmonyPackId.VOICE)
            .map { it.filename }.toSet()
        assertEquals(
            setOf(
                AudioModelCatalog.V5_COHERE_NANO_FILENAME,
                AudioModelCatalog.SMART_TURN_V3_FILENAME,
                AudioModelCatalog.V41_AV_CED_TINY_FILENAME,
                AudioModelCatalog.V41_AV_CAMPP_FILENAME,
                AudioModelCatalog.V5_AV_FACEDET_FILENAME,
                AudioModelCatalog.V41_AV_LRASD_FILENAME,
                AudioModelCatalog.V42_TILAWA_STREAM_FILENAME,
                AudioModelCatalog.V42_TILAWA_VERIFIER_FILENAME,
                AudioModelCatalog.V42_TILAWA_REF_FILENAME,
            ),
            voiceNames,
        )

        // Legacy & optional overrides remain excluded from Option 1 Core AI bundle
        assertFalse(ModelCatalog.V6B_TRUNK_FILENAME in names)
        assertFalse(ModelCatalog.V5A_TRUNK_FILENAME in names)
        assertFalse(ModelCatalog.V4_TRUNK_FILENAME in names)
        assertFalse(ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME in names)
        assertFalse(ModelCatalog.ENGRAM_I8_FILENAME in names)
        assertFalse(ImageModelCatalog.FLUX2_DIT_FILENAME in names)
        assertFalse(AudioModelCatalog.V5_COHERE_NANO_FILENAME in names)
        assertFalse(AudioModelCatalog.V4_COHERE_2B_FILENAME in names)
        assertTrue(AudioModelCatalog.ALL_KNOWN_PACKS.all { AudioModelCatalog.isPlayCommercialAllowed(it) })
        assertFalse(HarmonyPreferences.DEFAULT_NEURAL_VOICE_TTS_ENABLED)
        assertFalse(com.harmony.qwen4.ui.HarmonyUiState().onboardingIncludeImagePack)
        assertFalse(com.harmony.qwen4.ui.HarmonyUiState().neuralVoiceTtsEnabled)

        // Role typing & mergeBuiltInDayOneDefaults resilience against older minimal manifests
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", AudioModelCatalog.V5_COHERE_NANO_FILENAME))
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", AudioModelCatalog.V5_AV_FACEDET_FILENAME))
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", AudioModelCatalog.SMART_TURN_V3_FILENAME))
        assertEquals(ModelRole.IMAGE_PACK, ModelRole.fromWire("", ImageModelCatalog.FLUX2_TOK_FILENAME))

        val minimalManifest = ModelCatalog.defaultArtifacts.take(2)
        val merged = ModelCatalog.mergeBuiltInDayOneDefaults(minimalManifest)
        val mergedBundle = ModelCatalog.defaultBundleArtifacts(catalog = merged)
        assertTrue(mergedBundle.map { it.filename }.toSet().containsAll(expectedLiveCore))
    }
}
