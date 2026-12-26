// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.service

import android.os.Build
import android.os.Looper
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Streaming `50 Hz` (`20 ms` per chunk: `480` samples @ `24 kHz`, `320` samples @ `16 kHz`)
 * PCM16 callback passed to [HarmonyAudioNative.nativeSynthesizePcm16Streaming].
 * Return `false` to abort synthesis immediately on barge-in (`<= 20 ms` stop latency).
 */
fun interface PcmChunkCallback {
    fun onPcmChunk(pcm: ShortArray, sampleRate: Int, isFinal: Boolean): Boolean
}

/**
 * Timestamped word/phrase segment returned in the additive `"segments"` ASR JSON field
 * (`aux_ctc` alignment head or VAD-energy-weighted monotonic fallback).
 */
data class AudioTranscriptionSegment(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val confidence: Float = 1.0f,
)

/**
 * Structured result returned by [HarmonyAudioNative.safeTranscribeWav] / [HarmonyAudioNative.safeTranscribePcm16].
 */
data class AudioTranscriptionResult(
    val ok: Boolean,
    val text: String = "",
    val language: String = "",
    val rtf: Float = 0f,
    val durationMs: Long = 0L,
    val error: String = "",
    val segments: List<AudioTranscriptionSegment> = emptyList(),
)

/**
 * Structured capabilities reported by `libharmony_audio_engine.so` (`nativeGetCapabilities`).
 */
data class AudioEngineCapabilities(
    val nativeLoaded: Boolean,
    val asrReady: Boolean = false,
    val ttsReady: Boolean = false,
    val fullDuplexVad: Boolean = false,
    val swaySampling: Boolean = false,
    val jniExports: Int = 0,
    val sampleRateAsr: Int = 16_000,
    val sampleRateTts: Int = 24_000,
    val backend: String = "unavailable",
    val streamingPcm50Hz: Boolean = false,
    val timestampedSegments: Boolean = false,
    val supertonic3Supported: Boolean = false,
    val smartTurnV3Supported: Boolean = false,
    val eagerDuplexSupported: Boolean = false,
    val defaultStepsSupertonic3: Int = HarmonyAudioNative.SUPERTONIC3_DEFAULT_STEPS,
    val ttsModelName: String = "",
    val npuAudioHmxSupported: Boolean = false,
) {
    val isSupertonic3Active: Boolean
        get() = ttsModelName.contains("supertonic", ignoreCase = true) ||
            sampleRateTts == HarmonyAudioNative.SUPERTONIC3_SAMPLE_RATE_HZ
}

/**
 * Pure-Kotlin fallback spectral/energy VAD used cleanly when `libharmony_audio_engine.so` is not
 * yet staged on host JVM or older test builds. Zero heap allocations per frame.
 */
class FallbackEnergyVad {
    private val lock = Any()
    private var noiseFloorRms: Float = 220f
    private var hangoverFrames: Int = 0

    fun reset() {
        synchronized(lock) {
            noiseFloorRms = 220f
            hangoverFrames = 0
        }
    }

    fun step(pcm16: ShortArray, sampleRate: Int = 16_000): Float {
        if (pcm16.isEmpty() || sampleRate <= 0) return 0f
        var sumSq = 0.0
        var zc = 0
        var prev = pcm16[0].toInt()
        for (i in pcm16.indices) {
            val v = pcm16[i].toInt()
            sumSq += v.toDouble() * v.toDouble()
            if ((prev >= 0 && v < 0) || (prev < 0 && v >= 0)) zc++
            prev = v
        }
        val rms = sqrt(sumSq / pcm16.size).toFloat()
        val zcr = zc.toFloat() / pcm16.size.toFloat()
        return synchronized(lock) {
            val threshold = maxOf(380f, noiseFloorRms * 2.4f)
            // Speech band typically has moderate ZCR (0.01..0.42) and sustained RMS above noise floor
            val isSpeechEnergy = rms >= threshold && zcr in 0.005f..0.48f
            if (isSpeechEnergy) {
                hangoverFrames = 4
                val ratio = ((rms - threshold) / maxOf(threshold, 1f)).coerceIn(0f, 1f)
                (0.62f + 0.38f * ratio).coerceIn(0f, 1f)
            } else {
                // Smoothly adapt noise floor on non-speech frames
                noiseFloorRms = (noiseFloorRms * 0.94f + rms * 0.06f).coerceIn(120f, 1800f)
                if (hangoverFrames > 0) {
                    hangoverFrames--
                    0.35f
                } else {
                    (rms / maxOf(threshold * 2f, 1f)).coerceIn(0f, 0.30f)
                }
            }
        }
    }
}

/**
 * Pure JVM-testable interface wrapping Harmony's bare-metal C11/ARM64-NEON/I8MM audio engine
 * (`libharmony_audio_engine.so`: offline `Cohere Transcribe 2.0 Nano` `model_kind=3` default with
 * `Qwen3-ASR` `model_kind=1` compatibility, flagship `Audar-TTS-V1-Flash + NeuCodec` `model_kind=4`
 * with `SILMA TTS v1 + Vocos 24 kHz` `model_kind=2` fallback, and real-time Full-Duplex VAD).
 */
interface HarmonyAudioBackend {
    val isAvailable: Boolean
    val unavailableReason: String

    fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long
    fun close(handle: Long)
    fun transcribeWav(handle: Long, wavPath: String, langHint: String): String
    fun synthesizeToWav(
        handle: Long,
        text: String,
        langHint: String,
        outWavPath: String,
        speed: Float,
    ): Int
    fun getCapabilities(handle: Long): String

    // v3.0 Full-Duplex zero-disk streaming extensions (JNI_COUNT = 9)
    fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int = 16_000): Float =
        HarmonyAudioNative.fallbackVadStep(pcm16, sampleRate)

    fun vadReset(handle: Long) {
        HarmonyAudioNative.fallbackVadReset()
    }

    fun transcribePcm16(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int = 16_000,
        langHint: String = "auto",
    ): String = """{"ok":false,"text":"","error":"PCM16 transcription unavailable"}"""

    fun synthesizePcm16(
        handle: Long,
        text: String,
        langHint: String = "auto",
        speed: Float = 1.0f,
        odeSteps: Int = 10,
        useMidpoint: Boolean = false,
        outSampleRate: Int = 16_000,
    ): ShortArray? = null

    /**
     * Additive `AUD-02` `50 Hz` (`20 ms`) streaming PCM16 synthesis hook with barge-in cancellation
     * (`callback.onPcmChunk` returning `false` halts immediately and returns `RC_OK` = `0`).
     * Default implementation cleanly slices [synthesizePcm16] into `20 ms` chunks so older `.so`
     * binaries and pure-JVM test doubles continue working seamlessly.
     */
    fun synthesizePcm16Streaming(
        handle: Long,
        text: String,
        langHint: String = "auto",
        speed: Float = 1.0f,
        odeSteps: Int = 10,
        useMidpoint: Boolean = false,
        outSampleRate: Int = 16_000,
        callback: PcmChunkCallback,
    ): Int {
        val pcm = synthesizePcm16(
            handle = handle,
            text = text,
            langHint = langHint,
            speed = speed,
            odeSteps = odeSteps,
            useMidpoint = useMidpoint,
            outSampleRate = outSampleRate,
        ) ?: return HarmonyAudioNative.RC_UNSUPPORTED_SYMBOL
        return HarmonyAudioNative.emitPcmIn50HzChunks(pcm, outSampleRate, callback)
    }

    /**
     * Additive `GAP-A01` immediate TTS abort hook (`nativeTtsAbort(handle)`): trips an atomic
     * abort flag in C (`<= 20 ms` stop even mid-Audar LLM decode) on barge-in or session teardown.
     */
    fun abortTts(handle: Long) {}

    // Additive V8 Smart Turn v3 (Q4ST v1 semantic end-of-turn detection) hooks
    fun smartTurnLoad(modelPath: String, nThreads: Int = 2): Long = 0L

    fun smartTurnPredict(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int = 16_000,
        threshold: Float = HarmonyAudioNative.SMART_TURN_DEFAULT_THRESHOLD,
    ): Float = -1f

    fun smartTurnUnload(handle: Long) {}
}

/**
 * `UnsatisfiedLinkError`-safe JNI bridge to `libharmony_audio_engine.so` (`src_audio/q4_audio_jni.c`).
 *
 * Exact **11 frozen legacy JNI exports (`LEGACY_JNI_SIG_DIFF = 0`) + 3 additive V8 Smart Turn v3
 * exports (14 total)** synced 1:1 with `src_audio/harmony_audio_jni.map`:
 * 1.  [nativeOpen] (auto-detects Supertonic-3 `model_kind=5`, Audar `4`, SILMA `2`, Cohere `3`)
 * 2.  [nativeClose]
 * 3.  [nativeTranscribeWav]
 * 4.  [nativeSynthesizeToWav]
 * 5.  [nativeGetCapabilities]
 * 6.  [nativeVadStep]
 * 7.  [nativeVadReset]
 * 8.  [nativeTranscribePcm16]
 * 9.  [nativeSynthesizePcm16]
 * 10. [nativeSynthesizePcm16Streaming]
 * 11. [nativeTtsAbort]
 * 12. [nativeSmartTurnLoad]    (V8 additive Smart Turn v3 `Q4ST`)
 * 13. [nativeSmartTurnPredict] (V8 additive Smart Turn v3 semantic EoT probability `[0..1]`, `-1f` on error)
 * 14. [nativeSmartTurnUnload]  (V8 additive Smart Turn v3 release)
 *
 * Gracefully degrades with zero crashes (and pure-Kotlin [FallbackEnergyVad]) whenever the native
 * `.so` is not yet staged or an older library lacks the v3.0/v4.0 symbols.
 */
object HarmonyAudioNative {
    const val NATIVE_LIB_NAME: String = "harmony_audio_engine"
    const val FROZEN_JNI_EXPORT_COUNT: Int = 9
    const val ADDITIVE_STREAMING_JNI_EXPORT_COUNT: Int = 1
    const val ADDITIVE_ABORT_JNI_EXPORT_COUNT: Int = 1
    const val LEGACY_JNI_EXPORT_COUNT: Int =
        FROZEN_JNI_EXPORT_COUNT + ADDITIVE_STREAMING_JNI_EXPORT_COUNT + ADDITIVE_ABORT_JNI_EXPORT_COUNT
    const val ADDITIVE_SMART_TURN_JNI_EXPORT_COUNT: Int = 3
    const val TOTAL_JNI_EXPORT_COUNT: Int =
        LEGACY_JNI_EXPORT_COUNT + ADDITIVE_SMART_TURN_JNI_EXPORT_COUNT
    const val SUPERTONIC3_MODEL_KIND: Int = 5
    const val SUPERTONIC3_SAMPLE_RATE_HZ: Int = 44_100
    const val SUPERTONIC3_DEFAULT_STEPS: Int = 5
    const val SUPERTONIC3_HQ_STEPS: Int = 8
    const val SMART_TURN_DEFAULT_THRESHOLD: Float = 0.50f
    const val STREAMING_CHUNK_HZ: Int = 50
    const val DEFAULT_CONVERSATIONAL_ODE_STEPS: Int = 10
    const val DEFAULT_STUDIO_ODE_STEPS: Int = 16
    const val RC_OK: Int = 0
    const val RC_NOT_LOADED: Int = -1001
    const val RC_UNSUPPORTED_SYMBOL: Int = -1002
    const val RC_EXCEPTION: Int = -1003
    const val RC_INVALID_HANDLE: Int = -1004
    const val UNSUPPORTED_ISA_MESSAGE: String =
        "Offline neural audio engine requires an ARM64 CPU with dotprod/i8mm support on this device"

    private val loadAttempted = AtomicBoolean(false)
    private val fallbackVad = FallbackEnergyVad()
    private val hostSimdSupported: Boolean by lazy {
        hasRequiredSimdExtensions(readProcCpuInfo(), detectHostPrimaryAbi())
    }

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var nativeLoadError: String? = null
        private set

    private fun isArm64Abi(abi: String): Boolean = when (abi.trim().lowercase(Locale.US)) {
        "arm64-v8a", "aarch64", "arm64" -> true
        else -> false
    }

    internal fun resolveEffectiveHostAbi(
        buildPrimaryAbi: String?,
        unameMachine: String?,
        jvmOsArch: String?,
    ): String {
        val build = buildPrimaryAbi?.trim().orEmpty()
        val uname = unameMachine?.trim().orEmpty()
        if (build.isNotEmpty() && !isArm64Abi(build)) return build
        if (uname.isNotEmpty() && !isArm64Abi(uname)) return uname
        if (build.isNotEmpty()) return build
        if (uname.isNotEmpty()) return uname
        return jvmOsArch?.trim().orEmpty()
    }

    /**
     * Pure JVM-testable ARM64 CPU ISA gate for `libharmony_audio_engine.so`, which requires both
     * ARMv8.2-A DotProd (`asimddp` / `SDOT`) and ARMv8.6-A Int8 Matrix Multiply (`i8mm`).
     *
     * Fails closed (`false`) on non-ARM64 ABIs, x86/Berberis translated environments lacking ARM
     * `Features` lines, empty/unreadable `/proc/cpuinfo`, or any CPU core missing `asimddp` or
     * `i8mm` — preventing in-process `SIGILL` crashes so callers cleanly fall back to system TTS.
     */
    fun hasRequiredSimdExtensions(cpuInfoText: String, abi: String): Boolean {
        if (!isArm64Abi(abi)) return false
        if (cpuInfoText.isBlank()) return false
        var foundFeaturesLine = false
        for (rawLine in cpuInfoText.lineSequence()) {
            val colonIdx = rawLine.indexOf(':')
            if (colonIdx <= 0) continue
            val key = rawLine.substring(0, colonIdx).trim()
            if (!key.equals("Features", ignoreCase = true)) continue
            foundFeaturesLine = true
            val tokens = rawLine.substring(colonIdx + 1)
                .trim()
                .split(Regex("\\s+"))
                .mapTo(HashSet()) { it.lowercase(Locale.US) }
            if ("asimddp" !in tokens || "i8mm" !in tokens) {
                return false
            }
        }
        return foundFeaturesLine
    }

    private fun readProcCpuInfo(): String = runCatching {
        File("/proc/cpuinfo").takeIf { it.isFile && it.canRead() }?.readText(Charsets.UTF_8).orEmpty()
    }.getOrDefault("")

    internal fun detectHostPrimaryAbi(): String {
        val buildPrimary = runCatching { Build.SUPPORTED_ABIS?.firstOrNull() }.getOrNull()
        val unameMachine = runCatching { Os.uname()?.machine }.getOrNull()
        val jvmOsArch = runCatching { System.getProperty("os.arch") }.getOrNull()
        return resolveEffectiveHostAbi(buildPrimary, unameMachine, jvmOsArch)
    }

    fun isHostCpuSimdSupported(): Boolean = hostSimdSupported

    fun ensureLoaded(): Boolean {
        if (isNativeLoaded) return true
        if (loadAttempted.get()) return isNativeLoaded
        return ensureLoadedSynchronized()
    }

    @Synchronized
    private fun ensureLoadedSynchronized(): Boolean {
        if (loadAttempted.get()) return isNativeLoaded
        if (!isHostCpuSimdSupported()) {
            isNativeLoaded = false
            nativeLoadError = UNSUPPORTED_ISA_MESSAGE
            loadAttempted.set(true)
            return false
        }
        try {
            System.loadLibrary(NATIVE_LIB_NAME)
            isNativeLoaded = true
            nativeLoadError = null
        } catch (t: Throwable) {
            isNativeLoaded = false
            nativeLoadError = "${t::class.java.simpleName}: ${t.message ?: "audio engine library unavailable"}"
        } finally {
            loadAttempted.set(true)
        }
        return isNativeLoaded
    }

    @JvmStatic
    external fun nativeOpen(
        asrModelPath: String,
        ttsModelPath: String,
        nThreads: Int,
    ): Long

    @JvmStatic
    external fun nativeClose(handle: Long)

    @JvmStatic
    external fun nativeTranscribeWav(
        handle: Long,
        wavPath: String,
        langHint: String,
    ): String

    @JvmStatic
    external fun nativeSynthesizeToWav(
        handle: Long,
        text: String,
        langHint: String,
        outWavPath: String,
        speed: Float,
    ): Int

    @JvmStatic
    external fun nativeGetCapabilities(handle: Long): String

    @JvmStatic
    external fun nativeVadStep(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int,
    ): Float

    @JvmStatic
    external fun nativeVadReset(handle: Long)

    @JvmStatic
    external fun nativeTranscribePcm16(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int,
        langHint: String,
    ): String

    @JvmStatic
    external fun nativeSynthesizePcm16(
        handle: Long,
        text: String,
        langHint: String,
        speed: Float,
        odeSteps: Int,
        useMidpoint: Boolean,
        outSampleRate: Int,
    ): ShortArray?

    /**
     * Additive 10th JNI export (`AUD-02`): streams fixed `20 ms` (`50 Hz`) PCM16 chunks via
     * [PcmChunkCallback.onPcmChunk], returning `0` (`RC_OK`) on completion OR clean barge-in
     * cancel (`onPcmChunk` returning `false`) and `< 0` on error.
     */
    @JvmStatic
    external fun nativeSynthesizePcm16Streaming(
        handle: Long,
        text: String,
        langHint: String,
        speed: Float,
        odeSteps: Int,
        useMidpoint: Boolean,
        outSampleRate: Int,
        callback: PcmChunkCallback,
    ): Int

    /**
     * Additive 11th JNI export (`GAP-A01`): atomically signals the active native TTS synthesis
     * loop (`Audar-TTS-V1-Flash` / `Supertonic-3` / `SILMA`) to abort immediately on barge-in (`<= 20 ms`).
     */
    @JvmStatic
    external fun nativeTtsAbort(handle: Long)

    /**
     * Additive 12th JNI export (V8 Smart Turn v3 `Q4ST`): loads semantic end-of-turn detector
     * into memory and returns a native handle (`0L` on error).
     */
    @JvmStatic
    external fun nativeSmartTurnLoad(modelPath: String, nThreads: Int): Long

    /**
     * Additive 13th JNI export (V8 Smart Turn v3 `Q4ST`): returns end-of-turn probability in
     * `[0f, 1f]` for the trailing PCM16 utterance (`-1f` on error/unavailable).
     */
    @JvmStatic
    external fun nativeSmartTurnPredict(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int,
        threshold: Float,
    ): Float

    /**
     * Additive 14th JNI export (V8 Smart Turn v3 `Q4ST`): releases the Smart Turn v3 handle.
     */
    @JvmStatic
    external fun nativeSmartTurnUnload(handle: Long)

    /**
     * Supertonic-3 (`model_kind = 5`) maps Uthmani Alif Wasla (`U+0671`, `ٱ`) to OOV (`-1`).
     * Folds `U+0671` -> standard Arabic Alif (`U+0627`, `ا`) cleanly while preserving all other
     * Arabic script, Harakat, and punctuation verbatim.
     */
    fun sanitizeTextForSupertonic3(text: String): String =
        if (text.indexOf('\u0671') >= 0) text.replace('\u0671', '\u0627') else text

    fun clampSupertonic3Steps(steps: Int): Int =
        if (steps >= SUPERTONIC3_HQ_STEPS) SUPERTONIC3_HQ_STEPS else SUPERTONIC3_DEFAULT_STEPS

    fun chunkSamplesForRate(sampleRate: Int): Int =
        (sampleRate.coerceAtLeast(8_000) / STREAMING_CHUNK_HZ).coerceAtLeast(160)

    fun emitPcmIn50HzChunks(
        pcm: ShortArray,
        sampleRate: Int,
        callback: PcmChunkCallback,
    ): Int {
        if (pcm.isEmpty()) return RC_OK
        val chunkLen = chunkSamplesForRate(sampleRate)
        var offset = 0
        while (offset < pcm.size) {
            val end = (offset + chunkLen).coerceAtMost(pcm.size)
            val slice = pcm.copyOfRange(offset, end)
            val isFinal = end >= pcm.size
            val keepGoing = runCatching {
                callback.onPcmChunk(slice, sampleRate, isFinal)
            }.getOrDefault(false)
            if (!keepGoing) {
                return RC_OK
            }
            offset = end
        }
        return RC_OK
    }

    internal fun fallbackVadStep(pcm16: ShortArray, sampleRate: Int): Float =
        fallbackVad.step(pcm16, sampleRate)

    internal fun fallbackVadReset() = fallbackVad.reset()

    internal fun isRunningOnAndroidMainThread(): Boolean = runCatching {
        Looper.getMainLooper()?.isCurrentThread == true
    }.getOrDefault(false)

    fun safeOpen(
        asrModelPath: String,
        ttsModelPath: String,
        nThreads: Int = 4,
    ): Long {
        if (isRunningOnAndroidMainThread()) {
            nativeLoadError = "HarmonyAudioNative.safeOpen() refused on Main UI thread to prevent ANR"
            return 0L
        }
        if (!ensureLoaded()) return 0L
        return try {
            nativeOpen(asrModelPath, ttsModelPath, nThreads.coerceIn(1, 8))
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeOpen symbol unavailable"
            0L
        } catch (t: Throwable) {
            nativeLoadError = t.message ?: "nativeOpen failed"
            0L
        }
    }

    fun safeClose(handle: Long) {
        if (!isNativeLoaded || handle == 0L) return
        try {
            nativeClose(handle)
        } catch (_: Throwable) {
            // Safe teardown
        }
    }

    fun safeTranscribeWav(
        handle: Long,
        wavPath: String,
        langHint: String = "auto",
    ): String {
        if (!isNativeLoaded) {
            val reason = nativeLoadError ?: if (!isHostCpuSimdSupported()) {
                UNSUPPORTED_ISA_MESSAGE
            } else {
                "libharmony_audio_engine.so not loaded"
            }
            return buildErrorJson(reason)
        }
        if (handle == 0L) {
            return buildErrorJson("Invalid audio engine handle")
        }
        return try {
            nativeTranscribeWav(handle, wavPath, langHint)
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeTranscribeWav symbol unavailable"
            buildErrorJson(nativeLoadError.orEmpty())
        } catch (t: Throwable) {
            buildErrorJson(t.message ?: "nativeTranscribeWav failed")
        }
    }

    fun safeSynthesizeToWav(
        handle: Long,
        text: String,
        langHint: String = "auto",
        outWavPath: String,
        speed: Float = 1.0f,
    ): Int {
        if (!isNativeLoaded) return RC_NOT_LOADED
        if (handle == 0L) return RC_INVALID_HANDLE
        return try {
            nativeSynthesizeToWav(handle, text, langHint, outWavPath, speed.coerceIn(0.5f, 2.0f))
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeSynthesizeToWav symbol unavailable"
            RC_UNSUPPORTED_SYMBOL
        } catch (t: Throwable) {
            nativeLoadError = t.message ?: "nativeSynthesizeToWav failed"
            RC_EXCEPTION
        }
    }

    fun safeVadStep(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int = 16_000,
    ): Float {
        if (!ensureLoaded()) {
            return fallbackVad.step(pcm16, sampleRate)
        }
        return try {
            nativeVadStep(handle, pcm16, sampleRate).coerceIn(0f, 1f)
        } catch (_: UnsatisfiedLinkError) {
            fallbackVad.step(pcm16, sampleRate)
        } catch (_: Throwable) {
            fallbackVad.step(pcm16, sampleRate)
        }
    }

    fun safeVadReset(handle: Long) {
        fallbackVad.reset()
        if (!isNativeLoaded) return
        try {
            nativeVadReset(handle)
        } catch (_: Throwable) {
            // Graceful fallback
        }
    }

    fun safeTranscribePcm16(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int = 16_000,
        langHint: String = "auto",
    ): String {
        if (!isNativeLoaded) {
            val reason = nativeLoadError ?: if (!isHostCpuSimdSupported()) {
                UNSUPPORTED_ISA_MESSAGE
            } else {
                "libharmony_audio_engine.so not loaded"
            }
            return buildErrorJson(reason)
        }
        if (handle == 0L) {
            return buildErrorJson("Invalid audio engine handle")
        }
        if (pcm16.isEmpty()) {
            return buildErrorJson("Empty PCM16 audio buffer")
        }
        return try {
            nativeTranscribePcm16(handle, pcm16, sampleRate, langHint)
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeTranscribePcm16 symbol unavailable"
            buildErrorJson(nativeLoadError.orEmpty())
        } catch (t: Throwable) {
            buildErrorJson(t.message ?: "nativeTranscribePcm16 failed")
        }
    }

    fun safeSynthesizePcm16(
        handle: Long,
        text: String,
        langHint: String = "auto",
        speed: Float = 1.0f,
        odeSteps: Int = DEFAULT_CONVERSATIONAL_ODE_STEPS,
        useMidpoint: Boolean = false,
        outSampleRate: Int = 16_000,
    ): ShortArray? {
        if (!isNativeLoaded || handle == 0L || text.isBlank()) return null
        return try {
            nativeSynthesizePcm16(
                handle = handle,
                text = text,
                langHint = langHint,
                speed = speed.coerceIn(0.5f, 2.0f),
                odeSteps = odeSteps,
                useMidpoint = useMidpoint,
                outSampleRate = outSampleRate,
            )
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeSynthesizePcm16 symbol unavailable"
            null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * `UnsatisfiedLinkError`-safe wrapper for [nativeSynthesizePcm16Streaming]: automatically falls
     * back to batch [safeSynthesizePcm16] sliced into `50 Hz` (`20 ms`) chunks if the staged `.so`
     * only exports the 9 base Play symbols.
     */
    fun safeSynthesizePcm16Streaming(
        handle: Long,
        text: String,
        langHint: String = "auto",
        speed: Float = 1.0f,
        odeSteps: Int = DEFAULT_CONVERSATIONAL_ODE_STEPS,
        useMidpoint: Boolean = false,
        outSampleRate: Int = 16_000,
        callback: PcmChunkCallback,
    ): Int {
        if (!isNativeLoaded) return RC_NOT_LOADED
        if (handle == 0L) return RC_INVALID_HANDLE
        if (text.isBlank()) return RC_OK
        val clampedSpeed = speed.coerceIn(0.5f, 2.0f)
        return try {
            nativeSynthesizePcm16Streaming(
                handle = handle,
                text = text,
                langHint = langHint,
                speed = clampedSpeed,
                odeSteps = odeSteps,
                useMidpoint = useMidpoint,
                outSampleRate = outSampleRate,
                callback = callback,
            )
        } catch (_: UnsatisfiedLinkError) {
            val batch = safeSynthesizePcm16(
                handle = handle,
                text = text,
                langHint = langHint,
                speed = clampedSpeed,
                odeSteps = odeSteps,
                useMidpoint = useMidpoint,
                outSampleRate = outSampleRate,
            ) ?: return RC_UNSUPPORTED_SYMBOL
            emitPcmIn50HzChunks(batch, outSampleRate, callback)
        } catch (_: Throwable) {
            RC_EXCEPTION
        }
    }

    /**
     * `UnsatisfiedLinkError`-safe wrapper for [nativeTtsAbort]: immediately cancels an in-flight
     * native TTS decode on barge-in while degrading silently on older `.so` binaries or host JVM.
     */
    fun safeTtsAbort(handle: Long) {
        if (!isNativeLoaded || handle == 0L) return
        try {
            nativeTtsAbort(handle)
        } catch (_: UnsatisfiedLinkError) {
            // Older .so without nativeTtsAbort still halts via PcmChunkCallback returning false
        } catch (_: Throwable) {
            // Safe abort
        }
    }

    fun safeSmartTurnLoad(modelPath: String, nThreads: Int = 2): Long {
        if (isRunningOnAndroidMainThread()) return 0L
        if (modelPath.isBlank() || !ensureLoaded()) return 0L
        return try {
            nativeSmartTurnLoad(modelPath, nThreads.coerceIn(1, 4))
        } catch (_: UnsatisfiedLinkError) {
            0L
        } catch (_: Throwable) {
            0L
        }
    }

    fun safeSmartTurnPredict(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int = 16_000,
        threshold: Float = SMART_TURN_DEFAULT_THRESHOLD,
    ): Float {
        if (!isNativeLoaded || handle == 0L || pcm16.isEmpty()) return -1f
        val safeThresh = if (threshold.isFinite() && threshold > 0f && threshold < 1f) {
            threshold
        } else {
            SMART_TURN_DEFAULT_THRESHOLD
        }
        return try {
            val prob = nativeSmartTurnPredict(handle, pcm16, sampleRate, safeThresh)
            if (prob.isFinite() && prob in 0f..1f) prob else -1f
        } catch (_: UnsatisfiedLinkError) {
            -1f
        } catch (_: Throwable) {
            -1f
        }
    }

    fun safeSmartTurnUnload(handle: Long) {
        if (!isNativeLoaded || handle == 0L) return
        try {
            nativeSmartTurnUnload(handle)
        } catch (_: Throwable) {
            // Safe teardown
        }
    }

    fun safeGetCapabilities(handle: Long): String {
        if (!isNativeLoaded) {
            return """{"native_loaded":false,"asr_ready":false,"tts_ready":false,"full_duplex_vad":false,"sway_sampling":false,"jni_exports":0,"backend":"unavailable"}"""
        }
        return try {
            nativeGetCapabilities(handle)
        } catch (_: Throwable) {
            """{"native_loaded":true,"asr_ready":false,"tts_ready":false,"full_duplex_vad":false,"sway_sampling":false,"jni_exports":0,"backend":"error"}"""
        }
    }

    fun parseTranscriptionJson(rawJson: String): AudioTranscriptionResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return AudioTranscriptionResult(ok = false, error = "Empty transcription response")
        }
        return runCatching {
            val obj = JSONObject(trimmed)
            val err = obj.optString("error", "").trim()
            val text = obj.optString("text", obj.optString("transcript", "")).trim()
            val okFlag = if (obj.has("ok")) obj.optBoolean("ok", false) else (err.isEmpty() && text.isNotEmpty())
            val durationMs = obj.optLong("duration_ms", 0L).coerceAtLeast(0L)
            val parsedSegments = mutableListOf<AudioTranscriptionSegment>()
            val segArr = obj.optJSONArray("segments")
            if (segArr != null) {
                var prevEnd = 0L
                for (i in 0 until segArr.length()) {
                    val segObj = segArr.optJSONObject(i) ?: continue
                    val segText = segObj.optString("text", "").trim()
                    if (segText.isEmpty()) continue
                    val rawStart = segObj.optLong("start_ms", prevEnd).coerceAtLeast(0L)
                    val clampedStart = if (durationMs > 0L) rawStart.coerceAtMost(durationMs) else rawStart
                    val rawEnd = segObj.optLong("end_ms", clampedStart).coerceAtLeast(clampedStart)
                    val clampedEnd = if (durationMs > 0L) rawEnd.coerceAtMost(durationMs).coerceAtLeast(clampedStart) else rawEnd
                    val rawConf = when {
                        segObj.has("conf") && !segObj.isNull("conf") -> segObj.optDouble("conf", 1.0)
                        segObj.has("confidence") && !segObj.isNull("confidence") -> segObj.optDouble("confidence", 1.0)
                        else -> 1.0
                    }
                    val safeConf = if (rawConf.isFinite()) rawConf.toFloat().coerceIn(0f, 1f) else 1.0f
                    parsedSegments += AudioTranscriptionSegment(
                        text = segText,
                        startMs = clampedStart,
                        endMs = clampedEnd,
                        confidence = safeConf,
                    )
                    prevEnd = clampedEnd
                }
            }
            AudioTranscriptionResult(
                ok = okFlag && err.isEmpty(),
                text = text,
                language = obj.optString("language", obj.optString("lang", "")).trim(),
                rtf = obj.optDouble("rtf", 0.0).toFloat().coerceAtLeast(0f),
                durationMs = durationMs,
                error = err,
                segments = parsedSegments,
            )
        }.getOrElse {
            AudioTranscriptionResult(ok = false, error = "Malformed ASR JSON response")
        }
    }

    fun parseCapabilitiesJson(rawJson: String, nativeLoadedFallback: Boolean = false): AudioEngineCapabilities {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return AudioEngineCapabilities(nativeLoaded = nativeLoadedFallback)
        }
        return runCatching {
            val obj = JSONObject(trimmed)
            AudioEngineCapabilities(
                nativeLoaded = obj.optBoolean("native_loaded", nativeLoadedFallback),
                asrReady = obj.optBoolean("asr_ready", false),
                ttsReady = obj.optBoolean("tts_ready", false),
                fullDuplexVad = obj.optBoolean("full_duplex_vad", false),
                swaySampling = obj.optBoolean("sway_sampling", false),
                jniExports = obj.optInt("jni_exports", 0),
                sampleRateAsr = obj.optInt("sample_rate_asr", 16_000),
                sampleRateTts = obj.optInt("sample_rate_tts", 24_000),
                backend = obj.optString("backend", if (nativeLoadedFallback) "neon_cpu" else "unavailable"),
                streamingPcm50Hz = obj.optBoolean("streaming_pcm_50hz", false),
                timestampedSegments = obj.optBoolean("timestamped_segments", false),
                supertonic3Supported = obj.optBoolean("supertonic3", false),
                smartTurnV3Supported = obj.optBoolean("smart_turn_v3", false),
                eagerDuplexSupported = obj.optBoolean("eager_duplex", false),
                defaultStepsSupertonic3 = obj.optInt("default_steps_st3", SUPERTONIC3_DEFAULT_STEPS)
                    .coerceIn(1, 32),
                ttsModelName = obj.optString("tts_model", "").trim(),
                npuAudioHmxSupported = obj.optBoolean("npu_audio_hmx", false),
            )
        }.getOrElse {
            AudioEngineCapabilities(nativeLoaded = nativeLoadedFallback)
        }
    }

    private fun buildErrorJson(message: String): String =
        JSONObject().apply {
            put("ok", false)
            put("text", "")
            put("error", message)
        }.toString()
}

/**
 * Production [HarmonyAudioBackend] backed by `libharmony_audio_engine.so` via [HarmonyAudioNative].
 */
object NativeHarmonyAudioBackend : HarmonyAudioBackend {
    override val isAvailable: Boolean
        get() = HarmonyAudioNative.ensureLoaded()

    override val unavailableReason: String
        get() {
            HarmonyAudioNative.ensureLoaded()
            return HarmonyAudioNative.nativeLoadError ?: "libharmony_audio_engine.so not bundled"
        }

    override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long =
        HarmonyAudioNative.safeOpen(asrModelPath, ttsModelPath, nThreads)

    override fun close(handle: Long) = HarmonyAudioNative.safeClose(handle)

    override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String =
        HarmonyAudioNative.safeTranscribeWav(handle, wavPath, langHint)

    override fun synthesizeToWav(
        handle: Long,
        text: String,
        langHint: String,
        outWavPath: String,
        speed: Float,
    ): Int = HarmonyAudioNative.safeSynthesizeToWav(handle, text, langHint, outWavPath, speed)

    override fun getCapabilities(handle: Long): String =
        HarmonyAudioNative.safeGetCapabilities(handle)

    override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float =
        HarmonyAudioNative.safeVadStep(handle, pcm16, sampleRate)

    override fun vadReset(handle: Long) =
        HarmonyAudioNative.safeVadReset(handle)

    override fun transcribePcm16(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int,
        langHint: String,
    ): String = HarmonyAudioNative.safeTranscribePcm16(handle, pcm16, sampleRate, langHint)

    override fun synthesizePcm16(
        handle: Long,
        text: String,
        langHint: String,
        speed: Float,
        odeSteps: Int,
        useMidpoint: Boolean,
        outSampleRate: Int,
    ): ShortArray? = HarmonyAudioNative.safeSynthesizePcm16(
        handle = handle,
        text = text,
        langHint = langHint,
        speed = speed,
        odeSteps = odeSteps,
        useMidpoint = useMidpoint,
        outSampleRate = outSampleRate,
    )

    override fun synthesizePcm16Streaming(
        handle: Long,
        text: String,
        langHint: String,
        speed: Float,
        odeSteps: Int,
        useMidpoint: Boolean,
        outSampleRate: Int,
        callback: PcmChunkCallback,
    ): Int = HarmonyAudioNative.safeSynthesizePcm16Streaming(
        handle = handle,
        text = text,
        langHint = langHint,
        speed = speed,
        odeSteps = odeSteps,
        useMidpoint = useMidpoint,
        outSampleRate = outSampleRate,
        callback = callback,
    )

    override fun abortTts(handle: Long) = HarmonyAudioNative.safeTtsAbort(handle)

    override fun smartTurnLoad(modelPath: String, nThreads: Int): Long =
        HarmonyAudioNative.safeSmartTurnLoad(modelPath, nThreads)

    override fun smartTurnPredict(
        handle: Long,
        pcm16: ShortArray,
        sampleRate: Int,
        threshold: Float,
    ): Float = HarmonyAudioNative.safeSmartTurnPredict(handle, pcm16, sampleRate, threshold)

    override fun smartTurnUnload(handle: Long) = HarmonyAudioNative.safeSmartTurnUnload(handle)
}
