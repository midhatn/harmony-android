// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.ComponentCallbacks2
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.CodingAgentClient
import com.harmony.qwen4.data.ConversationMarkdownExporter
import com.harmony.qwen4.data.DiagnosticReportBuilder
import com.harmony.qwen4.data.DocumentContextFit
import com.harmony.qwen4.data.DocumentKind
import com.harmony.qwen4.data.ExportableChatTurn
import com.harmony.qwen4.data.LocalApiSnippetBuilder
import com.harmony.qwen4.data.MarkdownShareDeliveryMode
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.engine.BenchmarkRawSample
import com.harmony.qwen4.engine.BenchmarkRunner
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.ElasticTrimLevel
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.MemoryPressureController
import com.harmony.qwen4.engine.TrimDispatchOutcome
import com.harmony.qwen4.image.ImageEtaStage
import com.harmony.qwen4.image.ImageTimingEstimator
import com.harmony.qwen4.image.ImageTimingKey
import com.harmony.qwen4.models.Http416Action
import com.harmony.qwen4.models.ModelFingerprintCache
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.StoragePreflight
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.MdBlock
import com.harmony.qwen4.ui.StreamingTableSplitter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProductionUxAndElasticMemoryUnitTest {

    @Test
    fun streamingTableSplitterIsolatesTrailingIncompleteTableRowWithoutJitter() {
        val midStream = """
            | Model | Speed |
            | --- | --- |
            | Qwen4 | 42 tok/s |
            | Ming | 11.4
        """.trimIndent()

        val split = StreamingTableSplitter.splitForStreaming(midStream, isStreaming = true)
        assertTrue(split.hasActiveTable)
        assertEquals("| Ming | 11.4", split.trailingTableLine)
        assertTrue(split.committedMarkdown.endsWith("| Qwen4 | 42 tok/s |\n"))

        val committedBlocks = MarkdownParser.parse(split.committedMarkdown)
        assertEquals(1, committedBlocks.size)
        val table = committedBlocks.first() as MdBlock.Table
        assertEquals(listOf("Model", "Speed"), table.headers)
        assertEquals(1, table.rows.size)
        assertEquals(listOf("Qwen4", "42 tok/s"), table.rows.first())

        // Once streaming finishes (or ends on newline), entire table is committed with empty tail
        val finalSplit = StreamingTableSplitter.splitForStreaming(midStream, isStreaming = false)
        assertEquals("", finalSplit.trailingTableLine)
        assertEquals(midStream, finalSplit.committedMarkdown)
        assertEquals(2, (MarkdownParser.parse(finalSplit.committedMarkdown).first() as MdBlock.Table).rows.size)

        // Plain paragraph streaming is NOT split
        val para = "Hello world\nStill typing a paragraph"
        val paraSplit = StreamingTableSplitter.splitForStreaming(para, isStreaming = true)
        assertFalse(paraSplit.hasActiveTable)
        assertEquals("", paraSplit.trailingTableLine)
        assertEquals(para, paraSplit.committedMarkdown)
    }

    @Suppress("DEPRECATION")
    @Test
    fun memoryPressureControllerEnforcesEpochFencingWatermarksAnd5sUiHiddenDebounce() = runBlocking {
        // 1) Tiered watermarks
        val wm16 = MemoryPressureController.watermarksForDevice(memTotalMb = 16_384L, streamingKvActive = false)
        assertEquals(1_200L, wm16.lowWatermarkMb)
        assertEquals(1_800L, wm16.highWatermarkMb)

        val wm12 = MemoryPressureController.watermarksForDevice(memTotalMb = 12_288L, streamingKvActive = false)
        assertEquals(950L, wm12.lowWatermarkMb)
        assertEquals(1_450L, wm12.highWatermarkMb)

        val wmStream = MemoryPressureController.watermarksForDevice(memTotalMb = 12_288L, streamingKvActive = true)
        assertEquals(1_600L, wmStream.lowWatermarkMb)
        assertEquals(2_400L, wmStream.highWatermarkMb)

        // 2) Hysteresis + epoch fencing + debounced UI_HIDDEN cancellation & firing
        val events = mutableListOf<Pair<ElasticTrimLevel, String>>()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ctrl = MemoryPressureController(
                scope = testScope,
                uiHiddenDebounceMs = 80L,
                onExecuteElasticTrim = { lvl, reason -> synchronized(events) { events += lvl to reason } },
            )
            val epoch1 = ctrl.currentEpoch

            // Drop below 12GB low watermark (950 MiB) -> triggers trim & enters pressure
            val sLow = ctrl.evaluateMemAvailable(memTotalMb = 12_288L, memAvailMb = 880L)
            assertTrue(sLow.underWatermarkPressure)
            assertEquals(1, events.size)

            // Between low (950) and high (1450) -> hysteresis holds pressure, no duplicate trim
            val sMid = ctrl.evaluateMemAvailable(memTotalMb = 12_288L, memAvailMb = 1_200L)
            assertTrue(sMid.underWatermarkPressure)
            assertEquals(1, events.size)

            // Above high (1450) -> clears pressure cleanly
            val sHigh = ctrl.evaluateMemAvailable(memTotalMb = 12_288L, memAvailMb = 1_600L)
            assertFalse(sHigh.underWatermarkPressure)

            // Advance epoch -> stale callback from epoch1 MUST be ignored
            val epoch2 = ctrl.advanceEpoch()
            assertTrue(epoch2 > epoch1)
            assertEquals(
                TrimDispatchOutcome.IGNORED_STALE_EPOCH,
                ctrl.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, capturedEpoch = epoch1),
            )
            assertEquals(1, events.size)

            // Debounced UI_HIDDEN cancelled when foreground resumes before timer fires
            assertEquals(
                TrimDispatchOutcome.SCHEDULED_DEBOUNCED,
                ctrl.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN),
            )
            assertTrue(ctrl.hasPendingUiHiddenTrim)
            ctrl.onForegroundResumed()
            assertFalse(ctrl.hasPendingUiHiddenTrim)
            delay(130L)
            assertEquals(1, events.size)

            // Debounced UI_HIDDEN fires cleanly when remaining backgrounded
            assertEquals(
                TrimDispatchOutcome.SCHEDULED_DEBOUNCED,
                ctrl.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN),
            )
            delay(150L)
            assertEquals(2, events.size)
            assertEquals(ElasticTrimLevel.MODERATE_KV, events.last().first)
            assertEquals("ui_hidden_5s_debounce", events.last().second)

            // Image handoff elastic trim executes immediately
            assertEquals(TrimDispatchOutcome.EXECUTED, ctrl.triggerImageHandoffElasticTrim())
            assertEquals(3, events.size)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun diagnosticReportBuilderRedactsSecretsUrisPathsIpsAndTruncatesSurrogateSafely() {
        val fakeBearer = "hrm_" + "a1b2c3d4".repeat(4)
        val fakeSk = "sk-" + "z9y8x7w6".repeat(3)
        val rawEvents = listOf(
            "Auth header: Authorization: Bearer $fakeBearer and key=$fakeSk",
            "Opened content://com.android.externalstorage.documents/tree/primary%3AWork and file:///sdcard/secret.txt",
            "Loaded /data/user/0/com.harmony.qwen4/files/chat.db and /storage/emulated/0/Download/private.pdf",
            "Peers: local=127.0.0.1 bind=0.0.0.0 remote=198.51.100.42",
        )

        val report = DiagnosticReportBuilder.buildRedactedReport(
            appVersion = "1.1.0 (Play)",
            androidSdk = 35,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(hasCdsprpc = true, hasI8mm = true, pageSize = 16384L),
            telemetry = EngineTelemetry(running = true, backend = "hexagon-v81"),
            memAvailMb = 6_400L,
            installedCount = 4,
            modelsUsedMb = 21_500L,
            storageFreeMb = 120_000L,
            extraLogLines = rawEvents,
        )

        assertFalse(report.contains(fakeBearer))
        assertFalse(report.contains(fakeSk))
        assertFalse(report.contains("content://"))
        assertFalse(report.contains("file://"))
        assertFalse(report.contains("/data/user/0/"))
        assertFalse(report.contains("/storage/emulated/0/"))
        assertFalse(report.contains("198.51.100.42"))
        assertTrue(report.contains("[REDACTED_TOKEN]"))
        assertTrue(report.contains("[REDACTED_URI]"))
        assertTrue(report.contains("[REDACTED_PATH]"))
        assertTrue(report.contains("[REDACTED_IP]"))
        assertTrue("Loopback 127.0.0.1 must stay preserved", report.contains("127.0.0.1"))
        assertTrue("Bind 0.0.0.0 must stay preserved", report.contains("0.0.0.0"))
        assertTrue(report.toByteArray(Charsets.UTF_8).size <= DiagnosticReportBuilder.MAX_REPORT_BYTES)

        // UTF-16 surrogate-safe truncation at small ceiling (never splits 🚀 emoji pairs!)
        val emojiPayload = "🚀🔥مرحبا ".repeat(25_000) // > 300 KB
        val truncated = DiagnosticReportBuilder.truncateUtf16SurrogateSafe(emojiPayload, maxBytes = 1024)
        assertTrue(truncated.toByteArray(Charsets.UTF_8).size <= 1024)
        assertTrue(truncated.contains("truncated"))
        for (i in truncated.indices) {
            val ch = truncated[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("Dangling high surrogate at index $i", i + 1 < truncated.length && Character.isLowSurrogate(truncated[i + 1]))
            }
            if (Character.isLowSurrogate(ch)) {
                assertTrue("Dangling low surrogate at index $i", i > 0 && Character.isHighSurrogate(truncated[i - 1]))
            }
        }
    }

    @Test
    fun conversationMarkdownExporterWrapsThinkBlocksAndSwitchesDeliveryAt180Kb() {
        val smallExport = ConversationMarkdownExporter.exportConversation(
            title = "Riyadh Architecture Plan",
            turns = listOf(
                ExportableChatTurn(role = "user", content = "Summarize QSA sparse attention."),
                ExportableChatTurn(
                    role = "assistant",
                    content = "<think>Check block pool R=4</think>QSA pools blocks of 4 tokens.",
                    reasoning = "Verify 2048 dense window.",
                ),
            ),
        )
        assertEquals(MarkdownShareDeliveryMode.INLINE_INTENT_TEXT, smallExport.deliveryMode)
        assertTrue(smallExport.markdown.contains("<details>\n<summary>Reasoning</summary>"))
        assertTrue(smallExport.markdown.contains("Verify 2048 dense window."))
        assertTrue(smallExport.markdown.contains("Check block pool R=4"))
        assertTrue(smallExport.markdown.contains("QSA pools blocks of 4 tokens."))
        assertFalse(smallExport.markdown.contains("<think>"))
        assertTrue(smallExport.suggestedFilename.endsWith(".md"))

        // Oversized > 180 KB conversation must switch cleanly to FILE_OR_CLIPBOARD_FALLBACK
        val bigText = "Detailed explanation line for Binder limit testing.\n".repeat(4_500) // > 220 KB
        val bigExport = ConversationMarkdownExporter.exportConversation(
            title = "Long Session",
            turns = listOf(ExportableChatTurn(role = "assistant", content = bigText)),
        )
        assertTrue(bigExport.utf8ByteLength > ConversationMarkdownExporter.MAX_BINDER_INTENT_BYTES)
        assertEquals(MarkdownShareDeliveryMode.FILE_OR_CLIPBOARD_FALLBACK, bigExport.deliveryMode)
    }

    @Test
    fun storagePreflightEnforces256MbHeadroomHttp416OrphanReclaimAndStrictDflash2ShaGate() {
        // 1) +256 MiB storage preflight boundary
        val mib = 1024L * 1024L
        val exactPass = StoragePreflight.checkDownloadSpace(
            requiredBytes = 1000L * mib,
            alreadyDownloadedBytes = 400L * mib,
            availableBytes = 600L * mib + StoragePreflight.DEFAULT_HEADROOM_BYTES,
        )
        assertTrue(exactPass.ok)
        assertEquals(0L, exactPass.shortfallBytes)

        val shortBy1Byte = StoragePreflight.checkDownloadSpace(
            requiredBytes = 1000L * mib,
            alreadyDownloadedBytes = 400L * mib,
            availableBytes = 600L * mib + StoragePreflight.DEFAULT_HEADROOM_BYTES - 1L,
        )
        assertFalse(shortBy1Byte.ok)
        assertEquals(1L, shortBy1Byte.shortfallBytes)

        // 2) HTTP 416 deterministic resolution
        assertEquals(
            Http416Action.COMPLETE_AS_IS,
            StoragePreflight.resolveHttp416(1024L, "bytes */1024", 1024L),
        )
        assertEquals(
            Http416Action.RESET_AND_RETRY,
            StoragePreflight.resolveHttp416(2048L, "bytes */1024", 1024L),
        )
        assertEquals(
            Http416Action.RESET_AND_RETRY,
            StoragePreflight.resolveHttp416(512L, "bytes */1024", 1024L),
        )

        // 3) Orphan temp + retired dir reclaim (never touches active downloads or live models!)
        val tmpDir = Files.createTempDirectory("harmony_reclaim_test").toFile()
        try {
            val liveModel = File(tmpDir, "qwen4_v5a.q4rm").apply { writeBytes(ByteArray(128)) }
            val activePart = File(tmpDir, "downloading.q4e.part").apply { writeBytes(ByteArray(64)) }
            val orphanPart = File(tmpDir, "stale.q4rm.part").apply { writeBytes(ByteArray(256)) }
            val orphanTmp = File(tmpDir, "old.import.tmp").apply { writeBytes(ByteArray(100)) }
            val retiredDir = File(tmpDir, "flux2_klein_legacy").apply { mkdirs() }
            File(retiredDir, "old_dit.bin").writeBytes(ByteArray(512))

            val report = StoragePreflight.scanReclaimableStorage(
                modelsDir = tmpDir,
                activeFilenames = setOf("downloading.q4e"),
            )
            assertEquals(2, report.orphanTempFileCount)
            assertEquals(1, report.retiredDirCount)
            assertEquals(256L + 100L + 512L, report.totalReclaimableBytes)

            val (deleted, freed) = StoragePreflight.reclaimStorage(report)
            assertEquals(3, deleted)
            assertEquals(868L, freed)
            assertTrue("Live model MUST remain untouched", liveModel.isFile)
            assertTrue("Active download .part MUST remain untouched", activePart.isFile)
            assertFalse(orphanPart.exists())
            assertFalse(orphanTmp.exists())
            assertFalse(retiredDir.exists())
        } finally {
            tmpDir.deleteRecursively()
        }

        // 4) Strict supplemental DFlash2 SHA-256 fail-loud gate
        val validSha = "a".repeat(64)
        val wrongSha = "b".repeat(64)
        val okVerify = StoragePreflight.verifySupplementalArtifactStrict(
            filename = "dflash2_harmony_v5_ac_swift_w4q8.q4d",
            role = ModelRole.DFLASH2,
            expectedSha256 = validSha,
            actualSha256 = validSha,
        )
        assertTrue(okVerify.ok)
        assertFalse(okVerify.blocksSilentDegradation)

        val badVerify = StoragePreflight.verifySupplementalArtifactStrict(
            filename = "dflash2_harmony_v5_ac_swift_w4q8.q4d",
            role = ModelRole.DFLASH2,
            expectedSha256 = validSha,
            actualSha256 = wrongSha,
        )
        assertFalse(badVerify.ok)
        assertTrue(badVerify.mustDeleteCorruptFile)
        assertTrue(badVerify.blocksSilentDegradation)
        assertTrue(badVerify.errorMessage.contains("SHA-256 mismatch"))

        val missingHashVerify = StoragePreflight.verifySupplementalArtifactStrict(
            filename = "dflash2_harmony_v5_ac_swift_w4q8.q4d",
            role = ModelRole.DFLASH2,
            expectedSha256 = "",
            actualSha256 = validSha,
        )
        assertFalse(missingHashVerify.ok)
        assertTrue(missingHashVerify.blocksSilentDegradation)
    }

    @Test
    fun modelFingerprintCachePersistsSha256AndInvalidatesOnSizeOrMtimeChange() {
        val dir = Files.createTempDirectory("harmony_fp_cache").toFile()
        try {
            val cacheFile = File(dir, "sha_cache.json")
            val modelFile = File(dir, "sample.q4rm").apply { writeText("model-weights-v1") }
            var computeCalls = 0
            val hasher: (File) -> String = { f ->
                computeCalls++
                com.harmony.qwen4.models.ResumableHttpDownloader.computeSha256(f)
            }

            val cache1 = ModelFingerprintCache(cacheFile)
            val (sha1, hit1) = cache1.getOrComputeSha256(modelFile, hasher)
            assertFalse(hit1)
            assertEquals(1, computeCalls)
            assertEquals(64, sha1.length)

            // Cold-start new cache instance -> MUST hit disk cache without re-hashing!
            val cache2 = ModelFingerprintCache(cacheFile)
            val (sha2, hit2) = cache2.getOrComputeSha256(modelFile, hasher)
            assertTrue("Cold-start Models tab MUST hit persisted fingerprint cache", hit2)
            assertEquals(sha1, sha2)
            assertEquals(1, computeCalls)

            // Modify file size -> MUST invalidate & recompute
            modelFile.writeText("model-weights-v2-longer")
            val (sha3, hit3) = cache2.getOrComputeSha256(modelFile, hasher)
            assertFalse(hit3)
            assertEquals(2, computeCalls)
            assertTrue(sha3 != sha1)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun documentContextFitRecommendsNextRamSafePresetWithoutReparsing() {
        val doc20k = AttachedDocument(
            displayName = "spec.pdf",
            kind = DocumentKind.PDF,
            badgeText = "PDF · 40 pages",
            extractedText = "",
            estimatedTokens = 20_000,
        )

        // 1) Fits cleanly inside 32K context
        val fits = DocumentContextFit.evaluateContextFit(
            attachedDocuments = listOf(doc20k),
            conversationTokens = 1_500,
            activeContextTokens = 32_768,
            memTotalMb = 16_384L,
        )
        assertTrue(fits.fitsCurrentContext)
        assertEquals(32_768, fits.suggestedContextTokens)

        // 2) Exceeds 16K context on 16GB phone -> recommends 32K (RAM-safe!)
        val upsize = DocumentContextFit.evaluateContextFit(
            attachedDocuments = listOf(doc20k),
            conversationTokens = 1_500,
            activeContextTokens = 16_384,
            memTotalMb = 16_384L,
        )
        assertFalse(upsize.fitsCurrentContext)
        assertEquals(32_768, upsize.suggestedContextTokens)
        assertFalse(upsize.exceedsDeviceSafeMax)
        assertTrue(upsize.summaryEn.contains("32K"))
        assertTrue(OfflineTtsController.containsArabicScript(upsize.summaryAr))

        // 3) 50K doc on 12GB phone (safe max 32K) -> caps safely at 32K with chunk top-K advice!
        val hugeDoc = doc20k.copy(estimatedTokens = 50_000)
        val capped12g = DocumentContextFit.evaluateContextFit(
            attachedDocuments = listOf(hugeDoc),
            conversationTokens = 1_000,
            activeContextTokens = 16_384,
            memTotalMb = 12_288L,
            streamingKvEnabled = false,
        )
        assertFalse(capped12g.fitsCurrentContext)
        assertTrue(capped12g.exceedsDeviceSafeMax)
        assertEquals(32_768, capped12g.deviceSafeMaxContextTokens)
        assertEquals(32_768, capped12g.suggestedContextTokens)
        assertEquals(8, capped12g.recommendedChunkTopK)
    }

    @Test
    fun benchmarkRunnerReportsThroughputAcceptanceAndInvalidatesRepetitionLoops() = runBlocking {
        // 1) Healthy deterministic benchmark run
        val cleanReport = BenchmarkRunner.runSuite { p ->
            BenchmarkRawSample(
                promptId = p.id,
                outputText = "Clean non-repeating answer for ${p.id}: 17 * 24 + 91 = 499.",
                promptTokens = 64,
                completionTokens = 80,
                prefillMs = 160.0, // 400 tok/s
                decodeMs = 2_000.0, // 40 tok/s
                ttftMs = 185.0,
                specAcceptedTokens = 60,
                specDraftedTokens = 80, // 75% acceptance
            )
        }
        assertTrue(cleanReport.validForScoreboard)
        assertEquals(0, cleanReport.repetitionLoopCount)
        assertEquals(400.0, cleanReport.avgPrefillTokPerSec, 0.1)
        assertEquals(40.0, cleanReport.avgDecodeTokPerSec, 0.1)
        assertEquals(0.75, cleanReport.avgSpecAcceptanceRate, 0.001)
        assertTrue(cleanReport.formatSummary().contains("Valid: true"))

        // 2) Looped output MUST increment repetitionLoopCount & invalidate scoreboard despite high tok/s!
        val loopedText = "The quick brown fox jumps over the lazy dog. ".repeat(6)
        assertNotNull(BenchmarkRunner.detectRepetitionLoop(loopedText))
        assertNull(BenchmarkRunner.detectRepetitionLoop("Normal clean sentence with zero loops."))

        val loopedReport = BenchmarkRunner.runSuite { p ->
            val out = if (p.id == "reasoning_math") loopedText else "Clean output for ${p.id}."
            BenchmarkRawSample(
                promptId = p.id,
                outputText = out,
                promptTokens = 64,
                completionTokens = 128,
                prefillMs = 100.0,
                decodeMs = 1_000.0, // artificially high 128 tok/s!
                ttftMs = 110.0,
                specAcceptedTokens = 120,
                specDraftedTokens = 128,
            )
        }
        assertEquals(1, loopedReport.repetitionLoopCount)
        assertFalse("Looped output MUST NOT be valid for scoreboard", loopedReport.validForScoreboard)
    }

    @Test
    fun imageTimingEstimatorPersistsEwmaAndLocalApiSnippetBuilderDefaultsToPlaceholderKey() {
        // 1) ImageTimingEstimator persistence & monotonic stage ETA
        val dir = Files.createTempDirectory("harmony_img_eta").toFile()
        try {
            val file = File(dir, "timing.json")
            val key = ImageTimingKey("ming_image_02_design_fp8", 1024, 1024, 12)
            val est1 = ImageTimingEstimator(file, ewmaAlpha = 0.5)
            val priorTotal = est1.estimateTotalMs(key)
            assertTrue(priorTotal > 10_000L)

            val obs1 = est1.recordObservation(key, encodeMs = 4_000.0, perStepMs = 2_000.0, decodeMs = 2_000.0)
            assertEquals(1, obs1.samples)
            assertEquals(30_000L, est1.estimateTotalMs(key))

            // Reload from disk & apply second EWMA update
            val est2 = ImageTimingEstimator(file, ewmaAlpha = 0.5)
            assertEquals(30_000L, est2.estimateTotalMs(key))
            est2.recordObservation(key, encodeMs = 6_000.0, perStepMs = 3_000.0, decodeMs = 4_000.0)
            // EWMA (0.5): encode=5000, step=2500*12=30000, decode=3000 -> 38000 ms
            assertEquals(38_000L, est2.estimateTotalMs(key))

            val remEnc = est2.estimateRemainingMs(key, ImageEtaStage.ENCODING, 0)
            val remMid = est2.estimateRemainingMs(key, ImageEtaStage.DENOISING, 6)
            val remDec = est2.estimateRemainingMs(key, ImageEtaStage.DECODING, 12)
            assertTrue(remEnc > remMid && remMid > remDec && remDec > 0L)
            assertTrue(est2.formatEtaLabel(remMid, isArabic = false).contains("left"))
            assertTrue(OfflineTtsController.containsArabicScript(est2.formatEtaLabel(remMid, isArabic = true)))
        } finally {
            dir.deleteRecursively()
        }

        // 2) LocalApiSnippetBuilder OpenCode / Goose / curl with safe "YOUR_API_KEY" default
        val liveSecret = "hrm_" + "deadbeef".repeat(4)
        val safeSnippets = LocalApiSnippetBuilder.buildAllSnippets(
            baseUrl = "http://127.0.0.1:8080/v1",
            modelId = "qwen4-35b-a3b",
            realApiKey = liveSecret,
            includeRealKey = false,
        )
        assertEquals(3, safeSnippets.size)
        for (snip in safeSnippets) {
            assertTrue("Default snippet MUST use placeholder key (${snip.client})", snip.usesPlaceholderKey)
            assertTrue(snip.content.contains(LocalApiSnippetBuilder.SAFE_API_KEY_PLACEHOLDER))
            assertFalse("Default snippet MUST NEVER leak live API key", snip.content.contains(liveSecret))
            assertTrue(snip.content.contains("127.0.0.1:8080/v1"))
        }
        assertTrue(safeSnippets.first { it.client == CodingAgentClient.OPENCODE }.content.contains("harmony-local"))
        assertTrue(safeSnippets.first { it.client == CodingAgentClient.GOOSE }.content.contains("GOOSE_PROVIDER"))
        assertTrue(safeSnippets.first { it.client == CodingAgentClient.CURL }.content.contains("/chat/completions"))

        // Explicit opt-in includes real key
        val optedIn = LocalApiSnippetBuilder.buildSnippet(
            client = CodingAgentClient.CURL,
            realApiKey = liveSecret,
            includeRealKey = true,
        )
        assertFalse(optedIn.usesPlaceholderKey)
        assertTrue(optedIn.content.contains(liveSecret))
    }
}
