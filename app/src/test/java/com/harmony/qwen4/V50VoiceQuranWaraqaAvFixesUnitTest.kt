// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ArabicAsrItn
import com.harmony.qwen4.data.ClauseStreamSplitter
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.models.InstalledAudioPacksStatus
import com.harmony.qwen4.ocr.OcrScriptPolicy
import com.harmony.qwen4.ocr.OrdinaryArabicScriptConverter
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.quran.TilawaBufferCopyGuard
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.video.AudioVisualVideoAnalyzer
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Regression suite covering Harmony v5.0 Voice / Sacred Quran TTS / Waraqa OCR / Tilawa / AV-Video
 * fixes (`B19`–`B22`).
 */
class V50VoiceQuranWaraqaAvFixesUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    // =========================================================================
    // B19 [P0]: Canonical U+FD3F..U+FD3E (and reversed U+FD3E..U+FD3F) Streaming Quran TTS Bypass
    // =========================================================================

    @Test
    fun b19_clauseStreamSplitterSuppressesMultiClauseStandardAndReversedOrnateQuranQuotesWithoutSilencingCommentary() {
        // Standard canonical Unicode: U+FD3F (`﴿`) opens, U+FD3E (`﴾`) closes.
        // Deliberately uses plain Imla'i text (no U+0671 / U+06D6..U+06ED) split across clause breaks
        // so ONLY proper ornate-quote state tracking can prevent TTS leakage!
        val splitter = ClauseStreamSplitter(softClauseMinChars = 20, hardClauseMaxChars = 80)
        val emitted = mutableListOf<String>()
        emitted += splitter.pushDelta("قال الله تعالى: \uFD3Fقل هو الله أحد، ")
        emitted += splitter.pushDelta("الله الصمد، لم يلد ولم يولد، ")
        emitted += splitter.pushDelta("ولم يكن له كفوا أحد\uFD3E وهذه سورة الإخلاص وتشرح التوحيد.")
        emitted += splitter.flush()

        val joined = emitted.joinToString(" ")
        assertFalse("Clause 1 Quran text must NEVER leak into TTS: $joined", joined.contains("قل هو الله"))
        assertFalse("Clause 2 Quran text must NEVER leak into TTS: $joined", joined.contains("الله الصمد"))
        assertFalse("Clause 3 Quran text must NEVER leak into TTS: $joined", joined.contains("لم يلد"))
        assertFalse("Clause 4 Quran text must NEVER leak into TTS: $joined", joined.contains("كفوا أحد"))
        assertTrue("Pre-verse intro should remain spoken: $joined", joined.contains("قال الله تعالى"))
        assertTrue("Post-verse commentary MUST NOT be silenced after closing ﴾ (U+FD3E): $joined", joined.contains("سورة الإخلاص"))
        assertTrue("Post-verse commentary tail must remain spoken: $joined", joined.contains("التوحيد"))

        // Reversed RTL-typed pair fallback: U+FD3E (`﴾`) opens, U+FD3F (`﴿`) closes.
        val revSplitter = ClauseStreamSplitter(softClauseMinChars = 20, hardClauseMaxChars = 80)
        val revEmitted = mutableListOf<String>()
        revEmitted += revSplitter.pushDelta("مقدمة: \uFD3Eإنا أعطيناك الكوثر، ")
        revEmitted += revSplitter.pushDelta("فصل لربك وانحر\uFD3F وهي أقصر سورة في القرآن.")
        revEmitted += revSplitter.flush()
        val revJoined = revEmitted.joinToString(" ")
        assertFalse("Reversed-quote Quran verse must NEVER leak: $revJoined", revJoined.contains("فصل لربك"))
        assertTrue("Post-verse commentary after reversed pair must remain spoken: $revJoined", revJoined.contains("أقصر سورة"))

        // Double/stray closing ﴾ (U+FD3E) after a canonical ﴿...﴾ quote must NOT mute rest of turn!
        val straySplitter = ClauseStreamSplitter(softClauseMinChars = 20, hardClauseMaxChars = 80)
        val strayEmitted = mutableListOf<String>()
        strayEmitted += straySplitter.pushDelta("قال تعالى: \uFD3Fقل هو الله أحد\uFD3E\uFD3E وهذه سورة الإخلاص العظيمة.")
        strayEmitted += straySplitter.flush()
        val strayJoined = strayEmitted.joinToString(" ")
        assertFalse("Canonical verse before stray ﴾ must stay suppressed: $strayJoined", strayJoined.contains("قل هو الله"))
        assertTrue("Double/stray closing ﴾ must NOT mute subsequent commentary: $strayJoined", strayJoined.contains("سورة الإخلاص"))
    }

    @Test
    fun b19_sentenceSpeechQueueSuppressesMultiClauseStandardAndReversedOrnateQuranQuotesWithoutSilencingCommentary() {
        val queue = SentenceSpeechQueue()
        val emitted = mutableListOf<String>()
        emitted += queue.pushDelta("تبدأ السورة بقوله تعالى: \uFD3Fقل هو الله أحد.\n")
        emitted += queue.pushDelta("الله الصمد.\nلم يلد ولم يولد.\n")
        emitted += queue.pushDelta("ولم يكن له كفوا أحد\uFD3E وقد نزلت هذه السورة في مكة المكرمة.")
        val tail = queue.flush()
        if (tail.isNotBlank()) emitted += tail

        val joined = emitted.joinToString(" ")
        assertFalse("SentenceSpeechQueue must NEVER leak multi-line Quran verses: $joined", joined.contains("الله الصمد"))
        assertFalse("SentenceSpeechQueue must NEVER leak mid-quote Quran lines: $joined", joined.contains("لم يلد"))
        assertTrue("Pre-verse commentary should remain spoken: $joined", joined.contains("تبدأ السورة"))
        assertTrue("Post-verse commentary MUST NOT be silenced after closing U+FD3E: $joined", joined.contains("نزلت هذه السورة"))

        // Reversed pair fallback in SentenceSpeechQueue
        val revQueue = SentenceSpeechQueue()
        val revEmitted = mutableListOf<String>()
        revEmitted += revQueue.pushDelta("تذكير: \uFD3Eقل أعوذ برب الفلق.\nمن شر ما خلق\uFD3F وهذه من المعوذتين.")
        val revTail = revQueue.flush()
        if (revTail.isNotBlank()) revEmitted += revTail
        val revJoined = revEmitted.joinToString(" ")
        assertFalse("Reversed-pair Quran lines must NEVER leak: $revJoined", revJoined.contains("من شر ما خلق"))
        assertTrue("Post-verse commentary after reversed pair must remain spoken: $revJoined", revJoined.contains("المعوذتين"))

        // Double/stray closing ﴾ (U+FD3E) after a canonical ﴿...﴾ quote must NOT mute rest of turn!
        val strayQueue = SentenceSpeechQueue()
        val strayEmitted = mutableListOf<String>()
        strayEmitted += strayQueue.pushDelta("آية كريمة: \uFD3Fقل هو الله أحد\uFD3E\uFD3E وهذه السورة مكية بالإجماع.")
        val strayTail = strayQueue.flush()
        if (strayTail.isNotBlank()) strayEmitted += strayTail
        val strayJoined = strayEmitted.joinToString(" ")
        assertFalse("Canonical verse before stray ﴾ must stay suppressed: $strayJoined", strayJoined.contains("قل هو الله"))
        assertTrue("Double/stray closing ﴾ must NOT mute subsequent commentary: $strayJoined", strayJoined.contains("مكية بالإجماع"))
    }

    // =========================================================================
    // B20 [P0]: Waraqa OCR Fail-Closed Sacred Quran Protection
    // =========================================================================

    @Test
    fun b20_ordinaryArabicScriptConverterAndWaraqaSessionRefuseToMutateSacredQuranEvenWhenNormalizationEnabled() {
        val mushafAyah = "ذَٰلِكَ ٱلْكِتَٰبُ لَا رَيْبَ\u06DB فِيهِ\u06DB هُدًى لِّلْمُتَّقِينَ \u06DD"
        val ornateAyah = "\uFD3Fإِنَّآ أَعْطَيْنَٰكَ ٱلْكَوْثَرَ\uFD3E"
        val basmalah = "بِسْمِ ٱللَّهِ ٱلرَّحْمَٰنِ ٱلرَّحِيمِ"

        // Even with ORDINARY_BOOK_IMLAI and isVerifiedSacredQuran=false, Mushaf/Quran stays 100% verbatim!
        assertEquals(
            mushafAyah,
            OrdinaryArabicScriptConverter.convertIfPermitted(mushafAyah, OcrScriptPolicy.ORDINARY_BOOK_IMLAI, isVerifiedSacredQuran = false),
        )
        assertEquals(
            ornateAyah,
            OrdinaryArabicScriptConverter.convertIfPermitted(ornateAyah, OcrScriptPolicy.ORDINARY_BOOK_IMLAI, isVerifiedSacredQuran = false),
        )
        assertEquals(
            basmalah,
            OrdinaryArabicScriptConverter.convertIfPermitted(basmalah, OcrScriptPolicy.ORDINARY_BOOK_IMLAI, isVerifiedSacredQuran = false),
        )

        // Ordinary classical printed book word without Mushaf markers STILL converts cleanly
        val ordinaryBook = "هَٰذَا ٱلْكِتَٰبُ فِي ٱلنَّحْوِ"
        val convertedOrdinary = OrdinaryArabicScriptConverter.convertIfPermitted(
            ordinaryBook,
            OcrScriptPolicy.ORDINARY_BOOK_IMLAI,
            isVerifiedSacredQuran = false,
        )
        assertTrue("Ordinary classical book text should still normalize Alif Wasla: $convertedOrdinary", convertedOrdinary.contains("الْكِتَابُ"))

        // WaraqaOcrSessionManager with global setUthmaniNormalize(true): native recognition MUST run
        // with native normalization OFF (single pass, zero C stripping of U+06DB/U+06DD!) so mid-Surah
        // Mushaf pages without Basmalah or ﴿﴾ NEVER lose their Waqf/Ayah markers or mutate to Imla'i.
        var nativeNormFlag = false
        var recognizeCalls = 0
        val fakeBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 42L
            override fun setUthmaniNormalize(handle: Long, enable: Boolean): Boolean {
                nativeNormFlag = enable
                return true
            }
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String {
                recognizeCalls++
                val txt = if (nativeNormFlag) {
                    // Simulate native C q4_ocr_normalize_uthmani_to_imlai stripping ALL U+06DB / U+06DD markers!
                    "ذلك الكتاب لا ريب فيه هدى للمتقين"
                } else {
                    mushafAyah
                }
                return """{"text":"$txt","lines":[{"text":"$txt","conf":0.99,"box":[0,0,10,10]}],"elapsed_ms":10.0,"backend":"arm64"}"""
            }
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun destroy(handle: Long) {}
        }

        val mgr = WaraqaOcrSessionManager(backend = fakeBackend)
        mgr.setUthmaniNormalize(true)
        val res = mgr.recognizePageRgba(
            modelPath = "/tmp/waraqa_turath_h96_q8.q4ocr",
            rgbaBytes = ByteArray(16),
            width = 2,
            height = 2,
        )
        assertTrue(res.isSuccess)
        assertEquals("Single-pass raw native read must avoid 2x OCR latency", 1, recognizeCalls)
        assertEquals("Non-Basmalah mid-Surah Mushaf page MUST remain 100% verbatim Uthmani", mushafAyah, res.text)
        assertTrue("Global toggle preference must be restored after recognizePageRgba", nativeNormFlag)
        mgr.close()
    }

    // =========================================================================
    // B21 [P1]: Tilawa Buffer Guard, Arabic ITN (11-15h + Hijri Weekday + Quran), 192 kHz WAV
    // =========================================================================

    @Test
    fun b21_tilawaBufferCopyGuardPreventsOverflowAndUnderflowExceptions() {
        // 1. Oversized JS source (128 bytes) into smaller LiteRT tensor (32 bytes) -> clamps cleanly, no BufferOverflowException
        val bigSrc = ByteBuffer.wrap(ByteArray(128) { (it + 1).toByte() })
        val smallDst = ByteBuffer.allocateDirect(32)
        val copied1 = TilawaBufferCopyGuard.copyBoundedZeroPadded(bigSrc, smallDst, maxBytes = smallDst.capacity())
        assertEquals(32, copied1)
        assertEquals(0, smallDst.position())
        assertEquals(32, smallDst.remaining())
        assertEquals(1.toByte(), smallDst.get(0))
        assertEquals(32.toByte(), smallDst.get(31))

        // 2. Truncated JS source (10 bytes) with requested 64 bytes into 64-byte dst -> copies 10 & zero-pads 54, no IllegalArgumentException
        val shortSrc = ByteBuffer.wrap(ByteArray(10) { 0x5A.toByte() })
        val dst = ByteBuffer.allocateDirect(64)
        // Prefill with non-zero bytes to confirm zero-padding
        repeat(64) { dst.put(0x7F.toByte()) }
        val copied2 = TilawaBufferCopyGuard.copyBoundedZeroPadded(shortSrc, dst, maxBytes = 64)
        assertEquals(10, copied2)
        assertEquals(0, dst.position())
        assertEquals(0x5A.toByte(), dst.get(0))
        assertEquals(0x5A.toByte(), dst.get(9))
        assertEquals(0.toByte(), dst.get(10))
        assertEquals(0.toByte(), dst.get(63))
    }

    @Test
    fun b21_arabicAsrItnFixesCompoundHours11To15PreservesHijriWeekdayAndGuardsUnvocalizedQuranVerses() {
        // MSA 24h hours 13-15 MUST NOT corrupt into "03:00 عشر" / "04:00 عشر" / "05:00 عشر"
        assertEquals("الساعة 13:00", ArabicAsrItn.normalize("الساعة ثلاثة عشر").text)
        assertEquals("الساعة 14:00", ArabicAsrItn.normalize("الساعة أربعة عشر").text)
        assertEquals("الساعة 15:00", ArabicAsrItn.normalize("الساعة خمسة عشر").text)

        // MSA compound hours 11-12 (PRE_TEN + TEN_WORDS)
        assertEquals("الساعة 11:00", ArabicAsrItn.normalize("الساعة إحدى عشرة صباحا").text)
        assertEquals("الساعة 12:00", ArabicAsrItn.normalize("الساعة اثنتا عشرة ظهرا").text)
        assertEquals("الساعة 23:00", ArabicAsrItn.normalize("الساعة أحد عشر مساء").text)
        assertEquals("الساعة 00:00", ArabicAsrItn.normalize("الساعة اثنا عشر ليلا").text)

        // Hijri weekday preservation (both day-first and month-first)
        assertEquals("يوم الجمعة 1447-09-15 AH", ArabicAsrItn.normalize("يوم الجمعة 15 رمضان 1447").text)
        assertEquals("يوم الجمعة 1447-09-15 AH", ArabicAsrItn.normalize("يوم الجمعة رمضان 15 1447").text)

        // Unvocalized ASR-transcribed Sacred Quran verses with spoken numbers remain untouched
        val quranAsrLines = listOf(
            "إن هذا أخي له تسع وتسعون نعجة",
            "إني رأيت أحد عشر كوكبا",
            "ولبثوا في كهفهم ثلاث مائة سنين",
            "في يوم كان مقداره خمسين ألف سنة",
            "ليلة القدر خير من ألف شهر",
        )
        for (line in quranAsrLines) {
            assertTrue("Expected unvocalized Quran ASR guard for: $line", ArabicAsrItn.isSacredQuranOrHeavyTashkeel(line))
            assertEquals("Unvocalized Quran verse must never rewrite numbers: $line", line, ArabicAsrItn.normalize(line).text)
        }
    }

    @Test
    fun b21_videoAudioTrackTranscriberHandles192kHzWavWithoutIllegalArgumentException() = runBlocking {
        // Build a synthetic 192 kHz mono PCM16 WAV (0.25s = 48,000 samples)
        val wavFile = File(tempFolder.newFolder("wav192k"), "hi_res_192k.wav")
        val sr = 192_000
        val nSamples = sr / 4
        val dataBytes = nSamples * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(1) // mono
        bb.putInt(sr)
        bb.putInt(sr * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes)
        for (i in 0 until nSamples) {
            bb.putShort((kotlin.math.sin(i * 0.05) * 12_000.0).toInt().toShort())
        }
        wavFile.writeBytes(bb.array())

        val hdr = VideoAudioTrackTranscriber.parseMonoPcm16WavHeader(wavFile)
        assertNotNull(hdr)
        assertEquals(192_000, hdr!!.sampleRateHz)

        val resampled = VideoAudioTrackTranscriber.readWavPcm16WindowFloat(wavFile, 0L, 250L)
        assertEquals("0.25 s resampled from 192 kHz -> 16 kHz must yield 4,000 samples", 4_000, resampled.size)

        // End-to-end AudioVisualVideoAnalyzer.analyzeWav fallback on 192 kHz WAV must NOT throw
        val emptyModelsDir = tempFolder.newFolder("av_models_empty")
        val avRes = AudioVisualVideoAnalyzer.analyzeWav(
            wavFile = wavFile,
            audioModelsDir = emptyModelsDir,
            speechTranscriber = { _, rate ->
                assertEquals(16_000, rate)
                "Hi-res audio verified"
            },
        )
        assertNotNull(avRes)
        assertTrue(avRes!!.formattedBlock.contains("Hi-res audio verified"))
    }

    // =========================================================================
    // B22 [P2]: Arabic Audio Error Localization & Structural Guards (B21/B22)
    // =========================================================================

    @Test
    fun b22_audioTranscriptionErrorsAreLocalizedForArabicUiAndEnglishPreserved() {
        val modelsDir = tempFolder.newFolder("loc_audio_models")
        val scratchDir = tempFolder.newFolder("loc_audio_scratch")
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 0L
            override fun close(handle: Long) = Unit
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = 0f
            override fun getCapabilities(handle: Long): String = "{}"
            override fun synthesizePcm16(handle: Long, text: String, langHint: String, speed: Float, odeSteps: Int, useMidpoint: Boolean, outSampleRate: Int): ShortArray = ShortArray(0)
            override fun abortTts(handle: Long) = Unit
        }
        val orch = OfflineAudioOrchestrator(
            audioModelsDir = modelsDir,
            scratchDir = scratchDir,
            backend = fakeBackend,
            packInspector = { InstalledAudioPacksStatus(asrPackFile = null, asrValid = false) },
        )

        val missingFile = File(scratchDir, "nonexistent.wav")
        val arMissing = orch.transcribeAudioFile(missingFile, isArabicUi = true)
        assertFalse(arMissing.ok)
        assertTrue("Arabic missing-file error must contain Arabic script: ${arMissing.error}", OfflineTtsController.containsArabicScript(arMissing.error))

        val enMissing = orch.transcribeAudioFile(missingFile, isArabicUi = false)
        assertEquals("Selected audio file is empty or unreadable.", enMissing.error)

        val nonEmpty = File(scratchDir, "tiny.wav").apply { writeBytes(ByteArray(64)) }
        val arNoPack = orch.transcribeAudioFile(nonEmpty, isArabicUi = true)
        assertFalse(arNoPack.ok)
        assertTrue("Arabic missing-pack error must contain Arabic script: ${arNoPack.error}", OfflineTtsController.containsArabicScript(arNoPack.error))

        // Defensive fallback in HarmonyViewModel.formatFriendlyTranscriptionError translates descriptive EN errors in AR UI
        val mappedAr = HarmonyViewModel.formatFriendlyTranscriptionError(
            rawError = "Audio file exceeds the 50 MB offline limit.",
            isArabic = true,
        )
        assertTrue("Mapped Arabic error must contain Arabic script: $mappedAr", OfflineTtsController.containsArabicScript(mappedAr))
    }

    @Test
    fun b21_b22_lifecycleVoiceOcrAndAvGuardsAreWiredInSource() {
        val voiceCtrlSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyVoiceSessionController.kt").readText()
        assertTrue("activeFullDuplexAsrLease must be completed cleanly", voiceCtrlSrc.contains("completeActiveFullDuplexAsrLease()"))
        assertTrue("Warmup must re-verify isWarmupStillListening() across blocking handle open", voiceCtrlSrc.contains("fun isWarmupStillListening(): Boolean"))
        val photoFnStart = voiceCtrlSrc.indexOf("internal fun sendVoicePhotoMessage")
        val photoFnEnd = voiceCtrlSrc.indexOf("internal fun toggleSpeakMessage")
        val photoBody = voiceCtrlSrc.substring(photoFnStart, photoFnEnd)
        assertTrue("sendVoicePhotoMessage must invoke beginAssistantTurn()", photoBody.contains("fullDuplexSession.beginAssistantTurn()"))
        assertTrue("sendVoicePhotoMessage must localize Arabic analyzing caption", photoBody.contains("جارٍ تحليل الصورة"))

        val liveSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        val dialogIdx = liveSrc.indexOf("Dialog(")
        val kbIdx = liveSrc.indexOf("LocalSoftwareKeyboardController.current")
        assertTrue("LocalSoftwareKeyboardController must be captured INSIDE Dialog", kbIdx > dialogIdx)
        assertTrue("Half-duplex auto-loop must guard !hifzMode", liveSrc.contains("if (!hifzMode && !fdSnap.usingFullDuplex && state.liveSpeechDoneNonce"))
        assertTrue("closeLiveVoiceNow must invoke hifzTeardownHandle", liveSrc.contains("val hifzTeardown = if (hifzMode) hifzTeardownHandle.value else null"))
        assertTrue("Placebo NeuralVoicePreset pill must be gated on audioTtsPackInstalled", liveSrc.contains("if (state.audioTtsPackInstalled)"))
        assertFalse("Landscape empty hint must not use low-contrast #64748B", liveSrc.contains("strings.liveEmptyHint,\n                                        style = MaterialTheme.typography.bodySmall,\n                                        color = Color(0xFF64748B)"))

        val hifzSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/QuranHifzOverlay.kt").readText()
        assertTrue("pronunciationMode Switch must disable during loading/stopping", hifzSrc.contains("enabled = !isListening && !isLoadingEngine && !isStopping"))
        assertTrue("QuranHifzOverlay copy must reference Tilawa v3.2.0 LiteRT", hifzSrc.contains("Tilawa v3.2.0 LiteRT"))
        assertTrue("QuranHifzOverlay statusLabel must handle lost state", hifzSrc.contains("trackingState == \"lost\""))
        assertTrue("QuranHifzOverlay statusLabel must handle ambiguous state", hifzSrc.contains("trackingState == \"ambiguous\""))

        val orchSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/OfflineAudioOrchestrator.kt").readText()
        val transcodeIdx = orchSrc.indexOf("fun transcodeCompressedAudioToPcm16Wav")
        val transcodeEnd = orchSrc.indexOf("internal fun convertDecodedPcmBytesToMonoPcm16", startIndex = transcodeIdx)
        val transcodeBody = orchSrc.substring(transcodeIdx, transcodeEnd)
        assertTrue("transcodeCompressedAudioToPcm16Wav must call outBuf.clear() before limit/position", transcodeBody.contains("outBuf.clear()"))

        val creativeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyCreativeMediaController.kt").readText()
        assertTrue("Video import must coordinate ASR_LISTENING voice-phase lease", creativeSrc.contains("val videoAsrLease = if (asrReady)"))
        assertTrue("Video import must release voice-phase lease in finally", creativeSrc.contains("leaseScheduler.completeVoicePhase(videoAsrLease)"))
    }
}
