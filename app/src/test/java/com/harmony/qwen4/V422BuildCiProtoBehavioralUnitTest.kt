// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.BoundedWakeLockGracePolicy
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.ServiceGenerationFence
import com.harmony.qwen4.engine.TileStartProxyActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavioral & build/CI/script regression tests for Android Batch A-5 (`#298`, `#299`, `#307`, `#384`):
 * 1. `#384`: Zero hardcoded SHA-256 constants in `scripts/fetch_engine.{sh,ps1}` plus live
 *    subprocess verification of valid staging, missing `artifacts.ocr_jni_arm64` fail-closed error,
 *    `required=false` rejection, and binary tamper rejection.
 * 2. `#307`: `app/build.gradle.kts` derives `verifyStagedEngineSha256` strictness from the resolved
 *    AGP variant task graph (`androidComponents.onVariants` + `gradle.taskGraph.whenReady`) instead
 *    of brittle `startParameter.taskNames` strings.
 * 3. `#299`: `.github/workflows/ci-verify.yml` compiles `:app:assemblePlayDebugAndroidTest`, audits
 *    the compiled APK/DEX + `@Test` entrypoints, preserves WS1 self-hosted routing, and drops the
 *    vacuous `Assume.assumeTrue` string meta-test.
 * 4. `#298`: Real behavioral unit tests for `HarmonyApiClient.streamChatCompletion` cancellation
 *    (pre-header stall and mid-stream stall), `MediaEncoder.decodeTwoPassFromStream` bounded
 *    subsampling and stream cleanup, `BoundedWakeLockGracePolicy` / `ServiceGenerationFence`
 *    monotonic clock behavior, and `TileStartProxyActivity.isCoreModelInstalled`.
 */
class V422BuildCiProtoBehavioralUnitTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder(
        File(System.getProperty("user.dir") ?: ".", "build/tmp/v422_a5_unit_test").apply { mkdirs() },
    )

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("..", "app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate app file $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate repo file $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { b -> String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF) }

    private fun runHostFetchEngine(
        fakeRepoDir: File,
        fakeEngineDir: File,
    ): Pair<Int, String> {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).contains("win")
        val cmd = if (isWindows) {
            listOf(
                "powershell",
                "-NoProfile",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                File(fakeRepoDir, "scripts/fetch_engine.ps1").absolutePath,
                "-EngineDir",
                fakeEngineDir.absolutePath,
            )
        } else {
            listOf(
                "bash",
                File(fakeRepoDir, "scripts/fetch_engine.sh").absolutePath,
                "--engine-dir",
                fakeEngineDir.absolutePath,
            )
        }
        val proc = ProcessBuilder(cmd)
            .directory(fakeRepoDir)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val finished = proc.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            throw AssertionError("fetch_engine subprocess timed out after 30s; partial output:\n$output")
        }
        return proc.exitValue() to output
    }

    // =========================================================================
    // 1. #384: Zero hardcoded OCR SHA-256 in fetch_engine.{sh,ps1} + live exec
    // =========================================================================

    @Test
    fun issue384_fetchEngineScriptsHaveZeroHardcodedDigestsAndEnforceManifestOcrEntries() {
        val fetchShFile = resolveRepoFile("scripts/fetch_engine.sh")
        val fetchPs1File = resolveRepoFile("scripts/fetch_engine.ps1")
        val fetchSh = fetchShFile.readText(Charsets.UTF_8)
        val fetchPs1 = fetchPs1File.readText(Charsets.UTF_8)

        val hardcodedShaRe = Regex("""\b[0-9a-fA-F]{64}\b""")
        assertEquals(
            "scripts/fetch_engine.sh must NEVER hardcode stale 64-hex SHA-256 digests",
            emptyList<String>(),
            hardcodedShaRe.findAll(fetchSh).map { it.value }.toList(),
        )
        assertEquals(
            "scripts/fetch_engine.ps1 must NEVER hardcode stale 64-hex SHA-256 digests",
            emptyList<String>(),
            hardcodedShaRe.findAll(fetchPs1).map { it.value }.toList(),
        )

        // Behavioral execution test against an isolated temp repo copy
        val fakeRepo = tempFolder.newFolder("fake_repo")
        val fakeScripts = File(fakeRepo, "scripts").apply { mkdirs() }
        fetchShFile.copyTo(File(fakeScripts, "fetch_engine.sh"), overwrite = true)
        fetchPs1File.copyTo(File(fakeScripts, "fetch_engine.ps1"), overwrite = true)

        val fakeEngine = tempFolder.newFolder("fake_engine")
        val ocrSo = File(fakeEngine, "src_ocr/build/libharmony_ocr_engine.so").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0x02, 0x01, 0x01, 0x00))
        }
        val ocrModel = File(fakeEngine, "hw_quant/ocr/out/waraqa_v1_q8.q4ocr").apply {
            parentFile!!.mkdirs()
            writeBytes("Q4OCR_TEST_PAYLOAD".toByteArray(Charsets.UTF_8))
        }
        val shaSo = sha256Hex(ocrSo.readBytes())
        val shaModel = sha256Hex(ocrModel.readBytes())

        fun writeManifest(includeOcrSo: Boolean = true, ocrSoRequired: Boolean = true, ocrSoSha: String = shaSo) {
            val artifacts = JSONObject()
            if (includeOcrSo) {
                artifacts.put(
                    "ocr_jni_arm64",
                    JSONObject().apply {
                        put("filename", "libharmony_ocr_engine.so")
                        put("local_relpath", "src_ocr/build/libharmony_ocr_engine.so")
                        put("stage_relpath", "app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so")
                        put("sha256", ocrSoSha)
                        put("required", ocrSoRequired)
                    },
                )
            }
            artifacts.put(
                "waraqa_ocr_model",
                JSONObject().apply {
                    put("filename", "waraqa_v1_q8.q4ocr")
                    put("local_relpath", "hw_quant/ocr/out/waraqa_v1_q8.q4ocr")
                    put("stage_relpath", "app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr")
                    put("sha256", shaModel)
                    put("required", true)
                },
            )
            val root = JSONObject().apply {
                put("engine_release_tag", "v4.2.2-test")
                put("engine_repo", "https://github.com/midhatn/harmony-hexagon-v81")
                put("artifacts", artifacts)
            }
            File(fakeRepo, "ENGINE_VERSION.json").writeText(root.toString(2), Charsets.UTF_8)
        }

        // Case A: Valid manifest stages and verifies binaries dynamically from ENGINE_VERSION.json
        writeManifest()
        val (okExit, okOut) = runHostFetchEngine(fakeRepo, fakeEngine)
        assertEquals("Expected valid fetch_engine invocation to succeed:\n$okOut", 0, okExit)
        assertTrue(File(fakeRepo, "app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so").isFile)
        assertTrue(File(fakeRepo, "app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr").isFile)
        assertEquals(
            File(fakeRepo, "ENGINE_VERSION.json").readText(Charsets.UTF_8),
            File(fakeRepo, "app/src/main/assets/ENGINE_VERSION.json").readText(Charsets.UTF_8),
        )

        // Case B: Omitting artifacts.ocr_jni_arm64 fails closed naming the missing manifest key (never a stale SHA)
        writeManifest(includeOcrSo = false)
        val (missingExit, missingOut) = runHostFetchEngine(fakeRepo, fakeEngine)
        assertTrue("Omitting artifacts.ocr_jni_arm64 must fail closed (exit=$missingExit)", missingExit != 0)
        assertTrue(
            "Error must identify missing manifest key artifacts.ocr_jni_arm64, got:\n$missingOut",
            missingOut.contains("artifacts.ocr_jni_arm64"),
        )
        assertFalse(
            "Missing manifest key must NOT report a misleading SHA-256 mismatch:\n$missingOut",
            missingOut.contains("SHA-256 mismatch"),
        )

        // Case C: Marking artifacts.ocr_jni_arm64 required=false fails closed
        writeManifest(includeOcrSo = true, ocrSoRequired = false)
        val (optExit, optOut) = runHostFetchEngine(fakeRepo, fakeEngine)
        assertTrue("required=false on ocr_jni_arm64 must fail closed (exit=$optExit)", optExit != 0)
        assertTrue("Error must name artifacts.ocr_jni_arm64:\n$optOut", optOut.contains("artifacts.ocr_jni_arm64"))

        // Case D: Tampered digest fails closed with SHA-256 mismatch
        val wrongSha = if (shaSo.startsWith("0")) "1" + shaSo.drop(1) else "0" + shaSo.drop(1)
        writeManifest(includeOcrSo = true, ocrSoRequired = true, ocrSoSha = wrongSha)
        val (badExit, badOut) = runHostFetchEngine(fakeRepo, fakeEngine)
        assertTrue("Tampered SHA-256 must fail closed (exit=$badExit)", badExit != 0)
        assertTrue("Error must report SHA-256 mismatch:\n$badOut", badOut.contains("SHA-256 mismatch"))
    }

    // =========================================================================
    // 2. #307: Variant-graph strictness on verifyStagedEngineSha256
    // =========================================================================

    @Test
    fun issue307_buildGradleDerivesShaGateStrictnessFromVariantTaskGraphNotTaskNameStrings() {
        val gradle = resolveAppFile("build.gradle.kts").readText(Charsets.UTF_8)

        assertFalse(
            "verifyStagedEngineSha256 must NOT infer release strictness from literal startParameter.taskNames strings",
            gradle.contains("startParameter.taskNames"),
        )
        assertFalse(
            "Legacy task-name heuristic isReleasePackageInvocation must be removed",
            gradle.contains("isReleasePackageInvocation"),
        )
        assertTrue(
            "app/build.gradle.kts must register non-debug packaging tasks via AGP androidComponents.onVariants",
            gradle.contains("androidComponents.onVariants"),
        )
        assertTrue(
            "app/build.gradle.kts must evaluate strictness from resolved gradle.taskGraph.whenReady",
            gradle.contains("gradle.taskGraph.whenReady"),
        )
        assertTrue(
            "verifyStagedEngineSha256 must declare requireAllStaged as a Gradle task input",
            gradle.contains("inputs.property(\"requireAllStaged\", requireAllStagedProp)"),
        )
        assertTrue(
            "verifyStagedEngineSha256 must warn visibly when missing-required check is skipped or bypassed",
            gradle.contains("Skipping missing-required check") &&
                gradle.contains("explicitly bypassed while non-debug packaging tasks are in graph"),
        )
        assertTrue(
            "verifyStagedEngineSha256 must still fail closed on missing required native binaries",
            gradle.contains("Missing required staged native binary"),
        )
    }

    // =========================================================================
    // 3. #299: CI androidTest compile + DEX/@Test audit + vacuous meta-test gone
    // =========================================================================

    @Test
    fun issue299_ciVerifyCompilesPlayDebugAndroidTestAndRemovesVacuousSkipGuardMetaTest() {
        val ciVerify = resolveRepoFile(".github/workflows/ci-verify.yml").readText(Charsets.UTF_8)
        assertTrue(
            "ci-verify.yml must compile :app:assemblePlayDebugAndroidTest in CI",
            ciVerify.contains(":app:assemblePlayDebugAndroidTest"),
        )
        assertTrue(
            "ci-verify.yml must audit the assembled app-play-debug-androidTest.apk",
            ciVerify.contains("app-play-debug-androidTest.apk"),
        )
        assertTrue(
            "ci-verify.yml must verify compiled LiveEngineInstrumentedTest @Test entrypoints",
            ciVerify.contains("LiveEngineInstrumentedTest") &&
                ciVerify.contains("testDeviceProbeAndSkelExtraction") &&
                ciVerify.contains("testEngineServiceEndToEndChatAndHealth") &&
                ciVerify.contains("org\\.junit\\.Test"),
        )
        assertTrue(
            "ci-verify.yml must preserve WS1 self-hosted runner routing",
            ciVerify.contains("vars.USE_SELF_HOSTED_CI == 'true'") &&
                ciVerify.contains("harmony-ci"),
        )
        assertTrue(
            "ci-verify.yml must preserve static hygiene checks",
            ciVerify.contains("CRLF=") &&
                ciVerify.contains("SPDX_MISSING=") &&
                ciVerify.contains("HYGIENE_LEAKS="),
        )

        val localPowerTest = resolveAppFile("src/test/java/com/harmony/qwen4/LocalPowerUxCanvasApiUnitTest.kt")
            .readText(Charsets.UTF_8)
        assertFalse(
            "Vacuous JVM skip-guard string meta-test on LiveEngineInstrumentedTest must be removed",
            localPowerTest.contains("liveTestSrc.contains(\"Assume.assumeTrue(\")"),
        )
    }

    // =========================================================================
    // 4. #298: Real behavioral tests replacing brittle source-substring greps
    // =========================================================================

    @Test
    fun issue298_harmonyApiClientCancellationBeforeHeadersAndMidStreamPropagatesCleanly() = runBlocking {
        // Scenario A: sendPrewarm cancels an in-flight stalled HTTP call BEFORE response headers arrive
        // via suspendCancellableCoroutine + invokeOnCancellation { call.cancel() }
        val preHeaderAccepted = CountDownLatch(1)
        val preHeaderDisconnected = CountDownLatch(1)
        val preHeaderServer = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val preHeaderThread = Thread {
            try {
                preHeaderServer.accept().use { sock ->
                    sock.soTimeout = 5_000
                    preHeaderAccepted.countDown()
                    val inp = sock.getInputStream()
                    val buf = ByteArray(256)
                    // Drain request then wait for client to cancel/close the socket without writing headers
                    while (true) {
                        val n = try {
                            inp.read(buf)
                        } catch (_: Throwable) {
                            -1
                        }
                        if (n < 0) break
                    }
                }
            } catch (_: Throwable) {
                // Expected on cancel/close
            } finally {
                preHeaderDisconnected.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }

        val preHeaderCancelled = AtomicBoolean(false)
        try {
            val client = HarmonyApiClient()
            val job = launch(Dispatchers.IO) {
                try {
                    client.sendPrewarm(
                        port = preHeaderServer.localPort,
                        messages = listOf(WireChatMessage(role = "user", content = "pre-header cancel")),
                        draftText = "typing draft",
                        reasoningEffort = "off",
                    )
                } catch (ce: CancellationException) {
                    preHeaderCancelled.set(true)
                    throw ce
                }
            }
            assertTrue("Loopback server should accept prewarm request", preHeaderAccepted.await(5, TimeUnit.SECONDS))
            delay(50L)
            job.cancel()
            withTimeout(3_000L) { job.join() }
            assertTrue("Pre-header cancel MUST propagate CancellationException", preHeaderCancelled.get())
            assertTrue(
                "Pre-header cancel must promptly close the underlying TCP socket",
                preHeaderDisconnected.await(3, TimeUnit.SECONDS),
            )
        } finally {
            runCatching { preHeaderServer.close() }
            runCatching { preHeaderThread.join(1_000L) }
        }

        // Scenario B: active SSE stream cancelled mid-stream propagates CancellationException cleanly
        // without swallowing it into ChatStreamEvent.Error and closes the HTTP response stream
        val twoChunksObserved = CountDownLatch(2)
        val midStreamDisconnected = CountDownLatch(1)
        val midStreamServer = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val midStreamThread = Thread {
            try {
                midStreamServer.accept().use { sock ->
                    sock.soTimeout = 5_000
                    val inp = sock.getInputStream()
                    val headerBuf = StringBuilder()
                    while (!headerBuf.endsWith("\r\n\r\n")) {
                        val b = inp.read()
                        if (b < 0) break
                        headerBuf.append(b.toChar())
                    }
                    val out = sock.getOutputStream()
                    val resp = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/event-stream\r\n")
                        append("Connection: close\r\n\r\n")
                        append("data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"step1\"},\"finish_reason\":null}]}\n\n")
                        append("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"answer\"},\"finish_reason\":null}]}\n\n")
                    }
                    out.write(resp.toByteArray(Charsets.UTF_8))
                    out.flush()
                    val tick = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\".\"},\"finish_reason\":null}]}\n\n"
                        .toByteArray(Charsets.UTF_8)
                    repeat(200) {
                        Thread.sleep(20L)
                        out.write(tick)
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
                // Expected when cancelled collector closes response/socket
            } finally {
                midStreamDisconnected.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }

        val midEvents = CopyOnWriteArrayList<ChatStreamEvent>()
        val midCancelled = AtomicBoolean(false)
        try {
            val client = HarmonyApiClient()
            val job = launch(Dispatchers.IO) {
                try {
                    client.streamChatCompletion(
                        endpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = midStreamServer.localPort),
                        model = "qwen4",
                        messages = listOf(WireChatMessage(role = "user", content = "mid-stream cancel")),
                        reasoningEffort = "medium",
                    ).collect { ev ->
                        midEvents += ev
                        if (ev is ChatStreamEvent.ReasoningDelta || ev is ChatStreamEvent.ContentDelta) {
                            twoChunksObserved.countDown()
                        }
                    }
                } catch (ce: CancellationException) {
                    midCancelled.set(true)
                    throw ce
                }
            }
            assertTrue("Expected both reasoning and content deltas before cancel", twoChunksObserved.await(5, TimeUnit.SECONDS))
            job.cancel()
            withTimeout(3_000L) { job.join() }
            assertTrue("Mid-stream cancel MUST propagate CancellationException", midCancelled.get())
            assertTrue(midEvents.any { it is ChatStreamEvent.ReasoningDelta && it.text == "step1" })
            assertTrue(midEvents.any { it is ChatStreamEvent.ContentDelta && it.text == "answer" })
            assertFalse("Mid-stream cancel must NOT emit synthetic Error", midEvents.any { it is ChatStreamEvent.Error })
            assertTrue(
                "Mid-stream cancel must close the underlying HTTP socket promptly",
                midStreamDisconnected.await(3, TimeUnit.SECONDS),
            )
        } finally {
            runCatching { midStreamServer.close() }
            runCatching { midStreamThread.join(1_000L) }
        }
    }

    @Test
    fun issue298_mediaEncoderTwoPassStreamingBoundsMemoryAndCleansUpOnErrors() {
        // 1. Power-of-2 subsampling keeps large images bounded without slurping full files
        assertEquals(1, MediaEncoder.computeSubsampleFactor(1024, 768, maxDim = 1024))
        assertEquals(2, MediaEncoder.computeSubsampleFactor(4096, 3072, maxDim = 1024))
        assertEquals(4, MediaEncoder.computeSubsampleFactor(8192, 6144, maxDim = 1024))
        assertEquals(8, MediaEncoder.computeSubsampleFactor(16_384, 12_288, maxDim = 1024))
        assertEquals(8, MediaEncoder.computeSubsampleFactor(12_288, 16_384, maxDim = 1024))

        // 2. Invalid bounds fail closed on Pass 1 without ever opening Pass 2
        val badOpens = AtomicInteger(0)
        val badCloses = AtomicInteger(0)
        val badRes = MediaEncoder.decodeTwoPassFromStream(
            openStream = {
                badOpens.incrementAndGet()
                Closeable { badCloses.incrementAndGet() }
            },
            readBounds = { 0 to 1024 },
            maxDim = 1024,
            decodeWithSampleSize = { _, _ -> "unreachable" },
        )
        assertTrue("Invalid dimensions must fail closed", badRes.isFailure)
        assertEquals("Pass 2 must NOT open when Pass 1 bounds are invalid", 1, badOpens.get())
        assertEquals("Pass 1 stream must still be closed", 1, badCloses.get())

        // 3. Null Pass-2 open fails cleanly with balanced close count
        val nullPass2Opens = AtomicInteger(0)
        val nullPass2Closes = AtomicInteger(0)
        val nullPass2Res = MediaEncoder.decodeTwoPassFromStream(
            openStream = {
                if (nullPass2Opens.incrementAndGet() == 1) Closeable { nullPass2Closes.incrementAndGet() } else null
            },
            readBounds = { 4096 to 3072 },
            maxDim = 1024,
            decodeWithSampleSize = { _, _ -> "unreachable" },
        )
        assertTrue(nullPass2Res.isFailure)
        assertEquals(2, nullPass2Opens.get())
        assertEquals(1, nullPass2Closes.get())

        // 4. Null decode result on Pass 2 closes both streams cleanly
        val failDecodeOpens = AtomicInteger(0)
        val failDecodeCloses = AtomicInteger(0)
        val failDecodeRes = MediaEncoder.decodeTwoPassFromStream<Closeable, String>(
            openStream = {
                failDecodeOpens.incrementAndGet()
                Closeable { failDecodeCloses.incrementAndGet() }
            },
            readBounds = { 8000 to 6000 },
            maxDim = 1024,
            decodeWithSampleSize = { _, sample ->
                assertEquals(2, sample)
                null
            },
        )
        assertTrue(failDecodeRes.isFailure)
        assertEquals(2, failDecodeOpens.get())
        assertEquals(2, failDecodeCloses.get())
    }

    @Test
    fun issue298_engineMonotonicClockPolicyAndTileCoreModelChecksWorkBehaviorally() {
        // BoundedWakeLockGracePolicy tracks purely monotonic elapsed time
        val policy = BoundedWakeLockGracePolicy(graceWindowMs = 6_000L, activeTimeoutMs = 600_000L)
        val baseMono = 900_000_000L
        val busy = policy.evaluate(engineRunning = true, baseShouldHold = true, explicitStop = false, nowElapsedMs = baseMono)
        assertTrue(busy.shouldHold && !busy.inGraceWindow)
        val enteredGrace = policy.evaluate(engineRunning = true, baseShouldHold = false, explicitStop = false, nowElapsedMs = baseMono + 500L)
        assertTrue(enteredGrace.shouldHold && enteredGrace.inGraceWindow)
        assertEquals(6_000L, enteredGrace.acquireTimeoutMs)
        val midGrace = policy.evaluate(engineRunning = true, baseShouldHold = false, explicitStop = false, nowElapsedMs = baseMono + 4_500L)
        assertTrue(midGrace.shouldHold && midGrace.inGraceWindow)
        assertEquals(2_000L, midGrace.acquireTimeoutMs)
        val expiredGrace = policy.evaluate(engineRunning = true, baseShouldHold = false, explicitStop = false, nowElapsedMs = baseMono + 6_500L)
        assertFalse(expiredGrace.shouldHold)
        assertEquals(0L, expiredGrace.acquireTimeoutMs)

        // Renewal cadence triggers on transition into grace and after renewIntervalMs while held
        assertTrue(
            BoundedWakeLockGracePolicy.shouldRenewWakeLock(
                isHeld = true,
                inGraceWindow = true,
                wasInGraceWindow = false,
                nowElapsedMs = baseMono + 500L,
                lastAcquireElapsedMs = baseMono,
                renewIntervalMs = 240_000L,
            ),
        )
        assertFalse(
            BoundedWakeLockGracePolicy.shouldRenewWakeLock(
                isHeld = true,
                inGraceWindow = false,
                wasInGraceWindow = false,
                nowElapsedMs = baseMono + 10_000L,
                lastAcquireElapsedMs = baseMono,
                renewIntervalMs = 240_000L,
            ),
        )
        assertTrue(
            BoundedWakeLockGracePolicy.shouldRenewWakeLock(
                isHeld = true,
                inGraceWindow = false,
                wasInGraceWindow = false,
                nowElapsedMs = baseMono + 240_000L,
                lastAcquireElapsedMs = baseMono,
                renewIntervalMs = 240_000L,
            ),
        )

        // ServiceGenerationFence rejects stale generation stops across rapid restarts
        val fence = ServiceGenerationFence()
        val g1 = fence.nextGeneration()
        val g2 = fence.nextGeneration()
        assertFalse(fence.shouldHonorStop(g1))
        assertTrue(fence.shouldHonorStop(g2))
        assertTrue(fence.shouldHonorStop(ServiceGenerationFence.UNFENCED_GENERATION))

        // TileStartProxyActivity.isCoreModelInstalled validates non-empty model + tokenizer files
        val modelDir = tempFolder.newFolder("tile_models")
        val modelFile = File(modelDir, "model.q4rm")
        val tokFile = File(modelDir, "tokenizer.q4t")
        fun cfg(m: String, t: String) = HarmonyEngineService.StartConfig(
            modelPath = m,
            engramPath = "",
            tokenizerPath = t,
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 4096,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
        )
        assertFalse(TileStartProxyActivity.isCoreModelInstalled(cfg("", "")))
        assertFalse(TileStartProxyActivity.isCoreModelInstalled(cfg(modelFile.absolutePath, tokFile.absolutePath)))
        modelFile.writeBytes(ByteArray(0))
        tokFile.writeBytes(byteArrayOf(1, 2, 3))
        assertFalse("0-byte model file must fail installed check", TileStartProxyActivity.isCoreModelInstalled(cfg(modelFile.absolutePath, tokFile.absolutePath)))
        modelFile.writeBytes(byteArrayOf(4, 5, 6))
        assertTrue("Non-empty model + tokenizer must pass installed check", TileStartProxyActivity.isCoreModelInstalled(cfg(modelFile.absolutePath, tokFile.absolutePath)))
    }
}
