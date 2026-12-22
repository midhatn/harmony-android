// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.provider.OpenableColumns
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.InstalledAudioPacksStatus
import com.harmony.qwen4.service.AudioTranscriptionResult
import com.harmony.qwen4.service.AudioTranscriptionSegment
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.NativeHarmonyAudioBackend
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Parsed PCM16 RIFF/WAVE payload ready for zero-permission `AudioTrack` streaming playback.
 */
data class ParsedWavPcm16(
    val sampleRateHz: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val dataOffset: Int,
    val dataLength: Int,
) {
    val durationMs: Long
        get() {
            val bytesPerSec = sampleRateHz.toLong() * channels.toLong() * (bitsPerSample / 8).toLong()
            return if (bytesPerSec > 0L) (dataLength.toLong() * 1000L) / bytesPerSec else 0L
        }
}

/**
 * Built-in synthetic zero-shot neural voice presets for `Audar-TTS-V1-Flash + NeuCodec`
 * (`model_kind = 4`), passed cleanly via `langHint` (e.g. `"ar;voice=demo_male_1"`) with
 * ZERO JNI ABI changes (`JNI_COUNT = 9` strictly frozen; `SILMA TTS v1` `model_kind = 2`
 * safely ignores the `;voice=` suffix).
 */
enum class NeuralVoicePreset(
    val id: String,
    val labelEn: String,
    val labelAr: String,
    val shortPill: String,
    val personaEn: String,
    val personaAr: String,
) {
    DEMO_MALE_1("demo_male_1", "Male 1", "رجالي 1", "M1", "Warm & confident", "دافئ وواثق"),
    DEMO_MALE_2("demo_male_2", "Male 2", "رجالي 2", "M2", "Soft & intimate", "هادئ ودافئ"),
    DEMO_MALE_3("demo_male_3", "Male 3", "رجالي 3", "M3", "Bright & curious", "مشرق وفضولي"),
    DEMO_FEMALE_1("demo_female_1", "Female 1", "نسائي 1", "F1", "Vibrant & joyful", "حيوي ومبهج"),
    DEMO_FEMALE_2("demo_female_2", "Female 2", "نسائي 2", "F2", "Velvety & playful", "ناعم ومرح"),
    DEMO_FEMALE_3("demo_female_3", "Female 3", "نسائي 3", "F3", "Airy & dreamy", "لطيف وحالم");

    fun displayLabel(isArabic: Boolean): String = if (isArabic) labelAr else labelEn
    fun displayPersona(isArabic: Boolean): String = if (isArabic) personaAr else personaEn

    companion object {
        val DEFAULT: NeuralVoicePreset = DEMO_MALE_1

        fun fromId(raw: String?): NeuralVoicePreset =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT

        fun next(current: NeuralVoicePreset): NeuralVoicePreset =
            entries[(current.ordinal + 1) % entries.size]
    }
}

/**
 * Outcome of a speech synthesis request routed through [OfflineAudioOrchestrator].
 */
data class SpeechSynthesisOutcome(
    val usedNeuralEngine: Boolean,
    val fellBackToSystemTts: Boolean,
    val languageHint: String,
    val wavFilePath: String = "",
    val error: String = "",
)

/**
 * Outcome of an offline SAF audio note transcription routed through [OfflineAudioOrchestrator].
 */
data class ImportedAudioNoteResult(
    val ok: Boolean,
    val displayName: String,
    val transcript: String = "",
    val language: String = "",
    val rtf: Float = 0f,
    val durationMs: Long = 0L,
    val packMissing: Boolean = false,
    val engineUnavailable: Boolean = false,
    val error: String = "",
    val segments: List<AudioTranscriptionSegment> = emptyList(),
    val audioFilePath: String = "",
)

/**
 * Clickable timestamped voice-note search match returned by [VoiceNoteSegmentSearch.search].
 */
data class VoiceNoteSearchHit(
    val segmentIndex: Int,
    val segment: AudioTranscriptionSegment,
    val matchStartChar: Int,
    val matchEndChar: Int,
    val formattedTimestamp: String,
)

/**
 * Pure JVM-testable bilingual EN/AR clickable timestamped voice-note segment searcher (`AUD-02`).
 * Supports Arabic orthographic folding (Alef / Ta Marbuta / Tashkeel / Eastern digits via
 * [ArabicTextNormalizer]) alongside case-insensitive Latin search so users can tap any match to
 * jump playback or preview directly to `segment.startMs`.
 */
object VoiceNoteSegmentSearch {

    fun formatTimestampMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    fun search(
        segments: List<AudioTranscriptionSegment>,
        query: String,
    ): List<VoiceNoteSearchHit> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty() || segments.isEmpty()) return emptyList()
        val lowerQuery = cleanQuery.lowercase(Locale.ROOT)
        val foldedQuery = ArabicTextNormalizer.normalize(cleanQuery)
        val queryTokens = foldedQuery.split(Regex("\\s+")).filter { it.isNotBlank() }

        val hits = mutableListOf<VoiceNoteSearchHit>()
        for ((index, seg) in segments.withIndex()) {
            val rawLower = seg.text.lowercase(Locale.ROOT)
            val directIdx = rawLower.indexOf(lowerQuery)
            if (directIdx >= 0) {
                hits += VoiceNoteSearchHit(
                    segmentIndex = index,
                    segment = seg,
                    matchStartChar = directIdx,
                    matchEndChar = (directIdx + cleanQuery.length).coerceAtMost(seg.text.length),
                    formattedTimestamp = formatTimestampMs(seg.startMs),
                )
                continue
            }
            if (foldedQuery.isNotBlank()) {
                val foldedSeg = ArabicTextNormalizer.normalize(seg.text)
                val allTokensMatch = queryTokens.isNotEmpty() && queryTokens.all { tok -> foldedSeg.contains(tok) }
                if (foldedSeg.contains(foldedQuery) || allTokensMatch) {
                    val span = locateNormalizedHighlightSpan(seg.text, foldedQuery, queryTokens)
                    hits += VoiceNoteSearchHit(
                        segmentIndex = index,
                        segment = seg,
                        matchStartChar = span.first,
                        matchEndChar = span.second,
                        formattedTimestamp = formatTimestampMs(seg.startMs),
                    )
                }
            }
        }
        return hits
    }

    /**
     * Synthesizes clean monotonic word/phrase timestamps when an older `.so` omitted `"segments"`.
     */
    fun synthesizeFallbackSegments(
        transcript: String,
        durationMs: Long,
        wordsPerSegment: Int = 5,
    ): List<AudioTranscriptionSegment> {
        val words = transcript.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val safeDur = durationMs.coerceAtLeast(words.size.toLong() * 320L)
        val groupSize = wordsPerSegment.coerceIn(1, 12)
        val chunks = words.chunked(groupSize)
        val totalChars = chunks.sumOf { it.joinToString(" ").length.coerceAtLeast(1) }.toDouble()
        var cursorMs = 0L
        return chunks.mapIndexed { idx, group ->
            val phrase = group.joinToString(" ")
            val share = phrase.length.coerceAtLeast(1).toDouble() / totalChars
            val endMs = if (idx == chunks.lastIndex) {
                safeDur
            } else {
                (cursorMs + (safeDur * share).toLong().coerceAtLeast(100L)).coerceAtMost(safeDur)
            }
            val seg = AudioTranscriptionSegment(
                text = phrase,
                startMs = cursorMs,
                endMs = endMs.coerceAtLeast(cursorMs),
                confidence = 1.0f,
            )
            cursorMs = seg.endMs
            seg
        }
    }

    private fun locateNormalizedHighlightSpan(
        original: String,
        foldedQuery: String,
        queryTokens: List<String>,
    ): Pair<Int, Int> {
        // Locate first word in original whose normalized form matches the primary query token
        val primary = queryTokens.firstOrNull().orEmpty().ifBlank { foldedQuery }
        var pos = 0
        while (pos < original.length) {
            while (pos < original.length && original[pos].isWhitespace()) pos++
            if (pos >= original.length) break
            var end = pos
            while (end < original.length && !original[end].isWhitespace()) end++
            val tokenNorm = ArabicTextNormalizer.normalize(original.substring(pos, end))
            if (primary.isNotEmpty() && tokenNorm.contains(primary)) {
                return pos to end
            }
            pos = end
        }
        return 0 to original.length
    }
}

/**
 * Pure JVM-testable offline bilingual EN/AR audio orchestrator for Harmony's flagship 2-file
 * Voice Bundle (`Cohere Transcribe 2.0 Nano` `280.6 MiB` Apache-2.0 + `Audar-TTS-V1-Flash + NeuCodec`
 * `752.4 MiB` near-lossless `Q8_0` AudarAI Open v1.0 / Apache-2.0, with ultra-compact `SILMA TTS v1 + Vocos` `~165 MB` fallback).
 *
 * Play compliance & 12 GB RAM coexistence guarantees:
 * - Zero `FOREGROUND_SERVICE_MICROPHONE`, `CAMERA`, or storage permissions: voice-note imports use
 *   Android SAF (`ACTION_OPEN_DOCUMENT` with `audio` MIME types) and temporary WAV buffers live
 *   strictly in app-private cache.
 * - Immediate `0 MB` idle audio RAM: [releaseNativeSession] invokes `nativeClose` (`munmap` +
 *   `madvise(MADV_DONTNEED)` on `.q4aud` files) whenever `LiveVoiceDialog` closes, `ON_STOP` fires,
 *   or a one-shot SAF voice-note transcription finishes — keeping 100% of RAM free for `Qwen4-35B-A3B`.
 * - Seamless TTS degradation: uses offline `Audar-TTS-V1-Flash + NeuCodec` (`model_kind = 4`, 6
 *   built-in voices) or `SILMA TTS v1 + Vocos 24 kHz` (`model_kind = 2`) via `AudioTrack` when
 *   enabled and ready; automatically falls back to Android system TTS with zero friction otherwise.
 */
class OfflineAudioOrchestrator(
    private val audioModelsDir: File,
    private val scratchDir: File,
    private val backend: HarmonyAudioBackend = NativeHarmonyAudioBackend,
    private val pcmPlayer: (ParsedWavPcm16, ByteArray) -> Boolean = { _, _ -> false },
    private val nThreads: Int = defaultAdaptiveAudioThreads(),
) {
    private val lock = Any()
    private var nativeHandle: Long = 0L
    private var loadedAsrPath: String = ""
    private var loadedTtsPath: String = ""

    val configuredThreads: Int
        get() = nThreads.coerceIn(1, 8)

    fun inspectPacks(): InstalledAudioPacksStatus = AudioModelCatalog.inspectInstalledPacks(audioModelsDir)

    val isNativeEngineAvailable: Boolean
        get() = backend.isAvailable

    val hasActiveNativeSession: Boolean
        get() = synchronized(lock) { nativeHandle != 0L }

    /**
     * Lazily opens/reuses the native audio session handle for installed ASR/TTS packs so
     * [FullDuplexVoiceSession] shares zero-duplicate native weights (returns `0L` if not yet staged;
     * `nativeVadStep(0L, ...)` still runs cleanly via static VAD state).
     */
    fun getOrOpenSessionHandle(): Long {
        if (!backend.isAvailable) return 0L
        val packs = inspectPacks()
        val asrPath = packs.asrPackFile?.absolutePath.orEmpty()
        val ttsPath = packs.ttsPackFile?.absolutePath.orEmpty()
        if (asrPath.isEmpty() && ttsPath.isEmpty()) return 0L
        return synchronized(lock) {
            ensureSessionLocked(asrPath, ttsPath)
        }
    }

    private fun ensureSessionLocked(asrPath: String, ttsPath: String): Long {
        if (!backend.isAvailable) return 0L
        if (nativeHandle != 0L && loadedAsrPath == asrPath && loadedTtsPath == ttsPath) {
            return nativeHandle
        }
        if (nativeHandle != 0L) {
            runCatching { backend.close(nativeHandle) }
            nativeHandle = 0L
            loadedAsrPath = ""
            loadedTtsPath = ""
        }
        val effectiveThreads = nThreads.coerceIn(1, 8)
        val opened = runCatching {
            backend.open(asrPath, ttsPath, effectiveThreads)
        }.getOrDefault(0L)
        if (opened != 0L) {
            nativeHandle = opened
            loadedAsrPath = asrPath
            loadedTtsPath = ttsPath
            HardwareLeaseScheduler.recordCpuVoiceSessionActive(active = true, threads = effectiveThreads)
        }
        return opened
    }

    /**
     * Transcribes a local WAV/audio file (e.g. copied from Android SAF `ACTION_OPEN_DOCUMENT`)
     * using offline `Cohere Transcribe 2.0 Nano` (default `model_kind = 3`, with seamless BYOM 2B
     * and legacy `model_kind = 1` compatibility) via `libharmony_audio_engine.so`.
     *
     * Passes duration-aware bilingual hint (`"auto:ar"` / `"auto:en"`) plus optional `",verbatim"`
     * suffix matching `src_audio/q4_asr_cohere2.c` (`0` JNI ABI changes).
     */
    fun transcribeAudioFile(
        audioFile: File,
        displayName: String = audioFile.name,
        isArabicUi: Boolean = false,
        explicitLangHint: String = "auto",
        lastTurnWasArabic: Boolean = false,
        verbatim: Boolean = false,
        releaseAfterTranscribe: Boolean = false,
    ): ImportedAudioNoteResult {
        if (!audioFile.isFile || audioFile.length() <= 0L) {
            return ImportedAudioNoteResult(
                ok = false,
                displayName = displayName,
                error = "Selected audio file is empty or unreadable.",
            )
        }
        if (audioFile.length() > MAX_AUDIO_IMPORT_BYTES) {
            return ImportedAudioNoteResult(
                ok = false,
                displayName = displayName,
                error = "Audio file exceeds the 50 MB offline limit.",
            )
        }
        val packs = inspectPacks()
        val asrFile = packs.asrPackFile
        if (!packs.asrValid || asrFile == null) {
            return ImportedAudioNoteResult(
                ok = false,
                displayName = displayName,
                packMissing = true,
                error = "Download the optional Cohere Transcribe 2.0 Nano Voice Ears pack (280.6 MiB, Apache-2.0) to transcribe voice notes offline.",
            )
        }
        if (!backend.isAvailable) {
            return ImportedAudioNoteResult(
                ok = false,
                displayName = displayName,
                engineUnavailable = true,
                error = "Offline audio engine (${HarmonyAudioNative.NATIVE_LIB_NAME}) is not bundled in this build.",
            )
        }
        val ttsPath = packs.ttsPackFile?.absolutePath.orEmpty()
        val langHint = buildDurationAwareLangHint(
            explicitLangHint = explicitLangHint,
            isArabicUi = isArabicUi,
            lastTurnWasArabic = lastTurnWasArabic,
            verbatim = verbatim,
        )
        val rawJson = try {
            synchronized(lock) {
                val handle = ensureSessionLocked(asrFile.absolutePath, ttsPath)
                if (handle == 0L) {
                    return ImportedAudioNoteResult(
                        ok = false,
                        displayName = displayName,
                        engineUnavailable = true,
                        error = "Failed to initialize offline ASR session.",
                    )
                }
                backend.transcribeWav(handle, audioFile.absolutePath, langHint)
            }
        } finally {
            if (releaseAfterTranscribe) {
                releaseNativeSession()
            }
        }
        val parsed: AudioTranscriptionResult = HarmonyAudioNative.parseTranscriptionJson(rawJson)
        return if (parsed.ok && parsed.text.isNotBlank()) {
            val resolvedSegments = parsed.segments.ifEmpty {
                VoiceNoteSegmentSearch.synthesizeFallbackSegments(parsed.text, parsed.durationMs)
            }
            ImportedAudioNoteResult(
                ok = true,
                displayName = displayName,
                transcript = parsed.text,
                language = parsed.language.ifBlank { langHint },
                rtf = parsed.rtf,
                durationMs = parsed.durationMs,
                segments = resolvedSegments,
                audioFilePath = audioFile.absolutePath,
            )
        } else {
            ImportedAudioNoteResult(
                ok = false,
                displayName = displayName,
                error = parsed.error.ifBlank { "Offline transcription produced no speech text." },
            )
        }
    }

    /**
     * Synthesizes spoken text via offline `Audar-TTS-V1-Flash + NeuCodec` (`model_kind = 4`, 6
     * built-in synthetic voices) or `SILMA TTS v1 + Vocos 24 kHz` (`model_kind = 2`) + `AudioTrack`
     * when [neuralVoiceEnabled] is true and the pack + native library are ready; otherwise
     * seamlessly delegates to [onFallbackToSystemTts] with zero error UX.
     */
    fun speakOrFallback(
        text: String,
        neuralVoiceEnabled: Boolean,
        speed: Float = HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE,
        isArabicUi: Boolean = false,
        voicePreset: NeuralVoicePreset = NeuralVoicePreset.DEFAULT,
        onFallbackToSystemTts: (cleanedText: String) -> Unit,
    ): SpeechSynthesisOutcome {
        val cleaned = OfflineTtsController.stripMarkdownForSpeech(text)
        val langHint = buildTtsLangHint(cleaned, isArabicUi, voicePreset)
        if (cleaned.isBlank()) {
            return SpeechSynthesisOutcome(
                usedNeuralEngine = false,
                fellBackToSystemTts = false,
                languageHint = langHint,
            )
        }
        if (!neuralVoiceEnabled || !backend.isAvailable) {
            onFallbackToSystemTts(cleaned)
            return SpeechSynthesisOutcome(
                usedNeuralEngine = false,
                fellBackToSystemTts = true,
                languageHint = langHint,
            )
        }
        val packs = inspectPacks()
        val ttsFile = packs.ttsPackFile
        if (!packs.ttsValid || ttsFile == null) {
            onFallbackToSystemTts(cleaned)
            return SpeechSynthesisOutcome(
                usedNeuralEngine = false,
                fellBackToSystemTts = true,
                languageHint = langHint,
            )
        }

        scratchDir.mkdirs()
        val outWav = File(scratchDir, "neural_tts_${UUID.randomUUID().toString().take(8)}.wav")
        val asrPath = packs.asrPackFile?.absolutePath.orEmpty()
        val rc = synchronized(lock) {
            val handle = ensureSessionLocked(asrPath, ttsFile.absolutePath)
            if (handle == 0L) {
                HarmonyAudioNative.RC_INVALID_HANDLE
            } else {
                backend.synthesizeToWav(
                    handle = handle,
                    text = cleaned,
                    langHint = langHint,
                    outWavPath = outWav.absolutePath,
                    speed = HarmonyPreferences.clampSpeechRate(speed),
                )
            }
        }
        if (rc != HarmonyAudioNative.RC_OK || !outWav.isFile) {
            runCatching { outWav.delete() }
            onFallbackToSystemTts(cleaned)
            return SpeechSynthesisOutcome(
                usedNeuralEngine = false,
                fellBackToSystemTts = true,
                languageHint = langHint,
                error = "Neural TTS synthesis rc=$rc; fell back to system TTS",
            )
        }

        val wavBytes = runCatching { outWav.readBytes() }.getOrNull()
        val parsed = wavBytes?.let { parsePcm16Wav(it) }
        val played = if (wavBytes != null && parsed != null) {
            runCatching { pcmPlayer(parsed, wavBytes) }.getOrDefault(false)
        } else {
            false
        }
        runCatching { outWav.delete() }

        if (!played) {
            onFallbackToSystemTts(cleaned)
            return SpeechSynthesisOutcome(
                usedNeuralEngine = false,
                fellBackToSystemTts = true,
                languageHint = langHint,
                error = "AudioTrack playback unavailable; fell back to system TTS",
            )
        }
        return SpeechSynthesisOutcome(
            usedNeuralEngine = true,
            fellBackToSystemTts = false,
            languageHint = langHint,
            wavFilePath = outWav.absolutePath,
        )
    }

    /**
     * Immediately releases the native audio session (`nativeClose` -> `munmap` `.q4aud` weight files)
     * so audio packs impose **0 MB RAM overhead** during normal `Qwen4-35B-A3B` text/code usage
     * (critical on 12 GB phones). Idempotent and thread-safe.
     */
    fun releaseNativeSession() {
        stopActivePlayback()
        synchronized(lock) {
            if (nativeHandle != 0L) {
                runCatching { backend.close(nativeHandle) }
                nativeHandle = 0L
                loadedAsrPath = ""
                loadedTtsPath = ""
            }
            HardwareLeaseScheduler.recordCpuVoiceSessionActive(active = false, threads = 0)
        }
    }

    fun close() {
        releaseNativeSession()
    }

    companion object {
        const val MAX_AUDIO_IMPORT_BYTES: Long = 50L * 1024L * 1024L

        /**
         * Adaptive ARM64 CPU voice thread count (`GAP-A02`): reserves 2 cores for UI/AudioRecord/
         * Qwen4 orchestration and scales cleanly in `[4, 6]` (`6T` on 8-core Snapdragon SM8850,
         * matching certified `RTF 0.85–0.93` warm Audar-TTS performance).
         */
        fun defaultAdaptiveAudioThreads(
            availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        ): Int = (availableProcessors - 2).coerceIn(4, 6)

        private val activeTrackRef = AtomicReference<AudioTrack?>(null)

        /**
         * SAF `ACTION_OPEN_DOCUMENT` MIME types for zero-permission audio note import.
         */
        fun buildSafAudioPickerMimeTypes(): Array<String> = arrayOf(
            "audio/*",
            "audio/wav",
            "audio/x-wav",
            "audio/mpeg",
            "audio/mp4",
            "audio/ogg",
            "audio/flac",
        )

        fun detectLanguageHint(text: String, isArabicUi: Boolean): String = when {
            OfflineTtsController.containsArabicScript(text) -> "ar"
            text.any { it in 'A'..'Z' || it in 'a'..'z' } -> "en"
            isArabicUi -> "ar"
            else -> "en"
        }

        /**
         * Encodes language + selected synthetic voice preset (`demo_male_1..3` / `demo_female_1..3`)
         * into the existing `langHint` string (e.g. `"ar;voice=demo_male_1"`) with ZERO JNI ABI
         * changes (`JNI_COUNT = 9` frozen).
         */
        fun buildTtsLangHint(
            text: String,
            isArabicUi: Boolean,
            voicePreset: NeuralVoicePreset = NeuralVoicePreset.DEFAULT,
        ): String = "${detectLanguageHint(text, isArabicUi)};voice=${voicePreset.id}"

        /**
         * Builds the duration-aware bilingual `langHint` expected by `src_audio/q4_asr_cohere2.c`
         * with zero JNI ABI changes:
         * - Automatic bilingual mode emits `"auto:ar"` (when Arabic UI or last turn was Arabic) or
         *   `"auto:en"` (otherwise), letting native C use `<|unklang|>` on `>= 4.0 s` clips
         *   (`-5.83 pp` better AR-EN code-switching) while avoiding the `+2.29 pp` Nano short-clip
         *   (`< 4.0 s`) cross-language error!
         * - Appends `",verbatim"` only when [verbatim] is enabled (e.g. SAF voice-note / interview
         *   transcription); Live Full-Duplex Voice defaults to `clean` (strips `"uh"`, `"um"`, stutters).
         */
        fun buildDurationAwareLangHint(
            explicitLangHint: String = "auto",
            isArabicUi: Boolean = false,
            lastTurnWasArabic: Boolean = false,
            verbatim: Boolean = false,
        ): String {
            val rawLower = explicitLangHint.trim().lowercase(Locale.ROOT)
            val alreadyVerbatim = rawLower.endsWith(",verbatim")
            val baseRaw = rawLower.removeSuffix(",verbatim").removeSuffix(",clean").trim()
            val base = when {
                baseRaw == "ar" || baseRaw.startsWith("ar-") -> "ar"
                baseRaw == "en" || baseRaw.startsWith("en-") -> "en"
                baseRaw == "auto:ar" -> "auto:ar"
                baseRaw == "auto:en" -> "auto:en"
                baseRaw == "auto" || baseRaw.isEmpty() -> if (isArabicUi || lastTurnWasArabic) "auto:ar" else "auto:en"
                else -> if (isArabicUi || lastTurnWasArabic) "auto:ar" else "auto:en"
            }
            return if (verbatim || alreadyVerbatim) "$base,verbatim" else base
        }

        fun normalizeLangHint(
            rawHint: String,
            isArabicUi: Boolean,
            lastTurnWasArabic: Boolean = false,
            verbatim: Boolean = false,
        ): String = buildDurationAwareLangHint(
            explicitLangHint = rawHint,
            isArabicUi = isArabicUi,
            lastTurnWasArabic = lastTurnWasArabic,
            verbatim = verbatim,
        )

        /**
         * Pure-JVM RIFF/WAVE PCM16 parser validating headers safely before zero-permission `AudioTrack` output.
         */
        fun parsePcm16Wav(bytes: ByteArray): ParsedWavPcm16? {
            if (bytes.size < 44) return null
            if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") return null
            if (String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
            var offset = 12
            var audioFormat = -1
            var channels = 0
            var sampleRate = 0
            var bitsPerSample = 0
            var dataOffset = -1
            var dataLength = 0
            while (offset + 8 <= bytes.size) {
                val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
                val chunkSize = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (chunkSize < 0) return null
                val bodyStart = offset + 8
                val bodyEnd = bodyStart + chunkSize
                if (bodyEnd > bytes.size) return null
                if (chunkId == "fmt " && chunkSize >= 16) {
                    val bb = ByteBuffer.wrap(bytes, bodyStart, 16).order(ByteOrder.LITTLE_ENDIAN)
                    audioFormat = bb.short.toInt() and 0xFFFF
                    channels = bb.short.toInt() and 0xFFFF
                    sampleRate = bb.int
                    bb.int // byteRate
                    bb.short // blockAlign
                    bitsPerSample = bb.short.toInt() and 0xFFFF
                } else if (chunkId == "data") {
                    dataOffset = bodyStart
                    dataLength = chunkSize
                    break
                }
                offset = bodyEnd + (chunkSize and 1)
            }
            if (audioFormat != 1 || bitsPerSample != 16 || channels !in 1..2 || sampleRate !in 8_000..48_000) {
                return null
            }
            if (dataOffset < 0 || dataLength <= 0 || dataOffset + dataLength > bytes.size) {
                return null
            }
            return ParsedWavPcm16(
                sampleRateHz = sampleRate,
                channels = channels,
                bitsPerSample = bitsPerSample,
                dataOffset = dataOffset,
                dataLength = dataLength,
            )
        }

        /**
         * Copies a SAF-selected `content://` audio URI into app-private scratch storage with
         * strict 50 MB size capping and zero Android storage/mic permissions.
         */
        fun copySafAudioUriToTempFile(context: Context, uri: Uri, scratchDir: File): Pair<File, String>? {
            val resolver = context.contentResolver
            val displayName = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "voice_note.wav"

            val safeExt = displayName.substringAfterLast('.', "wav")
                .lowercase(Locale.ROOT)
                .filter { it.isLetterOrDigit() }
                .take(8)
                .ifBlank { "wav" }

            scratchDir.mkdirs()
            val outFile = File(scratchDir, "saf_audio_${UUID.randomUUID().toString().take(8)}.$safeExt")
            return try {
                var total = 0L
                val buf = ByteArray(32 * 1024)
                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_AUDIO_IMPORT_BYTES) {
                                runCatching { outFile.delete() }
                                return null
                            }
                            fos.write(buf, 0, n)
                        }
                    }
                } ?: return null
                if (total <= 0L) {
                    runCatching { outFile.delete() }
                    return null
                }
                outFile to displayName
            } catch (_: Throwable) {
                runCatching { outFile.delete() }
                null
            }
        }

        /**
         * Computes the PCM16 byte offset inside [parsed] corresponding to [startMs], aligned to
         * the exact frame boundary (`channels * 2` bytes) and clamped safely within `[0, dataLength]`.
         */
        fun computePcm16ByteOffsetForMs(parsed: ParsedWavPcm16, startMs: Long): Int {
            val frameBytes = (parsed.channels * (parsed.bitsPerSample / 8)).coerceAtLeast(2)
            val bytesPerSec = parsed.sampleRateHz.toLong() * frameBytes.toLong()
            if (bytesPerSec <= 0L || startMs <= 0L) return 0
            val rawOffset = ((startMs * bytesPerSec) / 1000L).coerceIn(0L, parsed.dataLength.toLong())
            return (rawOffset - (rawOffset % frameBytes)).toInt().coerceIn(0, parsed.dataLength)
        }

        /**
         * Zero-permission Android `AudioTrack` PCM16 WAV playback helper with clean barge-in stop
         * and optional [startOffsetMs] seek for clickable timestamped voice-note search (`AUD-02`).
         */
        fun playPcm16ViaAudioTrack(
            parsed: ParsedWavPcm16,
            wavBytes: ByteArray,
            startOffsetMs: Long = 0L,
        ): Boolean {
            stopActivePlayback()
            val channelMask = if (parsed.channels == 1) {
                AudioFormat.CHANNEL_OUT_MONO
            } else {
                AudioFormat.CHANNEL_OUT_STEREO
            }
            val minBuf = AudioTrack.getMinBufferSize(
                parsed.sampleRateHz,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(4096)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(parsed.sampleRateHz)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(channelMask)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            activeTrackRef.set(track)
            return try {
                track.play()
                val seekDelta = computePcm16ByteOffsetForMs(parsed, startOffsetMs)
                var pos = parsed.dataOffset + seekDelta
                val end = parsed.dataOffset + parsed.dataLength
                while (pos < end && activeTrackRef.get() === track) {
                    val chunk = minOf(minBuf, end - pos)
                    val written = track.write(wavBytes, pos, chunk)
                    if (written <= 0) break
                    pos += written
                }
                true
            } catch (_: Throwable) {
                false
            } finally {
                activeTrackRef.compareAndSet(track, null)
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }

        fun stopActivePlayback() {
            val prev = activeTrackRef.getAndSet(null)
            if (prev != null) {
                runCatching { prev.pause() }
                runCatching { prev.flush() }
                runCatching { prev.stop() }
                runCatching { prev.release() }
            }
        }

        fun createDefault(context: Context): OfflineAudioOrchestrator {
            val appCtx = context.applicationContext
            return OfflineAudioOrchestrator(
                audioModelsDir = AudioModelCatalog.audioModelsDir(appCtx),
                scratchDir = File(appCtx.cacheDir, "offline_audio"),
                backend = NativeHarmonyAudioBackend,
                pcmPlayer = { parsed, bytes -> playPcm16ViaAudioTrack(parsed, bytes) },
            )
        }
    }
}
