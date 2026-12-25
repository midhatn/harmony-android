// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Looper

/**
 * Pure JVM-testable low-latency streaming `AudioTrack` policy & builder shared by live Full-Duplex
 * Voice (`AndroidFullDuplexAudioDriver`) and offline neural TTS playback (`OfflineAudioOrchestrator`).
 *
 * Guarantees:
 * - Requests `AudioTrack.PERFORMANCE_MODE_LOW_LATENCY` first, falling back cleanly to
 *   `PERFORMANCE_MODE_NONE` ONLY if a device/Bluetooth HAL rejects low-latency initialization.
 * - Uses minimum safe frame-aligned buffer size from `AudioTrack.getMinBufferSize(...)` with a
 *   defensive 40 ms fallback when HAL returns `ERROR` / `ERROR_BAD_VALUE`.
 * - Bounds each blocking `AudioTrack.write(...)` chunk to `<= 20 ms` (`320` frames @ 16 kHz,
 *   `480` frames @ 24 kHz) so barge-in `pause() + flush()` achieves `<= 20 ms` stop latency.
 * - Enforces zero main-thread audio writes via [isRunningOnMainThread].
 */
object LowLatencyAudioTrackPolicy {
    const val PREFERRED_PERFORMANCE_MODE: Int = AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
    const val FALLBACK_PERFORMANCE_MODE: Int = AudioTrack.PERFORMANCE_MODE_NONE
    const val MAX_BARGE_IN_STOP_MS: Long = 20L
    const val WRITE_CHUNK_DURATION_MS: Int = 20
    const val FALLBACK_BUFFER_DURATION_MS: Int = 40
    const val DEFAULT_MIN_BUFFER_FLOOR_BYTES: Int = 2_048
    const val PCM16_BYTES_PER_SAMPLE: Int = 2

    /**
     * Computes minimum safe PCM16 buffer size in bytes:
     * - Honors exact valid `AudioTrack.getMinBufferSize(...)` (zero bloat -> lowest audio latency!).
     * - Falls back to a frame-aligned 40 ms buffer if HAL returns `ERROR` (`-1`), `ERROR_BAD_VALUE`
     *   (`-2`), or `<= 0`.
     * - Enforces floor `>= minFloorBytes` and exact alignment to `channelCount * 2` bytes/frame.
     */
    fun resolveSafeMinBufferBytes(
        halMinBufferBytes: Int,
        sampleRateHz: Int,
        channelCount: Int = 1,
        minFloorBytes: Int = DEFAULT_MIN_BUFFER_FLOOR_BYTES,
    ): Int {
        val safeRate = sampleRateHz.coerceIn(8_000, 48_000)
        val safeChannels = channelCount.coerceIn(1, 2)
        val frameBytes = safeChannels * PCM16_BYTES_PER_SAMPLE
        val fallbackBytes = ((safeRate * FALLBACK_BUFFER_DURATION_MS) / 1_000) * frameBytes
        val base = if (halMinBufferBytes > 0) halMinBufferBytes else fallbackBytes
        val floored = maxOf(base, minFloorBytes.coerceAtLeast(frameBytes))
        val rem = floored % frameBytes
        return if (rem == 0) floored else floored + (frameBytes - rem)
    }

    /**
     * Exact `20 ms` PCM16 write chunk in sample frames (`320` @ 16 kHz, `480` @ 24 kHz), ensuring
     * blocking `AudioTrack.write(...)` yields to barge-in `pause() + flush()` within `<= 20 ms`.
     */
    fun resolveLowLatencyWriteChunkFrames(sampleRateHz: Int): Int {
        val safeRate = sampleRateHz.coerceIn(8_000, 48_000)
        return ((safeRate * WRITE_CHUNK_DURATION_MS) / 1_000).coerceIn(160, 960)
    }

    /**
     * Exact `20 ms` PCM16 write chunk in bytes (`channelCount * 2 * frames`), guaranteed frame-aligned.
     */
    fun resolveLowLatencyWriteChunkBytes(sampleRateHz: Int, channelCount: Int = 1): Int {
        val safeChannels = channelCount.coerceIn(1, 2)
        return resolveLowLatencyWriteChunkFrames(sampleRateHz) * safeChannels * PCM16_BYTES_PER_SAMPLE
    }

    /**
     * Returns `true` when [speed] requires `AudioTrack.setPlaybackParams(setSpeed)` (`|speed - 1.0| >= 0.02`),
     * which Android rejects on `AUDIO_OUTPUT_FLAG_FAST` (`PERFORMANCE_MODE_LOW_LATENCY`) tracks.
     */
    fun requiresPlaybackRateChange(speed: Float): Boolean =
        kotlin.math.abs(speed.coerceIn(0.5f, 2.0f) - 1.0f) >= 0.02f

    fun resolveEffectivePlaybackSpeed(requestedSpeed: Float, rateApplied: Boolean): Float =
        if (rateApplied) requestedSpeed.coerceIn(0.5f, 2.0f) else 1.0f

    /**
     * Ordered performance modes attempted when constructing a streaming `AudioTrack`:
     * tries `PERFORMANCE_MODE_LOW_LATENCY` first at unity (`1.0x`) speed, and skips fast-track
     * mode when [allowPlaybackRateChange] is `true` so `AudioTrack.setPlaybackParams(setSpeed)`
     * succeeds reliably without `INVALID_OPERATION`.
     */
    fun performanceModeAttemptOrder(allowPlaybackRateChange: Boolean = false): List<Int> =
        if (allowPlaybackRateChange) {
            listOf(FALLBACK_PERFORMANCE_MODE)
        } else {
            listOf(
                PREFERRED_PERFORMANCE_MODE,
                FALLBACK_PERFORMANCE_MODE,
            )
        }

    /**
     * Returns `true` when invoked on the Android UI Main thread (JVM unit-test safe: returns `false`
     * outside Android runtime where `Looper.getMainLooper()` is stubbed/null).
     */
    fun isRunningOnMainThread(): Boolean = runCatching {
        val mainThread = Looper.getMainLooper()?.thread
        mainThread != null && mainThread === Thread.currentThread()
    }.getOrDefault(false)

    /**
     * Builds an initialized streaming `AudioTrack` using `PERFORMANCE_MODE_LOW_LATENCY` first and
     * transparently falling back to `PERFORMANCE_MODE_NONE` if the HAL rejects low-latency mode
     * (e.g., certain Bluetooth SCO routes). Returns `null` if initialization fails on both.
     */
    fun buildStreamingAudioTrack(
        audioAttributes: AudioAttributes,
        audioFormat: AudioFormat,
        bufferSizeInBytes: Int,
        sessionId: Int? = null,
        allowPlaybackRateChange: Boolean = false,
    ): AudioTrack? {
        for (perfMode in performanceModeAttemptOrder(allowPlaybackRateChange = allowPlaybackRateChange)) {
            val candidate = runCatching {
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(audioAttributes)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufferSizeInBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(perfMode)
                if (sessionId != null) {
                    builder.setSessionId(sessionId)
                }
                builder.build()
            }.getOrNull()
            if (candidate != null) {
                if (candidate.state == AudioTrack.STATE_INITIALIZED) {
                    return candidate
                }
                runCatching { candidate.release() }
            }
        }
        return null
    }

    /**
     * Executes instant `<= 20 ms` barge-in silence on [track]: immediately calls `pause()` followed
     * by `flush()` so queued hardware FIFO audio drops instantly.
     */
    fun stopForBargeInImmediate(track: AudioTrack?, resumeIfRunning: Boolean = false) {
        if (track == null) return
        runCatching {
            track.pause()
            track.flush()
            if (resumeIfRunning) {
                track.play()
            }
        }
    }
}
