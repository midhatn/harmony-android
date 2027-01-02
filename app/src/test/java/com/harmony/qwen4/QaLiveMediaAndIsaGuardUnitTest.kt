// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.HybridSearchOutcome
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.ocr.NativeWaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.NativeHarmonyAudioBackend
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File

class QaLiveMediaAndIsaGuardUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private class TrackedStream(val id: Int) : Closeable {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

    // ---- 1. S4 Photo Library Two-Pass Decode Fix (MediaEncoder) ----

    @Test
    fun mediaEncoderTwoPassStreamDecodeSucceedsWhenBoundsDecodeReturnsNullByAndroidContract() {
        val openedStreams = mutableListOf<TrackedStream>()
        var observedSampleSize = -1

        // Simulate Android's BitmapFactory.decodeStream(..., inJustDecodeBounds = true):
        // it always returns null while populating outWidth/outHeight via side effects.
        val res = MediaEncoder.decodeTwoPassFromStream(
            openStream = {
                val stream = TrackedStream(openedStreams.size + 1)
                openedStreams += stream
                stream
            },
            readBounds = { _ ->
                // Side-effect bounds populated for a 4096x3072 high-res photo (>= 4*maxDim -> sampleSize=2)
                4096 to 3072
            },
            maxDim = 1024,
            decodeWithSampleSize = { stream, sampleSize ->
                assertEquals("Pass 2 must receive a fresh second stream", 2, stream.id)
                observedSampleSize = sampleSize
                "decoded_bitmap_4096x3072_sample_$sampleSize"
            },
        )

        assertTrue("Valid gallery photo must succeed", res.isSuccess)
        assertEquals("decoded_bitmap_4096x3072_sample_2", res.getOrNull())
        assertEquals(2, observedSampleSize)
        assertEquals(2, openedStreams.size)
        assertTrue("Pass 1 stream must be closed", openedStreams[0].closed)
        assertTrue("Pass 2 stream must be closed", openedStreams[1].closed)
    }

    @Test
    fun mediaEncoderTwoPassStreamDecodeHandlesNullStreamsInvalidBoundsAndNullDecodeCleanly() {
        // 1. Pass 1 openStream returns null -> "Unable to read image"
        val unreadablePass1 = MediaEncoder.decodeTwoPassFromStream<TrackedStream, String>(
            openStream = { null },
            readBounds = { 100 to 100 },
            maxDim = 1024,
            decodeWithSampleSize = { _, _ -> "ok" },
        )
        assertTrue(unreadablePass1.isFailure)
        assertEquals("Unable to read image", unreadablePass1.exceptionOrNull()?.message)

        // 2. Corrupt/non-image bounds (0x0 or -1x-1) -> "Unsupported image format" without opening pass 2
        val badBoundsStreams = mutableListOf<TrackedStream>()
        val badBounds = MediaEncoder.decodeTwoPassFromStream<TrackedStream, String>(
            openStream = { TrackedStream(badBoundsStreams.size + 1).also { badBoundsStreams += it } },
            readBounds = { -1 to -1 },
            maxDim = 1024,
            decodeWithSampleSize = { _, _ -> throw AssertionError("Must not open/decode pass 2 on invalid bounds") },
        )
        assertTrue(badBounds.isFailure)
        assertEquals("Unsupported image format", badBounds.exceptionOrNull()?.message)
        assertEquals(1, badBoundsStreams.size)
        assertTrue(badBoundsStreams[0].closed)

        // 3. Pass 2 openStream returns null -> "Unable to read image"
        var openCount = 0
        val unreadablePass2 = MediaEncoder.decodeTwoPassFromStream<TrackedStream, String>(
            openStream = {
                openCount++
                if (openCount == 1) TrackedStream(1) else null
            },
            readBounds = { 800 to 600 },
            maxDim = 1024,
            decodeWithSampleSize = { _, _ -> "ok" },
        )
        assertTrue(unreadablePass2.isFailure)
        assertEquals("Unable to read image", unreadablePass2.exceptionOrNull()?.message)

        // 4. Pass 2 decode returns null -> "Unsupported image format" and closes both streams
        val nullDecodeStreams = mutableListOf<TrackedStream>()
        val nullDecode = MediaEncoder.decodeTwoPassFromStream<TrackedStream, String>(
            openStream = { TrackedStream(nullDecodeStreams.size + 1).also { nullDecodeStreams += it } },
            readBounds = { 1200 to 900 },
            maxDim = 1024,
            decodeWithSampleSize = { _, _ -> null },
        )
        assertTrue(nullDecode.isFailure)
        assertEquals("Unsupported image format", nullDecode.exceptionOrNull()?.message)
        assertEquals(2, nullDecodeStreams.size)
        assertTrue(nullDecodeStreams.all { it.closed })
    }

    @Test
    fun mediaEncoderSubsampleFactorAndSourceRegressionGuardAreSound() {
        assertEquals(1, MediaEncoder.computeSubsampleFactor(800, 600, maxDim = 1024))
        assertEquals(1, MediaEncoder.computeSubsampleFactor(2048, 1536, maxDim = 1024))
        assertEquals(2, MediaEncoder.computeSubsampleFactor(4096, 3072, maxDim = 1024))
        assertEquals(4, MediaEncoder.computeSubsampleFactor(8192, 6144, maxDim = 1024))
        // Non-positive maxDim must clamp safely without looping
        assertTrue(MediaEncoder.computeSubsampleFactor(1024, 768, maxDim = 0) >= 1)
        assertTrue(MediaEncoder.computeSubsampleFactor(1024, 768, maxDim = -10) >= 1)

        val src = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaEncoder.kt").readText()
        assertTrue(src.contains("decodeTwoPassFromStream"))
        assertFalse("Must never regress to full-file readBytes()", src.contains(".readBytes()"))
        // Confirm encodeImageUri does not use the broken Elvis check on inJustDecodeBounds decodeStream
        val encodeImageSection = src.substringAfter("suspend fun encodeImageUri").substringBefore("suspend fun encodeCameraFile")
        assertFalse(
            "encodeImageUri must not wrap decodeStream(..., bounds) in an Elvis null return",
            Regex("""decodeStream\([^)]*bounds\)\s*\}\s*\?:""").containsMatchIn(encodeImageSection),
        )
    }

    // ---- 2. S4 ARM64 CPU ISA Guard (asimddp + i8mm) for Audio & Waraqa OCR ----

    @Test
    fun cpuIsaGuardAcceptsOnlyArm64WithBothAsimddpAndI8mmAcrossAllCores() {
        val flagshipSnapdragonCpuInfo = """
            processor	: 0
            BogoMIPS	: 38.40
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm jscvt fcma lrcpc dcpop sha3 sm3 sm4 asimddp sha512 asimdfhm dit uscat ilrcpc flagm ssbs sb paca pacg dcpodp flagm2 frint i8mm bf16 rng bti
            CPU implementer	: 0x51

            processor	: 1
            BogoMIPS	: 38.40
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics asimddp i8mm bf16
            CPU implementer	: 0x51
        """.trimIndent()

        val armv80NoDotProdCpuInfo = """
            processor	: 0
            BogoMIPS	: 38.40
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32
            CPU implementer	: 0x41
        """.trimIndent()

        val armv82DotProdOnlyNoI8mm = """
            processor	: 0
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp asimddp
        """.trimIndent()

        val i8mmOnlyNoAsimddp = """
            processor	: 0
            Features	: fp asimd evtstrm i8mm
        """.trimIndent()

        val heterogeneousCoreMismatch = """
            processor	: 0
            Features	: fp asimd asimddp
            processor	: 4
            Features	: fp asimd asimddp i8mm
        """.trimIndent()

        val x86BerberisCpuInfo = """
            processor	: 0
            vendor_id	: GenuineIntel
            model name	: Android Virtual Processor
            flags		: fpu vme de pse tsc msr pae mce cx8 apic sep mtrr pge mca cmov pat pse36 clflush mmx fxsr sse sse2 ss ht syscall nx lm constant_tsc avx avx2
        """.trimIndent()

        val spoofedSubstringCpuInfo = """
            processor	: 0
            Hardware	: arm64_asimd_i8mm
            Features	: fp myasimd asimd2 myi8mm
        """.trimIndent()

        val checkers = listOf(
            "HarmonyAudioNative" to HarmonyAudioNative::hasRequiredSimdExtensions,
            "WaraqaNativeBridge" to WaraqaNativeBridge::hasRequiredSimdExtensions,
        )

        for ((label, check) in checkers) {
            // Supported ARM64 ABIs (base ARMv8.0-A NEON `asimd` through flagship SM8850 `asimddp+i8mm`)
            assertTrue("$label must accept arm64-v8a with asimddp+i8mm", check(flagshipSnapdragonCpuInfo, "arm64-v8a"))
            assertTrue("$label must accept aarch64 with asimddp+i8mm", check(flagshipSnapdragonCpuInfo, "aarch64"))
            assertTrue("$label must accept arm64 with asimddp+i8mm", check(flagshipSnapdragonCpuInfo, "arm64"))
            assertTrue("$label must accept mixed-case ABI/Features", check("FEATURES : FP ASIMD ASIMDDP I8MM", "ARM64-V8A"))
            assertTrue("$label must accept ARMv8.0-A with standard NEON asimd (runtime dispatch)", check(armv80NoDotProdCpuInfo, "arm64-v8a"))
            assertTrue("$label must accept ARMv8.2 Snapdragon 855/865/888 with asimd+asimddp", check(armv82DotProdOnlyNoI8mm, "arm64-v8a"))
            assertTrue("$label must accept ARM64 with asimd+i8mm", check(i8mmOnlyNoAsimddp, "arm64-v8a"))
            assertTrue("$label must accept heterogeneous ARM64 cores when all have asimd", check(heterogeneousCoreMismatch, "arm64-v8a"))
            assertFalse("$label must reject ARM64 cpuinfo missing asimd", check("Features : fp evtstrm aes", "arm64-v8a"))

            // x86 / Berberis translated hosts (even when ABI is spoofed to arm64-v8a)
            assertFalse("$label must reject x86_64 ABI", check(flagshipSnapdragonCpuInfo, "x86_64"))
            assertFalse("$label must reject x86 ABI", check(flagshipSnapdragonCpuInfo, "x86"))
            assertFalse("$label must reject amd64 ABI", check(flagshipSnapdragonCpuInfo, "amd64"))
            assertFalse("$label must reject armeabi-v7a ABI", check(flagshipSnapdragonCpuInfo, "armeabi-v7a"))
            assertFalse("$label must reject x86 /proc/cpuinfo with no Features line", check(x86BerberisCpuInfo, "arm64-v8a"))
            assertFalse("$label must reject x86 /proc/cpuinfo on x86_64", check(x86BerberisCpuInfo, "x86_64"))

            // Empty, unreadable, or substring-spoofed /proc/cpuinfo
            assertFalse("$label must fail closed on empty cpuinfo", check("", "arm64-v8a"))
            assertFalse("$label must fail closed on blank ABI", check(flagshipSnapdragonCpuInfo, ""))
            assertFalse("$label must reject substring token spoofing", check(spoofedSubstringCpuInfo, "arm64-v8a"))
            assertFalse("$label must reject empty Features value", check("Features :", "arm64-v8a"))
        }
    }

    @Test
    fun resolveEffectiveHostAbiDetectsBerberisTranslatedMismatchAndJvmDefaults() {
        // Native ARM64 Android phone
        assertEquals("arm64-v8a", HarmonyAudioNative.resolveEffectiveHostAbi("arm64-v8a", "aarch64", "aarch64"))
        assertEquals("arm64-v8a", WaraqaNativeBridge.resolveEffectiveHostAbi("arm64-v8a", "aarch64", "aarch64"))

        // Berberis x86_64 emulator reporting x86_64 primary ABI or x86_64 uname
        assertEquals("x86_64", HarmonyAudioNative.resolveEffectiveHostAbi("x86_64", "aarch64", "aarch64"))
        assertEquals("x86_64", HarmonyAudioNative.resolveEffectiveHostAbi("arm64-v8a", "x86_64", "aarch64"))
        assertEquals("x86_64", WaraqaNativeBridge.resolveEffectiveHostAbi("x86_64", "aarch64", "aarch64"))
        assertEquals("x86_64", WaraqaNativeBridge.resolveEffectiveHostAbi("arm64-v8a", "x86_64", "aarch64"))

        // Host JVM fallback when Android Build/Os stubs return null
        assertEquals("amd64", HarmonyAudioNative.resolveEffectiveHostAbi(null, null, "amd64"))
        assertEquals("amd64", WaraqaNativeBridge.resolveEffectiveHostAbi(null, null, "amd64"))
    }

    @Test
    fun nativeAudioBackendFailsClosedWithoutSigillAndFallsBackToSystemTts() {
        assertFalse("Host JVM must report native audio engine unavailable", NativeHarmonyAudioBackend.isAvailable)
        assertTrue(
            "Unavailable reason must clearly report diagnostic details",
            NativeHarmonyAudioBackend.unavailableReason.isNotBlank(),
        )
        assertEquals(0L, HarmonyAudioNative.safeOpen("/tmp/asr.q4aud", "/tmp/tts.q4aud", 4))
        assertEquals(
            HarmonyAudioNative.RC_NOT_LOADED,
            HarmonyAudioNative.safeSynthesizeToWav(1L, "Hello Harmony", "en", "/tmp/out.wav", 1.0f),
        )
        val asrErr = HarmonyAudioNative.parseTranscriptionJson(
            HarmonyAudioNative.safeTranscribeWav(1L, "/tmp/in.wav", "auto"),
        )
        assertFalse(asrErr.ok)
        assertTrue(asrErr.error.isNotBlank())

        // Verify OfflineAudioOrchestrator cleanly falls back to Android system TTS on unsupported ISA
        val modelsDir = tempFolder.newFolder("audio_models_isa")
        val scratchDir = tempFolder.newFolder("audio_scratch_isa")
        val orch = OfflineAudioOrchestrator(
            audioModelsDir = modelsDir,
            scratchDir = scratchDir,
            backend = NativeHarmonyAudioBackend,
        )
        var fallbackSpoken = ""
        val outcome = orch.speakOrFallback(
            text = "Read aloud safely without SIGILL",
            neuralVoiceEnabled = true,
            speed = 1.0f,
            isArabicUi = false,
            onFallbackToSystemTts = { fallbackSpoken = it },
        )
        assertFalse(outcome.usedNeuralEngine)
        assertTrue(outcome.fellBackToSystemTts)
        assertEquals("Read aloud safely without SIGILL", fallbackSpoken)
    }

    @Test
    fun nativeWaraqaBackendAndSessionManagerFailClosedWithClearIsaMessage() {
        assertFalse("Host JVM must report native Waraqa OCR unavailable", WaraqaNativeBridge.isNativeAvailable)
        assertFalse(NativeWaraqaOcrBackend.isAvailable)

        if (!WaraqaNativeBridge.isHostCpuSimdSupported()) {
            assertEquals(
                "Offline Waraqa OCR requires an ARM64 CPU with dotprod/i8mm support on this device",
                WaraqaNativeBridge.loadError,
            )
            assertEquals(
                "Offline Waraqa OCR requires an ARM64 CPU with dotprod/i8mm support on this device",
                NativeWaraqaOcrBackend.unavailableReason,
            )
        }

        val mgr = WaraqaOcrSessionManager(backend = NativeWaraqaOcrBackend)
        val rgba = ByteArray(8 * 8 * 4)

        val pageRes = mgr.recognizePageRgba("/tmp/waraqa.q4ocr", rgba, 8, 8)
        assertFalse(pageRes.available)
        assertFalse(pageRes.isSuccess)
        assertTrue(pageRes.error.isNotBlank())

        val lineRes = mgr.recognizeLineRgba("/tmp/waraqa.q4ocr", rgba, 8, 8)
        assertFalse(lineRes.available)
        assertFalse(lineRes.isSuccess)

        var renderCalls = 0
        val pdfRes = mgr.recognizeRgbaPages("/tmp/waraqa.q4ocr", totalPages = 5) {
            renderCalls++
            Triple(rgba, 8, 8)
        }
        assertFalse(pdfRes.available)
        assertEquals("Must not render PDF pages when native OCR is unavailable", 0, renderCalls)
        assertEquals(0, pdfRes.processedPages)

        val outPdf = File(tempFolder.root, "out_searchable.pdf")
        val exportRes = mgr.exportSearchablePdf("/tmp/waraqa.q4ocr", byteArrayOf(1, 2, 3, 4), outPdf)
        assertFalse(exportRes.ok)
        assertEquals(WaraqaNativeBridge.RC_NOT_LOADED, exportRes.rc)

        if (!WaraqaNativeBridge.isHostCpuSimdSupported()) {
            assertEquals(WaraqaNativeBridge.UNSUPPORTED_ISA_MESSAGE, pageRes.error)
            assertEquals(WaraqaNativeBridge.UNSUPPORTED_ISA_MESSAGE, pdfRes.error)
            assertEquals(WaraqaNativeBridge.UNSUPPORTED_ISA_MESSAGE, exportRes.error)
        }

        // Source-level verification that WaraqaOcrService short-circuits before asset extraction / JNI
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ocr/WaraqaOcrService.kt").readText()
        assertTrue(svcSrc.contains("if (!WaraqaNativeBridge.isNativeAvailable)"))
    }

    // ---- 3. S4 Privacy Default: serialTeamWebEnabled defaults false ----

    @Test
    fun serialTeamWebEnabledDefaultsToFalseSoAgentTeamStaysOfflineByDefault() {
        assertFalse(
            "HarmonyPreferences.DEFAULT_SERIAL_TEAM_WEB_ENABLED must default to false so Agent Team (Offline) never leaks prompts to the web without explicit opt-in",
            HarmonyPreferences.DEFAULT_SERIAL_TEAM_WEB_ENABLED,
        )
    }

    // ---- 4. S2 Copy: Singular/Plural Query, Source & Page Grammar ----

    @Test
    fun serialAgentRunnerFormatsSingularAndPluralCountsGrammatically() = runBlocking {
        assertEquals("Planned 0 queries", SerialAgentRunner.formatPlannedQueriesTitle(0))
        assertEquals("Planned 1 query", SerialAgentRunner.formatPlannedQueriesTitle(1))
        assertEquals("Planned 2 queries", SerialAgentRunner.formatPlannedQueriesTitle(2))
        assertEquals("Planned 3 queries", SerialAgentRunner.formatPlannedQueriesTitle(3))

        assertEquals("0 sources", SerialAgentRunner.formatCount(0, "source", "sources"))
        assertEquals("1 source", SerialAgentRunner.formatCount(1, "source", "sources"))
        assertEquals("2 sources", SerialAgentRunner.formatCount(2, "source", "sources"))
        assertEquals("1 page", SerialAgentRunner.formatCount(1, "page", "pages"))
        assertEquals("4 pages", SerialAgentRunner.formatCount(4, "page", "pages"))
        assertEquals("1 unique source", SerialAgentRunner.formatCount(1, "unique source", "unique sources"))
        assertEquals("5 unique sources", SerialAgentRunner.formatCount(5, "unique source", "unique sources"))
        assertEquals("1 char", SerialAgentRunner.formatCount(1, "char", "chars"))
        assertEquals("42 chars", SerialAgentRunner.formatCount(42, "char", "chars"))

        assertEquals("Read 1/1 page (DuckDuckGo)", SerialAgentRunner.formatReadPagesProgress(1, 1, "DuckDuckGo"))
        assertEquals("Read 1/3 pages (DuckDuckGo)", SerialAgentRunner.formatReadPagesProgress(1, 3, "DuckDuckGo"))
        assertEquals("Read 3/3 pages (DuckDuckGo)", SerialAgentRunner.formatReadPagesProgress(3, 3, "DuckDuckGo"))

        // End-to-end Serial Team singular vs plural source count in steps & summary
        val api = HarmonyApiClient()
        val demo = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = 1)
        val oneSource = listOf(
            WebSource(
                index = 1,
                title = "Single Source",
                url = "https://example.org/one",
                domain = "example.org",
                snippet = "Detailed extracted text long enough to skip secondary page fetch in unit tests.".repeat(4),
                extractedText = "Detailed extracted text long enough to skip secondary page fetch in unit tests.".repeat(4),
                provider = WebResearchEngine.PROVIDER_TAVILY,
            ),
        )
        val singleTurn = SerialAgentRunner.prepareSerialTeam(
            userPrompt = "Verify singular source label",
            api = api,
            endpoint = demo,
            model = "demo",
            baseDirective = "",
            webSearchAllowed = true,
            searchExecutor = { _, _, _ -> HybridSearchOutcome(oneSource, WebResearchEngine.PROVIDER_TAVILY) },
            onStepsUpdate = { _, _ -> },
        )
        val groundStepSingle = singleTurn.finalSteps.first { it.id == "ground" }
        assertEquals("Web-Grounded (Tavily) · 1 source", groundStepSingle.title)
        assertTrue("Summary must say '1 source', got: ${singleTurn.summaryLabel}", singleTurn.summaryLabel.contains("· 1 source ·"))

        val twoSources = oneSource + WebSource(
            index = 2,
            title = "Second Source",
            url = "https://example.org/two",
            domain = "example.org",
            snippet = "Second detailed extracted text long enough to skip secondary page fetch.".repeat(4),
            extractedText = "Second detailed extracted text long enough to skip secondary page fetch.".repeat(4),
            provider = WebResearchEngine.PROVIDER_TAVILY,
        )
        val multiTurn = SerialAgentRunner.prepareSerialTeam(
            userPrompt = "Verify plural sources label",
            api = api,
            endpoint = demo,
            model = "demo",
            baseDirective = "",
            webSearchAllowed = true,
            searchExecutor = { _, _, _ -> HybridSearchOutcome(twoSources, WebResearchEngine.PROVIDER_TAVILY) },
            onStepsUpdate = { _, _ -> },
        )
        val groundStepMulti = multiTurn.finalSteps.first { it.id == "ground" }
        assertEquals("Web-Grounded (Tavily) · 2 sources", groundStepMulti.title)
        assertTrue("Summary must say '2 sources', got: ${multiTurn.summaryLabel}", multiTurn.summaryLabel.contains("· 2 sources ·"))

        // Source-level guard: no hardcoded unpluralized "Planned ${...} queries" or "${...} sources" templates remain
        val runnerSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/SerialAgentRunner.kt").readText()
        assertFalse(runnerSrc.contains("Planned \${subQueries.size} queries"))
        assertFalse(runnerSrc.contains("\${rawSources.size} sources"))
        assertFalse(runnerSrc.contains("\${uniqueSources.size} unique sources"))
        assertFalse(runnerSrc.contains("\${fetched.size} pages"))
        assertFalse(runnerSrc.contains("\${bb.sources.size} sources"))
    }
}
