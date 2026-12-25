// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.SharedPreferences
import com.harmony.qwen4.agent.AndroidSandboxedWebViewDriver
import com.harmony.qwen4.agent.CrossDeviceWorkflowEngine
import com.harmony.qwen4.agent.CrossDeviceWorkflowExecutors
import com.harmony.qwen4.agent.CrossDeviceWorkflowTemplate
import com.harmony.qwen4.agent.InMemoryAgentStateStore
import com.harmony.qwen4.agent.ParallelAgentOrchestrator
import com.harmony.qwen4.agent.TaskCapabilityEnvelope
import com.harmony.qwen4.appfunctions.HarmonyAppFunctionsService
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.AttachmentCacheKey
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.LowLatencyAudioTrackPolicy
import com.harmony.qwen4.data.PrewarmedAttachmentPayload
import com.harmony.qwen4.data.SecureKeyVault
import com.harmony.qwen4.data.SpeculativeAttachmentPrewarmer
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.LiveMemorySnapshot
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.mcp.HarmonyMcpToolHost
import com.harmony.qwen4.mcp.McpContentBlock
import com.harmony.qwen4.mcp.McpLocalHttpServer
import com.harmony.qwen4.mcp.McpLocalServerHandler
import com.harmony.qwen4.mcp.McpToolCallResult
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.reflex.ReflexBackend
import com.harmony.qwen4.reflex.ReflexNativeEngine
import com.harmony.qwen4.service.HarmonyImageService
import com.harmony.qwen4.studio.WebUiProjectBundle
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.StreamingContextTokenTracker
import com.harmony.qwen4.ui.StreamingTokenCoalescer
import com.harmony.qwen4.ui.StudioWebViewSandbox
import com.harmony.qwen4.ui.formatDownloadEta
import com.harmony.qwen4.ui.formatGentleStatusBanner
import com.harmony.qwen4.ui.formatSelfHealBanner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Targeted JVM regression tests for community contributor Hashem Alamoudi (`@abualhesh`) fixes
 * across `midhatn/harmony-android` issues `#149, #151, #154, #155, #156, #158, #159, #160, #163, #164, #165`.
 */
class CommunityVmSecurityAndUiRegressionUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ---------------------------------------------------------------------------------------------
    // #165 [PR162-1] / #163 [C5-AND-2] / #159 [SEC-01..03]: McpLocalHttpServer bind/host/framing
    // ---------------------------------------------------------------------------------------------

    @Test
    fun mcpLocalHttpServerRejectsSpoofedHostsIncompleteHeadersAndUnsupportedTransferEncoding() {
        val okRes = McpToolCallResult(content = listOf(McpContentBlock.Text("ok")))
        val dummyHost = object : HarmonyMcpToolHost {
            override suspend fun harmonyChat(prompt: String, systemPrompt: String?, reasoningEffort: String?, maxTokens: Int?) = okRes
            override suspend fun harmonyOcrArabic(imageBase64: String, autoOrient: Boolean) = okRes
            override suspend fun harmonyGenerateImage(prompt: String, aspectRatio: String?, qualityMode: String?) = okRes
            override suspend fun harmonyStatus() = okRes
        }
        val handler = McpLocalServerHandler(
            host = dummyHost,
            bearerTokenProvider = { "" },
            requireAuthProvider = { false },
            lanExposureProvider = { false },
        )
        val server = McpLocalHttpServer(handler = handler)
        val port = server.start(bindHost = "127.0.0.1", port = 0, requireValidLanToken = "")
        try {
            assertFalse("Loopback bind must report isLanBound == false", server.isLanBound)
            assertTrue(McpLocalHttpServer.isLoopbackBindHost("127.0.0.1"))
            assertTrue(McpLocalHttpServer.isLoopbackBindHost("::1"))
            assertFalse(McpLocalHttpServer.isLoopbackBindHost("0.0.0.0"))

            // [SEC-03] Spoofed IPv6 suffix host must be rejected with 403
            val spoofedV6Resp = sendRawHttp(
                port = port,
                raw = "POST /mcp HTTP/1.1\r\nHost: [::1]evil.example\r\nContent-Length: 2\r\n\r\n{}",
            )
            assertTrue("Expected 403 for [::1]evil.example, got: $spoofedV6Resp", spoofedV6Resp.startsWith("HTTP/1.1 403"))

            // [SEC-03] Spoofed userinfo@host must be rejected with 403
            val spoofedUserinfoResp = sendRawHttp(
                port = port,
                raw = "POST /mcp HTTP/1.1\r\nHost: localhost:80@evil.example\r\nContent-Length: 2\r\n\r\n{}",
            )
            assertTrue("Expected 403 for userinfo host, got: $spoofedUserinfoResp", spoofedUserinfoResp.startsWith("HTTP/1.1 403"))

            // [SEC-03] Unsupported Transfer-Encoding (without Content-Length) must fail closed with 501
            val teResp = sendRawHttp(
                port = port,
                raw = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nTransfer-Encoding: gzip\r\n\r\n{}",
            )
            assertTrue("Expected 501 for non-chunked Transfer-Encoding, got: $teResp", teResp.startsWith("HTTP/1.1 501"))

            // [SEC-03] Conflicting Transfer-Encoding + Content-Length must fail closed with 400
            val smuggleResp = sendRawHttp(
                port = port,
                raw = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nTransfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n{}",
            )
            assertTrue("Expected 400 for TE+CL smuggling attempt, got: $smuggleResp", smuggleResp.startsWith("HTTP/1.1 400"))

            // [SEC-03] Premature EOF before \r\n\r\n must fail closed with 400
            val truncatedResp = sendRawHttp(
                port = port,
                raw = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n",
                shutdownOutput = true,
            )
            assertTrue("Expected 400 for incomplete headers, got: $truncatedResp", truncatedResp.startsWith("HTTP/1.1 400"))

            // Server must still be alive after handling malformed requests ([SEC-01])
            assertTrue(server.isRunning)
        } finally {
            server.stop()
            assertFalse(server.isLanBound)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // #163 [C5-AND-3]: HarmonyAppFunctionsService cross-process IPC authorization & consent guard
    // ---------------------------------------------------------------------------------------------

    @Test
    fun appFunctionsCrossProcessIpcBlocksPreApi36SpoofedPackagesAndSelfAssertedConsent() {
        val preApi36 = HarmonyAppFunctionsService.validateCrossProcessIpcRequest(
            callingUid = 10200,
            myUid = 10100,
            sdkInt = 35,
            hasBindAppFunctionPermission = true,
            functionId = "harmony_chat",
            argsJson = "{}",
            claimedCallerPackage = "com.evil.squatter",
            claimedConsentGranted = true,
            verifiedUidPackages = listOf("com.evil.squatter"),
        )
        assertFalse(preApi36.allowed)
        assertEquals("unsupported_sdk_ipc", preApi36.errorCode)

        val api36 = HarmonyAppFunctionsService.validateCrossProcessIpcRequest(
            callingUid = 10200,
            myUid = 10100,
            sdkInt = 36,
            hasBindAppFunctionPermission = true,
            functionId = "harmony_chat",
            argsJson = "{}",
            claimedCallerPackage = "com.spoofed.pkg",
            claimedConsentGranted = true,
            verifiedUidPackages = listOf("com.real.caller"),
        )
        assertTrue(api36.allowed)
        assertEquals("com.real.caller", api36.effectiveCallerPackage)
        assertFalse("Cross-UID IPC must NEVER trust caller-supplied consent", api36.effectiveConsentGranted)

        val hugePayload = "a".repeat(HarmonyAppFunctionsService.MAX_IPC_ARGS_BYTES + 16)
        val tooBig = HarmonyAppFunctionsService.validateCrossProcessIpcRequest(
            callingUid = 10100,
            myUid = 10100,
            sdkInt = 36,
            hasBindAppFunctionPermission = true,
            functionId = "harmony_chat",
            argsJson = hugePayload,
            claimedCallerPackage = "com.harmony.qwen4",
            claimedConsentGranted = true,
            verifiedUidPackages = listOf("com.harmony.qwen4"),
        )
        assertFalse(tooBig.allowed)
        assertEquals("payload_too_large", tooBig.errorCode)
    }

    // ---------------------------------------------------------------------------------------------
    // #159 [SEC-04] [SEC-05] [SEC-06] [SEC-07] [SEC-08]: Caller trust, share URI, Local Network, SSRF, HTML escape
    // ---------------------------------------------------------------------------------------------

    @Test
    fun mainActivityCallerTrustIsFailClosedAndBlocksOwnFileProviderShares() {
        assertTrue(
            MainActivity.evaluateUntrustedExternalCaller(
                callingPackage = null,
                launchedFromPackage = null,
                fallbackReferrerHost = null,
                ownPackageName = "com.harmony.qwen4",
                defaultHomeLauncherPackage = "com.android.launcher3",
            ),
        )
        assertFalse(
            MainActivity.evaluateUntrustedExternalCaller(
                callingPackage = "com.harmony.qwen4",
                launchedFromPackage = null,
                fallbackReferrerHost = null,
                ownPackageName = "com.harmony.qwen4",
                defaultHomeLauncherPackage = "com.android.launcher3",
            ),
        )
        assertFalse(
            MainActivity.evaluateUntrustedExternalCaller(
                callingPackage = null,
                launchedFromPackage = "com.android.launcher3",
                fallbackReferrerHost = null,
                ownPackageName = "com.harmony.qwen4",
                defaultHomeLauncherPackage = "com.android.launcher3",
            ),
        )
        assertFalse(MainActivity.isSafeIncomingShareUri("file:///data/user/0/com.harmony.qwen4/files/secret", "com.harmony.qwen4"))
        assertFalse(MainActivity.isSafeIncomingShareUri("content://com.harmony.qwen4.fileprovider/cache/a.png", "com.harmony.qwen4"))
        assertTrue(MainActivity.isSafeIncomingShareUri("content://com.android.providers.media.documents/document/image%3A1", "com.harmony.qwen4"))
    }

    @Test
    fun apiHubLocalNetworkPermissionGatePreservesApi36AndEnforcesApi37WhenDeclared() {
        assertTrue(
            ApiHubConfig.isLocalNetworkAccessPermitted(
                sdkInt = 36,
                appTargetSdk = 36,
                declaresLocalNetworkPermission = false,
                permissionGranted = false,
            ),
        )
        assertFalse(
            ApiHubConfig.isLocalNetworkAccessPermitted(
                sdkInt = 37,
                appTargetSdk = 37,
                declaresLocalNetworkPermission = true,
                permissionGranted = false,
            ),
        )
        assertTrue(
            ApiHubConfig.isLocalNetworkAccessPermitted(
                sdkInt = 37,
                appTargetSdk = 37,
                declaresLocalNetworkPermission = true,
                permissionGranted = true,
            ),
        )
    }

    @Test
    fun taskCapabilityEnvelopeRejectsOctalHexShorthandIpv4AndNonCanonicalIpv6() {
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("0177.0.0.1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("0177.0.0.09"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("012.0.0.1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("0x7f.0.0.1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("0x7f.0.0.08"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("0x7f.09"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("00127.0.0.08"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("127.1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("2130706433"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("100.64.0.1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("169.254.169.254"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("224.0.0.251"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("::ffff:127.0.0.1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("::ffff:7f00:1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("0:0:0:0:0:0:0:1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("ff02::1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("fe80::1"))
        assertTrue(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("fc00::1"))
        assertFalse(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("example.com"))
        assertFalse(TaskCapabilityEnvelope.isPrivateOrLoopbackHost("93.184.216.34"))
    }

    @Test
    fun webViewDriverParsesActionFailureReasonsAndCreativeStudioEscapesStyleScriptBreakouts() {
        assertEquals(
            "element_not_found",
            AndroidSandboxedWebViewDriver.parseActionFailureReason("""{"ok":false,"reason":"element_not_found"}"""),
        )
        assertEquals(
            "element_not_found",
            AndroidSandboxedWebViewDriver.parseActionFailureReason("\"{\\\"ok\\\":false,\\\"reason\\\":\\\"element_not_found\\\"}\""),
        )
        assertNull(AndroidSandboxedWebViewDriver.parseActionFailureReason("""{"ok":true}"""))
        assertEquals(
            "action_rejected",
            AndroidSandboxedWebViewDriver.parseActionFailureReason("""{"ok":false,"reason":null}"""),
        )

        val html = StudioWebViewSandbox.buildSafeStandalonePreviewHtml(
            WebUiProjectBundle(
                title = "Test",
                isRtlArabic = false,
                indexHtml = """<html><head><link rel="stylesheet" href="styles.css"></head><body><div>Safe</div><script src="app.js"></script></body></html>""",
                stylesCss = "body { color: red; } </style><script>alert(1)</script>",
                appJs = "console.log('</script><img src=x onerror=alert(2)>');",
            ),
        )
        assertFalse("Unescaped </style breakout must be neutralized", html.contains("</style><script>alert(1)"))
        assertFalse("Unescaped </script breakout must be neutralized", html.contains("console.log('</script>"))
        assertTrue(html.contains("<\\/style"))
        assertTrue(html.contains("<\\/script"))
    }

    // ---------------------------------------------------------------------------------------------
    // #159 [SEC-09]: CrossDeviceWorkflowEngine FIFO confirmation queue & side-effecting call ledger
    // ---------------------------------------------------------------------------------------------

    @Test
    fun crossDeviceWorkflowEngineQueuesConcurrentConfirmationsFifoAndRecordsSideEffectingCalls() = runBlocking {
        val store = InMemoryAgentStateStore()
        val orchestrator = ParallelAgentOrchestrator(store = store)
        val engine = CrossDeviceWorkflowEngine(orchestrator = orchestrator)
        val observedUncertainDuringPush = AtomicReference<String?>(null)
        val pushCount = AtomicInteger(0)
        val executors = object : CrossDeviceWorkflowExecutors {
            override suspend fun runWaraqaOcr(sourceInput: String): String = "OCR: $sourceInput"
            override suspend fun runOfflineAsr(audioPathOrInput: String): String = "ASR: $audioPathOrInput"
            override suspend fun runLocalQwenSummary(template: CrossDeviceWorkflowTemplate, rawContent: String): String = "SUM: $rawContent"
            override suspend fun pushToPairedDesktop(
                targetHandle: String,
                toolName: String,
                formattedContent: String,
                requestId: String,
            ): String {
                pushCount.incrementAndGet()
                val match = store.listTasks().firstOrNull { it.uncertainCallId == requestId }
                observedUncertainDuringPush.set(match?.uncertainCallId)
                return "pushed:$requestId"
            }
        }
        try {
            val taskId1 = engine.launchWorkflow(
                template = CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC,
                inputPayload = "scan1",
                targetHandle = "@pc",
                pushToRemoteDesktop = true,
                executors = executors,
            )
            // Wait until task1 is parked at confirmation head
            var waitLoops = 0
            while (engine.activeConfirmation.value?.taskId != taskId1 && waitLoops++ < 60) {
                delay(20L)
            }
            assertEquals(taskId1, engine.activeConfirmation.value?.taskId)

            val taskId2 = engine.launchWorkflow(
                template = CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC,
                inputPayload = "scan2",
                targetHandle = "@pc",
                pushToRemoteDesktop = true,
                executors = executors,
            )
            delay(150L)
            // Queue head MUST remain taskId1 (FIFO, never overwritten by taskId2!)
            assertEquals(taskId1, engine.activeConfirmation.value?.taskId)

            // Approve taskId1 -> executes remote push with side-effect ledger + promotes taskId2
            assertTrue(engine.resolveConfirmation(taskId1, approved = true))
            waitLoops = 0
            while (engine.activeConfirmation.value?.taskId != taskId2 && waitLoops++ < 60) {
                delay(20L)
            }
            assertEquals(taskId2, engine.activeConfirmation.value?.taskId)

            // Decline taskId2 -> queue drains cleanly without second remote push
            assertTrue(engine.resolveConfirmation(taskId2, approved = false))
            delay(120L)
            assertNull(engine.activeConfirmation.value)
            assertEquals(1, pushCount.get())
            assertNotNull("In-flight remote write must stamp uncertainCallId before RPC", observedUncertainDuringPush.get())
            assertNull("Completed remote write must clear uncertainCallId", store.getTask(taskId1)?.uncertainCallId)
        } finally {
            orchestrator.shutdown()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // #156 [PR153-2] [PR153-3] [PR153-8] / #163 [C5-AND-1]: Coalescer, Usage, Keystore, Compactor
    // ---------------------------------------------------------------------------------------------

    @Test
    fun streamingTokenCoalescerSerializesInOrderAndStaysSilentAfterCancel() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val emitted = mutableListOf<String>()
        try {
            val coalescer = StreamingTokenCoalescer(
                scope = scope,
                intervalMs = 30L,
                clockMs = { 1_000L },
                onFlush = { snap -> emitted += snap.content },
            )
            coalescer.append(contentDelta = "A", forceImmediate = true)
            coalescer.append(contentDelta = "B", forceImmediate = true)
            coalescer.cancel()
            coalescer.append(contentDelta = "C", forceImmediate = true)
            coalescer.flushNow(emitIfClean = true)
            assertEquals(listOf("A", "AB"), emitted)
        } finally {
            scope.cancel()
        }

        val tracker = StreamingContextTokenTracker(basePriorTokens = 100, includePerMessageOverhead = false)
        assertTrue(tracker.estimateTotal("hello", "") >= 100)
        assertEquals(750, tracker.recordServerUsage(promptTokens = 600, completionTokens = 150))
        assertEquals(750, tracker.estimateTotal("hello", ""))
    }

    @Test
    fun conversationCompactorDropsSupersededAbortedTurnsAndKeepsTrailingUserTurn() {
        val messages = listOf(
            ConversationCompactor.CompactableMessage(seq = 0, role = "user", content = "First question"),
            ConversationCompactor.CompactableMessage(seq = 1, role = "assistant", content = ""),
            ConversationCompactor.CompactableMessage(seq = 2, role = "user", content = "Second question"),
        )
        val wire = ConversationCompactor.buildCompactedWireMessages(
            allMessages = messages,
            compactedSummary = "",
            compactedUpToSeq = -1,
            rsiDirective = "",
        )
        assertEquals(1, wire.size)
        assertEquals("user", wire[0].role)
        assertEquals("Second question", wire[0].content)
    }

    @Test
    fun secureKeyVaultPutSecretRetriesOnceAfterInvalidKeyException() {
        val map = HashMap<String, String>()
        val prefs = InMemorySharedPrefs(map)
        val validKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val brokenKey = object : SecretKey {
            override fun getAlgorithm() = "BROKEN_ALG"
            override fun getFormat() = "RAW"
            override fun getEncoded() = ByteArray(3)
        }
        val calls = AtomicInteger(0)
        val vault = SecureKeyVault(
            prefs = prefs,
            keyProvider = { if (calls.getAndIncrement() == 0) brokenKey else validKey },
        )
        assertTrue("putSecret should retry with regenerated key after InvalidKeyException", vault.putSecret("k", "secret-val"))
        assertEquals(2, calls.get())
        assertEquals("secret-val", vault.getSecret("k"))
    }

    // ---------------------------------------------------------------------------------------------
    // #160 [PR157-4] [PR157-6] [PR157-9]: Prewarmer recovery, retainInCache=false, AudioTrack speed
    // ---------------------------------------------------------------------------------------------

    @Test
    fun speculativePrewarmerRecoversAfterSpeculativeCancelAndRespectsRetainInCacheFalse() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prewarmer = SpeculativeAttachmentPrewarmer(
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                maxCacheEntries = 2,
            )
            val started = CompletableDeferred<Unit>()
            val key = AttachmentCacheKey(
                uriString = "content://test/doc/1",
                sizeBytes = 100L,
                lastModifiedMs = 1L,
                variant = AttachmentCacheKey.VARIANT_DOCUMENT,
            )
            prewarmer.prewarm(key) {
                started.complete(Unit)
                delay(5_000L)
                PrewarmedAttachmentPayload.DocumentChunksPayload("doc1", emptyList())
            }
            started.await()
            prewarmer.cancelSpeculativePrewarms(clearCache = false)
            val result = prewarmer.awaitOrCompute(key, retainInCache = false) {
                PrewarmedAttachmentPayload.DocumentChunksPayload("doc1", emptyList())
            }
            assertNotNull("Caller must recover via fallback after speculative cancel", result)
            assertNull("retainInCache=false must not pollute cache slots", prewarmer.peekCached(key))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lowLatencyAudioTrackPolicySkipsLowLatencyModeWhenPlaybackRateChangeRequested() {
        assertFalse(LowLatencyAudioTrackPolicy.requiresPlaybackRateChange(1.0f))
        assertTrue(LowLatencyAudioTrackPolicy.requiresPlaybackRateChange(1.25f))
        assertEquals(
            listOf(LowLatencyAudioTrackPolicy.FALLBACK_PERFORMANCE_MODE),
            LowLatencyAudioTrackPolicy.performanceModeAttemptOrder(allowPlaybackRateChange = true),
        )
        assertEquals(1.0f, LowLatencyAudioTrackPolicy.resolveEffectivePlaybackSpeed(1.25f, rateApplied = false), 0.001f)
        assertEquals(1.25f, LowLatencyAudioTrackPolicy.resolveEffectivePlaybackSpeed(1.25f, rateApplied = true), 0.001f)
    }

    // ---------------------------------------------------------------------------------------------
    // #154 [APK-2] [APK-4] [APK-5]: DSP atomic extract, Reflex lock-free cancel, Waraqa HMX release
    // ---------------------------------------------------------------------------------------------

    @Test
    fun dspSkelExtractorProducesUniqueTmpFilesPerInvocation() {
        val dir = tempFolder.newFolder("dsp")
        val f1 = DspSkelExtractor.uniqueTmpFile(dir, "libq4_qnn_skel.so")
        val f2 = DspSkelExtractor.uniqueTmpFile(dir, "libq4_qnn_skel.so")
        assertNotEquals(f1.name, f2.name)
        assertTrue(f1.name.endsWith(".tmp"))
    }

    @Test
    fun reflexNativeEngineCancelDoesNotBlockBehindGenerateLock() {
        val generateEntered = CountDownLatch(1)
        val allowGenerateExit = CountDownLatch(1)
        val cancelInvoked = AtomicBoolean(false)
        val fakeBackend = object : ReflexBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(q4rfPath: String, numThreads: Int, maxCtx: Int, coreMask: Long, busPaceMaxTokS: Float, verifySha256: Boolean): Long = 42L
            override fun reset(handle: Long) = Unit
            override fun setBusPace(handle: Long, maxTokS: Float): Int = 0
            override fun setCoreAffinity(handle: Long, coreMask: Long): Long = 0L
            override fun cancel(handle: Long) {
                cancelInvoked.set(true)
            }
            override fun clearCancel(handle: Long) = Unit
            override fun prefill(handle: Long, tokenIds: IntArray): Int = 0
            override fun step(handle: Long, tokenId: Int, temperature: Float, topK: Int, topP: Float, seed: Long): Int = 0
            override fun generate(handle: Long, promptIds: IntArray, maxNewTokens: Int, temperature: Float, topK: Int, topP: Float, seed: Long): IntArray {
                generateEntered.countDown()
                allowGenerateExit.await(2, TimeUnit.SECONDS)
                return intArrayOf(7)
            }
            override fun getStatsJson(handle: Long): String = "{}"
            override fun close(handle: Long) = Unit
            override fun slotCreate(handle: Long): Int = 0
            override fun slotReset(handle: Long, slotId: Int): Int = 0
            override fun slotSelect(handle: Long, slotId: Int): Int = 0
            override fun slotDestroy(handle: Long, slotId: Int): Int = 0
            override fun setTpsCap(handle: Long, maxTps: Float): Int = 0
            override fun routeIntentJson(
                handle: Long,
                promptIds: IntArray,
                routeTokenIds: IntArray,
                handleTokenIds: IntArray,
                enforceNoneForLocal: Boolean,
            ): String? = null
        }
        val engine = ReflexNativeEngine(backend = fakeBackend)
        val dummyFile = tempFolder.newFile("reflex.q4rf").apply { writeBytes(ByteArray(16)) }
        assertTrue(engine.openIfAvailable(dummyFile))

        val worker = Thread { engine.generate(promptIds = intArrayOf(1, 2, 3)) }
        worker.start()
        assertTrue(generateEntered.await(1, TimeUnit.SECONDS))

        val startNs = System.nanoTime()
        engine.cancel()
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("Lock-free cancel() must not block on generate()", elapsedMs < 250L)
        assertTrue(cancelInvoked.get())

        allowGenerateExit.countDown()
        worker.join(2_000L)
        engine.close()
    }

    @Test
    fun waraqaSessionManagerReleaseHmxIfActiveDestroysHmxAndPreservesCpuSession() {
        val destroyedHandles = mutableListOf<Long>()
        val nextHandle = AtomicInteger(1)
        val fakeBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = nextHandle.getAndIncrement().toLong()
            override fun initEx(q4ocrPath: String, numThreads: Int, dspLibDir: String?): Long = nextHandle.getAndIncrement().toLong()
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String =
                """{"ok":true,"text":"hi"}"""
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String =
                """{"ok":true,"text":"hi"}"""
            override fun exportSearchablePdf(handle: Long, imageBytes: ByteArray, outputPdfPath: String): Int = 0
            override fun destroy(handle: Long) {
                destroyedHandles += handle
            }
        }
        val mgr = WaraqaOcrSessionManager(backend = fakeBackend, isNpuIdleProvider = { true })
        val model = tempFolder.newFile("waraqa.q4ocr").apply { writeBytes(ByteArray(32)) }
        val dspDir = tempFolder.newFolder("dsp_hmx")

        // Open CPU-only session -> releaseHmxIfActive() must preserve it
        mgr.recognizePageRgba(model.absolutePath, ByteArray(16), 2, 2, autoOrient = true, dspLibDir = null)
        assertFalse(mgr.releaseHmxIfActive())
        assertTrue(destroyedHandles.isEmpty())

        // Reopen as hybrid HMX -> releaseHmxIfActive() must destroy it
        mgr.recognizePageRgba(model.absolutePath, ByteArray(16), 2, 2, autoOrient = true, dspLibDir = dspDir.absolutePath)
        assertTrue(mgr.isHybridHmxActive)
        assertTrue(mgr.releaseHmxIfActive())
        assertFalse(mgr.isHybridHmxActive)
        assertTrue(destroyedHandles.isNotEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // #160 [PR157-1] / #149 / #158 / #163 / #151: Image OOM guard, engine diag, lease timeouts, UI RTL
    // ---------------------------------------------------------------------------------------------

    @Test
    fun imageRequiredMbGuardAndEngineFailureDiagnosticsMatchExpectedContracts() {
        assertFalse(
            "Fail-closed until v3.0.2/v4.0.0 native .so enforces HARMONY_IMG_DIT_CACHE_MB",
            HarmonyImageService.NATIVE_SUPPORTS_PATH_A_STRICT_ENV,
        )
        assertEquals(
            4_200L,
            HarmonyImageService.resolveEffectiveImageRequiredMb(
                requestedRequiredMb = 4_200L,
                isImageWorker = true,
                ditCacheMb = -1,
                profileRequiredMemMb = 1_536L,
            ),
        )
        assertEquals(
            1_536L,
            HarmonyImageService.resolveEffectiveImageRequiredMb(
                requestedRequiredMb = 4_200L,
                isImageWorker = true,
                ditCacheMb = -1,
                profileRequiredMemMb = 1_536L,
                nativeSupportsPathAStrictEnv = true,
            ),
        )
        assertEquals(
            4_200L,
            HarmonyImageService.resolveEffectiveImageRequiredMb(
                requestedRequiredMb = 4_200L,
                isImageWorker = false,
                ditCacheMb = -1,
                profileRequiredMemMb = 1_536L,
                nativeSupportsPathAStrictEnv = true,
            ),
        )
        assertEquals(
            "Engine failed to start (rc=-2): W2 lm_head mismatch",
            HarmonyEngineService.formatStartupFailureMessage(
                rc = -2,
                nativeLoadError = null,
                telemetryErrorMsg = "W2 lm_head mismatch",
            ),
        )

        // [Round-2 P0] Rapid Stop -> Start must join in-flight process-level native stop before starting
        val stopCompleted = AtomicBoolean(false)
        val stopStarted = CountDownLatch(1)
        HarmonyEngineService.dispatchProcessNativeStopAsync {
            stopStarted.countDown()
            Thread.sleep(60L)
            stopCompleted.set(true)
        }
        assertTrue(stopStarted.await(1, TimeUnit.SECONDS))
        HarmonyEngineService.awaitInFlightNativeStop(timeoutMs = 2_000L)
        assertTrue("awaitInFlightNativeStop must block until teardown finishes", stopCompleted.get())
    }

    @Test
    fun hardwareLeaseSchedulerSkipsOptionalPromptArchitectTimeoutAndScalesMingBudget() = runBlocking {
        assertEquals(HardwareLeaseScheduler.DEFAULT_IMAGE_PIPELINE_BUDGET_MS, HardwareLeaseScheduler.recommendedImagePipelineBudgetMs(steps = 4))
        assertEquals(HardwareLeaseScheduler.MING_IMAGE_PIPELINE_BUDGET_MS, HardwareLeaseScheduler.recommendedImagePipelineBudgetMs(steps = 8))

        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = 8,
            requiredMemMb = 3_800L,
            includePromptDrafting = true,
        )
        val promptStage = stages.first { it.stageId == "prompt_architect" } as AgentStage.LlmStage
        val renderStage = stages.first { it.stageId == "render_initial" } as AgentStage.ImageT2iStage
        assertTrue(promptStage.optionalSkippable)
        assertEquals(HardwareLeaseScheduler.MING_IMAGE_STAGE_TIMEOUT_MS, renderStage.timeoutMs)

        val cancelCalled = AtomicBoolean(false)
        val fakeExec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(
                thermalStatus = 0,
                thermalHeadroom30s = 0.2f,
                batteryPercent = 90,
                isCharging = true,
            )
            override fun readMemAvailableMb(): Long = 6_000L
            override fun readLiveMemorySnapshot() = LiveMemorySnapshot.fromMb(memTotalMb = 12_288L, memAvailMb = 6_000L)
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun runLlmStage(
                stage: AgentStage.LlmStage,
                messages: List<WireChatMessage>,
                blackboard: PipelineBlackboard,
            ): String {
                delay(500L)
                return "too late"
            }
            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = listOf(ImageRenderSlotResult("slot_1", success = true, savedMediaRef = "img_ok"))
            override fun cancelActiveNativeWork(runId: Long) {
                cancelCalled.set(true)
            }
        }
        val scheduler = HardwareLeaseScheduler(executor = fakeExec)
        val bb = PipelineBlackboard(
            runId = 7L,
            userPrompt = "desert sunset",
            isIncognito = false,
            isArabicUi = false,
        )
        val shortStages: List<AgentStage> = listOf(
            promptStage.copy(timeoutMs = 50L),
            renderStage.copy(timeoutMs = 2_000L),
        )
        val res = scheduler.run(stages = shortStages, blackboard = bb, totalBudgetMs = 5_000L)
        assertTrue("Optional prompt_architect timeout must skip cleanly into render_initial", res.success)
        assertEquals(listOf("img_ok"), bb.generatedImageRefs)
        assertFalse(cancelCalled.get())
    }

    @Test
    fun viewModelPureHelpersAndArabicUiFormattersHandleEdgeCases() {
        assertNull(HarmonyViewModel.computeSafeBitmapDecodeSampleSize(rawWidth = 8_000, rawHeight = 8_000))
        assertNull(HarmonyViewModel.computeSafeBitmapDecodeSampleSize(rawWidth = 0, rawHeight = 100))
        assertEquals(1, HarmonyViewModel.computeSafeBitmapDecodeSampleSize(rawWidth = 1024, rawHeight = 768))
        assertEquals(2, HarmonyViewModel.computeSafeBitmapDecodeSampleSize(rawWidth = 4096, rawHeight = 2048))

        assertEquals("Clean summary", HarmonyViewModel.stripThinkTagsForSummary("<think>secret chain</think>\nClean summary"))
        assertEquals("Partial", HarmonyViewModel.stripThinkTagsForSummary("Partial<think>unclosed reasoning"))

        val xml = HarmonyViewModel.serializeToolCallsAsQwenXml(
            listOf(ParsedMcpToolCall(id = "c1", rawName = "office_read", arguments = JSONObject().put("path", "a.xlsx"))),
        )
        assertTrue(xml.contains("<tool_call>"))
        assertTrue(xml.contains("office_read"))

        // [Round-2 P0/P1] Cross-chat finalization & MCP first-start reconfigure guards
        assertTrue(HarmonyViewModel.shouldFinalizeTurnIntoCurrentChat("conv1", "conv1", 5L, 5L))
        assertFalse(HarmonyViewModel.shouldFinalizeTurnIntoCurrentChat("conv2", "conv1", 6L, 5L))
        assertFalse(HarmonyViewModel.shouldFinalizeTurnIntoCurrentChat("", "conv1", 6L, 5L))
        assertFalse(HarmonyViewModel.shouldFinalizeTurnIntoCurrentChat("conv1", "conv1", 6L, 5L))
        assertTrue(HarmonyViewModel.shouldClearGeneratingFlag(currentTurnId = 10L, turnId = 10L))
        assertFalse(HarmonyViewModel.shouldClearGeneratingFlag(currentTurnId = 11L, turnId = 10L))
        assertTrue(HarmonyViewModel.shouldAttemptMcpReconfigure(serverLazyInitialized = false, startOrRunning = true))
        assertFalse(HarmonyViewModel.shouldAttemptMcpReconfigure(serverLazyInitialized = false, startOrRunning = false))

        assertTrue(formatDownloadEta(95L, isArabic = true).contains("متبقي"))
        assertTrue(formatDownloadEta(95L, isArabic = false).contains("1m 35s left"))
        assertTrue(formatGentleStatusBanner("Engine failed to start (rc=-1): boom", isArabic = true).contains("تعذّر تشغيل المحرك المحلي"))
        assertTrue(formatSelfHealBanner("Switched to CPU fallback due to memory pressure", isArabic = true).contains("وضع المعالج"))
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun sendRawHttp(port: Int, raw: String, shutdownOutput: Boolean = false): String {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 2_000
            val out = s.getOutputStream()
            out.write(raw.toByteArray(Charsets.UTF_8))
            out.flush()
            if (shutdownOutput) s.shutdownOutput()
            val buf = ByteArray(4096)
            val n = s.getInputStream().read(buf)
            return if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
        }
    }

    private class InMemorySharedPrefs(
        private val map: MutableMap<String, String>,
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (value == null) map.remove(key) else map[key] = value
                }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = this
            override fun putLong(key: String?, value: Long) = this
            override fun putFloat(key: String?, value: Float) = this
            override fun putBoolean(key: String?, value: Boolean) = this
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) map.remove(key)
            }
            override fun clear(): SharedPreferences.Editor = apply { map.clear() }
            override fun commit(): Boolean = true
            override fun apply() = Unit
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
