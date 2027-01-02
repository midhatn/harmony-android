// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import com.harmony.qwen4.service.AudioTranscriptionSegment
import java.util.Locale

/**
 * User-selectable offline ASR engine preference in Harmony v5.0:
 * - [AUTO]: Prefers Cohere Transcribe 2.0 Nano (or BYOM 2B) for bilingual EN/AR, falling back
 *   automatically to installed `TinyASR` when present.
 * - [COHERE_NANO]: Explicitly prefers `Cohere Transcribe 2.0 Nano` (`280.6 MiB`, EN+AR,
 *   10 ms CTC word timestamps + Aho-Corasick hotwords + 500 ms partials).
 * - [TINYASR_AR]: Explicitly prefers `TelegramMessenger/TinyASR` (`Apache-2.0`, ~53 MB,
 *   12 Arabic dialects, ultra-fast low-RAM Arabic ASR).
 */
enum class OfflineAsrEnginePreference(val wire: String) {
    AUTO("auto"),
    COHERE_NANO("cohere_nano"),
    TINYASR_AR("tinyasr_ar");

    companion object {
        val DEFAULT: OfflineAsrEnginePreference = AUTO

        fun fromWire(raw: String?): OfflineAsrEnginePreference =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

/**
 * 12 supported Arabic dialect tags for `TelegramMessenger/TinyASR` (`model_kind = 11`, `Apache-2.0`)
 * matching `src_audio/q4_asr_tinyasr.c` `langHint` tokens 1:1.
 */
enum class TinyAsrArabicDialect(
    val wire: String,
    val labelEn: String,
    val labelAr: String,
) {
    MSA("ar", "Standard Arabic (MSA)", "العربية الفصحى"),
    EGYPTIAN("ar-EG", "Egyptian", "مصري"),
    LEVANTINE("ar-Levantine", "Levantine", "شامي"),
    GULF("ar-Gulf", "Gulf", "خليجي"),
    IRAQI("ar-IQ", "Iraqi", "عراقي"),
    MOROCCAN("ar-MA", "Moroccan", "مغربي"),
    ALGERIAN("ar-DZ", "Algerian", "جزائري"),
    TUNISIAN("ar-TN", "Tunisian", "تونسي"),
    LIBYAN("ar-LY", "Libyan", "ليبي"),
    SUDANESE("ar-SD", "Sudanese", "سوداني"),
    YEMENI("ar-YE", "Yemeni", "يمني"),
    MAURITANIAN("ar-MR", "Mauritanian", "موريتاني");

    fun displayLabel(isArabic: Boolean): String = if (isArabic) labelAr else labelEn

    companion object {
        val DEFAULT: TinyAsrArabicDialect = MSA

        fun fromWire(raw: String?): TinyAsrArabicDialect =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

/**
 * Hotword biasing preset for Cohere Transcribe 2.0 Aho-Corasick decoder biasing (`+0 B` RAM).
 */
enum class AsrHotwordPreset(val wire: String) {
    OFF("off"),
    QURAN_ARABIC("quran_arabic"),
    CUSTOM("custom");

    companion object {
        val DEFAULT: AsrHotwordPreset = OFF

        fun fromWire(raw: String?): AsrHotwordPreset =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

/**
 * Pure JVM-testable policy for Harmony v5.0 offline ASR enhancements:
 * - Cohere Transcribe 2.0 Aho-Corasick custom Arabic/Quranic hotword biasing (sanitized,
 *   `< 2`-char tokens excluded to prevent prefix-overlap loops, bounded to 64 terms).
 * - `10 ms` CTC word-level timestamp formatting (`MM:SS.cc`) & export.
 * - `500 ms` provisional streaming partial configuration.
 * - Zero-JNI-ABI-break `langHint` & environment variable encoding.
 */
object AsrHotwordPolicy {
    const val MAX_HOTWORDS: Int = 64
    const val MIN_HOTWORD_CHARS: Int = 2
    const val MAX_HOTWORD_CHARS: Int = 48
    const val MAX_CUSTOM_HOTWORDS_INPUT_CHARS: Int = 1_024
    const val MAX_HOTWORDS_WIRE_UTF8_BYTES: Int = 1_800
    const val DEFAULT_PARTIAL_INTERVAL_MS: Int = 500
    const val MIN_PARTIAL_INTERVAL_MS: Int = 200
    const val MAX_PARTIAL_INTERVAL_MS: Int = 2_000

    const val ENV_ASR_HOTWORDS: String = "HARMONY_ASR_HOTWORDS"
    const val ENV_ASR_HOTWORDS_SCORE: String = "HARMONY_ASR_HOTWORDS_SCORE"
    const val DEFAULT_HOTWORD_SCORE: Float = 3.0f

    /**
     * Curated Arabic & Quranic/Islamic hotword list (Surah names, Tajweed & scholarly terms)
     * kept compact (`<= 28` high-value phrases) for crisp Aho-Corasick boosting with zero false fires.
     */
    val QURAN_ARABIC_PRESET_HOTWORDS: List<String> = listOf(
        "الفاتحة",
        "البقرة",
        "آل عمران",
        "النساء",
        "المائدة",
        "الكهف",
        "مريم",
        "يس",
        "الرحمن",
        "الواقعة",
        "الملك",
        "الإخلاص",
        "تجويد",
        "إدغام",
        "إخفاء",
        "إقلاب",
        "قلقلة",
        "مد متصل",
        "مد منفصل",
        "المصحف",
        "التفسير",
        "صحيح البخاري",
        "صحيح مسلم",
        "الحديث",
        "الفقه",
        "تشكيل",
        "هارموني",
        "تلاوة",
    )

    private val SPLIT_REGEX = Regex("[,،;؛|\r\n]+")

    /**
     * Parses, sanitizes, deduplicates, and bounds user-entered custom hotwords.
     * Strips control characters and delimiters (`;`, `|`, `=`, newlines), collapses whitespace,
     * drops tokens shorter than [MIN_HOTWORD_CHARS] (`2` chars) to match C11 Aho-Corasick safety,
     * and enforces [MAX_HOTWORDS] (`64`) and [MAX_HOTWORD_CHARS] (`48`).
     */
    fun sanitizeCustomHotwords(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val bounded = raw.take(MAX_CUSTOM_HOTWORDS_INPUT_CHARS)
        val seen = LinkedHashSet<String>()
        val result = ArrayList<String>()
        for (token in bounded.split(SPLIT_REGEX)) {
            val cleaned = buildString {
                for (ch in token) {
                    if (ch == '\u0000' || ch == '=' || ch == ';' || ch == '|' || Character.isISOControl(ch)) {
                        continue
                    }
                    append(ch)
                }
            }.trim().replace(Regex("\\s+"), " ").take(MAX_HOTWORD_CHARS).trim()
            if (cleaned.length < MIN_HOTWORD_CHARS) continue
            val normKey = cleaned.lowercase(Locale.ROOT)
            if (seen.add(normKey)) {
                result += cleaned
                if (result.size >= MAX_HOTWORDS) break
            }
        }
        return result
    }

    /**
     * Clamps raw text field storage for custom hotwords without mangling trailing separators while typing.
     */
    fun clampCustomHotwordsInput(raw: String): String =
        raw.filter { ch -> ch == '\n' || !Character.isISOControl(ch) }
            .take(MAX_CUSTOM_HOTWORDS_INPUT_CHARS)

    /**
     * Resolves the effective deduplicated hotword list for [preset] + optional [customRaw].
     */
    fun resolveEffectiveHotwords(
        preset: AsrHotwordPreset,
        customRaw: String,
    ): List<String> = when (preset) {
        AsrHotwordPreset.OFF -> emptyList()
        AsrHotwordPreset.QURAN_ARABIC -> {
            val combined = LinkedHashMap<String, String>()
            for (w in QURAN_ARABIC_PRESET_HOTWORDS) {
                combined.putIfAbsent(w.lowercase(Locale.ROOT), w)
            }
            for (w in sanitizeCustomHotwords(customRaw)) {
                if (combined.size >= MAX_HOTWORDS) break
                combined.putIfAbsent(w.lowercase(Locale.ROOT), w)
            }
            combined.values.toList()
        }
        AsrHotwordPreset.CUSTOM -> sanitizeCustomHotwords(customRaw)
    }

    /**
     * Encodes sanitized hotwords into a single pipe-free, semicolon-free UTF-8 wire string
     * (`word1,word2,...`) capped cleanly at [MAX_HOTWORDS_WIRE_UTF8_BYTES] on whole-term comma
     * boundaries so C11 hotword buffers never slice multi-byte UTF-8 Arabic characters.
     */
    fun encodeHotwordsWire(
        words: List<String>,
        maxUtf8Bytes: Int = MAX_HOTWORDS_WIRE_UTF8_BYTES,
    ): String {
        val budget = maxUtf8Bytes.coerceAtLeast(32)
        val out = StringBuilder()
        var usedBytes = 0
        val seen = HashSet<String>()
        var kept = 0
        for (raw in words) {
            if (kept >= MAX_HOTWORDS) break
            val cleaned = raw.trim()
                .replace(",", " ")
                .replace(";", " ")
                .replace("|", " ")
                .trim()
            if (cleaned.length < MIN_HOTWORD_CHARS) continue
            val key = cleaned.lowercase(Locale.ROOT)
            if (!seen.add(key)) continue
            val termBytes = cleaned.toByteArray(Charsets.UTF_8).size
            val sepBytes = if (out.isNotEmpty()) 1 else 0
            if (usedBytes + sepBytes + termBytes > budget) break
            if (sepBytes > 0) out.append(',')
            out.append(cleaned)
            usedBytes += sepBytes + termBytes
            kept++
        }
        return out.toString()
    }

    /**
     * Appends zero-JNI-ABI-break Cohere 2.0 options (`;timestamps=1`, `;hw_score=...`,
     * `;hotwords=...`) onto [baseLangHint] cleanly while preserving backwards compatibility with
     * older `.so` binaries that read only the prefix before `;`.
     *
     * Emits `hw_score` strictly BEFORE `hotwords=` so a long hotword list can never truncate the
     * boost score in fixed-size C parsers.
     */
    fun buildEnhancedAsrLangHint(
        baseLangHint: String,
        wordTimestampsEnabled: Boolean = true,
        @Suppress("UNUSED_PARAMETER") partialIntervalMs: Int = 0,
        hotwords: List<String> = emptyList(),
        hotwordScore: Float = DEFAULT_HOTWORD_SCORE,
    ): String {
        val base = baseLangHint.trim().ifBlank { "auto" }
        val parts = ArrayList<String>(4)
        parts += base
        if (wordTimestampsEnabled) {
            parts += "timestamps=1"
        }
        val hwWire = encodeHotwordsWire(hotwords)
        if (hwWire.isNotEmpty()) {
            val clampedScore = if (hotwordScore.isFinite()) hotwordScore.coerceIn(0.5f, 8.0f) else DEFAULT_HOTWORD_SCORE
            parts += String.format(Locale.US, "hw_score=%.1f", clampedScore)
            parts += "hotwords=$hwWire"
        }
        return parts.joinToString(";")
    }

    /**
     * Formats millisecond timestamps with 10 ms centisecond precision (`MM:SS.cc` or `H:MM:SS.cc`)
     * when [subSecond] is `true` (Cohere `10 ms` CTC word timestamps), or `MM:SS` otherwise.
     */
    fun formatTimestampMs(ms: Long, subSecond: Boolean = false): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalSec = clamped / 1_000L
        val centis = (clamped % 1_000L) / 10L
        val hours = totalSec / 3_600L
        val mins = (totalSec % 3_600L) / 60L
        val secs = totalSec % 60L
        return if (subSecond) {
            if (hours > 0L) {
                String.format(Locale.US, "%d:%02d:%02d.%02d", hours, mins, secs, centis)
            } else {
                String.format(Locale.US, "%02d:%02d.%02d", mins, secs, centis)
            }
        } else {
            if (hours > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
            } else {
                String.format(Locale.US, "%02d:%02d", mins, secs)
            }
        }
    }

    /**
     * Returns `true` when [segments] look like fine-grained CTC word timestamps (sub-second
     * offsets or median segment length `<= 2` words).
     */
    fun hasSubSecondWordTimestamps(segments: List<AudioTranscriptionSegment>): Boolean {
        if (segments.isEmpty()) return false
        val anySubSecondOffset = segments.any { (it.startMs % 1_000L) != 0L || (it.endMs % 1_000L) != 0L }
        val shortWordSegs = segments.count { seg -> seg.text.trim().split(Regex("\\s+")).size <= 2 }
        return anySubSecondOffset || (shortWordSegs * 2 >= segments.size)
    }

    /**
     * Exports timestamped transcript lines (`[00:01.24] text`) for copy/share workflows.
     */
    fun exportTimestampedTranscript(
        segments: List<AudioTranscriptionSegment>,
        includeSubSecond: Boolean = hasSubSecondWordTimestamps(segments),
    ): String {
        if (segments.isEmpty()) return ""
        return segments.joinToString("\n") { seg ->
            val start = formatTimestampMs(seg.startMs, subSecond = includeSubSecond)
            val end = formatTimestampMs(seg.endMs, subSecond = includeSubSecond)
            "[$start - $end] ${seg.text.trim()}"
        }
    }
}
