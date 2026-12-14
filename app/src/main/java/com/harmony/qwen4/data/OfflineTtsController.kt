// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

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

    fun pushDelta(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buf.append(delta)
        val emitted = mutableListOf<String>()

        while (true) {
            val splitIdx = findSplitIndex(buf)
            if (splitIdx < 0) break
            val rawChunk = buf.substring(0, splitIdx)
            buf.delete(0, splitIdx)
            val cleaned = OfflineTtsController.stripMarkdownForSpeech(rawChunk)
            if (cleaned.isNotBlank()) {
                emitted += cleaned
            }
        }
        return emitted
    }

    fun flush(): String {
        if (buf.isEmpty()) return ""
        val remaining = buf.toString()
        buf.clear()
        return OfflineTtsController.stripMarkdownForSpeech(remaining)
    }

    fun reset() {
        buf.clear()
    }

    private fun findSplitIndex(sb: StringBuilder): Int {
        val len = sb.length
        for (i in 0 until len) {
            val ch = sb[i]
            if (ch == '\n') {
                return i + 1
            }
            if ((ch == '.' || ch == '!' || ch == '?') && i + 1 < len && sb[i + 1].isWhitespace()) {
                return i + 2
            }
        }
        if (len >= clauseSplitThreshold) {
            for (i in (len - 1) downTo 40) {
                val ch = sb[i]
                if ((ch == ',' || ch == ';') && i + 1 < len && sb[i + 1].isWhitespace()) {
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
    private var tts: TextToSpeech? = null
    private var initialized = false
    private val pendingQueue = ConcurrentLinkedQueue<Pair<String, String>>()
    private val pendingUtterances = AtomicInteger(0)

    @Volatile
    private var activeMessageId: String? = null

    @Volatile
    private var speechRate: Float = HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE

    @Volatile
    private var streamEndedForActiveTurn: Boolean = true

    fun setSpeechRate(rate: Float) {
        val clamped = HarmonyPreferences.clampSpeechRate(rate)
        speechRate = clamped
        runCatching { tts?.setSpeechRate(clamped) }
    }

    fun speak(messageId: String, markdownText: String) {
        val spoken = stripMarkdownForSpeech(markdownText)
        if (spoken.isBlank()) {
            stop()
            return
        }
        if (activeMessageId == messageId) {
            stop()
            return
        }
        stopInternal(notify = false)
        streamEndedForActiveTurn = true
        activeMessageId = messageId
        onStateChanged(messageId)
        enqueueInternal(messageId, spoken, flushFirst = true)
    }

    /**
     * Marks the start of a streamed Harmony Live voice response so `onAllSpoken` waits until
     * both the SSE stream has ended AND the final queued sentence finishes speaking.
     */
    fun beginStreamingTurn(messageId: String = LIVE_VOICE_MESSAGE_ID) {
        stopInternal(notify = false)
        streamEndedForActiveTurn = false
        activeMessageId = messageId
    }

    /**
     * Queues a single spoken sentence (`QUEUE_ADD`) for low-latency streaming playback.
     */
    fun enqueueSentence(sentence: String, messageId: String = LIVE_VOICE_MESSAGE_ID) {
        val cleaned = stripMarkdownForSpeech(sentence)
        if (cleaned.isBlank()) return
        if (activeMessageId == null) {
            activeMessageId = messageId
        }
        onStateChanged(activeMessageId)
        enqueueInternal(activeMessageId ?: messageId, cleaned, flushFirst = false)
    }

    /**
     * Signals that no more sentences will be enqueued for the active streaming voice turn.
     * Fires `onAllSpoken` immediately if playback already drained; otherwise fires as soon as
     * the final queued utterance completes.
     */
    fun markStreamingTurnComplete() {
        streamEndedForActiveTurn = true
        if (pendingUtterances.get() <= 0 && pendingQueue.isEmpty()) {
            activeMessageId = null
            abandonAudioFocus()
            onStateChanged(null)
            onAllSpoken()
        }
    }

    fun stop() {
        stopInternal(notify = true)
    }

    fun shutdown() {
        stopInternal(notify = false)
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        initialized = false
    }

    private fun stopInternal(notify: Boolean) {
        pendingQueue.clear()
        pendingUtterances.set(0)
        streamEndedForActiveTurn = true
        activeMessageId = null
        runCatching { tts?.stop() }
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

    private fun enqueueInternal(messageId: String, spoken: String, flushFirst: Boolean) {
        val engine = tts
        if (engine != null && initialized) {
            speakOnEngine(engine, messageId, spoken, flushFirst)
            return
        }
        pendingQueue.add(messageId to spoken)
        if (engine == null) {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    initialized = true
                    tts?.let { readyEngine ->
                        runCatching {
                            readyEngine.language = Locale.getDefault()
                            readyEngine.setSpeechRate(speechRate)
                        }
                        readyEngine.setOnUtteranceProgressListener(
                            object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {}
                                override fun onDone(utteranceId: String?) {
                                    handleUtteranceFinished()
                                }

                                @Deprecated("Deprecated in Android API")
                                override fun onError(utteranceId: String?) {
                                    handleUtteranceFinished()
                                }

                                override fun onError(utteranceId: String?, errorCode: Int) {
                                    handleUtteranceFinished()
                                }
                            },
                        )
                        var first = flushFirst
                        while (true) {
                            val next = pendingQueue.poll() ?: break
                            speakOnEngine(readyEngine, next.first, next.second, first)
                            first = false
                        }
                    }
                } else {
                    initialized = false
                    stopInternal(notify = true)
                }
            }
        }
    }

    private fun speakOnEngine(engine: TextToSpeech, messageId: String, spoken: String, flushFirst: Boolean) {
        val maxLen = TextToSpeech.getMaxSpeechInputLength().coerceIn(500, 3800)
        val bounded = if (spoken.length <= maxLen) spoken else spoken.take(maxLen)
        val uttId = "${messageId}_${UUID.randomUUID()}"
        val queueMode = if (flushFirst) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        pendingUtterances.incrementAndGet()
        requestAudioFocus()
        runCatching {
            engine.setSpeechRate(speechRate)
            val rc = engine.speak(bounded, queueMode, null, uttId)
            if (rc != TextToSpeech.SUCCESS) {
                handleUtteranceFinished()
            }
        }.onFailure {
            handleUtteranceFinished()
        }
    }

    private fun handleUtteranceFinished() {
        val remaining = pendingUtterances.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            pendingUtterances.set(0)
            if (streamEndedForActiveTurn && pendingQueue.isEmpty()) {
                val hadActive = activeMessageId != null
                activeMessageId = null
                abandonAudioFocus()
                onStateChanged(null)
                if (hadActive) {
                    onAllSpoken()
                }
            }
        }
    }

    companion object {
        const val LIVE_VOICE_MESSAGE_ID = "__harmony_live_voice__"

        private val FENCED_CODE_RE = Regex("```[\\s\\S]*?```")
        private val INLINE_CODE_RE = Regex("`([^`]+)`")
        private val MD_LINK_RE = Regex("\\[([^\\]]+)]\\([^)]+\\)")
        private val MD_IMAGE_RE = Regex("!\\[([^\\]]*)]\\([^)]+\\)")
        private val HEADING_PREFIX_RE = Regex("(?m)^#{1,6}\\s+")
        private val QUOTE_PREFIX_RE = Regex("(?m)^>\\s?")
        private val TABLE_SEP_LINE_RE = Regex("(?m)^\\|?(\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?$")
        private val BULLET_PREFIX_RE = Regex("(?m)^\\s*[-*•]\\s+")
        private val BOLD_ITALIC_RE = Regex("(\\*\\*\\*|___|__|\\*\\*|~~|\\*|(?<!\\w)_(?=\\S)|(?<=\\S)_(?!\\w))")
        private val MULTI_SPACE_RE = Regex("[ \\t]+")
        private val MULTI_NEWLINE_RE = Regex("\\n{2,}")

        /**
         * Normalizes Markdown prose for natural spoken TTS playback:
         * - Replaces fenced code blocks with `"code snippet."`
         * - Unwraps links `[label](url)` -> `label`, inline code, headings, bold/italic, tables
         * - Preserves `snake_case` identifiers cleanly.
         */
        fun stripMarkdownForSpeech(markdown: String): String {
            if (markdown.isBlank()) return ""
            var text = markdown
                .replace("\r\n", "\n")
                .replace(FENCED_CODE_RE, " code snippet. ")
                .replace(MD_IMAGE_RE, "$1")
                .replace(MD_LINK_RE, "$1")
                .replace(INLINE_CODE_RE, "$1")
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
