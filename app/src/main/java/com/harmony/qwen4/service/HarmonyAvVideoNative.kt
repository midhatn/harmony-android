// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.service

import android.os.Looper
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Structured capabilities snapshot returned by `libharmony_av_video_engine.so`
 * (`Java_com_harmony_qwen4_service_HarmonyAvVideoNative_nativeGetCapabilities`).
 */
data class AvVideoCapabilities(
    val ready: Boolean = false,
    val ced: Boolean = false,
    val campp: Boolean = false,
    val faceDet: Boolean = false,
    val lrasd: Boolean = false,
    val embedDim: Int = 0,
    val nClasses: Int = 0,
) {
    val canDiarize: Boolean
        get() = ready && campp

    val canAttributeVisualBursts: Boolean
        get() = ready && faceDet && lrasd
}

/**
 * Single speaker turn returned by `nativeAnalyzeWavJson`:
 * `CAM++` spectral cluster + `CED-Tiny` overlapping allowlisted soundscape tags +
 * SNR-gated prosody delivery cue (`""`, `"loud/animated"`, `"quiet/soft"`, or `"snr-suppressed"`).
 */
data class AvVideoDiarizeTurn(
    val startMs: Long,
    val endMs: Long,
    val speakerId: Int,
    val snrDb: Float = 0f,
    val delivery: String = "",
    val rawEvents: String = "",
    val eventLabels: List<String> = emptyList(),
) {
    val durationMs: Long
        get() = (endMs - startMs).coerceAtLeast(0L)

    /**
     * SNR-gated delivery cue suitable for multimodal prompt grounding.
     * Suppresses blank strings and `"snr-suppressed"` so noisy turns never emit bogus prosody.
     */
    val effectiveProsodyCue: String?
        get() {
            val clean = delivery.trim()
            if (clean.isEmpty() || clean.equals("snr-suppressed", ignoreCase = true)) return null
            return clean
        }
}

/**
 * Soundscape acoustic event span discovered by `CED-Tiny` (`AudioSet-527` allowlisted tags).
 */
data class AvVideoEventSpan(
    val startMs: Long,
    val endMs: Long,
    val score: Float,
    val label: String,
)

/**
 * Structured result parsed from `HarmonyAvVideoNative.nativeAnalyzeWavJson`.
 */
data class AvVideoDiarizeResult(
    val ok: Boolean,
    val nSpeakers: Int = 0,
    val noiseFloorDb: Float = -70f,
    val turns: List<AvVideoDiarizeTurn> = emptyList(),
    val events: List<AvVideoEventSpan> = emptyList(),
    val error: String = "",
)

/**
 * Structured result parsed from `HarmonyAvVideoNative.nativeAttributeBurstJson`
 * (`metrika-labs/FaceDetector-small` Apache-2.0 face detection + L1>28 shot-cut guard + `LR-ASD` active-speaker scoring).
 *
 * Fail-closed abstention: [isAttributed] is `true` ONLY when native succeeded, `abstained == false`,
 * `activeFaceIdx >= 0`, `activeScore >= 0f`, multi-face `margin >= MIN_MULTI_FACE_MARGIN`, and
 * [position] is a recognized spatial side (`"left"`, `"right"`, or `"center"`).
 */
data class AvVideoBurstAttribution(
    val ok: Boolean,
    val speakerId: Int = 0,
    val nFaces: Int = 0,
    val nShotCuts: Int = 0,
    val activeFaceIdx: Int = -1,
    val activeScore: Float = 0f,
    val margin: Float = 0f,
    val abstained: Boolean = true,
    val position: String = "",
    val xPct: Int = -1,
    val error: String = "",
) {
    val effectivePosition: String?
        get() {
            if (!ok || error.isNotEmpty() || abstained || activeFaceIdx < 0) return null
            if (!activeScore.isFinite() || activeScore < MIN_ACTIVE_SCORE) return null
            if (nFaces >= 2 && (!margin.isFinite() || margin < MIN_MULTI_FACE_MARGIN)) return null
            val norm = position.trim().lowercase(Locale.ROOT)
            return norm.takeIf { it in VALID_POSITIONS }
        }

    val isAttributed: Boolean
        get() = effectivePosition != null

    companion object {
        const val MIN_ACTIVE_SCORE: Float = 0.0f
        const val MIN_MULTI_FACE_MARGIN: Float = 0.35f
        val VALID_POSITIONS: Set<String> = setOf("left", "right", "center")
    }
}

/**
 * Pure JVM-testable backend interface wrapping `libharmony_av_video_engine.so`
 * (`src_audio/q4_av_video_jni.c`, merged Engine PR `#261`).
 */
interface HarmonyAvVideoBackend {
    val isAvailable: Boolean
    val unavailableReason: String

    fun open(
        cedPath: String?,
        camppPath: String?,
        faceDetPath: String?,
        lrasdPath: String?,
        nThreads: Int = HarmonyAvVideoNative.DEFAULT_THREADS,
    ): Long

    fun close(handle: Long)

    fun getCapabilities(handle: Long): String

    fun analyzeWavJson(
        handle: Long,
        wavPath: String,
        maxSpeakers: Int = HarmonyAvVideoNative.DEFAULT_MAX_SPEAKERS,
    ): String

    fun attributeBurstJson(
        handle: Long,
        framesBytes: ByteArray,
        nFrames: Int,
        width: Int,
        height: Int,
        channels: Int,
        isBgr: Boolean,
        pcm16: ShortArray,
        sampleRate: Int,
        speakerId: Int,
    ): String
}

/**
 * `UnsatisfiedLinkError`-safe JNI bridge to `libharmony_av_video_engine.so`
 * (`src_audio/q4_av_video_jni.c`, merged Engine PR `#261`).
 *
 * Exact **5 JNI exports** synced 1:1 with `src_audio/harmony_av_video_jni.map`:
 * 1. [nativeOpen]
 * 2. [nativeClose]
 * 3. [nativeGetCapabilities]
 * 4. [nativeAnalyzeWavJson]
 * 5. [nativeAttributeBurstJson]
 *
 * Compiled for Base ARMv8.0-A NEON with runtime I8MM/SDOT dispatch; degrades fail-closed with
 * `0` crashes whenever `libharmony_av_video_engine.so` is absent on host JVM or unbundled APKs.
 */
object HarmonyAvVideoNative {
    const val NATIVE_LIB_NAME: String = "harmony_av_video_engine"
    const val EXPECTED_JNI_EXPORT_COUNT: Int = 5
    const val DEFAULT_THREADS: Int = 4
    const val MAX_THREADS: Int = 16
    const val DEFAULT_MAX_SPEAKERS: Int = 4
    const val MAX_SPEAKERS: Int = 8
    const val MAX_BURST_DIM: Int = 8_192
    const val MAX_BURST_FRAMES: Int = 60_000
    const val MAX_BURST_SAMPLE_RATE: Int = 192_000

    private val loadAttempted = AtomicBoolean(false)
    private val scoreSuffixRegex = Regex("""\s*\([0-9]+(?:\.[0-9]+)?\)\s*$""")

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var nativeLoadError: String? = null
        private set

    fun isLibraryAvailable(): Boolean = ensureLoaded()

    fun ensureLoaded(): Boolean {
        if (isNativeLoaded) return true
        if (loadAttempted.get()) return isNativeLoaded
        return ensureLoadedSynchronized()
    }

    @Synchronized
    private fun ensureLoadedSynchronized(): Boolean {
        if (loadAttempted.get()) return isNativeLoaded
        try {
            System.loadLibrary(NATIVE_LIB_NAME)
            isNativeLoaded = true
            nativeLoadError = null
        } catch (t: Throwable) {
            isNativeLoaded = false
            nativeLoadError = "${t::class.java.simpleName}: ${t.message ?: "av video engine library unavailable"}"
        } finally {
            loadAttempted.set(true)
        }
        return isNativeLoaded
    }

    @JvmStatic
    external fun nativeOpen(
        cedPath: String?,
        camppPath: String?,
        faceDetPath: String?,
        lrasdPath: String?,
        nThreads: Int,
    ): Long

    @JvmStatic
    external fun nativeClose(handle: Long)

    @JvmStatic
    external fun nativeGetCapabilities(handle: Long): String

    @JvmStatic
    external fun nativeAnalyzeWavJson(
        handle: Long,
        wavPath: String,
        maxSpeakers: Int,
    ): String

    @JvmStatic
    external fun nativeAttributeBurstJson(
        handle: Long,
        framesBytes: ByteArray,
        nFrames: Int,
        width: Int,
        height: Int,
        channels: Int,
        isBgr: Boolean,
        pcm16: ShortArray,
        sampleRate: Int,
        speakerId: Int,
    ): String

    internal fun isRunningOnAndroidMainThread(): Boolean = runCatching {
        Looper.getMainLooper()?.isCurrentThread == true
    }.getOrDefault(false)

    fun safeOpen(
        cedPath: String?,
        camppPath: String?,
        faceDetPath: String?,
        lrasdPath: String?,
        nThreads: Int = DEFAULT_THREADS,
    ): Long {
        if (isRunningOnAndroidMainThread()) {
            nativeLoadError = "HarmonyAvVideoNative.safeOpen() refused on Main UI thread to prevent ANR"
            return 0L
        }
        if (!ensureLoaded()) return 0L
        val cleanCed = cedPath?.trim()?.takeIf { it.isNotEmpty() }
        val cleanCampp = camppPath?.trim()?.takeIf { it.isNotEmpty() }
        val cleanFaceDet = faceDetPath?.trim()?.takeIf { it.isNotEmpty() }
        val cleanLrasd = lrasdPath?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanCed == null && cleanCampp == null && cleanFaceDet == null && cleanLrasd == null) {
            return 0L
        }
        return try {
            nativeOpen(
                cedPath = cleanCed,
                camppPath = cleanCampp,
                faceDetPath = cleanFaceDet,
                lrasdPath = cleanLrasd,
                nThreads = nThreads.coerceIn(1, MAX_THREADS),
            )
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeOpen symbol unavailable"
            0L
        } catch (t: Throwable) {
            nativeLoadError = t.message ?: "nativeOpen failed"
            0L
        }
    }

    fun safeClose(handle: Long) {
        if (!isNativeLoaded || handle <= 0L) return
        try {
            nativeClose(handle)
        } catch (_: Throwable) {
            // Safe teardown
        }
    }

    fun safeGetCapabilities(handle: Long): String {
        if (!isNativeLoaded || handle <= 0L) {
            return """{"ready":false}"""
        }
        return try {
            nativeGetCapabilities(handle)
        } catch (_: Throwable) {
            """{"ready":false}"""
        }
    }

    fun safeAnalyzeWavJson(
        handle: Long,
        wavPath: String,
        maxSpeakers: Int = DEFAULT_MAX_SPEAKERS,
    ): String {
        if (!isNativeLoaded) {
            return buildErrorJson(nativeLoadError ?: "libharmony_av_video_engine.so not loaded")
        }
        if (handle <= 0L) {
            return buildErrorJson("engine_not_ready")
        }
        val cleanPath = wavPath.trim()
        if (cleanPath.isEmpty()) {
            return buildErrorJson("invalid_wav_path")
        }
        return try {
            nativeAnalyzeWavJson(handle, cleanPath, maxSpeakers.coerceIn(1, MAX_SPEAKERS))
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeAnalyzeWavJson symbol unavailable"
            buildErrorJson(nativeLoadError.orEmpty())
        } catch (t: Throwable) {
            buildErrorJson(t.message ?: "nativeAnalyzeWavJson failed")
        }
    }

    fun safeAttributeBurstJson(
        handle: Long,
        framesBytes: ByteArray,
        nFrames: Int,
        width: Int,
        height: Int,
        channels: Int,
        isBgr: Boolean,
        pcm16: ShortArray,
        sampleRate: Int,
        speakerId: Int,
    ): String {
        if (!isNativeLoaded) {
            return buildErrorJson(nativeLoadError ?: "libharmony_av_video_engine.so not loaded")
        }
        if (handle <= 0L) {
            return buildErrorJson("engine_not_ready")
        }
        if (nFrames !in 1..MAX_BURST_FRAMES ||
            width !in 1..MAX_BURST_DIM ||
            height !in 1..MAX_BURST_DIM ||
            (channels != 1 && channels != 3) ||
            sampleRate !in 1..MAX_BURST_SAMPLE_RATE ||
            framesBytes.isEmpty() ||
            pcm16.isEmpty()
        ) {
            return buildErrorJson("invalid_args")
        }
        val expectedBytes = nFrames.toLong() * width.toLong() * height.toLong() * channels.toLong()
        if (expectedBytes <= 0L || framesBytes.size.toLong() < expectedBytes) {
            return buildErrorJson("short_buffer")
        }
        return try {
            nativeAttributeBurstJson(
                handle = handle,
                framesBytes = framesBytes,
                nFrames = nFrames,
                width = width,
                height = height,
                channels = channels,
                isBgr = isBgr,
                pcm16 = pcm16,
                sampleRate = sampleRate,
                speakerId = speakerId.coerceAtLeast(1),
            )
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeAttributeBurstJson symbol unavailable"
            buildErrorJson(nativeLoadError.orEmpty())
        } catch (t: Throwable) {
            buildErrorJson(t.message ?: "nativeAttributeBurstJson failed")
        }
    }

    /**
     * Parses comma-separated `CED-Tiny` turn event strings produced by `q4_av_diarize.c`
     * (e.g. `"Music (0.82), Clapping (0.61)"`) into clean deduplicated labels (`["Music", "Clapping"]`).
     */
    fun parseTurnEventLabels(rawEvents: String): List<String> {
        val trimmed = rawEvents.trim()
        if (trimmed.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>()
        for (part in trimmed.split(',')) {
            val cleaned = scoreSuffixRegex.replace(part.trim(), "").trim()
            if (cleaned.isNotEmpty() && seen.add(cleaned.lowercase(Locale.ROOT))) {
                out += cleaned
            }
        }
        return out
    }

    fun parseCapabilitiesJson(rawJson: String): AvVideoCapabilities {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return AvVideoCapabilities(ready = false)
        return runCatching {
            val obj = JSONObject(trimmed)
            AvVideoCapabilities(
                ready = obj.optBoolean("ready", false),
                ced = obj.optBoolean("ced", false),
                campp = obj.optBoolean("campp", false),
                faceDet = obj.optBoolean("facedet", false),
                lrasd = obj.optBoolean("lrasd", false),
                embedDim = obj.optInt("embed_dim", 0).coerceAtLeast(0),
                nClasses = obj.optInt("n_classes", 0).coerceAtLeast(0),
            )
        }.getOrElse {
            AvVideoCapabilities(ready = false)
        }
    }

    fun parseAnalyzeWavJson(rawJson: String): AvVideoDiarizeResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return AvVideoDiarizeResult(ok = false, error = "empty_response")
        }
        return runCatching {
            val obj = JSONObject(trimmed)
            val err = obj.optString("error", "").trim()
            if (err.isNotEmpty()) {
                return@runCatching AvVideoDiarizeResult(ok = false, error = err)
            }
            val nSpeakers = obj.optInt("n_speakers", 0).coerceAtLeast(0)
            val rawNoiseFloor = obj.optDouble("noise_floor_db", -70.0)
            val noiseFloorDb = if (rawNoiseFloor.isFinite()) rawNoiseFloor.toFloat() else -70f

            val turns = mutableListOf<AvVideoDiarizeTurn>()
            val turnsArr = obj.optJSONArray("turns")
            if (turnsArr != null) {
                for (i in 0 until turnsArr.length()) {
                    val t = turnsArr.optJSONObject(i) ?: continue
                    val startMs = t.optLong("start_ms", 0L).coerceAtLeast(0L)
                    val endMs = t.optLong("end_ms", startMs).coerceAtLeast(startMs)
                    val spkId = t.optInt("speaker_id", 1).coerceAtLeast(1)
                    val rawSnr = t.optDouble("snr_db", 0.0)
                    val snrDb = if (rawSnr.isFinite()) rawSnr.toFloat() else 0f
                    val delivery = if (t.isNull("delivery")) "" else t.optString("delivery", "").trim()
                    val rawEv = if (t.isNull("events")) "" else t.optString("events", "").trim()
                    turns += AvVideoDiarizeTurn(
                        startMs = startMs,
                        endMs = endMs,
                        speakerId = spkId,
                        snrDb = snrDb,
                        delivery = delivery,
                        rawEvents = rawEv,
                        eventLabels = parseTurnEventLabels(rawEv),
                    )
                }
            }

            val events = mutableListOf<AvVideoEventSpan>()
            val eventsArr = obj.optJSONArray("events")
            if (eventsArr != null) {
                for (i in 0 until eventsArr.length()) {
                    val e = eventsArr.optJSONObject(i) ?: continue
                    val label = if (e.isNull("label")) "" else e.optString("label", "").trim()
                    if (label.isEmpty()) continue
                    val startMs = e.optLong("start_ms", 0L).coerceAtLeast(0L)
                    val endMs = e.optLong("end_ms", startMs).coerceAtLeast(startMs)
                    val rawScore = e.optDouble("score", 0.0)
                    val score = if (rawScore.isFinite()) rawScore.toFloat().coerceIn(0f, 1f) else 0f
                    events += AvVideoEventSpan(
                        startMs = startMs,
                        endMs = endMs,
                        score = score,
                        label = label,
                    )
                }
            }

            AvVideoDiarizeResult(
                ok = true,
                nSpeakers = maxOf(nSpeakers, turns.map { it.speakerId }.distinct().size),
                noiseFloorDb = noiseFloorDb,
                turns = turns.sortedBy { it.startMs },
                events = events.sortedBy { it.startMs },
            )
        }.getOrElse {
            AvVideoDiarizeResult(ok = false, error = "malformed_json")
        }
    }

    fun parseAttributeBurstJson(rawJson: String): AvVideoBurstAttribution {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return AvVideoBurstAttribution(ok = false, abstained = true, error = "empty_response")
        }
        return runCatching {
            val obj = JSONObject(trimmed)
            val err = obj.optString("error", "").trim()
            if (err.isNotEmpty()) {
                return@runCatching AvVideoBurstAttribution(ok = false, abstained = true, error = err)
            }
            val speakerId = obj.optInt("speaker_id", 0).coerceAtLeast(0)
            val nFaces = obj.optInt("n_faces", 0).coerceAtLeast(0)
            val nShotCuts = obj.optInt("n_shot_cuts", 0).coerceAtLeast(0)
            val activeFaceIdx = obj.optInt("active_face_idx", -1)
            val rawScore = obj.optDouble("active_score", 0.0)
            val activeScore = if (rawScore.isFinite()) rawScore.toFloat() else 0f
            val rawMargin = obj.optDouble("margin", 0.0)
            val margin = if (rawMargin.isFinite()) rawMargin.toFloat() else 0f
            val abstained = obj.optBoolean("abstained", true)
            val pos = if (obj.isNull("position")) "" else obj.optString("position", "").trim().lowercase(Locale.ROOT)
            val xPct = obj.optInt("x_pct", -1)

            // Defense-in-depth fail-closed normalization matching q4_av_visual_asd.c
            val failClosedAbstained = abstained ||
                activeFaceIdx < 0 ||
                activeScore < AvVideoBurstAttribution.MIN_ACTIVE_SCORE ||
                (nFaces >= 2 && margin < AvVideoBurstAttribution.MIN_MULTI_FACE_MARGIN) ||
                pos !in AvVideoBurstAttribution.VALID_POSITIONS

            AvVideoBurstAttribution(
                ok = true,
                speakerId = speakerId,
                nFaces = nFaces,
                nShotCuts = nShotCuts,
                activeFaceIdx = if (failClosedAbstained) -1 else activeFaceIdx,
                activeScore = activeScore,
                margin = margin,
                abstained = failClosedAbstained,
                position = if (failClosedAbstained) "" else pos,
                xPct = if (failClosedAbstained) -1 else xPct.coerceIn(0, 100),
            )
        }.getOrElse {
            AvVideoBurstAttribution(ok = false, abstained = true, error = "malformed_json")
        }
    }

    private fun buildErrorJson(message: String): String =
        JSONObject().apply {
            put("error", message)
        }.toString()
}

/**
 * Production [HarmonyAvVideoBackend] backed by `libharmony_av_video_engine.so` via [HarmonyAvVideoNative].
 */
object NativeHarmonyAvVideoBackend : HarmonyAvVideoBackend {
    override val isAvailable: Boolean
        get() = HarmonyAvVideoNative.isLibraryAvailable()

    override val unavailableReason: String
        get() {
            HarmonyAvVideoNative.ensureLoaded()
            return HarmonyAvVideoNative.nativeLoadError ?: "libharmony_av_video_engine.so not bundled"
        }

    override fun open(
        cedPath: String?,
        camppPath: String?,
        faceDetPath: String?,
        lrasdPath: String?,
        nThreads: Int,
    ): Long = HarmonyAvVideoNative.safeOpen(cedPath, camppPath, faceDetPath, lrasdPath, nThreads)

    override fun close(handle: Long) = HarmonyAvVideoNative.safeClose(handle)

    override fun getCapabilities(handle: Long): String =
        HarmonyAvVideoNative.safeGetCapabilities(handle)

    override fun analyzeWavJson(
        handle: Long,
        wavPath: String,
        maxSpeakers: Int,
    ): String = HarmonyAvVideoNative.safeAnalyzeWavJson(handle, wavPath, maxSpeakers)

    override fun attributeBurstJson(
        handle: Long,
        framesBytes: ByteArray,
        nFrames: Int,
        width: Int,
        height: Int,
        channels: Int,
        isBgr: Boolean,
        pcm16: ShortArray,
        sampleRate: Int,
        speakerId: Int,
    ): String = HarmonyAvVideoNative.safeAttributeBurstJson(
        handle = handle,
        framesBytes = framesBytes,
        nFrames = nFrames,
        width = width,
        height = height,
        channels = channels,
        isBgr = isBgr,
        pcm16 = pcm16,
        sampleRate = sampleRate,
        speakerId = speakerId,
    )
}

/**
 * Thread-safe, ref-counted [AutoCloseable] session wrapper for `HarmonyAvVideoNative`.
 *
 * Mirrors the graceful in-flight drain in `q4_av_video_jni.c` and the `0 MB` idle RAM lifecycle of
 * `HarmonyAudioNative` / `OfflineAudioOrchestrator`:
 * - Active calls borrow the native handle under a lock; [close] marks the handle closing, awaits
 *   all active calls cleanly, and calls `backend.close(handle)` at most once (triggering `munmap`
 *   + `q4_aud_scratch_release()` in native C for `0 MB` idle RAM).
 */
class HarmonyAvVideoSession private constructor(
    private val backend: HarmonyAvVideoBackend,
    initialHandle: Long,
) : AutoCloseable {

    private val lock = ReentrantLock()
    private val drainCond = lock.newCondition()
    private var handle: Long = initialHandle
    private var activeCalls: Int = 0
    private var closing: Boolean = false
    private var closed: Boolean = false
    private var closeCompleted: Boolean = false

    val isOpen: Boolean
        get() = lock.withLock { !closing && !closed && handle > 0L }

    private inline fun <T> withHandle(fallback: () -> T, block: (Long) -> T): T {
        val h = lock.withLock {
            if (closing || closed || handle <= 0L) return fallback()
            activeCalls++
            handle
        }
        return try {
            block(h)
        } finally {
            lock.withLock {
                activeCalls = (activeCalls - 1).coerceAtLeast(0)
                if (activeCalls == 0 && closing) {
                    drainCond.signalAll()
                }
            }
        }
    }

    fun getCapabilities(): AvVideoCapabilities = withHandle(
        fallback = { AvVideoCapabilities(ready = false) },
    ) { h ->
        HarmonyAvVideoNative.parseCapabilitiesJson(backend.getCapabilities(h))
    }

    fun analyzeWav(
        wavPath: String,
        maxSpeakers: Int = HarmonyAvVideoNative.DEFAULT_MAX_SPEAKERS,
    ): AvVideoDiarizeResult = withHandle(
        fallback = { AvVideoDiarizeResult(ok = false, error = "session_closed") },
    ) { h ->
        HarmonyAvVideoNative.parseAnalyzeWavJson(
            backend.analyzeWavJson(h, wavPath, maxSpeakers.coerceIn(1, HarmonyAvVideoNative.MAX_SPEAKERS)),
        )
    }

    fun attributeBurst(
        framesBytes: ByteArray,
        nFrames: Int,
        width: Int,
        height: Int,
        channels: Int,
        isBgr: Boolean,
        pcm16: ShortArray,
        sampleRate: Int,
        speakerId: Int,
    ): AvVideoBurstAttribution = withHandle(
        fallback = { AvVideoBurstAttribution(ok = false, abstained = true, error = "session_closed") },
    ) { h ->
        HarmonyAvVideoNative.parseAttributeBurstJson(
            backend.attributeBurstJson(
                handle = h,
                framesBytes = framesBytes,
                nFrames = nFrames,
                width = width,
                height = height,
                channels = channels,
                isBgr = isBgr,
                pcm16 = pcm16,
                sampleRate = sampleRate,
                speakerId = speakerId,
            ),
        )
    }

    override fun close() {
        var interrupted = false
        val toClose: Long = lock.withLock {
            if (closeCompleted) return
            if (closing) {
                while (!closeCompleted) {
                    try {
                        drainCond.await()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt()
                }
                return
            }
            closing = true
            while (activeCalls > 0) {
                try {
                    drainCond.await()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            val h = handle
            handle = 0L
            closed = true
            h
        }
        try {
            if (toClose > 0L) {
                runCatching { backend.close(toClose) }
            }
        } finally {
            lock.withLock {
                closeCompleted = true
                drainCond.signalAll()
            }
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    companion object {
        fun openOrNull(
            cedPath: String? = null,
            camppPath: String? = null,
            faceDetPath: String? = null,
            lrasdPath: String? = null,
            nThreads: Int = HarmonyAvVideoNative.DEFAULT_THREADS,
            backend: HarmonyAvVideoBackend = NativeHarmonyAvVideoBackend,
        ): HarmonyAvVideoSession? {
            if (!backend.isAvailable) return null
            val handle = backend.open(
                cedPath = cedPath,
                camppPath = camppPath,
                faceDetPath = faceDetPath,
                lrasdPath = lrasdPath,
                nThreads = nThreads.coerceIn(1, HarmonyAvVideoNative.MAX_THREADS),
            )
            if (handle <= 0L) return null
            return HarmonyAvVideoSession(backend = backend, initialHandle = handle)
        }
    }
}
