// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import androidx.compose.runtime.Immutable
import com.harmony.qwen4.arabic.TashkeelKitabPreDiacritizer
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.NativeHarmonyAudioBackend
import com.harmony.qwen4.service.PcmChunkCallback
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Offline speech quality preset retained for clean voice-session preferences compatibility.
 */
enum class TtsVoiceQualityMode(
    val wire: String,
    val odeSteps: Int,
    val useMidpoint: Boolean,
) {
    /** Low-latency conversational mode. */
    CONVERSATIONAL_10("conversational_10", HarmonyAudioNative.DEFAULT_CONVERSATIONAL_ODE_STEPS, false),

    /** Studio cadence mode. */
    STUDIO_16("studio_16", HarmonyAudioNative.DEFAULT_STUDIO_ODE_STEPS, false);

    companion object {
        fun fromWire(raw: String?): TtsVoiceQualityMode =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: CONVERSATIONAL_10
    }
}

/**
 * Pure JVM-testable Smart Turn v3.2 application-level guards (`pipecat-ai/smart-turn`):
 * - **`#48` (strict 16 kHz):** rejects any non-16 kHz audio stream fail-closed before scoring.
 * - **`#12` (>3 s trailing silence):** commits immediately when trailing silence reaches `>= 3.0 s`
 *   and trims excess trailing silence beyond `500 ms` so Smart Turn's 8 s window isn't diluted.
 * - **`#47` (mid-number / dictation hold):** detects incomplete spoken number/ID sequences (EN & AR)
 *   so Smart Turn extends patience instead of interrupting mid-number.
 * - **`#18` (short filler hold):** detects brief hesitation fillers (`"um"`, `"uh"`, `"wait"`,
 *   `"يعني"`, `"لحظة"`, etc.) so Smart Turn holds the floor instead of responding prematurely.
 */
object SmartTurnAppGuards {
    const val REQUIRED_SAMPLE_RATE_HZ: Int = 16_000
    const val MAX_TRAILING_SILENCE_MS: Int = 3_000
    const val MAX_TRAILING_SILENCE_FRAMES_20MS: Int = MAX_TRAILING_SILENCE_MS / 20
    const val KEEP_TRAILING_SILENCE_MS: Int = 500
    const val SILENCE_PCM16_RMS_THRESHOLD: Double = 220.0

    private val EN_SHORT_FILLERS: Set<String> = setOf(
        "um", "umm", "uh", "uhh", "er", "erm", "hmm", "hm", "ah", "ahh",
        "wait", "hold on", "one sec", "one second", "just a second", "let me think",
    )

    private val AR_SHORT_FILLERS: Set<String> = setOf(
        "ام", "امم", "أمم", "اه", "آه", "يعني", "لحظة", "ثانية", "انتظر", "استنى", "دقيقة", "خليني أفكر",
    )

    private val TRAILING_NUMBER_WORD_RE = Regex(
        """(?i)(?:^|\s)(?:\d+|[\u0660-\u0669]+|zero|one|two|three|four|five|six|seven|eight|nine|ten|dash|hyphen|point|dot|number|digit|code|صفر|واحد|اثنين|اتنين|ثلاثة|تلاتة|أربعة|اربعة|خمسة|ستة|سبعة|ثمانية|تمانية|تسعة|عشرة|رقم|فاصلة)$""",
    )

    fun isValidSampleRate(sampleRate: Int): Boolean = sampleRate == REQUIRED_SAMPLE_RATE_HZ

    fun shouldForceCommitOnLongSilence(consecutiveSilenceFrames20ms: Int): Boolean =
        consecutiveSilenceFrames20ms >= MAX_TRAILING_SILENCE_FRAMES_20MS

    /**
     * Trims trailing silence exceeding [KEEP_TRAILING_SILENCE_MS] (`500 ms`) while preserving the
     * full preceding speech + natural `500 ms` silence tail (`#12` guard).
     */
    fun trimExcessTrailingSilence(
        pcm16: ShortArray,
        sampleRate: Int = REQUIRED_SAMPLE_RATE_HZ,
    ): ShortArray {
        if (pcm16.isEmpty() || sampleRate != REQUIRED_SAMPLE_RATE_HZ) return pcm16
        val frameSamples = (sampleRate / 50).coerceAtLeast(1) // 320 samples (20 ms)
        val keepTailSamples = ((sampleRate.toLong() * KEEP_TRAILING_SILENCE_MS) / 1_000L).toInt()
        if (pcm16.size <= keepTailSamples + frameSamples) return pcm16

        var lastSpeechEnd = 0
        var idx = pcm16.size
        while (idx >= frameSamples) {
            val start = idx - frameSamples
            var sumSq = 0.0
            for (i in start until idx) {
                val v = pcm16[i].toDouble()
                sumSq += v * v
            }
            val rms = kotlin.math.sqrt(sumSq / frameSamples.toDouble())
            if (rms >= SILENCE_PCM16_RMS_THRESHOLD) {
                lastSpeechEnd = idx
                break
            }
            idx = start
        }
        if (lastSpeechEnd == 0) return pcm16
        val desiredEnd = (lastSpeechEnd + keepTailSamples).coerceAtMost(pcm16.size)
        return if (desiredEnd < pcm16.size) pcm16.copyOf(desiredEnd) else pcm16
    }

    /**
     * Returns `true` when [partialTranscript] looks like a short hesitation filler (`#18`) or an
     * in-progress dictated number/code sequence (`#47`), advising Smart Turn to hold the floor.
     */
    fun shouldHoldForIncompleteTranscript(partialTranscript: String?): Boolean {
        val clean = partialTranscript
            ?.trim()
            ?.trimEnd('.', ',', '!', '?', '،', '؛', '؟', '…')
            ?.replace(Regex("\\s+"), " ")
            .orEmpty()
        if (clean.isEmpty()) return false
        val lower = clean.lowercase(java.util.Locale.ROOT)
        if (lower in EN_SHORT_FILLERS || clean in AR_SHORT_FILLERS) return true
        // Mid-number dictation (#47): trailing digit/number word on short-to-medium utterance
        if (clean.length <= 80 && TRAILING_NUMBER_WORD_RE.containsMatchIn(clean)) {
            return true
        }
        return false
    }
}

enum class FullDuplexState {
    IDLE,
    LISTENING,
    USER_SPEAKING,
    TRANSCRIBING,
    THINKING_AND_SPEAKING,
    TENTATIVE_BARGE_IN,
    FALLBACK_HALF_DUPLEX,
}

@Immutable
data class FullDuplexSnapshot(
    val state: FullDuplexState = FullDuplexState.IDLE,
    val epoch: Long = 0L,
    val aecActive: Boolean = false,
    val noiseSuppressorActive: Boolean = false,
    val playbackSampleRateHz: Int = FullDuplexVoiceSession.AEC_MATCHED_SAMPLE_RATE,
    val isHeadsetRoute: Boolean = false,
    val vadProbability: Float = 0f,
    val qualityMode: TtsVoiceQualityMode = TtsVoiceQualityMode.CONVERSATIONAL_10,
    val smartTurnActive: Boolean = false,
    val lastSmartTurnProb: Float = -1f,
    val usingFullDuplex: Boolean = false,
    val permissionDeclinedFallback: Boolean = false,
    val lastInterruptedContext: String = "",
    val mediaFriendlyMicMode: Boolean = false,
    val lastCaptureErrorCode: Int = 0,
    val captureErrorNonce: Int = 0,
)

/**
 * Injectable PCM16 playback sink supporting reversible `< 20 ms` soft-pause/resume (Stage-1
 * `TENTATIVE_BARGE_IN`) and hard flush (Stage-2 `COMMITTED_BARGE_IN`), plus pure-JVM tests.
 */
interface FullDuplexPlaybackSink {
    val activeSampleRateHz: Int
        get() = FullDuplexVoiceSession.AEC_MATCHED_SAMPLE_RATE

    fun writePcm16(epoch: Long, pcm: ShortArray): Boolean
    fun pauseSoft()
    fun resumeSoft()
    fun flushImmediately()
    fun release()
    fun setPlaybackSpeed(speed: Float) {}
    fun awaitDrain(epoch: Long, isCancelled: () -> Boolean = { false }) {}
}

interface FullDuplexTurnCallbacks {
    fun onBargeIn(newEpoch: Long, interruptedSnippet: String)
    fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String)
    fun onFallbackToSystemTts(epoch: Long, clauseText: String)

    /**
     * Optional additive lifecycle callback invoked once all queued TTS clauses for [epoch] finish
     * draining hardware playback and the floor returns to [FullDuplexState.LISTENING].
     */
    fun onAssistantPlaybackDrained(epoch: Long) {}

    /**
     * Optional additive Harmony v5.0 callback invoked when all clauses of an assistant turn that
     * fell back to Android native `TextToSpeech` have been enqueued so the host can call
     * `OfflineTtsController.markStreamingTurnComplete()` and report drain via
     * [FullDuplexVoiceSession.onExternalSystemTtsDrained].
     */
    fun onFallbackSystemTtsStreamDone(epoch: Long) {}

    /**
     * Optional additive Harmony v5.0 callback delivering `500 ms` provisional streaming ASR
     * partial transcripts (`Cohere 2.0 Nano` / `TinyASR`) while the user utterance is transcribing.
     */
    fun onPartialUserTranscript(epoch: Long, partialText: String) {}
}

/**
 * Pure JVM-testable Full-Duplex Barge-In Voice Session with Two-Stage Reversible Floor Controller (`v3.0.0`).
 *
 * Production Android 15/16 safeguards:
 * 1. **Dual VAD Threshold (Echo Guard):** `0.50f` while `LISTENING`/`USER_SPEAKING`, raised to
 *    `0.72f` while assistant is `THINKING_AND_SPEAKING` / `TENTATIVE_BARGE_IN`.
 * 2. **Two-Stage Reversible Barge-In Floor Controller:**
 *    - **Stage 1 (`TENTATIVE_BARGE_IN` after `~180 ms` sustained speech `>= 0.72f`):** calls
 *      `playbackSink.pauseSoft()` (`< 20 ms` silence) WITHOUT aborting `Qwen4` or flushing queued TTS!
 *    - **Stage 2 (`COMMITTED_BARGE_IN` after `~400 ms` total sustained speech):** flushes `AudioTrack`,
 *      bumps [turnEpoch], aborts `Qwen4`, records exact interrupted word context, and enters `USER_SPEAKING`.
 *    - **Reversible Resume on Cough/Click/Backchannel:** if speech drops before Stage 2 (`>= 80 ms`
 *      non-speech), smoothly calls `playbackSink.resumeSoft()` and returns to `THINKING_AND_SPEAKING`!
 * 3. **Adaptive Endpointing (No Mid-Thought Cut-Offs):** `~650 ms` silence tail for normal utterances,
 *    extended to `~950 ms` when speech duration so far is brief (`< 1.2 s`), plus explicit
 *    [triggerManualInterruptOrSend] orb override.
 * 4. **Matched `16 kHz / 16 kHz` Speakerphone AEC / `24 kHz` Headset Rate:** passes
 *    `outSampleRate = playbackSink.activeSampleRateHz` directly into 7-arg `nativeSynthesizePcm16`.
 */
class FullDuplexVoiceSession(
    private val backend: HarmonyAudioBackend = NativeHarmonyAudioBackend,
    private val playbackSink: FullDuplexPlaybackSink,
    private val callbacks: FullDuplexTurnCallbacks,
    private val audioEngineHandleProvider: () -> Long = { 0L },
    private val listeningVadThreshold: Float = DEFAULT_LISTENING_VAD_THRESHOLD,
    private val speakingVadThreshold: Float = DEFAULT_SPEAKING_VAD_THRESHOLD,
    private val tentativeBargeInFrames: Int = DEFAULT_TENTATIVE_BARGE_IN_FRAMES,
    private val commitBargeInFrames: Int = DEFAULT_COMMIT_BARGE_IN_FRAMES,
    private val tentativeResumeSilenceFrames: Int = DEFAULT_TENTATIVE_RESUME_SILENCE_FRAMES,
    private val speechStartFrames: Int = DEFAULT_SPEECH_START_FRAMES,
    private val normalSilenceEndpointFrames: Int = DEFAULT_NORMAL_SILENCE_ENDPOINT_FRAMES,
    private val briefSpeechSilenceEndpointFrames: Int = DEFAULT_BRIEF_SPEECH_SILENCE_ENDPOINT_FRAMES,
    private val briefSpeechThresholdFrames: Int = DEFAULT_BRIEF_SPEECH_THRESHOLD_FRAMES,
    private val maxUtteranceFrames: Int = DEFAULT_MAX_UTTERANCE_FRAMES,
    private val ttsDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val audioHandleLease: AudioHandleLease? = null,
    private val smartTurnHandleProvider: () -> Long = { 0L },
    private val smartTurnThreshold: Float = HarmonyAudioNative.SMART_TURN_DEFAULT_THRESHOLD,
    private val asrExecutor: ((() -> Unit) -> Unit)? = null,
    private val arabicPreDiacritizer: (String) -> String = TashkeelKitabPreDiacritizer::preDiacritizeForSpeech,
    private val smartTurnDispatcher: CoroutineDispatcher = ttsDispatcher,
    private val deferListeningOnSystemTtsFallback: Boolean = false,
) {
    private sealed interface TtsQueueItem {
        val epoch: Long
        data class SpeakClause(override val epoch: Long, val text: String) : TtsQueueItem
        data class StreamDone(override val epoch: Long) : TtsQueueItem
    }

    private class SmartTurnRequest(
        val turnGen: Long,
        val epoch: Long,
        val utteranceFrameCount: Int,
        val sampleRate: Int,
    )

    private val lock = Any()
    private val turnEpoch = AtomicLong(0L)
    private val splitter = ClauseStreamSplitter()
    private val ttsQueue = Channel<TtsQueueItem>(capacity = TTS_QUEUE_CAPACITY)
    private val pendingTtsItems = AtomicInteger(0)
    private var ttsWorkerScope: CoroutineScope? = null
    private var ttsWorkerJob: Job? = null

    // [P0-3] Lock-free single-flight conflated background Smart Turn v3.2 worker:
    // `harmony-fd-mic` writes the newest frame-reference snapshot to `latestSmartTurnRequest`
    // and pokes `smartTurnSignal` (O(1), non-blocking) so `AudioRecord.read()` NEVER stalls.
    private val latestSmartTurnRequest = AtomicReference<SmartTurnRequest?>(null)
    private val smartTurnSignal = Channel<Unit>(capacity = Channel.CONFLATED)
    private val smartTurnBusy = AtomicBoolean(false)
    private val smartTurnSkippedRedundantCount = AtomicInteger(0)
    private var smartTurnWorkerScope: CoroutineScope? = null
    private var smartTurnWorkerJob: Job? = null
    private var activeSmartTurnTurnGen: Long = 0L
    private var lastSubmittedSmartTurnGen: Long = -1L
    private var lastSubmittedSmartTurnFrameCount: Int = -1

    private val preRollRing = PreRollPcmRingBuffer(PRE_ROLL_FRAMES_CAP, FRAME_SAMPLES_20MS)
    private val capturedUtterance = ReusableShortPcmBuffer()
    private var capturedFrameCount = 0
    private var consecutiveSpeechFrames = 0
    private var consecutiveSilenceFrames = 0
    private var tentativeSpeechFramesTotal = 0
    private var smartTurnHoldExtraFrames = 0
    private var streamDoneForEpoch: Long = -1L
    private var externalSystemTtsPendingEpoch: Long = -1L
    private var externalSystemTtsStreamDoneEpoch: Long = -1L
    private var spokenClausesCurrentTurn = StringBuilder()

    @Volatile
    private var speechRate: Float = HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE

    @Volatile
    private var voicePreset: NeuralVoicePreset = NeuralVoicePreset.DEFAULT

    @Volatile
    private var langHint: String = "auto:en"

    @Volatile
    private var mediaFriendlyMicMode: Boolean = false

    @Volatile
    private var activeTtsModelKind: AudioModelKind? = null

    @Volatile
    private var latestPartialTranscript: String = ""

    private val _snapshot = MutableStateFlow(FullDuplexSnapshot())
    val snapshot: StateFlow<FullDuplexSnapshot> = _snapshot.asStateFlow()

    val currentEpoch: Long
        get() = turnEpoch.get()

    fun setQualityMode(mode: TtsVoiceQualityMode) {
        _snapshot.value = _snapshot.value.copy(qualityMode = mode)
    }

    fun setActiveTtsModelKind(kind: AudioModelKind?) {
        activeTtsModelKind = kind
    }

    /** Records an optional 500 ms streaming ASR partial for Smart Turn `#47` / `#18` hold guards. */
    fun updatePartialTranscriptForTurnGuard(partial: String) {
        latestPartialTranscript = partial
    }

    /**
     * Opt-in `AUD-01` Media-Friendly Mic Mode (`VOICE_RECOGNITION` + `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`
     * + pause-mic-during-TTS). Off by default so Full-Duplex Barge-In (`VOICE_COMMUNICATION` +
     * matched `16 kHz` hardware AEC) remains 100% untouched.
     */
    fun setMediaFriendlyMicMode(enabled: Boolean) {
        synchronized(lock) {
            mediaFriendlyMicMode = enabled
            _snapshot.value = _snapshot.value.copy(mediaFriendlyMicMode = enabled)
        }
    }

    fun setSpeechRate(rate: Float) {
        val clamped = HarmonyPreferences.clampSpeechRate(rate)
        speechRate = clamped
        // Native neural TTS backends already time-scale synthesized PCM by `speechRate`, so keep
        // AudioTrack at unity 1.0f to prevent `speed^2` double-scaling and preserve LOW_LATENCY (#204).
        runCatching { playbackSink.setPlaybackSpeed(HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE) }
    }

    fun setVoicePreset(preset: NeuralVoicePreset) {
        voicePreset = preset
    }

    /**
     * Configures the duration-aware bilingual ASR hint (`"auto:ar"` / `"auto:en"` or explicit
     * `"ar"` / `"en"`). Live Full-Duplex Voice strictly keeps `clean` mode (never appending
     * `",verbatim"`) so prompts delivered to `Qwen4` strip filler disfluencies cleanly.
     */
    fun setLanguageHint(hint: String) {
        val trimmed = hint.trim()
        val semiIdx = trimmed.indexOf(';')
        val cleaned = if (semiIdx >= 0) {
            val base = trimmed.substring(0, semiIdx).trim().removeSuffix(",verbatim").ifBlank { "auto:en" }
            "$base${trimmed.substring(semiIdx)}"
        } else {
            trimmed.removeSuffix(",verbatim").ifBlank { "auto:en" }
        }
        langHint = cleaned
    }

    fun startFullDuplex(
        aecActive: Boolean,
        noiseSuppressorActive: Boolean,
        playbackSampleRateHz: Int = playbackSink.activeSampleRateHz,
        isHeadsetRoute: Boolean = false,
    ) {
        synchronized(lock) {
            preRollRing.clear()
            capturedUtterance.clear()
            capturedFrameCount = 0
            consecutiveSpeechFrames = 0
            consecutiveSilenceFrames = 0
            tentativeSpeechFramesTotal = 0
            smartTurnHoldExtraFrames = 0
            resetSmartTurnTrackingLocked()
            streamDoneForEpoch = -1L
            splitter.reset()
            ClauseStreamSplitter.warmUp()
            spokenClausesCurrentTurn.clear()
            drainPendingTtsQueueLocked()
            ensureTtsWorkerLocked()
            ensureSmartTurnWorkerLocked()
            // Native neural TTS already time-scales synthesized PCM by `speechRate`; keep AudioTrack at 1.0f (#204).
            runCatching { playbackSink.setPlaybackSpeed(HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE) }
            withVadHandle { h -> backend.vadReset(h) }
            _snapshot.value = _snapshot.value.copy(
                state = FullDuplexState.LISTENING,
                epoch = turnEpoch.get(),
                aecActive = aecActive,
                noiseSuppressorActive = noiseSuppressorActive,
                playbackSampleRateHz = playbackSampleRateHz,
                isHeadsetRoute = isHeadsetRoute,
                vadProbability = 0f,
                usingFullDuplex = true,
                permissionDeclinedFallback = false,
            )
        }
    }

    /**
     * Zero-friction fallback when user declines `RECORD_AUDIO`: transitions cleanly to
     * `FALLBACK_HALF_DUPLEX` so `LiveVoiceDialog` uses zero-permission `RecognizerIntent` + SAF.
     */
    fun markPermissionDeclined() {
        synchronized(lock) {
            turnEpoch.incrementAndGet()
            streamDoneForEpoch = -1L
            externalSystemTtsPendingEpoch = -1L
            externalSystemTtsStreamDoneEpoch = -1L
            drainPendingTtsQueueLocked()
            resetSmartTurnTrackingLocked()
            playbackSink.flushImmediately()
            preRollRing.clear()
            capturedUtterance.clear()
            capturedFrameCount = 0
            splitter.reset()
            _snapshot.value = _snapshot.value.copy(
                state = FullDuplexState.FALLBACK_HALF_DUPLEX,
                aecActive = false,
                noiseSuppressorActive = false,
                vadProbability = 0f,
                usingFullDuplex = false,
                permissionDeclinedFallback = true,
            )
        }
        abortNativeTtsSafe()
    }

    /**
     * Graceful recovery when `AudioRecord.read()` returns a fatal negative error code mid-session
     * (e.g., `ERROR_DEAD_OBJECT`, audio HAL reset, or mic preemption by an incoming call).
     * Exits `FullDuplexState.LISTENING`/`USER_SPEAKING` cleanly into `FALLBACK_HALF_DUPLEX` and
     * increments `captureErrorNonce` so `LiveVoiceDialog` notifies the user instead of hanging in
     * a zombie `Full-Duplex Barge-In` UI state.
     */
    fun handleCaptureFailure(errorCode: Int) {
        var transitioned = false
        synchronized(lock) {
            if (_snapshot.value.usingFullDuplex || _snapshot.value.state != FullDuplexState.FALLBACK_HALF_DUPLEX) {
                turnEpoch.incrementAndGet()
                streamDoneForEpoch = -1L
                drainPendingTtsQueueLocked()
                resetSmartTurnTrackingLocked()
                playbackSink.flushImmediately()
                preRollRing.clear()
                capturedUtterance.clear()
                capturedFrameCount = 0
                splitter.reset()
                _snapshot.value = _snapshot.value.copy(
                    state = FullDuplexState.FALLBACK_HALF_DUPLEX,
                    aecActive = false,
                    noiseSuppressorActive = false,
                    vadProbability = 0f,
                    usingFullDuplex = false,
                    permissionDeclinedFallback = true,
                    lastCaptureErrorCode = errorCode,
                    captureErrorNonce = _snapshot.value.captureErrorNonce + 1,
                )
                transitioned = true
            }
        }
        if (transitioned) {
            abortNativeTtsSafe()
        }
    }

    fun beginAssistantTurn(): Long = synchronized(lock) {
        val ep = turnEpoch.incrementAndGet()
        streamDoneForEpoch = -1L
        drainPendingTtsQueueLocked()
        ensureTtsWorkerLocked()
        splitter.reset()
        spokenClausesCurrentTurn.clear()
        consecutiveSpeechFrames = 0
        consecutiveSilenceFrames = 0
        tentativeSpeechFramesTotal = 0
        smartTurnHoldExtraFrames = 0
        resetSmartTurnTrackingLocked()
        _snapshot.value = _snapshot.value.copy(
            state = FullDuplexState.THINKING_AND_SPEAKING,
            epoch = ep,
        )
        ep
    }

    /**
     * Explicit user orb tap override ("Tap to Send / Interrupt"):
     * - While assistant is speaking (`THINKING_AND_SPEAKING` / `TENTATIVE_BARGE_IN`): immediately
     *   commits barge-in, flushes playback, and listens.
     * - While user is speaking (`USER_SPEAKING`): immediately endpoints and transcribes captured PCM.
     */
    fun triggerManualInterruptOrSend() {
        var bargeInPayload: Pair<Long, String>? = null
        var utteranceToTranscribe: Pair<Long, ShortArray>? = null

        synchronized(lock) {
            when (_snapshot.value.state) {
                FullDuplexState.THINKING_AND_SPEAKING,
                FullDuplexState.TENTATIVE_BARGE_IN,
                -> {
                    val newEpoch = turnEpoch.incrementAndGet()
                    streamDoneForEpoch = -1L
                    val interrupted = buildInterruptedContextMarker(spokenClausesCurrentTurn.toString())
                    drainPendingTtsQueueLocked()
                    splitter.reset()
                    spokenClausesCurrentTurn.clear()
                    capturedUtterance.clear()
                    capturedFrameCount = 0
                    consecutiveSpeechFrames = 0
                    consecutiveSilenceFrames = 0
                    tentativeSpeechFramesTotal = 0
                    resetSmartTurnTrackingLocked()
                    playbackSink.flushImmediately()
                    withVadHandle { h -> backend.vadReset(h) }
                    _snapshot.value = _snapshot.value.copy(
                        state = FullDuplexState.LISTENING,
                        epoch = newEpoch,
                        lastInterruptedContext = interrupted,
                    )
                    bargeInPayload = newEpoch to interrupted
                }

                FullDuplexState.USER_SPEAKING -> {
                    if (capturedUtterance.isNotEmpty) {
                        val merged = capturedUtterance.copyExactToNewArray()
                        capturedUtterance.clear()
                        capturedFrameCount = 0
                        preRollRing.clear()
                        consecutiveSpeechFrames = 0
                        consecutiveSilenceFrames = 0
                        resetSmartTurnTrackingLocked()
                        val ep = turnEpoch.incrementAndGet()
                        withVadHandle { h -> backend.vadReset(h) }
                        _snapshot.value = _snapshot.value.copy(
                            state = FullDuplexState.TRANSCRIBING,
                            epoch = ep,
                        )
                        utteranceToTranscribe = ep to merged
                    }
                }

                else -> Unit
            }
        }

        bargeInPayload?.let { (newEp, interrupted) ->
            abortNativeTtsSafe()
            callbacks.onBargeIn(newEp, interrupted)
        }
        utteranceToTranscribe?.let { (ep, mergedPcm) ->
            dispatchTranscription(ep, mergedPcm, CAPTURE_SAMPLE_RATE)
        }
    }

    /**
     * Feeds a single foreground 20 ms (`320`-sample @ 16 kHz) PCM16 microphone frame through VAD,
     * driving the Two-Stage Reversible Floor Controller and adaptive utterance endpointing.
     */
    fun processMicFrame(pcm16: ShortArray, sampleRate: Int = CAPTURE_SAMPLE_RATE) {
        if (pcm16.isEmpty()) return
        val prob = withVadHandle { h -> backend.vadStep(h, pcm16, sampleRate) }.coerceIn(0f, 1f)

        var bargeInPayload: Pair<Long, String>? = null
        var utteranceToTranscribe: Pair<Long, ShortArray>? = null
        var drainedToListeningEpoch: Long? = null
        var smartTurnCandidate: SmartTurnRequest? = null

        synchronized(lock) {
            val curState = _snapshot.value.state
            if (curState == FullDuplexState.IDLE || curState == FullDuplexState.FALLBACK_HALF_DUPLEX) {
                return
            }

            // Keep rolling pre-roll buffer in preallocated ring slots (zero per-frame heap allocation)
            preRollRing.push(pcm16)

            when (curState) {
                FullDuplexState.THINKING_AND_SPEAKING -> {
                    if (mediaFriendlyMicMode) {
                        // AUD-01 Media-Friendly Mic Mode: pause mic VAD during TTS playback to prevent
                        // echo loops when bypassing VOICE_COMMUNICATION / HW AEC (manual orb interrupt still active!).
                        consecutiveSpeechFrames = 0
                        consecutiveSilenceFrames = 0
                        tentativeSpeechFramesTotal = 0
                        _snapshot.value = _snapshot.value.copy(vadProbability = 0f)
                        return
                    }
                    val isSpeechEchoGuarded = prob >= speakingVadThreshold
                    if (isSpeechEchoGuarded) {
                        consecutiveSpeechFrames++
                        if (consecutiveSpeechFrames >= tentativeBargeInFrames) {
                            // Stage 1: TENTATIVE_BARGE_IN -> < 20 ms soft pause WITHOUT aborting Qwen4 or flushing TTS!
                            tentativeSpeechFramesTotal = consecutiveSpeechFrames
                            consecutiveSilenceFrames = 0
                            playbackSink.pauseSoft()
                            _snapshot.value = _snapshot.value.copy(
                                state = FullDuplexState.TENTATIVE_BARGE_IN,
                                vadProbability = prob,
                            )
                        } else {
                            _snapshot.value = _snapshot.value.copy(vadProbability = prob)
                        }
                    } else {
                        consecutiveSpeechFrames = 0
                        _snapshot.value = _snapshot.value.copy(vadProbability = prob)
                    }
                }

                FullDuplexState.TENTATIVE_BARGE_IN -> {
                    val isSpeechEchoGuarded = prob >= speakingVadThreshold
                    if (isSpeechEchoGuarded) {
                        tentativeSpeechFramesTotal++
                        consecutiveSilenceFrames = 0
                        if (tentativeSpeechFramesTotal >= commitBargeInFrames) {
                            // Stage 2: COMMITTED_BARGE_IN -> flush AudioTrack, bump epoch, abort Qwen4 & native TTS, capture utterance!
                            val newEpoch = turnEpoch.incrementAndGet()
                            streamDoneForEpoch = -1L
                            externalSystemTtsPendingEpoch = -1L
                            externalSystemTtsStreamDoneEpoch = -1L
                            val interrupted = buildInterruptedContextMarker(spokenClausesCurrentTurn.toString())
                            drainPendingTtsQueueLocked()
                            splitter.reset()
                            spokenClausesCurrentTurn.clear()
                            capturedUtterance.clear()
                            preRollRing.copyInto(capturedUtterance)
                            capturedFrameCount = preRollRing.frameCount
                            consecutiveSilenceFrames = 0
                            tentativeSpeechFramesTotal = 0
                            smartTurnHoldExtraFrames = 0
                            resetSmartTurnTrackingLocked()
                            playbackSink.flushImmediately()
                            _snapshot.value = _snapshot.value.copy(
                                state = FullDuplexState.USER_SPEAKING,
                                epoch = newEpoch,
                                vadProbability = prob,
                                lastInterruptedContext = interrupted,
                            )
                            bargeInPayload = newEpoch to interrupted
                        } else {
                            _snapshot.value = _snapshot.value.copy(vadProbability = prob)
                        }
                    } else {
                        consecutiveSilenceFrames++
                        if (consecutiveSilenceFrames >= tentativeResumeSilenceFrames) {
                            // Cough / click / backchannel dropped before commit -> smoothly resume AudioTrack,
                            // or transition directly to LISTENING if StreamDone already fired for this epoch!
                            consecutiveSpeechFrames = 0
                            consecutiveSilenceFrames = 0
                            tentativeSpeechFramesTotal = 0
                            val curEp = turnEpoch.get()
                            playbackSink.resumeSoft()
                            val nextState = if (streamDoneForEpoch == curEp) {
                                drainedToListeningEpoch = curEp
                                FullDuplexState.LISTENING
                            } else {
                                FullDuplexState.THINKING_AND_SPEAKING
                            }
                            _snapshot.value = _snapshot.value.copy(
                                state = nextState,
                                vadProbability = prob,
                            )
                        } else {
                            _snapshot.value = _snapshot.value.copy(vadProbability = prob)
                        }
                    }
                }

                FullDuplexState.LISTENING -> {
                    val isSpeech = prob >= listeningVadThreshold
                    if (isSpeech) {
                        consecutiveSpeechFrames++
                        if (consecutiveSpeechFrames >= speechStartFrames) {
                            capturedUtterance.clear()
                            preRollRing.copyInto(capturedUtterance)
                            capturedFrameCount = preRollRing.frameCount
                            consecutiveSilenceFrames = 0
                            smartTurnHoldExtraFrames = 0
                            resetSmartTurnTrackingLocked()
                            _snapshot.value = _snapshot.value.copy(
                                state = FullDuplexState.USER_SPEAKING,
                                vadProbability = prob,
                            )
                        } else {
                            _snapshot.value = _snapshot.value.copy(vadProbability = prob)
                        }
                    } else {
                        consecutiveSpeechFrames = 0
                        _snapshot.value = _snapshot.value.copy(vadProbability = prob)
                    }
                }

                FullDuplexState.USER_SPEAKING -> {
                    val isSpeech = prob >= listeningVadThreshold
                    capturedUtterance.append(pcm16)
                    capturedFrameCount++
                    if (isSpeech) {
                        consecutiveSilenceFrames = 0
                        smartTurnHoldExtraFrames = 0
                    } else {
                        consecutiveSilenceFrames++
                    }
                    // Adaptive endpointing + optional V8 Smart Turn v3 semantic EoT check (scored off-lock via refcounted borrow)
                    val activeSpeechFrames = (capturedFrameCount - consecutiveSilenceFrames).coerceAtLeast(0)
                    val baseRequiredSilence = if (activeSpeechFrames < briefSpeechThresholdFrames) {
                        briefSpeechSilenceEndpointFrames
                    } else {
                        normalSilenceEndpointFrames
                    }
                    val requiredSilence = minOf(maxUtteranceFrames, baseRequiredSilence + smartTurnHoldExtraFrames)
                    val shouldEndpointNow = consecutiveSilenceFrames >= requiredSilence ||
                        SmartTurnAppGuards.shouldForceCommitOnLongSilence(consecutiveSilenceFrames) ||
                        capturedFrameCount >= maxUtteranceFrames
                    if (shouldEndpointNow) {
                        val merged = capturedUtterance.copyExactToNewArray()
                        capturedUtterance.clear()
                        capturedFrameCount = 0
                        preRollRing.clear()
                        consecutiveSpeechFrames = 0
                        consecutiveSilenceFrames = 0
                        smartTurnHoldExtraFrames = 0
                        resetSmartTurnTrackingLocked()
                        val ep = turnEpoch.incrementAndGet()
                        withVadHandle { h -> backend.vadReset(h) }
                        _snapshot.value = _snapshot.value.copy(
                            state = FullDuplexState.TRANSCRIBING,
                            epoch = ep,
                            vadProbability = prob,
                        )
                        utteranceToTranscribe = ep to merged
                    } else {
                        if (consecutiveSilenceFrames >= SMART_TURN_MIN_SILENCE_FRAMES &&
                            consecutiveSilenceFrames % SMART_TURN_EVAL_STRIDE_FRAMES == 0 &&
                            activeSpeechFrames >= speechStartFrames
                        ) {
                            val frameCount = capturedFrameCount
                            if (activeSmartTurnTurnGen != lastSubmittedSmartTurnGen ||
                                frameCount > lastSubmittedSmartTurnFrameCount
                            ) {
                                lastSubmittedSmartTurnGen = activeSmartTurnTurnGen
                                lastSubmittedSmartTurnFrameCount = frameCount
                                ensureSmartTurnWorkerLocked()
                                // O(1) metadata-only handoff (zero PCM/array copy on `harmony-fd-mic`);
                                // the background worker slices only the trailing 8 s window Smart Turn inspects.
                                smartTurnCandidate = SmartTurnRequest(
                                    turnGen = activeSmartTurnTurnGen,
                                    epoch = turnEpoch.get(),
                                    utteranceFrameCount = frameCount,
                                    sampleRate = sampleRate,
                                )
                            } else {
                                smartTurnSkippedRedundantCount.incrementAndGet()
                            }
                        }
                        _snapshot.value = _snapshot.value.copy(vadProbability = prob)
                    }
                }

                FullDuplexState.TRANSCRIBING,
                FullDuplexState.IDLE,
                FullDuplexState.FALLBACK_HALF_DUPLEX,
                -> {
                    _snapshot.value = _snapshot.value.copy(vadProbability = prob)
                }
            }
        }

        drainedToListeningEpoch?.let { ep ->
            callbacks.onAssistantPlaybackDrained(ep)
        }

        bargeInPayload?.let { (newEp, interrupted) ->
            abortNativeTtsSafe()
            callbacks.onBargeIn(newEp, interrupted)
        }

        // [P0-3] Lock-free conflated handoff to single-flight background Smart Turn v3.2 worker
        // (zero Smart Turn inference or full-utterance PCM copy on `harmony-fd-mic`!).
        smartTurnCandidate?.let { req ->
            submitSmartTurnSnapshot(req)
        }

        utteranceToTranscribe?.let { (ep, mergedPcm) ->
            dispatchTranscription(ep, mergedPcm, sampleRate)
        }
    }

    private fun dispatchTranscription(
        ep: Long,
        mergedPcm: ShortArray,
        sampleRate: Int,
    ) {
        val runTranscribe: () -> Unit = {
            if (turnEpoch.get() == ep) {
                val partialCb = com.harmony.qwen4.service.AsrPartialCallback { partialText, isFinal ->
                    if (turnEpoch.get() != ep) {
                        false
                    } else {
                        if (!isFinal && partialText.isNotBlank()) {
                            runCatching { callbacks.onPartialUserTranscript(ep, partialText.trim()) }
                        }
                        true
                    }
                }
                val rawJson = withAsrHandle { handle ->
                    backend.transcribePcm16Streaming(
                        handle = handle,
                        pcm16 = mergedPcm,
                        sampleRate = sampleRate,
                        langHint = langHint,
                        partialIntervalMs = AsrHotwordPolicy.DEFAULT_PARTIAL_INTERVAL_MS,
                        callback = partialCb,
                    )
                }
                val parsed = HarmonyAudioNative.parseTranscriptionJson(rawJson)
                if (turnEpoch.get() == ep) {
                    if (parsed.ok && parsed.text.isNotBlank()) {
                        val resolvedLang = parsed.language.ifBlank { langHint }
                        val normalizedText = OfflineAudioOrchestrator.normalizeArabicAsrTranscript(
                            text = parsed.text,
                            languageHint = resolvedLang,
                        )
                        callbacks.onUtteranceTranscribed(ep, normalizedText, resolvedLang)
                    } else {
                        synchronized(lock) {
                            if (turnEpoch.get() == ep && _snapshot.value.state == FullDuplexState.TRANSCRIBING) {
                                _snapshot.value = _snapshot.value.copy(state = FullDuplexState.LISTENING)
                            }
                        }
                    }
                }
            }
        }
        val exec = asrExecutor
        if (exec != null) {
            exec(runTranscribe)
        } else {
            runTranscribe()
        }
    }

    /**
     * Strictly non-blocking (`O(1)` clause split + bounded channel enqueue): safe to call directly
     * from `viewModelScope` (`Dispatchers.Main`) with zero main-thread TTS synthesis stalls (`GAP-A01`).
     */
    fun onAssistantTokenDelta(epoch: Long, delta: String) {
        if (epoch != turnEpoch.get() || delta.isEmpty()) return
        synchronized(lock) {
            if (epoch != turnEpoch.get()) return
            val clauses = splitter.pushDelta(delta)
            if (clauses.isEmpty()) return
            ensureTtsWorkerLocked()
            for (clause in clauses) {
                if (epoch != turnEpoch.get()) break
                if (clause.isNotBlank()) {
                    enqueueTtsItemLocked(TtsQueueItem.SpeakClause(epoch, clause))
                }
            }
        }
    }

    /**
     * Strictly non-blocking (`O(1)` flush + end-of-stream marker enqueue): the off-main TTS worker
     * finishes speaking any queued tail clauses before returning [FullDuplexState.LISTENING].
     */
    fun onAssistantStreamDone(epoch: Long) {
        if (epoch != turnEpoch.get()) return
        synchronized(lock) {
            if (epoch != turnEpoch.get()) return
            val tailClauses = splitter.flush()
            ensureTtsWorkerLocked()
            for (clause in tailClauses) {
                if (epoch != turnEpoch.get()) return
                if (clause.isNotBlank()) {
                    enqueueTtsItemLocked(TtsQueueItem.SpeakClause(epoch, clause))
                }
            }
            enqueueTtsItemLocked(TtsQueueItem.StreamDone(epoch))
        }
    }

    /**
     * Signals that Android native `TextToSpeech` finished speaking all fallback clauses for
     * [epoch], allowing [FullDuplexState.THINKING_AND_SPEAKING] to safely reopen [FullDuplexState.LISTENING]
     * without capturing speaker echo.
     */
    fun onExternalSystemTtsDrained(epoch: Long) {
        var drainedToListening = false
        synchronized(lock) {
            if (externalSystemTtsPendingEpoch == epoch) {
                externalSystemTtsPendingEpoch = -1L
            }
            if (epoch == turnEpoch.get() && externalSystemTtsStreamDoneEpoch == epoch) {
                externalSystemTtsStreamDoneEpoch = -1L
                streamDoneForEpoch = epoch
                if (_snapshot.value.state == FullDuplexState.THINKING_AND_SPEAKING) {
                    _snapshot.value = _snapshot.value.copy(state = FullDuplexState.LISTENING)
                    drainedToListening = true
                }
            }
        }
        if (drainedToListening) {
            callbacks.onAssistantPlaybackDrained(epoch)
        }
    }

    /**
     * Immediately interrupts any queued or in-flight neural TTS synthesis (`<= 20 ms` stop via
     * [HarmonyAudioBackend.abortTts]), drains pending clauses, bumps epoch, and flushes playback.
     */
    fun interruptPlayback() {
        synchronized(lock) {
            turnEpoch.incrementAndGet()
            streamDoneForEpoch = -1L
            externalSystemTtsPendingEpoch = -1L
            externalSystemTtsStreamDoneEpoch = -1L
            drainPendingTtsQueueLocked()
            resetSmartTurnTrackingLocked()
            splitter.reset()
            playbackSink.flushImmediately()
        }
        abortNativeTtsSafe()
    }

    fun stop() {
        var scopeToCancel: CoroutineScope? = null
        var smartTurnScopeToCancel: CoroutineScope? = null
        synchronized(lock) {
            turnEpoch.incrementAndGet()
            streamDoneForEpoch = -1L
            drainPendingTtsQueueLocked()
            resetSmartTurnTrackingLocked()
            playbackSink.flushImmediately()
            preRollRing.clear()
            capturedUtterance.release()
            capturedFrameCount = 0
            splitter.reset()
            spokenClausesCurrentTurn.clear()
            consecutiveSpeechFrames = 0
            consecutiveSilenceFrames = 0
            tentativeSpeechFramesTotal = 0
            smartTurnHoldExtraFrames = 0
            withVadHandle { h -> backend.vadReset(h) }
            scopeToCancel = ttsWorkerScope
            ttsWorkerScope = null
            ttsWorkerJob = null
            smartTurnScopeToCancel = smartTurnWorkerScope
            smartTurnWorkerScope = null
            smartTurnWorkerJob = null
            _snapshot.value = _snapshot.value.copy(
                state = FullDuplexState.IDLE,
                epoch = turnEpoch.get(),
                aecActive = false,
                noiseSuppressorActive = false,
                vadProbability = 0f,
                usingFullDuplex = false,
            )
        }
        abortNativeTtsSafe()
        scopeToCancel?.cancel()
        smartTurnScopeToCancel?.cancel()
    }

    /**
     * Deterministic pure-JVM test helper waiting until all queued off-main TTS items finish
     * draining (returns `true` if idle before [timeoutMs]).
     */
    internal fun awaitPendingTtsIdle(timeoutMs: Long = 2_000L): Boolean {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
        while (pendingTtsItems.get() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(2L)
        }
        return pendingTtsItems.get() <= 0
    }

    /**
     * Deterministic pure-JVM test helper waiting until the single-flight Smart Turn v3.2 worker
     * finishes any in-flight or conflated prediction (returns `true` if idle before [timeoutMs]).
     */
    internal fun awaitPendingSmartTurnIdle(timeoutMs: Long = 2_000L): Boolean {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
        while ((smartTurnBusy.get() || latestSmartTurnRequest.get() != null) && System.nanoTime() < deadline) {
            Thread.sleep(2L)
        }
        return !smartTurnBusy.get() && latestSmartTurnRequest.get() == null
    }

    internal val skippedRedundantSmartTurnCount: Int
        get() = smartTurnSkippedRedundantCount.get()

    /**
     * Attempts to request a Smart Turn evaluation on the current captured utterance without adding
     * any new mic frames; returns `false` and increments [skippedRedundantSmartTurnCount] when the
     * audio snapshot has not advanced since the last submission/inference.
     */
    internal fun requestSmartTurnEvalIfAdvanced(sampleRate: Int = CAPTURE_SAMPLE_RATE): Boolean {
        val req: SmartTurnRequest? = synchronized(lock) {
            if (_snapshot.value.state != FullDuplexState.USER_SPEAKING || capturedUtterance.isEmpty) {
                return false
            }
            val frameCount = capturedFrameCount
            if (activeSmartTurnTurnGen == lastSubmittedSmartTurnGen &&
                frameCount <= lastSubmittedSmartTurnFrameCount
            ) {
                smartTurnSkippedRedundantCount.incrementAndGet()
                return false
            }
            lastSubmittedSmartTurnGen = activeSmartTurnTurnGen
            lastSubmittedSmartTurnFrameCount = frameCount
            ensureSmartTurnWorkerLocked()
            SmartTurnRequest(
                turnGen = activeSmartTurnTurnGen,
                epoch = turnEpoch.get(),
                utteranceFrameCount = frameCount,
                sampleRate = sampleRate,
            )
        }
        if (req == null) return false
        submitSmartTurnSnapshot(req)
        return true
    }

    private fun resetSmartTurnTrackingLocked() {
        activeSmartTurnTurnGen++
        lastSubmittedSmartTurnGen = -1L
        lastSubmittedSmartTurnFrameCount = -1
        latestSmartTurnRequest.set(null)
        while (smartTurnSignal.tryReceive().isSuccess) {
            // Drain stale wake signal cleanly
        }
    }

    private fun submitSmartTurnSnapshot(req: SmartTurnRequest) {
        latestSmartTurnRequest.set(req)
        smartTurnSignal.trySend(Unit)
    }

    private fun ensureSmartTurnWorkerLocked() {
        if (smartTurnWorkerJob?.isActive == true) return
        val scope = CoroutineScope(SupervisorJob() + smartTurnDispatcher)
        smartTurnWorkerScope = scope
        smartTurnWorkerJob = scope.launch {
            var lastScoredTurnGen = Long.MIN_VALUE
            var lastScoredFrameCount = -1
            for (signal in smartTurnSignal) {
                @Suppress("UNUSED_EXPRESSION")
                signal
                smartTurnBusy.set(true)
                try {
                    while (true) {
                        val req = latestSmartTurnRequest.getAndSet(null) ?: break
                        if (req.epoch != turnEpoch.get()) continue
                        // Smart Turn v3.2 #48 guard: strict 16 kHz only
                        if (!SmartTurnAppGuards.isValidSampleRate(req.sampleRate)) continue
                        if (req.turnGen == lastScoredTurnGen && req.utteranceFrameCount <= lastScoredFrameCount) {
                            smartTurnSkippedRedundantCount.incrementAndGet()
                            continue
                        }
                        val maxTailSamples = (req.sampleRate.toLong() * SMART_TURN_MAX_WINDOW_SEC.toLong())
                            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        var snapFrameCount = req.utteranceFrameCount
                        val rawPcmSnapshot = synchronized(lock) {
                            if (req.epoch != turnEpoch.get() ||
                                req.turnGen != activeSmartTurnTurnGen ||
                                _snapshot.value.state != FullDuplexState.USER_SPEAKING ||
                                capturedUtterance.isEmpty
                            ) {
                                null
                            } else {
                                snapFrameCount = maxOf(req.utteranceFrameCount, capturedFrameCount)
                                capturedUtterance.copyTailSamples(maxTailSamples)
                            }
                        } ?: continue
                        // Smart Turn v3.2 #12 guard: trim excess trailing silence beyond 500 ms before scoring
                        val pcmSnapshot = SmartTurnAppGuards.trimExcessTrailingSilence(rawPcmSnapshot, req.sampleRate)
                        var usedSmartTurn = false
                        val predicted = withSmartTurnHandle { stHandle ->
                            if (stHandle != 0L) {
                                usedSmartTurn = true
                                runCatching {
                                    backend.smartTurnPredict(stHandle, pcmSnapshot, req.sampleRate, smartTurnThreshold)
                                }.getOrDefault(-1f)
                            } else {
                                -1f
                            }
                        }
                        lastScoredTurnGen = req.turnGen
                        lastScoredFrameCount = snapFrameCount
                        if (usedSmartTurn) {
                            applySmartTurnPrediction(req.epoch, req.sampleRate, predicted)
                        }
                    }
                } finally {
                    smartTurnBusy.set(false)
                }
            }
        }
    }

    private fun applySmartTurnPrediction(
        candidateEpoch: Long,
        sampleRate: Int,
        predicted: Float,
    ) {
        var utteranceToTranscribe: Pair<Long, ShortArray>? = null
        synchronized(lock) {
            if (turnEpoch.get() == candidateEpoch && _snapshot.value.state == FullDuplexState.USER_SPEAKING) {
                val validProb = predicted in 0f..1f
                val nextProb = if (validProb) predicted else _snapshot.value.lastSmartTurnProb
                // Smart Turn v3.2 #47/#18 guards: hold turn if partial indicates mid-number or short filler
                val holdForIncomplete = SmartTurnAppGuards.shouldHoldForIncompleteTranscript(latestPartialTranscript)
                if (validProb && !holdForIncomplete && predicted >= smartTurnThreshold && capturedUtterance.isNotEmpty) {
                    val merged = capturedUtterance.copyExactToNewArray()
                    capturedUtterance.clear()
                    capturedFrameCount = 0
                    preRollRing.clear()
                    consecutiveSpeechFrames = 0
                    consecutiveSilenceFrames = 0
                    smartTurnHoldExtraFrames = 0
                    latestPartialTranscript = ""
                    resetSmartTurnTrackingLocked()
                    val ep = turnEpoch.incrementAndGet()
                    withVadHandle { h -> backend.vadReset(h) }
                    _snapshot.value = _snapshot.value.copy(
                        state = FullDuplexState.TRANSCRIBING,
                        epoch = ep,
                        smartTurnActive = true,
                        lastSmartTurnProb = nextProb,
                    )
                    utteranceToTranscribe = ep to merged
                } else {
                    // User is mid-thought (prob < threshold) -> extend silence patience so we do not cut them off!
                    if (validProb) {
                        smartTurnHoldExtraFrames = SMART_TURN_HOLD_EXTRA_FRAMES
                    }
                    _snapshot.value = _snapshot.value.copy(
                        smartTurnActive = true,
                        lastSmartTurnProb = nextProb,
                    )
                }
            }
        }
        utteranceToTranscribe?.let { (ep, mergedPcm) ->
            dispatchTranscription(ep, mergedPcm, sampleRate)
        }
    }

    private fun ensureTtsWorkerLocked() {
        if (ttsWorkerJob?.isActive == true) return
        val scope = CoroutineScope(SupervisorJob() + ttsDispatcher)
        ttsWorkerScope = scope
        ttsWorkerJob = scope.launch {
            for (item in ttsQueue) {
                try {
                    when (item) {
                        is TtsQueueItem.SpeakClause -> {
                            if (item.epoch == turnEpoch.get()) {
                                synthesizeAndPlayClause(item.epoch, item.text)
                            }
                        }
                        is TtsQueueItem.StreamDone -> {
                            // Wait for hardware AudioTrack buffer to finish draining before reopening
                            // LISTENING VAD (prevents echo re-capture and mid-sentence tail cutoff).
                            if (item.epoch == turnEpoch.get()) {
                                runCatching {
                                    playbackSink.awaitDrain(item.epoch) { item.epoch != turnEpoch.get() }
                                }
                            }
                            var drainedToListening = false
                            var notifySystemTtsStreamDone = false
                            synchronized(lock) {
                                if (item.epoch == turnEpoch.get()) {
                                    if (deferListeningOnSystemTtsFallback &&
                                        externalSystemTtsPendingEpoch == item.epoch
                                    ) {
                                        externalSystemTtsStreamDoneEpoch = item.epoch
                                        notifySystemTtsStreamDone = true
                                    } else {
                                        streamDoneForEpoch = item.epoch
                                        if (_snapshot.value.state == FullDuplexState.THINKING_AND_SPEAKING) {
                                            _snapshot.value = _snapshot.value.copy(state = FullDuplexState.LISTENING)
                                            drainedToListening = true
                                        }
                                    }
                                }
                            }
                            if (notifySystemTtsStreamDone) {
                                callbacks.onFallbackSystemTtsStreamDone(item.epoch)
                            } else if (drainedToListening) {
                                callbacks.onAssistantPlaybackDrained(item.epoch)
                            }
                        }
                    }
                } finally {
                    pendingTtsItems.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                }
            }
        }
    }

    private fun enqueueTtsItemLocked(item: TtsQueueItem) {
        pendingTtsItems.incrementAndGet()
        if (!ttsQueue.trySend(item).isSuccess) {
            // Bounded backpressure: evict oldest queued item so Main thread NEVER blocks
            val evicted = ttsQueue.tryReceive().isSuccess
            if (evicted) {
                pendingTtsItems.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
            }
            if (!ttsQueue.trySend(item).isSuccess) {
                pendingTtsItems.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
            }
        }
    }

    private fun drainPendingTtsQueueLocked() {
        while (ttsQueue.tryReceive().isSuccess) {
            pendingTtsItems.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        }
    }

    private fun <T> withVadHandle(block: (Long) -> T): T {
        val lease = audioHandleLease
        return if (lease != null) lease.withVadHandle(block) else block(0L)
    }

    private fun <T> withSmartTurnHandle(block: (Long) -> T): T {
        val lease = audioHandleLease
        return if (lease != null) lease.withSmartTurnHandle(block) else block(runCatching { smartTurnHandleProvider() }.getOrDefault(0L))
    }

    private fun <T> withAsrHandle(block: (Long) -> T): T {
        val lease = audioHandleLease
        return if (lease != null) lease.withAsrHandle(block) else block(audioEngineHandleProvider())
    }

    private fun <T> withTtsHandle(block: (Long) -> T): T {
        val lease = audioHandleLease
        return if (lease != null) lease.withTtsHandle(block) else block(audioEngineHandleProvider())
    }

    private fun abortNativeTtsSafe() {
        val lease = audioHandleLease
        if (lease != null) {
            lease.abortActiveTtsSafe()
        } else {
            val handle = audioEngineHandleProvider()
            if (handle != 0L) {
                runCatching { backend.abortTts(handle) }
            }
        }
    }

    private fun synthesizeAndPlayClause(epoch: Long, clause: String) {
        if (epoch != turnEpoch.get() || clause.isBlank()) return
        // 100% Sacred Quran TTS Bypass: NEVER voice Sacred Quran via synthetic TTS!
        val quranSafeClause = OfflineTtsController.filterSacredQuranForSpeech(clause)
        if (quranSafeClause.isBlank() || !OfflineTtsController.hasSpokenText(quranSafeClause)) return
        val mode = _snapshot.value.qualityMode
        val effectiveClause = runCatching { arabicPreDiacritizer(quranSafeClause) }.getOrDefault(quranSafeClause)
        val effectiveSteps = OfflineAudioOrchestrator.resolveEffectiveTtsSteps(
            ttsKind = activeTtsModelKind,
            legacyQualityMode = mode,
        )
        val effectiveMidpoint = mode.useMidpoint
        val ttsLangHint = OfflineAudioOrchestrator.buildTtsLangHint(
            text = effectiveClause,
            isArabicUi = langHint == "ar" || langHint.startsWith("auto:ar"),
            voicePreset = voicePreset,
        )
        val targetRate = playbackSink.activeSampleRateHz
        var emittedAnyChunk = false
        var abortedByBargeIn = false
        val streamRc = if (backend.isAvailable) {
            withTtsHandle { handle ->
                if (handle != 0L) {
                    backend.synthesizePcm16Streaming(
                        handle = handle,
                        text = effectiveClause,
                        langHint = ttsLangHint,
                        speed = speechRate,
                        odeSteps = effectiveSteps,
                        useMidpoint = effectiveMidpoint,
                        outSampleRate = targetRate,
                        callback = PcmChunkCallback { chunk, _, _ ->
                            // <= 20 ms barge-in stop latency: return false immediately on epoch bump or non-speaking state!
                            if (epoch != turnEpoch.get()) {
                                abortedByBargeIn = true
                                return@PcmChunkCallback false
                            }
                            val curState = _snapshot.value.state
                            if (curState == FullDuplexState.IDLE ||
                                curState == FullDuplexState.USER_SPEAKING ||
                                curState == FullDuplexState.FALLBACK_HALF_DUPLEX
                            ) {
                                abortedByBargeIn = true
                                return@PcmChunkCallback false
                            }
                            if (chunk.isNotEmpty()) {
                                val written = playbackSink.writePcm16(epoch, chunk)
                                if (written) emittedAnyChunk = true
                            }
                            val stillActive = epoch == turnEpoch.get()
                            if (!stillActive) abortedByBargeIn = true
                            stillActive
                        },
                    )
                } else {
                    HarmonyAudioNative.RC_NOT_LOADED
                }
            }
        } else {
            HarmonyAudioNative.RC_NOT_LOADED
        }
        if (epoch != turnEpoch.get() || abortedByBargeIn) return
        if (streamRc == HarmonyAudioNative.RC_OK && emittedAnyChunk) {
            synchronized(lock) {
                if (epoch == turnEpoch.get()) {
                    if (spokenClausesCurrentTurn.isNotEmpty()) spokenClausesCurrentTurn.append(' ')
                    spokenClausesCurrentTurn.append(quranSafeClause)
                }
            }
        } else {
            synchronized(lock) {
                if (epoch == turnEpoch.get()) {
                    if (spokenClausesCurrentTurn.isNotEmpty()) spokenClausesCurrentTurn.append(' ')
                    spokenClausesCurrentTurn.append(quranSafeClause)
                    if (deferListeningOnSystemTtsFallback) {
                        externalSystemTtsPendingEpoch = epoch
                    }
                }
            }
            callbacks.onFallbackToSystemTts(epoch, effectiveClause)
        }
    }

    companion object {
        const val CAPTURE_SAMPLE_RATE: Int = 16_000
        const val AEC_MATCHED_SAMPLE_RATE: Int = 16_000
        const val HEADSET_HIFI_SAMPLE_RATE: Int = 24_000
        const val FRAME_SAMPLES_20MS: Int = 320 // 20 ms @ 16 kHz
        const val SMART_TURN_MIN_SILENCE_FRAMES: Int = 10 // 200 ms pause before invoking Smart Turn v3
        const val SMART_TURN_EVAL_STRIDE_FRAMES: Int = 5 // Re-evaluate every 100 ms of pause
        const val SMART_TURN_HOLD_EXTRA_FRAMES: Int = 25 // +500 ms patience when Smart Turn predicts mid-thought pause
        const val SMART_TURN_MAX_WINDOW_SEC: Int = 8 // Matches native SMART_TURN_MAX_WINDOW_SEC in q4_audio_jni.c

        const val DEFAULT_LISTENING_VAD_THRESHOLD: Float = 0.50f
        const val DEFAULT_SPEAKING_VAD_THRESHOLD: Float = 0.72f // Echo guard while speaking
        const val DEFAULT_TENTATIVE_BARGE_IN_FRAMES: Int = 9 // 180 ms -> Stage-1 soft pause
        const val DEFAULT_COMMIT_BARGE_IN_FRAMES: Int = 20 // 400 ms -> Stage-2 hard flush & abort
        const val DEFAULT_TENTATIVE_RESUME_SILENCE_FRAMES: Int = 4 // 80 ms drop -> resume smoothly
        const val DEFAULT_SPEECH_START_FRAMES: Int = 3 // 60 ms normal speech onset
        const val DEFAULT_NORMAL_SILENCE_ENDPOINT_FRAMES: Int = 33 // ~660 ms normal silence tail
        const val DEFAULT_BRIEF_SPEECH_SILENCE_ENDPOINT_FRAMES: Int = 48 // ~960 ms mid-thought tolerance
        const val DEFAULT_BRIEF_SPEECH_THRESHOLD_FRAMES: Int = 60 // < 1.2 s speech = brief/mid-thought
        const val DEFAULT_MAX_UTTERANCE_FRAMES: Int = 1_500 // 30 s hard safety cap
        private const val PRE_ROLL_FRAMES_CAP: Int = 22 // 440 ms pre-roll covers Stage-1 -> Stage-2 onset
        private const val TTS_QUEUE_CAPACITY: Int = 32

        /**
         * Pure JVM-testable priority order for API 31+ `AudioManager.setCommunicationDevice()`:
         * `BLE_HEADSET -> BLUETOOTH_SCO -> USB_HEADSET -> WIRED_HEADSET -> BUILTIN_SPEAKER`.
         */
        val COMMUNICATION_DEVICE_PRIORITY: List<Int> = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        )

        fun isHeadsetDeviceType(deviceType: Int): Boolean =
            deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                deviceType == AudioDeviceInfo.TYPE_USB_HEADSET ||
                deviceType == AudioDeviceInfo.TYPE_WIRED_HEADSET

        fun selectPlaybackRateForDeviceType(deviceType: Int): Int =
            if (isHeadsetDeviceType(deviceType)) HEADSET_HIFI_SAMPLE_RATE else AEC_MATCHED_SAMPLE_RATE

        /**
         * Pure JVM-testable `AUD-01` audio source selector:
         * - Default (`mediaFriendly = false`): `VOICE_COMMUNICATION` (matched 16 kHz HW AEC Full-Duplex Barge-In)
         * - Opt-in (`mediaFriendly = true`): `VOICE_RECOGNITION` (avoids telephony/SCO mode so media/A2DP stays crisp)
         */
        fun selectAudioSourceForMode(mediaFriendly: Boolean): Int =
            if (mediaFriendly) {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            } else {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            }

        /**
         * Pure JVM-testable `AUD-01` audio focus gain selector:
         * - Default (`mediaFriendly = false`): `AUDIOFOCUS_NONE` (communication mode owns call routing)
         * - Opt-in (`mediaFriendly = true`): `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` (ducks background music gently)
         */
        fun selectAudioFocusGainForMode(mediaFriendly: Boolean): Int =
            if (mediaFriendly) {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            } else {
                AudioManager.AUDIOFOCUS_NONE
            }

        fun pickPreferredCommunicationDeviceType(availableTypes: Collection<Int>): Int? =
            COMMUNICATION_DEVICE_PRIORITY.firstOrNull { it in availableTypes }

        fun buildInterruptedContextMarker(spokenSoFar: String): String {
            val clean = spokenSoFar.trim().takeLast(220)
            return if (clean.isEmpty()) {
                "[User interrupted assistant]"
            } else {
                "[Assistant interrupted after saying: \"$clean\"]"
            }
        }
    }
}

/**
 * Fixed-capacity circular pre-roll PCM16 ring buffer eliminating `50 Hz` `ShortArray.copyOf()`
 * heap allocations on the `harmony-fd-mic` capture thread.
 *
 * Callers must synchronize access externally (owned by [FullDuplexVoiceSession]'s `lock`).
 */
internal class PreRollPcmRingBuffer(
    val capacityFrames: Int = 22,
    nominalFrameSamples: Int = FullDuplexVoiceSession.FRAME_SAMPLES_20MS,
) {
    private val safeCap = capacityFrames.coerceAtLeast(1)
    private val slots: Array<ShortArray> = Array(safeCap) { ShortArray(nominalFrameSamples.coerceAtLeast(1)) }
    private val lengths: IntArray = IntArray(safeCap)
    private var head: Int = 0
    private var count: Int = 0
    private var totalSamples: Int = 0

    val frameCount: Int
        get() = count

    val sizeSamples: Int
        get() = totalSamples

    fun push(frame: ShortArray) {
        if (frame.isEmpty()) return
        val idx = if (count == safeCap) {
            val overwriteIdx = head
            totalSamples -= lengths[overwriteIdx]
            head = (head + 1) % safeCap
            overwriteIdx
        } else {
            val writeIdx = (head + count) % safeCap
            count++
            writeIdx
        }
        var slot = slots[idx]
        if (slot.size < frame.size) {
            slot = ShortArray(frame.size)
            slots[idx] = slot
        }
        System.arraycopy(frame, 0, slot, 0, frame.size)
        lengths[idx] = frame.size
        totalSamples += frame.size
    }

    fun copyInto(destination: ReusableShortPcmBuffer) {
        if (count == 0) return
        destination.ensureAdditionalCapacity(totalSamples)
        for (i in 0 until count) {
            val idx = (head + i) % safeCap
            val len = lengths[idx]
            if (len > 0) {
                destination.append(slots[idx], 0, len)
            }
        }
    }

    fun clear() {
        head = 0
        count = 0
        totalSamples = 0
    }
}

/**
 * Reusable contiguous PCM16 utterance accumulator eliminating per-frame `ShortArray` allocations
 * during `USER_SPEAKING` and full-list flattening churn on endpoint / Smart Turn tail snapshots.
 *
 * Automatically trims oversized backing arrays (> [maxRetainedCapacity]) on [clear] and resets
 * backing storage to [initialCapacity] on [release].
 *
 * Callers must synchronize access externally (owned by [FullDuplexVoiceSession]'s `lock`).
 */
internal class ReusableShortPcmBuffer(
    initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
    maxRetainedCapacity: Int = DEFAULT_MAX_RETAINED_CAPACITY,
) {
    private val safeInitialCap = initialCapacity.coerceAtLeast(1)
    private val safeMaxRetainedCap = maxRetainedCapacity.coerceAtLeast(safeInitialCap)
    private var data: ShortArray = ShortArray(safeInitialCap)
    private var length: Int = 0

    var backingAllocationCount: Int = 1
        private set

    val size: Int
        get() = length

    val isEmpty: Boolean
        get() = length == 0

    val isNotEmpty: Boolean
        get() = length > 0

    val backingCapacity: Int
        get() = data.size

    fun ensureAdditionalCapacity(extra: Int) {
        if (extra <= 0) return
        val requiredLong = length.toLong() + extra.toLong()
        require(requiredLong <= Int.MAX_VALUE.toLong()) { "PCM buffer overflow: $requiredLong samples" }
        val required = requiredLong.toInt()
        if (required <= data.size) return
        var nextCap = data.size.coerceAtLeast(1)
        while (nextCap < required) {
            val doubled = nextCap.toLong() * 2L
            nextCap = if (doubled > Int.MAX_VALUE.toLong()) required else doubled.toInt()
        }
        data = data.copyOf(nextCap)
        backingAllocationCount++
    }

    fun append(src: ShortArray, offset: Int = 0, count: Int = src.size - offset) {
        if (count <= 0) return
        require(offset >= 0 && offset + count <= src.size) {
            "Invalid PCM slice offset=$offset count=$count src.size=${src.size}"
        }
        ensureAdditionalCapacity(count)
        System.arraycopy(src, offset, data, length, count)
        length += count
    }

    fun copyExactToNewArray(): ShortArray =
        if (length == 0) ShortArray(0) else data.copyOf(length)

    fun copyTailSamples(maxSamples: Int): ShortArray {
        if (length == 0 || maxSamples <= 0) return ShortArray(0)
        val take = minOf(length, maxSamples)
        return data.copyOfRange(length - take, length)
    }

    fun clear() {
        length = 0
        if (data.size > safeMaxRetainedCap) {
            data = ShortArray(safeInitialCap)
            backingAllocationCount++
        }
    }

    fun release() {
        length = 0
        if (data.size != safeInitialCap) {
            data = ShortArray(safeInitialCap)
            backingAllocationCount++
        }
    }

    companion object {
        const val DEFAULT_INITIAL_CAPACITY: Int = FullDuplexVoiceSession.FRAME_SAMPLES_20MS * 128 // ~2.56 s (80 KiB)
        const val DEFAULT_MAX_RETAINED_CAPACITY: Int = FullDuplexVoiceSession.CAPTURE_SAMPLE_RATE * 10 // 10 s (320 KiB)
    }
}

/**
 * Pure JVM-testable bounded, epoch-aware PCM16 playback queue used by [AndroidFullDuplexAudioDriver]:
 * - Default capacity `256` chunks (~5.1 s @ 20 ms/chunk) prevents fast neural TTS bursts from silently
 *   dropping audio frames.
 * - Uses bounded blocking `offer(item, slice, MILLISECONDS)` backpressure that wakes immediately on
 *   flush, stop, thread interruption, or newer turn epoch.
 * - Rejects stale-epoch writes (`epoch < activeEpoch`) so out-of-order callbacks from a superseded
 *   turn can never play into a newer turn.
 */
internal class BoundedEpochPcmQueue(
    val capacity: Int = DEFAULT_CAPACITY,
    private val maxOfferWaitMs: Long = DEFAULT_MAX_OFFER_WAIT_MS,
    private val offerSliceMs: Long = DEFAULT_OFFER_SLICE_MS,
) {
    internal data class Chunk(
        val flushGen: Long,
        val epoch: Long,
        val pcm: ShortArray,
    )

    private val boundedCap = capacity.coerceAtLeast(1)
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val notFull = lock.newCondition()
    private val deque = ArrayDeque<Chunk>(boundedCap)
    private var flushGeneration: Long = 0L
    private var activeEpoch: Long = Long.MIN_VALUE
    private var consumerBusy: Boolean = false

    val size: Int
        get() = lock.withLock { deque.size }

    val isEmpty: Boolean
        get() = lock.withLock { deque.isEmpty() }

    /**
     * Atomically checks that both the queue is empty AND no dequeued chunk is currently in-flight
     * on the playback writer thread (`#354`).
     */
    val isDrained: Boolean
        get() = lock.withLock { deque.isEmpty() && !consumerBusy }

    val currentFlushGeneration: Long
        get() = lock.withLock { flushGeneration }

    val currentActiveEpoch: Long
        get() = lock.withLock { activeEpoch }

    fun reset() {
        lock.withLock {
            flushGeneration++
            activeEpoch = Long.MIN_VALUE
            deque.clear()
            consumerBusy = false
            notFull.signalAll()
            notEmpty.signalAll()
        }
    }

    fun flush() {
        lock.withLock {
            flushGeneration++
            deque.clear()
            notFull.signalAll()
        }
    }

    fun isChunkCurrent(chunk: Chunk): Boolean =
        lock.withLock { chunk.flushGen == flushGeneration && chunk.epoch >= activeEpoch }

    fun offerBlocking(
        epoch: Long,
        pcm: ShortArray,
        isRunning: () -> Boolean,
    ): Boolean {
        if (!isRunning() || pcm.isEmpty()) return false
        val deadlineNs = System.nanoTime() + maxOfferWaitMs.coerceAtLeast(1L) * 1_000_000L
        val sliceNs = offerSliceMs.coerceAtLeast(1L) * 1_000_000L
        return lock.withLock {
            if (!isRunning()) return@withLock false
            if (epoch > activeEpoch) {
                activeEpoch = epoch
            } else if (epoch < activeEpoch) {
                return@withLock false
            }
            val gen = flushGeneration
            val item = Chunk(flushGen = gen, epoch = epoch, pcm = pcm)
            while (isRunning() &&
                flushGeneration == gen &&
                epoch >= activeEpoch &&
                !Thread.currentThread().isInterrupted
            ) {
                if (deque.size < boundedCap) {
                    deque.addLast(item)
                    notEmpty.signal()
                    return@withLock true
                }
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) break
                val waitNs = minOf(sliceNs, remainingNs)
                try {
                    notFull.awaitNanos(waitNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@withLock false
                }
            }
            false
        }
    }

    fun poll(timeoutMs: Long): Chunk? = pollInternal(timeoutMs, markBusy = false, onDequeued = null)

    /**
     * Atomically dequeues the next chunk AND marks the consumer busy BEFORE releasing the queue
     * lock (`#354`), eliminating the gap where `isEmpty == true && !playbackBusy` lets `awaitDrain()`
     * return before the final TTS chunk is written to `AudioTrack`.
     */
    fun pollForPlayback(timeoutMs: Long, onDequeued: () -> Unit): Chunk? =
        pollInternal(timeoutMs, markBusy = true, onDequeued = onDequeued)

    fun finishPlaybackChunk(onIdle: () -> Unit) {
        lock.withLock {
            consumerBusy = false
            onIdle()
        }
    }

    private fun pollInternal(
        timeoutMs: Long,
        markBusy: Boolean,
        onDequeued: (() -> Unit)?,
    ): Chunk? {
        var remainingNs = timeoutMs.coerceAtLeast(0L) * 1_000_000L
        return lock.withLock {
            while (deque.isEmpty() && remainingNs > 0L) {
                remainingNs = try {
                    notEmpty.awaitNanos(remainingNs)
                } catch (_: InterruptedException) {
                    return@withLock null
                }
            }
            if (deque.isEmpty()) return@withLock null
            val item = deque.removeFirst()
            notFull.signal()
            if (markBusy) {
                consumerBusy = true
                onDequeued?.invoke()
            }
            item
        }
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 256 // ~5.1 s @ 20 ms/chunk
        const val DEFAULT_MAX_OFFER_WAIT_MS: Long = 2_000L
        const val DEFAULT_OFFER_SLICE_MS: Long = 20L
    }
}

/**
 * Lock-serialized barge-in frame counter (`#242.11`) ensuring that `flushImmediately()` stopping
 * & resetting `AudioTrack` + zeroing `totalFramesWritten` can never race with a blocked
 * `playbackThread` unblocking from `AudioTrack.write()` and adding stale pre-flush frames.
 */
internal class BargeInFrameCounter {
    private val lock = Any()
    private var flushGen: Long = 0L
    private var framesWritten: Long = 0L

    val currentFlushGeneration: Long
        get() = synchronized(lock) { flushGen }

    val totalFramesWritten: Long
        get() = synchronized(lock) { framesWritten }

    fun resetFrames() {
        synchronized(lock) {
            framesWritten = 0L
        }
    }

    fun recordWrittenIfCurrent(
        writtenFrames: Int,
        expectedFlushGen: Long,
        isStillCurrent: () -> Boolean = { true },
    ): Boolean {
        if (writtenFrames <= 0) return false
        return synchronized(lock) {
            if (flushGen != expectedFlushGen || !isStillCurrent()) {
                false
            } else {
                framesWritten += writtenFrames.toLong()
                true
            }
        }
    }

    fun flushAndReset(onFlushUnderLock: () -> Unit): Long = synchronized(lock) {
        flushGen++
        onFlushUnderLock()
        framesWritten = 0L
        flushGen
    }
}

/**
 * Exact-once native audio handle releaser (`#356`): releases on the teardown thread after `join`
 * ONLY when the worker thread has actually exited (`!worker.isAlive`); otherwise defers release
 * safely into the worker thread's `finally` block so native handles are never released concurrently
 * while `AudioRecord.read()` or `AudioTrack.write()` is still stalled in HAL IPC.
 */
internal class SafeThreadResourceReleaser(
    private val onRelease: () -> Unit,
) {
    private val lock = Any()
    private var workerExited: Boolean = false
    private var deferToWorker: Boolean = false
    private var released: Boolean = false

    val isReleased: Boolean
        get() = synchronized(lock) { released }

    fun onWorkerFinally() {
        val runNow = synchronized(lock) {
            workerExited = true
            if (deferToWorker && !released) {
                released = true
                true
            } else {
                false
            }
        }
        if (runNow) {
            runCatching { onRelease() }
        }
    }

    fun releaseAfterJoin(worker: Thread?): Boolean {
        val runNow = synchronized(lock) {
            if (released) return true
            val stillAlive = worker != null && worker.isAlive
            if (workerExited || !stillAlive) {
                released = true
                true
            } else {
                deferToWorker = true
                false
            }
        }
        if (runNow) {
            runCatching { onRelease() }
            return true
        }
        return false
    }
}

/**
 * Foreground-only Android 15/16 hardware AEC Full-Duplex driver (`#1547` hardened):
 * - Sets `AudioManager.MODE_IN_COMMUNICATION` + API 31+ `setCommunicationDevice(...)`
 *   (`BLE_HEADSET -> BLUETOOTH_SCO -> USB_HEADSET -> WIRED_HEADSET -> BUILTIN_SPEAKER`) BEFORE
 *   opening `AudioRecord`, and unconditionally restores `clearCommunicationDevice()` + `prevMode` on teardown.
 * - Creates `AudioRecord(VOICE_COMMUNICATION, 16 kHz, MONO, PCM_16BIT)` FIRST, reads `audioSessionId`,
 *   binds hardware `AcousticEchoCanceler` + `NoiseSuppressor` to `audioSessionId`, and opens
 *   `AudioTrack(USAGE_VOICE_COMMUNICATION, CONTENT_TYPE_SPEECH, playbackRate, MONO, PCM_16BIT, audioSessionId)`
 *   at matched `16 kHz` on speakerphone (preventing HAL phase-drift echo) or `24 kHz` on headsets.
 * - Runs both capture and playback loops on dedicated `Process.THREAD_PRIORITY_AUDIO` threads with
 *   reusable preallocated 20 ms buffers (zero per-frame GC allocation).
 * - Strictly foreground-only inside `LiveVoiceDialog` (ZERO `FOREGROUND_SERVICE_MICROPHONE`).
 */
class AndroidFullDuplexAudioDriver(
    context: Context,
) : FullDuplexPlaybackSink {
    private val appContext = context.applicationContext
    private val audioManager: AudioManager? =
        runCatching { appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()

    private val running = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val softPaused = AtomicBoolean(false)
    private val playbackBusy = AtomicBoolean(false)
    private val frameCounter = BargeInFrameCounter()
    private val recordRef = AtomicReference<AudioRecord?>(null)
    private val aecRef = AtomicReference<AcousticEchoCanceler?>(null)
    private val nsRef = AtomicReference<NoiseSuppressor?>(null)
    private val trackRef = AtomicReference<AudioTrack?>(null)
    private val captureReleaserRef = AtomicReference<SafeThreadResourceReleaser?>(null)
    private val playbackReleaserRef = AtomicReference<SafeThreadResourceReleaser?>(null)
    private val playbackQueue = BoundedEpochPcmQueue(PLAYBACK_QUEUE_CAPACITY)

    @Volatile
    private var playbackSpeed: Float = HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE

    @Volatile
    private var playbackRateApplied: Boolean = false

    private var prevAudioMode: Int = AudioManager.MODE_NORMAL
    private var commDeviceApplied: Boolean = false
    private var commModeApplied: Boolean = false
    private var mediaFocusRequest: AudioFocusRequest? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    @Volatile
    private var activeMediaFriendlyMode: Boolean = false

    @Volatile
    private var micPausedForTts: Boolean = false

    @Volatile
    override var activeSampleRateHz: Int = FullDuplexVoiceSession.AEC_MATCHED_SAMPLE_RATE
        private set

    @Volatile
    var isHeadsetRoute: Boolean = false
        private set

    @Volatile
    var isAecEnabled: Boolean = false
        private set

    @Volatile
    var isNoiseSuppressorEnabled: Boolean = false
        private set

    fun setMicPausedForTts(paused: Boolean) {
        micPausedForTts = paused
    }

    @SuppressLint("MissingPermission")
    fun startForegroundCapture(
        mediaFriendlyMode: Boolean = false,
        onCaptureError: (Int) -> Unit = {},
        onFrame: (ShortArray) -> Unit,
    ): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val myGen = sessionGeneration.incrementAndGet()
        softPaused.set(false)
        micPausedForTts = false
        frameCounter.resetFrames()
        activeMediaFriendlyMode = mediaFriendlyMode
        playbackQueue.reset()
        return try {
            if (mediaFriendlyMode) {
                configureMediaFriendlyRouting()
            } else {
                configureCommunicationRouting()
            }

            val minRecBuf = AudioRecord.getMinBufferSize(
                FullDuplexVoiceSession.CAPTURE_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(FullDuplexVoiceSession.FRAME_SAMPLES_20MS * 4)

            val audioSource = FullDuplexVoiceSession.selectAudioSourceForMode(mediaFriendlyMode)
            val record = AudioRecord(
                audioSource,
                FullDuplexVoiceSession.CAPTURE_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBuf * 2,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                stopAndRelease()
                return false
            }
            recordRef.set(record)

            val sessionId = record.audioSessionId
            if (!mediaFriendlyMode && AcousticEchoCanceler.isAvailable()) {
                runCatching {
                    AcousticEchoCanceler.create(sessionId)?.let { aec ->
                        aec.enabled = true
                        aecRef.set(aec)
                        isAecEnabled = aec.enabled
                    }
                }
            } else {
                isAecEnabled = false
            }
            if (NoiseSuppressor.isAvailable()) {
                runCatching {
                    NoiseSuppressor.create(sessionId)?.let { ns ->
                        ns.enabled = true
                        nsRef.set(ns)
                        isNoiseSuppressorEnabled = ns.enabled
                    }
                }
            }

            val playbackTrack = createSharedSessionPlaybackTrack(sessionId, mediaFriendlyMode)
            if (playbackTrack == null) {
                stopAndRelease()
                return false
            }
            val sessionAec = aecRef.get()
            val sessionNs = nsRef.get()
            val capReleaser = SafeThreadResourceReleaser {
                runCatching { record.release() }
                sessionAec?.let { runCatching { it.release() } }
                sessionNs?.let { runCatching { it.release() } }
                isAecEnabled = false
                isNoiseSuppressorEnabled = false
            }
            val playReleaser = SafeThreadResourceReleaser {
                runCatching { playbackTrack.release() }
            }
            captureReleaserRef.set(capReleaser)
            playbackReleaserRef.set(playReleaser)

            record.startRecording()

            // Dedicated THREAD_PRIORITY_AUDIO capture thread with preallocated reusable 320-sample buffer
            captureThread = thread(
                start = true,
                isDaemon = true,
                name = "harmony-fd-mic",
            ) {
                try {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    val reusableFrame = ShortArray(FullDuplexVoiceSession.FRAME_SAMPLES_20MS)
                    while (running.get() && sessionGeneration.get() == myGen) {
                        val read = runCatching {
                            record.read(reusableFrame, 0, reusableFrame.size, AudioRecord.READ_BLOCKING)
                        }.getOrDefault(-1)
                        if (activeMediaFriendlyMode && micPausedForTts) {
                            continue
                        }
                        val keepLooping = dispatchAudioReadResult(
                            read = read,
                            stillRunning = running.get() && sessionGeneration.get() == myGen,
                            onValidSamples = { count ->
                                if (count == reusableFrame.size) {
                                    runCatching { onFrame(reusableFrame) }
                                } else {
                                    runCatching { onFrame(reusableFrame.copyOf(count)) }
                                }
                            },
                            onFatalError = { errCode ->
                                runCatching { onCaptureError(errCode) }
                            },
                        )
                        if (!keepLooping) {
                            break
                        }
                    }
                } finally {
                    capReleaser.onWorkerFinally()
                }
            }

            // Dedicated THREAD_PRIORITY_AUDIO playback writer thread (non-blocking flush & soft pause)
            playbackThread = thread(
                start = true,
                isDaemon = true,
                name = "harmony-fd-spk",
            ) {
                try {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    while (running.get() && sessionGeneration.get() == myGen) {
                        val item = playbackQueue.pollForPlayback(40L) {
                            playbackBusy.set(true)
                        } ?: continue
                        val track = if (playbackQueue.isChunkCurrent(item)) trackRef.get() else null
                        if (track == null) {
                            playbackQueue.finishPlaybackChunk { playbackBusy.set(false) }
                            continue
                        }
                        try {
                            if (activeMediaFriendlyMode) micPausedForTts = true
                            val writeFlushGen = frameCounter.currentFlushGeneration
                            var pos = 0
                            val maxWriteChunkFrames = LowLatencyAudioTrackPolicy.resolveLowLatencyWriteChunkFrames(
                                activeSampleRateHz,
                            )
                            while (pos < item.pcm.size &&
                                running.get() &&
                                sessionGeneration.get() == myGen &&
                                frameCounter.currentFlushGeneration == writeFlushGen &&
                                playbackQueue.isChunkCurrent(item)
                            ) {
                                if (softPaused.get()) {
                                    runCatching { Thread.sleep(10L) }
                                    continue
                                }
                                val chunk = minOf(maxWriteChunkFrames, item.pcm.size - pos)
                                val written = runCatching {
                                    track.write(item.pcm, pos, chunk, AudioTrack.WRITE_BLOCKING)
                                }.getOrDefault(-1)
                                if (written <= 0) break
                                val accounted = frameCounter.recordWrittenIfCurrent(
                                    writtenFrames = written,
                                    expectedFlushGen = writeFlushGen,
                                    isStillCurrent = { playbackQueue.isChunkCurrent(item) },
                                )
                                if (!accounted) break
                                pos += written
                            }
                        } finally {
                            playbackQueue.finishPlaybackChunk { playbackBusy.set(false) }
                        }
                        if (activeMediaFriendlyMode && playbackQueue.isDrained) {
                            val drainFlushGen = frameCounter.currentFlushGeneration
                            waitForTrackHardwareDrain(track) {
                                !running.get() ||
                                    sessionGeneration.get() != myGen ||
                                    !playbackQueue.isDrained ||
                                    frameCounter.currentFlushGeneration != drainFlushGen
                            }
                            if (playbackQueue.isDrained) {
                                micPausedForTts = false
                            }
                        }
                    }
                } finally {
                    playbackQueue.finishPlaybackChunk { playbackBusy.set(false) }
                    playReleaser.onWorkerFinally()
                }
            }
            true
        } catch (_: Throwable) {
            stopAndRelease()
            false
        }
    }

    private fun configureMediaFriendlyRouting() {
        val am = audioManager ?: return
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(FullDuplexVoiceSession.selectAudioFocusGainForMode(true))
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .build()
            am.requestAudioFocus(req)
            mediaFocusRequest = req
            isHeadsetRoute = true
            activeSampleRateHz = FullDuplexVoiceSession.HEADSET_HIFI_SAMPLE_RATE
        }
    }

    private fun configureCommunicationRouting() {
        val am = audioManager ?: return
        runCatching {
            prevAudioMode = am.mode
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            commModeApplied = true
            val available = am.availableCommunicationDevices
            val preferredType = FullDuplexVoiceSession.pickPreferredCommunicationDeviceType(
                available.map { it.type },
            )
            val chosen = preferredType?.let { t -> available.firstOrNull { it.type == t } }
            if (chosen != null) {
                commDeviceApplied = am.setCommunicationDevice(chosen)
                isHeadsetRoute = FullDuplexVoiceSession.isHeadsetDeviceType(chosen.type)
                activeSampleRateHz = FullDuplexVoiceSession.selectPlaybackRateForDeviceType(chosen.type)
            } else {
                isHeadsetRoute = false
                activeSampleRateHz = FullDuplexVoiceSession.AEC_MATCHED_SAMPLE_RATE
            }
        }
    }

    private fun restoreCommunicationRouting() {
        val am = audioManager ?: return
        runCatching {
            mediaFocusRequest?.let { req ->
                am.abandonAudioFocusRequest(req)
                mediaFocusRequest = null
            }
            if (commDeviceApplied) {
                am.clearCommunicationDevice()
                commDeviceApplied = false
            }
            if (commModeApplied) {
                am.mode = prevAudioMode
                commModeApplied = false
            }
        }
    }

    private fun createSharedSessionPlaybackTrack(audioSessionId: Int, mediaFriendlyMode: Boolean): AudioTrack? {
        val rate = activeSampleRateHz
        val halMinBuf = AudioTrack.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val minBuf = LowLatencyAudioTrackPolicy.resolveSafeMinBufferBytes(
            halMinBufferBytes = halMinBuf,
            sampleRateHz = rate,
            channelCount = 1,
            minFloorBytes = LowLatencyAudioTrackPolicy.DEFAULT_MIN_BUFFER_FLOOR_BYTES,
        )
        val attrs = AudioAttributes.Builder()
            .setUsage(
                if (mediaFriendlyMode) {
                    AudioAttributes.USAGE_MEDIA
                } else {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                },
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val spd = playbackSpeed
        val needsRateChange = LowLatencyAudioTrackPolicy.requiresPlaybackRateChange(spd)
        val track = LowLatencyAudioTrackPolicy.buildStreamingAudioTrack(
            audioAttributes = attrs,
            audioFormat = format,
            bufferSizeInBytes = minBuf,
            sessionId = if (mediaFriendlyMode) null else audioSessionId,
            allowPlaybackRateChange = needsRateChange,
        ) ?: return null
        val playStarted = runCatching {
            playbackRateApplied = if (needsRateChange) {
                runCatching {
                    track.playbackParams = track.playbackParams.setSpeed(spd)
                    true
                }.getOrDefault(false)
            } else {
                false
            }
            track.play()
            true
        }.getOrDefault(false)
        if (!playStarted) {
            runCatching { track.release() }
            return null
        }
        trackRef.set(track)
        return track
    }

    override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean {
        if (!running.get() || pcm.isEmpty() || trackRef.get() == null) return false
        return playbackQueue.offerBlocking(epoch = epoch, pcm = pcm, isRunning = { running.get() })
    }

    override fun pauseSoft() {
        softPaused.set(true)
        trackRef.get()?.let { track ->
            runCatching { track.pause() }
        }
    }

    override fun resumeSoft() {
        softPaused.set(false)
        trackRef.get()?.let { track ->
            runCatching { if (running.get()) track.play() }
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = HarmonyPreferences.clampSpeechRate(speed)
        playbackSpeed = clamped
        trackRef.get()?.let { track ->
            playbackRateApplied = runCatching {
                track.playbackParams = track.playbackParams.setSpeed(clamped)
                LowLatencyAudioTrackPolicy.requiresPlaybackRateChange(clamped)
            }.getOrDefault(false)
        }
    }

    override fun awaitDrain(epoch: Long, isCancelled: () -> Boolean) {
        if (!running.get() || isCancelled()) return
        val startFlushGen = frameCounter.currentFlushGeneration
        val queueDeadline = System.nanoTime() + 8_000L * 1_000_000L
        while (running.get() && !isCancelled() && frameCounter.currentFlushGeneration == startFlushGen) {
            if (playbackQueue.isDrained && !playbackBusy.get()) break
            if (System.nanoTime() >= queueDeadline) break
            runCatching { Thread.sleep(12L) }
        }
        if (!running.get() || isCancelled() || frameCounter.currentFlushGeneration != startFlushGen) return
        val track = trackRef.get() ?: return
        waitForTrackHardwareDrain(track) {
            !running.get() || isCancelled() || frameCounter.currentFlushGeneration != startFlushGen
        }
    }

    private fun waitForTrackHardwareDrain(track: AudioTrack, shouldAbort: () -> Boolean) {
        val targetFrames = frameCounter.totalFramesWritten
        if (targetFrames <= 0L) return
        val rate = activeSampleRateHz.coerceAtLeast(8_000)
        val effectiveSpeed = LowLatencyAudioTrackPolicy.resolveEffectivePlaybackSpeed(playbackSpeed, playbackRateApplied)
        val initialHead = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(targetFrames)
        val remainingFrames = (targetFrames - initialHead).coerceAtLeast(0L)
        if (remainingFrames <= 0L) return
        val maxWaitMs = (((remainingFrames * 1000L) / rate.toLong()) / effectiveSpeed).toLong().coerceIn(50L, 4_000L) + 200L
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        while (!shouldAbort() && System.nanoTime() < deadline) {
            if (softPaused.get()) {
                runCatching { Thread.sleep(15L) }
                continue
            }
            val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(targetFrames)
            if (head >= targetFrames) break
            runCatching { Thread.sleep(12L) }
        }
    }

    override fun flushImmediately() {
        frameCounter.flushAndReset {
            playbackQueue.flush()
            softPaused.set(false)
            micPausedForTts = false
            LowLatencyAudioTrackPolicy.stopForBargeInImmediate(
                track = trackRef.get(),
                resumeIfRunning = running.get(),
            )
        }
    }

    fun stopAndRelease() {
        running.set(false)
        sessionGeneration.incrementAndGet()
        softPaused.set(false)
        playbackRateApplied = false
        playbackQueue.reset()

        // Step 1: Stop native I/O first so blocking `AudioRecord.read()` and `AudioTrack.write()`
        // unblock before joining worker threads — preventing native use-after-release races.
        val rec = recordRef.getAndSet(null)
        rec?.let { runCatching { it.stop() } }
        val track = trackRef.getAndSet(null)
        track?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
            runCatching { it.stop() }
        }

        // Step 2: Interrupt and join capture & playback threads before releasing native handles.
        val cap = captureThread
        captureThread = null
        val play = playbackThread
        playbackThread = null
        cap?.interrupt()
        play?.interrupt()
        val current = Thread.currentThread()
        if (cap != null && cap !== current) {
            runCatching { cap.join(THREAD_JOIN_TIMEOUT_MS) }
        }
        if (play != null && play !== current) {
            runCatching { play.join(THREAD_JOIN_TIMEOUT_MS) }
        }

        // Step 3: Release native AudioRecord, effects, and AudioTrack ONLY when their worker
        // threads have actually exited (`!isAlive`), deferring release into the worker `finally`
        // block if a HAL call stalled past the join timeout (`#356`).
        val capReleaser = captureReleaserRef.getAndSet(null)
        if (capReleaser != null) {
            aecRef.set(null)
            nsRef.set(null)
            capReleaser.releaseAfterJoin(cap)
        } else if (cap == null || !cap.isAlive) {
            rec?.let { runCatching { it.release() } }
            aecRef.getAndSet(null)?.let { runCatching { it.release() } }
            nsRef.getAndSet(null)?.let { runCatching { it.release() } }
            isAecEnabled = false
            isNoiseSuppressorEnabled = false
        }

        val playReleaser = playbackReleaserRef.getAndSet(null)
        if (playReleaser != null) {
            playReleaser.releaseAfterJoin(play)
        } else if (play == null || !play.isAlive) {
            track?.let { runCatching { it.release() } }
        }
        release()
        restoreCommunicationRouting()
    }

    override fun release() {
        trackRef.getAndSet(null)?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    companion object {
        const val PLAYBACK_QUEUE_CAPACITY: Int = BoundedEpochPcmQueue.DEFAULT_CAPACITY
        private const val THREAD_JOIN_TIMEOUT_MS: Long = 500L

        /**
         * Pure JVM-testable dispatcher for a single `AudioRecord.read()` result:
         * - `read > 0 && stillRunning` -> forwards valid sample count to [onValidSamples], returns `true`.
         * - `read == 0 && stillRunning` -> keeps looping without error, returns `true`.
         * - `read < 0` -> when [stillRunning] is `true`, invokes [onFatalError] before returning `false`
         *   so `FullDuplexVoiceSession` never stays stuck in a zombie active listening state!
         */
        internal fun dispatchAudioReadResult(
            read: Int,
            stillRunning: Boolean,
            onValidSamples: (Int) -> Unit,
            onFatalError: (Int) -> Unit,
        ): Boolean = when {
            read > 0 && stillRunning -> {
                onValidSamples(read)
                true
            }
            read == 0 && stillRunning -> true
            read < 0 -> {
                if (stillRunning) {
                    onFatalError(read)
                }
                false
            }
            else -> false
        }
    }
}
