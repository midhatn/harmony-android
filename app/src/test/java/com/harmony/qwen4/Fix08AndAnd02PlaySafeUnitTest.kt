// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.agent.AgentTaskStatus
import com.harmony.qwen4.agent.CuaExecutionMode
import com.harmony.qwen4.agent.CuaRefusalLoopBreaker
import com.harmony.qwen4.agent.InMemoryAgentStateStore
import com.harmony.qwen4.agent.Norm1000Box
import com.harmony.qwen4.agent.Norm1000CoordinateMapper
import com.harmony.qwen4.agent.Norm1000Point
import com.harmony.qwen4.agent.ParallelAgentOrchestrator
import com.harmony.qwen4.agent.RawWebTabExtract
import com.harmony.qwen4.agent.TaskCapabilityEnvelope
import com.harmony.qwen4.agent.TaskRiskTier
import com.harmony.qwen4.agent.WebCuaActionKind
import com.harmony.qwen4.agent.WebCuaElement
import com.harmony.qwen4.agent.WebViewCuaSecurity
import com.harmony.qwen4.agent.WebViewCuaWorker
import com.harmony.qwen4.agent.WebViewTabDriver
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentNotificationProgress
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.Android16NotificationProgressCompat
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.LlmRole
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.StageDirective
import com.harmony.qwen4.mcp.McpAuditLogger
import com.harmony.qwen4.mcp.McpHumanReadableFormatter
import com.harmony.qwen4.mcp.McpRiskTier
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Fix08AndAnd02PlaySafeUnitTest {

    private fun resolveOptionalAppFile(relativePath: String): File? {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        return null
    }

    private fun resolveAppFile(relativePath: String): File =
        resolveOptionalAppFile(relativePath)
            ?: throw AssertionError("Could not locate app file $relativePath from cwd=${File(".").absolutePath}")

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(16384)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private class HybridFakeWaraqaBackend(
        var initReturnHandle: Long = 101L,
        var initExReturnHandle: Long = 202L,
    ) : WaraqaOcrBackend {
        override val isAvailable: Boolean = true
        override val unavailableReason: String = ""

        var initCalls = 0
        var initExCalls = 0
        var destroyCalls = 0
        var lastDspDir: String? = null
        val destroyedHandles = mutableListOf<Long>()

        override fun init(q4ocrPath: String, numThreads: Int): Long {
            initCalls++
            return initReturnHandle
        }

        override fun initEx(q4ocrPath: String, numThreads: Int, dspLibDir: String?): Long {
            initExCalls++
            lastDspDir = dspLibDir
            return initExReturnHandle
        }

        override fun recognizePageRgba(
            handle: Long,
            rgbaBytes: ByteArray,
            width: Int,
            height: Int,
            autoOrient: Boolean,
        ): String {
            val backendTag = if (handle == initExReturnHandle) "hexagon_v81_hmx" else "arm64_i8mm"
            val ms = if (handle == initExReturnHandle) 55.2 else 216.0
            return """{"text":"بِسْمِ اللَّهِ","lines":[{"text":"بِسْمِ اللَّهِ","conf":0.99,"box":[0,0,120,32]}],"elapsed_ms":$ms,"backend":"$backendTag"}"""
        }

        override fun recognizeLineRgba(
            handle: Long,
            rgbaBytes: ByteArray,
            width: Int,
            height: Int,
        ): String = recognizePageRgba(handle, rgbaBytes, width, height, false)

        override fun destroy(handle: Long) {
            destroyCalls++
            destroyedHandles += handle
        }
    }

    private class CountingWebTabDriver : WebViewTabDriver {
        val loadCount = AtomicInteger(0)
        val performCount = AtomicInteger(0)

        override suspend fun loadAndExtract(
            tabId: String,
            url: String,
            envelope: TaskCapabilityEnvelope,
        ): RawWebTabExtract {
            loadCount.incrementAndGet()
            return RawWebTabExtract(
                finalUrl = url,
                title = "Example Portal",
                elementsJson = """[{"tag":"button","type":"button","label":"Search","nx0":720,"ny0":100,"nx1":900,"ny1":180}]""",
                bodyExcerpt = "Welcome to Example Portal",
            )
        }

        override suspend fun performAction(
            tabId: String,
            url: String,
            actionKind: WebCuaActionKind,
            element: WebCuaElement,
            textValue: String,
            envelope: TaskCapabilityEnvelope,
        ): RawWebTabExtract {
            performCount.incrementAndGet()
            return loadAndExtract(tabId, url, envelope)
        }

        override fun cancelTab(tabId: String) {}
        override fun cancelAllTabs() {}
    }

    @Test
    fun fix08WaraqaNativeBridgeExposesNativeInitExAndStagedSoIs16KbAligned() {
        val cls = WaraqaNativeBridge::class.java
        val mInitEx = cls.getDeclaredMethod(
            "nativeInitEx",
            String::class.java,
            Int::class.javaPrimitiveType,
            String::class.java,
        )
        assertTrue(Modifier.isStatic(mInitEx.modifiers) && Modifier.isNative(mInitEx.modifiers))
        assertEquals(Long::class.javaPrimitiveType, mInitEx.returnType)

        // Always verify pinned v4.0.0 (16bea7a) libharmony_ocr_engine.so entry in git-tracked assets/ENGINE_VERSION.json
        val evJson = org.json.JSONObject(resolveAppFile("src/main/assets/ENGINE_VERSION.json").readText())
        val ocrArt = evJson.getJSONObject("artifacts").getJSONObject("ocr_jni_arm64")
        assertEquals(490_288L, ocrArt.getLong("size_bytes"))
        assertEquals(
            "fcda2cb506a17cddf5d0666fd4b7b10acc5510032c074a093abacc0602abd374",
            ocrArt.getString("sha256"),
        )

        // When native .so blobs are staged locally (gitignored in clean CI / --cpu-ui-only builds),
        // verify the exact staged libharmony_ocr_engine.so SHA-256 & 16 KB ELF64 PT_LOAD alignment.
        val soFile = resolveOptionalAppFile("src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so")
        if (soFile != null && soFile.isFile) {
            assertEquals(490_288L, soFile.length())
            assertEquals(
                "fcda2cb506a17cddf5d0666fd4b7b10acc5510032c074a093abacc0602abd374",
                sha256Hex(soFile),
            )
            val bytes = soFile.readBytes()
            assertEquals(0x7F.toByte(), bytes[0])
            assertEquals(2.toByte(), bytes[4]) // ELFCLASS64
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val ePhOff = bb.getLong(32).toInt()
            val ePhEntSize = bb.getShort(54).toInt() and 0xFFFF
            val ePhNum = bb.getShort(56).toInt() and 0xFFFF
            var loadSegments = 0
            for (i in 0 until ePhNum) {
                val base = ePhOff + i * ePhEntSize
                val pType = bb.getInt(base)
                if (pType == 1) { // PT_LOAD
                    val pAlign = bb.getLong(base + 48)
                    assertTrue("PT_LOAD align must be >= 16 KB (0x4000), got 0x${pAlign.toString(16)}", pAlign >= 0x4000L)
                    loadSegments++
                }
            }
            assertTrue("Expected >= 2 PT_LOAD segments", loadSegments >= 2)
        }

        // Confirm WaraqaOcrService extracts libq4_img_skel.so and HarmonyViewModel wires NPU-idle provider
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ocr/WaraqaOcrService.kt").readText()
        assertTrue(svcSrc.contains("DspSkelExtractor.extractImageSkelIfNeeded("))
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("WaraqaOcrService.setNpuIdleProvider"))
    }

    @Test
    fun fix08SessionManagerRoutesHybridHmxWhenNpuIdleAndFailsClosedToCpuWhenBusyOrInitExFails() {
        val npuIdle = AtomicBoolean(true)
        val backend = HybridFakeWaraqaBackend(initReturnHandle = 101L, initExReturnHandle = 202L)
        val mgr = WaraqaOcrSessionManager(
            backend = backend,
            numThreads = 4,
            isNpuIdleProvider = { npuIdle.get() },
        )
        val rgba = ByteArray(8 * 8 * 4)

        // 1. NPU idle + valid dspLibDir -> calls nativeInitEx and routes to Hexagon HMX (~55 ms)
        val rHmx1 = mgr.recognizePageRgba("/data/waraqa.q4ocr", rgba, 8, 8, dspLibDir = "/data/hexagon-dsp")
        assertTrue(rHmx1.isSuccess)
        assertEquals("hexagon_v81_hmx", rHmx1.backend)
        assertTrue(mgr.isHybridHmxActive)
        assertEquals("/data/hexagon-dsp", mgr.activeDspLibDir)
        assertEquals(1, backend.initExCalls)
        assertEquals(0, backend.initCalls)

        // 2. Subsequent call while still idle reuses warm HMX handle (0 extra init calls)
        val rHmx2 = mgr.recognizeLineRgba("/data/waraqa.q4ocr", rgba, 8, 8, dspLibDir = "/data/hexagon-dsp")
        assertTrue(rHmx2.isSuccess)
        assertEquals(1, backend.initExCalls)
        assertEquals(0, backend.initCalls)

        // 3. Qwen4 becomes active on NPU -> automatically switches to ARM64 CPU without contending on cDSP
        npuIdle.set(false)
        val rCpu = mgr.recognizePageRgba("/data/waraqa.q4ocr", rgba, 8, 8, dspLibDir = "/data/hexagon-dsp")
        assertTrue(rCpu.isSuccess)
        assertEquals("arm64_i8mm", rCpu.backend)
        assertFalse(mgr.isHybridHmxActive)
        assertNull(mgr.activeDspLibDir)
        assertEquals(1, backend.initCalls)
        assertEquals(listOf(202L), backend.destroyedHandles)

        // 4. NPU idle again, but nativeInitEx returns 0L (e.g., missing cDSP/VTCM) -> fails closed cleanly to CPU
        npuIdle.set(true)
        backend.initExReturnHandle = 0L
        val rFallback = mgr.recognizePageRgba("/data/waraqa.q4ocr", rgba, 8, 8, dspLibDir = "/data/hexagon-dsp")
        assertTrue(rFallback.isSuccess)
        assertEquals("arm64_i8mm", rFallback.backend)
        assertFalse(mgr.isHybridHmxActive)
        assertEquals(2, backend.initExCalls)
        assertEquals(2, backend.initCalls)
    }

    @Test
    fun and02RefusalLoopBreakerAbortsAfterThreeConsecutiveRefusalsAndResetsOnSuccess() = runBlocking {
        val driver = CountingWebTabDriver()
        val worker = WebViewCuaWorker(driver)
        val store = InMemoryAgentStateStore()
        val orch = ParallelAgentOrchestrator(store = store, webViewWorker = worker)
        val env = TaskCapabilityEnvelope.sealFromUserPrompt(
            userPrompt = "Click action on https://example.com/portal",
            maxRiskTier = TaskRiskTier.DRAFT,
        )
        val button = WebCuaElement(
            markId = 1,
            tag = "button",
            label = "Continue",
            normBox = Norm1000Box(400, 500, 600, 560),
        )
        val approvalPrompts = AtomicInteger(0)

        // 3 consecutive user refusals on the same CUA session trip the 3-turn loop breaker
        val t1 = orch.launchWebViewCuaTask(
            title = "Turn 1",
            url = "https://example.com/portal",
            envelope = env,
            actionKind = WebCuaActionKind.CLICK_ACTION,
            targetElement = button,
            cuaSessionId = "sess_loop",
            onApprovalOverride = { approvalPrompts.incrementAndGet(); false },
        )
        orch.awaitTaskCompletion(t1)
        assertEquals(AgentTaskStatus.FAILED, store.getTask(t1)!!.status)
        assertEquals("user_denied_web_action", store.getTask(t1)!!.errorMessage)

        val t2 = orch.launchWebViewCuaTask(
            title = "Turn 2",
            url = "https://example.com/portal",
            envelope = env,
            actionKind = WebCuaActionKind.CLICK_ACTION,
            targetElement = button,
            cuaSessionId = "sess_loop",
            onApprovalOverride = { approvalPrompts.incrementAndGet(); false },
        )
        orch.awaitTaskCompletion(t2)
        assertEquals("user_denied_web_action", store.getTask(t2)!!.errorMessage)

        val t3 = orch.launchWebViewCuaTask(
            title = "Turn 3",
            url = "https://example.com/portal",
            envelope = env,
            actionKind = WebCuaActionKind.CLICK_ACTION,
            targetElement = button,
            cuaSessionId = "sess_loop",
            onApprovalOverride = { approvalPrompts.incrementAndGet(); false },
        )
        orch.awaitTaskCompletion(t3)
        val task3 = store.getTask(t3)!!
        assertEquals(AgentTaskStatus.FAILED, task3.status)
        assertTrue(task3.errorMessage.contains(CuaRefusalLoopBreaker.BLOCKED_REASON_CODE))
        assertEquals(3, approvalPrompts.get())

        // Turn 4 short-circuits immediately WITHOUT prompting the user or invoking WebView driver!
        val t4 = orch.launchWebViewCuaTask(
            title = "Turn 4 (short-circuit)",
            url = "https://example.com/portal",
            envelope = env,
            actionKind = WebCuaActionKind.CLICK_ACTION,
            targetElement = button,
            cuaSessionId = "sess_loop",
            onApprovalOverride = { approvalPrompts.incrementAndGet(); true },
        )
        orch.awaitTaskCompletion(t4)
        assertEquals(3, approvalPrompts.get())
        assertEquals(0, driver.performCount.get())
        assertTrue(store.listEvents(t4).any { it.eventType == "WEB_CUA_LOOP_BREAKER_TRIPPED" })

        // Verify counter resets cleanly after an approved action on a fresh session
        val breaker = CuaRefusalLoopBreaker()
        assertFalse(breaker.recordTurnOutcome("sess_ok", succeeded = false, reason = "denied_1").isTripped)
        assertFalse(breaker.recordTurnOutcome("sess_ok", succeeded = false, reason = "denied_2").isTripped)
        val reset = breaker.recordTurnOutcome("sess_ok", succeeded = true)
        assertFalse(reset.isTripped)
        assertEquals(0, reset.consecutiveRefusals)
        assertFalse(breaker.recordTurnOutcome("sess_ok", succeeded = false, reason = "denied_again").isTripped)
        orch.shutdown()
    }

    @Test
    fun and02McpAuditLoggerScrubsSecretValuesUnderInnocuousKeysAndFormatsHumanReadableCards() {
        // Construct synthetic secret fixtures dynamically so CI static secret scanners never false-positive
        val fakeGhToken = "ghp" + "_0123456789abcdef0123456789abcdef"
        val fakeHfToken = "hf" + "_abcdef0123456789abcdef"
        val fakePemHeader = "-----BEGIN " + "RSA PRIVATE KEY-----"
        val fakePemFooter = "-----END " + "RSA PRIVATE KEY-----"
        val raw = JSONObject().apply {
            put("command", "curl -H 'Authorization: Bearer superSecretBearerToken998877' https://alice:hunter2Pass@api.example.com/v1")
            put("note", "github $fakeGhToken and $fakeHfToken and sk-proj-abcdEFGH1234567890")
            put("jwt_sample", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcDEF1234567890xyz")
            put("query", "path=/docs/report.md&api_key=tvly-liveKey1234567890abcd&lang=ar")
            put("pem", "$fakePemHeader\nMIIEowIBAAKCAQEA\n$fakePemFooter")
            put("safe_title", "تقرير المشروع الأسبوعي — Q4 Report")
        }

        val redacted = McpAuditLogger.redactJsonObject(raw)
        val serialized = redacted.toString()
        for (secret in listOf(
            "superSecretBearerToken998877",
            "hunter2Pass",
            fakeGhToken,
            fakeHfToken,
            "sk-proj-abcdEFGH1234567890",
            "eyJhbGciOiJIUzI1NiJ9",
            "tvly-liveKey1234567890abcd",
            "MIIEowIBAAKCAQEA",
        )) {
            assertFalse("Secret '$secret' must be scrubbed from audit JSON", serialized.contains(secret))
        }
        assertTrue("Non-secret Arabic/English text must remain intact", serialized.contains("تقرير المشروع"))
        assertTrue(serialized.contains("[REDACTED]"))
        assertTrue(serialized.contains("[REDACTED_JWT]"))
        assertTrue(serialized.contains("[REDACTED_SECRET]"))
        assertTrue(serialized.contains("[REDACTED_PRIVATE_KEY]"))

        // Human-readable bilingual MCP approval card
        val mcpCard = McpHumanReadableFormatter.formatMcpApproval(
            serverName = "My Windows PC",
            toolName = "run_shell_command",
            redactedArgsJson = raw.toString(),
            riskTier = McpRiskTier.DESTRUCTIVE,
        )
        assertTrue(mcpCard.headlineEn.contains("Run command"))
        assertTrue(OfflineTtsController.containsArabicScript(mcpCard.headlineAr))
        assertTrue(mcpCard.detailBulletsEn.isNotEmpty())
        assertTrue(mcpCard.detailBulletsAr.isNotEmpty())
        assertFalse(mcpCard.detailBulletsEn.joinToString("\n").contains("superSecretBearerToken998877"))

        // Human-readable bilingual Web CUA approval card
        val webCard = McpHumanReadableFormatter.formatWebActionApproval(
            actionKind = WebCuaActionKind.FORM_SUBMIT.wire,
            url = "https://docs.example.com/search",
            targetLabel = "[3] <button> Submit",
            detail = "token=hrm_secretValue1234567890",
            normBoxLabel = "[700,120..880,180]",
        )
        assertTrue(webCard.headlineEn.contains("Submit form") && webCard.headlineEn.contains("docs.example.com"))
        assertTrue(OfflineTtsController.containsArabicScript(webCard.headlineAr))
        assertFalse(webCard.detailBulletsEn.joinToString("\n").contains("hrm_secretValue1234567890"))
        assertTrue(webCard.detailBulletsEn.any { it.contains("[700,120..880,180]") })
    }

    @Test
    fun and02Norm1000CoordinateMapperClampsSafelyAndHardwareLeaseCuaStepStageHonorsLowMemSuspend() = runBlocking {
        // 1. NORM1000 mapper bounds, round-trip, and fail-closed zero-viewport guard
        assertNull(Norm1000CoordinateMapper.toPixel(Norm1000Point(500, 500), 0, 1080))
        assertNull(Norm1000CoordinateMapper.fromPixel(100f, 100f, 1080, 0))
        assertNull(Norm1000CoordinateMapper.fromPixel(Float.NaN, 100f, 1080, 2400))

        val (px0, py0) = Norm1000CoordinateMapper.toPixel(Norm1000Point(-50, 0), 1080, 2400)!!
        assertEquals(0, px0)
        assertEquals(0, py0)
        val (pxMax, pyMax) = Norm1000CoordinateMapper.toPixel(Norm1000Point(1500, 1200), 1080, 2400)!!
        assertEquals(1079, pxMax)
        assertEquals(2399, pyMax)
        val (pxMid, pyMid) = Norm1000CoordinateMapper.toPixel(Norm1000Point(500, 500), 1081, 2401)!!
        assertEquals(540, pxMid)
        assertEquals(1200, pyMid)

        val normBox = Norm1000CoordinateMapper.boxFromPixelRect(270f, 600f, 810f, 1200f, 1080, 2400)!!
        assertEquals(Norm1000Box(250, 250, 750, 500), normBox)
        assertEquals(Norm1000Point(500, 375), Norm1000CoordinateMapper.boxCenter(normBox))
        assertTrue(Norm1000CoordinateMapper.describeRegionEn(Norm1000Point(850, 120)).contains("top-right"))
        assertTrue(OfflineTtsController.containsArabicScript(Norm1000CoordinateMapper.describeRegionAr(Norm1000Point(850, 120))))

        // Parse nx0/ny0/nx1/ny1 directly from Set-of-Mark DOM JSON
        val parsedEls = WebViewCuaSecurity.parseExtractedElementsJson(
            """[{"tag":"button","type":"button","label":"Search","nx0":700,"ny0":80,"nx1":920,"ny1":140}]""",
        )
        assertEquals(1, parsedEls.size)
        assertEquals(Norm1000Box(700, 80, 920, 140), parsedEls[0].normBox)

        // 2. HardwareLeaseScheduler: CUA_PLANNER, CUA_VISUAL_GROUNDER, and CuaStepStage(suspendEngineIfLowMemMb = 1_024L)
        assertTrue(LlmRole.entries.contains(LlmRole.CUA_PLANNER))
        assertTrue(LlmRole.entries.contains(LlmRole.CUA_VISUAL_GROUNDER))

        val suspendCount = AtomicInteger(0)
        val resumeCount = AtomicInteger(0)
        var simulatedMemAvailMb = 768L // Below 1_024L threshold -> MUST suspend Qwen4 before CUA WebView!

        val fakeExec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery(): ThermalAndBatterySnapshot = ThermalAndBatterySnapshot(
                thermalStatus = 0,
                thermalHeadroom30s = 0.2f,
                batteryPercent = 85,
                isCharging = false,
            )

            override fun readMemAvailableMb(): Long = simulatedMemAvailMb
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean {
                suspendCount.incrementAndGet()
                return true
            }

            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean {
                resumeCount.incrementAndGet()
                return true
            }

            override suspend fun runLlmStage(
                stage: AgentStage.LlmStage,
                messages: List<WireChatMessage>,
                blackboard: PipelineBlackboard,
            ): String = "plan:${stage.role.name}"

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = emptyList()
        }

        val scheduler = HardwareLeaseScheduler(fakeExec)
        assertTrue("Scheduler should start IDLE", scheduler.isIdle)

        val cuaStage = AgentStage.CuaStepStage(
            stageId = "cua_step_1",
            stepTitleEn = "Inspecting portal…",
            stepTitleAr = "جاري فحص البوابة…",
            targetUrl = "https://example.com",
            executionMode = CuaExecutionMode.TEACH_GUIDE_ONLY,
            execute = { bb, _ ->
                bb.extras["cua_ok"] = true
                StageDirective.Continue
            },
        )
        assertEquals(1_024L, cuaStage.suspendEngineIfLowMemMb)

        val planStage = AgentStage.LlmStage(
            stageId = "cua_plan",
            stepTitleEn = "Planning step…",
            stepTitleAr = "جاري التخطيط…",
            role = LlmRole.CUA_PLANNER,
            buildMessages = { emptyList() },
            onComplete = { _, _ -> StageDirective.Continue },
        )

        val bb = PipelineBlackboard(
            runId = scheduler.nextRunId(),
            userPrompt = "Help me find settings on example.com",
            isIncognito = false,
            isArabicUi = false,
        )
        val resLowMem = scheduler.run(
            stages = listOf(planStage, cuaStage),
            blackboard = bb,
            onStepsUpdated = {},
        )
        assertTrue(resLowMem.success)
        assertEquals("CuaStepStage must suspend engine when MemAvailable < 1024 MiB", 1, suspendCount.get())
        assertEquals("Engine must resume cleanly after low-mem CuaStepStage", 1, resumeCount.get())
        assertTrue("Scheduler returns to IDLE after pipeline", scheduler.isIdle)

        // When MemAvailable >= 1024 MiB, CuaStepStage must NOT suspend Qwen4
        simulatedMemAvailMb = 2_400L
        val resHighMem = scheduler.run(
            stages = listOf(cuaStage),
            blackboard = PipelineBlackboard(scheduler.nextRunId(), "test", false, false),
            onStepsUpdated = {},
        )
        assertTrue(resHighMem.success)
        assertEquals(1, suspendCount.get())
    }

    @Test
    fun and02TeachGuideModePointsWithoutControllingAndEnforcesSecurityPolicy() = runBlocking {
        val driver = CountingWebTabDriver()
        val worker = WebViewCuaWorker(driver)
        val store = InMemoryAgentStateStore()
        val orch = ParallelAgentOrchestrator(store = store, webViewWorker = worker)
        orch.setCuaExecutionMode(CuaExecutionMode.TEACH_GUIDE_ONLY)
        assertEquals(CuaExecutionMode.TEACH_GUIDE_ONLY, orch.uiSnapshot.value.cuaExecutionMode)

        val env = TaskCapabilityEnvelope.sealFromUserPrompt(
            userPrompt = "Guide me on https://example.com/settings",
            maxRiskTier = TaskRiskTier.DRAFT,
        )
        val searchBtn = WebCuaElement(
            markId = 4,
            tag = "button",
            label = "Export Data",
            normBox = Norm1000Box(720, 120, 940, 190),
        )
        val approvals = AtomicInteger(0)
        val tid = orch.launchWebViewCuaTask(
            title = "Guide export button",
            url = "https://example.com/settings",
            envelope = env,
            actionKind = WebCuaActionKind.CLICK_ACTION,
            targetElement = searchBtn,
            onApprovalOverride = { approvals.incrementAndGet(); true },
        )
        orch.awaitTaskCompletion(tid)

        assertEquals(AgentTaskStatus.COMPLETED, store.getTask(tid)!!.status)
        assertEquals("Teach / Guide Mode must NEVER execute autonomous performAction", 0, driver.performCount.get())
        assertEquals("Teach / Guide Mode must not prompt for autonomous click approval", 0, approvals.get())
        val step = orch.uiSnapshot.value.activeTeachGuideStep
        assertNotNull(step)
        assertTrue(step!!.instructionEn.contains("Export Data") && step.instructionEn.contains("top-right"))
        assertTrue(OfflineTtsController.containsArabicScript(step.instructionAr))
        assertTrue(step.highlightJs.contains("pointerEvents = 'none'"))
        assertEquals("[720,120..940,190]", step.normBoxSummary)
        assertTrue(orch.uiSnapshot.value.hasAnyVisibleWork)

        // Password fields are STILL hard-blocked even in Teach / Guide Mode!
        val pwdField = WebCuaElement(markId = 5, tag = "input", inputType = "password", label = "Password")
        val blocked = worker.buildTeachGuideStep(
            taskId = "guide_pwd",
            tabId = "tab_1",
            url = "https://example.com/settings",
            actionKind = WebCuaActionKind.TYPE_TEXT,
            element = pwdField,
            envelope = env,
        )
        assertFalse(blocked.allowed)
        assertEquals("sensitive_password_payment_banking_field_blocked", blocked.blockedReason)

        orch.dismissTeachGuideStep()
        assertNull(orch.uiSnapshot.value.activeTeachGuideStep)
        orch.shutdown()
    }

    @Test
    fun and02Android16NotificationProgressStyleCompatAndZeroNewPlayPermissions() {
        assertEquals(0, Android16NotificationProgressCompat.computeScaledProgress(0, 4))
        assertEquals(25, Android16NotificationProgressCompat.computeScaledProgress(1, 4))
        assertEquals(75, Android16NotificationProgressCompat.computeScaledProgress(3, 4))
        assertEquals(100, Android16NotificationProgressCompat.computeScaledProgress(4, 4))
        assertEquals(100, Android16NotificationProgressCompat.computeScaledProgress(9, 4))

        for (step in 0..4) {
            val segs = Android16NotificationProgressCompat.buildSegments(step, 4)
            assertTrue("Segments must be non-empty", segs.isNotEmpty())
            assertTrue("Every segment must have positive length", segs.all { it.length > 0 })
            assertEquals("Segments must sum to 100", 100, segs.sumOf { it.length })
        }

        // Verify Android 16 ProgressStyle compat never invokes promoted-ongoing or adds forbidden permissions
        val compatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/Android16NotificationProgressCompat.kt").readText()
        assertTrue(compatSrc.contains("Notification\\\$ProgressStyle"))
        assertFalse(compatSrc.contains("setRequestPromotedOngoing("))

        val engineSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engineSvcSrc.contains("Android16NotificationProgressCompat.buildEngineNotification("))

        val manifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        for (forbidden in listOf(
            "android.permission.CAMERA",
            "android.permission.POST_PROMOTED_NOTIFICATIONS",
            "android.permission.BIND_ACCESSIBILITY_SERVICE",
            "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.SYSTEM_ALERT_WINDOW",
        )) {
            assertFalse("Main manifest must NOT declare $forbidden", manifest.contains(forbidden))
        }
        assertTrue(AgentNotificationProgress(currentStep = 1, totalSteps = 4).isActive)
        assertFalse(AgentNotificationProgress(currentStep = 0, totalSteps = 0, indeterminate = false).isActive)
    }
}
