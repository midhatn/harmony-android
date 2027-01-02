// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.harmony.qwen4.arabic.ArabicProsodyEngine
import com.harmony.qwen4.arabic.PoetryCouplet
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.arabic.TashkeelKitabPreDiacritizer
import java.util.Locale
import java.util.UUID

/**
 * Pure-JVM, lock-serialized turn/engine generation state coordinator for [OfflineTtsController].
 *
 * Prevents:
 * - Cold-init publish races (listener is always attached BEFORE `initialized` becomes `true`).
 * - Stale `onInit` / `UtteranceProgressListener` callbacks after `shutdown()` or `stop()`.
 * - Double-fire or missed `onAllSpoken()` races between `markStreamingTurnComplete()` and
 *   `onUtteranceFinished()` (including API 23+ `onStop(utteranceId, interrupted)`).
 */
internal class OfflineTtsTurnCoordinator {
    internal data class PendingItem(
        val turnGeneration: Long,
        val messageId: String,
        val spoken: String,
        val flushFirst: Boolean,
    )

    internal data class ReservedUtterance(
        val utteranceId: String,
        val chunk: String,
        val flushFirst: Boolean,
    )

    internal sealed class EnqueuePlan {
        data object IgnoredStaleTurn : EnqueuePlan()
        data class QueuedPendingInit(val shouldCreateEngine: Boolean, val engineGeneration: Long) : EnqueuePlan()
        data class SpeakImmediately(
            val engineGeneration: Long,
            val turnGeneration: Long,
            val utterances: List<ReservedUtterance>,
        ) : EnqueuePlan()
    }

    internal sealed class InitPublishResult {
        data object StaleEngine : InitPublishResult()
        data class Ready(
            val engineGeneration: Long,
            val turnGeneration: Long,
            val utterances: List<ReservedUtterance>,
            val shouldCompleteTurnNow: Boolean,
        ) : InitPublishResult()
    }

    private val lock = Any()
    private var enginePresent: Boolean = false
    private var initialized: Boolean = false
    private var engineGeneration: Long = 0L
    private var turnGeneration: Long = 0L
    private var activeMessageId: String? = null
    private var streamEndedForActiveTurn: Boolean = true
    private val pendingQueue = ArrayDeque<PendingItem>()
    private val activeUtterances = LinkedHashMap<String, Long>()

    val isInitialized: Boolean
        get() = synchronized(lock) { initialized }

    val currentEngineGeneration: Long
        get() = synchronized(lock) { engineGeneration }

    val currentTurnGeneration: Long
        get() = synchronized(lock) { turnGeneration }

    val currentActiveMessageId: String?
        get() = synchronized(lock) { activeMessageId }

    val pendingUtteranceCount: Int
        get() = synchronized(lock) { activeUtterances.size }

    fun isSameActiveMessage(messageId: String): Boolean =
        synchronized(lock) { activeMessageId == messageId }

    fun beginTurn(messageId: String, streamEnded: Boolean): Long = synchronized(lock) {
        turnGeneration++
        pendingQueue.clear()
        activeUtterances.clear()
        streamEndedForActiveTurn = streamEnded
        activeMessageId = messageId
        turnGeneration
    }

    fun ensureActiveTurnForSentence(fallbackMessageId: String): Pair<Long, String> = synchronized(lock) {
        if (activeMessageId == null) {
            activeMessageId = fallbackMessageId
        }
        turnGeneration to (activeMessageId ?: fallbackMessageId)
    }

    fun stopTurn(): Long = synchronized(lock) {
        turnGeneration++
        pendingQueue.clear()
        activeUtterances.clear()
        streamEndedForActiveTurn = true
        activeMessageId = null
        turnGeneration
    }

    fun shutdownEngine(): Long = synchronized(lock) {
        engineGeneration++
        turnGeneration++
        enginePresent = false
        initialized = false
        pendingQueue.clear()
        activeUtterances.clear()
        streamEndedForActiveTurn = true
        activeMessageId = null
        engineGeneration
    }

    fun enqueueOrReserve(
        expectedTurnGen: Long,
        messageId: String,
        spoken: String,
        flushFirst: Boolean,
        splitChunks: (String) -> List<String>,
    ): EnqueuePlan = synchronized(lock) {
        if (expectedTurnGen != turnGeneration) {
            return@synchronized EnqueuePlan.IgnoredStaleTurn
        }
        if (enginePresent && initialized) {
            val chunks = splitChunks(spoken)
            if (chunks.isEmpty()) return@synchronized EnqueuePlan.IgnoredStaleTurn
            val reserved = ArrayList<ReservedUtterance>(chunks.size)
            chunks.forEachIndexed { idx, chunk ->
                val uttId = "${expectedTurnGen}_${messageId}_${UUID.randomUUID()}"
                activeUtterances[uttId] = expectedTurnGen
                reserved += ReservedUtterance(
                    utteranceId = uttId,
                    chunk = chunk,
                    flushFirst = flushFirst && idx == 0,
                )
            }
            EnqueuePlan.SpeakImmediately(
                engineGeneration = engineGeneration,
                turnGeneration = expectedTurnGen,
                utterances = reserved,
            )
        } else {
            pendingQueue.addLast(PendingItem(expectedTurnGen, messageId, spoken, flushFirst))
            val createNow = !enginePresent
            if (createNow) {
                enginePresent = true
                engineGeneration++
            }
            EnqueuePlan.QueuedPendingInit(
                shouldCreateEngine = createNow,
                engineGeneration = engineGeneration,
            )
        }
    }

    fun isEngineGenerationCurrent(callbackEngineGen: Long): Boolean =
        synchronized(lock) { enginePresent && callbackEngineGen == engineGeneration }

    fun isTurnAndEngineCurrent(expectedEngineGen: Long, expectedTurnGen: Long): Boolean =
        synchronized(lock) {
            enginePresent && initialized && expectedEngineGen == engineGeneration && expectedTurnGen == turnGeneration
        }

    /**
     * Publishes `initialized = true` ONLY AFTER the caller has already attached
     * `UtteranceProgressListener` on the engine, and atomically drains & reserves all
     * current-turn queued items under the same lock so `markStreamingTurnComplete()` can never
     * race with cold-init draining.
     */
    fun publishInitializedAfterListenerAttached(
        callbackEngineGen: Long,
        splitChunks: (String) -> List<String>,
    ): InitPublishResult = synchronized(lock) {
        if (!enginePresent || callbackEngineGen != engineGeneration) {
            return@synchronized InitPublishResult.StaleEngine
        }
        initialized = true
        val curTurn = turnGeneration
        val reserved = mutableListOf<ReservedUtterance>()
        var isFirstQueued = true
        while (pendingQueue.isNotEmpty()) {
            val item = pendingQueue.removeFirst()
            if (item.turnGeneration != curTurn) continue
            val chunks = splitChunks(item.spoken)
            chunks.forEachIndexed { idx, chunk ->
                val uttId = "${curTurn}_${item.messageId}_${UUID.randomUUID()}"
                activeUtterances[uttId] = curTurn
                reserved += ReservedUtterance(
                    utteranceId = uttId,
                    chunk = chunk,
                    flushFirst = (isFirstQueued && item.flushFirst && idx == 0),
                )
            }
            if (chunks.isNotEmpty()) {
                isFirstQueued = false
            }
        }
        val shouldCompleteNow = activeUtterances.isEmpty() &&
            pendingQueue.isEmpty() &&
            streamEndedForActiveTurn &&
            activeMessageId != null
        if (shouldCompleteNow) {
            activeMessageId = null
        }
        InitPublishResult.Ready(
            engineGeneration = callbackEngineGen,
            turnGeneration = curTurn,
            utterances = reserved,
            shouldCompleteTurnNow = shouldCompleteNow,
        )
    }

    fun onInitFailed(callbackEngineGen: Long): Boolean = synchronized(lock) {
        if (!enginePresent || callbackEngineGen != engineGeneration) {
            return@synchronized false
        }
        engineGeneration++
        enginePresent = false
        initialized = false
        true
    }

    fun markStreamingTurnComplete(): Boolean = synchronized(lock) {
        streamEndedForActiveTurn = true
        val shouldComplete = activeUtterances.isEmpty() &&
            pendingQueue.isEmpty() &&
            activeMessageId != null
        if (shouldComplete) {
            activeMessageId = null
        }
        shouldComplete
    }

    fun onUtteranceFinished(utteranceId: String?, callbackEngineGen: Long): Boolean = synchronized(lock) {
        if (callbackEngineGen != engineGeneration) {
            return@synchronized false
        }
        if (utteranceId != null) {
            val uttTurn = activeUtterances.remove(utteranceId) ?: return@synchronized false
            if (uttTurn != turnGeneration) {
                return@synchronized false
            }
        } else if (activeUtterances.isNotEmpty()) {
            val firstKey = activeUtterances.keys.first()
            activeUtterances.remove(firstKey)
        }
        val shouldComplete = activeUtterances.isEmpty() &&
            pendingQueue.isEmpty() &&
            streamEndedForActiveTurn &&
            activeMessageId != null
        if (shouldComplete) {
            activeMessageId = null
        }
        shouldComplete
    }
}

/**
 * Pure, unit-testable streaming sentence splitter for low-latency offline voice playback.
 *
 * Buffers streaming SSE text deltas and emits each complete spoken sentence at `. `, `! `,
 * `? `, or `\n` (or at `, ` / `; ` once the buffer reaches `>= 140` chars), stripping Markdown
 * cleanly via [OfflineTtsController.stripMarkdownForSpeech].
 */
class SentenceSpeechQueue(
    private val clauseSplitThreshold: Int = 140,
) {
    private val buf = StringBuilder()
    private var inCodeFence = false
    private var inPoetryFence = false
    private var quranQuoteDepth = 0
    private var quranQuoteOpenChar = '\uFD3F'
    private var quranQuoteCloseChar = '\uFD3E'
    private var sawStandardOrnateOpen = false
    private var activeQuranTagClose: String? = null
    private var awaitingQuranOpenTagEnd = false

    fun pushDelta(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buf.append(delta)
        val emitted = mutableListOf<String>()

        while (true) {
            if (stripActiveOrInlineQuranSpans(emitted)) {
                if (quranQuoteDepth > 0 || activeQuranTagClose != null || awaitingQuranOpenTagEnd) break
                continue
            }
            if (inCodeFence) {
                val closeIdx = buf.indexOf("```")
                if (closeIdx < 0) {
                    // Keep only trailing backticks in case closing fence splits across deltas
                    if (buf.length > 2) {
                        val tail = buf.substring(buf.length - 2)
                        buf.setLength(0)
                        buf.append(tail)
                    }
                    break
                }
                buf.delete(0, closeIdx + 3)
                inCodeFence = false
                continue
            }

            val fenceIdx = buf.indexOf("```")
            val safeEnd = computeSafeScanEnd(buf)
            val splitIdx = findSplitIndex(buf, inPoetryFence, safeEnd)
            if (fenceIdx >= 0 && fenceIdx < safeEnd && (splitIdx < 0 || fenceIdx < splitIdx)) {
                val newlineAfterFence = buf.indexOf("\n", startIndex = fenceIdx + 3)
                if (inPoetryFence) {
                    val beforeClose = buf.substring(0, fenceIdx)
                    buf.delete(0, fenceIdx + 3)
                    val cleanedBefore = OfflineTtsController.formatFencedPoetryLineForSpeech(beforeClose)
                    if (cleanedBefore.isNotBlank() && OfflineTtsController.hasSpokenText(cleanedBefore)) {
                        emitted += cleanedBefore
                    }
                    inPoetryFence = false
                    continue
                }
                if (newlineAfterFence < 0) {
                    val inlineClose = buf.indexOf("```", startIndex = fenceIdx + 3)
                    if (inlineClose >= 0) {
                        val prefix = buf.substring(0, fenceIdx)
                        buf.delete(0, inlineClose + 3)
                        val cleanedPrefix = OfflineTtsController.stripMarkdownForSpeech(prefix)
                        if (cleanedPrefix.isNotBlank() && OfflineTtsController.hasSpokenText(cleanedPrefix)) {
                            emitted += cleanedPrefix
                        }
                        emitted += "code snippet."
                        continue
                    }
                    // Wait for end of opening fence header line so we know whether it's ```poetry or code
                    break
                }
                val prefix = buf.substring(0, fenceIdx)
                val lang = buf.substring(fenceIdx + 3, newlineAfterFence).trim()
                buf.delete(0, newlineAfterFence + 1)
                val cleanedPrefix = OfflineTtsController.stripMarkdownForSpeech(prefix)
                if (cleanedPrefix.isNotBlank() && OfflineTtsController.hasSpokenText(cleanedPrefix)) {
                    emitted += cleanedPrefix
                }
                if (ArabicProsodyEngine.isPoetryFenceLanguage(lang)) {
                    inPoetryFence = true
                } else {
                    emitted += "code snippet."
                    inCodeFence = true
                }
                continue
            }

            if (splitIdx < 0) break
            val rawChunk = buf.substring(0, splitIdx)
            buf.delete(0, splitIdx)
            val cleaned = if (inPoetryFence) {
                OfflineTtsController.formatFencedPoetryLineForSpeech(rawChunk)
            } else {
                OfflineTtsController.stripMarkdownForSpeech(
                    OfflineTtsController.filterSacredQuranForSpeech(rawChunk),
                ).trim()
            }
            if (cleaned.isNotBlank() && OfflineTtsController.hasSpokenText(cleaned)) {
                emitted += cleaned
            }
        }
        return emitted
    }

    fun flush(): String {
        val flushed = mutableListOf<String>()
        while (stripActiveOrInlineQuranSpans(flushed)) {
            if (quranQuoteDepth > 0 || activeQuranTagClose != null || awaitingQuranOpenTagEnd) break
        }
        if (inCodeFence || quranQuoteDepth > 0 || activeQuranTagClose != null || awaitingQuranOpenTagEnd) {
            buf.clear()
            inCodeFence = false
            inPoetryFence = false
            quranQuoteDepth = 0
            quranQuoteOpenChar = '\uFD3F'
            quranQuoteCloseChar = '\uFD3E'
            sawStandardOrnateOpen = false
            activeQuranTagClose = null
            awaitingQuranOpenTagEnd = false
            return flushed.joinToString(" ").trim()
        }
        sawStandardOrnateOpen = false
        val wasPoetry = inPoetryFence
        inPoetryFence = false
        if (buf.isEmpty()) return flushed.joinToString(" ").trim()
        val remaining = buf.toString()
        buf.clear()
        val cleaned = if (wasPoetry) {
            OfflineTtsController.formatFencedPoetryLineForSpeech(remaining)
        } else {
            OfflineTtsController.stripMarkdownForSpeech(
                OfflineTtsController.filterSacredQuranForSpeech(remaining),
            ).trim()
        }
        if (cleaned.isNotBlank() && OfflineTtsController.hasSpokenText(cleaned)) {
            flushed += cleaned
        }
        return flushed.joinToString(" ").trim()
    }

    fun reset() {
        buf.clear()
        inCodeFence = false
        inPoetryFence = false
        quranQuoteDepth = 0
        quranQuoteOpenChar = '\uFD3F'
        quranQuoteCloseChar = '\uFD3E'
        sawStandardOrnateOpen = false
        activeQuranTagClose = null
        awaitingQuranOpenTagEnd = false
    }

    /**
     * Enforces 100% Sacred Quran TTS bypass across streaming delta boundaries by tracking open
     * ornate Quran quotes (`﴿` U+FD3F .. `﴾` U+FD3E, plus reversed-pair fallback `﴾..﴿`) and
     * `<quran_verification>` / `<quran_tajweed_analysis>` spans before any clause can be emitted.
     */
    private fun stripActiveOrInlineQuranSpans(emitted: MutableList<String>): Boolean {
        if (activeQuranTagClose != null) {
            val closeTag = activeQuranTagClose!!
            val cur = buf.toString()
            val closeIdx = cur.indexOf(closeTag, ignoreCase = true)
            if (closeIdx >= 0) {
                buf.delete(0, closeIdx + closeTag.length)
                activeQuranTagClose = null
                return true
            }
            val keepTail = (closeTag.length - 1).coerceAtLeast(1)
            if (buf.length > keepTail) {
                buf.delete(0, buf.length - keepTail)
            }
            return true
        }
        if (quranQuoteDepth > 0) {
            var i = 0
            while (i < buf.length && quranQuoteDepth > 0) {
                when (buf[i]) {
                    quranQuoteOpenChar -> quranQuoteDepth++
                    quranQuoteCloseChar -> quranQuoteDepth = (quranQuoteDepth - 1).coerceAtLeast(0)
                }
                i++
            }
            if (i > 0) {
                buf.delete(0, i)
            }
            return true
        }
        if (inCodeFence || inPoetryFence) return false

        val cur = buf.toString()
        val openStandardOrnate = cur.indexOf('\uFD3F')
        val openReversedOrnate = cur.indexOf('\uFD3E')
        val openOrnate = when {
            openStandardOrnate >= 0 && (openReversedOrnate < 0 || openStandardOrnate <= openReversedOrnate) -> openStandardOrnate
            openReversedOrnate >= 0 -> openReversedOrnate
            else -> -1
        }
        val openVerify = cur.indexOf("<quran_verification", ignoreCase = true)
        val openTajweed = cur.indexOf("<quran_tajweed_analysis", ignoreCase = true)
        val earliestTag = listOf(openVerify, openTajweed).filter { it >= 0 }.minOrNull() ?: -1
        val earliestQuran = listOf(openOrnate, earliestTag).filter { it >= 0 }.minOrNull() ?: -1
        if (earliestQuran < 0) return false

        // Do not consume past a code fence that appears strictly before the Quran marker.
        val fenceIdx = cur.indexOf("```")
        if (fenceIdx >= 0 && fenceIdx < earliestQuran) return false

        val prefix = cur.substring(0, earliestQuran)
        if (prefix.isNotBlank()) {
            val cleanedPrefix = OfflineTtsController.stripMarkdownForSpeech(
                OfflineTtsController.filterSacredQuranForSpeech(prefix),
            ).trim()
            if (cleanedPrefix.isNotBlank() && OfflineTtsController.hasSpokenText(cleanedPrefix)) {
                emitted += cleanedPrefix
            }
        }
        if (earliestQuran == openOrnate) {
            val isStandard = cur[openOrnate] == '\uFD3F'
            buf.delete(0, openOrnate + 1)
            if (isStandard) {
                sawStandardOrnateOpen = true
                quranQuoteOpenChar = '\uFD3F'
                quranQuoteCloseChar = '\uFD3E'
                quranQuoteDepth = 1
            } else if (sawStandardOrnateOpen) {
                // Stray / double-closing ﴾ (U+FD3E) after a canonical ﴿...﴾ quote in the same turn:
                // drop the stray delimiter instead of muting subsequent commentary.
                quranQuoteDepth = 0
            } else {
                quranQuoteOpenChar = '\uFD3E'
                quranQuoteCloseChar = '\uFD3F'
                quranQuoteDepth = 1
            }
        } else {
            val isVerify = earliestQuran == openVerify
            val tagClose = if (isVerify) "</quran_verification>" else "</quran_tajweed_analysis>"
            val openEnd = cur.indexOf('>', startIndex = earliestQuran)
            if (openEnd < 0) {
                // Keep incomplete opening <quran_... tag in buf and pause splitting until '>' arrives
                if (earliestQuran > 0) buf.delete(0, earliestQuran)
                awaitingQuranOpenTagEnd = true
                return true
            }
            buf.delete(0, openEnd + 1)
            awaitingQuranOpenTagEnd = false
            activeQuranTagClose = tagClose
        }
        return true
    }

    private fun computeSafeScanEnd(sb: StringBuilder): Int {
        val len = sb.length
        if (len == 0) return 0
        val lastLt = sb.lastIndexOf("<")
        if (lastLt >= 0 && len - lastLt <= 26) {
            val tail = sb.substring(lastLt).lowercase()
            if ("<quran_verification".startsWith(tail) || "<quran_tajweed_analysis".startsWith(tail)) {
                return lastLt
            }
        }
        return len
    }

    private fun findSplitIndex(sb: StringBuilder, inPoetryFence: Boolean = false, maxEnd: Int = sb.length): Int {
        val len = minOf(sb.length, maxEnd)
        for (i in 0 until len) {
            val ch = sb[i]
            if (ch == '\n') {
                return i + 1
            }
            if (inPoetryFence) continue
            if (MultilingualSentenceSplitter.isHardSentenceTerminator(ch) && i + 1 < len && sb[i + 1].isWhitespace()) {
                // Never split on ellipsis `... `, decimals `3.14`, or short abbreviations (`डॉ.`, `د.`, `Dr.`)
                if (ch == '.' && MultilingualSentenceSplitter.isLikelyAbbreviationPeriod(sb, i)) {
                    continue
                }
                // Never split mid-bayt right before a 3+ space classical hemistich gap (`صدر؟   عجز`)
                if (i + 3 < len && sb[i + 1] == ' ' && sb[i + 2] == ' ' && sb[i + 3] == ' ') {
                    continue
                }
                return i + 2
            }
        }
        if (!inPoetryFence && len >= clauseSplitThreshold) {
            for (i in (len - 1) downTo 40) {
                val ch = sb[i]
                if ((ch == ',' || ch == ';' || ch == '\u060C' || ch == '\u061B') && i + 1 < len && sb[i + 1].isWhitespace()) {
                    return i + 2
                }
            }
        }
        return -1
    }
}

/**
 * Zero-permission on-device Read Aloud & Harmony Live sentence-streaming controller backed by
 * Android's built-in `TextToSpeech`.
 */
class OfflineTtsController(
    context: Context,
    private val onStateChanged: (speakingMessageId: String?) -> Unit,
    private val onAllSpoken: () -> Unit = {},
    private val arabicPreDiacritizer: (String) -> String = TashkeelKitabPreDiacritizer::preDiacritizeForSpeech,
) {
    private val appContext = context.applicationContext
    private val audioManager: AudioManager? =
        runCatching { appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
    private val audioFocusRequest: AudioFocusRequest? = runCatching {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener { }
            .build()
    }.getOrNull()
    @Volatile
    private var hasAudioFocus = false
    private val ttsLock = Any()
    private val turnCoordinator = OfflineTtsTurnCoordinator()
    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var speechRate: Float = HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE

    fun setSpeechRate(rate: Float) {
        val clamped = HarmonyPreferences.clampSpeechRate(rate)
        speechRate = clamped
        runCatching { tts?.setSpeechRate(clamped) }
    }

    fun speak(messageId: String, markdownText: String) {
        val spoken = prepareTextForSpeech(markdownText, arabicPreDiacritizer)
        if (spoken.isBlank() || !hasSpokenText(spoken)) {
            stop()
            return
        }
        if (turnCoordinator.isSameActiveMessage(messageId)) {
            stop()
            return
        }
        stopInternal(notify = false)
        val myTurnGen = turnCoordinator.beginTurn(messageId = messageId, streamEnded = true)
        onStateChanged(messageId)
        enqueueInternal(myTurnGen, messageId, spoken, flushFirst = true)
    }

    /**
     * Marks the start of a streamed Harmony Live voice response so `onAllSpoken` waits until
     * both the SSE stream has ended AND the final queued sentence finishes speaking.
     */
    fun beginStreamingTurn(messageId: String = LIVE_VOICE_MESSAGE_ID) {
        stopInternal(notify = false)
        turnCoordinator.beginTurn(messageId = messageId, streamEnded = false)
    }

    /**
     * Queues a single spoken sentence (`QUEUE_ADD`) for low-latency streaming playback.
     */
    fun enqueueSentence(sentence: String, messageId: String = LIVE_VOICE_MESSAGE_ID) {
        val cleaned = prepareTextForSpeech(sentence, arabicPreDiacritizer)
        if (cleaned.isBlank() || !hasSpokenText(cleaned)) return
        val (myTurnGen, activeId) = turnCoordinator.ensureActiveTurnForSentence(messageId)
        onStateChanged(activeId)
        enqueueInternal(myTurnGen, activeId, cleaned, flushFirst = false)
    }

    /**
     * Signals that no more sentences will be enqueued for the active streaming voice turn.
     * Fires `onAllSpoken` immediately if playback already drained; otherwise fires as soon as
     * the final queued utterance completes.
     */
    fun markStreamingTurnComplete() {
        val shouldComplete = turnCoordinator.markStreamingTurnComplete()
        if (shouldComplete) {
            abandonAudioFocus()
            onStateChanged(null)
            onAllSpoken()
        }
    }

    fun stop() {
        stopInternal(notify = true)
    }

    fun shutdown() {
        val toClose = synchronized(ttsLock) {
            turnCoordinator.shutdownEngine()
            val prev = tts
            tts = null
            prev
        }
        runCatching {
            toClose?.stop()
            toClose?.shutdown()
        }
        abandonAudioFocus()
    }

    private fun stopInternal(notify: Boolean) {
        val engine = synchronized(ttsLock) {
            turnCoordinator.stopTurn()
            tts
        }
        runCatching { engine?.stop() }
        abandonAudioFocus()
        if (notify) onStateChanged(null)
    }

    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        val am = audioManager ?: return
        val req = audioFocusRequest ?: return
        runCatching {
            am.requestAudioFocus(req)
            hasAudioFocus = true
        }
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        val am = audioManager ?: return
        val req = audioFocusRequest ?: return
        runCatching {
            am.abandonAudioFocusRequest(req)
        }
        hasAudioFocus = false
    }

    private fun maxSpeechInputLength(): Int =
        runCatching { TextToSpeech.getMaxSpeechInputLength() }.getOrDefault(3800).coerceIn(500, 3800)

    private fun enqueueInternal(
        expectedTurnGen: Long,
        messageId: String,
        spoken: String,
        flushFirst: Boolean,
    ) {
        var engineToSpeak: TextToSpeech? = null
        var immediatePlan: OfflineTtsTurnCoordinator.EnqueuePlan.SpeakImmediately? = null
        synchronized(ttsLock) {
            val plan = turnCoordinator.enqueueOrReserve(
                expectedTurnGen = expectedTurnGen,
                messageId = messageId,
                spoken = spoken,
                flushFirst = flushFirst,
                splitChunks = { text -> splitIntoTtsChunks(text, maxSpeechInputLength()) },
            )
            when (plan) {
                is OfflineTtsTurnCoordinator.EnqueuePlan.IgnoredStaleTurn -> Unit
                is OfflineTtsTurnCoordinator.EnqueuePlan.SpeakImmediately -> {
                    engineToSpeak = tts
                    immediatePlan = plan
                }
                is OfflineTtsTurnCoordinator.EnqueuePlan.QueuedPendingInit -> {
                    if (plan.shouldCreateEngine) {
                        val myEngineGen = plan.engineGeneration
                        tts = TextToSpeech(appContext) { status ->
                            handleEngineInit(myEngineGen, status)
                        }
                    }
                }
            }
        }
        val eng = engineToSpeak
        val plan = immediatePlan
        if (eng != null && plan != null) {
            speakReservedUtterances(
                engine = eng,
                expectedEngineGen = plan.engineGeneration,
                expectedTurnGen = plan.turnGeneration,
                utterances = plan.utterances,
            )
        }
    }

    private fun handleEngineInit(myEngineGen: Long, status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val eng = synchronized(ttsLock) {
                if (!turnCoordinator.isEngineGenerationCurrent(myEngineGen)) {
                    null
                } else {
                    tts
                }
            } ?: return

            // Attach locale, speech rate, and UtteranceProgressListener STRICTLY BEFORE publishing
            // `initialized = true` so concurrent callers can never submit utterances before a
            // listener is registered.
            runCatching {
                eng.language = Locale.getDefault()
                eng.setSpeechRate(speechRate)
            }
            eng.setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        handleUtteranceFinished(utteranceId, myEngineGen)
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        handleUtteranceFinished(utteranceId, myEngineGen)
                    }

                    @Deprecated("Deprecated in Android API")
                    override fun onError(utteranceId: String?) {
                        handleUtteranceFinished(utteranceId, myEngineGen)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        handleUtteranceFinished(utteranceId, myEngineGen)
                    }
                },
            )

            var staleEngineToClose: TextToSpeech? = null
            var publishResult: OfflineTtsTurnCoordinator.InitPublishResult =
                OfflineTtsTurnCoordinator.InitPublishResult.StaleEngine
            synchronized(ttsLock) {
                if (tts !== eng || !turnCoordinator.isEngineGenerationCurrent(myEngineGen)) {
                    staleEngineToClose = eng
                } else {
                    publishResult = turnCoordinator.publishInitializedAfterListenerAttached(
                        callbackEngineGen = myEngineGen,
                        splitChunks = { text -> splitIntoTtsChunks(text, maxSpeechInputLength()) },
                    )
                }
            }

            staleEngineToClose?.let { stale ->
                runCatching {
                    stale.stop()
                    stale.shutdown()
                }
                return
            }

            if (publishResult is OfflineTtsTurnCoordinator.InitPublishResult.Ready) {
                if (publishResult.utterances.isNotEmpty()) {
                    speakReservedUtterances(
                        engine = eng,
                        expectedEngineGen = publishResult.engineGeneration,
                        expectedTurnGen = publishResult.turnGeneration,
                        utterances = publishResult.utterances,
                    )
                }
                if (publishResult.shouldCompleteTurnNow) {
                    abandonAudioFocus()
                    onStateChanged(null)
                    onAllSpoken()
                }
            }
        } else {
            // Clear failed TextToSpeech instance only if this failure belongs to the current
            // engine generation so a stale failure never tears down a newer engine.
            val failedEngine = synchronized(ttsLock) {
                if (!turnCoordinator.onInitFailed(myEngineGen)) {
                    null
                } else {
                    val prev = tts
                    tts = null
                    prev
                }
            } ?: return
            runCatching { failedEngine.shutdown() }
            stopInternal(notify = true)
        }
    }

    private fun speakReservedUtterances(
        engine: TextToSpeech,
        expectedEngineGen: Long,
        expectedTurnGen: Long,
        utterances: List<OfflineTtsTurnCoordinator.ReservedUtterance>,
    ) {
        if (utterances.isEmpty()) return
        requestAudioFocus()
        for (utt in utterances) {
            if (!turnCoordinator.isTurnAndEngineCurrent(expectedEngineGen, expectedTurnGen)) {
                handleUtteranceFinished(utt.utteranceId, expectedEngineGen)
                continue
            }
            val queueMode = if (utt.flushFirst) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            runCatching {
                val targetLocale = if (containsArabicScript(utt.chunk)) {
                    Locale.forLanguageTag("ar")
                } else {
                    Locale.getDefault()
                }
                val offlineVoice = selectPreferredOfflineVoice(engine, targetLocale)
                if (offlineVoice != null) {
                    runCatching { engine.voice = offlineVoice }
                } else {
                    val langRc = runCatching { engine.setLanguage(targetLocale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
                    if (langRc == TextToSpeech.LANG_MISSING_DATA || langRc == TextToSpeech.LANG_NOT_SUPPORTED) {
                        runCatching { engine.language = Locale.getDefault() }
                    }
                }
                engine.setSpeechRate(speechRate)
                val rc = engine.speak(utt.chunk, queueMode, null, utt.utteranceId)
                if (rc != TextToSpeech.SUCCESS) {
                    handleUtteranceFinished(utt.utteranceId, expectedEngineGen)
                }
            }.onFailure {
                handleUtteranceFinished(utt.utteranceId, expectedEngineGen)
            }
        }
    }

    private fun handleUtteranceFinished(utteranceId: String?, callbackEngineGen: Long) {
        val shouldComplete = turnCoordinator.onUtteranceFinished(utteranceId, callbackEngineGen)
        if (shouldComplete) {
            abandonAudioFocus()
            onStateChanged(null)
            onAllSpoken()
        }
    }

    companion object {
        const val LIVE_VOICE_MESSAGE_ID = "__harmony_live_voice__"

        /**
         * Returns `true` when `text` contains Arabic script characters (Basic Arabic,
         * Arabic Supplement, or Arabic Extended-A) so TTS switches automatically to Arabic.
         */
        fun containsArabicScript(text: String): Boolean {
            for (ch in text) {
                val code = ch.code
                if (code in 0x0600..0x06FF || code in 0x0750..0x077F || code in 0x08A0..0x08FF) {
                    return true
                }
            }
            return false
        }

        private val FENCED_CODE_RE = Regex("```[\\s\\S]*?```")
        private val INLINE_CODE_RE = Regex("`([^`]+)`")
        private val MD_LINK_RE = Regex("\\[([^\\]]+)]\\([^)]+\\)")
        private val MD_IMAGE_RE = Regex("!\\[([^\\]]*)]\\([^)]+\\)")
        private val BARE_URL_RE = Regex("https?://(?:www\\.)?([A-Za-z0-9.-]+)(?:/[^\\s)>\\]]*)?", RegexOption.IGNORE_CASE)
        private val HEADING_PREFIX_RE = Regex("(?m)^#{1,6}\\s+")
        private val QUOTE_PREFIX_RE = Regex("(?m)^>\\s?")
        private val TABLE_SEP_LINE_RE = Regex("(?m)^\\|?(\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?$")
        private val BULLET_PREFIX_RE = Regex("(?m)^\\s*[-*•]\\s+")
        private val BOLD_ITALIC_RE = Regex("(\\*\\*\\*|___|__|\\*\\*|~~|\\*|(?<!\\w)_(?=\\S)|(?<=\\S)_(?!\\w))")
        private val MULTI_SPACE_RE = Regex("[ \\t]+")
        private val MULTI_NEWLINE_RE = Regex("\\n{2,}")

        /**
         * Returns `true` when [text] contains at least one spoken letter or digit (prevents
         * emoji-only or punctuation-only strings from triggering TTS gibberish).
         */
        fun hasSpokenText(text: String): Boolean = text.any { it.isLetterOrDigit() }

        /**
         * Splits long text into natural chunks <= [maxChunkLen] along sentence or whitespace
         * boundaries so Read Aloud never silently truncates replies past `TextToSpeech` limits.
         */
        fun splitIntoTtsChunks(text: String, maxChunkLen: Int = 3800): List<String> {
            val clean = text.trim()
            if (clean.isEmpty()) return emptyList()
            val limit = maxChunkLen.coerceAtLeast(100)
            return MultilingualSentenceSplitter.splitLongTextAtSentenceEnds(clean, limit)
        }

        private fun stripEmojisAndPictographs(input: String): String {
            val sb = StringBuilder(input.length)
            var i = 0
            while (i < input.length) {
                val cp = input.codePointAt(i)
                val step = Character.charCount(cp)
                val isEmojiOrFormat = (cp in 0x1F000..0x1FAFF) ||
                    (cp in 0x2600..0x27BF) ||
                    (cp in 0xFE00..0xFE0F) ||
                    cp == 0x200D ||
                    cp == 0x20E3
                if (isEmojiOrFormat) {
                    sb.append(' ')
                } else {
                    sb.appendCodePoint(cp)
                }
                i += step
            }
            return sb.toString()
        }

        /**
         * Selects an installed **offline-only** Android `TextToSpeech` [Voice] matching [targetLocale]
         * (`isNetworkConnectionRequired == false` and without `KEY_FEATURE_NOT_INSTALLED`) so speech
         * playback never depends on or triggers cloud TTS synthesis.
         */
        private fun selectPreferredOfflineVoice(engine: TextToSpeech, targetLocale: Locale): Voice? {
            val voices = runCatching { engine.voices }.getOrNull() ?: return null
            val targetLang = targetLocale.language.lowercase(Locale.ROOT)
            val offlineMatches = voices.filter { v ->
                !v.isNetworkConnectionRequired &&
                    v.locale?.language?.equals(targetLang, ignoreCase = true) == true &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in (v.features ?: emptySet())
            }
            if (offlineMatches.isEmpty()) return null
            return offlineMatches
                .sortedWith(
                    compareByDescending<Voice> {
                        it.locale?.country?.equals(targetLocale.country, ignoreCase = true) == true
                    }.thenByDescending { it.quality }.thenBy { it.latency },
                )
                .firstOrNull()
        }

        /**
         * Returns `true` when [text] contains unquoted Sacred Quran Uthmani markers (`U+0671` Alif
         * Wasla `ٱ`, Quranic annotation/waqf marks `U+06D6..U+06ED`, or `U+06DD` End of Ayah)
         * which never occur in normal non-Quranic prose.
         */
        private fun containsUthmaniQuranMarkers(text: CharSequence): Boolean {
            for (i in 0 until text.length) {
                val cp = text[i].code
                if (cp == 0x0671 || cp == 0x06DD || cp in 0x06D6..0x06ED || cp == 0xFD3E || cp == 0xFD3F) {
                    return true
                }
            }
            return false
        }

        /**
         * **100% Sacred Quran TTS Bypass (Harmony v5.0 Religious Safety Invariant):**
         * Synthetic Android `TextToSpeech` MUST NEVER recite Sacred Quran verses.
         * - Removes all `﴿...﴾` ornate Quran quote spans via [QuranQuoteGuard.extractOrnateQuotes].
         * - Suppresses any remaining text detected as Sacred Quran / Tajweed by
         *   [TashkeelKitabEngine.isSacredQuranOrTajweedText] or Uthmani script markers (`U+0671`
         *   Alif Wasla, `U+06D6..U+06ED`, `U+06DD`).
         * - Preserves surrounding non-Quranic commentary verbatim when mixed with quoted verses.
         */
        fun filterSacredQuranForSpeech(rawText: String): String {
            if (rawText.isBlank()) return ""
            var working = rawText
            if (QuranQuoteGuard.containsOrnateQuranQuotes(working)) {
                val quotes = QuranQuoteGuard.extractOrnateQuotes(working)
                if (quotes.isNotEmpty()) {
                    val sb = StringBuilder(working.length)
                    var cursor = 0
                    for (q in quotes.sortedBy { it.startIndex }) {
                        if (q.startIndex > cursor) {
                            sb.append(working, cursor, q.startIndex)
                        }
                        if (sb.isNotEmpty() && !sb.last().isWhitespace()) sb.append(' ')
                        cursor = q.endIndexExclusive.coerceAtLeast(cursor)
                    }
                    if (cursor < working.length) {
                        sb.append(working, cursor, working.length)
                    }
                    working = sb.toString().trim()
                }
            }
            if (working.isBlank()) return ""
            if (TashkeelKitabEngine.isSacredQuranOrTajweedText(working) || containsUthmaniQuranMarkers(working)) {
                return ""
            }
            val keptLines = working.lines().filter { line ->
                line.isBlank() ||
                    (!TashkeelKitabEngine.isSacredQuranOrTajweedText(line) && !containsUthmaniQuranMarkers(line))
            }
            val joined = keptLines.joinToString("\n").trim()
            if (joined.isBlank() ||
                TashkeelKitabEngine.isSacredQuranOrTajweedText(joined) ||
                containsUthmaniQuranMarkers(joined)
            ) {
                return ""
            }
            return joined
        }

        /**
         * Enforces 100% Sacred Quran TTS bypass, strips Markdown for spoken playback, and optionally
         * applies Harmony's `< 2 ms` zero-NPU `TashkeelKitab-Harmony` Arabic Unicode pre-diacritizer.
         */
        fun prepareTextForSpeech(
            markdownText: String,
            arabicPreDiacritizer: (String) -> String = TashkeelKitabPreDiacritizer::preDiacritizeForSpeech,
        ): String {
            val quranSafe = filterSacredQuranForSpeech(markdownText)
            if (quranSafe.isBlank()) return ""
            val stripped = stripMarkdownForSpeech(quranSafe)
            if (stripped.isBlank() || !hasSpokenText(stripped)) return ""
            if (TashkeelKitabEngine.isSacredQuranOrTajweedText(stripped)) return ""
            return runCatching { arabicPreDiacritizer(stripped) }.getOrDefault(stripped)
        }

        /**
         * Normalizes Markdown prose for natural spoken TTS playback:
         * - Replaces fenced code blocks with `"code snippet."` (while reciting fenced ` ```poetry ` / ` ```شعر ` blocks!)
         * - Preserves Classical Arabic poetry `صدر   عجز` hemistich mid-pause and bayt `\n` cadence as
         *   `sadr + "، " + ajuz + ".\n"` so offline Android `TextToSpeech` recites poetry naturally.
         * - Unwraps links `[label](url)` -> `label`, simplifies bare URLs to domain, strips emojis,
         *   inline code, headings, bold/italic, tables, and preserves `snake_case` identifiers cleanly.
         */
        fun stripMarkdownForSpeech(markdown: String): String {
            if (markdown.isBlank()) return ""
            val normalized = markdown.replace("\r\n", "\n")
            val lines = normalized.lines()
            val outSegments = ArrayList<Pair<Boolean, String>>()
            val proseBuf = StringBuilder()

            fun flushProse() {
                if (proseBuf.isEmpty()) return
                val cleaned = cleanProseSegmentForSpeech(proseBuf.toString())
                proseBuf.setLength(0)
                if (cleaned.isNotEmpty()) {
                    outSegments += false to cleaned
                }
            }

            var i = 0
            val n = lines.size
            while (i < n) {
                val trimmed = lines[i].trim()
                // 1. Fenced block: poetry fences are recited with rhythmic cadence; code fences become "code snippet."
                if (trimmed.startsWith("```")) {
                    val lang = trimmed.removePrefix("```").trim()
                    val bodyBuf = StringBuilder()
                    i++
                    while (i < n && !lines[i].trimStart().startsWith("```")) {
                        if (bodyBuf.isNotEmpty()) bodyBuf.append('\n')
                        bodyBuf.append(lines[i])
                        i++
                    }
                    if (i < n && lines[i].trimStart().startsWith("```")) {
                        i++
                    }
                    if (ArabicProsodyEngine.isPoetryFenceLanguage(lang)) {
                        flushProse()
                        val couplets = ArabicProsodyEngine.parseFencedPoetryLines(bodyBuf.toString())
                        val poetryText = formatPoetryCoupletsForSpeech(couplets)
                        if (poetryText.isNotEmpty()) {
                            outSegments += true to poetryText
                        }
                    } else {
                        if (proseBuf.isNotEmpty()) proseBuf.append('\n')
                        proseBuf.append(" code snippet. ")
                    }
                    continue
                }

                // 2. Unfenced Classical Arabic poetry couplets (preserve hemistich & bayt cadence before whitespace flattening!)
                val poetryRun = if (containsArabicScript(lines[i])) {
                    ArabicProsodyEngine.matchUnfencedPoetryRun(lines, i)
                } else {
                    null
                }
                if (poetryRun != null) {
                    flushProse()
                    val (couplets, endIdx) = poetryRun
                    val poetryText = formatPoetryCoupletsForSpeech(couplets)
                    if (poetryText.isNotEmpty()) {
                        outSegments += true to poetryText
                    }
                    i = endIdx
                    continue
                }

                if (proseBuf.isNotEmpty()) proseBuf.append('\n')
                proseBuf.append(lines[i])
                i++
            }
            flushProse()

            if (outSegments.isEmpty()) return ""
            if (outSegments.size == 1 && !outSegments[0].first) {
                return outSegments[0].second
            }
            return buildString {
                outSegments.forEachIndexed { idx, (isPoetry, seg) ->
                    if (idx > 0 && isNotEmpty() && last() != '\n') {
                        append('\n')
                    }
                    append(seg)
                    if (!isPoetry && idx < outSegments.lastIndex) {
                        append('\n')
                    }
                }
            }.trimEnd(' ', '\t')
        }

        internal fun formatFencedPoetryLineForSpeech(line: String): String {
            val couplets = ArabicProsodyEngine.parseFencedPoetryLines(line)
            return formatPoetryCoupletsForSpeech(couplets).trimEnd('\n')
        }

        private fun formatPoetryCoupletsForSpeech(couplets: List<PoetryCouplet>): String {
            if (couplets.isEmpty()) return ""
            return buildString {
                for (c in couplets) {
                    val cleanSadr = cleanHemistichForSpeech(c.sadr).trimEnd('\u060C', ',', ' ')
                    val cleanAjuz = cleanHemistichForSpeech(c.ajuz)
                    if (cleanSadr.isEmpty() && cleanAjuz.isEmpty()) continue
                    if (cleanAjuz.isEmpty()) {
                        append(cleanSadr)
                        if (!endsWithTerminalPunctuation(cleanSadr)) append('.')
                        append('\n')
                    } else {
                        append(cleanSadr)
                        append("\u060C ")
                        append(cleanAjuz)
                        if (!endsWithTerminalPunctuation(cleanAjuz)) append('.')
                        append('\n')
                    }
                }
            }
        }

        private fun cleanHemistichForSpeech(raw: String): String =
            stripEmojisAndPictographs(
                raw
                    .replace(MD_IMAGE_RE, "$1")
                    .replace(MD_LINK_RE, "$1")
                    .replace(INLINE_CODE_RE, "$1"),
            )
                .replace(BOLD_ITALIC_RE, "")
                .replace(MULTI_SPACE_RE, " ")
                .trim()

        private fun endsWithTerminalPunctuation(text: String): Boolean {
            val last = text.lastOrNull() ?: return false
            return MultilingualSentenceSplitter.isHardSentenceTerminator(last)
        }

        private fun cleanProseSegmentForSpeech(prose: String): String {
            var text = stripEmojisAndPictographs(
                prose
                    .replace(FENCED_CODE_RE, " code snippet. ")
                    .replace(MD_IMAGE_RE, "$1")
                    .replace(MD_LINK_RE, "$1")
                    .replace(BARE_URL_RE, "$1")
                    .replace(INLINE_CODE_RE, "$1"),
            )
                .replace(TABLE_SEP_LINE_RE, "")
                .replace(HEADING_PREFIX_RE, "")
                .replace(QUOTE_PREFIX_RE, "")
                .replace(BULLET_PREFIX_RE, "")
                .replace("|", ", ")
                .replace(BOLD_ITALIC_RE, "")
                .replace(MULTI_SPACE_RE, " ")
                .replace(MULTI_NEWLINE_RE, ". ")
                .replace('\n', ' ')
                .replace(Regex("\\s+"), " ")
                .replace(Regex(",\\s*,"), ",")
                .replace(Regex("\\.\\s*\\."), ".")
                .trim()
            if (text.startsWith(",")) text = text.removePrefix(",").trim()
            return text
        }
    }
}
