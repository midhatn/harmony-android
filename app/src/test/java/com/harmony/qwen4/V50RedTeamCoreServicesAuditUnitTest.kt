// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.AsrHotwordPolicy
import com.harmony.qwen4.data.ClauseStreamSplitter
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.models.ModelDownloadWorker
import com.harmony.qwen4.models.ResumableHttpDownloader
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.HarmonyImageNative
import com.harmony.qwen4.service.HarmonyImageService
import com.harmony.qwen4.service.HarmonyNotificationCenter
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.IncrementalMarkdownParser
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class V50RedTeamCoreServicesAuditUnitTest {

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(4) {
            if (File(dir, "app/src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile ?: return dir
        }
        return File(System.getProperty("user.dir") ?: ".").absoluteFile
    }

    @Test
    fun p1_streamingSplitters_enforceSacredQuranTtsBypassAcrossMultiLineAndLongSpans() {
        // Long multi-sentence Sacred Quran quote split across multiple deltas inside ﴿ ... ﴾
        // without Uthmani waqf marks in interior sentences — MUST NEVER leak to TTS!
        val clauseSplitter = ClauseStreamSplitter()
        val sentenceQueue = SentenceSpeechQueue(clauseSplitThreshold = 80)

        val deltas = listOf(
            "Here is the verse: \uFD3E",
            "قل هو الله أحد. ",
            "الله الصمد، لم يلد ولم يولد، ",
            "ولم يكن له كفوا أحد.\n",
            "صدق الله العظيم\uFD3F ",
            "Now let us discuss the tafsir.\n",
        )
        val clauseOut = mutableListOf<String>()
        val sentenceOut = mutableListOf<String>()
        for (d in deltas) {
            clauseOut += clauseSplitter.pushDelta(d)
            sentenceOut += sentenceQueue.pushDelta(d)
        }
        clauseOut += clauseSplitter.flush()
        sentenceQueue.flush().takeIf { it.isNotBlank() }?.let { sentenceOut += it }

        val joinedClause = clauseOut.joinToString(" ")
        val joinedSentence = sentenceOut.joinToString(" ")
        assertFalse("ClauseStreamSplitter leaked Quran interior text: $joinedClause", joinedClause.contains("الله الصمد"))
        assertFalse("ClauseStreamSplitter leaked Quran interior text: $joinedClause", joinedClause.contains("لم يلد"))
        assertTrue("ClauseStreamSplitter must preserve normal prose before/after verse", joinedClause.contains("tafsir"))

        assertFalse("SentenceSpeechQueue leaked Quran interior text: $joinedSentence", joinedSentence.contains("الله الصمد"))
        assertFalse("SentenceSpeechQueue leaked Quran interior text: $joinedSentence", joinedSentence.contains("لم يلد"))
        assertTrue("SentenceSpeechQueue must preserve normal prose before/after verse", joinedSentence.contains("tafsir"))

        // Also test <quran_verification> and <quran_tajweed_analysis> split across deltas
        clauseSplitter.reset()
        sentenceQueue.reset()
        val tagDeltas = listOf(
            "Summary first. <quran_",
            "verification>الحمد لله رب العالمين. مالك يوم الدين.</quran_",
            "verification> And <quran_tajweed_analysis>إدغام بغنة.</quran_tajweed_analysis> Final note.\n",
        )
        val c2 = tagDeltas.flatMap { clauseSplitter.pushDelta(it) } + clauseSplitter.flush()
        val s2 = tagDeltas.flatMap { sentenceQueue.pushDelta(it) } + listOfNotNull(sentenceQueue.flush().takeIf { it.isNotBlank() })
        val jc2 = c2.joinToString(" ")
        val js2 = s2.joinToString(" ")
        assertFalse("ClauseStreamSplitter leaked <quran_verification>: $jc2", jc2.contains("الحمد لله"))
        assertFalse("ClauseStreamSplitter leaked <quran_tajweed_analysis>: $jc2", jc2.contains("إدغام"))
        assertTrue(jc2.contains("Final note"))
        assertFalse("SentenceSpeechQueue leaked <quran_verification>: $js2", js2.contains("الحمد لله"))
        assertFalse("SentenceSpeechQueue leaked <quran_tajweed_analysis>: $js2", js2.contains("إدغام"))
        assertTrue(js2.contains("Final note"))

        // Split opening <quran_verification ...> with long attribute (>26 chars) & newline before '>'
        clauseSplitter.reset()
        sentenceQueue.reset()
        val splitAttrDeltas = listOf(
            "Intro. <quran_verification source=\"canonical_uthmani_hafs_v1\"\n",
            "status=\"verified\">قل أعوذ برب الفلق.</quran_verification> Done.\n",
        )
        val c3 = splitAttrDeltas.flatMap { clauseSplitter.pushDelta(it) } + clauseSplitter.flush()
        val s3 = splitAttrDeltas.flatMap { sentenceQueue.pushDelta(it) } +
            listOfNotNull(sentenceQueue.flush().takeIf { it.isNotBlank() })
        val jc3 = c3.joinToString(" ")
        val js3 = s3.joinToString(" ")
        assertFalse("ClauseStreamSplitter must hold unclosed <quran_verification ...> across newlines: $jc3", jc3.contains("canonical_uthmani") || jc3.contains("برب الفلق"))
        assertTrue(jc3.contains("Done"))
        assertFalse("SentenceSpeechQueue must hold unclosed <quran_verification ...> across newlines: $js3", js3.contains("canonical_uthmani") || js3.contains("برب الفلق"))
        assertTrue(js3.contains("Done"))
    }

    @Test
    fun p1_imageService_confinesOutputPathsInsideAllowedDirectories() {
        val tempRoot = Files.createTempDirectory("harmony_img_confine_test").toFile()
        try {
            val cache = File(tempRoot, "cache").apply { mkdirs() }
            val noBackup = File(tempRoot, "no_backup").apply { mkdirs() }
            val outside = File(tempRoot, "outside").apply { mkdirs() }
            val allowed = listOf(cache, noBackup)

            assertTrue(
                HarmonyImageService.isSafeConfinedOutputPath(
                    File(cache, "gen/slot_1.png").absolutePath,
                    allowed,
                ),
            )
            assertFalse(
                "Must reject output PNG outside allowedDirs",
                HarmonyImageService.isSafeConfinedOutputPath(
                    File(outside, "evil.png").absolutePath,
                    allowed,
                ),
            )
            assertFalse(
                "Must reject path traversal escaping allowedDirs",
                HarmonyImageService.isSafeConfinedOutputPath(
                    "${cache.absolutePath}/../outside/escape.png",
                    allowed,
                ),
            )
            assertFalse(
                "Must reject NUL byte in output path",
                HarmonyImageService.isSafeConfinedOutputPath(
                    "${cache.absolutePath}/out\u0000.png",
                    allowed,
                ),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun p1_tilawaJni_hasNullExceptionOverflowChecksAndJniOnUnload() {
        val jni = File(repoRoot(), "app/src/main/cpp/tilawa/tilawa_jni.c").readText()
        assertTrue("tilawa_jni.c must implement JNI_OnUnload freeing global refs", jni.contains("JNI_OnUnload("))
        assertTrue("tilawa_jni.c must check INT32_MAX before jsize casts", jni.contains("INT32_MAX"))
        assertTrue("tilawa_jni.c must guard throw_java malloc against SIZE_MAX overflow", jni.contains("SIZE_MAX"))
        assertTrue("tilawa_jni.c eval must guard null code/name", jni.contains("if (!code || !name)"))
        assertTrue("tilawa_jni.c call must guard null fn/arg", jni.contains("if (!fn || !arg)"))
    }

    @Test
    fun p1_v4ToV5UpgradePlanAndReclaim_areWiredInProductionStorageController() {
        val ctrl = File(
            repoRoot(),
            "app/src/main/java/com/harmony/qwen4/ui/HarmonyDownloadStorageController.kt",
        ).readText()
        assertTrue("fetchV5CorePackManifest must be wired in refreshRemoteManifest", ctrl.contains("repo.fetchV5CorePackManifest()"))
        assertTrue("planV4ToV5Upgrade must be wired in production", ctrl.contains("repo.planV4ToV5Upgrade("))
        assertTrue("commitAtomicV4ToV5Reclaim must be wired in production", ctrl.contains("repo.commitAtomicV4ToV5Reclaim("))
        assertTrue("Must await real engine stop instead of blind delay(600L)", ctrl.contains("awaitEngineStopped("))
        assertFalse("Blind delay(600L) must be removed from download/storage controller", ctrl.contains("delay(600L)"))
        assertTrue("removeVoicePack must quiesce retiring audio entries", ctrl.contains("quiesceAndReleaseNativeSession("))
    }

    @Test
    fun p2_asrHotwordsOrderAndUtf8CapAndTimestampsToggle() {
        // hw_score MUST precede hotwords= and wire string MUST fit within MAX_HOTWORDS_WIRE_UTF8_BYTES
        val hugeArabicList = (1..64).map { idx -> "المصطلح_القرآني_الطويل_رقم_$idx" }
        val wire = AsrHotwordPolicy.encodeHotwordsWire(hugeArabicList)
        assertTrue(
            "Hotwords UTF-8 wire bytes (${wire.toByteArray(Charsets.UTF_8).size}) must stay <= ${AsrHotwordPolicy.MAX_HOTWORDS_WIRE_UTF8_BYTES}",
            wire.toByteArray(Charsets.UTF_8).size <= AsrHotwordPolicy.MAX_HOTWORDS_WIRE_UTF8_BYTES,
        )
        assertFalse("Must never end with dangling comma", wire.endsWith(","))

        val hint = AsrHotwordPolicy.buildEnhancedAsrLangHint(
            baseLangHint = "ar",
            wordTimestampsEnabled = true,
            hotwords = hugeArabicList,
            hotwordScore = 3.5f,
        )
        val scorePos = hint.indexOf("hw_score=3.5")
        val hotwordsPos = hint.indexOf("hotwords=")
        assertTrue("hw_score must appear before hotwords=", scorePos in 0 until hotwordsPos)
        assertFalse("Unread partial_ms= must not be emitted", hint.contains("partial_ms="))

        // Disabled timestamps omits timestamps=1 cleanly
        val hintOff = AsrHotwordPolicy.buildEnhancedAsrLangHint(
            baseLangHint = "auto",
            wordTimestampsEnabled = false,
        )
        assertEquals("auto", hintOff)
    }

    @Test
    fun p2_neuralTtsDefaultFalseAndNoPlaceboNoiseGate() {
        assertFalse(
            "Post-purge DEFAULT_NEURAL_VOICE_TTS_ENABLED must default to false",
            HarmonyPreferences.DEFAULT_NEURAL_VOICE_TTS_ENABLED,
        )
        val apiClient = File(repoRoot(), "app/src/main/java/com/harmony/qwen4/data/HarmonyApiClient.kt").readText()
        assertFalse("Dead X-Harmony-Noise-Gate header must be removed", apiClient.contains("HEADER_HARMONY_NOISE_GATE"))
        assertFalse("Dead X-Harmony-V8-Reflex header must be removed", apiClient.contains("HEADER_HARMONY_V8_REFLEX"))
    }

    @Test
    fun p2_arm64SimdGateAcceptsSd855Through888AndRejectsX86() {
        val sd865CpuInfo = """
            processor	: 0
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp
        """.trimIndent()
        assertTrue(HarmonyAudioNative.hasRequiredSimdExtensions(sd865CpuInfo, "arm64-v8a"))
        assertTrue(WaraqaNativeBridge.hasRequiredSimdExtensions(sd865CpuInfo, "arm64-v8a"))
        assertFalse(HarmonyAudioNative.hasRequiredSimdExtensions(sd865CpuInfo, "x86_64"))
        assertFalse(WaraqaNativeBridge.hasRequiredSimdExtensions(sd865CpuInfo, "x86_64"))
    }

    @Test
    fun p2_safeImageUpscaleDoesNotResetDeferredCloseState() {
        val imgNative = File(
            repoRoot(),
            "app/src/main/java/com/harmony/qwen4/service/HarmonyImageNative.kt",
        ).readText()
        val upscaleSection = imgNative.substringAfter("fun safeImageUpscale(")
        assertFalse(
            "safeImageUpscale must NOT pass allowResetDeferredClose = true",
            upscaleSection.contains("allowResetDeferredClose = true"),
        )
    }

    @Test
    fun p2_abualheshFixes_resamplerFsyncNotifIdsMediaCacheShortcutsMarkdown() {
        // #375: reject out-of-range sample rates & channel counts instead of silent coerceIn
        try {
            VideoAudioTrackTranscriber.resampleMonoToTargetRate(floatArrayOf(0.1f, 0.2f), inputSampleRateHz = 1_000)
            fail("Expected IllegalArgumentException for out-of-range inputSampleRateHz")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            VideoAudioTrackTranscriber.downmixAndResampleTo16kMono(floatArrayOf(0.1f), 16_000, inputChannels = 0)
            fail("Expected IllegalArgumentException for 0 channels")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // #348: 4-core device reserves 2 cores -> 2 threads (not clamped up to 4)
        assertEquals(2, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(4))
        assertEquals(1, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(2))
        assertEquals(6, OfflineAudioOrchestrator.defaultAdaptiveAudioThreads(8))

        // #366 + #4370 #10: monotonic collision-free notification IDs (even on identical hashCodes "Aa" vs "BB")
        assertNotEquals(
            ModelDownloadWorker.notifIdFor("Aa.q4rm"),
            ModelDownloadWorker.notifIdFor("BB.q4rm"),
        )
        assertNotEquals(
            HarmonyNotificationCenter.replyNotificationId("Aa"),
            HarmonyNotificationCenter.replyNotificationId("BB"),
        )

        // #364: isAutoRemoveSidecarNotification rejects oversized .json files
        assertTrue(ModelDownloadWorker.isAutoRemoveSidecarNotification("model.q4rm.json", 4_096L))
        assertFalse(
            ModelDownloadWorker.isAutoRemoveSidecarNotification(
                "huge_dataset.json",
                ModelDownloadWorker.SMALL_COMPANION_MAX_BYTES + 1L,
            ),
        )

        // #350: MediaCache bounded sample size never overshoots maxDim
        assertEquals(1, MediaCache.computeBoundedSampleSize(1000, 1000))
        assertEquals(2, MediaCache.computeBoundedSampleSize(1999, 1000))
        assertTrue(1999 / MediaCache.computeBoundedSampleSize(1999, 1000) <= 1000)

        // #339: Long conversation IDs sharing a 55-char prefix get distinct <= 64-char shortcut IDs
        val basePrefix = "a".repeat(55)
        val id1 = HarmonyDynamicShortcuts.buildCollisionSafeShortcutId("${basePrefix}_one")
        val id2 = HarmonyDynamicShortcuts.buildCollisionSafeShortcutId("${basePrefix}_two")
        assertTrue(id1.length <= 64 && id2.length <= 64)
        assertNotEquals(id1, id2)

        // #344: FULL_DUPLEX_MIC consent copy resolved cleanly via AppStrings (EN & AR)
        val enMic = EnglishStrings.consentCopy(FeatureConsentType.FULL_DUPLEX_MIC)
        val arMic = ArabicStrings.consentCopy(FeatureConsentType.FULL_DUPLEX_MIC)
        assertNotEquals(enMic.first, arMic.first)
        assertTrue(enMic.first.isNotBlank() && arMic.first.isNotBlank())

        // #303: IncrementalMarkdownParser detects interior edit inside committed prefix
        val parser = IncrementalMarkdownParser()
        val original = "First paragraph with original word here.\n\nSecond paragraph line.\n\nThird line."
        val edited = "First paragraph with MODIFIED word here.\n\nSecond paragraph line.\n\nThird line. More tail."
        parser.parseIncremental(original)
        val parsedEdited = parser.parseIncremental(edited)
        val combinedEdited = parsedEdited.joinToString("\n") { it.toString() }
        assertTrue("Interior edit inside committed prefix must trigger full re-parse", combinedEdited.contains("MODIFIED"))

        // #369: ChunkMeta.save succeeds atomically without swallowing fsync errors
        val tmpDir = Files.createTempDirectory("harmony_meta_sync_test").toFile()
        try {
            val metaFile = File(tmpDir, "test.part.meta")
            val meta = ResumableHttpDownloader.ChunkMeta(
                totalBytes = 1024L,
                chunkSize = 512L,
                completedChunks = mutableSetOf(0),
            )
            ResumableHttpDownloader.ChunkMeta.save(metaFile, meta)
            val loaded = ResumableHttpDownloader.ChunkMeta.load(metaFile)
            assertEquals(1024L, loaded?.totalBytes)
            assertEquals(setOf(0), loaded?.completedChunks)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
