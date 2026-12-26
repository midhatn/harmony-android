// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.agent.AgentLane
import com.harmony.qwen4.agent.AgentPauseReason
import com.harmony.qwen4.agent.AgentPriority
import com.harmony.qwen4.agent.AgentTaskRecord
import com.harmony.qwen4.agent.AgentTaskStatus
import com.harmony.qwen4.agent.BatteryAndShutdownCheckpointGuard
import com.harmony.qwen4.agent.CrossDeviceWorkflowEngine
import com.harmony.qwen4.agent.CrossDeviceWorkflowTemplate
import com.harmony.qwen4.agent.InMemoryAgentStateStore
import com.harmony.qwen4.agent.ParallelAgentOrchestrator
import com.harmony.qwen4.agent.TaskCapabilityEnvelope
import com.harmony.qwen4.agent.TaskRiskTier
import com.harmony.qwen4.agent.WebCuaActionKind
import com.harmony.qwen4.agent.WebCuaPolicyDecision
import com.harmony.qwen4.agent.WebViewCuaSecurity
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ConversationMarkdownExporter
import com.harmony.qwen4.data.DocumentContextFit
import com.harmony.qwen4.data.ExportableChatTurn
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.HtmlToMarkdown
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.InMemoryMemoryStore
import com.harmony.qwen4.data.IncomingIntentParser
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.MemoryRepository
import com.harmony.qwen4.data.OfficeDocumentExtractor
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.ParsedIncomingEntry
import com.harmony.qwen4.data.RepetitionLoopBreaker
import com.harmony.qwen4.data.SafPathSecurity
import com.harmony.qwen4.data.SafWorkspaceInfo
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.data.StreamingThinkTracker
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.image.ArabicPromptTypographyParser
import com.harmony.qwen4.image.ImageEtaStage
import com.harmony.qwen4.image.ImageTimingEstimator
import com.harmony.qwen4.image.ImageTimingKey
import com.harmony.qwen4.image.MingLayerCoordinates
import com.harmony.qwen4.image.MingPromptEnhancer
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.Q4pcCacheManager
import com.harmony.qwen4.models.StorageSummary
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.PcmChunkCallback
import com.harmony.qwen4.studio.NativePptxCompiler
import com.harmony.qwen4.studio.SlideSceneDom
import com.harmony.qwen4.ui.HarmonyUiState
import com.harmony.qwen4.ui.HarmonyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Comprehensive v3.0.1 regression suite covering:
 * - Both user-approved v3.0.1 cleanups (lazy 16.05 GiB Image Studio & deprecated 21.14 GB INT8 Engram)
 * - Catalog/download/storage security & integrity (#22, #32, #33, #35, #71, #72, #109, #110, #115, #128, #132)
 * - Stream guards, exporter, intent parser, SAF, HTML/Office/Web Research (#50, #67, #96, #97, #112, #120, #125, #135, #137)
 * - Memory, Voice/TTS, Full-Duplex, Image Safety, Arabic Typography, Studio & Agents (#48, #49, #58, #60, #74, #77, #83, #90, #101, #116, #123, #124, #129, #131, #133, #137)
 */
class V301EngineDataPipelineUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. Mandatory v3.0.1 User-Approved Cleanups ----

    @Test
    fun v301Cleanup1_dayOneOnboardingExcludes16GbImageStudioAndKeepsOnDemandPackAccessible() {
        assertFalse(HarmonyUiState().onboardingIncludeImagePack)

        val dayOne = ModelCatalog.resolveOnboardingBundle(ModelCatalog.defaultArtifacts)
        val expectedCoreCount = com.harmony.qwen4.models.HarmonyPackCatalog
            .resolvePackArtifacts(com.harmony.qwen4.models.HarmonyPackId.CORE_AI).size
        assertEquals(expectedCoreCount, dayOne.size)
        assertFalse("Core AI bundle must NOT include IMAGE_PACK", dayOne.any { it.role == ModelRole.IMAGE_PACK })
        assertFalse("Core AI bundle must NOT include AUDIO_PACK (Voice is optional Option 2)", dayOne.any { it.role == ModelRole.AUDIO_PACK })
        val totalGiB = dayOne.sumOf { it.sizeBytes }.toDouble() / (1024.0 * 1024.0 * 1024.0)
        assertTrue("Core AI bundle live bytes should be >= 10 GiB (got $totalGiB)", totalGiB >= 10.0)

        val optIn = ModelCatalog.resolveOnboardingBundle(ModelCatalog.defaultArtifacts, includeImagePack = true)
        assertEquals(expectedCoreCount + 4, optIn.size)
        assertEquals(4, optIn.count { it.role == ModelRole.IMAGE_PACK })
        assertEquals(ModelCatalog.FLAGSHIP_IMAGE_MODEL_ID, ModelCatalog.flagshipImagePack().id)
    }

    @Test
    fun v301Cleanup2_deprecates21GbInt8EngramFromDefaultCatalogWhileKeepingLegacyDiskCompat() {
        assertFalse(
            "engram_page4k_i8.q4e2 must not be promoted in defaultArtifacts",
            ModelCatalog.defaultArtifacts.any { it.filename == ModelCatalog.ENGRAM_I8_FILENAME },
        )
        assertTrue(
            "engram_page4k_q4.q4e2 must remain the single default Engram",
            ModelCatalog.defaultArtifacts.any { it.filename == ModelCatalog.ENGRAM_Q4_FILENAME && it.recommended },
        )
        val merged = ModelCatalog.mergeBuiltInDayOneDefaults(emptyList())
        assertFalse(merged.any { it.filename == ModelCatalog.ENGRAM_I8_FILENAME })

        // Runtime compat: if a user already has engram_page4k_i8.q4e2 on disk, resolver still pairs it cleanly
        val trunkFile = File(tempFolder.root, ModelCatalog.V6B_TRUNK_FILENAME).apply { writeBytes(ByteArray(32)) }
        val i8File = File(tempFolder.root, ModelCatalog.ENGRAM_I8_FILENAME).apply { writeBytes(ByteArray(32)) }
        val paired = ModelRepository.resolvePairedLocalArtifacts(
            files = listOf(
                LocalModelFile(trunkFile, ModelRole.TRUNK, trunkFile.length(), isPartial = false),
                LocalModelFile(i8File, ModelRole.ENGRAM, i8File.length(), isPartial = false),
            ),
            selectedTrunkFilename = trunkFile.name,
            selectedEngramFilename = i8File.name,
        )
        assertEquals(ModelCatalog.ENGRAM_I8_FILENAME, paired.engram?.file?.name)
    }

    // ---- 2. Storage, Validation, Catalog & Integrity ----

    @Test
    fun externalScanDirRejectsSystemDirectoriesAndAcceptsUserStorage() {
        for (bad in listOf("/etc", "/system", "/system/bin", "/proc", "/sys", "/vendor", "/dev", "/data/system")) {
            val (ok, reason) = ModelRepository.validateExternalScanDir(bad)
            assertFalse("Must reject sensitive path $bad", ok)
            assertTrue(reason.isNotBlank())
        }
        val (goodOk, _) = ModelRepository.validateExternalScanDir("/storage/emulated/0/Download/HarmonyModels")
        assertTrue(goodOk)
    }

    @Test
    fun fullDiskZeroBytesFailsClosedInStorageAndStateCacheGuards() {
        val fullDisk = StorageSummary(
            modelsDirPath = "/data/models",
            usedBytes = 1024L,
            freeBytes = 0L,
            totalBytes = 1024L,
        )
        assertFalse(fullDisk.hasRoomFor(1024L))
        assertFalse(
            "0L free disk must fail closed for state cache writes",
            HarmonyPreferences.isEffectiveStateCacheEnabled(prefEnabled = true, availableBytes = 0L),
        )
        assertTrue(
            "STORAGE_STATS_UNKNOWN (-1L) may allow state cache when user enabled",
            HarmonyPreferences.isEffectiveStateCacheEnabled(
                prefEnabled = true,
                availableBytes = Q4pcCacheManager.STORAGE_STATS_UNKNOWN,
            ),
        )
    }

    @Test
    fun binaryValidatorAndAudioShaCacheEnforceIntegrityEfficiently() {
        val validQ4au = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("Q4AU".toByteArray(Charsets.US_ASCII))
            putInt(AudioModelCatalog.Q4AU_VERSION_1)
            putInt(3) // Cohere Nano ASR
            putInt(0) // flags
            putInt(12) // nTensors
            putInt(16_000) // sampleRate
        }.array()
        val audioFile = File(tempFolder.root, "cohere_test.q4aud").apply {
            writeBytes(validQ4au)
        }
        assertTrue(HarmonyBinaryValidator.validateFile(audioFile, ModelRole.AUDIO_PACK).valid)

        val elfDisguised = File(tempFolder.root, "evil.q4rf").apply {
            writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) + ByteArray(64))
        }
        assertFalse(HarmonyBinaryValidator.validateFile(elfDisguised, ModelRole.REFLEX).valid)

        val sha1 = AudioModelCatalog.computeFileSha256Cached(audioFile)
        val sha2 = AudioModelCatalog.computeFileSha256Cached(audioFile)
        assertEquals(64, sha1.length)
        assertEquals(sha1, sha2)
        // Modify file -> cache must invalidate
        audioFile.appendBytes(byteArrayOf(1, 2, 3))
        val sha3 = AudioModelCatalog.computeFileSha256Cached(audioFile)
        assertTrue("SHA cache must invalidate when file size changes", sha3 != sha1)
    }

    // ---- 3. Stream Guards, Exporter, Intent Parser, SAF, HTML/Office/Web Research ----

    @Test
    fun repetitionLoopBreakerAllowsCssAndMarkdownDividersWhileCatchingRealLoops() {
        val cssDivider = "/* " + "─".repeat(72) + " */\nbody { color: #111; }"
        assertNull("Normal 72-char CSS comment divider must NOT trigger loop breaker", RepetitionLoopBreaker.detect(cssDivider))

        val mdDivider = "=".repeat(80) + "\nSummary complete."
        assertNull("Normal 80-char Markdown divider must NOT trigger loop breaker", RepetitionLoopBreaker.detect(mdDivider))

        val realLoop = "This is a runaway repeating sentence in generation. ".repeat(10)
        assertNotNull("Genuine prose repetition loop must still trigger", RepetitionLoopBreaker.detect(realLoop))
    }

    @Test
    fun streamingThinkTrackerIgnoresFencedThinkTagsAndContextMeterWeightsArabic() {
        val tracker = StreamingThinkTracker()
        val res = tracker.onContentDelta("Example:\n```xml\n<think>literal code</think>\n```\nDone.", 100L)
        val tail = tracker.flushTail(110L)
        val fullContent = res.contentDelta + tail.contentDelta
        assertTrue("Code-fenced <think> must stay in content: $fullContent", fullContent.contains("<think>literal code</think>"))
        assertEquals("", res.reasoningDelta + tail.reasoningDelta)

        val arabicText = "مرحباً بكم في تطبيق هارموني للذكاء الاصطناعي المحلي على الهاتف بالكامل"
        val estTokens = ContextMeter.estimateTokens(arabicText)
        assertTrue("Arabic token estimate must exceed naive chars/4 (got $estTokens)", estTokens > arabicText.length / 4)
    }

    @Test
    fun markdownExporterRedactsFlaggedRepliesAndEscapesClosingDetailsTag() {
        val export = ConversationMarkdownExporter.exportConversation(
            title = "Safety Audit",
            turns = listOf(
                ExportableChatTurn(role = "user", content = "Prompt"),
                ExportableChatTurn(
                    role = "assistant",
                    content = "SENSITIVE_FLAGGED_OUTPUT",
                    reasoning = "SENSITIVE_CHAIN_OF_THOUGHT",
                    redacted = true,
                    flagCategory = "Unsafe",
                ),
                ExportableChatTurn(
                    role = "assistant",
                    content = "ANOTHER_REDACTED",
                    redacted = true,
                ),
                ExportableChatTurn(
                    role = "assistant",
                    content = "Safe answer with </details> literal",
                    reasoning = "Thought with </details> inside",
                ),
            ),
        )
        assertFalse("Redacted output must NEVER leak in export", export.markdown.contains("SENSITIVE_FLAGGED_OUTPUT"))
        assertFalse("Redacted reasoning must NEVER leak in export", export.markdown.contains("SENSITIVE_CHAIN_OF_THOUGHT"))
        assertFalse("Redacted output without category must NEVER leak", export.markdown.contains("ANOTHER_REDACTED"))
        assertTrue(export.markdown.contains("Output flagged & hidden locally: Unsafe"))
        assertTrue(export.markdown.contains("[Redacted locally]"))
        assertFalse("Raw </details> in reasoning must be escaped", export.markdown.contains("Thought with </details>"))
    }

    @Test
    fun incomingIntentParserPreservesTextStreamUriWithCompanionText() {
        val parsed = IncomingIntentParser.parse(
            action = "android.intent.action.SEND",
            mimeType = "text/plain",
            processText = null,
            processTextReadOnly = true,
            extraText = "Summarize this log",
            extraSubject = "Crash Log",
            singleUriString = "content://com.example.files/log.txt",
            multipleUriStrings = emptyList(),
        )
        assertTrue(parsed is ParsedIncomingEntry.SharedMediaUris)
        val media = parsed as ParsedIncomingEntry.SharedMediaUris
        assertEquals(listOf("content://com.example.files/log.txt"), media.uriStrings)
        assertEquals("Summarize this log", media.companionText)
        assertEquals("Crash Log", media.companionSubject)
    }

    @Test
    fun safPathSecurityPreservesPlusAndPercentWhileBlockingTraversal() {
        val ws = SafWorkspaceInfo(
            treeUriString = "content://com.android.externalstorage.documents/tree/primary%3AC%2B%2B%20Notes%20100%25",
            displayName = "C++ Notes 100%",
            authority = "com.android.externalstorage.documents",
            rootTreeDocId = "primary:C++ Notes 100%",
        )
        assertTrue(
            SafPathSecurity.isUriContainedInWorkspace(
                ws,
                "content://com.android.externalstorage.documents/tree/primary%3AC%2B%2B%20Notes%20100%25/document/primary%3AC%2B%2B%20Notes%20100%25%2Fdraft..v2.txt",
            ),
        )
        assertFalse(
            SafPathSecurity.isUriContainedInWorkspace(
                ws,
                "content://com.android.externalstorage.documents/tree/primary%3AC%2B%2B%20Notes%20100%25/document/primary%3AC%2B%2B%20Notes%20100%25%2F..%2Fsecret.txt",
            ),
        )
    }

    @Test
    fun htmlToMarkdownAndWebResearchDefendAgainstGenericsDeletionDoubleDecodeAndJina403() {
        val html = "<html><head><script>var t='<title>Evil</title>';</script><title>Kotlin Guide</title></head>" +
            "<body><p>Use <code>List&lt;String&gt;</code> and &amp;lt;tag&amp;gt; safely.</p></body></html>"
        val md = HtmlToMarkdown.convert(html)
        assertTrue("Real title must win over <script> title", md.contains("Kotlin Guide"))
        assertFalse(md.contains("Evil"))
        assertTrue("Generic <String> must not be stripped as an HTML tag: $md", md.contains("List<String>"))
        assertTrue("Double-encoded &amp;lt; must decode once to &lt;: $md", md.contains("&lt;tag&gt;"))

        val jinaErr = "Title: Just a moment...\nWarning: Target URL returned error 403: Forbidden\nAccess Denied"
        assertEquals("", WebResearchEngine.cleanJinaMarkdown(jinaErr).cleanText)
    }

    @Test
    fun documentContextFitFailsClosedOnUnknownRamAndOfficeExtractorBlocksUtf16Xxe() {
        assertEquals(16_384, DocumentContextFit.deviceSafeMaxContext(memTotalMb = 0L, streamingKvEnabled = false))
        assertEquals(16_384, DocumentContextFit.deviceSafeMaxContext(memTotalMb = -1L, streamingKvEnabled = true))

        val utf16Xxe = "\uFEFF<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body></w:document>"
            .toByteArray(Charsets.UTF_16LE)
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(utf16Xxe)
            zos.closeEntry()
        }
        val res = runCatching {
            OfficeDocumentExtractor.extract(ByteArrayInputStream(baos.toByteArray()), OfficeDocumentExtractor.Format.DOCX)
        }
        assertTrue("UTF-16 XXE DOCX payload must fail closed", res.isFailure)
    }

    // ---- 4. Memory, Voice/TTS, Full-Duplex, Image Safety, Typography, Studio & Agents ----

    @Test
    fun memoryRepositoryPreventsSubstringFalseForgetAndBlocksSensitiveEdits() {
        val repo = MemoryRepository(InMemoryMemoryStore())
        val added = repo.addOrUpdateMemory(MemoryCategory.FACT, "I am working on Android Kotlin apps")
        assertEquals(MemoryMutationKind.ADDED, added.kind)

        // "king" shares trigram "kin"/"ing" with "working" — MUST NOT delete the Kotlin memory!
        val badForget = repo.forgetMatching("king")
        assertEquals(MemoryMutationKind.NOOP, badForget.kind)
        assertEquals(1, repo.listActive().size)

        // Editing a memory into an API secret must be blocked!
        val secretEdit = repo.editMemory(
            id = added.item!!.id,
            newContent = "My OpenAI key is sk-1234567890abcdef1234567890abcdef",
            newCategory = MemoryCategory.FACT,
            newPinned = false,
        )
        assertEquals(MemoryMutationKind.NOOP, secretEdit.kind)
    }

    @Test
    fun offlineTtsStripsEmojisSimplifiesUrlsHandlesMultilineCodeFencesAndChunksLongText() {
        val spoken = OfflineTtsController.stripMarkdownForSpeech("Hello 🎉🔥 visit https://www.example.com/a/b?token=123 now!")
        assertFalse(spoken.contains("🎉"))
        assertFalse(spoken.contains("token=123"))
        assertTrue(spoken.contains("example.com"))
        assertFalse(OfflineTtsController.hasSpokenText("🎉🔥✨ --- !!!"))
        assertTrue(OfflineTtsController.hasSpokenText("مرحباً"))

        val q = SentenceSpeechQueue()
        val emitted = q.pushDelta("First line.\n```kotlin\nval secret = 42\nprintln(secret)\n```\nFinal line.\n")
        assertTrue(emitted.any { it.contains("First line") })
        assertEquals(1, emitted.count { it == "code snippet." })
        assertFalse("Code inside fenced block must never be spoken: $emitted", emitted.any { it.contains("secret") })
        assertTrue(emitted.any { it.contains("Final line") })

        val longText = (1..200).joinToString(" ") { "Sentence number $it is spoken completely." }
        val chunks = OfflineTtsController.splitIntoTtsChunks(longText, maxChunkLen = 600)
        assertTrue(chunks.size >= 4)
        assertTrue(chunks.all { it.length <= 600 })
        assertTrue(chunks.last().contains("200"))
    }

    @Test
    fun fullDuplexSessionDoesNotWedgeWhenStreamDoneArrivesDuringTentativeBargeIn() {
        val vadProb = AtomicInteger(0) // stored as prob * 100
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrPackPath: String, ttsPackPath: String, numThreads: Int): Long = 1L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = """{"ok":false}"""
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String = """{"ok":false}"""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun synthesizePcm16Streaming(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
                callback: PcmChunkCallback,
            ): Int = 0
            override fun abortTts(handle: Long) {}
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = vadProb.get() / 100f
            override fun vadReset(handle: Long) {}
        }
        val fakeSink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }
        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = fakeSink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {}
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            tentativeBargeInFrames = 2,
            commitBargeInFrames = 10,
            tentativeResumeSilenceFrames = 2,
            ttsDispatcher = Dispatchers.Unconfined,
        )
        try {
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
            val ep = session.beginAssistantTurn()
            val frame = ShortArray(320) { 100 }
            // Cough triggers TENTATIVE_BARGE_IN
            vadProb.set(85)
            session.processMicFrame(frame)
            session.processMicFrame(frame)
            assertEquals(FullDuplexState.TENTATIVE_BARGE_IN, session.snapshot.value.state)

            // StreamDone arrives while in TENTATIVE_BARGE_IN
            session.onAssistantStreamDone(ep)
            assertTrue(session.awaitPendingTtsIdle(1_000L))

            // Cough stops -> MUST transition directly to LISTENING (never wedge in THINKING_AND_SPEAKING!)
            vadProb.set(5)
            session.processMicFrame(frame)
            session.processMicFrame(frame)
            assertEquals(FullDuplexState.LISTENING, session.snapshot.value.state)
        } finally {
            session.stop()
        }
    }

    @Test
    fun imageSafetyFailsClosedAndArabicTypographyHandlesApostrophesAndTimingNaN() {
        assertNull("Missing safety_ok MUST fail closed", ImageOrchestrator.parseVitCritiqueJson("""{"anatomy_ok":true}"""))
        assertNull("Empty string MUST fail closed", ImageOrchestrator.parseVitCritiqueJson(""))
        assertNotNull(ImageOrchestrator.parseVitCritiqueJson("""{"safety_ok":true,"anatomy_ok":true}"""))

        val apoPrompt = """Don't add clutter, make a wooden sign saying "قهوة عربية" in warm light"""
        val apoPlan = ArabicPromptTypographyParser.parseAndRewrite(apoPrompt)
        assertTrue(apoPlan.hasRequestedArabicText)
        assertEquals("قهوة عربية", apoPlan.requestedArabicText)

        val normQuad = MingLayerCoordinates(cx = 1.0f, cy = 1.0f, w = 0.0f, h = 0.0f).toNormQuad1000()
        assertEquals(999f, normQuad.x0)
        assertEquals(999f, normQuad.y0)
        assertEquals(1000f, normQuad.x1)
        assertEquals(999f, normQuad.y1)
        assertEquals(1000f, normQuad.x2)
        assertEquals(1000f, normQuad.y2)

        val est = ImageTimingEstimator(File(tempFolder.root, "timing.json"))
        val key = ImageTimingKey("ming_02", 1024, 1024, 12)
        est.recordObservation(key, encodeMs = 1000.0, perStepMs = Double.NaN, decodeMs = 500.0)
        assertTrue(est.estimateRemainingMs(key, stage = ImageEtaStage.DENOISING, completedSteps = 0) > 0L)

        assertEquals("112233", SlideSceneDom.normalizeHex("#FF112233"))
        assertEquals("112233", SlideSceneDom.normalizeHex("#112233FF"))
        assertFalse(NativePptxCompiler.escXml("Hello\u0000\u000BWorld").contains('\u0000'))
    }

    @Test
    fun crossDeviceAgentsWebViewCuaAndBatteryGuardEnforceHardenedInvariants() = runBlocking {
        // Cross-device workflows target real harmony_mcp v1.1.0 `fs_write`
        for (tpl in CrossDeviceWorkflowTemplate.entries) {
            assertEquals("fs_write", tpl.remoteToolName)
            assertTrue(CrossDeviceWorkflowEngine.defaultDesktopFilePath(tpl, "req_1").endsWith(".md"))
        }

        // TaskCapabilityEnvelope blocks loopback / link-local / private RFC1918 hosts
        val privateLanIp = listOf(192, 168, 1, 5).joinToString(".")
        val env = TaskCapabilityEnvelope(
            allowedDomains = setOf("example.com", "localhost", "127.0.0.1", privateLanIp, "169.254.169.254"),
            maxRiskTier = TaskRiskTier.DRAFT,
        )
        assertTrue(env.isDomainAllowed("https://example.com/docs"))
        assertFalse(env.isDomainAllowed("https://localhost/v1/health"))
        assertFalse(env.isDomainAllowed("https://127.0.0.1:8080/v1/models"))
        assertFalse(env.isDomainAllowed("https://$privateLanIp/admin"))
        assertFalse(env.isDomainAllowed("https://169.254.169.254/latest/meta-data"))
        assertFalse(env.isDomainAllowed("https://[::1]/secret"))

        // WebViewCuaSecurity enforces HTTPS and blocks payment/login pages even for NAVIGATE_READ
        assertFalse(WebViewCuaSecurity.isSafeWebUrl("http://example.com/page", env))
        val (payDecision, _) = WebViewCuaSecurity.evaluateActionPolicy(
            WebCuaActionKind.NAVIGATE_READ,
            "https://example.com/checkout",
            env,
        )
        assertEquals(WebCuaPolicyDecision.HARD_BLOCK, payDecision)
        assertTrue(WebViewCuaSecurity.SET_OF_MARK_EXTRACT_JS.contains("input:not([type=\"hidden\"])"))

        // ParallelAgentOrchestrator.cancelAllBackground clears stuck RECONCILE_REQUIRED tasks (#60)
        val store = InMemoryAgentStateStore()
        val orch = ParallelAgentOrchestrator(store = store, ioDispatcher = Dispatchers.Unconfined)
        try {
            store.upsertTask(
                AgentTaskRecord(
                    id = "bg_reconcile_1",
                    title = "Stuck desktop sync",
                    lane = AgentLane.REMOTE_MCP,
                    priority = AgentPriority.P2_BACKGROUND,
                    status = AgentTaskStatus.RUNNING,
                    isForegroundUserTask = false,
                ),
            )
            store.markUncertainCallForReconcile("bg_reconcile_1", "call_99", "timeout")
            assertEquals(AgentTaskStatus.RECONCILE_REQUIRED, store.getTask("bg_reconcile_1")?.status)
            assertEquals(1, orch.cancelAllBackground())
            assertEquals(AgentTaskStatus.CANCELLED, store.getTask("bg_reconcile_1")?.status)
            assertNull(store.getTask("bg_reconcile_1")?.uncertainCallId)
        } finally {
            orch.shutdown()
        }

        // Battery guard preserves lastCheckpointFlushedAtMs on repeat <= 5% ticks (#137)
        var now = 10_000L
        val guard = BatteryAndShutdownCheckpointGuard(
            isRecoveryEnabled = { true },
            isIncognito = { false },
            onFlushCheckpoints = { 1 },
            onPauseActiveLanes = { 1 },
            clockMs = { now },
        )
        val firstCrit = guard.onBatteryStatusChanged(5, isCharging = false)
        assertEquals(10_000L, firstCrit.lastCheckpointFlushedAtMs)
        now = 25_000L
        val secondCrit = guard.onBatteryStatusChanged(4, isCharging = false)
        assertEquals("Repeat <= 5% tick with no flush must preserve prior timestamp", 10_000L, secondCrit.lastCheckpointFlushedAtMs)
    }

    @Test
    fun streamErrorFormattingAndMainActivitySecurityHooksAreProperlyWired() {
        val http500 = HarmonyViewModel.formatStreamErrorMessage(500, "Internal Server Error", "https://api.example.com")
        assertTrue(http500.contains("HTTP 500"))
        assertFalse("HTTP 500 must NOT claim Endpoint unreachable", http500.contains("Endpoint unreachable"))

        val http401 = HarmonyViewModel.formatStreamErrorMessage(401, "Unauthorized", "https://api.example.com")
        assertTrue(http401.contains("HTTP 401"))

        val arVideoErr = HarmonyViewModel.formatFriendlyMediaError("video", "content://secret/uri", isArabic = true)
        assertFalse(arVideoErr.contains("content://"))
        assertTrue(OfflineTtsController.containsArabicScript(arVideoErr))

        val mainActSrc = resolveAppFile("src/main/java/com/harmony/qwen4/MainActivity.kt").readText()
        assertTrue(mainActSrc.contains("savedInstanceState == null"))
        assertTrue(mainActSrc.contains("FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY"))
        assertTrue(mainActSrc.contains("TRIM_MEMORY_RUNNING_MODERATE"))
        assertTrue(mainActSrc.contains("requestMcpPairDeepLinkConfirmation"))
        assertTrue(mainActSrc.contains("consumeHandledIntent"))
        assertTrue(mainActSrc.contains("assistLaunchVoice = false"))
    }
}
