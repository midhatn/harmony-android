// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.app.ApplicationExitInfo
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ContextPreset
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.RepetitionLoopBreaker
import com.harmony.qwen4.data.RsiPreset
import com.harmony.qwen4.data.StoredMessage
import com.harmony.qwen4.data.StreamingThinkTracker
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.ToolCallFormatter
import com.harmony.qwen4.data.ToolCallRecord
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineCapabilities
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FastRpcProbeResult
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HarmonyNative
import com.harmony.qwen4.engine.LmkdExitEvent
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.engine.OemBackgroundGuidance
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.DownloadProgressBus
import com.harmony.qwen4.models.DownloadTransferStatus
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.ModelTransferJobService
import com.harmony.qwen4.models.ResumableHttpDownloader
import com.harmony.qwen4.models.StorageSummary
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.MdBlock
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HarmonyAppUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun modelCatalogEnforcesOfficialHfSingleSourceOfTruth() {
        assertTrue(ModelCatalog.isAllowedDownloadUrl("${ModelCatalog.HF_BASE_URL}V4_fitq_10g_base.q4rm"))
        assertTrue(ModelCatalog.isAllowedDownloadUrl("${ModelCatalog.HF_BASE_URL}manifest.json"))
        assertTrue(ModelCatalog.isAllowedDownloadUrl("https://github.com/midhatn/harmony-hexagon-v81/releases/download/v0.4.0-arm24a/tokenizer.q4t"))
        assertTrue(ModelCatalog.isAllowedDownloadUrl("https://github.com/midhatn/harmony-android/releases/download/v1.0.0/tokenizer.q4t"))
        // Strictly reject third-party hosts, cleartext HTTP, and path traversal
        assertFalse(ModelCatalog.isAllowedDownloadUrl("https://huggingface.co/OtherUser/Model/resolve/main/a.q4rm"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("http://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81/resolve/main/a.q4rm"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${ModelCatalog.HF_BASE_URL}../escape.q4rm"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("https://example.com/model.bin"))

        for (artifact in ModelCatalog.defaultArtifacts) {
            assertTrue("Untrusted default artifact URL: ${artifact.downloadUrl}", ModelCatalog.isAllowedDownloadUrl(artifact.downloadUrl))
        }
    }

    @Test
    fun manifestParserParsesValidAndDropsTraversalEntries() {
        val raw = """
            {
              "files": [
                {
                  "id": "trunk_main",
                  "name": "Qwen4 V4 10G",
                  "filename": "V4_fitq_10g_base.q4rm",
                  "role": "trunk",
                  "size_bytes": 10900000000,
                  "sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                  "required": true
                },
                {
                  "id": "bad_escape",
                  "name": "Malicious",
                  "filename": "../../etc/passwd",
                  "role": "other"
                }
              ]
            }
        """.trimIndent()
        val list = ModelCatalog.parseManifestJson(raw)
        assertEquals(1, list.size)
        assertEquals("V4_fitq_10g_base.q4rm", list[0].filename)
        assertEquals(ModelRole.TRUNK, list[0].role)
        assertTrue(ModelCatalog.isAllowedDownloadUrl(list[0].downloadUrl))
    }

    @Test
    fun sseParserHandlesReasoningContentToolCallsTimingsUsageAndDone() {
        val reasonLine = """data: {"choices":[{"index":0,"delta":{"reasoning_content":"17 x 23 = 391"}}],"timings":{"write_tok_s":26.4,"read_tok_s":185.0,"mem_avail_mb":5120.0,"backend":"hexagon-v81-dsp"}}"""
        val ev1 = HarmonyApiClient.parseSseLine(reasonLine, 8080)
        assertEquals(2, ev1.size)
        assertEquals("17 x 23 = 391", (ev1[0] as ChatStreamEvent.ReasoningDelta).text)
        val tel = (ev1[1] as ChatStreamEvent.TelemetryUpdate).telemetry
        assertEquals(26.4, tel.lastWriteTps, 0.01)
        assertEquals("hexagon-v81-dsp", tel.backend)

        val contentLine = """data: {"choices":[{"index":0,"delta":{"content":"391"}}]}"""
        val ev2 = HarmonyApiClient.parseSseLine(contentLine, 8080)
        assertEquals("391", (ev2[0] as ChatStreamEvent.ContentDelta).text)

        val toolLine = """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"calc","arguments":"{\"x\":17}"}}]}}]}"""
        val ev3 = HarmonyApiClient.parseSseLine(toolLine, 8080)
        val tc = ev3[0] as ChatStreamEvent.ToolCallDelta
        assertEquals("calc", tc.name)
        assertEquals("""{"x":17}""", tc.argumentsDelta)

        val usageLine = """data: {"choices":[],"usage":{"prompt_tokens":24,"completion_tokens":12,"total_tokens":36}}"""
        val ev4 = HarmonyApiClient.parseSseLine(usageLine, 8080)
        val usage = ev4[0] as ChatStreamEvent.UsageUpdate
        assertEquals(36, usage.totalTokens)

        val doneEv = HarmonyApiClient.parseSseLine("data: [DONE]", 8080)
        assertEquals(listOf(ChatStreamEvent.Done), doneEv)
    }

    @Test
    fun chatRequestBuilderSupportsMultimodalImageAnd4FrameVideoWithoutThinkingConflict() {
        val img = MediaAttachment(MediaAttachment.Kind.IMAGE, "Image", listOf("data:image/jpeg;base64,AAAA"))
        val vid = MediaAttachment(
            MediaAttachment.Kind.VIDEO,
            "Video (4f)",
            listOf(
                "data:image/jpeg;base64,F1",
                "data:image/jpeg;base64,F2",
                "data:image/jpeg;base64,F3",
                "data:image/jpeg;base64,F4",
            ),
            fps = 1.0,
        )
        val jsonStr = HarmonyApiClient.buildChatRequestJson(
            model = "qwen4-35b-a3b",
            messages = listOf(WireChatMessage("user", "Describe these", listOf(img, vid))),
            reasoningEffort = "medium",
        )
        val root = JSONObject(jsonStr)
        assertEquals("medium", root.getString("reasoning_effort"))
        assertFalse("Must not emit conflicting enable_thinking alongside reasoning_effort", root.has("enable_thinking"))
        assertTrue(root.getJSONObject("stream_options").getBoolean("include_usage"))

        val parts = root.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(3, parts.length())
        assertEquals("image_url", parts.getJSONObject(0).getString("type"))
        assertEquals("video", parts.getJSONObject(1).getString("type"))
        assertEquals(4, parts.getJSONObject(1).getJSONArray("frames").length())
        assertEquals("text", parts.getJSONObject(2).getString("type"))
    }

    @Test
    fun memoryPreflightBlocksLowRamPreLaunchDevicesAndAllows16GbFlagships() {
        val tenGib = 10L * 1024L * 1024L * 1024L
        // 3.0 GiB available (typical 4–6 GB Play Pre-Launch test device): must block cleanly without OOM
        val lowRam = MemoryGuard.evaluatePreflight(memAvailMb = 3072L, modelBytes = tenGib)
        assertFalse(lowRam.allowed)
        assertTrue(lowRam.reason.contains("Insufficient MemAvailable"))

        // 12.0 GiB available (16 GB flagship): allowed with safe OS headroom preserved
        val flagship = MemoryGuard.evaluatePreflight(memAvailMb = 12288L, modelBytes = tenGib)
        assertTrue(flagship.allowed)
        assertTrue(flagship.recommendedRamBudgetMb in 8192..10752)
    }

    @Test
    fun lanBindingRequiresStrongBearerApiKey() {
        assertNull(HarmonyPreferences.validateBindConfig("127.0.0.1", ""))
        assertNotNull(HarmonyPreferences.validateBindConfig("0.0.0.0", ""))
        assertNotNull(HarmonyPreferences.validateBindConfig("0.0.0.0", "short"))

        val key = HarmonyPreferences.generateApiKey()
        assertTrue(key.startsWith("hrm_"))
        assertTrue(key.length >= HarmonyPreferences.MIN_LAN_KEY_LENGTH)
        assertNull(HarmonyPreferences.validateBindConfig("0.0.0.0", key))
    }

    @Test
    fun nativeJniWrappersAreSafeOnNonArm64Jvm() {
        assertFalse(HarmonyNative.safeIsRunning())
        assertFalse(HarmonyNative.safeIsBusy())
        val tel = EngineTelemetry.fromJson(HarmonyNative.safeGetTelemetryJson())
        assertFalse(tel.running)
        val probe = DeviceProbe.fromJson(HarmonyNative.safeProbeDeviceJson("/tmp"))
        assertFalse(probe.hasCdsprpc)
        assertEquals(4096L, probe.pageSize)
    }

    @Test
    fun flagReportStorePersistsLocallyWithHashOnly() {
        val storeFile = File(tempFolder.root, "flags.json")
        val secretOutput = "Sensitive generated text that should only be hashed"
        val saved = FlagReportStore.saveReport(
            storeFile = storeFile,
            category = FlagReportStore.CATEGORIES.first(),
            note = "Hallucinated arithmetic",
            assistantOutput = secretOutput,
            modelProfile = "V4_fitq_10g",
            redactLocally = true,
            nowMs = 1_765_065_600_000L,
        )
        assertEquals(16, saved.outputSha256Prefix.length)
        val rawFile = storeFile.readText()
        assertFalse("Raw output must NOT be duplicated in flag log", rawFile.contains(secretOutput))
        val loaded = FlagReportStore.listReports(storeFile)
        assertEquals(1, loaded.size)
        assertEquals(saved.id, loaded[0].id)
    }

    @Test
    fun diagnosticsFormatterIsStrictlyPiiFree() {
        val diag = HarmonyViewModel.buildDiagnosticsText(
            appVersion = "1.0.0 (play)",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(hasCdsprpc = true, hasI8mm = true, memAvailMb = 12000L, pageSize = 16384L),
            telemetry = EngineTelemetry(
                running = true,
                backend = "hexagon-v81",
                modelProfile = "V4_fitq_10g",
                lastWriteTps = 26.4,
                engramOdirect = true,
            ),
            memAvailMb = 12000L,
            installedCount = 4,
            modelsUsedMb = 11000L,
            storageFreeMb = 200000L,
        )
        assertTrue(diag.contains("PII-Free"))
        assertTrue(diag.contains("FastRPC libcdsprpc: true"))
        assertTrue(diag.contains(ModelCatalog.GITHUB_REPO_URL))
        assertTrue(diag.contains(ModelCatalog.HF_REPO_ID))
        assertFalse(diag.contains("hrm_"))
    }

    @Test
    fun telemetryAndProbeParsersMatchNativeV50Json1To1() {
        val nativeHealthJson = """
            {
              "status": "ok",
              "running": true,
              "backend": "hexagon-v81",
              "model": "qwen4-35b-a3b-v4-fitq-10g",
              "model_loaded": true,
              "model_profile": "",
              "bind_host": "127.0.0.1",
              "port": 8080,
              "busy": false,
              "vision": true,
              "ple_cache_mb": 64.0,
              "mem_avail_mb": 5420.5,
              "dma_buf_mb": 7439.2,
              "vm_rss_mb": 48.3,
              "active_requests": 0,
              "total_requests": 12,
              "last_write_tps": 26.40,
              "last_read_tps": 192.50,
              "last_zero_miss_tps": 27.10,
              "engram_odirect": true,
              "dsp_available": true,
              "error_msg": ""
            }
        """.trimIndent()
        val tel = EngineTelemetry.fromJson(nativeHealthJson)
        assertTrue(tel.running)
        assertEquals("hexagon-v81", tel.backend)
        assertTrue(tel.modelLoaded)
        assertEquals("qwen4-35b-a3b-v4-fitq-10g", tel.modelProfile)
        assertEquals("127.0.0.1", tel.bindHost)
        assertEquals(8080, tel.port)
        assertEquals(5420.5, tel.memAvailMb, 0.01)
        assertEquals(7439.2, tel.dmaBufMb, 0.01)
        assertEquals(48.3, tel.vmRssMb, 0.01)
        assertEquals(0, tel.activeRequests)
        assertEquals(12L, tel.totalRequests)
        assertEquals(26.40, tel.lastWriteTps, 0.01)
        assertEquals(192.50, tel.lastReadTps, 0.01)
        assertEquals(27.10, tel.lastZeroMissTps, 0.01)
        assertTrue(tel.engramOdirect)
        assertTrue(tel.dspAvailable)
        assertTrue(tel.visionLoaded)
        assertEquals("", tel.errorMsg)

        val probeJson = """{"has_cdsprpc":true,"has_i8mm":true,"mem_avail_mb":11842.5,"page_size":16384}"""
        val probe = DeviceProbe.fromJson(probeJson)
        assertTrue(probe.hasCdsprpc)
        assertTrue(probe.hasI8mm)
        assertEquals(11842L, probe.memAvailMb)
        assertEquals(16384L, probe.pageSize)
    }

    @Test
    fun dspSkelExtractorMapsSocTiersCorrectlyAndPreventsCrossArchMismatch() {
        // Verified SM8850 (Hexagon v81) aliases
        val sm8850 = DspSkelExtractor.resolveSocProfile("SM8850", "SM8850", "kaanapali")
        assertEquals(DspSkelExtractor.SupportTier.VERIFIED_SM8850, sm8850.tier)
        assertEquals("v81", sm8850.targetArch)
        assertTrue(sm8850.badgeLabel.contains("SM8850") && sm8850.badgeLabel.contains("Verified"))
        assertEquals("", sm8850.betaNote)

        val kaanapali = DspSkelExtractor.resolveSocProfile("", "Kaanapali", "")
        assertEquals(DspSkelExtractor.SupportTier.VERIFIED_SM8850, kaanapali.tier)
        assertEquals("v81", kaanapali.targetArch)

        // Ensure sun_v2 maps strictly to v81 and NEVER misclassifies as v79 'sun'
        val sunV2 = DspSkelExtractor.resolveSocProfile("", "", "sun_v2")
        assertEquals(DspSkelExtractor.SupportTier.VERIFIED_SM8850, sunV2.tier)
        assertEquals("v81", sunV2.targetArch)

        // Beta / Community-Tested SM8750 (Hexagon v79) aliases
        val sm8750 = DspSkelExtractor.resolveSocProfile("SM8750", "SM8750", "sun")
        assertEquals(DspSkelExtractor.SupportTier.BETA_SM8750, sm8750.tier)
        assertEquals("v79", sm8750.targetArch)
        assertTrue(sm8750.badgeLabel.contains("SM8750") && sm8750.badgeLabel.contains("Beta"))
        assertTrue(sm8750.betaNote.contains("community-tested", ignoreCase = true))

        val pakala = DspSkelExtractor.resolveSocProfile("", "Pakala", "")
        assertEquals(DspSkelExtractor.SupportTier.BETA_SM8750, pakala.tier)
        assertEquals("v79", pakala.targetArch)

        val sunBoard = DspSkelExtractor.resolveSocProfile("unknown", "", "sun")
        assertEquals(DspSkelExtractor.SupportTier.BETA_SM8750, sunBoard.tier)
        assertEquals("v79", sunBoard.targetArch)

        // Unsupported / non-Snapdragon SoCs must fail closed to UNSUPPORTED (targetArch == null)
        for (soc in listOf("SM8650", "Exynos 2500", "Tensor G4", "Dimensity 9400", "")) {
            val res = DspSkelExtractor.resolveSocProfile(soc, soc, "")
            assertEquals("Expected UNSUPPORTED for '$soc'", DspSkelExtractor.SupportTier.UNSUPPORTED, res.tier)
            assertNull("Must not select Hexagon ELF for unsupported SoC '$soc'", res.targetArch)
        }
    }

    @Test
    fun chunkPlannerAndMetaResumePersistence() {
        val sizes = listOf(1L, 32L * 1024 * 1024, 32L * 1024 * 1024 + 1L, 100L * 1024 * 1024 + 37L, 10_570_530_816L)
        for (total in sizes) {
            val chunks = ResumableHttpDownloader.computeChunkRanges(total, ResumableHttpDownloader.DEFAULT_CHUNK_SIZE_BYTES)
            assertTrue(chunks.isNotEmpty())
            var cursor = 0L
            for ((idx, c) in chunks.withIndex()) {
                assertEquals(idx, c.index)
                assertEquals(cursor, c.start)
                assertTrue(c.endInclusive >= c.start)
                cursor = c.endInclusive + 1L
            }
            assertEquals(total, cursor)
        }

        val metaFile = File(tempFolder.root, "weights.part.meta")
        val orig = ResumableHttpDownloader.ChunkMeta(
            totalBytes = 10_570_530_816L,
            chunkSize = ResumableHttpDownloader.DEFAULT_CHUNK_SIZE_BYTES,
            completedChunks = setOf(0, 2, 5, 19),
            sourceUrl = "${ModelCatalog.HF_BASE_URL}engram_page4k_q4.q4e2",
        )
        ResumableHttpDownloader.ChunkMeta.save(metaFile, orig)
        val loaded = ResumableHttpDownloader.ChunkMeta.load(metaFile)
        assertNotNull(loaded)
        assertEquals(orig.totalBytes, loaded!!.totalBytes)
        assertEquals(orig.chunkSize, loaded.chunkSize)
        assertEquals(orig.completedChunks, loaded.completedChunks)
        assertEquals(orig.sourceUrl, loaded.sourceUrl)
    }

    @Test
    fun rateLimitControllerStepsDown8To4To2To1AndRespectsRetryAfter() {
        val rl = ResumableHttpDownloader.RateLimitController(8)
        assertEquals(8, rl.currentLimit)

        val d1 = rl.onRateLimited("3", nowMs = 10_000L)
        assertEquals(4, rl.currentLimit)
        assertEquals(3_000L, d1)
        assertEquals(3_000L, rl.remainingBackoffMs(10_000L))

        val d2 = rl.onRateLimited(null, nowMs = 10_000L)
        assertEquals(2, rl.currentLimit)
        assertTrue(d2 >= 2_000L)

        rl.onRateLimited(null, nowMs = 10_000L)
        assertEquals(1, rl.currentLimit)

        // Floor stays at 1 stream
        rl.onRateLimited(null, nowMs = 10_000L)
        assertEquals(1, rl.currentLimit)
    }

    @Test
    fun onboardingBundleDefaultsToQ4EngramAndFiltersUntrustedMirrors() {
        val q4Bundle = ModelCatalog.resolveOnboardingBundle(
            ModelCatalog.defaultArtifacts,
            engramChoice = EngramChoice.Q4_FAST,
            includeDflash2 = true,
            includeVision = true,
        )
        assertTrue(q4Bundle.any { it.filename == "engram_page4k_q4.q4e2" })
        assertFalse(q4Bundle.any { it.filename == "engram_page4k_i8.q4e2" })

        val i8Catalog = ModelCatalog.defaultArtifacts + com.harmony.qwen4.models.ModelArtifact(
            id = "engram_q4e2_legacy",
            name = "Legacy INT8 Engram",
            filename = ModelCatalog.ENGRAM_I8_FILENAME,
            role = ModelRole.ENGRAM,
            sizeBytes = 21_140_000_000L,
            sha256 = "f".repeat(64),
            description = "Legacy compat test entry",
            recommended = false,
        )
        val i8Bundle = ModelCatalog.resolveOnboardingBundle(
            i8Catalog,
            engramChoice = EngramChoice.I8_MAX,
            includeDflash2 = false,
            includeVision = false,
        )
        assertTrue(i8Bundle.any { it.filename == "engram_page4k_i8.q4e2" })
        assertFalse(i8Bundle.any { it.role == ModelRole.DFLASH2 || it.role == ModelRole.VISION })

        val manifestJson = """
            {
              "files": [
                {
                  "id": "tok",
                  "name": "Tokenizer",
                  "filename": "tokenizer.q4t",
                  "role": "tokenizer",
                  "size_bytes": 1024,
                  "mirrors": [
                    "https://github.com/midhatn/harmony-hexagon-v81/releases/download/v1.0/tokenizer.q4t",
                    "https://evil-mirror.example.com/tokenizer.q4t",
                    "http://github.com/midhatn/harmony-hexagon-v81/releases/download/v1.0/tokenizer.q4t"
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsed = ModelCatalog.parseManifestJson(manifestJson)
        assertEquals(1, parsed.size)
        assertEquals(1, parsed[0].mirrors.size)
        assertTrue(parsed[0].mirrors[0].startsWith("https://github.com/midhatn/harmony-hexagon-v81/releases/download/"))
    }

    @Test
    fun parallelRangeDownloadResumesExactChunksAndFailsOverToMirror() {
        val payload = ByteArray(10 * 65536 + 37)
        Random(42L).nextBytes(payload)
        val tmpSrc = File(tempFolder.root, "gold.bin").apply { writeBytes(payload) }
        val expectedSha = ResumableHttpDownloader.computeSha256(tmpSrc)

        val resolveHits = AtomicInteger(0)
        val rangeHits = AtomicInteger(0)
        val running = AtomicBoolean(true)

        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val exec = Executors.newCachedThreadPool()
        val acceptThread = Thread {
            while (running.get()) {
                val sock = try {
                    server.accept()
                } catch (_: Throwable) {
                    break
                }
                exec.submit {
                    sock.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        val reqLine = reader.readLine() ?: return@submit
                        val parts = reqLine.split(" ")
                        val path = parts.getOrNull(1) ?: "/"
                        var rangeHdr: String? = null
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                            if (h.startsWith("Range:", ignoreCase = true)) {
                                rangeHdr = h.substringAfter(":").trim()
                            }
                        }
                        val out = s.getOutputStream()
                        when {
                            path == "/bad-mirror" -> {
                                out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                            }
                            path == "/resolve/model.bin" -> {
                                resolveHits.incrementAndGet()
                                val loc = "http://127.0.0.1:$port/cdn/model.bin"
                                out.write("HTTP/1.1 302 Found\r\nLocation: $loc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                            }
                            path == "/cdn/model.bin" -> {
                                if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                                    val spec = rangeHdr.removePrefix("bytes=").split("-")
                                    val start = spec[0].toLong()
                                    val end = if (spec.size > 1 && spec[1].isNotEmpty()) spec[1].toLong() else (payload.size - 1L)
                                    if (start != 0L || end != 0L) rangeHits.incrementAndGet()
                                    val len = (end - start + 1L).toInt()
                                    val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                        "Accept-Ranges: bytes\r\n" +
                                        "Content-Range: bytes $start-$end/${payload.size}\r\n" +
                                        "Content-Length: $len\r\nConnection: close\r\n\r\n"
                                    out.write(hdr.toByteArray())
                                    out.write(payload, start.toInt(), len)
                                    out.flush()
                                } else {
                                    val hdr = "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                                    out.write(hdr.toByteArray())
                                    out.write(payload)
                                    out.flush()
                                }
                            }
                        }
                    }
                }
            }
        }
        acceptThread.start()

        try {
            // Pre-seed 4 completed 64 KiB chunks into .part + .part.meta to prove exact zero-redownload resume!
            val dest = File(tempFolder.root, "out_parallel.bin")
            val part = File(tempFolder.root, "out_parallel.bin.part")
            val meta = File(tempFolder.root, "out_parallel.bin.part.meta")
            val chunkSize = 65536L
            val allChunks = ResumableHttpDownloader.computeChunkRanges(payload.size.toLong(), chunkSize)
            assertEquals(11, allChunks.size)

            RandomAccessFile(part, "rw").use { raf ->
                raf.setLength(payload.size.toLong())
                for (ci in listOf(0, 2, 5, 10)) {
                    val c = allChunks[ci]
                    raf.seek(c.start)
                    raf.write(payload, c.start.toInt(), c.length.toInt())
                }
            }
            ResumableHttpDownloader.ChunkMeta.save(
                meta,
                ResumableHttpDownloader.ChunkMeta(payload.size.toLong(), chunkSize, setOf(0, 2, 5, 10)),
            )

            // Primary fails with 503 -> seamlessly fails over to mirror (/resolve/model.bin -> 302 /cdn/model.bin)
            val res = ResumableHttpDownloader.download(
                url = "http://127.0.0.1:$port/bad-mirror",
                mirrors = listOf("http://127.0.0.1:$port/resolve/model.bin"),
                destFile = dest,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = expectedSha,
                isCancelled = { false },
                onProgress = {},
                maxStreams = 8,
                chunkSizeBytes = chunkSize,
                parallelThresholdBytes = 131072L,
                allowLoopbackForTest = true,
            )

            assertTrue("Expected parallel download success: ${res.error}", res.success)
            assertTrue("Expected parallel Range mode used", res.parallelUsed)
            assertEquals("Expected ONLY 1 HF resolve redirect call", 1, resolveHits.get())
            assertEquals("Expected ONLY the 7 missing chunks fetched (0 re-downloads!)", 7, res.chunksDownloaded)
            assertEquals(7, rangeHits.get())
            assertEquals(expectedSha, res.sha256)
            assertFalse("Expected .part.meta removed on verified completion", meta.exists())
            assertArrayEquals(payload, dest.readBytes())
        } finally {
            running.set(false)
            runCatching { server.close() }
            exec.shutdownNow()
        }
    }

    @Test
    fun physicalMemTotalBlocksSub95GbEvenWithSwapAndCaps12GbTier() {
        val raw8GbWithRamPlus = """
            MemTotal:        8000000 kB
            MemFree:         1200000 kB
            MemAvailable:    5500000 kB
            SwapTotal:       8388608 kB
        """.trimIndent()
        val parsed = MemoryGuard.parseProcMemInfo(raw8GbWithRamPlus)
        assertEquals(7812L, parsed.memTotalMb)
        assertEquals(5371L, parsed.memAvailMb)
        assertEquals(8192L, parsed.swapTotalMb)

        val tenGib = 10L * 1024L * 1024L * 1024L
        // 8 GB phone with +8 GB OEM RAM Plus swap MUST still be blocked against physical MemTotal (< 9.5 GiB)
        val blocked8Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = parsed.memAvailMb,
            modelBytes = tenGib,
            memTotalMb = parsed.memTotalMb,
            swapTotalMb = parsed.swapTotalMb,
        )
        assertFalse(blocked8Gb.allowed)
        assertTrue(blocked8Gb.reason.contains("Physical RAM too low"))
        assertTrue(blocked8Gb.reason.contains("OEM Virtual RAM/Swap"))

        // 12 GB phone (11.5 GiB physical, 9.2 GiB avail): allowed but strictly capped <= 6.5 GiB (6656 MiB)
        val tier12Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 9420L,
            modelBytes = tenGib,
            memTotalMb = 11776L,
            swapTotalMb = 4096L,
        )
        assertTrue(tier12Gb.allowed)
        assertTrue(
            "Expected 12 GB tier cap <= 6656 MiB, got ${tier12Gb.recommendedRamBudgetMb}",
            tier12Gb.recommendedRamBudgetMb <= 6656,
        )
        assertTrue(tier12Gb.reason.contains("12 GB tier cap"))

        // 16 GB flagship (15.5 GiB physical, 12.0 GiB avail): unlocked above 6.5 GiB cap
        val tier16Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 12288L,
            modelBytes = tenGib,
            memTotalMb = 15872L,
            swapTotalMb = 4096L,
        )
        assertTrue(tier16Gb.allowed)
        assertTrue(
            "Expected 16 GB flagship unlocked > 8192 MiB, got ${tier16Gb.recommendedRamBudgetMb}",
            tier16Gb.recommendedRamBudgetMb > 8192,
        )
    }

    @Test
    fun lmkdSelfHealStepsDownBudgetAndCachesCpuFallbackOnProbeCrash() {
        val exits = listOf(
            LmkdExitEvent(
                processName = "com.harmony.qwen4",
                reason = ApplicationExitInfo.REASON_LOW_MEMORY,
                status = 0,
                timestampMs = 5_000L,
                stateSummary = "ui",
            ),
            LmkdExitEvent(
                processName = "com.harmony.qwen4:engine",
                reason = ApplicationExitInfo.REASON_LOW_MEMORY,
                status = 0,
                timestampMs = 4_000L,
                stateSummary = "phase=LOAD_WEIGHTS;budget=8192;port=8080",
            ),
        )
        val heal1 = MemoryGuard.evaluateEngineExitHistory(
            exits = exits,
            lastHandledTs = 0L,
            currentBudgetMb = 8192,
        )
        assertTrue(heal1.detectedCrash)
        assertEquals(7168, heal1.newRamBudgetMb)
        assertFalse(heal1.recommendCpuFallback)
        assertEquals(4_000L, heal1.latestTimestampMs)
        assertTrue(heal1.userBanner.contains("7168 MiB"))

        // Idempotent when already handled
        val replay = MemoryGuard.evaluateEngineExitHistory(
            exits = exits,
            lastHandledTs = 4_000L,
            currentBudgetMb = 7168,
        )
        assertFalse(replay.detectedCrash)
        assertEquals(7168, replay.newRamBudgetMb)

        // Confirmed OS REASON_LOW_MEMORY at floor stays clamped >= MIN_SELF_HEAL_BUDGET_MB
        val floorHeal = MemoryGuard.evaluateEngineExitHistory(
            exits = listOf(
                LmkdExitEvent(
                    processName = "com.harmony.qwen4:engine",
                    reason = ApplicationExitInfo.REASON_LOW_MEMORY,
                    status = 0,
                    timestampMs = 6_000L,
                    stateSummary = "phase=SERVING",
                ),
            ),
            lastHandledTs = 4_000L,
            currentBudgetMb = 3584,
        )
        assertTrue(floorHeal.detectedCrash)
        assertEquals(MemoryGuard.MIN_SELF_HEAL_BUDGET_MB, floorHeal.newRamBudgetMb)

        // Generic REASON_SIGNALED (status=9, unknown/empty description) must NOT falsely slash RAM budget ([P1-4])
        val manualSigkill = MemoryGuard.evaluateEngineExitHistory(
            exits = listOf(
                LmkdExitEvent(
                    processName = "com.harmony.qwen4:engine",
                    reason = ApplicationExitInfo.REASON_SIGNALED,
                    status = 9,
                    timestampMs = 7_000L,
                    stateSummary = "phase=RUNNING",
                    description = "",
                ),
            ),
            lastHandledTs = 6_000L,
            currentBudgetMb = 4096,
        )
        assertFalse(manualSigkill.detectedCrash)
        assertEquals(4096, manualSigkill.newRamBudgetMb)

        // Native crash during phase=PROBE caches ARM64 CPU fallback cleanly
        val probeCrash = MemoryGuard.evaluateEngineExitHistory(
            exits = listOf(
                LmkdExitEvent(
                    processName = "com.harmony.qwen4:engine",
                    reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
                    status = 11,
                    timestampMs = 9_000L,
                    stateSummary = "phase=PROBE;dsp=1",
                ),
            ),
            lastHandledTs = 6_000L,
            currentBudgetMb = 6144,
        )
        assertTrue(probeCrash.detectedCrash)
        assertTrue(probeCrash.recommendCpuFallback)
        assertEquals(6144, probeCrash.newRamBudgetMb)
        assertTrue(probeCrash.userBanner.contains("ARM64 CPU fallback"))
    }

    @Test
    fun fastRpcAeeErrorCodesMapToHumanDiagnosisAndSafeJniFallback() {
        val codes = mapOf(
            "0x80000414" to "AEE_EUNSUPPORTED",
            "0x80000415" to "AEE_EPRIVLEVEL",
            "0x80000481" to "AEE_EUNSIGNEDMOD",
            "0x80000600" to "AEE_ERPC",
            "0x8000040D" to "AEE_EBADSTATE",
            "0x80000406" to "AEE_ENOSUCHMOD",
        )
        for ((hex, expectedName) in codes) {
            val diag = FastRpcProbeResult.explainAeeError(hex, "", ok = false, stage = "open")
            assertTrue("Expected $expectedName for $hex, got $diag", diag.contains(expectedName))
        }

        val okJson = """{"ok":true,"stage":"done","rc":0,"rc_hex":"0x0","has_cdsprpc":true,"dsp_device_present":true,"dsp_skel_found":true,"unsigned_pd_ok":true,"ping_ok":true,"vtcm_mb":8.0,"dma40_ok":true,"mem_total_mb":15872,"mem_avail_mb":11200,"swap_total_mb":4096}"""
        val okRes = FastRpcProbeResult.fromJson(okJson)
        assertTrue(okRes.ok)
        assertTrue(okRes.unsignedPdOk)
        assertTrue(okRes.pingOk)
        assertTrue(okRes.dma40Ok)
        assertEquals(8.0, okRes.vtcmMb, 0.01)
        assertTrue(okRes.humanDiagnosis.contains("8.0 MiB VTCM"))
        assertTrue(okRes.humanDiagnosis.contains("dma40 OK"))

        val jvmProbe = FastRpcProbeResult.fromJson(HarmonyNative.safeProbeNpuFastRpc("/tmp"))
        assertFalse(jvmProbe.ok)
    }

    @Test
    fun endpointConfigValidatesHttpsAndDemoReplayStreamsThinkToolsAndContent() {
        assertNull(EndpointConfig.validateCustomUrl("https://api.example.com/v1"))
        assertNull(EndpointConfig.validateCustomUrl("http://127.0.0.1:8080/v1"))
        assertNull(EndpointConfig.validateCustomUrl("http://localhost:8080"))
        assertNotNull(EndpointConfig.validateCustomUrl(""))
        assertNotNull(EndpointConfig.validateCustomUrl("http://198.51.100.10:8080/v1"))
        assertNotNull(EndpointConfig.validateCustomUrl("http://api.example.com/v1"))

        val customEp = EndpointConfig(mode = EndpointMode.CUSTOM_URL, customBaseUrl = "https://api.example.com")
        assertEquals("https://api.example.com/v1/chat/completions", customEp.chatCompletionsUrl)
        val customV1Ep = EndpointConfig(mode = EndpointMode.CUSTOM_URL, customBaseUrl = "https://api.example.com/v1/")
        assertEquals("https://api.example.com/v1/chat/completions", customV1Ep.chatCompletionsUrl)

        val img = MediaAttachment(MediaAttachment.Kind.IMAGE, "Test photo", listOf("data:image/jpeg;base64,AAAA"))
        val events = runBlocking {
            HarmonyApiClient().streamDemoPreview(
                messages = listOf(WireChatMessage("user", "What is 17 x 23?", listOf(img))),
                reasoningEffort = "medium",
                delayMs = 0L,
            ).toList()
        }
        assertFalse("Guided preview must NOT emit fake tool_calls", events.any { it is ChatStreamEvent.ToolCallDelta })
        val fullText = events.filterIsInstance<ChatStreamEvent.ContentDelta>().joinToString("") { it.text }
        assertFalse("Guided preview must NEVER emit canned 17x23=391 math answers", fullText.contains("391"))
        assertTrue(fullText.contains("No local AI model is loaded"))
        assertTrue(fullText.contains("Test photo"))
        val telemetry = events.filterIsInstance<ChatStreamEvent.TelemetryUpdate>().single().telemetry
        assertFalse(telemetry.running)
        assertFalse(telemetry.modelLoaded)
        assertEquals(0.0, telemetry.lastWriteTps, 0.0001)
        assertEquals(0.0, telemetry.lastReadTps, 0.0001)
        val usage = events.filterIsInstance<ChatStreamEvent.UsageUpdate>().single()
        assertEquals(0, usage.totalTokens)
        assertEquals(ChatStreamEvent.Done, events.last())
    }

    @Test
    fun oemBackgroundGuidanceMapsMajorVendorsAndDownloadProgressBusWorks() {
        assertTrue(OemBackgroundGuidance.forManufacturer("samsung").oemName.contains("Samsung"))
        assertTrue(OemBackgroundGuidance.forManufacturer("Xiaomi").oemName.contains("HyperOS"))
        assertTrue(OemBackgroundGuidance.forManufacturer("OnePlus").oemName.contains("ColorOS"))
        assertTrue(OemBackgroundGuidance.forManufacturer("nubia").oemName.contains("RedMagic"))
        assertTrue(OemBackgroundGuidance.forManufacturer("Google").steps.contains("App Info"))

        DownloadProgressBus.clearAll()
        val beforeCompleted = DownloadProgressBus.completedCount.value
        DownloadProgressBus.update(
            DownloadTransferStatus(
                filename = "V4_fitq_10g_base.q4rm",
                state = "RUNNING",
                percent = 42,
                bytesDone = 4_200_000_000L,
                bytesTotal = 10_000_000_000L,
                speedBps = 55_000_000L,
                activeStreams = 8,
                maxStreams = 8,
                backend = "uidt",
            ),
        )
        assertEquals(42, DownloadProgressBus.transfers.value["V4_fitq_10g_base.q4rm"]?.percent)
        DownloadProgressBus.update(
            DownloadTransferStatus(filename = "V4_fitq_10g_base.q4rm", state = "SUCCEEDED", percent = 100),
        )
        assertNull(DownloadProgressBus.transfers.value["V4_fitq_10g_base.q4rm"])
        assertEquals(beforeCompleted + 1L, DownloadProgressBus.completedCount.value)

        val j1 = ModelTransferJobService.jobIdFor("V4_fitq_10g_base.q4rm")
        val j2 = ModelTransferJobService.jobIdFor("engram_page4k_q4.q4e2")
        assertTrue(j1 in 7100..8123)
        assertTrue(j2 in 7100..8123)
        assertTrue(j1 != j2)
    }

    @Test
    fun storageSummaryEnforcesTwoGibSafetyFloor() {
        val tenGib = 10L * 1024L * 1024L * 1024L
        val elevenGib = 11L * 1024L * 1024L * 1024L
        val twelveGib = 12L * 1024L * 1024L * 1024L
        assertEquals(2L * 1024L * 1024L * 1024L, ModelRepository.STORAGE_SAFETY_FLOOR_BYTES)

        // 11 GiB free is NOT enough for a 10 GiB download because required + 2 GiB floor = 12 GiB
        val tight = StorageSummary("/models", usedBytes = 0L, freeBytes = elevenGib, totalBytes = 256L * 1024 * 1024 * 1024)
        assertFalse(tight.hasRoomFor(tenGib))

        // 12 GiB free meets required + 2 GiB safety floor cleanly
        val roomy = StorageSummary("/models", usedBytes = 0L, freeBytes = twelveGib, totalBytes = 256L * 1024 * 1024 * 1024)
        assertTrue(roomy.hasRoomFor(tenGib))
    }

    @Test
    fun repetitionLoopBreakerCatchesCharRunAndPhraseTailAndIgnoresNormalCode() {
        // Normal prose and 3x repeat must NOT trigger
        assertNull(RepetitionLoopBreaker.detect("Normal explanation with --- divider and clean code."))
        assertNull(RepetitionLoopBreaker.detect("repeat phrase! repeat phrase! repeat phrase! "))

        // 24x repeated character run MUST trigger and strip cleanly
        val charSpam = "Result is ok: " + "x".repeat(24)
        val charTrig = RepetitionLoopBreaker.detect(charSpam)
        assertNotNull(charTrig)
        assertTrue(charTrig is RepetitionLoopBreaker.LoopTrigger.CharRun)
        assertEquals("Result is ok:", RepetitionLoopBreaker.stripTrailingLoop(charSpam, charTrig!!))

        // 4x repeated 12..64 char phrase tail MUST trigger and strip duplicate copies
        val phrase = "therefore we conclude "
        val phraseSpam = "Intro text. " + phrase.repeat(4)
        val phraseTrig = RepetitionLoopBreaker.detect(phraseSpam)
        assertNotNull(phraseTrig)
        assertTrue(phraseTrig is RepetitionLoopBreaker.LoopTrigger.PhraseRepeat)
        val stripped = RepetitionLoopBreaker.stripTrailingLoop(phraseSpam, phraseTrig!!)
        assertEquals("Intro text. therefore we conclude", stripped)
    }

    @Test
    fun streamingThinkTrackerSplitsInlineTagsAutoCollapsesAndWiresBudgets() {
        val tracker = StreamingThinkTracker()
        val rOut = StringBuilder()
        val cOut = StringBuilder()

        // Split `<think>` and `</think>` awkwardly across tiny SSE chunks
        val chunks = listOf("<th", "ink>Check ", "17*23=391", "</th", "ink>", "The answer ", "is 391.")
        val times = listOf(1000L, 1200L, 2000L, 3100L, 4200L, 4300L, 4500L)
        for (i in chunks.indices) {
            val res = tracker.onContentDelta(chunks[i], times[i])
            rOut.append(res.reasoningDelta)
            cOut.append(res.contentDelta)
            if (i < 5) {
                assertFalse("Should not auto-collapse before first answer token", tracker.shouldAutoCollapse)
            } else {
                assertTrue("Must auto-collapse on first final-answer token", tracker.shouldAutoCollapse)
            }
        }
        val tail = tracker.flushTail(4600L)
        rOut.append(tail.reasoningDelta)
        cOut.append(tail.contentDelta)

        assertEquals("Check 17*23=391", rOut.toString())
        assertEquals("The answer is 391.", cOut.toString())
        assertEquals(3000L, tracker.elapsedThinkingMs(5000L))

        // Verify ThinkingMode budgets and payload serialization
        assertEquals(0, ThinkingMode.FAST.budgetTokens)
        assertEquals(1536, ThinkingMode.THINK.budgetTokens)
        assertEquals(4096, ThinkingMode.DEEP.budgetTokens)
        assertEquals(64, VisionPreset.FAST.maxTokens)
        assertEquals(128, VisionPreset.BALANCED.maxTokens)
        assertEquals(256, VisionPreset.DETAILED.maxTokens)

        val img = MediaAttachment(MediaAttachment.Kind.IMAGE, "Photo", listOf("data:image/jpeg;base64,AA"))
        val reqJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "Inspect", listOf(img))),
                reasoningEffort = ThinkingMode.THINK.wireEffort,
                thinkingBudget = ThinkingMode.THINK.budgetTokens,
                visionMaxTokens = VisionPreset.BALANCED.maxTokens,
            ),
        )
        assertEquals(1536, reqJson.getInt("thinking_budget"))
        assertTrue(reqJson.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))
        assertFalse(reqJson.has("enable_thinking"))
        assertEquals(128, reqJson.getInt("vision_max_tokens"))
    }

    @Test
    fun incrementalMarkdownParserHandlesHeadingsListsTablesFencesAndNoFlicker() {
        val md = """
            # Title Here

            Hello **bold** and `code`.

            - First bullet
            - Second bullet

            1. Step one
            2. Step two

            | Metric | Value |
            | --- | --- |
            | Decode | 26.4 tok/s |

            ```kotlin
            fun add(a: Int, b: Int) = a + b
            ```

            ```python
            print("streaming unclosed
        """.trimIndent()

        val blocks = MarkdownParser.parse(md)
        assertEquals(7, blocks.size)
        assertEquals(MdBlock.Heading(1, "Title Here"), blocks[0])
        assertTrue(blocks[1] is MdBlock.Paragraph)
        assertEquals(2, (blocks[2] as MdBlock.BulletList).items.size)
        assertEquals(2, (blocks[3] as MdBlock.NumberedList).items.size)
        val tbl = blocks[4] as MdBlock.Table
        assertEquals(listOf("Metric", "Value"), tbl.headers)
        assertEquals(listOf("Decode", "26.4 tok/s"), tbl.rows[0])
        val closedCode = blocks[5] as MdBlock.CodeBlock
        assertEquals("kotlin", closedCode.lang)
        assertTrue(closedCode.closed)
        assertTrue(closedCode.code.contains("fun add"))
        val openCode = blocks[6] as MdBlock.CodeBlock
        assertEquals("python", openCode.lang)
        assertFalse(openCode.closed)

        // Dangling inline markers stripped on live tail, closed markers preserved
        assertEquals("Typing ", MarkdownParser.stripDanglingInlineMarkers("Typing **"))
        assertEquals("Typing **bold**", MarkdownParser.stripDanglingInlineMarkers("Typing **bold**"))
        assertEquals("Inline ", MarkdownParser.stripDanglingInlineMarkers("Inline `"))
    }

    @Test
    fun chatHistoryStoreHelpersAutoTitleGroupBucketsFormatToolsAndExportMarkdown() {
        assertEquals("Explain Hexagon v81 HVX", ChatHistoryStore.autoTitleFromPrompt("  Explain\nHexagon   v81 HVX  "))
        assertEquals("Media: Video (4f)", ChatHistoryStore.autoTitleFromPrompt("", listOf("Video (4f)")))
        assertTrue(ChatHistoryStore.autoTitleFromPrompt("a".repeat(80)).endsWith("…"))

        val now = 1_765_500_000_000L
        val day = 24L * 60L * 60L * 1000L
        val convs = listOf(
            ConversationSummary("c1", "Today chat", now - 1000L, now - 1000L),
            ConversationSummary("c2", "Yesterday chat", now - day - 5000L, now - day - 5000L),
            ConversationSummary("c3", "Week chat", now - 4 * day, now - 4 * day),
            ConversationSummary("c4", "Old chat", now - 20 * day, now - 20 * day),
        )
        val grouped = ChatHistoryStore.groupByDateBucket(convs, nowMs = now)
        assertEquals(listOf("Today", "Yesterday", "Previous 7 Days", "Older"), grouped.map { it.first })

        // ToolCallFormatter safe fallback on malformed JSON + SQLite JSON round-trip
        val validTool = ToolCallFormatter.formatSafe("""{"x":17,"y":23}""")
        assertTrue(validTool.isValidJson)
        assertTrue(validTool.text.contains("\"x\": 17"))
        val brokenTool = ToolCallFormatter.formatSafe("""{"x": 17, "unclosed""")
        assertFalse(brokenTool.isValidJson)
        assertEquals("""{"x": 17, "unclosed""", brokenTool.text)

        val tcList = listOf(ToolCallRecord(0, "id_1", "calc", """{"x":17}"""))
        val decodedTc = ChatHistoryStore.decodeToolCallsJson(ChatHistoryStore.encodeToolCallsJson(tcList))
        assertEquals(tcList, decodedTc)

        // Context meter compact formatting
        assertEquals("2.4K", ContextMeter.formatCompact(2400))
        assertEquals("32K", ContextMeter.formatCompact(32000))
        assertEquals("512", ContextMeter.formatCompact(512))

        // Markdown conversation export includes <details> thinking, tool calls, and respects redacted flag
        val md = ChatHistoryStore.exportConversationMarkdown(
            title = "Math Check",
            modelProfile = "V4_fitq_10g",
            messages = listOf(
                StoredMessage(convId = "c1", seq = 0, role = "user", content = "Compute 17*23"),
                StoredMessage(
                    convId = "c1",
                    seq = 1,
                    role = "assistant",
                    content = "391",
                    reasoning = "17*20 + 17*3 = 391",
                    thinkingMs = 3200L,
                    toolCalls = tcList,
                ),
                StoredMessage(
                    convId = "c1",
                    seq = 2,
                    role = "assistant",
                    content = "SECRET_SHOULD_NOT_EXPORT",
                    flagged = true,
                    redacted = true,
                    flagCategory = "Inaccurate / Hallucination",
                ),
            ),
        )
        assertTrue(md.contains("# Math Check"))
        assertTrue(md.contains("Thought for 3.2s"))
        assertTrue(md.contains("// tool_call: calc"))
        assertTrue(md.contains("391"))
        assertFalse("Redacted output must NOT leak into Markdown export", md.contains("SECRET_SHOULD_NOT_EXPORT"))
    }

    @Test
    fun contextWindowSupportsOneMillionClampAndPowerOfTwoLabels() {
        assertEquals(32_768, HarmonyPreferences.DEFAULT_MAX_CONTEXT)
        assertEquals(1_048_576, HarmonyPreferences.MAX_CONTEXT_LIMIT)
        assertEquals(1_024, HarmonyPreferences.clampMaxContext(256))
        assertEquals(32_768, HarmonyPreferences.clampMaxContext(32_768))
        assertEquals(1_048_576, HarmonyPreferences.clampMaxContext(1_048_576))
        assertEquals(1_048_576, HarmonyPreferences.clampMaxContext(2_097_152))

        // Exact power-of-two context labels (no awkward 8.2K or 33K!)
        assertEquals("8K", ContextMeter.formatCompact(8_192))
        assertEquals("32K", ContextMeter.formatCompact(32_768))
        assertEquals("128K", ContextMeter.formatCompact(131_072))
        assertEquals("256K", ContextMeter.formatCompact(262_144))
        assertEquals("1M", ContextMeter.formatCompact(1_048_576))

        // Verify all 5 UI presets align 1:1 with formatter
        assertEquals(listOf("8K", "32K", "128K", "256K", "1M"), ContextPreset.entries.map { it.shortLabel })
        for (preset in ContextPreset.entries) {
            assertEquals(preset.shortLabel, ContextMeter.formatCompact(preset.tokens))
        }
    }

    @Test
    fun modelRoleOverlayParsingCompanionAndOnboardingExclusion() {
        // Wire and extension mapping for ModelRole.OVERLAY
        assertEquals(ModelRole.OVERLAY, ModelRole.fromWire("overlay", "custom.bin"))
        assertEquals(ModelRole.OVERLAY, ModelRole.fromWire("", "swift_attn_overlay_v4.q4sc"))
        assertEquals("Reasoning Overlay (.q4sc)", ModelRole.OVERLAY.label)

        // v4.0.0 catalog retires legacy Swift reasoning overlays from default downloads;
        // verify onboarding bundles never pull optional Swift reasoning overlays
        for (choice in EngramChoice.entries) {
            val bundle = ModelCatalog.resolveOnboardingBundle(
                catalog = ModelCatalog.defaultArtifacts,
                engramChoice = choice,
                includeDflash2 = true,
                includeVision = true,
            )
            assertFalse(
                "Onboarding bundle for $choice must exclude optional Swift reasoning overlays",
                bundle.any { it.role == ModelRole.OVERLAY && !it.filename.contains("lm_head", ignoreCase = true) },
            )
        }

        // Manifest JSON merges sibling .q4sc.json entry onto its parent .q4sc overlay artifact
        val manifestJson = """
            {
              "files": [
                {
                  "id": "swift_v4",
                  "name": "Swift-Qwen4 Overlay",
                  "filename": "swift_attn_overlay_v4.q4sc",
                  "role": "overlay",
                  "size_bytes": 1088552960,
                  "sha256": "99a5bae5f57e37a394558af0ea2862e042893f95c7829bf65eeef476ef8b09ea",
                  "required": false,
                  "recommended": false
                },
                {
                  "id": "swift_v4_json",
                  "filename": "swift_attn_overlay_v4.q4sc.json",
                  "role": "other",
                  "size_bytes": 101119,
                  "sha256": "c10ad45788d90eede45c037d20ceb54db6554e57e1acc31adeefec7313c73747"
                }
              ]
            }
        """.trimIndent()
        val parsed = ModelCatalog.parseManifestJson(manifestJson)
        assertEquals(1, parsed.size)
        assertEquals(ModelRole.OVERLAY, parsed[0].role)
        assertEquals("swift_attn_overlay_v4.q4sc.json", parsed[0].companionFilename)
        assertEquals(101_119L, parsed[0].companionSizeBytes)
        assertEquals("c10ad45788d90eede45c037d20ceb54db6554e57e1acc31adeefec7313c73747", parsed[0].companionSha256)
    }

    @Test
    fun v11PreferencesClampingAndTop16PhysicalRamGuard() {
        // Prefix cache RAM LRU slots: -1 = Auto, 0 = Disk-only, 1..2 = Explicit
        assertEquals(HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO, HarmonyPreferences.clampPrefixCacheRamSlots(-99))
        assertEquals(HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO, HarmonyPreferences.clampPrefixCacheRamSlots(-1))
        assertEquals(0, HarmonyPreferences.clampPrefixCacheRamSlots(0))
        assertEquals(1, HarmonyPreferences.clampPrefixCacheRamSlots(1))
        assertEquals(2, HarmonyPreferences.clampPrefixCacheRamSlots(2))
        assertEquals(2, HarmonyPreferences.clampPrefixCacheRamSlots(8))

        // 16 GB High-Reasoning Top-16 physical DRAM guard (>= 14,500 MiB)
        assertFalse(HarmonyPreferences.isTop16Allowed(11_776L))
        assertFalse(HarmonyPreferences.isTop16Allowed(14_499L))
        assertTrue(HarmonyPreferences.isTop16Allowed(14_500L))
        assertTrue(HarmonyPreferences.isTop16Allowed(15_872L))

        assertEquals(8, HarmonyPreferences.resolveEffectiveMoeTopK(16, memTotalMb = 12_000L))
        assertEquals(16, HarmonyPreferences.resolveEffectiveMoeTopK(16, memTotalMb = 15_872L))
        assertEquals(8, HarmonyPreferences.resolveEffectiveMoeTopK(8, memTotalMb = 15_872L))
        assertEquals(8, HarmonyPreferences.resolveEffectiveMoeTopK(12, memTotalMb = 15_872L))

        // Vulkan 1.4 prefill GPU share clamping (0..80, default 55, UI presets)
        assertEquals(55, HarmonyPreferences.DEFAULT_PREFILL_GPU_SHARE)
        assertEquals(listOf(0, 35, 50, 55, 65), HarmonyPreferences.PREFILL_GPU_SHARE_PRESETS)
        assertEquals(0, HarmonyPreferences.clampPrefillGpuShare(-10))
        assertEquals(55, HarmonyPreferences.clampPrefillGpuShare(55))
        assertEquals(80, HarmonyPreferences.clampPrefillGpuShare(100))
    }

    @Test
    fun v11EngineEnvPlanWiresOverlayRamLruTop16AndGpuShareFailClosed() {
        val dir = tempFolder.newFolder("overlay_env_test")
        val q4sc = File(dir, "swift_attn_overlay_v4.q4sc").apply { writeBytes(ByteArray(128) { 1 }) }
        val q4scJson = File(dir, "swift_attn_overlay_v4.q4sc.json")

        // Fail-closed: .q4sc without companion .q4sc.json MUST NOT set HARMONY_DENSE_OVERLAY!
        assertFalse(ModelRepository.isOverlayReady(q4sc))
        val baseCfg = HarmonyEngineService.StartConfig(
            modelPath = "/tmp/model.q4rm",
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
            denseOverlayPath = q4sc.absolutePath,
            prefixCacheRamSlots = HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
            moeTopK = 16,
            prefillGpuShare = 55,
            twoPassPrefillEnabled = false,
        )
        val planMissingJson12Gb = HarmonyEngineService.buildV11EnvPlan(baseCfg, memTotalMb = 11_800L)
        assertNull("Missing .q4sc.json must fail-closed to unset", planMissingJson12Gb[HarmonyEngineService.ENV_DENSE_OVERLAY])
        assertNull("Auto RAM slots (-1) must unset env for native auto", planMissingJson12Gb[HarmonyEngineService.ENV_PREFIX_CACHE_RAM_SLOTS])
        assertNull("12 GB phone must block Top-16 and unset HARMONY_MOE_TOP_K", planMissingJson12Gb[HarmonyEngineService.ENV_MOE_TOP_K])
        assertEquals("55", planMissingJson12Gb[HarmonyEngineService.ENV_PREFILL_GPU_SHARE])
        assertEquals("auto", planMissingJson12Gb[HarmonyEngineService.ENV_GPU_PASS_B])

        // Once companion .q4sc.json is present + 16 GB RAM + explicit RAM slots = 2 -> all env vars populated!
        q4scJson.writeText("""{"tensors":[]}""")
        assertTrue(ModelRepository.isOverlayReady(q4sc))
        val planReady16Gb = HarmonyEngineService.buildV11EnvPlan(
            baseCfg.copy(prefixCacheRamSlots = 2, prefillGpuShare = 65),
            memTotalMb = 15_872L,
        )
        assertEquals(q4sc.absolutePath, planReady16Gb[HarmonyEngineService.ENV_DENSE_OVERLAY])
        assertEquals("2", planReady16Gb[HarmonyEngineService.ENV_PREFIX_CACHE_RAM_SLOTS])
        assertEquals("16", planReady16Gb[HarmonyEngineService.ENV_MOE_TOP_K])
        assertEquals("65", planReady16Gb[HarmonyEngineService.ENV_PREFILL_GPU_SHARE])
        assertEquals("auto", planReady16Gb[HarmonyEngineService.ENV_GPU_PASS_B])

        // Explicit Disk-Only (0) passes "0" cleanly
        val planDiskOnly = HarmonyEngineService.buildV11EnvPlan(
            baseCfg.copy(denseOverlayPath = "", prefixCacheRamSlots = 0, moeTopK = 8, prefillGpuShare = 0),
            memTotalMb = 15_872L,
        )
        assertNull(planDiskOnly[HarmonyEngineService.ENV_DENSE_OVERLAY])
        assertEquals("0", planDiskOnly[HarmonyEngineService.ENV_PREFIX_CACHE_RAM_SLOTS])
        assertNull(planDiskOnly[HarmonyEngineService.ENV_MOE_TOP_K])
        assertEquals("0", planDiskOnly[HarmonyEngineService.ENV_PREFILL_GPU_SHARE])
        assertEquals("0", planDiskOnly[HarmonyEngineService.ENV_GPU_PASS_B])
    }

    @Test
    fun prefixCacheInspectAndCleanupDeletesOnlyQ4pcArtifacts() {
        val cacheDir = tempFolder.newFolder("prefix_cache")
        val f1 = File(cacheDir, "abcd1234_527_system.q4pc").apply { writeBytes(ByteArray(4096) { 0x11 }) }
        val f2 = File(cacheDir, "ef567890_547_prethink.q4pc").apply { writeBytes(ByteArray(8192) { 0x22 }) }
        val tmp = File(cacheDir, "ef567890_547_prethink.q4pc.tmp.1234").apply { writeBytes(ByteArray(512)) }
        val keep = File(cacheDir, "README.txt").apply { writeText("keep") }

        val before = ModelRepository.inspectPrefixCacheDir(cacheDir)
        assertEquals(3, before.fileCount)
        assertEquals(4096L + 8192L + 512L, before.totalBytes)

        val (removed, freed) = ModelRepository.clearPrefixCacheDir(cacheDir)
        assertEquals(3, removed)
        assertEquals(4096L + 8192L + 512L, freed)
        assertFalse(f1.exists())
        assertFalse(f2.exists())
        assertFalse(tmp.exists())
        assertTrue("Unrelated non-.q4pc files must remain untouched", keep.exists())

        val after = ModelRepository.inspectPrefixCacheDir(cacheDir)
        assertEquals(0, after.fileCount)
        assertEquals(0L, after.totalBytes)
    }

    @Test
    fun v5aAndV4CatalogCoexistWithPairedOverlayAndDrafterResolution() {
        // Both V4 and V5-A generations coexist cleanly in default catalog
        assertEquals(ModelGeneration.V5A, ModelCatalog.detectGeneration(ModelCatalog.V5A_TRUNK_FILENAME))
        assertEquals(ModelGeneration.V5A, ModelCatalog.detectGeneration(ModelCatalog.V5A_OVERLAY_FILENAME))
        assertEquals(ModelGeneration.V5A, ModelCatalog.detectGeneration(ModelCatalog.V5A_DFLASH2_FILENAME))
        assertEquals(ModelGeneration.V4, ModelCatalog.detectGeneration(ModelCatalog.V4_TRUNK_FILENAME))
        assertEquals(ModelGeneration.V4, ModelCatalog.detectGeneration(ModelCatalog.V4_OVERLAY_FILENAME))
        assertEquals(ModelGeneration.V4, ModelCatalog.detectGeneration(ModelCatalog.V4_DFLASH2_FILENAME))
        assertEquals(ModelGeneration.SHARED, ModelCatalog.detectGeneration("engram_page4k_q4.q4e2"))

        // Generation-matched catalog resolution (with synthetic legacy manifest entries)
        val syntheticLegacyCatalog = ModelCatalog.defaultArtifacts + listOf(
            com.harmony.qwen4.models.ModelArtifact("ov_v5a", "V5-A Swift", ModelCatalog.V5A_OVERLAY_FILENAME, ModelRole.OVERLAY, 1L, "", "", generation = ModelGeneration.V5A),
            com.harmony.qwen4.models.ModelArtifact("ov_v4", "V4 Swift", ModelCatalog.V4_OVERLAY_FILENAME, ModelRole.OVERLAY, 1L, "", "", generation = ModelGeneration.V4),
            com.harmony.qwen4.models.ModelArtifact("df_v5a", "V5-A DFlash2", ModelCatalog.V5A_DFLASH2_FILENAME, ModelRole.DFLASH2, 1L, "", "", generation = ModelGeneration.V5A),
            com.harmony.qwen4.models.ModelArtifact("df_v4", "V4 DFlash2", ModelCatalog.V4_DFLASH2_FILENAME, ModelRole.DFLASH2, 1L, "", "", generation = ModelGeneration.V4),
        )
        assertEquals(
            ModelCatalog.V5A_OVERLAY_FILENAME,
            ModelCatalog.resolveOverlayForTrunk(ModelCatalog.V5A_TRUNK_FILENAME, syntheticLegacyCatalog)?.filename,
        )
        assertEquals(
            ModelCatalog.V4_OVERLAY_FILENAME,
            ModelCatalog.resolveOverlayForTrunk(ModelCatalog.V4_TRUNK_FILENAME, syntheticLegacyCatalog)?.filename,
        )
        assertEquals(
            ModelCatalog.V5A_DFLASH2_FILENAME,
            ModelCatalog.resolveDrafterForTrunk(ModelCatalog.V5A_TRUNK_FILENAME, syntheticLegacyCatalog)?.filename,
        )
        assertEquals(
            ModelCatalog.V4_DFLASH2_FILENAME,
            ModelCatalog.resolveDrafterForTrunk(ModelCatalog.V4_TRUNK_FILENAME, syntheticLegacyCatalog)?.filename,
        )

        // Manifest promoting V5-A trunk pairs unified V5-A DFlash2 in onboarding and keeps overlay optional
        val v5aManifest = """
            {
              "files": [
                {
                  "id": "trunk_v5a",
                  "filename": "${ModelCatalog.V5A_TRUNK_FILENAME}",
                  "role": "trunk",
                  "size_bytes": 12168491008,
                  "sha256": "${"a".repeat(64)}",
                  "required": true,
                  "recommended": true
                },
                {
                  "id": "tok",
                  "filename": "tokenizer.q4t",
                  "role": "tokenizer",
                  "size_bytes": 6074368,
                  "sha256": "${"b".repeat(64)}",
                  "required": true,
                  "recommended": true
                },
                {
                  "id": "df_v4",
                  "filename": "${ModelCatalog.V4_DFLASH2_FILENAME}",
                  "role": "dflash2",
                  "size_bytes": 275714048,
                  "sha256": "${"c".repeat(64)}",
                  "recommended": false
                },
                {
                  "id": "df_v5a",
                  "filename": "${ModelCatalog.V5A_DFLASH2_FILENAME}",
                  "role": "dflash2",
                  "size_bytes": 275714048,
                  "sha256": "${"d".repeat(64)}",
                  "recommended": true
                },
                {
                  "id": "ov_v5a",
                  "filename": "${ModelCatalog.V5A_OVERLAY_FILENAME}",
                  "role": "overlay",
                  "size_bytes": 1088552960,
                  "sha256": "${"e".repeat(64)}",
                  "recommended": false
                },
                {
                  "id": "ov_v5a_json",
                  "filename": "${ModelCatalog.V5A_OVERLAY_FILENAME}.json",
                  "role": "other",
                  "size_bytes": 101119,
                  "sha256": "${"f".repeat(64)}"
                }
              ]
            }
        """.trimIndent()
        val parsedV5a = ModelCatalog.parseManifestJson(v5aManifest)
        val bundleV5a = ModelCatalog.resolveOnboardingBundle(parsedV5a, EngramChoice.NONE, includeDflash2 = true, includeVision = false)
        assertTrue(bundleV5a.any { it.filename == ModelCatalog.V5A_TRUNK_FILENAME })
        assertTrue(bundleV5a.any { it.filename == ModelCatalog.V5A_DFLASH2_FILENAME })
        assertFalse(bundleV5a.any { it.role == ModelRole.OVERLAY })

        // Fail-closed local pairing: NEVER cross-apply V4 .q4sc overlay onto V5-A trunk (or vice versa)
        val dir = tempFolder.newFolder("paired_gen_test")
        val fTrunkV5 = LocalModelFile(File(dir, ModelCatalog.V5A_TRUNK_FILENAME), ModelRole.TRUNK, 1024L, false)
        val fTrunkV4 = LocalModelFile(File(dir, ModelCatalog.V4_TRUNK_FILENAME), ModelRole.TRUNK, 1024L, false)
        val fOvV4 = LocalModelFile(File(dir, ModelCatalog.V4_OVERLAY_FILENAME), ModelRole.OVERLAY, 512L, false)
        val fOvV5 = LocalModelFile(File(dir, ModelCatalog.V5A_OVERLAY_FILENAME), ModelRole.OVERLAY, 512L, false)
        val fDfV4 = LocalModelFile(File(dir, ModelCatalog.V4_DFLASH2_FILENAME), ModelRole.DFLASH2, 256L, false)
        val fDfV5 = LocalModelFile(File(dir, ModelCatalog.V5A_DFLASH2_FILENAME), ModelRole.DFLASH2, 256L, false)

        val v5WithOnlyV4Overlay = ModelRepository.resolvePairedLocalArtifacts(
            files = listOf(fTrunkV5, fOvV4, fDfV4, fDfV5),
            selectedTrunkFilename = ModelCatalog.V5A_TRUNK_FILENAME,
        )
        assertEquals(ModelGeneration.V5A, v5WithOnlyV4Overlay.trunkGeneration)
        assertNull("V4 overlay must never pair with V5-A trunk", v5WithOnlyV4Overlay.overlay)
        assertEquals(ModelCatalog.V5A_DFLASH2_FILENAME, v5WithOnlyV4Overlay.dflash2?.file?.name)

        val v4WithBothOverlays = ModelRepository.resolvePairedLocalArtifacts(
            files = listOf(fTrunkV4, fTrunkV5, fOvV4, fOvV5, fDfV4, fDfV5),
            selectedTrunkFilename = ModelCatalog.V4_TRUNK_FILENAME,
        )
        assertEquals(ModelGeneration.V4, v4WithBothOverlays.trunkGeneration)
        assertEquals(ModelCatalog.V4_OVERLAY_FILENAME, v4WithBothOverlays.overlay?.file?.name)
        assertEquals(ModelCatalog.V4_DFLASH2_FILENAME, v4WithBothOverlays.dflash2?.file?.name)
    }

    @Test
    fun v4ToV5aMigrationBannerEvaluatesGracefully() {
        val dir = tempFolder.newFolder("migration_eval_test")
        val fV4 = LocalModelFile(File(dir, ModelCatalog.V4_TRUNK_FILENAME), ModelRole.TRUNK, 1024L, false)
        val fV5 = LocalModelFile(File(dir, ModelCatalog.V5A_TRUNK_FILENAME), ModelRole.TRUNK, 1024L, false)
        val fV6 = LocalModelFile(File(dir, ModelCatalog.V6B_TRUNK_FILENAME), ModelRole.TRUNK, 1024L, false)

        val v8Filename = "Qwen4-35B-A3B-Harmony-V8_fitq2.q4rm"
        val liveV8Catalog = ModelCatalog.defaultArtifacts + com.harmony.qwen4.models.ModelArtifact(
            id = "trunk_v8_live",
            name = "Harmony V8 Core Trunk",
            filename = v8Filename,
            role = ModelRole.TRUNK,
            sizeBytes = 11_800_000_000L,
            sha256 = "a".repeat(64),
            description = "Harmony V8",
            required = true,
            recommended = true,
            generation = ModelGeneration.V8,
            remoteRelativePath = "core/$v8Filename",
        )

        // Fresh install without local legacy trunk -> no migration banner
        assertFalse(ModelCatalog.evaluateV4Migration(emptyList(), liveV8Catalog).showBanner)

        // V4 installed against v4.0.0 catalog -> live 1-tap upgrade CTA to Harmony V8!
        val v4ToV8 = ModelCatalog.evaluateV4Migration(listOf(fV4), liveV8Catalog)
        assertTrue(v4ToV8.showBanner)
        assertTrue(v4ToV8.v5aLiveDownloadable)
        assertEquals(ModelCatalog.V4_TRUNK_FILENAME, v4ToV8.installedV4Filename)
        assertEquals(v8Filename, v4ToV8.v5aArtifact?.filename)

        // V5-A installed without modern trunk -> also offers live 1-tap upgrade CTA to V8!
        val v5ToV8 = ModelCatalog.evaluateV4Migration(listOf(fV5), liveV8Catalog)
        assertTrue(v5ToV8.showBanner)
        assertTrue(v5ToV8.v5aLiveDownloadable)
        assertEquals(ModelCatalog.V5A_TRUNK_FILENAME, v5ToV8.installedV4Filename)
        assertEquals(v8Filename, v5ToV8.v5aArtifact?.filename)

        // Pre-release catalog with blank V8 SHA -> non-blocking notice (not yet live downloadable)
        val preReleaseCatalog = liveV8Catalog.map { art ->
            if (art.filename == v8Filename) art.copy(sha256 = "") else art
        }
        val preRelease = ModelCatalog.evaluateV4Migration(listOf(fV4), preReleaseCatalog)
        assertTrue(preRelease.showBanner)
        assertFalse(preRelease.v5aLiveDownloadable)

        // User dismissed -> suppressed
        assertFalse(ModelCatalog.evaluateV4Migration(listOf(fV4), liveV8Catalog, dismissed = true).showBanner)

        // Already has V6-B installed alongside V4/V5-A -> suppressed
        assertFalse(ModelCatalog.evaluateV4Migration(listOf(fV4, fV6), liveV8Catalog).showBanner)
        assertFalse(ModelCatalog.evaluateV4Migration(listOf(fV5, fV6), liveV8Catalog).showBanner)
    }

    @Test
    fun verifiableRsiPresetsWireLogprobsCleanly() {
        assertEquals(RsiPreset.OFF, RsiPreset.fromName("unknown"))
        assertEquals(RsiPreset.VERIFY, RsiPreset.fromName("VERIFY"))
        assertEquals(RsiPreset.DEEP, RsiPreset.fromName("deep"))
        assertFalse(RsiPreset.OFF.enableLogprobs)
        assertFalse(RsiPreset.VERIFY.enableLogprobs)
        assertTrue(RsiPreset.DEEP.enableLogprobs)
        assertTrue(RsiPreset.VERIFY.systemDirective.isNotBlank())
        assertTrue(RsiPreset.DEEP.systemDirective.isNotBlank())

        val msgs = listOf(WireChatMessage(role = "user", content = "Solve 17*23"))
        val jsonNoLogprobs = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = msgs,
                reasoningEffort = "medium",
                thinkingBudget = 1536,
                includeLogprobs = false,
            ),
        )
        assertFalse("includeLogprobs=false must omit logprobs for 0% overhead", jsonNoLogprobs.has("logprobs"))
        assertFalse(jsonNoLogprobs.has("top_logprobs"))

        val jsonWithLogprobs = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = msgs,
                reasoningEffort = "high",
                thinkingBudget = 4096,
                includeLogprobs = true,
                topLogprobs = 3,
            ),
        )
        assertTrue(jsonWithLogprobs.getBoolean("logprobs"))
        assertEquals(3, jsonWithLogprobs.getInt("top_logprobs"))
    }

    @Test
    fun arm30aEngineCapabilitiesSummarizeFitqDflash2SwiftAndQ4pc() {
        val caps = EngineCapabilities.resolve(
            socTier = DspSkelExtractor.SupportTier.VERIFIED_SM8850,
            telemetry = EngineTelemetry(running = true, dspAvailable = true, backend = "dsp_v81"),
            installedTrunkFilename = ModelCatalog.V5A_TRUNK_FILENAME,
            installedDrafterFilename = ModelCatalog.V5A_DFLASH2_FILENAME,
            overlayInstalledReady = true,
            swiftOverlayEnabled = true,
            prefixCacheRamSlots = HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
            prefixCacheDiskFiles = 2,
            memTotalMb = 15_872L,
        )
        assertTrue(caps.engineFamily.contains("arm30a-ready"))
        assertTrue(caps.fitqKernelStatus.contains("V5-A FITQ-t4 HMX"))
        assertTrue(caps.dflash2Status.contains("Unified V5-A Base+Swift Drafter"))
        assertTrue(caps.swiftOverlayStatus.contains("Active (+0 B RAM"))
        assertTrue(caps.q4pcRamLruStatus.contains("Sticky L0 RAM LRU"))

        val diag = HarmonyViewModel.buildDiagnosticsText(
            appVersion = "0.4.0 (play)",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(pageSize = 16384, hasCdsprpc = true, hasI8mm = true),
            telemetry = EngineTelemetry(running = true, dspAvailable = true, backend = "dsp_v81", modelProfile = "V5A_fitq_10g"),
            memAvailMb = 9200L,
            installedCount = 5,
            modelsUsedMb = 23_400L,
            storageFreeMb = 140_000L,
            socTier = "VERIFIED_SM8850 (v81)",
            memTotalMb = 15_872L,
            swapTotalMb = 4096L,
            fastRpcStage = "complete:0x0",
            capabilities = caps,
        )
        assertTrue(diag.contains("Engine Target: arm30a-ready"))
        assertTrue(diag.contains("V5-A FITQ-t4 HMX"))
        assertTrue(diag.contains("Unified V5-A Base+Swift Drafter"))
        assertTrue(diag.contains("Sticky L0 RAM LRU"))
    }

    @Test
    fun tier1ZeroDaySocRoutingAllSkusAndMin12GbRamGuard() {
        // Tier 1A: All SM8850 silicon SKUs -> VERIFIED_SM8850 (Hexagon v81)
        for (sku in listOf("SM8850", "SM8850-AC", "SM8850-5-AC", "SM8850-1-AD", "SM8850-1-AB", "Snapdragon 8 Elite Gen 5")) {
            val res = DspSkelExtractor.resolveSocProfile(sku, sku, "")
            assertEquals("Expected VERIFIED_SM8850 for $sku", DspSkelExtractor.SupportTier.VERIFIED_SM8850, res.tier)
            assertEquals("v81", res.targetArch)
        }

        // Tier 1B: SM8845 (Snapdragon 8 Gen 5, socModel=97) -> BETA_SM8845 routing cleanly to v81!
        for (sku in listOf("SM8845", "QTI SM8845", "Snapdragon 8 Gen 5", "socModel=97")) {
            val res = DspSkelExtractor.resolveSocProfile(sku, sku, "")
            assertEquals("Expected BETA_SM8845 for $sku", DspSkelExtractor.SupportTier.BETA_SM8845, res.tier)
            assertEquals("v81", res.targetArch)
            assertTrue(res.badgeLabel.contains("SM8845") && res.badgeLabel.contains("v81") && res.badgeLabel.contains("Zero-Day Beta"))
            assertTrue(res.betaNote.contains("Adreno 829"))
        }
        val sm8845ByQnn = DspSkelExtractor.resolveSocProfile("", "", "", qnnSocModel = 97)
        assertEquals(DspSkelExtractor.SupportTier.BETA_SM8845, sm8845ByQnn.tier)
        assertEquals("v81", sm8845ByQnn.targetArch)

        // EngineCapabilities surfaces SM8845 Zero-Day Beta cleanly
        val sm8845Caps = EngineCapabilities.resolve(
            socTier = DspSkelExtractor.SupportTier.BETA_SM8845,
            telemetry = EngineTelemetry(running = false, dspAvailable = false),
            installedTrunkFilename = ModelCatalog.V5A_TRUNK_FILENAME,
            installedDrafterFilename = "",
            overlayInstalledReady = false,
            swiftOverlayEnabled = false,
            prefixCacheRamSlots = HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
            prefixCacheDiskFiles = 0,
            memTotalMb = 15_872L,
        )
        assertTrue(sm8845Caps.fitqKernelStatus.contains("SM8845 Hexagon v81"))

        // Tier 1C: All SM8750 silicon SKUs -> BETA_SM8750 (Hexagon v79)
        for (sku in listOf("SM8750", "SM8750-AB", "SM8750-AC", "SM8750-3-AB", "Snapdragon 8 Elite")) {
            val res = DspSkelExtractor.resolveSocProfile(sku, sku, "")
            assertEquals("Expected BETA_SM8750 for $sku", DspSkelExtractor.SupportTier.BETA_SM8750, res.tier)
            assertEquals("v79", res.targetArch)
        }

        // Tier 2 roadmap (v75/v73) & Tier 3 non-Qualcomm SoCs must NEVER claim zero-day support (fail closed!)
        for (soc in listOf("SM8650", "SM8735", "SM8550", "SM8635", "SM7675", "Exynos 2600", "Dimensity 9500", "Tensor G5")) {
            val res = DspSkelExtractor.resolveSocProfile(soc, soc, "")
            assertEquals("Tier 2/3 SoC '$soc' must remain UNSUPPORTED zero-day", DspSkelExtractor.SupportTier.UNSUPPORTED, res.tier)
            assertNull(res.targetArch)
        }

        // Strict >= 12 GB physical RAM guard: 8 GB phone (even with +8 GB OEM RAM Plus swap!) MUST fail closed
        val trunkBytes = 12_168_491_008L
        val ram8GbWithSwap = MemoryGuard.evaluatePreflight(
            memAvailMb = 4_800L,
            modelBytes = trunkBytes,
            memTotalMb = 7_400L,
            swapTotalMb = 8_192L,
        )
        assertFalse("8 GB physical DRAM phone must be gated out for 35B trunk", ram8GbWithSwap.allowed)
        assertTrue(ram8GbWithSwap.reason.contains("Physical RAM too low"))

        // 12 GB phone -> allowed with strict <= 6.5 GiB dma40 cap (Top-16 blocked)
        val ram12Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 7_800L,
            modelBytes = trunkBytes,
            memTotalMb = 11_264L,
            swapTotalMb = 4_096L,
        )
        assertTrue("12 GB physical DRAM phone must be supported", ram12Gb.allowed)
        assertTrue(ram12Gb.recommendedRamBudgetMb <= 6_656)
        assertFalse(HarmonyPreferences.isTop16Allowed(11_264L))

        // 16 GB phone -> full budget + Top-16 unlocked
        val ram16Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 11_500L,
            modelBytes = trunkBytes,
            memTotalMb = 15_872L,
            swapTotalMb = 4_096L,
        )
        assertTrue("16 GB physical DRAM phone must be recommended & allowed", ram16Gb.allowed)
        assertTrue(ram16Gb.recommendedRamBudgetMb > 6_656)
        assertTrue(HarmonyPreferences.isTop16Allowed(15_872L))
    }

    @Test
    fun binaryValidatorAcceptsValidQ4ContainersAndDecodesEngramQtypes() {
        fun u32Le(v: Int): ByteArray = byteArrayOf(
            (v and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 24) and 0xFF).toByte(),
        )

        // 1. Q4RM trunk with embedded quant_profile at offset 784
        val rmHdr = ByteArray(896)
        u32Le(HarmonyBinaryValidator.MAGIC_Q4RM).copyInto(rmHdr, 0)
        "GSQ-RCO-IQ2_S".toByteArray(Charsets.US_ASCII).copyInto(rmHdr, 784)
        val rmRes = HarmonyBinaryValidator.validateBytes(rmHdr, "qwen4_iq2s.q4rm", ModelRole.TRUNK)
        assertTrue(rmRes.valid)
        assertEquals("Q4RM", rmRes.magicTag)
        assertEquals("GSQ-RCO-IQ2_S", rmRes.quantLabel)
        assertTrue(rmRes.badgeLabel.contains("GSQ-RCO-IQ2_S"))

        // 2. Q4EN flat-row Engrams (qtype at exact q4_engram_header_t offset 28)
        for ((qt, expectedLabel) in listOf(
            HarmonyBinaryValidator.QTYPE_IQ4_NL to "IQ4_NL",
            HarmonyBinaryValidator.QTYPE_Q8_0 to "Q8_0",
            HarmonyBinaryValidator.QTYPE_BF16 to "BF16",
            HarmonyBinaryValidator.QTYPE_Q4_0 to "Q4_0",
        )) {
            val enHdr = ByteArray(64)
            u32Le(HarmonyBinaryValidator.MAGIC_Q4EN).copyInto(enHdr, 0)
            u32Le(4096).copyInto(enHdr, 8)
            u32Le(qt).copyInto(enHdr, 28)
            val res = HarmonyBinaryValidator.validateBytes(enHdr, "engram.q4e", ModelRole.ENGRAM)
            assertTrue("Expected Q4EN qtype=$qt valid", res.valid)
            assertEquals("Q4EN", res.magicTag)
            assertEquals("Engram: $expectedLabel (.q4e)", res.badgeLabel)
        }

        // 3. Q4E2 4 KiB super-page Engram (Q4 Lloyd-Max & INT8)
        val e2Hdr = ByteArray(64)
        u32Le(HarmonyBinaryValidator.MAGIC_Q4E2).copyInto(e2Hdr, 0)
        u32Le(HarmonyBinaryValidator.QTYPE_ENGRAM_P4K_Q4_LLOYD).copyInto(e2Hdr, 28)
        val e2Res = HarmonyBinaryValidator.validateBytes(e2Hdr, "engram_page4k_q4.q4e2", ModelRole.ENGRAM)
        assertTrue(e2Res.valid)
        assertEquals("Q4E2", e2Res.magicTag)
        assertEquals("Engram: Q4 Page-4K (.q4e2)", e2Res.badgeLabel)

        // 4. Q4TK Tokenizer, Q4DF Drafter, Q4V1 Vision
        val tkRes = HarmonyBinaryValidator.validateBytes(u32Le(HarmonyBinaryValidator.MAGIC_Q4TK) + ByteArray(16), "tokenizer.q4t", ModelRole.TOKENIZER)
        assertTrue(tkRes.valid)
        assertEquals("Q4TK", tkRes.magicTag)

        val dfRes = HarmonyBinaryValidator.validateBytes(u32Le(HarmonyBinaryValidator.MAGIC_Q4DF) + ByteArray(16), "drafter.q4d", ModelRole.DFLASH2)
        assertTrue(dfRes.valid)
        assertEquals("Q4DF", dfRes.magicTag)

        val visRes = HarmonyBinaryValidator.validateBytes(u32Le(HarmonyBinaryValidator.MAGIC_Q4V1) + ByteArray(16), "vision.q4v", ModelRole.VISION)
        assertTrue(visRes.valid)
        assertEquals("Q4V1", visRes.magicTag)

        // 5. Dense Overlay (.q4sc) requires sibling .q4sc.json (fail-closed)
        val ovMissing = HarmonyBinaryValidator.validateBytes(ByteArray(32) { 1 }, "custom.q4sc", ModelRole.OVERLAY, siblingJsonExists = false)
        assertFalse(ovMissing.valid)
        assertTrue(ovMissing.errorMessage.contains("custom.q4sc.json"))
        val ovReady = HarmonyBinaryValidator.validateBytes(ByteArray(32) { 1 }, "custom.q4sc", ModelRole.OVERLAY, siblingJsonExists = true)
        assertTrue(ovReady.valid)
    }

    @Test
    fun binaryValidatorDetectsRawGgufAndBlocksElfEngineBinaries() {
        val ggufBytes = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte(), 3, 0, 0, 0)
        val ggufTrunk = HarmonyBinaryValidator.validateBytes(
            ggufBytes,
            "Qwen4-35B-A3B-GSQ-RCO-IQ2_S-00001-of-00002.gguf",
            ModelRole.TRUNK,
        )
        assertFalse(ggufTrunk.valid)
        assertTrue(ggufTrunk.isRawGguf)
        assertFalse(ggufTrunk.isBlockedEngineBinary)
        assertTrue(ggufTrunk.repackTrunkCommand.contains("pack_qwen4 --src"))
        assertTrue(ggufTrunk.repackEngramCommand.contains("pack_engram"))
        assertTrue(ggufTrunk.errorMessage.contains("IQ2_S"))

        val ggufEngram = HarmonyBinaryValidator.validateBytes(
            ggufBytes,
            "Qwen4-35B-A3B-engram-IQ4_NL.gguf_file",
            ModelRole.ENGRAM,
        )
        assertFalse(ggufEngram.valid)
        assertTrue(ggufEngram.isRawGguf)
        assertTrue(ggufEngram.repackEngramCommand.contains("--mode iq4nl"))

        // Strict Engine Lock: ELF magic (\x7fELF) OR .so filename rejected unconditionally across ALL roles!
        val elfBytes = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0)
        for (role in listOf(ModelRole.TRUNK, ModelRole.ENGRAM, ModelRole.TOKENIZER, ModelRole.DFLASH2, ModelRole.OVERLAY)) {
            val byMagic = HarmonyBinaryValidator.validateBytes(elfBytes, "disguised.q4rm", role, siblingJsonExists = true)
            assertFalse(byMagic.valid)
            assertTrue(byMagic.isBlockedEngineBinary)
            assertEquals(HarmonyBinaryValidator.ENGINE_LOCK_ERROR, byMagic.errorMessage)

            val byExt = HarmonyBinaryValidator.validateBytes(ByteArray(32) { 1 }, "libharmony_engine.so", role, siblingJsonExists = true)
            assertFalse(byExt.valid)
            assertTrue(byExt.isBlockedEngineBinary)
            assertEquals(HarmonyBinaryValidator.ENGINE_LOCK_ERROR, byExt.errorMessage)
        }

        // Cross-role mismatch rejected fail-closed (e.g., Q4EN passed as TRUNK)
        val engramMagic = byteArrayOf('Q'.code.toByte(), '4'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 0, 0, 0, 0)
        val wrongRole = HarmonyBinaryValidator.validateBytes(engramMagic, "engram.q4e", ModelRole.TRUNK)
        assertFalse(wrongRole.valid)
        assertTrue(wrongRole.errorMessage.contains("expected Q4RM"))
    }

    @Test
    fun customModelProfileSerializationFallbackUrlsAndLockedEngineDiagnostics() {
        val dir = tempFolder.newFolder("byom_profile_test")
        val officialTok = File(dir, "tokenizer.q4t").apply { writeBytes(ByteArray(16) { 1 }) }
        val officialEngram = File(dir, "engram_page4k_q4.q4e2").apply { writeBytes(ByteArray(16) { 2 }) }
        val customTrunk = File(dir, "qwen4_iq2s.q4rm").apply { writeBytes(ByteArray(16) { 3 }) }
        val customEngram = File(dir, "engram_iq4nl.q4e").apply { writeBytes(ByteArray(16) { 4 }) }
        val customOv = File(dir, "custom_swift.q4sc").apply { writeBytes(ByteArray(16) { 5 }) }

        val p1 = CustomModelProfile(
            id = "byom_iq2s",
            displayName = "GSQ-RCO IQ2_S + IQ4_NL",
            trunkPath = customTrunk.absolutePath,
            engramPath = customEngram.absolutePath,
            useOfficialEngram = false,
            tokenizerPath = "",
            useOfficialTokenizer = true,
            overlayPath = customOv.absolutePath,
            trunkBadge = "Q4RM Trunk (GSQ-RCO-IQ2_S)",
            engramBadge = "Engram: IQ4_NL (.q4e)",
        )
        val roundTrip = CustomModelProfile.fromJsonArrayString(CustomModelProfile.toJsonArrayString(listOf(p1)))
        assertEquals(1, roundTrip.size)
        assertEquals(p1.id, roundTrip[0].id)
        assertEquals(p1.displayName, roundTrip[0].displayName)
        assertEquals(p1.trunkPath, roundTrip[0].trunkPath)
        assertEquals(p1.engramPath, roundTrip[0].engramPath)
        assertFalse(roundTrip[0].useOfficialEngram)
        assertTrue(roundTrip[0].useOfficialTokenizer)

        // Resolve paths: uses custom IQ4_NL Engram, falls back cleanly to Official Harmony tokenizer,
        // and fail-closes .q4sc overlay when .q4sc.json is absent!
        val officialLocal = listOf(
            LocalModelFile(officialTok, ModelRole.TOKENIZER, 16L, false),
            LocalModelFile(officialEngram, ModelRole.ENGRAM, 16L, false),
        )
        val resolvedMissingJson = CustomModelProfile.resolveCustomStartPaths(
            profile = p1,
            officialFiles = officialLocal,
            fallbackModelsDir = dir,
            swiftOverlayEnabled = true,
        )
        assertEquals(customTrunk.absolutePath, resolvedMissingJson.trunkPath)
        assertEquals(customEngram.absolutePath, resolvedMissingJson.engramPath)
        assertEquals(officialTok.absolutePath, resolvedMissingJson.tokenizerPath)
        assertEquals("", resolvedMissingJson.overlayPath)

        // With Official Engram enabled & sibling .q4sc.json present -> both resolve cleanly
        File(dir, "custom_swift.q4sc.json").writeText("""{"tensors":[]}""")
        val resolvedOfficialEngram = CustomModelProfile.resolveCustomStartPaths(
            profile = p1.copy(useOfficialEngram = true),
            officialFiles = officialLocal,
            fallbackModelsDir = dir,
            swiftOverlayEnabled = false,
        )
        assertEquals(officialEngram.absolutePath, resolvedOfficialEngram.engramPath)
        assertEquals(customOv.absolutePath, resolvedOfficialEngram.overlayPath)

        // Custom HTTPS URL validation: allows HTTPS & loopback; blocks remote cleartext HTTP & .so URLs!
        val (okErr, okName) = CustomModelProfile.validateCustomDownloadUrl(
            "https://huggingface.co/example/qwen4-iq2s/resolve/main/qwen4_iq2s.q4rm",
            ModelRole.TRUNK,
        )
        assertNull(okErr)
        assertEquals("qwen4_iq2s.q4rm", okName)

        val (httpErr, _) = CustomModelProfile.validateCustomDownloadUrl(
            "http://example.com/qwen4_iq2s.q4rm",
            ModelRole.TRUNK,
        )
        assertNotNull(httpErr)

        val (soErr, _) = CustomModelProfile.validateCustomDownloadUrl(
            "https://example.com/libharmony_engine.so",
            ModelRole.TRUNK,
        )
        assertEquals(HarmonyBinaryValidator.ENGINE_LOCK_ERROR, soErr)

        // Diagnostics clearly surface BYOM + Locked Harmony Engine
        val caps = EngineCapabilities.resolve(
            socTier = DspSkelExtractor.SupportTier.VERIFIED_SM8850,
            telemetry = EngineTelemetry(running = true, dspAvailable = true, backend = "dsp_v81"),
            installedTrunkFilename = "qwen4_iq2s.q4rm",
            installedDrafterFilename = "",
            overlayInstalledReady = false,
            swiftOverlayEnabled = false,
            prefixCacheRamSlots = HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
            prefixCacheDiskFiles = 0,
            memTotalMb = 15_872L,
            activeCustomProfileName = p1.displayName,
        )
        assertTrue(caps.modelSourceStatus.contains("Custom Model (BYOM: GSQ-RCO IQ2_S + IQ4_NL)"))
        assertTrue(caps.modelSourceStatus.contains("Locked Harmony Engine"))
    }
}
