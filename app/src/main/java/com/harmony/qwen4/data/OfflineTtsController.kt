// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.harmony.qwen4.arabic.ArabicProsodyEngine
import com.harmony.qwen4.arabic.PoetryCouplet
import com.harmony.qwen4.arabic.TashkeelKitabPreDiacritizer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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
    private var inCodeFence = false
    private var inPoetryFence = false

    fun pushDelta(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buf.append(delta)
        val emitted = mutableListOf<String>()

        while (true) {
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
            val splitIdx = findSplitIndex(buf, inPoetryFence)
            if (fenceIdx >= 0 && (splitIdx < 0 || fenceIdx < splitIdx)) {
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
                OfflineTtsController.stripMarkdownForSpeech(rawChunk).trim()
            }
            if (cleaned.isNotBlank() && OfflineTtsController.hasSpokenText(cleaned)) {
                emitted += cleaned
            }
        }
        return emitted
    }

    fun flush(): String {
        if (inCodeFence) {
            buf.clear()
            inCodeFence = false
            return ""
        }
        val wasPoetry = inPoetryFence
        inPoetryFence = false
        if (buf.isEmpty()) return ""
        val remaining = buf.toString()
        buf.clear()
        val cleaned = if (wasPoetry) {
            OfflineTtsController.formatFencedPoetryLineForSpeech(remaining)
        } else {
            OfflineTtsController.stripMarkdownForSpeech(remaining).trim()
        }
        return if (OfflineTtsController.hasSpokenText(cleaned)) cleaned else ""
    }

    fun reset() {
        buf.clear()
        inCodeFence = false
        inPoetryFence = false
    }

    private fun findSplitIndex(sb: StringBuilder, inPoetryFence: Boolean = false): Int {
        val len = sb.length
        for (i in 0 until len) {
            val ch = sb[i]
            if (ch == '\n') {
                return i + 1
            }
            if (inPoetryFence) continue
            if ((ch == '.' || ch == '!' || ch == '?' || ch == '\u061F') && i + 1 < len && sb[i + 1].isWhitespace()) {
                // Never split on ellipsis `... ` inside unfenced `صدر ... عجز` poetry couplets
                if (ch == '.' && ((i > 0 && sb[i - 1] == '.') || (i + 1 < len && sb[i + 1] == '.'))) {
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
    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    private var initialized = false
    private val pendingQueue = ConcurrentLinkedQueue<Pair<String, String>>()
    private val activeUtteranceIds = ConcurrentHashMap.newKeySet<String>()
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
        val spoken = prepareTextForSpeech(markdownText, arabicPreDiacritizer)
        if (spoken.isBlank() || !hasSpokenText(spoken)) {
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
        val cleaned = prepareTextForSpeech(sentence, arabicPreDiacritizer)
        if (cleaned.isBlank() || !hasSpokenText(cleaned)) return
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
        val toClose = synchronized(ttsLock) {
            val prev = tts
            tts = null
            initialized = false
            prev
        }
        runCatching {
            toClose?.stop()
            toClose?.shutdown()
        }
    }

    private fun stopInternal(notify: Boolean) {
        pendingQueue.clear()
        activeUtteranceIds.clear()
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
        val ready = synchronized(ttsLock) {
            val engine = tts
            if (engine != null && initialized) {
                engine
            } else {
                pendingQueue.add(messageId to spoken)
                if (engine == null) {
                    tts = TextToSpeech(appContext) { status ->
                        if (status == TextToSpeech.SUCCESS) {
                            val readyEngine = synchronized(ttsLock) {
                                initialized = true
                                tts
                            }
                            readyEngine?.let { eng ->
                                runCatching {
                                    eng.language = Locale.getDefault()
                                    eng.setSpeechRate(speechRate)
                                }
                                eng.setOnUtteranceProgressListener(
                                    object : UtteranceProgressListener() {
                                        override fun onStart(utteranceId: String?) {}
                                        override fun onDone(utteranceId: String?) {
                                            handleUtteranceFinished(utteranceId)
                                        }

                                        @Deprecated("Deprecated in Android API")
                                        override fun onError(utteranceId: String?) {
                                            handleUtteranceFinished(utteranceId)
                                        }

                                        override fun onError(utteranceId: String?, errorCode: Int) {
                                            handleUtteranceFinished(utteranceId)
                                        }
                                    },
                                )
                                var first = flushFirst
                                while (true) {
                                    val next = pendingQueue.poll() ?: break
                                    speakOnEngine(eng, next.first, next.second, first)
                                    first = false
                                }
                            }
                        } else {
                            // Clear failed TextToSpeech instance so subsequent calls retry cleanly
                            // instead of wedging permanently and leaking into pendingQueue.
                            val failedEngine = synchronized(ttsLock) {
                                initialized = false
                                val prev = tts
                                tts = null
                                prev
                            }
                            runCatching { failedEngine?.shutdown() }
                            stopInternal(notify = true)
                        }
                    }
                }
                null
            }
        }
        if (ready != null) {
            speakOnEngine(ready, messageId, spoken, flushFirst)
        }
    }

    private fun speakOnEngine(engine: TextToSpeech, messageId: String, spoken: String, flushFirst: Boolean) {
        val maxLen = TextToSpeech.getMaxSpeechInputLength().coerceIn(500, 3800)
        val chunks = splitIntoTtsChunks(spoken, maxLen)
        if (chunks.isEmpty()) return
        requestAudioFocus()
        chunks.forEachIndexed { idx, chunk ->
            val uttId = "${messageId}_${UUID.randomUUID()}"
            val queueMode = if (flushFirst && idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            activeUtteranceIds.add(uttId)
            pendingUtterances.incrementAndGet()
            runCatching {
                val targetLocale = if (containsArabicScript(chunk)) {
                    Locale.forLanguageTag("ar")
                } else {
                    Locale.getDefault()
                }
                val langRc = runCatching { engine.setLanguage(targetLocale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
                if (langRc == TextToSpeech.LANG_MISSING_DATA || langRc == TextToSpeech.LANG_NOT_SUPPORTED) {
                    runCatching { engine.language = Locale.getDefault() }
                }
                engine.setSpeechRate(speechRate)
                val rc = engine.speak(chunk, queueMode, null, uttId)
                if (rc != TextToSpeech.SUCCESS) {
                    handleUtteranceFinished(uttId)
                }
            }.onFailure {
                handleUtteranceFinished(uttId)
            }
        }
    }

    private fun handleUtteranceFinished(utteranceId: String?) {
        // Ignore stale Binder callbacks from cancelled/superseded utterances.
        if (utteranceId != null && !activeUtteranceIds.remove(utteranceId)) {
            return
        }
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
            if (clean.length <= limit) return listOf(clean)
            val out = mutableListOf<String>()
            var pos = 0
            while (pos < clean.length) {
                val end = (pos + limit).coerceAtMost(clean.length)
                if (end == clean.length) {
                    val tail = clean.substring(pos).trim()
                    if (tail.isNotEmpty()) out += tail
                    break
                }
                var split = -1
                for (i in end downTo (pos + limit / 2)) {
                    val ch = clean[i - 1]
                    if ((ch == '.' || ch == '!' || ch == '?' || ch == '\u061F' || ch == '\n') &&
                        (i >= clean.length || clean[i].isWhitespace())
                    ) {
                        split = i
                        break
                    }
                }
                if (split < 0) {
                    for (i in end downTo (pos + limit / 2)) {
                        if (clean[i - 1].isWhitespace()) {
                            split = i
                            break
                        }
                    }
                }
                if (split <= pos) split = end
                val piece = clean.substring(pos, split).trim()
                if (piece.isNotEmpty()) out += piece
                pos = split
            }
            return out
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
         * Strips Markdown for spoken playback and optionally applies Harmony's `< 2 ms` zero-NPU
         * `TashkeelKitab-Harmony` Arabic Unicode pre-diacritizer (fail-closed when disabled, missing
         * font, Sacred Quran quoted, or already densely vocalized).
         */
        fun prepareTextForSpeech(
            markdownText: String,
            arabicPreDiacritizer: (String) -> String = TashkeelKitabPreDiacritizer::preDiacritizeForSpeech,
        ): String {
            val stripped = stripMarkdownForSpeech(markdownText)
            if (stripped.isBlank() || !hasSpokenText(stripped)) return stripped
            return runCatching { arabicPreDiacritizer(stripped) }.getOrDefault(stripped)
        }

        /**
         * Normalizes Markdown prose for natural spoken TTS playback:
         * - Replaces fenced code blocks with `"code snippet."` (while reciting fenced ` ```poetry ` / ` ```شعر ` blocks!)
         * - Preserves Classical Arabic poetry `صدر   عجز` hemistich mid-pause and bayt `\n` cadence as
         *   `sadr + "، " + ajuz + ".\n"` so `Audar-TTS-V1-Flash` & `Supertonic-3` recite naturally!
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
            return last == '.' || last == '!' || last == '?' || last == '\u061F'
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
