// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import androidx.compose.runtime.Immutable
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.NpuLeaseToken
import com.harmony.qwen4.engine.NpuTenant
import com.harmony.qwen4.engine.VoiceNpuStatusResolver
import com.harmony.qwen4.engine.VoiceTurnPhase
import com.harmony.qwen4.arabic.TashkeelKitabPreDiacritizer
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.InstalledAudioPacksStatus
import com.harmony.qwen4.service.AudioEngineCapabilities
import com.harmony.qwen4.service.AudioTranscriptionResult
import com.harmony.qwen4.service.AudioTranscriptionSegment
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.NativeHarmonyAudioBackend
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Ref-counted native audio handle lease preventing cross-thread use-after-free (`SIGSEGV`) when
 * 8 GB turn-taking swaps between ASR-only and TTS-only handles or releases weights during teardown.
 */
interface AudioHandleLease {
    /** Borrows an ASR-capable handle for [block]; guarantees `backend.close(h)` waits until [block] exits. */
    fun <T> withAsrHandle(block: (handle: Long) -> T): T

    /** Borrows a TTS-capable handle for [block]; guarantees `backend.close(h)` waits until [block] exits. */
    fun <T> withTtsHandle(block: (handle: Long) -> T): T

    /**
     * Non-opening `<= 20 ms` barge-in & teardown abort hook: invokes `backend.abortTts` safely
     * under a ref-counted borrow of any open/retiring handle without opening `.q4aud` weights.
     */
    fun abortActiveTtsSafe()

    /**
     * Non-opening VAD handle borrow: uses `0L` (native mutex-guarded static fallback VAD) so 20 ms
     * `processMicFrame` ticks and `stop()` never open, swap, or contend on `.q4aud` weights.
     */
    fun <T> withVadHandle(block: (handle: Long) -> T): T = block(0L)

    /**
     * Ref-counted borrow lease for V8 Smart Turn v3 (`Q4ST`) preventing concurrent native C UAF
     * (`nativeSmartTurnUnload` defers until all active `nativeSmartTurnPredict` borrows exit).
     */
    fun <T> withSmartTurnHandle(block: (handle: Long) -> T): T = block(0L)
}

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
@Immutable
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
    private val memTotalMbProvider: () -> Long = { 0L },
    private val arabicPreDiacritizer: (String) -> String = TashkeelKitabPreDiacritizer::preDiacritizeForSpeech,
    private val packInspector: (File) -> InstalledAudioPacksStatus = { dir ->
        AudioModelCatalog.inspectInstalledPacks(dir)
    },
    private val npuLease: NdGuardNpuLease = NdGuardNpuLease.shared,
    private val envSetter: (String, String) -> Unit = { key, value ->
        runCatching { Os.setenv(key, value, true) }
    },
) : AudioHandleLease {
    private data class PackDirFingerprint(
        val dirExists: Boolean,
        val dirLastModifiedMs: Long,
        val packFileCount: Int,
        val totalPackBytes: Long,
        val entriesHash: Long,
    )

    private class HandleEntry(
        val handle: Long,
        val asrPath: String,
        val ttsPath: String,
        var refCount: Int = 0,
        var closeRequested: Boolean = false,
        var closed: Boolean = false,
        var ttsAborted: Boolean = false,
    )

    private class SmartTurnEntry(
        val handle: Long,
        val path: String,
        var refCount: Int = 0,
        var closeRequested: Boolean = false,
        var closed: Boolean = false,
    )

    private val lock = ReentrantLock()
    private val retiredCondition = lock.newCondition()
    private var activeEntry: HandleEntry? = null
    private val retiringEntries = mutableListOf<HandleEntry>()
    private var openingInProgress: Boolean = false
    private var sessionGeneration: Long = 0L
    private val threadBorrowDepth = ThreadLocal.withInitial { 0 }

    private val smartTurnLock = ReentrantLock()
    private var activeSmartTurn: SmartTurnEntry? = null
    private val retiringSmartTurns = mutableListOf<SmartTurnEntry>()
    private var smartTurnGeneration: Long = 0L

    private val packCacheLock = Any()
    private var cachedPackFingerprint: PackDirFingerprint? = null
    private var cachedPackStatus: InstalledAudioPacksStatus? = null
    private var cachedLocalPackEpoch: Long = -1L
    private var cachedGlobalPackEpoch: Long = -1L
    private val localPackCacheEpoch = AtomicLong(0L)

    @Volatile
    private var supertonic3Steps: Int = HarmonyAudioNative.SUPERTONIC3_DEFAULT_STEPS

    @Volatile
    private var voiceHexagonNpuOffloadEnabled: Boolean = HarmonyPreferences.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD

    @Volatile
    private var voiceForceCpuFallback: Boolean = false

    private val voiceNpuLeaseLock = Any()
    private var voiceNpuLeaseToken: NpuLeaseToken? = null
    private val activeNativeOpenOps = AtomicInteger(0)

    fun setSupertonic3Steps(steps: Int) {
        supertonic3Steps = HarmonyAudioNative.clampSupertonic3Steps(steps)
    }

    fun currentSupertonic3Steps(): Int = supertonic3Steps

    /**
     * Updates the v4.1/v4.2 Voice Hexagon NPU Offload (CDSP Hypervisor) preference (`1` vs `0`)
     * gated by [NdGuardNpuLease] single-owner Hexagon isolation (`V42_ENGINE_APK_ABI_CONTRACT [M3]`):
     * never exports `"1"` when `:engine` (`LLM_ENGINE`/`IMAGE_DIT`), `OCR_HMX`, or NDGuard
     * thermal/burst risk blocks secondary HMX access. Safe on pure-JVM host tests.
     */
    fun setVoiceHexagonNpuOffloadEnabled(enabled: Boolean, forceCpuFallback: Boolean = false) {
        voiceHexagonNpuOffloadEnabled = enabled
        voiceForceCpuFallback = forceCpuFallback
        val requested = VoiceNpuStatusResolver.resolveEnvValue(
            offloadEnabled = enabled,
            forceCpuFallback = forceCpuFallback,
        )
        if (requested != VoiceNpuStatusResolver.ENV_ENABLED) {
            val hadNpuLease = isVoiceNpuLeaseHeld()
            releaseVoiceNpuLeaseAndForceCpuEnv()
            if (hadNpuLease) {
                // Retire warm native CDSP audio/SmartTurn handles so g_aud_npu_reg.active is released
                // immediately and subsequent turns re-open on CPU (#223 item 3).
                retireNativeHandlesAfterNpuRevoke()
            }
        } else {
            synchronized(voiceNpuLeaseLock) {
                val cur = voiceNpuLeaseToken
                val canUseNpu = (cur != null && npuLease.isTokenActive(cur)) || npuLease.canAcquireSecondary()
                envSetter(
                    HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD,
                    if (canUseNpu) VoiceNpuStatusResolver.ENV_ENABLED else VoiceNpuStatusResolver.ENV_CPU_ONLY,
                )
            }
        }
    }

    fun isVoiceHexagonNpuOffloadEnabled(): Boolean = voiceHexagonNpuOffloadEnabled

    fun isVoiceNpuLeaseHeld(): Boolean = synchronized(voiceNpuLeaseLock) {
        val tok = voiceNpuLeaseToken
        tok != null && npuLease.isTokenActive(tok)
    }

    private fun retireNativeHandlesAfterNpuRevoke() {
        // releaseNativeWeightsOnly() also invokes releaseSmartTurn() under smartTurnLock.
        releaseNativeWeightsOnly()
    }

    /**
     * Acquires single-owner [NpuTenant.VOICE_NPU] lease strictly BEFORE calling `nativeOpen` or
     * `nativeSmartTurnLoad` (`q4_audio_jni.c:q4_audio_npu_auto_acquire`). Forces
     * `HARMONY_VOICE_NPU_OFFLOAD=0` (ARM64 NEON CPU fallback) whenever another tenant owns HMX or
     * NDGuard risk is elevated/critical.
     *
     * Lock discipline (#223 item 3):
     * - Calls `npuLease.tryAcquire(...)` outside `voiceNpuLeaseLock` so concurrent revocation callbacks
     *   can never deadlock against `voiceNpuLeaseLock`.
     * - Re-verifies `npuLease.isTokenActive(acq.token)` inside `voiceNpuLeaseLock` strictly before
     *   calling `envSetter("1")` so an interleaved revocation can never be overwritten.
     * - On revocation, retires warm audio + SmartTurn handles so native `g_aud_npu_reg.active`
     *   releases Hexagon CDSP immediately instead of dispatching HMX concurrently with `:engine`.
     */
    private fun acquireVoiceNpuLeaseForNativeOpen(): Boolean {
        val requestedEnv = VoiceNpuStatusResolver.resolveEnvValue(
            offloadEnabled = voiceHexagonNpuOffloadEnabled,
            forceCpuFallback = voiceForceCpuFallback,
        )
        if (requestedEnv != VoiceNpuStatusResolver.ENV_ENABLED) {
            releaseVoiceNpuLeaseAndForceCpuEnv()
            return false
        }
        val alreadyActive = synchronized(voiceNpuLeaseLock) {
            val existing = voiceNpuLeaseToken
            if (existing != null && npuLease.isTokenActive(existing)) {
                envSetter(HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD, VoiceNpuStatusResolver.ENV_ENABLED)
                true
            } else {
                false
            }
        }
        if (alreadyActive) return true

        val acq = npuLease.tryAcquire(
            tenant = NpuTenant.VOICE_NPU,
            allowSameTenantReacquire = true,
            onRevoke = {
                synchronized(voiceNpuLeaseLock) {
                    voiceNpuLeaseToken = null
                    envSetter(HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD, VoiceNpuStatusResolver.ENV_CPU_ONLY)
                }
                retireNativeHandlesAfterNpuRevoke()
            },
        )
        var tokenToReleaseOnAbort: NpuLeaseToken? = null
        val grantedAndActive = synchronized(voiceNpuLeaseLock) {
            val stillRequested = VoiceNpuStatusResolver.resolveEnvValue(
                offloadEnabled = voiceHexagonNpuOffloadEnabled,
                forceCpuFallback = voiceForceCpuFallback,
            ) == VoiceNpuStatusResolver.ENV_ENABLED
            val tok = acq.token
            if (acq.granted && tok != null && stillRequested && npuLease.isTokenActive(tok)) {
                voiceNpuLeaseToken = tok
                envSetter(HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD, VoiceNpuStatusResolver.ENV_ENABLED)
                true
            } else {
                if (acq.granted && tok != null) {
                    tokenToReleaseOnAbort = tok
                }
                voiceNpuLeaseToken = null
                envSetter(HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD, VoiceNpuStatusResolver.ENV_CPU_ONLY)
                false
            }
        }
        if (tokenToReleaseOnAbort != null) {
            npuLease.release(tokenToReleaseOnAbort)
        }
        return grantedAndActive
    }

    private fun releaseVoiceNpuLeaseAndForceCpuEnv() {
        val tok = synchronized(voiceNpuLeaseLock) {
            val prev = voiceNpuLeaseToken
            voiceNpuLeaseToken = null
            envSetter(HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD, VoiceNpuStatusResolver.ENV_CPU_ONLY)
            prev
        }
        // Strictly token-fenced release: checks (leaseId, epoch) atomically so a stale or null
        // token can NEVER wipe a newer concurrent VOICE_NPU lease (#3583 P1).
        if (tok != null) {
            npuLease.release(tok)
        }
    }

    private fun hasAnyOpenNativeHandles(): Boolean {
        if (activeNativeOpenOps.get() > 0) return true
        val audioOpen = lock.withLock { activeEntry != null || retiringEntries.isNotEmpty() }
        if (audioOpen) return true
        return smartTurnLock.withLock { activeSmartTurn != null || retiringSmartTurns.isNotEmpty() }
    }

    private fun releaseVoiceNpuLeaseIfIdle() {
        // Atomic check-and-clear under voiceNpuLeaseLock + strictly token-fenced npuLease.release(tok)
        // prevents a concurrent acquireVoiceNpuLeaseForNativeOpen() from being revoked mid-open (#223 item 3, #3583 P1).
        val tokToRelease = synchronized(voiceNpuLeaseLock) {
            if (hasAnyOpenNativeHandles()) return
            val prev = voiceNpuLeaseToken
            voiceNpuLeaseToken = null
            envSetter(HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD, VoiceNpuStatusResolver.ENV_CPU_ONLY)
            prev
        }
        if (tokToRelease != null) {
            npuLease.release(tokToRelease)
        }
    }

    /**
     * Non-opening live capabilities query against `libharmony_audio_engine.so` (`nativeGetCapabilities`):
     * safely borrows an active ref-counted handle if open, or queries `handle=0L` without loading
     * `.q4aud` weights, surfacing live `"npu_audio_hmx"` status for Developer Options.
     */
    fun queryCapabilities(): AudioEngineCapabilities {
        if (!backend.isAvailable) {
            return AudioEngineCapabilities(nativeLoaded = false, backend = "unavailable")
        }
        var borrowed: HandleEntry? = null
        lock.lock()
        try {
            val cur = activeEntry
            if (cur != null && !cur.closeRequested && !cur.closed) {
                cur.refCount++
                borrowed = cur
            }
        } finally {
            lock.unlock()
        }
        val raw = try {
            runCatching { backend.getCapabilities(borrowed?.handle ?: 0L) }.getOrDefault("")
        } finally {
            if (borrowed != null) {
                var toClose: HandleEntry? = null
                lock.lock()
                try {
                    borrowed.refCount = (borrowed.refCount - 1).coerceAtLeast(0)
                    if (borrowed.closeRequested && borrowed.refCount == 0 && !borrowed.closed) {
                        borrowed.closed = true
                        retiringEntries.remove(borrowed)
                        retiredCondition.signalAll()
                        toClose = borrowed
                    }
                } finally {
                    lock.unlock()
                }
                toClose?.let {
                    runCatching { backend.close(it.handle) }
                    releaseVoiceNpuLeaseIfIdle()
                }
            }
        }
        return HarmonyAudioNative.parseCapabilitiesJson(raw, nativeLoadedFallback = true)
    }

    /**
     * Ref-counted borrow lease for V8 `Smart Turn v3` (`Q4ST`): guarantees `nativeSmartTurnUnload`
     * NEVER frees the underlying C `q4_smart_turn_ctx_t` while `nativeSmartTurnPredict` is active
     * on the audio capture thread (`0` UAF / `0` SIGSEGV).
     */
    override fun <T> withSmartTurnHandle(block: (handle: Long) -> T): T {
        val entry = acquireSmartTurnBorrow()
        return if (entry == null) {
            block(0L)
        } else {
            try {
                block(entry.handle)
            } finally {
                releaseSmartTurnBorrow(entry)
            }
        }
    }

    private fun acquireSmartTurnBorrow(nThreads: Int = 2): SmartTurnEntry? {
        if (!backend.isAvailable) return null
        // O(1) lock-only fast path when Smart Turn v3 is already open (0 directory scans / 0 FileInputStream reads!)
        val observedGen: Long
        smartTurnLock.lock()
        try {
            val cur = activeSmartTurn
            if (cur != null && !cur.closeRequested && !cur.closed) {
                cur.refCount++
                return cur
            }
            observedGen = smartTurnGeneration
        } finally {
            smartTurnLock.unlock()
        }
        val stFile = inspectPacks().smartTurnModelFile ?: return null
        val path = stFile.absolutePath
        activeNativeOpenOps.incrementAndGet()
        var opened = 0L
        var staleToClose = 0L
        var replacedToClose: SmartTurnEntry? = null
        var borrowed: SmartTurnEntry? = null
        try {
            acquireVoiceNpuLeaseForNativeOpen()
            opened = runCatching { backend.smartTurnLoad(path, nThreads.coerceIn(1, 4)) }.getOrDefault(0L)
            if (opened != 0L) {
                smartTurnLock.lock()
                try {
                    if (smartTurnGeneration != observedGen) {
                        staleToClose = opened
                    } else {
                        val existing = activeSmartTurn
                        if (existing != null && !existing.closeRequested && !existing.closed && existing.path == path) {
                            existing.refCount++
                            borrowed = existing
                            staleToClose = opened
                        } else {
                            if (existing != null && !existing.closed) {
                                existing.closeRequested = true
                                if (existing.refCount == 0) {
                                    existing.closed = true
                                    replacedToClose = existing
                                } else {
                                    retiringSmartTurns += existing
                                }
                            }
                            val fresh = SmartTurnEntry(handle = opened, path = path, refCount = 1)
                            activeSmartTurn = fresh
                            borrowed = fresh
                        }
                    }
                } finally {
                    smartTurnLock.unlock()
                }
            }
        } finally {
            activeNativeOpenOps.decrementAndGet()
        }
        if (staleToClose != 0L) {
            runCatching { backend.smartTurnUnload(staleToClose) }
        }
        if (replacedToClose != null) {
            runCatching { backend.smartTurnUnload(replacedToClose.handle) }
        }
        if (borrowed == null) {
            releaseVoiceNpuLeaseIfIdle()
        }
        return borrowed
    }

    private fun releaseSmartTurnBorrow(entry: SmartTurnEntry) {
        var shouldClose = false
        smartTurnLock.lock()
        try {
            entry.refCount = (entry.refCount - 1).coerceAtLeast(0)
            if (entry.refCount == 0 && entry.closeRequested && !entry.closed) {
                entry.closed = true
                shouldClose = true
            }
        } finally {
            smartTurnLock.unlock()
        }
        if (shouldClose) {
            try {
                runCatching { backend.smartTurnUnload(entry.handle) }
            } finally {
                smartTurnLock.lock()
                try {
                    retiringSmartTurns.remove(entry)
                } finally {
                    smartTurnLock.unlock()
                }
                releaseVoiceNpuLeaseIfIdle()
            }
        }
    }

    fun releaseSmartTurn() {
        var toCloseNow: SmartTurnEntry? = null
        smartTurnLock.lock()
        try {
            smartTurnGeneration++
            val cur = activeSmartTurn
            if (cur != null) {
                activeSmartTurn = null
                cur.closeRequested = true
                if (cur.refCount == 0 && !cur.closed) {
                    cur.closed = true
                    toCloseNow = cur
                } else if (!cur.closed) {
                    retiringSmartTurns += cur
                }
            }
        } finally {
            smartTurnLock.unlock()
        }
        if (toCloseNow != null) {
            runCatching { backend.smartTurnUnload(toCloseNow.handle) }
        }
        releaseVoiceNpuLeaseIfIdle()
    }

    val configuredThreads: Int
        get() = nThreads.coerceIn(1, 8)

    /**
     * `true` on 8 GB / sub-8 GB devices where ASR (`~281 MiB`) and TTS (`~752 MiB`) MUST NEVER
     * be mapped simultaneously alongside Qwen4 (strict turn-taking single-component leasing).
     */
    val isTurnTakingSingleComponentMode: Boolean
        get() {
            val tier = DeviceMemoryTierPolicy.classifyRamTier(memTotalMbProvider())
            return tier == DeviceRamTier.TIER_8GB || tier == DeviceRamTier.SUB_8GB
        }

    /**
     * Explicitly invalidates the cached [inspectPacks] result for this orchestrator (call after
     * installing, updating, or deleting `.q4aud` / `.q4st` packs).
     */
    fun invalidatePackCache() {
        localPackCacheEpoch.incrementAndGet()
        synchronized(packCacheLock) {
            cachedPackFingerprint = null
            cachedPackStatus = null
            cachedLocalPackEpoch = -1L
            cachedGlobalPackEpoch = -1L
        }
    }

    /**
     * Returns installed audio pack metadata cached by pack directory `lastModified` + `.q4aud`/`.q4st`
     * file count/sizes (`[P2-2]`), eliminating per-clause `FileInputStream` header reads and repeated
     * `realpath` scans (`0.93–3.96 ms` -> `< 0.05 ms` on warm voice turns) while automatically
     * refreshing whenever any pack is installed, resized, overwritten, or deleted.
     */
    fun inspectPacks(): InstalledAudioPacksStatus {
        val localEpoch = localPackCacheEpoch.get()
        val globalEpoch = globalPackCacheEpoch.get()
        val fpBefore = computePackDirFingerprint(audioModelsDir)
        synchronized(packCacheLock) {
            val cached = cachedPackStatus
            if (cached != null &&
                cachedPackFingerprint == fpBefore &&
                cachedLocalPackEpoch == localEpoch &&
                cachedGlobalPackEpoch == globalEpoch
            ) {
                return cached
            }
        }
        val inspected = packInspector(audioModelsDir)
        val fpAfter = computePackDirFingerprint(audioModelsDir)
        synchronized(packCacheLock) {
            if (fpAfter == fpBefore &&
                localPackCacheEpoch.get() == localEpoch &&
                globalPackCacheEpoch.get() == globalEpoch
            ) {
                cachedPackFingerprint = fpAfter
                cachedPackStatus = inspected
                cachedLocalPackEpoch = localEpoch
                cachedGlobalPackEpoch = globalEpoch
            }
        }
        return inspected
    }

    private fun computePackDirFingerprint(dir: File): PackDirFingerprint {
        if (!dir.isDirectory) {
            return PackDirFingerprint(
                dirExists = false,
                dirLastModifiedMs = 0L,
                packFileCount = 0,
                totalPackBytes = 0L,
                entriesHash = 0L,
            )
        }
        val dirMtime = dir.lastModified()
        val files = dir.listFiles() ?: emptyArray()
        var count = 0
        var totalBytes = 0L
        var orderIndependentHash = 0L
        for (f in files) {
            val name = f.name
            if (!name.endsWith(".q4aud", ignoreCase = true) && !name.endsWith(".q4st", ignoreCase = true)) {
                continue
            }
            if (!f.isFile) continue
            val len = f.length()
            val mtime = f.lastModified()
            count++
            totalBytes += len
            // Mix (name, length, lastModified) into an order-independent accumulator so file
            // re-creations or in-place overwrites invalidate even if dir mtime stays identical.
            var entryMix = name.hashCode().toLong() * 0x9E3779B97F4A7C15UL.toLong()
            entryMix = entryMix xor (len * 0xBF58476D1CE4E5B9UL.toLong())
            entryMix = entryMix xor (mtime * 0x94D049BB133111EBUL.toLong())
            orderIndependentHash += entryMix xor (entryMix ushr 31)
        }
        return PackDirFingerprint(
            dirExists = true,
            dirLastModifiedMs = dirMtime,
            packFileCount = count,
            totalPackBytes = totalBytes,
            entriesHash = orderIndependentHash,
        )
    }

    val isNativeEngineAvailable: Boolean
        get() = backend.isAvailable

    val hasActiveNativeSession: Boolean
        get() {
            lock.lock()
            return try {
                activeEntry != null || retiringEntries.isNotEmpty()
            } finally {
                lock.unlock()
            }
        }

    /**
     * Lazily opens/reuses the native audio session handle for installed ASR/TTS packs so callers
     * share zero-duplicate native weights (returns `0L` if not yet staged; `nativeVadStep(0L, ...)`
     * still runs cleanly via static VAD state).
     *
     * On 8 GB devices ([isTurnTakingSingleComponentMode]), defaults to ASR-only unless TTS is
     * explicitly requested via [getOrOpenTtsOnlySessionHandle] or [withTtsHandle].
     * Production callers executing native JNI operations should prefer [withAsrHandle] / [withTtsHandle]
     * so the borrowed handle is reference-counted against concurrent close/swap.
     */
    fun getOrOpenSessionHandle(): Long {
        if (!backend.isAvailable) return 0L
        val packs = inspectPacks()
        val asrPath = packs.asrPackFile?.absolutePath.orEmpty()
        val ttsPath = if (isTurnTakingSingleComponentMode && asrPath.isNotEmpty()) {
            ""
        } else {
            packs.ttsPackFile?.absolutePath.orEmpty()
        }
        if (asrPath.isEmpty() && ttsPath.isEmpty()) return 0L
        val entry = acquireBorrow(asrPath, ttsPath, VoiceTurnPhase.ASR_LISTENING) ?: return 0L
        val handle = entry.handle
        releaseBorrow(entry)
        return handle
    }

    /**
     * Opens an ASR-only native handle (`ttsPath = ""`) for 8 GB turn-taking listening/transcription,
     * retiring and closing any previously mapped TTS weights before mapping ASR.
     */
    fun getOrOpenAsrOnlySessionHandle(): Long {
        if (!backend.isAvailable) return 0L
        val asrPath = inspectPacks().asrPackFile?.absolutePath.orEmpty()
        if (asrPath.isEmpty()) return 0L
        val entry = acquireBorrow(asrPath = asrPath, ttsPath = "", phase = VoiceTurnPhase.ASR_LISTENING) ?: return 0L
        val handle = entry.handle
        releaseBorrow(entry)
        return handle
    }

    /**
     * Opens a TTS-only native handle (`asrPath = ""`) for 8 GB turn-taking speech synthesis,
     * retiring and closing any previously mapped ASR weights before mapping TTS.
     */
    fun getOrOpenTtsOnlySessionHandle(): Long {
        if (!backend.isAvailable) return 0L
        val ttsPath = inspectPacks().ttsPackFile?.absolutePath.orEmpty()
        if (ttsPath.isEmpty()) return 0L
        val entry = acquireBorrow(asrPath = "", ttsPath = ttsPath, phase = VoiceTurnPhase.TTS_SPEAKING) ?: return 0L
        val handle = entry.handle
        releaseBorrow(entry)
        return handle
    }

    /**
     * Phase-aware session handle resolver:
     * - On `>= 12 GB` devices: reuses the combined session handle cleanly.
     * - On `8 GB` turn-taking devices: maps ONLY ASR during listening/transcribing, ONLY TTS during
     *   speaking, and `0L` (zero voice weights) during pure LLM thinking / idle.
     */
    fun getOrOpenSessionHandleForPhase(phase: VoiceTurnPhase): Long {
        if (!isTurnTakingSingleComponentMode) {
            return getOrOpenSessionHandle()
        }
        return when (phase) {
            VoiceTurnPhase.ASR_LISTENING -> getOrOpenAsrOnlySessionHandle()
            VoiceTurnPhase.TTS_SPEAKING -> getOrOpenTtsOnlySessionHandle()
            VoiceTurnPhase.LLM_THINKING, VoiceTurnPhase.IDLE -> 0L
        }
    }

    override fun <T> withAsrHandle(block: (handle: Long) -> T): T {
        if (!backend.isAvailable) return block(0L)
        val packs = inspectPacks()
        val asrPath = packs.asrPackFile?.absolutePath.orEmpty()
        if (asrPath.isEmpty()) return block(0L)
        val ttsPath = if (isTurnTakingSingleComponentMode) "" else packs.ttsPackFile?.absolutePath.orEmpty()
        return withBorrowedHandle(asrPath, ttsPath, VoiceTurnPhase.ASR_LISTENING, block)
    }

    override fun <T> withTtsHandle(block: (handle: Long) -> T): T {
        if (!backend.isAvailable) return block(0L)
        val packs = inspectPacks()
        val ttsPath = packs.ttsPackFile?.absolutePath.orEmpty()
        if (ttsPath.isEmpty()) return block(0L)
        val asrPath = if (isTurnTakingSingleComponentMode) "" else packs.asrPackFile?.absolutePath.orEmpty()
        return withBorrowedHandle(asrPath, ttsPath, VoiceTurnPhase.TTS_SPEAKING, block)
    }

    override fun <T> withVadHandle(block: (handle: Long) -> T): T = block(0L)

    override fun abortActiveTtsSafe() {
        if (!backend.isAvailable) return
        val targets = mutableListOf<HandleEntry>()
        lock.lock()
        try {
            activeEntry?.takeIf { !it.closed }?.let { e ->
                e.refCount++
                targets += e
            }
            for (e in retiringEntries) {
                if (!e.closed) {
                    e.refCount++
                    targets += e
                }
            }
        } finally {
            lock.unlock()
        }
        for (entry in targets) {
            try {
                runCatching { backend.abortTts(entry.handle) }
            } finally {
                releaseBorrow(entry, decrementThreadDepth = false)
            }
        }
    }

    private fun <T> withBorrowedHandle(
        asrPath: String,
        ttsPath: String,
        phase: VoiceTurnPhase,
        block: (handle: Long) -> T,
    ): T {
        val entry = acquireBorrow(asrPath, ttsPath, phase) ?: return block(0L)
        return try {
            block(entry.handle)
        } finally {
            releaseBorrow(entry)
        }
    }

    private fun acquireBorrow(
        asrPath: String,
        ttsPath: String,
        phase: VoiceTurnPhase,
        waitQuiesceTimeoutMs: Long = DEFAULT_QUIESCE_TIMEOUT_MS,
    ): HandleEntry? {
        if (!backend.isAvailable) return null
        val deadlineNs = System.nanoTime() + waitQuiesceTimeoutMs.coerceAtLeast(1L) * 1_000_000L
        val myThreadDepth = threadBorrowDepth.get() ?: 0

        // Step 1: Fast-path reuse of matching open handle OR claim exclusive openingInProgress slot.
        lock.lock()
        try {
            while (true) {
                val cur = activeEntry
                if (cur != null && !cur.closeRequested && !cur.closed &&
                    cur.asrPath == asrPath && cur.ttsPath == ttsPath
                ) {
                    cur.refCount++
                    threadBorrowDepth.set(myThreadDepth + 1)
                    return cur
                }
                if (!openingInProgress) {
                    openingInProgress = true
                    break
                }
                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) return null
                runCatching { retiredCondition.awaitNanos(minOf(remNs, 25_000_000L)) }
            }
        } finally {
            lock.unlock()
        }

        // Owns openingInProgress = true until finally clears it & signals waiters.
        try {
            // Step 2: Retire incompatible activeEntry & request abort on any active/retiring TTS handle.
            var toCloseNow: HandleEntry? = null
            val toAbort = mutableListOf<HandleEntry>()
            lock.lock()
            try {
                val cur = activeEntry
                if (cur != null) {
                    activeEntry = null
                    cur.closeRequested = true
                    if (cur.refCount == 0 && !cur.closed) {
                        cur.closed = true
                        toCloseNow = cur
                    } else if (!cur.closed) {
                        retiringEntries += cur
                        if (cur.ttsPath.isNotEmpty() && !cur.ttsAborted) {
                            cur.ttsAborted = true
                            cur.refCount++
                            toAbort += cur
                        }
                    }
                }
                for (r in retiringEntries) {
                    if (!r.closed && r.ttsPath.isNotEmpty() && !r.ttsAborted) {
                        r.ttsAborted = true
                        r.refCount++
                        toAbort += r
                    }
                }
            } finally {
                lock.unlock()
            }

            for (e in toAbort) {
                try {
                    runCatching { backend.abortTts(e.handle) }
                } finally {
                    releaseBorrow(e, decrementThreadDepth = false)
                }
            }
            if (toCloseNow != null) {
                runCatching { backend.close(toCloseNow.handle) }
            }

            // Step 3: Wait for all retiring handles to complete backend.close() before mapping next .q4aud.
            val openGen: Long
            lock.lock()
            try {
                if (myThreadDepth == 0) {
                    while (retiringEntries.isNotEmpty()) {
                        val remNs = deadlineNs - System.nanoTime()
                        if (remNs <= 0L) {
                            if (isTurnTakingSingleComponentMode) return null
                            break
                        }
                        runCatching { retiredCondition.awaitNanos(minOf(remNs, 25_000_000L)) }
                    }
                } else if (retiringEntries.isNotEmpty() && isTurnTakingSingleComponentMode) {
                    // Re-entrant swap on the same thread during 8 GB turn-taking: fail closed (never co-reside).
                    return null
                }
                openGen = sessionGeneration
            } finally {
                lock.unlock()
            }

            // Step 4: Open native handle outside lock so barge-in abortTts & teardown never block.
            // Gate HARMONY_VOICE_NPU_OFFLOAD through NdGuardNpuLease single-owner isolation BEFORE nativeOpen.
            val effectiveThreads = nThreads.coerceIn(1, 8)
            activeNativeOpenOps.incrementAndGet()
            var opened = 0L
            var closeStaleOpened = false
            var installed: HandleEntry? = null
            try {
                acquireVoiceNpuLeaseForNativeOpen()
                opened = runCatching {
                    backend.open(asrPath, ttsPath, effectiveThreads)
                }.getOrDefault(0L)
                if (opened != 0L) {
                    // Step 5: Install opened handle unless a concurrent release invalidated openGen.
                    lock.lock()
                    try {
                        if (sessionGeneration != openGen) {
                            closeStaleOpened = true
                        } else {
                            val entry = HandleEntry(
                                handle = opened,
                                asrPath = asrPath,
                                ttsPath = ttsPath,
                                refCount = 1,
                            )
                            activeEntry = entry
                            threadBorrowDepth.set(myThreadDepth + 1)
                            installed = entry
                        }
                    } finally {
                        lock.unlock()
                    }
                }
            } finally {
                activeNativeOpenOps.decrementAndGet()
            }
            if (closeStaleOpened) {
                runCatching { backend.close(opened) }
                releaseVoiceNpuLeaseIfIdle()
                return null
            }
            if (installed == null) {
                releaseVoiceNpuLeaseIfIdle()
                return null
            }
            HardwareLeaseScheduler.recordCpuVoiceSessionActive(
                active = true,
                threads = effectiveThreads,
                memTotalMb = memTotalMbProvider(),
                voicePhase = phase,
            )
            return installed
        } finally {
            lock.lock()
            try {
                openingInProgress = false
                retiredCondition.signalAll()
            } finally {
                lock.unlock()
            }
        }
    }

    private fun releaseBorrow(entry: HandleEntry, decrementThreadDepth: Boolean = true) {
        if (decrementThreadDepth) {
            val depth = (threadBorrowDepth.get() ?: 0) - 1
            threadBorrowDepth.set(depth.coerceAtLeast(0))
        }
        var shouldClose = false
        lock.lock()
        try {
            entry.refCount = (entry.refCount - 1).coerceAtLeast(0)
            if (entry.refCount == 0 && entry.closeRequested && !entry.closed) {
                entry.closed = true
                shouldClose = true
            }
        } finally {
            lock.unlock()
        }
        if (shouldClose) {
            try {
                runCatching { backend.close(entry.handle) }
            } finally {
                lock.lock()
                try {
                    retiringEntries.remove(entry)
                    retiredCondition.signalAll()
                } finally {
                    lock.unlock()
                }
                releaseVoiceNpuLeaseIfIdle()
            }
        }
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
                error = "Download the optional Voice Pack (Cohere Transcribe 2.0 2B, Apache-2.0) to transcribe voice notes offline.",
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
        val turnTaking = isTurnTakingSingleComponentMode
        val ttsPath = if (turnTaking) "" else packs.ttsPackFile?.absolutePath.orEmpty()
        val langHint = buildDurationAwareLangHint(
            explicitLangHint = explicitLangHint,
            isArabicUi = isArabicUi,
            lastTurnWasArabic = lastTurnWasArabic,
            verbatim = verbatim,
        )
        var transcodedTempWav: File? = null
        val effectiveAudioFile = if (!hasUncompressedWavHeader(audioFile) && backend === NativeHarmonyAudioBackend) {
            val converted = transcodeCompressedAudioToPcm16Wav(audioFile, scratchDir)
            if (converted != null) {
                transcodedTempWav = converted
                converted
            } else {
                return ImportedAudioNoteResult(
                    ok = false,
                    displayName = displayName,
                    error = "Could not decode compressed audio format (${audioFile.extension.ifBlank { "unknown" }}) to PCM16 WAV.",
                )
            }
        } else {
            audioFile
        }
        val rawJson = try {
            withBorrowedHandle(asrFile.absolutePath, ttsPath, VoiceTurnPhase.ASR_LISTENING) { handle ->
                if (handle == 0L) {
                    null
                } else {
                    backend.transcribeWav(handle, effectiveAudioFile.absolutePath, langHint)
                }
            }
        } finally {
            transcodedTempWav?.let { runCatching { it.delete() } }
            if (releaseAfterTranscribe || turnTaking) {
                releaseNativeWeightsOnly()
            }
        } ?: return ImportedAudioNoteResult(
            ok = false,
            displayName = displayName,
            engineUnavailable = true,
            error = "Failed to initialize offline ASR session.",
        )
        val parsed: AudioTranscriptionResult = HarmonyAudioNative.parseTranscriptionJson(rawJson)
        return if (parsed.ok && parsed.text.isNotBlank()) {
            val resolvedLanguage = parsed.language.ifBlank { langHint }
            val normalizedTranscript = normalizeArabicAsrTranscript(
                text = parsed.text,
                languageHint = resolvedLanguage,
                verbatim = verbatim,
            )
            val resolvedSegments = if (parsed.segments.isNotEmpty()) {
                if (verbatim) {
                    parsed.segments
                } else {
                    parsed.segments.map { seg ->
                        seg.copy(
                            text = normalizeArabicAsrTranscript(
                                text = seg.text,
                                languageHint = resolvedLanguage,
                                verbatim = false,
                            ),
                        )
                    }
                }
            } else {
                VoiceNoteSegmentSearch.synthesizeFallbackSegments(normalizedTranscript, parsed.durationMs)
            }
            ImportedAudioNoteResult(
                ok = true,
                displayName = displayName,
                transcript = normalizedTranscript,
                language = resolvedLanguage,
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
        supertonic3StepsOverride: Int? = null,
        onFallbackToSystemTts: (cleanedText: String) -> Unit,
    ): SpeechSynthesisOutcome {
        val cleaned = OfflineTtsController.stripMarkdownForSpeech(text)
        val langHint = buildTtsLangHint(cleaned, isArabicUi, voicePreset)
        if (cleaned.isBlank() || !OfflineTtsController.hasSpokenText(cleaned)) {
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

        val clampedSpeed = HarmonyPreferences.clampSpeechRate(speed)
        val preDiacritized = runCatching { arabicPreDiacritizer(cleaned) }.getOrDefault(cleaned)
        val ttsText = if (packs.isSupertonic3Tts) {
            HarmonyAudioNative.sanitizeTextForSupertonic3(preDiacritized)
        } else {
            preDiacritized
        }
        val effectiveSt3Steps = HarmonyAudioNative.clampSupertonic3Steps(
            supertonic3StepsOverride ?: this.supertonic3Steps,
        )
        val turnTaking = isTurnTakingSingleComponentMode
        val asrPath = if (turnTaking) "" else packs.asrPackFile?.absolutePath.orEmpty()

        // For Supertonic-3 (model_kind=5, 44.1 kHz), synthesize via nativeSynthesizePcm16 so the
        // Developer Options step knob (5 fast vs 8 HQ) is honored faithfully (nativeSynthesizeToWav
        // hardcodes steps=0u -> 5 in C). Falls back to synthesizeToWav if PCM16 symbol is absent.
        var outWav: File? = null
        var wavBytes: ByteArray? = null
        var rc = HarmonyAudioNative.RC_OK
        withBorrowedHandle(asrPath, ttsFile.absolutePath, VoiceTurnPhase.TTS_SPEAKING) { handle ->
            if (handle == 0L) {
                rc = HarmonyAudioNative.RC_INVALID_HANDLE
            } else {
                var synthesizedViaPcm = false
                if (packs.isSupertonic3Tts) {
                    val pcm16 = runCatching {
                        backend.synthesizePcm16(
                            handle = handle,
                            text = ttsText,
                            langHint = langHint,
                            speed = clampedSpeed,
                            odeSteps = effectiveSt3Steps,
                            useMidpoint = false,
                            outSampleRate = packs.ttsSampleRateHz,
                        )
                    }.getOrNull()
                    if (pcm16 != null && pcm16.isNotEmpty()) {
                        wavBytes = encodePcm16MonoToWavBytes(pcm16, packs.ttsSampleRateHz)
                        rc = HarmonyAudioNative.RC_OK
                        synthesizedViaPcm = true
                    }
                }
                if (!synthesizedViaPcm) {
                    scratchDir.mkdirs()
                    val tempWav = File(scratchDir, "neural_tts_${UUID.randomUUID().toString().take(8)}.wav")
                    outWav = tempWav
                    rc = backend.synthesizeToWav(
                        handle = handle,
                        text = ttsText,
                        langHint = langHint,
                        outWavPath = tempWav.absolutePath,
                        speed = clampedSpeed,
                    )
                }
            }
        }
        if (turnTaking) {
            // Release 752 MiB TTS weights immediately after synthesizing WAV on 8 GB turn-taking devices
            // without tripping AudioTrack playback cancellation!
            releaseNativeWeightsOnly()
        }
        if (wavBytes == null) {
            val file = outWav
            if (rc != HarmonyAudioNative.RC_OK || file == null || !file.isFile) {
                file?.let { runCatching { it.delete() } }
                onFallbackToSystemTts(cleaned)
                return SpeechSynthesisOutcome(
                    usedNeuralEngine = false,
                    fellBackToSystemTts = true,
                    languageHint = langHint,
                    error = "Neural TTS synthesis rc=$rc; fell back to system TTS",
                )
            }
            wavBytes = runCatching { file.readBytes() }.getOrNull()
        }
        val finalWavBytes = wavBytes
        val parsed = finalWavBytes?.let { parsePcm16Wav(it) }
        // Native neural TTS backends (Audar WSOLA, Supertonic-3 duration predictor, SILMA) already
        // time-scale synthesized PCM by `clampedSpeed`; play at unity 1.0f on AudioTrack so speech
        // rate is never squared (`speed^2`) and PERFORMANCE_MODE_LOW_LATENCY stays active (#204).
        requestedPlaybackSpeed.set(resolveNeuralAudioTrackPlaybackSpeed(clampedSpeed))
        val played = try {
            if (finalWavBytes != null && parsed != null) {
                runCatching { pcmPlayer(parsed, finalWavBytes) }.getOrDefault(false)
            } else {
                false
            }
        } finally {
            requestedPlaybackSpeed.set(HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE)
        }
        outWav?.let { runCatching { it.delete() } }

        if (!played) {
            if (wasLastPlaybackCancelled()) {
                return SpeechSynthesisOutcome(
                    usedNeuralEngine = false,
                    fellBackToSystemTts = false,
                    languageHint = langHint,
                    error = "Playback stopped by user",
                )
            }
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
            wavFilePath = "",
        )
    }

    /**
     * Releases native `.q4aud` weight handles safely without tripping [AudioTrack] playback
     * cancellation flags. If any thread currently holds a ref-counted handle borrow (e.g., mid-TTS
     * or mid-ASR), `backend.close(handle)` is deferred cleanly until that borrow exits (`0` UAF).
     */
    fun releaseNativeWeightsOnly() {
        var toCloseNow: HandleEntry? = null
        val toAbort = mutableListOf<HandleEntry>()
        lock.lock()
        try {
            sessionGeneration++
            val cur = activeEntry
            if (cur != null) {
                activeEntry = null
                cur.closeRequested = true
                if (cur.refCount == 0 && !cur.closed) {
                    cur.closed = true
                    toCloseNow = cur
                } else if (!cur.closed) {
                    retiringEntries += cur
                    if (cur.ttsPath.isNotEmpty() && !cur.ttsAborted) {
                        cur.ttsAborted = true
                        cur.refCount++
                        toAbort += cur
                    }
                }
            }
            for (r in retiringEntries) {
                if (!r.closed && r.ttsPath.isNotEmpty() && !r.ttsAborted) {
                    r.ttsAborted = true
                    r.refCount++
                    toAbort += r
                }
            }
            retiredCondition.signalAll()
        } finally {
            lock.unlock()
        }
        for (entry in toAbort) {
            try {
                runCatching { backend.abortTts(entry.handle) }
            } finally {
                releaseBorrow(entry, decrementThreadDepth = false)
            }
        }
        if (toCloseNow != null) {
            runCatching { backend.close(toCloseNow.handle) }
        }
        releaseSmartTurn()
        releaseVoiceNpuLeaseIfIdle()
        HardwareLeaseScheduler.recordCpuVoiceSessionActive(active = false, threads = 0)
    }

    /**
     * Immediately releases the native audio session (`nativeClose` -> `munmap` `.q4aud` weight files)
     * so audio packs impose **0 MB RAM overhead** during normal `Qwen4-35B-A3B` text/code usage
     * (critical on 12 GB phones). Idempotent and thread-safe.
     */
    fun releaseNativeSession() {
        stopActivePlayback()
        releaseNativeWeightsOnly()
    }

    fun close() {
        releaseNativeSession()
    }

    companion object {
        const val MAX_AUDIO_IMPORT_BYTES: Long = 50L * 1024L * 1024L
        const val DEFAULT_QUIESCE_TIMEOUT_MS: Long = 2_000L
        const val TRANSCODE_MAX_WALL_MS: Long = 60_000L
        const val TRANSCODE_MAX_IDLE_POLLS: Int = 200
        const val TRANSCODE_MAX_POST_EOS_IDLE_POLLS: Int = 50

        /**
         * Neural TTS backends already time-scale synthesized PCM by the requested speech rate, so
         * `AudioTrack` playback MUST stay at unity `1.0f` (preventing `speed^2` double-scaling and
         * keeping `PERFORMANCE_MODE_LOW_LATENCY` enabled).
         */
        fun resolveNeuralAudioTrackPlaybackSpeed(@Suppress("UNUSED_PARAMETER") synthesizedSpeed: Float): Float =
            HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE

        private val globalPackCacheEpoch = AtomicLong(0L)

        /**
         * Globally invalidates cached [inspectPacks] snapshots across all [OfflineAudioOrchestrator]
         * instances (invoke on audio pack install/delete).
         */
        fun invalidateAllPackCaches() {
            globalPackCacheEpoch.incrementAndGet()
        }

        /**
         * Adaptive ARM64 CPU voice thread count (`GAP-A02`): reserves 2 cores for UI/AudioRecord/
         * Qwen4 orchestration and scales cleanly in `[4, 6]` (`6T` on 8-core Snapdragon SM8850,
         * matching certified `RTF 0.85–0.93` warm Audar-TTS performance).
         */
        fun defaultAdaptiveAudioThreads(
            availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        ): Int = (availableProcessors - 2).coerceIn(4, 6)

        private val activeTrackRef = AtomicReference<AudioTrack?>(null)
        private val playbackCancelled = AtomicBoolean(false)
        private val lastPlaybackCancelled = AtomicBoolean(false)
        private val requestedPlaybackSpeed = AtomicReference(HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE)

        fun wasLastPlaybackCancelled(): Boolean = lastPlaybackCancelled.get()

        /**
         * Returns `true` when [file] starts with an uncompressed RIFF/WAVE PCM (`fmt=1`) or
         * IEEE-float (`fmt=3`) header that native `q4_aud_wav_read_mono()` can ingest directly.
         */
        fun hasUncompressedWavHeader(file: File): Boolean {
            if (!file.isFile || file.length() < 44L) return false
            val head = ByteArray(minOf(file.length(), 4096L).toInt())
            val read = runCatching {
                FileInputStream(file).use { it.read(head) }
            }.getOrDefault(0)
            if (read < 44) return false
            if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF") return false
            if (String(head, 8, 4, Charsets.US_ASCII) != "WAVE") return false
            var offset = 12
            while (offset + 8 <= read) {
                val id = String(head, offset, 4, Charsets.US_ASCII)
                val size = ByteBuffer.wrap(head, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (size < 0) return false
                val bodyStart = offset + 8
                if (id == "fmt " && size >= 16 && bodyStart + 16 <= read) {
                    val fmtTag = ByteBuffer.wrap(head, bodyStart, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                    return fmtTag == 1 || fmtTag == 3
                }
                val next = bodyStart.toLong() + size.toLong() + (size and 1).toLong()
                if (next > read.toLong()) break
                offset = next.toInt()
            }
            return false
        }

        /**
         * Transcodes compressed Android SAF audio (MP3, M4A/AAC, OGG/Opus/Vorbis, FLAC) into an
         * uncompressed PCM16 RIFF/WAVE file in [scratchDir] using Android's hardware/software
         * `MediaExtractor` + `MediaCodec`, bounded strictly to 200 MB of decoded PCM.
         */
        fun transcodeCompressedAudioToPcm16Wav(inputFile: File, scratchDir: File): File? {
            if (!inputFile.isFile || inputFile.length() <= 0L) return null
            scratchDir.mkdirs()
            val outWav = File(scratchDir, "decoded_${UUID.randomUUID().toString().take(8)}.wav")
            var extractor: MediaExtractor? = null
            var codec: MediaCodec? = null
            return try {
                extractor = MediaExtractor().apply { setDataSource(inputFile.absolutePath) }
                var audioTrackIdx = -1
                var trackFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/")) {
                        audioTrackIdx = i
                        trackFormat = fmt
                        break
                    }
                }
                if (audioTrackIdx < 0 || trackFormat == null) return null
                extractor.selectTrack(audioTrackIdx)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return null
                var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 96_000)
                } else {
                    16_000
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

                codec = MediaCodec.createDecoderByType(mime).apply {
                    configure(trackFormat, null, null, 0)
                    start()
                }

                val maxDecodedBytes = MAX_AUDIO_IMPORT_BYTES * 4L
                var totalPcmBytes = 0L
                // Always downmix to mono (matching native ASR) so mid-stream channel count updates
                // from INFO_OUTPUT_FORMAT_CHANGED can never mismatch the WAV header or underflow (#204).
                val outChannels = 1
                var unsupportedEncoding = false
                BufferedOutputStream(FileOutputStream(outWav), 32 * 1024).use { bos ->
                    // Reserve 44-byte RIFF/WAVE header (backfilled cleanly after decoding completes)
                    bos.write(ByteArray(44))
                    val info = MediaCodec.BufferInfo()
                    var inputDone = false
                    var outputDone = false
                    var idlePolls = 0
                    val deadlineNs = System.nanoTime() + TRANSCODE_MAX_WALL_MS * 1_000_000L
                    while (!outputDone) {
                        if (System.nanoTime() >= deadlineNs) break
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
                                    sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 96_000)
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
                                var raw: ByteArray? = null
                                val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                try {
                                    val outBuf = codec.getOutputBuffer(outIdx)
                                    if (outBuf != null && info.size > 0) {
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
                                    val pcm16 = convertDecodedPcmBytesToMonoPcm16(raw, pcmEncoding, channels)
                                    if (pcm16 == null) {
                                        unsupportedEncoding = true
                                        break
                                    }
                                    if (totalPcmBytes + pcm16.size > maxDecodedBytes) {
                                        break
                                    }
                                    if (pcm16.isNotEmpty()) {
                                        bos.write(pcm16)
                                        totalPcmBytes += pcm16.size
                                    }
                                }
                                if (isEos) {
                                    outputDone = true
                                }
                            }
                        }
                        if (madeProgress) {
                            idlePolls = 0
                        } else {
                            idlePolls++
                            val maxIdle = if (inputDone) TRANSCODE_MAX_POST_EOS_IDLE_POLLS else TRANSCODE_MAX_IDLE_POLLS
                            if (idlePolls >= maxIdle) break
                        }
                    }
                    bos.flush()
                }
                if (unsupportedEncoding || totalPcmBytes <= 0L) {
                    runCatching { outWav.delete() }
                    return null
                }
                writePcm16WavHeaderInPlace(outWav, sampleRate, outChannels, totalPcmBytes.toInt())
                outWav
            } catch (_: Throwable) {
                runCatching { outWav.delete() }
                null
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { extractor?.release() }
            }
        }

        /**
         * Pure-JVM converter taking raw decoded `MediaCodec` PCM bytes in `PCM_8BIT`, `PCM_16BIT`,
         * `PCM_24BIT_PACKED`, `PCM_32BIT`, or `PCM_FLOAT` (`1..8` channels) and downmixing cleanly
         * to mono signed 16-bit LE PCM. Returns `null` on unsupported/unknown encodings.
         */
        internal fun convertDecodedPcmBytesToMonoPcm16(
            raw: ByteArray,
            pcmEncoding: Int,
            inChannels: Int,
        ): ByteArray? {
            val ch = inChannels.coerceIn(1, 8)
            if (raw.isEmpty()) return ByteArray(0)
            return when (pcmEncoding) {
                AudioFormat.ENCODING_PCM_16BIT -> {
                    if (ch == 1) {
                        val validBytes = (raw.size / 2) * 2
                        if (validBytes == raw.size) raw else raw.copyOf(validBytes)
                    } else {
                        val frameCount = (raw.size / 2) / ch
                        if (frameCount <= 0) return ByteArray(0)
                        val le = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                        val out = ByteBuffer.allocate(frameCount * 2).order(ByteOrder.LITTLE_ENDIAN)
                        for (f in 0 until frameCount) {
                            var sum = 0L
                            for (c in 0 until ch) sum += le.short.toLong()
                            out.putShort((sum / ch.toLong()).coerceIn(-32768L, 32767L).toShort())
                        }
                        out.array()
                    }
                }
                AudioFormat.ENCODING_PCM_8BIT -> {
                    val frameCount = raw.size / ch
                    if (frameCount <= 0) return ByteArray(0)
                    val out = ByteBuffer.allocate(frameCount * 2).order(ByteOrder.LITTLE_ENDIAN)
                    var idx = 0
                    for (f in 0 until frameCount) {
                        var sum = 0L
                        for (c in 0 until ch) {
                            val u8 = raw[idx++].toInt() and 0xFF
                            sum += ((u8 - 128) shl 8).toLong()
                        }
                        out.putShort((sum / ch.toLong()).coerceIn(-32768L, 32767L).toShort())
                    }
                    out.array()
                }
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                    val frameBytes = ch * 3
                    val frameCount = raw.size / frameBytes
                    if (frameCount <= 0) return ByteArray(0)
                    val out = ByteBuffer.allocate(frameCount * 2).order(ByteOrder.LITTLE_ENDIAN)
                    var idx = 0
                    for (f in 0 until frameCount) {
                        var sum = 0L
                        for (c in 0 until ch) {
                            val b0 = raw[idx].toInt() and 0xFF
                            val b1 = raw[idx + 1].toInt() and 0xFF
                            val b2 = raw[idx + 2].toInt() // sign-extended MSB
                            idx += 3
                            val s24 = (b2 shl 16) or (b1 shl 8) or b0
                            sum += s24.toLong()
                        }
                        val mono16 = ((sum / ch.toLong()) shr 8).coerceIn(-32768L, 32767L).toShort()
                        out.putShort(mono16)
                    }
                    out.array()
                }
                AudioFormat.ENCODING_PCM_32BIT -> {
                    val frameBytes = ch * 4
                    val frameCount = raw.size / frameBytes
                    if (frameCount <= 0) return ByteArray(0)
                    val le = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                    val out = ByteBuffer.allocate(frameCount * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (f in 0 until frameCount) {
                        var sum = 0L
                        for (c in 0 until ch) sum += le.int.toLong()
                        val mono16 = ((sum / ch.toLong()) shr 16).coerceIn(-32768L, 32767L).toShort()
                        out.putShort(mono16)
                    }
                    out.array()
                }
                AudioFormat.ENCODING_PCM_FLOAT -> {
                    val frameBytes = ch * 4
                    val frameCount = raw.size / frameBytes
                    if (frameCount <= 0) return ByteArray(0)
                    val le = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                    val out = ByteBuffer.allocate(frameCount * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (f in 0 until frameCount) {
                        var sum = 0.0
                        for (c in 0 until ch) {
                            val v = le.float
                            if (v.isFinite()) sum += v.toDouble()
                        }
                        val mono = (sum / ch.toDouble()).coerceIn(-1.0, 1.0)
                        val s16 = (mono * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                        out.putShort(s16)
                    }
                    out.array()
                }
                else -> null
            }
        }

        private fun writePcm16WavHeaderInPlace(wavFile: File, sampleRate: Int, channels: Int, dataBytes: Int) {
            val byteRate = sampleRate * channels * 2
            val blockAlign = (channels * 2).toShort()
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + dataBytes)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // PCM
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign)
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataBytes)
            }.array()
            RandomAccessFile(wavFile, "rw").use { raf ->
                raf.seek(0L)
                raf.write(header)
            }
        }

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
         * Post-ASR inverse text normalization hook for Harmony's offline Arabic voice pipeline
         * (`Cohere Transcribe 2.0`): formats spoken Arabic numbers, phone numbers (`SA`/`AE`/`EG`
         * from [locale]), currencies, times, dates, emails, and order IDs while preserving verbatim
         * recordings, English-only transcripts, and Sacred Quran / heavy-Tashkeel text untouched.
         */
        fun normalizeArabicAsrTranscript(
            text: String,
            languageHint: String = "",
            verbatim: Boolean = false,
            locale: Locale = Locale.getDefault(),
        ): String {
            if (verbatim || text.isBlank()) return text
            return ArabicAsrItn.normalizePostAsrSafe(
                text = text,
                languageHint = languageHint,
                locale = locale,
            )
        }

        /**
         * Resolves effective ODE step count for TTS synthesis:
         * - `Supertonic-3` (`model_kind = 5`, `44.1 kHz`): uses `5` steps (Fast default) or `8` steps (HQ)
         * - Legacy `SILMA TTS v1` (`model_kind = 2`): uses `10` or `16` Sway Sampling steps
         * - `Audar-TTS-V1-Flash` (`model_kind = 4`): ignores ODE steps (autoregressive codec)
         */
        fun resolveEffectiveTtsSteps(
            ttsKind: AudioModelKind?,
            legacyQualityMode: TtsVoiceQualityMode,
            supertonic3Steps: Int = HarmonyAudioNative.SUPERTONIC3_DEFAULT_STEPS,
        ): Int = if (ttsKind == AudioModelKind.SUPERTONIC3_TTS) {
            HarmonyAudioNative.clampSupertonic3Steps(supertonic3Steps)
        } else {
            legacyQualityMode.odeSteps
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
         * Encodes mono PCM16 samples directly into an in-memory RIFF/WAVE container (zero temp disk I/O).
         */
        fun encodePcm16MonoToWavBytes(pcm16: ShortArray, sampleRateHz: Int): ByteArray {
            val safeSr = sampleRateHz.coerceIn(8_000, 48_000)
            val dataBytes = pcm16.size * 2
            val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(36 + dataBytes)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16)
            buf.putShort(1) // PCM
            buf.putShort(1) // mono
            buf.putInt(safeSr)
            buf.putInt(safeSr * 2) // byteRate
            buf.putShort(2) // blockAlign
            buf.putShort(16) // bitsPerSample
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(dataBytes)
            for (s in pcm16) {
                buf.putShort(s)
            }
            return buf.array()
        }

        /**
         * Pure-JVM RIFF/WAVE PCM16 parser validating headers safely before zero-permission `AudioTrack` output.
         */
        fun parsePcm16Wav(bytes: ByteArray): ParsedWavPcm16? {
            if (bytes.size < 44) return null
            if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") return null
            if (String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
            val totalSize = bytes.size.toLong()
            var offset = 12L
            var audioFormat = -1
            var channels = 0
            var sampleRate = 0
            var bitsPerSample = 0
            var dataOffset = -1L
            var dataLength = 0L
            while (offset + 8L <= totalSize) {
                val offInt = offset.toInt()
                val chunkId = String(bytes, offInt, 4, Charsets.US_ASCII)
                val chunkSize = ByteBuffer.wrap(bytes, offInt + 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int
                    .toLong() and 0xFFFFFFFFL
                val bodyStart = offset + 8L
                val bodyEnd = bodyStart + chunkSize
                if (bodyEnd > totalSize) return null
                if (chunkId == "fmt " && chunkSize >= 16L) {
                    val bb = ByteBuffer.wrap(bytes, bodyStart.toInt(), 16).order(ByteOrder.LITTLE_ENDIAN)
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
                val nextOffset = bodyEnd + (chunkSize and 1L)
                if (nextOffset <= offset || nextOffset > totalSize) break
                offset = nextOffset
            }
            if (audioFormat != 1 || bitsPerSample != 16 || channels !in 1..2 || sampleRate !in 8_000..48_000) {
                return null
            }
            if (dataOffset < 0L || dataLength <= 0L || dataOffset + dataLength > totalSize) {
                return null
            }
            if (dataOffset > Int.MAX_VALUE.toLong() || dataLength > Int.MAX_VALUE.toLong()) {
                return null
            }
            return ParsedWavPcm16(
                sampleRateHz = sampleRate,
                channels = channels,
                bitsPerSample = bitsPerSample,
                dataOffset = dataOffset.toInt(),
                dataLength = dataLength.toInt(),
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
                // Transcode compressed formats (MP3/M4A/OGG/FLAC) into PCM16 WAV so native ASR accepts them cleanly.
                if (!hasUncompressedWavHeader(outFile)) {
                    val transcoded = transcodeCompressedAudioToPcm16Wav(outFile, scratchDir)
                    if (transcoded != null) {
                        runCatching { outFile.delete() }
                        return transcoded to displayName
                    }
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
         * Zero-permission Android `AudioTrack` PCM16 WAV playback helper with clean barge-in stop,
         * hardware drain wait (zero tail clipping), pitch-preserving speed control, and optional
         * [startOffsetMs] seek for clickable timestamped voice-note search (`AUD-02`).
         */
        fun playPcm16ViaAudioTrack(
            parsed: ParsedWavPcm16,
            wavBytes: ByteArray,
            startOffsetMs: Long = 0L,
            speed: Float = HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE,
        ): Boolean {
            // Strict zero main-thread audio write guard: AudioTrack.write() must never block UI thread.
            if (LowLatencyAudioTrackPolicy.isRunningOnMainThread()) return false
            stopActivePlayback()
            playbackCancelled.set(false)
            lastPlaybackCancelled.set(false)
            val channelMask = if (parsed.channels == 1) {
                AudioFormat.CHANNEL_OUT_MONO
            } else {
                AudioFormat.CHANNEL_OUT_STEREO
            }
            val halMinBuf = AudioTrack.getMinBufferSize(
                parsed.sampleRateHz,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val minBuf = LowLatencyAudioTrackPolicy.resolveSafeMinBufferBytes(
                halMinBufferBytes = halMinBuf,
                sampleRateHz = parsed.sampleRateHz,
                channelCount = parsed.channels,
                minFloorBytes = LowLatencyAudioTrackPolicy.DEFAULT_MIN_BUFFER_FLOOR_BYTES,
            )
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(parsed.sampleRateHz)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(channelMask)
                .build()
            val clampedSpeed = HarmonyPreferences.clampSpeechRate(speed)
            val needsRateChange = LowLatencyAudioTrackPolicy.requiresPlaybackRateChange(clampedSpeed)
            val track = LowLatencyAudioTrackPolicy.buildStreamingAudioTrack(
                audioAttributes = attrs,
                audioFormat = format,
                bufferSizeInBytes = minBuf,
                allowPlaybackRateChange = needsRateChange,
            ) ?: return false
            val rateApplied = if (needsRateChange) {
                runCatching {
                    track.playbackParams = track.playbackParams.setSpeed(clampedSpeed)
                    true
                }.getOrDefault(false)
            } else {
                false
            }
            val effectiveSpeed = LowLatencyAudioTrackPolicy.resolveEffectivePlaybackSpeed(clampedSpeed, rateApplied)
            activeTrackRef.set(track)
            val frameBytes = (parsed.channels * (parsed.bitsPerSample / 8)).coerceAtLeast(2)
            val writeChunkBytes = minOf(
                minBuf,
                LowLatencyAudioTrackPolicy.resolveLowLatencyWriteChunkBytes(parsed.sampleRateHz, parsed.channels),
            ).coerceAtLeast(frameBytes)
            return try {
                track.play()
                val seekDelta = computePcm16ByteOffsetForMs(parsed, startOffsetMs)
                var pos = parsed.dataOffset + seekDelta
                val end = parsed.dataOffset + parsed.dataLength
                var bytesWritten = 0L
                while (pos < end && !playbackCancelled.get() && activeTrackRef.get() === track) {
                    val chunk = minOf(writeChunkBytes, end - pos)
                    val written = track.write(wavBytes, pos, chunk, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    pos += written
                    bytesWritten += written
                }
                if (playbackCancelled.get() || activeTrackRef.get() !== track) {
                    lastPlaybackCancelled.set(true)
                    return false
                }
                // Signal end-of-stream and wait for the hardware buffer to drain before releasing
                // AudioTrack so utterance tails are never clipped.
                val totalFrames = bytesWritten / frameBytes.toLong()
                runCatching { track.stop() }
                if (totalFrames > 0L) {
                    val initialHead = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(totalFrames)
                    val remainingFrames = (totalFrames - initialHead).coerceAtLeast(0L)
                    val maxDrainMs = (((remainingFrames * 1000L) / parsed.sampleRateHz.coerceAtLeast(8_000).toLong()) / effectiveSpeed).toLong()
                        .coerceIn(40L, 4_000L) + 250L
                    val deadline = System.nanoTime() + maxDrainMs * 1_000_000L
                    while (!playbackCancelled.get() && activeTrackRef.get() === track && System.nanoTime() < deadline) {
                        val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(totalFrames)
                        if (head >= totalFrames) break
                        runCatching { Thread.sleep(12L) }
                    }
                }
                !playbackCancelled.get()
            } catch (_: Throwable) {
                false
            } finally {
                activeTrackRef.compareAndSet(track, null)
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }

        fun stopActivePlayback() {
            playbackCancelled.set(true)
            lastPlaybackCancelled.set(true)
            val prev = activeTrackRef.getAndSet(null)
            // Only pause + flush here (<= 20 ms instant silence); playPcm16ViaAudioTrack's finally
            // owns track.release() so native AudioTrack is never released concurrently during write().
            LowLatencyAudioTrackPolicy.stopForBargeInImmediate(track = prev, resumeIfRunning = false)
        }

        fun createDefault(context: Context): OfflineAudioOrchestrator {
            val appCtx = context.applicationContext
            val cachedMemTotalMb = lazy(LazyThreadSafetyMode.PUBLICATION) {
                runCatching { MemoryGuard.readPhysicalMemInfo(appCtx).memTotalMb }.getOrDefault(0L)
            }
            return OfflineAudioOrchestrator(
                audioModelsDir = AudioModelCatalog.audioModelsDir(appCtx),
                scratchDir = File(appCtx.cacheDir, "offline_audio"),
                backend = NativeHarmonyAudioBackend,
                pcmPlayer = { parsed, bytes ->
                    playPcm16ViaAudioTrack(parsed, bytes, startOffsetMs = 0L, speed = requestedPlaybackSpeed.get())
                },
                memTotalMbProvider = { cachedMemTotalMb.value },
            )
        }
    }
}
