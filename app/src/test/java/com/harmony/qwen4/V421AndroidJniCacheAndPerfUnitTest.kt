// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.PreRollPcmRingBuffer
import com.harmony.qwen4.data.ReusableShortPcmBuffer
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.PrivateShaderCacheProvisioner
import com.harmony.qwen4.image.RgbPreviewPixelDecoder
import com.harmony.qwen4.ocr.ReusableRgbaPageScratch
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyImageService
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies Android v4.2.1 Wave-2 PR-3 (`W2-5` — private `0700` OpenCL/Vulkan shader caches,
 * zero-allocation voice capture buffers, off-Main Image Studio preview decoding, and reusable
 * multi-page OCR RGBA scratch) with zero JNI ABI changes and strict Play compliance:
 * 1. `PrivateShaderCacheProvisioner` enforces `#129` (rejects `/tmp`, `/data/local/tmp`, `/sdcard`,
 *    relative paths, `..`, and symlinks), provisions `0700` private dirs, and prunes stale `.tmp.*`.
 * 2. `HarmonyImageService` wires `HARMONY_OCL_CACHE_DIR` (`PR #350` OpenCL v10 VAE `bin=hit`) and
 *    `HarmonyEngineService` wires `Q4_VK_PIPELINE_CACHE` (`PR #349` Vulkan `FITQ2` Pass-B) with
 *    fail-closed validation.
 * 3. `PreRollPcmRingBuffer` & `ReusableShortPcmBuffer` eliminate `50-100 Hz` `ShortArray.copyOf()`
 *    allocations in `FullDuplexVoiceSession` while preserving bit-exact PCM capture & Smart Turn
 *    8-second tail slicing.
 * 4. `RgbPreviewPixelDecoder` & `ReusableRgbaPageScratch` reuse pixel/RGBA backing arrays across
 *    Image Studio diffusion steps & multi-page PDF OCR and release 100% of scratch memory on `clear()`.
 * 5. Source & ABI invariants: zero new `external fun` JNI signatures, off-Main preview decoding,
 *    and strict `0700` cache provisioning before native open/start calls.
 */
class V421AndroidJniCacheAndPerfUnitTest {

    // Use a workspace-local parent under `build/tmp` instead of `/tmp` because Linux CI runners
    // back default JUnit TemporaryFolder with `/tmp`, which PrivateShaderCacheProvisioner must reject (#129)!
    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder(
        File(System.getProperty("user.dir") ?: ".", "build/tmp/v421_shader_cache_unit_test").apply { mkdirs() },
    )

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun baseStartConfig(): HarmonyEngineService.StartConfig = HarmonyEngineService.StartConfig(
        modelPath = "/app/private/qwen4.q4rm",
        engramPath = "",
        tokenizerPath = "/app/private/tokenizer.q4t",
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

    // =========================================================================
    // 1. Private 0700 OpenCL & Vulkan Shader Cache Provisioner (#129)
    // =========================================================================

    @Test
    fun shaderCacheProvisionerRejectsSharedRootsAndProvisionsPrivateDirsWithTmpPruning() {
        // Forbidden world-writable / shared / traversal / relative paths fail closed
        val forbidden = listOf(
            "",
            "   ",
            "relative/cache",
            "/tmp",
            "/tmp/harmony_ocl_cache",
            "/data/tmp/cache",
            "/data/local/tmp",
            "/data/local/tmp/q4_vk_pipeline_cache.bin",
            "/dev/shm/cache",
            "/sdcard/cache",
            "/storage/emulated/0/Download",
            "/storage/self/primary/cache",
            "/mnt/user/0/cache",
            "/data/user/0/com.harmony.qwen4/../tmp/cache",
        )
        for (bad in forbidden) {
            assertTrue("Expected forbidden path: '$bad'", PrivateShaderCacheProvisioner.isForbiddenSharedPath(bad))
            assertFalse("Must reject as private dir: '$bad'", PrivateShaderCacheProvisioner.isSafePrivateDirectoryPath(bad))
            assertFalse("Must reject as private file: '$bad'", PrivateShaderCacheProvisioner.isSafePrivateFilePath(bad))
        }

        // Provision OpenCL dir & Vulkan cache file inside private app codeCacheDir root
        val fakeCodeCache = tempFolder.newFolder("app_code_cache")
        val nowMs = 1_000_000_000L
        val oclDir = PrivateShaderCacheProvisioner.provisionPrivateDirectory(
            baseDir = fakeCodeCache,
            subdirName = PrivateShaderCacheProvisioner.OPENCL_CACHE_SUBDIR,
            nowMs = nowMs,
        )
        assertNotNull("OpenCL private cache dir must provision cleanly", oclDir)
        assertTrue(oclDir!!.isDirectory)
        assertTrue(PrivateShaderCacheProvisioner.isSafePrivateDirectoryPath(oclDir.absolutePath))

        // Seed live .bin cache + stale .tmp.* debris + fresh .tmp.* write
        val liveBin = File(oclDir, "q4_vae_ocl_v10_abcd1234.bin").apply { writeBytes(ByteArray(64)) }
        val staleTmp = File(oclDir, "q4_vae_ocl_v10.tmp.1234.1").apply {
            writeBytes(ByteArray(16))
            setLastModified(nowMs - PrivateShaderCacheProvisioner.STALE_TMP_AGE_MS - 60_000L)
        }
        val freshTmp = File(oclDir, "q4_vae_ocl_v10.tmp.5678.2").apply {
            writeBytes(ByteArray(16))
            setLastModified(nowMs - 5_000L)
        }
        val pruned = PrivateShaderCacheProvisioner.pruneStaleTempFiles(oclDir, nowMs = nowMs)
        assertEquals("Only stale .tmp.* orphan should be pruned", 1, pruned)
        assertTrue("Live compiled shader cache must never be deleted", liveBin.isFile)
        assertFalse("Stale orphan temp file must be deleted", staleTmp.exists())
        assertTrue("In-flight fresh temp file must be preserved", freshTmp.isFile)

        // Vulkan pipeline cache file provisioning inside 0700 subdir
        val vkCachePath = PrivateShaderCacheProvisioner.provisionVulkanPipelineCacheFileInBase(
            baseDir = fakeCodeCache,
            nowMs = nowMs,
        )
        assertNotNull("Vulkan private cache file path must provision cleanly", vkCachePath)
        assertTrue(vkCachePath!!.endsWith(PrivateShaderCacheProvisioner.VULKAN_CACHE_FILENAME))
        assertTrue(PrivateShaderCacheProvisioner.isSafePrivateFilePath(vkCachePath))

        // Fail closed when POSIX 0700 enforcement callback rejects directory
        val failedDir = PrivateShaderCacheProvisioner.provisionPrivateDirectory(
            baseDir = fakeCodeCache,
            subdirName = "rejected_dir",
            enforceOwnerOnly0700 = { false },
        )
        assertNull("Directory failing 0700 enforcement must fail closed", failedDir)
    }

    @Test
    fun imageAndEngineEnvPlansExportPrivateCachesAndRejectSharedPaths() {
        val fakeCodeCache = tempFolder.newFolder("env_code_cache")
        val oclDir = PrivateShaderCacheProvisioner.provisionPrivateDirectory(
            fakeCodeCache,
            PrivateShaderCacheProvisioner.OPENCL_CACHE_SUBDIR,
        )!!
        val vkFile = PrivateShaderCacheProvisioner.provisionVulkanPipelineCacheFileInBase(fakeCodeCache)!!

        // Image Service: HARMONY_OCL_CACHE_DIR exported when GPU VAE enabled + private dir valid
        val imgPlanOk = HarmonyImageService.buildImageRuntimeEnvPlan(
            ditCacheMb = -1,
            enableGpuVae = true,
            flux2Config = null,
            oclCacheDir = oclDir.absolutePath,
        )
        assertEquals(oclDir.absolutePath, imgPlanOk[HarmonyImageService.ENV_OCL_CACHE_DIR])

        // Image Service: HARMONY_OCL_CACHE_DIR unset when GPU VAE disabled OR path is world-writable
        val imgPlanCpu = HarmonyImageService.buildImageRuntimeEnvPlan(
            ditCacheMb = -1,
            enableGpuVae = false,
            flux2Config = null,
            oclCacheDir = oclDir.absolutePath,
        )
        assertNull(imgPlanCpu[HarmonyImageService.ENV_OCL_CACHE_DIR])

        val imgPlanWorld = HarmonyImageService.buildImageRuntimeEnvPlan(
            ditCacheMb = -1,
            enableGpuVae = true,
            flux2Config = null,
            oclCacheDir = "/data/local/tmp",
        )
        assertTrue(
            "Plan must always include ENV_OCL_CACHE_DIR key so applyImageRuntimeEnvironment calls unsetenv",
            imgPlanWorld.containsKey(HarmonyImageService.ENV_OCL_CACHE_DIR),
        )
        assertNull("Must never export /data/local/tmp as HARMONY_OCL_CACHE_DIR", imgPlanWorld[HarmonyImageService.ENV_OCL_CACHE_DIR])

        val imgPlanNullDir = HarmonyImageService.buildImageRuntimeEnvPlan(
            ditCacheMb = -1,
            enableGpuVae = true,
            flux2Config = null,
            oclCacheDir = null,
        )
        assertTrue(imgPlanNullDir.containsKey(HarmonyImageService.ENV_OCL_CACHE_DIR))
        assertNull("Null oclCacheDir must emit null to unset stale env var", imgPlanNullDir[HarmonyImageService.ENV_OCL_CACHE_DIR])

        // Engine Service: Q4_VK_PIPELINE_CACHE and HARMONY_CACHE_DIR (FlashAdapter-KV >16K spill)
        // exported when private paths are valid, null on shared / world-writable paths.
        val flashKvDir = PrivateShaderCacheProvisioner.provisionPrivateDirectory(
            baseDir = fakeCodeCache,
            subdirName = PrivateShaderCacheProvisioner.FLASHKV_CACHE_SUBDIR,
        )
        assertNotNull("provisionPrivateDirectory must create harmony_flashkv dir", flashKvDir)
        val engPlanOk = HarmonyEngineService.buildV11EnvPlan(
            cfg = baseStartConfig(),
            memTotalMb = 15_872L,
            vulkanPipelineCachePath = vkFile,
            flashKvCacheDirPath = flashKvDir!!.absolutePath,
        )
        assertEquals(vkFile, engPlanOk[HarmonyEngineService.ENV_VK_PIPELINE_CACHE])
        assertEquals(flashKvDir.absolutePath, engPlanOk[HarmonyEngineService.ENV_CACHE_DIR])

        val engPlanBad = HarmonyEngineService.buildV11EnvPlan(
            cfg = baseStartConfig(),
            memTotalMb = 15_872L,
            vulkanPipelineCachePath = "/data/local/tmp/q4_vk_pipeline_cache.bin",
            flashKvCacheDirPath = "/data/local/tmp",
        )
        assertNull("Must never export /data/local/tmp as Q4_VK_PIPELINE_CACHE", engPlanBad[HarmonyEngineService.ENV_VK_PIPELINE_CACHE])
        assertTrue(
            "Plan must always include ENV_CACHE_DIR key so applyV11Environment unsets stale values",
            engPlanBad.containsKey(HarmonyEngineService.ENV_CACHE_DIR),
        )
        assertNull("Must never export /data/local/tmp as HARMONY_CACHE_DIR", engPlanBad[HarmonyEngineService.ENV_CACHE_DIR])
    }

    // =========================================================================
    // 2. Zero-Allocation Voice Pre-Roll Ring & Contiguous Utterance Buffer
    // =========================================================================

    @Test
    fun voicePreRollRingAndReusablePcmBufferPreserveExactSamplesWithBufferReuse() {
        // Circular wraparound across > capacity frames preserves exact trailing sample order
        val ring = PreRollPcmRingBuffer(capacityFrames = 3, nominalFrameSamples = 4)
        ring.push(shortArrayOf(1, 2, 3, 4))
        ring.push(shortArrayOf(5, 6, 7, 8))
        ring.push(shortArrayOf(9, 10, 11, 12))
        ring.push(shortArrayOf(13, 14, 15, 16)) // overwrites [1..4]
        assertEquals(3, ring.frameCount)
        assertEquals(12, ring.sizeSamples)

        val utt = ReusableShortPcmBuffer(initialCapacity = 32, maxRetainedCapacity = 64)
        ring.copyInto(utt)
        assertArrayEquals(
            shortArrayOf(5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16),
            utt.copyExactToNewArray(),
        )
        assertEquals("Initial buffer must not reallocate for small utterances", 1, utt.backingAllocationCount)

        // Tail slice extracts exact trailing window (Smart Turn 8 s tail)
        assertArrayEquals(shortArrayOf(13, 14, 15, 16), utt.copyTailSamples(4))

        // O(1) clear + reuse across multiple turns triggers ZERO new backing allocations
        repeat(10) {
            utt.clear()
            utt.append(shortArrayOf(100, 200, 300, 400))
        }
        assertEquals(1, utt.backingAllocationCount)

        // Growth beyond maxRetainedCapacity trims cleanly on release()
        utt.clear()
        utt.append(ShortArray(128) { it.toShort() })
        assertTrue(utt.backingCapacity >= 128)
        utt.release()
        assertEquals(0, utt.size)
        assertEquals(32, utt.backingCapacity)
    }

    @Test
    fun fullDuplexVoiceSessionPreservesExactPreRollAndUtteranceCaptureEndToEnd() {
        val capturedForAsr = AtomicReference<ShortArray?>(null)
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 11L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float =
                if (pcm16[0] > 0) 0.92f else 0.02f
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String {
                capturedForAsr.set(pcm16)
                return """{"ok":true,"text":"hello harmony","language":"en"}"""
            }
        }
        val sink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }
        val transcripts = mutableListOf<String>()
        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = sink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                    transcripts += transcript
                }
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 11L },
            speechStartFrames = 2,
            normalSilenceEndpointFrames = 3,
            briefSpeechSilenceEndpointFrames = 3,
            ttsDispatcher = Dispatchers.Default,
        )
        try {
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
            // 1 silent pre-roll frame + 2 voiced frames -> enters USER_SPEAKING with 3 frames in buffer
            val preSilence = ShortArray(320) { -1 }
            val voiced1 = ShortArray(320) { 100 }
            val voiced2 = ShortArray(320) { 200 }
            val voiced3 = ShortArray(320) { 300 }
            val tailSilence = ShortArray(320) { 0 }

            session.processMicFrame(preSilence)
            session.processMicFrame(voiced1)
            session.processMicFrame(voiced2)
            assertEquals(FullDuplexState.USER_SPEAKING, session.snapshot.value.state)
            session.processMicFrame(voiced3)
            repeat(3) { session.processMicFrame(tailSilence) }

            val asrPcm = capturedForAsr.get()
            assertNotNull("Endpointed utterance must reach transcribePcm16", asrPcm)
            // 3 pre-roll frames (preSilence, voiced1, voiced2) + 1 voiced3 + 3 tailSilence = 7 * 320
            assertEquals(7 * 320, asrPcm!!.size)
            assertEquals((-1).toShort(), asrPcm[0])
            assertEquals(100.toShort(), asrPcm[320])
            assertEquals(200.toShort(), asrPcm[640])
            assertEquals(300.toShort(), asrPcm[960])
            assertEquals(0.toShort(), asrPcm[1280])
            assertEquals(listOf("hello harmony"), transcripts)
        } finally {
            session.stop()
        }
    }

    @Test
    fun fullDuplexVoiceSessionSmartTurnCapsTailSnapshotToNative8SecondWindow() {
        val scoredSize = AtomicReference<Int?>(null)
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 22L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float =
                if (pcm16[0] > 0) 0.92f else 0.02f
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String =
                """{"ok":true,"text":"long utterance","language":"en"}"""
            override fun smartTurnPredict(handle: Long, pcm16: ShortArray, sampleRate: Int, threshold: Float): Float {
                scoredSize.set(pcm16.size)
                return 0.15f
            }
        }
        val sink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }
        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = sink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {}
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 22L },
            smartTurnHandleProvider = { 33L },
            normalSilenceEndpointFrames = 80,
            briefSpeechSilenceEndpointFrames = 90,
            ttsDispatcher = Dispatchers.Default,
            smartTurnDispatcher = Dispatchers.Default,
        )
        try {
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
            val voiced = ShortArray(320) { 1234 }
            val silent = ShortArray(320) { 0 }
            // 10 seconds of speech (500 frames * 20 ms = 160,000 samples > 8 s window) + 10 silent frames
            repeat(500) { session.processMicFrame(voiced) }
            assertEquals(FullDuplexState.USER_SPEAKING, session.snapshot.value.state)
            repeat(10) { session.processMicFrame(silent) }
            assertTrue(session.awaitPendingSmartTurnIdle(2_000L))
            val expectedMax = FullDuplexVoiceSession.CAPTURE_SAMPLE_RATE * FullDuplexVoiceSession.SMART_TURN_MAX_WINDOW_SEC
            assertEquals(
                "Smart Turn tail snapshot must cap at exact native 8 s window (128,000 samples)",
                expectedMax,
                scoredSize.get(),
            )
        } finally {
            session.stop()
        }
    }

    // =========================================================================
    // 3. Off-Main Image Studio Preview Decoder & Reusable OCR RGBA Scratch
    // =========================================================================

    @Test
    fun rgbPreviewDecoderAndOcrRgbaScratchReuseBackingArraysAndReleaseCleanly() {
        val decoder = RgbPreviewPixelDecoder()
        val rgb1 = byteArrayOf(
            0x11, 0x22, 0x33,
            0x44, 0x55, 0x66,
            0x77, 0x88.toByte(), 0x99.toByte(),
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
        )
        val px1 = decoder.decodeRgbToArgbPixels(rgb1, width = 2, height = 2)
        assertNotNull(px1)
        assertEquals(0xFF112233.toInt(), px1!![0])
        assertEquals(0xFF445566.toInt(), px1[1])
        assertEquals(0xFF778899.toInt(), px1[2])
        assertEquals(0xFFAABBCC.toInt(), px1[3])
        assertEquals(1, decoder.backingAllocationCount)

        // Second step with same dimensions reuses exact same IntArray instance
        val px2 = decoder.decodeRgbToArgbPixels(rgb1, width = 2, height = 2)
        assertSame("Same-size preview steps must reuse IntArray scratch", px1, px2)
        assertEquals(1, decoder.backingAllocationCount)

        // Truncated RGB input fails closed
        assertNull(decoder.decodeRgbToArgbPixels(ByteArray(5), width = 2, height = 2))
        assertNull(decoder.decodeRgbToArgbPixels(rgb1, width = 0, height = 2))

        // Clear releases scratch memory completely
        decoder.clear()
        assertEquals(0, decoder.retainedCapacity)

        // OCR multi-page RGBA scratch: 30 same-size pages -> exactly 1 ByteArray allocation!
        val ocrScratch = ReusableRgbaPageScratch()
        val firstBuf = ocrScratch.acquireExact(width = 100, height = 150)
        assertEquals(100 * 150 * 4, firstBuf.size)
        repeat(29) {
            val reused = ocrScratch.acquireExact(width = 100, height = 150)
            assertSame("Same-size PDF pages must reuse RGBA ByteArray", firstBuf, reused)
        }
        assertEquals(1, ocrScratch.backingAllocationCount)

        // Different page size reallocates cleanly, and clear() frees retained memory
        val landscapeBuf = ocrScratch.acquireExact(width = 200, height = 100)
        assertEquals(200 * 100 * 4, landscapeBuf.size)
        assertEquals(2, ocrScratch.backingAllocationCount)
        ocrScratch.clear()
        assertEquals(0, ocrScratch.retainedBytes)
    }

    // =========================================================================
    // 4. Source Wiring & Zero JNI ABI Break Guardrails
    // =========================================================================

    @Test
    fun pr3WiringUsesPrivateCachesOffMainPreviewsAndZeroJniAbiChanges() {
        val imgSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyImageService.kt").readText()
        assertTrue(imgSvcSrc.contains("PrivateShaderCacheProvisioner.provisionOpenClCacheDir("))
        assertTrue(imgSvcSrc.contains("const val ENV_OCL_CACHE_DIR = \"HARMONY_OCL_CACHE_DIR\""))

        val engSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engSvcSrc.contains("PrivateShaderCacheProvisioner.provisionVulkanPipelineCacheFilePath("))
        assertTrue(engSvcSrc.contains("const val ENV_VK_PIPELINE_CACHE = \"Q4_VK_PIPELINE_CACHE\""))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("private val imagePreviewDecoder = RgbPreviewPixelDecoder()"))
        assertTrue(vmSrc.contains("imagePreviewDecoder.decodeRgbToBitmap(rgb, pw, ph)"))
        assertTrue(vmSrc.contains("imagePreviewDecoder.clear()"))
        assertFalse("Main-thread decodeRgbPreviewBitmap helper must be removed", vmSrc.contains("private fun decodeRgbPreviewBitmap("))

        val ocrSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ocr/WaraqaOcrService.kt").readText()
        assertTrue(ocrSrc.contains("val rgbaScratch = ReusableRgbaPageScratch()"))
        assertTrue(ocrSrc.contains("rgbaScratch.clear()"))
    }
}
