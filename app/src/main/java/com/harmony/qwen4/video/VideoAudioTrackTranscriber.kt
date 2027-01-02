// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.video

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.system.Os
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.NativeHarmonyAudioBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Single timestamped speech segment extracted from a local video's audio track.
 */
data class VideoAudioTranscriptSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

/**
 * Pure-JVM pause-segmented speech utterance slice ready for offline ASR transcription.
 */
data class SpeechUtteranceSlice(
    val startMs: Long,
    val endMs: Long,
    val samples: FloatArray,
)

/**
 * Compact, offline timestamped audio transcript result attached alongside visual video keyframes.
 */
data class VideoAudioTranscriptResult(
    val segments: List<VideoAudioTranscriptSegment>,
    val formattedBlock: String,
    val totalAudioDurationMs: Long,
    val truncatedByDurationCap: Boolean,
)

/**
 * Metadata for an owner-only (`0600`) temporary `16 kHz` mono PCM16 WAV extracted from a video's
 * audio track for v4.1 Audio-Visual analysis (`CED-Tiny` + `CAM++` + `LR-ASD` + per-turn ASR).
 */
data class ExtractedVideoWav(
    val wavFile: File,
    val durationMs: Long,
    val sampleCount: Long,
    val sampleRateHz: Int = VideoAudioTrackTranscriber.TARGET_SAMPLE_RATE_HZ,
    val truncatedByDurationCap: Boolean = false,
    val rms: Float = 0f,
)

/**
 * Parsed header layout of a RIFF/WAVE PCM16 file for zero-overhead random-access turn slicing.
 */
data class ParsedMonoPcm16WavHeader(
    val sampleRateHz: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val dataOffset: Long,
    val dataBytes: Long,
) {
    val frameBytes: Int
        get() = (channels * (bitsPerSample / 8)).coerceAtLeast(1)

    val totalFrames: Long
        get() = (dataBytes / frameBytes.toLong()).coerceAtLeast(0L)

    val durationMs: Long
        get() = if (sampleRateHz > 0) (totalFrames * 1_000L) / sampleRateHz.toLong() else 0L
}

/**
 * Configuration for lightweight pure-Kotlin RMS-energy VAD natural speech-pause splitting.
 * Splits extracted `16 kHz` mono PCM on natural speech pauses (`>= 400 ms` low-energy pause),
 * targeting `3–15 s` dialogue-turn utterances with a hard `25 s` fallback cap on uninterrupted
 * continuous speech (`< 5 ms` CPU, `+0 B` extra weights).
 */
data class SpeechPauseSegmentationConfig(
    val silenceRmsThreshold: Float = VideoAudioTrackTranscriber.DEFAULT_SILENCE_RMS_THRESHOLD,
    val frameMs: Int = VideoAudioTrackTranscriber.VAD_FRAME_MS,
    val minPauseMs: Int = VideoAudioTrackTranscriber.DEFAULT_MIN_PAUSE_MS,
    val longPauseSplitMs: Int = VideoAudioTrackTranscriber.DEFAULT_LONG_PAUSE_SPLIT_MS,
    val softDipPauseMs: Int = VideoAudioTrackTranscriber.DEFAULT_SOFT_DIP_PAUSE_MS,
    val minSpeechEmitMs: Int = VideoAudioTrackTranscriber.DEFAULT_MIN_SPEECH_EMIT_MS,
    val targetMinUtteranceMs: Int = VideoAudioTrackTranscriber.DEFAULT_TARGET_MIN_UTTERANCE_MS,
    val targetMaxUtteranceMs: Int = VideoAudioTrackTranscriber.DEFAULT_TARGET_MAX_UTTERANCE_MS,
    val hardMaxUtteranceMs: Int = VideoAudioTrackTranscriber.DEFAULT_HARD_MAX_UTTERANCE_MS,
)

/**
 * Constant-memory (`~1.6 MiB`) streaming RMS-energy VAD utterance splitter shared identically by
 * pure-JVM unit tests and Android's streaming `MediaExtractor` + `MediaCodec` pipeline.
 */
internal class StreamingPauseSegmenter(
    private val sampleRateHz: Int = VideoAudioTrackTranscriber.TARGET_SAMPLE_RATE_HZ,
    config: SpeechPauseSegmentationConfig = SpeechPauseSegmentationConfig(),
) {
    private val safeFrameMs = config.frameMs.coerceIn(10, 50)
    private val frameSamples = ((sampleRateHz * safeFrameMs) / 1_000).coerceAtLeast(80)
    private val silenceThreshold = config.silenceRmsThreshold.coerceAtLeast(0f)
    private val minPauseFrames = (config.minPauseMs.coerceAtLeast(safeFrameMs) + safeFrameMs - 1) / safeFrameMs
    private val longPauseFrames = (config.longPauseSplitMs.coerceAtLeast(config.minPauseMs) + safeFrameMs - 1) / safeFrameMs
    private val softDipPauseFrames = (config.softDipPauseMs.coerceAtLeast(safeFrameMs) + safeFrameMs - 1) / safeFrameMs
    private val minSpeechEmitMs = config.minSpeechEmitMs.coerceIn(safeFrameMs, 2_000)
    private val targetMinUtteranceMs = config.targetMinUtteranceMs.coerceIn(minSpeechEmitMs, 15_000)
    private val targetMaxUtteranceMs = config.targetMaxUtteranceMs.coerceIn(targetMinUtteranceMs, 25_000)
    private val hardMaxUtteranceMs = config.hardMaxUtteranceMs.coerceIn(targetMaxUtteranceMs, 60_000)
    private val hardMaxFrames = ((hardMaxUtteranceMs + safeFrameMs - 1) / safeFrameMs).coerceAtLeast(1)
    private val hardMaxSamples = hardMaxFrames * frameSamples

    // Single reusable bounded buffer (~1.6 MiB for 25s @ 16 kHz) — zero OOM on long videos.
    private val utteranceBuf = FloatArray(hardMaxSamples)
    private val frameRmsHistory = FloatArray(hardMaxFrames)
    private var utteranceLen: Int = 0
    private var utteranceFrames: Int = 0
    private var utteranceStartSample: Long = 0L
    private var lastSpeechEndInBuf: Int = 0
    private var trailingSilenceFrames: Int = 0
    private var inSpeech: Boolean = false

    private val frameScratch = FloatArray(frameSamples)
    private var frameScratchLen: Int = 0
    private var processedSamples: Long = 0L

    suspend fun feed(
        samples: FloatArray,
        offset: Int = 0,
        length: Int = samples.size - offset,
        onUtterance: suspend (SpeechUtteranceSlice) -> Unit,
    ) {
        var pos = offset.coerceAtLeast(0)
        val end = min(samples.size, pos + length.coerceAtLeast(0))
        while (pos < end) {
            val need = frameSamples - frameScratchLen
            val take = min(need, end - pos)
            System.arraycopy(samples, pos, frameScratch, frameScratchLen, take)
            frameScratchLen += take
            pos += take
            if (frameScratchLen == frameSamples) {
                val frameStart = processedSamples
                processedSamples += frameSamples.toLong()
                frameScratchLen = 0
                processFullFrame(frameScratch, frameStart, onUtterance)
            }
        }
    }

    suspend fun flush(onUtterance: suspend (SpeechUtteranceSlice) -> Unit) {
        if (frameScratchLen > 0) {
            val partialRms = VideoAudioTrackTranscriber.computeRms(frameScratch, frameScratchLen)
            val isSpeech = partialRms >= silenceThreshold
            val frameStart = processedSamples
            processedSamples += frameScratchLen.toLong()
            if (isSpeech) {
                if (!inSpeech) {
                    inSpeech = true
                    utteranceStartSample = frameStart
                    utteranceLen = 0
                    utteranceFrames = 0
                    lastSpeechEndInBuf = 0
                    trailingSilenceFrames = 0
                }
                val copyLen = min(frameScratchLen, hardMaxSamples - utteranceLen)
                if (copyLen > 0) {
                    System.arraycopy(frameScratch, 0, utteranceBuf, utteranceLen, copyLen)
                    utteranceLen += copyLen
                    lastSpeechEndInBuf = utteranceLen
                    trailingSilenceFrames = 0
                }
            }
            frameScratchLen = 0
        }
        emitActiveIfValid(onUtterance)
    }

    private suspend fun processFullFrame(
        frame: FloatArray,
        frameStartSample: Long,
        onUtterance: suspend (SpeechUtteranceSlice) -> Unit,
    ) {
        val rms = VideoAudioTrackTranscriber.computeRms(frame, frameSamples)
        val isSpeech = rms >= silenceThreshold

        if (!inSpeech) {
            if (!isSpeech) return
            inSpeech = true
            utteranceStartSample = frameStartSample
            utteranceLen = 0
            utteranceFrames = 0
            lastSpeechEndInBuf = 0
            trailingSilenceFrames = 0
        }

        // Append current 20 ms frame into the bounded utterance buffer
        System.arraycopy(frame, 0, utteranceBuf, utteranceLen, frameSamples)
        if (utteranceFrames < frameRmsHistory.size) {
            frameRmsHistory[utteranceFrames] = rms
        }
        utteranceLen += frameSamples
        utteranceFrames++

        if (isSpeech) {
            lastSpeechEndInBuf = utteranceLen
            trailingSilenceFrames = 0
        } else {
            trailingSilenceFrames++
        }

        val speechDurMs = samplesToMs(lastSpeechEndInBuf.toLong())

        // 1. Natural speech pause (>= 400 ms) inside target 3-15 s window -> crisp turn boundary!
        if (speechDurMs >= targetMinUtteranceMs && trailingSilenceFrames >= minPauseFrames) {
            emitActiveIfValid(onUtterance)
            return
        }

        // 2. Short turn (< 3 s) followed by clear inter-speaker silence (>= 800 ms) -> split cleanly!
        if (speechDurMs < targetMinUtteranceMs && trailingSilenceFrames >= longPauseFrames) {
            emitActiveIfValid(onUtterance)
            return
        }

        // 3. Longer utterance (>= 15 s) hitting even a brief low-energy dip (>= 200 ms) -> split!
        if (speechDurMs >= targetMaxUtteranceMs && trailingSilenceFrames >= softDipPauseFrames) {
            emitActiveIfValid(onUtterance)
            return
        }

        // 4. Hard fallback cap (25 s) on uninterrupted continuous speech: split at lowest-energy
        //    micro-dip in the last 2 seconds (or exact 25 s if energy is flat) without losing audio.
        if (utteranceLen + frameSamples > hardMaxSamples) {
            emitAtHardCap(onUtterance)
        }
    }

    private suspend fun emitActiveIfValid(onUtterance: suspend (SpeechUtteranceSlice) -> Unit) {
        if (!inSpeech) return
        val emitLen = lastSpeechEndInBuf.coerceIn(0, utteranceLen)
        val durMs = samplesToMs(emitLen.toLong())
        if (emitLen > 0 && durMs >= minSpeechEmitMs) {
            val startMs = samplesToMs(utteranceStartSample)
            val endMs = samplesToMs(utteranceStartSample + emitLen.toLong())
            onUtterance(
                SpeechUtteranceSlice(
                    startMs = startMs,
                    endMs = endMs,
                    samples = utteranceBuf.copyOf(emitLen),
                ),
            )
        }
        resetActive()
    }

    private suspend fun emitAtHardCap(onUtterance: suspend (SpeechUtteranceSlice) -> Unit) {
        val totalFrames = utteranceFrames.coerceAtLeast(1)
        val searchWindowFrames = min(totalFrames / 4, (2_000 / safeFrameMs).coerceAtLeast(1))
        val searchStart = (totalFrames - searchWindowFrames).coerceAtLeast(1)

        var meanRms = 0f
        for (i in searchStart until totalFrames) {
            meanRms += frameRmsHistory[i]
        }
        meanRms /= (totalFrames - searchStart).coerceAtLeast(1).toFloat()

        var minIdx = totalFrames
        var minRms = Float.MAX_VALUE
        for (i in searchStart until totalFrames) {
            val r = frameRmsHistory[i]
            if (r < minRms) {
                minRms = r
                minIdx = i
            }
        }

        val splitFrames = if (minIdx < totalFrames && minRms < meanRms * 0.70f) minIdx else totalFrames
        val splitSamples = (splitFrames * frameSamples).coerceIn(frameSamples, utteranceLen)
        val emitEnd = min(lastSpeechEndInBuf, splitSamples).coerceAtLeast(frameSamples)
        val startMs = samplesToMs(utteranceStartSample)
        val endMs = samplesToMs(utteranceStartSample + emitEnd.toLong())
        onUtterance(
            SpeechUtteranceSlice(
                startMs = startMs,
                endMs = endMs,
                samples = utteranceBuf.copyOf(emitEnd),
            ),
        )

        val remainingSamples = utteranceLen - splitSamples
        if (remainingSamples > 0) {
            System.arraycopy(utteranceBuf, splitSamples, utteranceBuf, 0, remainingSamples)
            val remainingFrames = totalFrames - splitFrames
            for (i in 0 until remainingFrames) {
                frameRmsHistory[i] = frameRmsHistory[splitFrames + i]
            }
            utteranceStartSample += splitSamples.toLong()
            utteranceLen = remainingSamples
            utteranceFrames = remainingFrames
            lastSpeechEndInBuf = (lastSpeechEndInBuf - splitSamples).coerceAtLeast(0)
            if (lastSpeechEndInBuf == 0) {
                resetActive()
            } else {
                trailingSilenceFrames = ((remainingSamples - lastSpeechEndInBuf) / frameSamples).coerceAtLeast(0)
            }
        } else {
            resetActive()
        }
    }

    private fun resetActive() {
        inSpeech = false
        utteranceLen = 0
        utteranceFrames = 0
        lastSpeechEndInBuf = 0
        trailingSilenceFrames = 0
    }

    private fun samplesToMs(sampleCount: Long): Long =
        (sampleCount * 1_000L) / sampleRateHz.toLong()
}

/**
 * 100% offline, zero-extra-download (`+0 B`) audio-track extractor & natural speech-pause
 * transcript grounder for local MP4/MKV/WebM/MOV videos.
 *
 * Architecture & Safety Guarantees:
 * - Uses Android's built-in `MediaExtractor` + `MediaCodec` to decode any audio track into
 *   streaming `16 kHz` mono float PCM (`~1.6 MiB` constant utterance buffer — zero OOM even on
 *   10-minute clips!).
 * - Splits on natural speech pauses via lightweight pure-Kotlin RMS-energy VAD (`>= 400 ms`
 *   low-energy pause, targeting `3–15 s` turn-aligned dialogue segments with a hard `25 s`
 *   fallback cap on continuous speech, `< 5 ms` CPU) so two-speaker clips produce crisp
 *   turn-aligned timestamps (`[00:01–00:06] ...`, `[00:07–00:12] ...`) paired directly with
 *   `[MM:SS]` visual keyframes!
 * - Strictly caps extraction to [DEFAULT_MAX_DURATION_SEC] (`10 min`), skips silent tracks,
 *   releases codecs unconditionally in `finally`, and returns `null` gracefully on silent /
 *   audio-less / corrupt videos.
 * - Accepts any pluggable `suspend (FloatArray, Int) -> String?` offline transcriber and ships a
 *   clean adapter [createOrchestratorTranscriber] wired directly to Harmony's already-installed
 *   [OfflineAudioOrchestrator] (`Cohere Transcribe 2.0`).
 */
object VideoAudioTrackTranscriber {

    const val TARGET_SAMPLE_RATE_HZ: Int = 16_000
    const val VAD_FRAME_MS: Int = 20
    const val DEFAULT_MIN_PAUSE_MS: Int = 400
    const val DEFAULT_LONG_PAUSE_SPLIT_MS: Int = 800
    const val DEFAULT_SOFT_DIP_PAUSE_MS: Int = 200
    const val DEFAULT_MIN_SPEECH_EMIT_MS: Int = 200
    const val DEFAULT_TARGET_MIN_UTTERANCE_MS: Int = 3_000
    const val DEFAULT_TARGET_MAX_UTTERANCE_MS: Int = 15_000
    const val DEFAULT_HARD_MAX_UTTERANCE_MS: Int = 25_000
    const val DEFAULT_CHUNK_DURATION_SEC: Int = 25
    const val DEFAULT_MAX_DURATION_SEC: Int = 600 // 10 minutes max cap
    const val DEFAULT_SILENCE_RMS_THRESHOLD: Float = 0.003f
    const val MAX_TRANSCRIPT_CHARS: Int = 6_000
    const val WAV_HEADER_BYTES: Int = 44
    private const val MODE_OWNER_RW_0600: Int = 0x180 // octal 0600
    internal const val MAX_DECODER_STALL_POLLS: Int = 400

    /**
     * Enforces owner-only read/write permissions (`0600`) on a temporary WAV file both on Android
     * (`Os.chmod`) and on pure-JVM hosts (`File.setReadable`/`setWritable` owner-only).
     */
    fun applyOwnerOnlyPermissions0600(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
        runCatching {
            Os.chmod(file.absolutePath, MODE_OWNER_RW_0600)
        }
    }

    private fun buildPcm16MonoWavHeader(dataBytes: Long, sampleRateHz: Int): ByteArray {
        val sr = sampleRateHz.coerceIn(8_000, 96_000)
        val clampedData = dataBytes.coerceIn(0L, 0x7FFF_FF00L)
        val riffSize = (36L + clampedData).toInt()
        val byteRate = sr * 2
        val bb = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bb.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        bb.putInt(riffSize)
        bb.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        bb.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        bb.putInt(16) // PCM fmt chunk size
        bb.putShort(1) // PCM format tag
        bb.putShort(1) // mono
        bb.putInt(sr)
        bb.putInt(byteRate)
        bb.putShort(2) // block align (1 ch * 16 bit)
        bb.putShort(16) // bits per sample
        bb.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        bb.putInt(clampedData.toInt())
        return bb.array()
    }

    /**
     * Writes `16 kHz` mono PCM16 samples to [wavFile] with a canonical 44-byte RIFF/WAVE header
     * and owner-only `0600` permissions.
     */
    fun writePcm16kMonoWav0600(
        pcm16: ShortArray,
        wavFile: File,
        sampleRateHz: Int = TARGET_SAMPLE_RATE_HZ,
    ): File {
        wavFile.parentFile?.mkdirs()
        if (!wavFile.exists()) {
            runCatching { wavFile.createNewFile() }
        }
        // Restrict permissions to owner-only 0600 BEFORE writing any voice PCM bytes (#210).
        applyOwnerOnlyPermissions0600(wavFile)
        val dataBytes = pcm16.size.toLong() * 2L
        val header = buildPcm16MonoWavHeader(dataBytes, sampleRateHz)
        val chunkBytes = ByteArray(16_384)
        FileOutputStream(wavFile).use { fos ->
            BufferedOutputStream(fos, 32_768).use { bos ->
                bos.write(header)
                var idx = 0
                while (idx < pcm16.size) {
                    var outPos = 0
                    while (idx < pcm16.size && outPos + 1 < chunkBytes.size) {
                        val s = pcm16[idx++].toInt()
                        chunkBytes[outPos++] = (s and 0xFF).toByte()
                        chunkBytes[outPos++] = ((s ushr 8) and 0xFF).toByte()
                    }
                    bos.write(chunkBytes, 0, outPos)
                }
                bos.flush()
            }
        }
        applyOwnerOnlyPermissions0600(wavFile)
        return wavFile
    }

    /**
     * Resamples (if needed) and writes normalized float PCM samples to a `0600` `16 kHz` mono
     * PCM16 WAV file.
     */
    fun writeFloatPcmToWav0600(
        samples: FloatArray,
        wavFile: File,
        sampleRateHz: Int = TARGET_SAMPLE_RATE_HZ,
    ): File {
        val mono16k = resampleMonoToTargetRate(samples, sampleRateHz, TARGET_SAMPLE_RATE_HZ)
        return writePcm16kMonoWav0600(floatToPcm16(mono16k), wavFile, TARGET_SAMPLE_RATE_HZ)
    }

    /**
     * Parses a RIFF/WAVE PCM16 header (handling arbitrary chunk order such as `LIST`/`JUNK`) so
     * callers can seek directly to arbitrary `[startMs, endMs]` speech or visual-burst windows
     * without loading the entire WAV file into memory.
     */
    fun parseMonoPcm16WavHeader(wavFile: File): ParsedMonoPcm16WavHeader? {
        if (!wavFile.isFile || wavFile.length() < WAV_HEADER_BYTES.toLong()) return null
        return runCatching {
            RandomAccessFile(wavFile, "r").use { raf ->
                val fileLen = raf.length()
                val riff = ByteArray(12)
                if (raf.read(riff) != 12) return@use null
                if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                    String(riff, 8, 4, Charsets.US_ASCII) != "WAVE"
                ) {
                    return@use null
                }
                var audioFormat = 0
                var channels = 0
                var sampleRate = 0
                var bitsPerSample = 0
                var dataOffset = -1L
                var dataBytes = 0L
                val chunkHdr = ByteArray(8)
                var pos = 12L
                while (pos + 8L <= fileLen) {
                    raf.seek(pos)
                    if (raf.read(chunkHdr) != 8) break
                    val tag = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                    val chunkSize = ByteBuffer.wrap(chunkHdr, 4, 4)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .int.toLong() and 0xFFFF_FFFFL
                    val bodyStart = pos + 8L
                    if (tag == "fmt " && chunkSize >= 16L && bodyStart + 16L <= fileLen) {
                        val fmt = ByteArray(16)
                        raf.readFully(fmt)
                        val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        audioFormat = bb.short.toInt() and 0xFFFF
                        channels = bb.short.toInt() and 0xFFFF
                        sampleRate = bb.int
                        bb.int // byteRate
                        bb.short // blockAlign
                        bitsPerSample = bb.short.toInt() and 0xFFFF
                    } else if (tag == "data") {
                        dataOffset = bodyStart
                        dataBytes = min(chunkSize, (fileLen - bodyStart).coerceAtLeast(0L))
                        break
                    }
                    val paddedSize = chunkSize + (chunkSize and 1L)
                    if (paddedSize < 0L || bodyStart + paddedSize <= pos) break
                    pos = bodyStart + paddedSize
                }
                if (audioFormat != 1 || channels !in 1..8 || sampleRate !in 8_000..192_000 ||
                    bitsPerSample != 16 || dataOffset < 0L || dataBytes <= 0L
                ) {
                    return@use null
                }
                ParsedMonoPcm16WavHeader(
                    sampleRateHz = sampleRate,
                    channels = channels,
                    bitsPerSample = bitsPerSample,
                    dataOffset = dataOffset,
                    dataBytes = dataBytes,
                )
            }
        }.getOrNull()
    }

    private const val MAX_WAV_WINDOW_FRAMES: Long = 6_000_000L // 6M frames (~12 MB ShortArray max; >=60s @ 96kHz, 375s @ 16kHz)

    internal fun msToFrameClamped(ms: Long, sampleRateHz: Int, totalFrames: Long): Long {
        if (ms <= 0L || totalFrames <= 0L || sampleRateHz <= 0) return 0L
        val rate = sampleRateHz.toLong()
        val sec = ms / 1_000L
        val remMs = ms % 1_000L
        // Overflow-safe check before `sec * rate` (e.g., when caller passes Long.MAX_VALUE for EOF)
        if (sec > Long.MAX_VALUE / rate || sec > (totalFrames / rate) + 1L) {
            return totalFrames
        }
        val baseFrames = sec * rate
        val fracFrames = (remMs * rate) / 1_000L
        if (baseFrames > totalFrames - fracFrames) return totalFrames
        return (baseFrames + fracFrames).coerceIn(0L, totalFrames)
    }

    /**
     * Reads only the `[startMs, endMs]` PCM16 mono window from [wavFile] via direct `RandomAccessFile`
     * seek with overflow-safe `Long` frame math and bounded chunked downmixing (`0` whole-file or
     * multi-GB buffer allocation). Downmixes multi-channel PCM16 to mono if needed.
     */
    fun readWavPcm16WindowShortArray(
        wavFile: File,
        startMs: Long,
        endMs: Long,
    ): ShortArray {
        val hdr = parseMonoPcm16WavHeader(wavFile) ?: return ShortArray(0)
        val totalFrames = hdr.totalFrames
        if (totalFrames <= 0L) return ShortArray(0)
        val safeStartMs = startMs.coerceAtLeast(0L)
        val safeEndMs = endMs.coerceAtLeast(safeStartMs)
        val startFrame = msToFrameClamped(safeStartMs, hdr.sampleRateHz, totalFrames)
        val endFrame = msToFrameClamped(safeEndMs, hdr.sampleRateHz, totalFrames).coerceAtLeast(startFrame)
        val frameCount = (endFrame - startFrame)
            .coerceAtMost(MAX_WAV_WINDOW_FRAMES)
            .coerceAtMost(Int.MAX_VALUE.toLong() / hdr.frameBytes.toLong())
            .toInt()
        if (frameCount <= 0) return ShortArray(0)
        return runCatching {
            val out = ShortArray(frameCount)
            val chunkFrames = (65_536 / hdr.frameBytes).coerceAtLeast(1)
            val buf = ByteArray(chunkFrames * hdr.frameBytes)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            var outIdx = 0
            RandomAccessFile(wavFile, "r").use { raf ->
                raf.seek(hdr.dataOffset + startFrame * hdr.frameBytes.toLong())
                var remainingFrames = frameCount
                while (remainingFrames > 0) {
                    val wantFrames = min(remainingFrames, chunkFrames)
                    val wantBytes = wantFrames * hdr.frameBytes
                    var readBytes = 0
                    while (readBytes < wantBytes) {
                        val n = raf.read(buf, readBytes, wantBytes - readBytes)
                        if (n <= 0) break
                        readBytes += n
                    }
                    val gotFrames = readBytes / hdr.frameBytes
                    if (gotFrames <= 0) break
                    bb.position(0)
                    if (hdr.channels == 1) {
                        for (i in 0 until gotFrames) out[outIdx++] = bb.short
                    } else {
                        val ch = hdr.channels
                        for (f in 0 until gotFrames) {
                            var sum = 0
                            for (c in 0 until ch) sum += bb.short.toInt()
                            out[outIdx++] = (sum / ch).coerceIn(-32768, 32767).toShort()
                        }
                    }
                    remainingFrames -= gotFrames
                    if (gotFrames < wantFrames) break
                }
            }
            if (outIdx == frameCount) out else out.copyOf(outIdx)
        }.getOrElse { ShortArray(0) }
    }

    /**
     * Reads only the `[startMs, endMs]` window from [wavFile] as normalized `16 kHz` mono float PCM.
     */
    fun readWavPcm16WindowFloat(
        wavFile: File,
        startMs: Long,
        endMs: Long,
    ): FloatArray {
        val hdr = parseMonoPcm16WavHeader(wavFile) ?: return FloatArray(0)
        val pcm16 = readWavPcm16WindowShortArray(wavFile, startMs, endMs)
        if (pcm16.isEmpty()) return FloatArray(0)
        val mono = FloatArray(pcm16.size) { i -> (pcm16[i].toFloat() / 32768f).coerceIn(-1f, 1f) }
        return resampleMonoToTargetRate(mono, hdr.sampleRateHz, TARGET_SAMPLE_RATE_HZ)
    }

    /**
     * Transcribes explicit diarized turn windows `[startMs, endMs]` directly from an extracted
     * `16 kHz` PCM WAV file, sub-chunking any turn longer than [maxWindowMs] (`25 s`), skipping
     * silent windows, propagating [CancellationException], and preserving exact turn alignment.
     */
    suspend fun transcribeWavTimeWindows(
        wavFile: File,
        windowsMs: List<Pair<Long, Long>>,
        maxWindowMs: Long = DEFAULT_HARD_MAX_UTTERANCE_MS.toLong(),
        silenceRmsThreshold: Float = DEFAULT_SILENCE_RMS_THRESHOLD,
        transcriber: suspend (FloatArray, Int) -> String?,
    ): List<VideoAudioTranscriptSegment> {
        if (windowsMs.isEmpty() || !wavFile.isFile) return emptyList()
        val safeMaxWindowMs = maxWindowMs.coerceIn(5_000L, 60_000L)
        val out = ArrayList<VideoAudioTranscriptSegment>(windowsMs.size)
        for ((rawStart, rawEnd) in windowsMs) {
            currentCoroutineContext().ensureActive()
            val startMs = rawStart.coerceAtLeast(0L)
            val endMs = rawEnd.coerceAtLeast(startMs)
            if (endMs <= startMs) continue
            val parts = ArrayList<String>()
            var cursor = startMs
            while (cursor < endMs) {
                currentCoroutineContext().ensureActive()
                val sliceEnd = min(endMs, cursor + safeMaxWindowMs)
                val samples = readWavPcm16WindowFloat(wavFile, cursor, sliceEnd)
                if (samples.isNotEmpty() && computeRms(samples) >= silenceRmsThreshold) {
                    val text = try {
                        transcriber(samples, TARGET_SAMPLE_RATE_HZ)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        parts += text
                    }
                }
                cursor = sliceEnd
            }
            val joined = parts.joinToString(" ").trim()
            if (joined.isNotEmpty()) {
                out += VideoAudioTranscriptSegment(
                    startMs = startMs,
                    endMs = endMs,
                    text = joined,
                )
            }
        }
        return out
    }

    /**
     * Pure-JVM bounded stall guard ensuring corrupt/wedged `MediaCodec` streams exit cleanly
     * regardless of whether `inputDone` (EOS) was reached (prevents pre-EOS infinite loops).
     */
    internal class DecoderStallGuard(
        private val maxConsecutiveStalls: Int = MAX_DECODER_STALL_POLLS,
    ) {
        var consecutiveStalls: Int = 0
            private set

        fun recordIteration(madeProgress: Boolean): Boolean {
            if (madeProgress) {
                consecutiveStalls = 0
                return false
            }
            consecutiveStalls++
            return consecutiveStalls >= maxConsecutiveStalls.coerceAtLeast(1)
        }
    }

    /**
     * Pure-JVM RMS amplitude computation over normalized `[-1f, 1f]` PCM samples for silence gating.
     */
    fun computeRms(samples: FloatArray, length: Int = samples.size): Float {
        val n = length.coerceIn(0, samples.size)
        if (n == 0) return 0f
        var sumSq = 0.0
        for (i in 0 until n) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / n.toDouble()).toFloat()
    }

    /**
     * Converts normalized `[-1f, 1f]` float PCM samples into signed 16-bit PCM for native ASR.
     */
    fun floatToPcm16(samples: FloatArray, length: Int = samples.size): ShortArray {
        val n = length.coerceIn(0, samples.size)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val clamped = samples[i].coerceIn(-1f, 1f)
            out[i] = (clamped * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /**
     * Pure-JVM decoder converting raw `MediaCodec` PCM output bytes (`PCM_16BIT`, `PCM_24BIT_PACKED`,
     * `PCM_32BIT`, `PCM_FLOAT`, or `PCM_8BIT`, `1..8` channels) into downmixed mono normalized
     * `[-1f, 1f]` float samples.
     */
    fun decodePcmBytesToMonoFloat(
        rawBytes: ByteArray,
        pcmEncoding: Int = AudioFormat.ENCODING_PCM_16BIT,
        channels: Int = 1,
    ): FloatArray {
        val ch = channels.coerceIn(1, 8)
        if (rawBytes.isEmpty()) return FloatArray(0)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val frameBytes = ch * 4
                val frameCount = rawBytes.size / frameBytes
                if (frameCount <= 0) return FloatArray(0)
                val bb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
                val out = FloatArray(frameCount)
                val invCh = 1f / ch.toFloat()
                for (f in 0 until frameCount) {
                    var sum = 0f
                    for (c in 0 until ch) {
                        val v = bb.float
                        if (v.isFinite()) sum += v
                    }
                    out[f] = (sum * invCh).coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val frameBytes = ch * 3
                val frameCount = rawBytes.size / frameBytes
                if (frameCount <= 0) return FloatArray(0)
                val out = FloatArray(frameCount)
                val invScale = 1.0 / (8_388_608.0 * ch.toDouble())
                var idx = 0
                for (f in 0 until frameCount) {
                    var sum = 0L
                    for (c in 0 until ch) {
                        val b0 = rawBytes[idx].toInt() and 0xFF
                        val b1 = rawBytes[idx + 1].toInt() and 0xFF
                        val b2 = rawBytes[idx + 2].toInt() // sign-extended MSB
                        idx += 3
                        val s24 = (b2 shl 16) or (b1 shl 8) or b0
                        sum += s24.toLong()
                    }
                    out[f] = (sum.toDouble() * invScale).toFloat().coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                val frameBytes = ch * 4
                val frameCount = rawBytes.size / frameBytes
                if (frameCount <= 0) return FloatArray(0)
                val bb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
                val out = FloatArray(frameCount)
                val invScale = 1.0 / (2_147_483_648.0 * ch.toDouble())
                for (f in 0 until frameCount) {
                    var sum = 0L
                    for (c in 0 until ch) {
                        sum += bb.int.toLong()
                    }
                    out[f] = (sum.toDouble() * invScale).toFloat().coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val frameCount = rawBytes.size / ch
                if (frameCount <= 0) return FloatArray(0)
                val out = FloatArray(frameCount)
                val invCh = 1f / ch.toFloat()
                var idx = 0
                for (f in 0 until frameCount) {
                    var sum = 0f
                    for (c in 0 until ch) {
                        val u8 = rawBytes[idx++].toInt() and 0xFF
                        sum += (u8 - 128) / 128f
                    }
                    out[f] = (sum * invCh).coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_16BIT -> {
                val frameBytes = ch * 2
                val frameCount = rawBytes.size / frameBytes
                if (frameCount <= 0) return FloatArray(0)
                val bb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
                val out = FloatArray(frameCount)
                val invScale = 1f / (32768f * ch.toFloat())
                for (f in 0 until frameCount) {
                    var sum = 0f
                    for (c in 0 until ch) {
                        sum += bb.short.toFloat()
                    }
                    out[f] = (sum * invScale).coerceIn(-1f, 1f)
                }
                out
            }
            else -> FloatArray(0)
        }
    }

    /**
     * Stateful fractional linear resampler carrying sub-sample phase and boundary sample across
     * decoded AAC/Opus frames so long streams have zero cumulative sample-rate timing drift (#210).
     */
    internal class StreamingLinearResampler(
        private val targetSampleRateHz: Int = TARGET_SAMPLE_RATE_HZ,
    ) {
        private var lastSrcRateHz: Int = -1
        private var pos: Double = 0.0
        private var prevSample: Float = 0f
        private var hasPrevSample: Boolean = false

        fun process(monoSamples: FloatArray, inputSampleRateHz: Int): FloatArray {
            if (monoSamples.isEmpty()) return FloatArray(0)
            val srcRate = inputSampleRateHz.coerceIn(8_000, 192_000)
            val dstRate = targetSampleRateHz.coerceIn(8_000, 48_000)
            if (srcRate != lastSrcRateHz) {
                lastSrcRateHz = srcRate
                pos = 0.0
                hasPrevSample = false
            }
            if (srcRate == dstRate) {
                prevSample = monoSamples[monoSamples.lastIndex]
                hasPrevSample = true
                return monoSamples
            }
            val step = srcRate.toDouble() / dstRate.toDouble()
            val n = monoSamples.size
            val maxPos = (n - 1).toDouble()
            val cap = (((n.toDouble() - pos) / step) + 2.0).toInt().coerceAtLeast(1)
            val out = FloatArray(cap)
            var outCount = 0
            while (pos <= maxPos) {
                val sample = if (pos < 0.0) {
                    val frac = (pos + 1.0).toFloat().coerceIn(0f, 1f)
                    if (hasPrevSample) prevSample * (1f - frac) + monoSamples[0] * frac else monoSamples[0]
                } else {
                    val i0 = pos.toInt().coerceIn(0, n - 1)
                    val i1 = (i0 + 1).coerceAtMost(n - 1)
                    val frac = (pos - i0.toDouble()).toFloat()
                    monoSamples[i0] * (1f - frac) + monoSamples[i1] * frac
                }
                if (outCount < out.size) {
                    out[outCount++] = sample
                }
                pos += step
            }
            prevSample = monoSamples[n - 1]
            hasPrevSample = true
            pos -= n.toDouble()
            return if (outCount == out.size) out else out.copyOf(outCount)
        }
    }

    /**
     * Pure-JVM linear resampler converting mono float PCM from any source rate (`8..192 kHz`) to
     * `16 kHz` mono PCM (`TARGET_SAMPLE_RATE_HZ`). Zero-copy when already at target rate.
     */
    fun resampleMonoToTargetRate(
        monoSamples: FloatArray,
        inputSampleRateHz: Int,
        targetSampleRateHz: Int = TARGET_SAMPLE_RATE_HZ,
    ): FloatArray {
        require(inputSampleRateHz in 8_000..192_000) {
            "Unsupported input sample rate: $inputSampleRateHz Hz (expected 8000..192000 Hz)"
        }
        require(targetSampleRateHz in 8_000..48_000) {
            "Unsupported target sample rate: $targetSampleRateHz Hz (expected 8000..48000 Hz)"
        }
        if (monoSamples.isEmpty()) return FloatArray(0)
        val srcRate = inputSampleRateHz
        val dstRate = targetSampleRateHz
        if (srcRate == dstRate) return monoSamples
        val outLen = ((monoSamples.size.toLong() * dstRate.toLong()) / srcRate.toLong()).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val lastIdx = monoSamples.lastIndex
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, lastIdx)
            val idx1 = (idx0 + 1).coerceAtMost(lastIdx)
            val frac = (srcPos - idx0).toFloat()
            out[i] = monoSamples[idx0] * (1f - frac) + monoSamples[idx1] * frac
        }
        return out
    }

    /**
     * Pure-JVM helper downmixing interleaved multi-channel float samples (`1..8` ch) to mono and
     * resampling cleanly to `16 kHz`.
     */
    fun downmixAndResampleTo16kMono(
        interleavedSamples: FloatArray,
        inputSampleRateHz: Int,
        inputChannels: Int,
    ): FloatArray {
        require(inputChannels in 1..8) {
            "Unsupported input channel count: $inputChannels (expected 1..8)"
        }
        val ch = inputChannels
        if (interleavedSamples.isEmpty()) return FloatArray(0)
        val mono = if (ch == 1) {
            interleavedSamples
        } else {
            val frames = interleavedSamples.size / ch
            if (frames <= 0) return FloatArray(0)
            val m = FloatArray(frames)
            val invCh = 1f / ch.toFloat()
            var p = 0
            for (f in 0 until frames) {
                var sum = 0f
                for (c in 0 until ch) sum += interleavedSamples[p++]
                m[f] = (sum * invCh).coerceIn(-1f, 1f)
            }
            m
        }
        return resampleMonoToTargetRate(mono, inputSampleRateHz, TARGET_SAMPLE_RATE_HZ)
    }

    /**
     * Pure-JVM natural speech-pause splitter returning turn-aligned [SpeechUtteranceSlice] spans
     * (`3–15 s` target split on `>= 400 ms` pauses, hard `25 s` fallback cap on continuous speech).
     */
    suspend fun segmentSpeechUtterances(
        samples: FloatArray,
        sampleRateHz: Int = TARGET_SAMPLE_RATE_HZ,
        config: SpeechPauseSegmentationConfig = SpeechPauseSegmentationConfig(),
    ): List<SpeechUtteranceSlice> {
        if (samples.isEmpty()) return emptyList()
        val mono16k = resampleMonoToTargetRate(samples, sampleRateHz, TARGET_SAMPLE_RATE_HZ)
        if (mono16k.isEmpty()) return emptyList()
        val out = ArrayList<SpeechUtteranceSlice>()
        val segmenter = StreamingPauseSegmenter(sampleRateHz = TARGET_SAMPLE_RATE_HZ, config = config)
        segmenter.feed(mono16k) { slice -> out += slice }
        segmenter.flush { slice -> out += slice }
        return out
    }

    /**
     * Formats timestamped audio segments into a compact grounding block:
     * ```
     * [Audio transcript]
     * [00:01–00:06] First speaker turn...
     * [00:07–00:12] Second speaker turn...
     * ```
     */
    fun formatTranscriptBlock(
        segments: List<VideoAudioTranscriptSegment>,
        totalDurationMs: Long = 0L,
        truncatedByDurationCap: Boolean = false,
        maxChars: Int = MAX_TRANSCRIPT_CHARS,
    ): String {
        val nonEmpty = segments.filter { it.text.isNotBlank() }
        if (nonEmpty.isEmpty()) return ""
        val maxEndMs = maxOf(totalDurationMs, nonEmpty.maxOf { it.endMs })
        val useHours = maxEndMs >= 3_600_000L
        val safeMaxChars = maxChars.coerceAtLeast(128)
        return buildString {
            append("[Audio transcript]")
            var charTruncated = false
            for (seg in nonEmpty) {
                val startLbl = VideoTimelineFormatter.formatTimestampMs(seg.startMs, forceHours = useHours)
                val endLbl = VideoTimelineFormatter.formatTimestampMs(seg.endMs, forceHours = useHours)
                val cleanText = seg.text.trim().replace(Regex("\\s+"), " ")
                val line = "\n[$startLbl–$endLbl] $cleanText"
                if (length + line.length > safeMaxChars) {
                    val remaining = safeMaxChars - length - 2
                    if (remaining > 20) {
                        append(line.take(remaining).trimEnd())
                        append('…')
                    }
                    charTruncated = true
                    break
                }
                append(line)
            }
            if (truncatedByDurationCap && !charTruncated) {
                val capLbl = VideoTimelineFormatter.formatTimestampMs(totalDurationMs, forceHours = useHours)
                val note = "\n[Audio transcript capped at $capLbl]"
                if (length + note.length <= safeMaxChars) {
                    append(note)
                }
            }
        }
    }

    /**
     * Pure-JVM natural speech-pause transcription pipeline over `16 kHz` mono PCM float samples:
     * - Caps total duration to [maxDurationSec] (`10 min` default).
     * - Splits utterances cleanly on natural speech pauses (`>= 400 ms` low-energy pause,
     *   targeting `3–15 s` turn segments, hard `25 s` fallback cap if continuous speech).
     * - Skips silent gaps without invoking ASR.
     * - Returns `null` gracefully if the entire audio track is silent or ASR returns no text.
     */
    suspend fun transcribePcm16kMono(
        samples: FloatArray,
        sampleRateHz: Int = TARGET_SAMPLE_RATE_HZ,
        chunkDurationSec: Int = DEFAULT_CHUNK_DURATION_SEC,
        maxDurationSec: Int = DEFAULT_MAX_DURATION_SEC,
        silenceRmsThreshold: Float = DEFAULT_SILENCE_RMS_THRESHOLD,
        segmentationConfig: SpeechPauseSegmentationConfig = SpeechPauseSegmentationConfig(
            silenceRmsThreshold = silenceRmsThreshold,
            hardMaxUtteranceMs = (chunkDurationSec.coerceIn(5, 60) * 1_000),
        ),
        transcriber: suspend (FloatArray, Int) -> String?,
    ): VideoAudioTranscriptResult? {
        if (samples.isEmpty()) return null
        val mono16k = resampleMonoToTargetRate(samples, sampleRateHz, TARGET_SAMPLE_RATE_HZ)
        if (mono16k.isEmpty()) return null

        val safeHardSec = (segmentationConfig.hardMaxUtteranceMs / 1_000).coerceIn(5, 60)
        val safeMaxSec = maxDurationSec.coerceIn(safeHardSec, 3_600)
        val maxSamples = safeMaxSec * TARGET_SAMPLE_RATE_HZ
        val truncated = mono16k.size > maxSamples
        val effectiveLen = min(mono16k.size, maxSamples)
        val totalDurMs = (effectiveLen.toLong() * 1_000L) / TARGET_SAMPLE_RATE_HZ.toLong()

        val segments = ArrayList<VideoAudioTranscriptSegment>()
        val segmenter = StreamingPauseSegmenter(
            sampleRateHz = TARGET_SAMPLE_RATE_HZ,
            config = segmentationConfig,
        )
        suspend fun transcribeSlice(slice: SpeechUtteranceSlice) {
            currentCoroutineContext().ensureActive()
            val text = try {
                transcriber(slice.samples, TARGET_SAMPLE_RATE_HZ)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }?.trim().orEmpty()
            if (text.isNotEmpty()) {
                segments += VideoAudioTranscriptSegment(
                    startMs = slice.startMs,
                    endMs = slice.endMs,
                    text = text,
                )
            }
        }
        segmenter.feed(mono16k, offset = 0, length = effectiveLen, onUtterance = ::transcribeSlice)
        segmenter.flush(onUtterance = ::transcribeSlice)

        if (segments.isEmpty()) return null
        val formatted = formatTranscriptBlock(
            segments = segments,
            totalDurationMs = totalDurMs,
            truncatedByDurationCap = truncated,
        )
        if (formatted.isBlank()) return null
        return VideoAudioTranscriptResult(
            segments = segments,
            formattedBlock = formatted,
            totalAudioDurationMs = totalDurMs,
            truncatedByDurationCap = truncated,
        )
    }

    /**
     * Creates a pluggable offline transcriber lambda wired cleanly to Harmony's already-installed
     * [OfflineAudioOrchestrator] (`Cohere Transcribe 2.0`, Option 2 Voice Pack) — `100%` offline,
     * `+0 B` extra weights, ref-counted ASR handle borrow, graceful `null` if Voice Pack is absent.
     *
     * Note: keeps the ASR handle open across multiple utterances of a single video (avoiding
     * repeated 280 MiB munmap/mmap thrashing on 8 GB turn-taking devices); pair with
     * [transcribeVideoUriWithOrchestrator] or call `orchestrator.releaseNativeWeightsOnly()` once
     * in `finally` when the video finishes unless [releaseWeightsAfterChunk] is explicitly `true`.
     */
    fun createOrchestratorTranscriber(
        orchestrator: OfflineAudioOrchestrator,
        backend: HarmonyAudioBackend = NativeHarmonyAudioBackend,
        isArabicUi: Boolean = false,
        explicitLangHint: String = "auto",
        lastTurnWasArabic: Boolean = false,
        releaseWeightsAfterChunk: Boolean = false,
    ): suspend (FloatArray, Int) -> String? = { samples, sampleRateHz ->
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            if (samples.isEmpty() || !orchestrator.isNativeEngineAvailable || !backend.isAvailable) {
                return@withContext null
            }
            val packs = orchestrator.inspectPacks()
            if (!packs.asrValid) return@withContext null
            val pcm16 = floatToPcm16(samples)
            val langHint = OfflineAudioOrchestrator.buildDurationAwareLangHint(
                explicitLangHint = explicitLangHint,
                isArabicUi = isArabicUi,
                lastTurnWasArabic = lastTurnWasArabic,
                verbatim = false,
            )
            val rawJson = try {
                orchestrator.withAsrHandle { handle ->
                    if (handle == 0L) null else backend.transcribePcm16(handle, pcm16, sampleRateHz, langHint)
                }
            } finally {
                if (releaseWeightsAfterChunk) {
                    orchestrator.releaseNativeWeightsOnly()
                }
            } ?: return@withContext null
            val parsed = HarmonyAudioNative.parseTranscriptionJson(rawJson)
            val rawText = parsed.text.trim().takeIf { parsed.ok && it.isNotEmpty() } ?: return@withContext null
            OfflineAudioOrchestrator.normalizeArabicAsrTranscript(
                text = rawText,
                languageHint = parsed.language.ifBlank { langHint },
            )
        }
    }

    /**
     * Session-scoped convenience wrapper keeping the ASR weights mapped once across all utterances
     * of a video and releasing them cleanly once in `finally` when finished (or on 8 GB turn-taking
     * devices) instead of thrashing weights per utterance.
     */
    suspend fun transcribeVideoUriWithOrchestrator(
        context: Context,
        uri: Uri,
        orchestrator: OfflineAudioOrchestrator,
        backend: HarmonyAudioBackend = NativeHarmonyAudioBackend,
        isArabicUi: Boolean = false,
        explicitLangHint: String = "auto",
        lastTurnWasArabic: Boolean = false,
        releaseWeightsOnComplete: Boolean = orchestrator.isTurnTakingSingleComponentMode,
        chunkDurationSec: Int = DEFAULT_CHUNK_DURATION_SEC,
        maxDurationSec: Int = DEFAULT_MAX_DURATION_SEC,
        silenceRmsThreshold: Float = DEFAULT_SILENCE_RMS_THRESHOLD,
    ): VideoAudioTranscriptResult? {
        val lambda = createOrchestratorTranscriber(
            orchestrator = orchestrator,
            backend = backend,
            isArabicUi = isArabicUi,
            explicitLangHint = explicitLangHint,
            lastTurnWasArabic = lastTurnWasArabic,
            releaseWeightsAfterChunk = false,
        )
        return try {
            transcribeVideoUri(
                context = context,
                uri = uri,
                chunkDurationSec = chunkDurationSec,
                maxDurationSec = maxDurationSec,
                silenceRmsThreshold = silenceRmsThreshold,
                transcriber = lambda,
            )
        } finally {
            if (releaseWeightsOnComplete) {
                orchestrator.releaseNativeWeightsOnly()
            }
        }
    }

    /**
     * Extracts and transcribes the audio track from a local Android content/file [Uri] (MP4, MKV,
     * WebM, MOV) via streaming `MediaExtractor` + `MediaCodec` + natural speech-pause VAD with
     * constant `~1.6 MiB` utterance RAM, unconditional codec cleanup in `finally`, and graceful
     * `null` on silent/audio-less/corrupt files.
     */
    suspend fun transcribeVideoUri(
        context: Context,
        uri: Uri,
        chunkDurationSec: Int = DEFAULT_CHUNK_DURATION_SEC,
        maxDurationSec: Int = DEFAULT_MAX_DURATION_SEC,
        silenceRmsThreshold: Float = DEFAULT_SILENCE_RMS_THRESHOLD,
        segmentationConfig: SpeechPauseSegmentationConfig = SpeechPauseSegmentationConfig(
            silenceRmsThreshold = silenceRmsThreshold,
            hardMaxUtteranceMs = (chunkDurationSec.coerceIn(5, 60) * 1_000),
        ),
        transcriber: suspend (FloatArray, Int) -> String?,
    ): VideoAudioTranscriptResult? = withContext(Dispatchers.IO) {
        transcribeFromExtractor(
            configureExtractor = { setDataSource(context, uri, null) },
            maxDurationSec = maxDurationSec,
            segmentationConfig = segmentationConfig,
            transcriber = transcriber,
        )
    }

    /**
     * Extracts and transcribes the audio track from a local video [File] via streaming
     * `MediaExtractor` + `MediaCodec` + natural speech-pause VAD.
     */
    suspend fun transcribeVideoFile(
        videoFile: File,
        chunkDurationSec: Int = DEFAULT_CHUNK_DURATION_SEC,
        maxDurationSec: Int = DEFAULT_MAX_DURATION_SEC,
        silenceRmsThreshold: Float = DEFAULT_SILENCE_RMS_THRESHOLD,
        segmentationConfig: SpeechPauseSegmentationConfig = SpeechPauseSegmentationConfig(
            silenceRmsThreshold = silenceRmsThreshold,
            hardMaxUtteranceMs = (chunkDurationSec.coerceIn(5, 60) * 1_000),
        ),
        transcriber: suspend (FloatArray, Int) -> String?,
    ): VideoAudioTranscriptResult? = withContext(Dispatchers.IO) {
        if (!videoFile.isFile || videoFile.length() <= 0L) return@withContext null
        transcribeFromExtractor(
            configureExtractor = { setDataSource(videoFile.absolutePath) },
            maxDurationSec = maxDurationSec,
            segmentationConfig = segmentationConfig,
            transcriber = transcriber,
        )
    }

    /**
     * Extracts a local video [Uri]'s audio track to a scoped owner-only (`0600`) temporary `16 kHz`
     * mono PCM16 WAV file inside [scratchDir], invokes [block], and **unconditionally deletes**
     * the temporary WAV file in `finally` (even on cancellation or exception).
     */
    suspend fun <T> withExtractedTempWav(
        context: Context,
        uri: Uri,
        scratchDir: File,
        maxDurationSec: Int = DEFAULT_MAX_DURATION_SEC,
        block: suspend (ExtractedVideoWav) -> T,
    ): T? = withContext(Dispatchers.IO) {
        withExtractedTempWavFromExtractor(
            configureExtractor = { setDataSource(context, uri, null) },
            scratchDir = scratchDir,
            maxDurationSec = maxDurationSec,
            block = block,
        )
    }

    /**
     * Extracts a local video [File]'s audio track to a scoped owner-only (`0600`) temporary `16 kHz`
     * mono PCM16 WAV file inside [scratchDir], invokes [block], and **unconditionally deletes**
     * the temporary WAV file in `finally`.
     */
    suspend fun <T> withExtractedTempWav(
        videoFile: File,
        scratchDir: File,
        maxDurationSec: Int = DEFAULT_MAX_DURATION_SEC,
        block: suspend (ExtractedVideoWav) -> T,
    ): T? = withContext(Dispatchers.IO) {
        if (!videoFile.isFile || videoFile.length() <= 0L) return@withContext null
        withExtractedTempWavFromExtractor(
            configureExtractor = { setDataSource(videoFile.absolutePath) },
            scratchDir = scratchDir,
            maxDurationSec = maxDurationSec,
            block = block,
        )
    }

    private suspend fun <T> withExtractedTempWavFromExtractor(
        configureExtractor: MediaExtractor.() -> Unit,
        scratchDir: File,
        maxDurationSec: Int,
        block: suspend (ExtractedVideoWav) -> T,
    ): T? {
        scratchDir.mkdirs()
        val tempWav = runCatching {
            File.createTempFile("harmony_av_", ".wav", scratchDir)
        }.getOrNull() ?: return null
        applyOwnerOnlyPermissions0600(tempWav)

        return try {
            val extracted: ExtractedVideoWav? = try {
                var totalSamples = 0L
                var sumSq = 0.0
                val streamOutcome: Pair<Long, Boolean>? = FileOutputStream(tempWav).use { fos ->
                    BufferedOutputStream(fos, 32_768).use { bos ->
                        bos.write(buildPcm16MonoWavHeader(0L, TARGET_SAMPLE_RATE_HZ))
                        val writeScratch = ByteArray(16_384)
                        val res = streamDecodedPcm16kFromExtractor(
                            configureExtractor = configureExtractor,
                            maxDurationSec = maxDurationSec.coerceIn(5, 3_600),
                        ) { pcm16k, length ->
                            var idx = 0
                            while (idx < length) {
                                var outPos = 0
                                while (idx < length && outPos + 1 < writeScratch.size) {
                                    val f = pcm16k[idx++].coerceIn(-1f, 1f)
                                    sumSq += f.toDouble() * f.toDouble()
                                    val s = (f * 32767f).roundToInt().coerceIn(-32768, 32767)
                                    writeScratch[outPos++] = (s and 0xFF).toByte()
                                    writeScratch[outPos++] = ((s ushr 8) and 0xFF).toByte()
                                }
                                bos.write(writeScratch, 0, outPos)
                            }
                            totalSamples += length.toLong()
                        }
                        bos.flush()
                        res
                    }
                }
                if (streamOutcome == null || totalSamples <= 0L) {
                    null
                } else {
                    val dataBytes = totalSamples * 2L
                    RandomAccessFile(tempWav, "rw").use { raf ->
                        raf.seek(0L)
                        raf.write(buildPcm16MonoWavHeader(dataBytes, TARGET_SAMPLE_RATE_HZ))
                    }
                    applyOwnerOnlyPermissions0600(tempWav)
                    val durationMs = (totalSamples * 1_000L) / TARGET_SAMPLE_RATE_HZ.toLong()
                    val rms = sqrt(sumSq / totalSamples.toDouble()).toFloat()
                    ExtractedVideoWav(
                        wavFile = tempWav,
                        durationMs = durationMs,
                        sampleCount = totalSamples,
                        sampleRateHz = TARGET_SAMPLE_RATE_HZ,
                        truncatedByDurationCap = streamOutcome.second,
                        rms = rms,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (extracted == null) null else block(extracted)
        } finally {
            runCatching { if (tempWav.exists()) tempWav.delete() }
        }
    }

    private suspend fun transcribeFromExtractor(
        configureExtractor: MediaExtractor.() -> Unit,
        maxDurationSec: Int,
        segmentationConfig: SpeechPauseSegmentationConfig,
        transcriber: suspend (FloatArray, Int) -> String?,
    ): VideoAudioTranscriptResult? {
        val safeHardSec = (segmentationConfig.hardMaxUtteranceMs / 1_000).coerceIn(5, 60)
        val safeMaxSec = maxDurationSec.coerceIn(safeHardSec, 3_600)
        val segmenter = StreamingPauseSegmenter(
            sampleRateHz = TARGET_SAMPLE_RATE_HZ,
            config = segmentationConfig,
        )
        val segments = ArrayList<VideoAudioTranscriptSegment>()

        suspend fun onUtterance(slice: SpeechUtteranceSlice) {
            currentCoroutineContext().ensureActive()
            val text = try {
                transcriber(slice.samples, TARGET_SAMPLE_RATE_HZ)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }?.trim().orEmpty()
            if (text.isNotEmpty()) {
                segments += VideoAudioTranscriptSegment(
                    startMs = slice.startMs,
                    endMs = slice.endMs,
                    text = text,
                )
            }
        }

        val outcome = streamDecodedPcm16kFromExtractor(
            configureExtractor = configureExtractor,
            maxDurationSec = safeMaxSec,
        ) { pcm16k, length ->
            segmenter.feed(pcm16k, offset = 0, length = length, onUtterance = ::onUtterance)
        } ?: return null

        segmenter.flush(onUtterance = ::onUtterance)
        if (segments.isEmpty()) return null
        val totalDurMs = (outcome.first * 1_000L) / TARGET_SAMPLE_RATE_HZ.toLong()
        val formatted = formatTranscriptBlock(
            segments = segments,
            totalDurationMs = totalDurMs,
            truncatedByDurationCap = outcome.second,
        )
        if (formatted.isBlank()) return null
        return VideoAudioTranscriptResult(
            segments = segments,
            formattedBlock = formatted,
            totalAudioDurationMs = totalDurMs,
            truncatedByDurationCap = outcome.second,
        )
    }

    private suspend fun streamDecodedPcm16kFromExtractor(
        configureExtractor: MediaExtractor.() -> Unit,
        maxDurationSec: Int,
        onPcm16kChunk: suspend (FloatArray, Int) -> Unit,
    ): Pair<Long, Boolean>? {
        val safeMaxSec = maxDurationSec.coerceIn(5, 3_600)
        val maxTotalSamples = safeMaxSec.toLong() * TARGET_SAMPLE_RATE_HZ.toLong()

        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        return try {
            extractor = MediaExtractor().apply(configureExtractor)
            // Collect all audio/* tracks and open the first track supported by an on-device MediaCodec
            // decoder so dual-track containers (e.g. unsupported DTS/AC3 track 0 + AAC track 1) succeed.
            val candidateAudioTracks = ArrayList<Pair<Int, MediaFormat>>(2)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    candidateAudioTracks += i to fmt
                }
            }
            // Audio-less video (silent GIF-like MP4, screen capture without mic): return null cleanly.
            if (candidateAudioTracks.isEmpty()) return null

            var selectedTrackIdx = -1
            var trackFormat: MediaFormat? = null
            for ((idx, fmt) in candidateAudioTracks) {
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                var probeCodec: MediaCodec? = null
                val opened = try {
                    probeCodec = MediaCodec.createDecoderByType(mime).apply {
                        configure(fmt, null, null, 0)
                        start()
                    }
                    true
                } catch (_: Throwable) {
                    runCatching { probeCodec?.release() }
                    probeCodec = null
                    false
                }
                if (opened && probeCodec != null) {
                    codec = probeCodec
                    selectedTrackIdx = idx
                    trackFormat = fmt
                    break
                }
            }
            if (selectedTrackIdx < 0 || trackFormat == null || codec == null) return null
            extractor.selectTrack(selectedTrackIdx)

            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 192_000)
            } else {
                TARGET_SAMPLE_RATE_HZ
            }
            var channels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            } else {
                1
            }
            var pcmEncoding = if (trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            var totalSamplesProcessed = 0L
            var truncatedByCap = false
            val resampler = StreamingLinearResampler(TARGET_SAMPLE_RATE_HZ)

            val info = MediaCodec.BufferInfo()
            val stallGuard = DecoderStallGuard(MAX_DECODER_STALL_POLLS)
            var inputDone = false
            var outputDone = false

            while (!outputDone && !truncatedByCap) {
                currentCoroutineContext().ensureActive()
                var madeProgress = false

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            madeProgress = true
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        madeProgress = true
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 192_000)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    outIdx >= 0 -> {
                        madeProgress = true
                        val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        // Copy raw PCM out and immediately release hardware MediaCodec output buffer
                        // BEFORE resampling or running multi-second ASR inference (#210).
                        var raw: ByteArray? = null
                        try {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                outBuf.clear()
                                val safeLimit = (info.offset + info.size).coerceIn(0, outBuf.capacity())
                                val safePos = info.offset.coerceIn(0, safeLimit)
                                outBuf.limit(safeLimit)
                                outBuf.position(safePos)
                                val readable = safeLimit - safePos
                                if (readable > 0) {
                                    raw = ByteArray(readable).also { outBuf.get(it) }
                                }
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                        if (raw != null) {
                            val mono = decodePcmBytesToMonoFloat(raw, pcmEncoding, channels)
                            val pcm16k = resampler.process(mono, sampleRate)
                            val remainingCap = maxTotalSamples - totalSamplesProcessed
                            if (remainingCap <= 0L) {
                                truncatedByCap = true
                            } else {
                                val toFeed = min(
                                    pcm16k.size.toLong(),
                                    remainingCap,
                                ).toInt()
                                if (toFeed < pcm16k.size) {
                                    truncatedByCap = true
                                }
                                if (toFeed > 0) {
                                    onPcm16kChunk(pcm16k, toFeed)
                                    totalSamplesProcessed += toFeed.toLong()
                                }
                            }
                        }
                        if (isEos) {
                            outputDone = true
                        }
                    }
                }

                if (stallGuard.recordIteration(madeProgress)) {
                    break
                }
            }

            totalSamplesProcessed to truncatedByCap
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
        }
    }
}
