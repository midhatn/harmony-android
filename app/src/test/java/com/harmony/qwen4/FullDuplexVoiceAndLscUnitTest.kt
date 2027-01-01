// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.media.AudioDeviceInfo
import com.harmony.qwen4.data.ClauseStreamSplitter
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.LocalLscFusedSearch
import com.harmony.qwen4.data.LscSourceKind
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.TtsVoiceQualityMode
import com.harmony.qwen4.service.FallbackEnergyVad
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

class FullDuplexVoiceAndLscUnitTest {

    private class FakePlaybackSink(
        override val activeSampleRateHz: Int = FullDuplexVoiceSession.AEC_MATCHED_SAMPLE_RATE,
    ) : FullDuplexPlaybackSink {
        val writtenEpochs = mutableListOf<Long>()
        val pauseSoftCount = AtomicInteger(0)
        val resumeSoftCount = AtomicInteger(0)
        val flushCount = AtomicInteger(0)

        override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean {
            writtenEpochs += epoch
            return true
        }

        override fun pauseSoft() {
            pauseSoftCount.incrementAndGet()
        }

        override fun resumeSoft() {
            resumeSoftCount.incrementAndGet()
        }

        override fun flushImmediately() {
            flushCount.incrementAndGet()
        }

        override fun release() {}
    }

    @Test
    fun clauseStreamSplitterPreservesArabicTashkeelAndHandlesCodeSwitchingAndThinkBlocks() {
        val splitter = ClauseStreamSplitter(softClauseMinChars = 24)
        val emitted = mutableListOf<String>()

        // Suppresses <think>...</think> reasoning and fenced code blocks completely
        emitted += splitter.pushDelta("<think>internal reasoning that must never be spoken</think>")
        emitted += splitter.pushDelta("**مَرْحَباً** بِكُمْ فِي ")
        emitted += splitter.pushDelta("Harmony v3.0! ")
        emitted += splitter.pushDelta("```kotlin\nval secret = 42\n```\n")
        emitted += splitter.pushDelta("هَلْ تُرِيدُ مُسَاعَدَةً؟ ")
        emitted += splitter.pushDelta("Pi is 3.14 today.")
        emitted += splitter.flush()

        assertTrue("Expected at least 3 spoken clauses, got $emitted", emitted.size >= 3)
        val joined = emitted.joinToString(" | ")
        assertFalse("Must never leak <think> reasoning into speech", joined.contains("internal reasoning"))
        assertFalse("Must never speak fenced code blocks", joined.contains("val secret"))
        // Strictly preserves Arabic Tashkeel (Fatha U+064E, Sukun U+0652, Kasra U+0650, Damma U+064F)
        assertTrue("Must preserve Arabic Tashkeel diacritics: $joined", joined.contains("مَرْحَباً"))
        assertTrue("Must preserve vocalized Arabic question: $joined", joined.contains("مُسَاعَدَةً؟"))
        assertTrue("Must preserve decimal numbers without false split: $joined", joined.contains("3.14"))
        assertTrue("Must preserve mixed EN/AR code-switching: $joined", joined.contains("Harmony v3.0!"))
    }

    @Test
    fun fullDuplexTwoStageFloorControllerHandlesEchoGuardReversiblePauseCommittedBargeInAndFallback() {
        var nextVadProb = 0.05f
        val capturedSynthRates = mutableListOf<Int>()
        val capturedOdeSteps = mutableListOf<Int>()
        val capturedSynthLangs = mutableListOf<String>()
        var lastTranscribedLen = 0

        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 7L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = ""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = """{"full_duplex_vad":true,"sway_sampling":true,"jni_exports":9}"""
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = nextVadProb
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String {
                lastTranscribedLen = pcm16.size
                return """{"ok":true,"text":"توقف وأجب باختصار","language":"ar","rtf":0.18}"""
            }

            override fun synthesizePcm16(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
            ): ShortArray {
                capturedSynthRates += outSampleRate
                capturedOdeSteps += odeSteps
                capturedSynthLangs += langHint
                return ShortArray(320) { 100 }
            }
        }

        val sink = FakePlaybackSink(activeSampleRateHz = FullDuplexVoiceSession.AEC_MATCHED_SAMPLE_RATE)
        val bargeIns = mutableListOf<Pair<Long, String>>()
        val transcripts = mutableListOf<String>()
        val callbacks = object : FullDuplexTurnCallbacks {
            override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {
                bargeIns += newEpoch to interruptedSnippet
            }

            override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                transcripts += transcript
            }

            override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
        }

        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = sink,
            callbacks = callbacks,
            audioEngineHandleProvider = { 7L },
        )
        val dummyFrame = ShortArray(FullDuplexVoiceSession.FRAME_SAMPLES_20MS) { 200 }

        session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
        assertTrue(session.snapshot.value.usingFullDuplex)
        assertTrue(session.snapshot.value.aecActive)
        assertEquals(16_000, session.snapshot.value.playbackSampleRateHz)

        // 1. Begin assistant turn & stream a clause -> synthesizes off-main at 16 kHz matched AEC rate & 10-step Sway
        val ep1 = session.beginAssistantTurn()
        session.onAssistantTokenDelta(ep1, "أهلاً بك في هارموني! ")
        assertTrue("Off-main TTS worker must finish clause promptly", session.awaitPendingTtsIdle())
        assertEquals(listOf(16_000), capturedSynthRates)
        assertEquals(listOf(10), capturedOdeSteps)
        assertEquals(listOf("ar;voice=demo_male_1"), capturedSynthLangs)
        assertEquals(listOf(ep1), sink.writtenEpochs)

        // 2. Echo guard while speaking: 0.62f (< 0.72f speaking threshold) MUST NOT pause or barge-in!
        nextVadProb = 0.62f
        repeat(25) { session.processMicFrame(dummyFrame) }
        assertEquals(FullDuplexState.THINKING_AND_SPEAKING, session.snapshot.value.state)
        assertEquals(0, sink.pauseSoftCount.get())
        assertEquals(0, bargeIns.size)

        // 3. Stage-1 Reversible Soft Pause (cough/backchannel): 10 frames >= 0.72f -> TENTATIVE_BARGE_IN, then drops -> resumes!
        nextVadProb = 0.88f
        repeat(FullDuplexVoiceSession.DEFAULT_TENTATIVE_BARGE_IN_FRAMES) { session.processMicFrame(dummyFrame) }
        assertEquals(FullDuplexState.TENTATIVE_BARGE_IN, session.snapshot.value.state)
        assertEquals(1, sink.pauseSoftCount.get())
        assertEquals("Stage-1 soft pause must NOT flush or abort Qwen4 yet", 0, sink.flushCount.get())
        assertEquals(0, bargeIns.size)

        nextVadProb = 0.10f
        repeat(FullDuplexVoiceSession.DEFAULT_TENTATIVE_RESUME_SILENCE_FRAMES) { session.processMicFrame(dummyFrame) }
        assertEquals("Dropped cough must smoothly resume THINKING_AND_SPEAKING", FullDuplexState.THINKING_AND_SPEAKING, session.snapshot.value.state)
        assertEquals(1, sink.resumeSoftCount.get())
        assertEquals(0, bargeIns.size)

        // 4. Stage-2 Committed Barge-In: 20 sustained frames (400 ms) >= 0.72f -> flush + bump epoch + abort + interrupted context!
        nextVadProb = 0.92f
        repeat(FullDuplexVoiceSession.DEFAULT_COMMIT_BARGE_IN_FRAMES) { session.processMicFrame(dummyFrame) }
        assertEquals(FullDuplexState.USER_SPEAKING, session.snapshot.value.state)
        assertEquals(1, sink.flushCount.get())
        assertEquals(1, bargeIns.size)
        assertTrue(bargeIns.first().first > ep1)
        assertTrue(bargeIns.first().second.contains("أهلاً بك في هارموني!"))

        // Stale token delta from superseded epoch ep1 MUST be ignored (zero playback write!)
        val prevWrites = sink.writtenEpochs.size
        session.onAssistantTokenDelta(ep1, "This stale clause must be dropped! ")
        assertTrue(session.awaitPendingTtsIdle())
        assertEquals(prevWrites, sink.writtenEpochs.size)

        // 5. Adaptive endpointing: brief speech (< 1.2s) tolerates 33 frames (660 ms) pause without cutting off, then endpoints at 48 frames (960 ms)
        nextVadProb = 0.05f
        repeat(FullDuplexVoiceSession.DEFAULT_NORMAL_SILENCE_ENDPOINT_FRAMES) { session.processMicFrame(dummyFrame) }
        assertEquals("Brief mid-thought pause must NOT cut off at 660 ms", FullDuplexState.USER_SPEAKING, session.snapshot.value.state)
        repeat(FullDuplexVoiceSession.DEFAULT_BRIEF_SPEECH_SILENCE_ENDPOINT_FRAMES - FullDuplexVoiceSession.DEFAULT_NORMAL_SILENCE_ENDPOINT_FRAMES) {
            session.processMicFrame(dummyFrame)
        }
        assertEquals(listOf("توقف وأجب باختصار"), transcripts)
        assertTrue(lastTranscribedLen > 0)

        // 6. Studio 16-step mode & manual orb override
        session.setQualityMode(TtsVoiceQualityMode.STUDIO_16)
        val ep2 = session.beginAssistantTurn()
        session.onAssistantTokenDelta(ep2, "Studio voice check. ")
        assertTrue(session.awaitPendingTtsIdle())
        assertEquals(16, capturedOdeSteps.last())
        session.triggerManualInterruptOrSend()
        assertEquals(FullDuplexState.LISTENING, session.snapshot.value.state)
        assertEquals(2, bargeIns.size)

        // 7. Permission-declined graceful half-duplex fallback
        session.markPermissionDeclined()
        assertEquals(FullDuplexState.FALLBACK_HALF_DUPLEX, session.snapshot.value.state)
        assertFalse(session.snapshot.value.usingFullDuplex)
        assertTrue(session.snapshot.value.permissionDeclinedFallback)
        session.stop()
    }

    @Test
    fun communicationDeviceRoutingPrefersHeadsets24kHzAndSpeakerphone16kHzAec() {
        val bleChoice = FullDuplexVoiceSession.pickPreferredCommunicationDeviceType(
            listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLE_HEADSET),
        )
        assertEquals(AudioDeviceInfo.TYPE_BLE_HEADSET, bleChoice)
        assertEquals(24_000, FullDuplexVoiceSession.selectPlaybackRateForDeviceType(bleChoice!!))

        val speakerOnly = FullDuplexVoiceSession.pickPreferredCommunicationDeviceType(
            listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
        )
        assertEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, speakerOnly)
        assertEquals(16_000, FullDuplexVoiceSession.selectPlaybackRateForDeviceType(speakerOnly!!))
    }

    @Test
    fun localLscFusedSearchRetrievesBilingualEnArRecoversCrc32CorruptionAndWipesCleanly() {
        val dir = Files.createTempDirectory("harmony_lsc_test").toFile()
        val logFile = File(dir, "harmony_lsc.log")
        try {
            val lsc = LocalLscFusedSearch(logFile)
            assertTrue(lsc.append("c1", LscSourceKind.CHAT_TURN, "conv1", "Deploying Hexagon v85 12 MiB VTCM kernel on Snapdragon", 1000L))
            assertTrue(lsc.append("o1", LscSourceKind.WARAQA_OCR, "conv1", "فاتورة شركة الرياض للقهوة العربية رقم ٢٠٢٦", 2000L))
            assertTrue(lsc.append("a1", LscSourceKind.AUDIO_TRANSCRIPT, "conv2", "مُلاحظة صوتية: إرسال العرض التقديمي إلى الحاسوب", 3000L))
            assertEquals(3, lsc.recordCount)

            // Bilingual EN + Arabic orthographic folding (Alef / Ta Marbuta / Tashkeel / Eastern digits)
            val enHits = lsc.search("Hexagon VTCM Snapdragon")
            assertTrue(enHits.isNotEmpty())
            assertEquals("c1", enHits.first().record.id)

            val arOcrHits = lsc.search("فاتوره الرياض للقهوه 2026", sourceFilter = setOf(LscSourceKind.WARAQA_OCR))
            assertTrue("Arabic orthographic folding must match Waraqa OCR record", arOcrHits.isNotEmpty())
            assertEquals("o1", arOcrHits.first().record.id)

            val arAudioHits = lsc.search("ملاحظة صوتية الحاسوب", sourceFilter = setOf(LscSourceKind.AUDIO_TRANSCRIPT))
            assertTrue("Tashkeel-folded search must match offline audio transcript", arAudioHits.isNotEmpty())
            assertEquals("a1", arAudioHits.first().record.id)

            // Append corrupt trailing bytes (simulating mid-write power loss) -> CRC32 recovery truncates cleanly!
            val validLen = logFile.length()
            FileOutputStream(logFile, true).use { fos ->
                fos.write("LSC1".toByteArray())
                fos.write(byteArrayOf(50, 0, 0, 0, 1, 2, 3, 4)) // bad CRC + truncated payload
                fos.write("CORRUPT_TAIL".toByteArray())
            }
            assertTrue(logFile.length() > validLen)

            val reopened = LocalLscFusedSearch(logFile)
            val stats = reopened.loadOrRecover()
            assertEquals(3, stats.validRecords)
            assertTrue("Must report truncated corrupt bytes", stats.truncatedCorruptBytes > 0L)
            assertEquals("Log file must be cleanly truncated to last CRC32-valid boundary", validLen, logFile.length())

            // Full privacy wipe removes on-disk file and clears all in-memory hits
            reopened.wipeAll()
            assertFalse(logFile.exists())
            assertEquals(0, reopened.recordCount)
            assertTrue(reopened.search("Hexagon").isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun harmonyAudioNativeJni9ContractFallbackVadAndDisclosuresVerified() {
        val nativeMethods = HarmonyAudioNative::class.java.declaredMethods.filter {
            Modifier.isNative(it.modifiers)
        }
        assertEquals(
            "HarmonyAudioNative must expose 11 legacy + 3 additive V8 Smart Turn v3 JNI methods (14 total)",
            HarmonyAudioNative.TOTAL_JNI_EXPORT_COUNT,
            nativeMethods.size,
        )
        val expectedFrozenNames = setOf(
            "nativeOpen",
            "nativeClose",
            "nativeTranscribeWav",
            "nativeSynthesizeToWav",
            "nativeGetCapabilities",
            "nativeVadStep",
            "nativeVadReset",
            "nativeTranscribePcm16",
            "nativeSynthesizePcm16",
        )
        val expectedV8SmartTurnNames = setOf(
            "nativeSmartTurnLoad",
            "nativeSmartTurnPredict",
            "nativeSmartTurnUnload",
        )
        val actualNames = nativeMethods.map { it.name }.toSet()
        assertTrue(
            "All 9 frozen Play JNI methods must remain intact",
            actualNames.containsAll(expectedFrozenNames),
        )
        assertEquals(
            expectedFrozenNames +
                "nativeSynthesizePcm16Streaming" +
                "nativeTtsAbort" +
                "nativeTranscribePcm16Streaming" +
                expectedV8SmartTurnNames,
            actualNames,
        )

        // Fallback Kotlin VAD separates silence from voiced sine tone cleanly on host JVM
        val vad = FallbackEnergyVad()
        val silence = ShortArray(320) { 0 }
        val tone = ShortArray(320) { i -> (sin(2.0 * PI * 440.0 * i / 16_000.0) * 9000.0).toInt().toShort() }
        assertTrue(vad.step(silence, 16_000) < 0.35f)
        assertTrue(vad.step(tone, 16_000) >= 0.60f)
        vad.reset()

        // Graceful degradation on host JVM (no .so)
        assertNull(HarmonyAudioNative.safeSynthesizePcm16(1L, "test", "en", 1.0f, 10, false, 16_000))
        assertFalse(HarmonyAudioNative.parseTranscriptionJson(HarmonyAudioNative.safeTranscribePcm16(1L, tone)).ok)

        // Prominent Full-Duplex disclosure copy & bilingual EN/AR strings
        assertTrue(FeatureConsentType.FULL_DUPLEX_MIC.disclosure.contains("100% on-device"))
        assertTrue(FeatureConsentType.FULL_DUPLEX_MIC.disclosure.contains("never leaves this phone"))
        assertNotEquals(EnglishStrings.audioWorkflow.fullDuplexBadge, ArabicStrings.audioWorkflow.fullDuplexBadge)
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.audioWorkflow.fullDuplexBadge))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.audioWorkflow.voiceQualityStudio))
    }
}
