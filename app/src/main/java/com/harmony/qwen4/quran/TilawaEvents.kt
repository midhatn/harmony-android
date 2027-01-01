// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.quran

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 1-based `(surah, ayah, word)` coordinate emitted by Tilawa v6 (`ref-v6-45`).
 * `word` indexes pure lexical Quranic words in the ayah (skipping standalone Waqf marks).
 */
@Immutable
data class TilawaWordRef(
    val surah: Int,
    val ayah: Int,
    val word: Int,
) {
    val verseKey: String get() = "$surah:$ayah"
    val wordKey: String get() = "$surah:$ayah:$word"
}

/**
 * Inclusive memorization passage within a single Surah (`fromAyah..toAyah`).
 */
@Immutable
data class TilawaPassage(
    val surah: Int,
    val fromAyah: Int,
    val toAyah: Int,
) {
    val displayRef: String
        get() = if (fromAyah == toAyah) "$surah:$fromAyah" else "$surah:$fromAyah-$toAyah"

    fun isValid(): Boolean {
        val meta = QuranMetadataCatalog.surahOrNull(surah) ?: return false
        return fromAyah in 1..meta.ayahCount && toAyah in fromAyah..meta.ayahCount
    }
}

/**
 * Session policy mirroring `@tilawa/core` v3.2.0 `SessionPolicy`.
 * - Pronunciation / Tajweed mode is strictly opt-in (off by default for minimal false warnings).
 * - [confirmAfterNextWord] MUST remain `false` by default (upstream `yazinsai/tilawa#156`
 *   triggers an `RTF 7.67` verifier spike when `confirm: { after: "next-word" }` is enabled).
 * - [passageHoldEnabled] MUST remain `false` by default (`yazinsai/tilawa#179` freeze bug:
 *   `refinements: { passageHold: false }` prevents tracker lock-up when recitation stalls).
 */
@Immutable
data class TilawaSessionPolicy(
    val confirmDelayMs: Long? = null,
    val confirmAfterNextWord: Boolean = false,
    val minConfidence: Double? = null,
    val countSelfCorrections: Boolean = false,
    val pronunciationEnabled: Boolean = false,
    val pronunciationClasses: List<String> = emptyList(),
    val passageHoldEnabled: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        when {
            confirmAfterNextWord -> put("confirm", JSONObject().put("after", "next-word"))
            confirmDelayMs != null -> put("confirm", JSONObject().put("after", "delay").put("ms", confirmDelayMs))
        }
        if (minConfidence != null) put("minConfidence", minConfidence)
        put("countSelfCorrections", countSelfCorrections)
        // Hard-enforce `refinements: { passageHold: false }` by default (#179 freeze guard).
        put("refinements", JSONObject().put("passageHold", passageHoldEnabled))
        if (pronunciationEnabled) {
            if (pronunciationClasses.isEmpty()) {
                put("pronunciation", true)
            } else {
                put("pronunciation", JSONObject().put("classes", JSONArray(pronunciationClasses)))
            }
        }
    }
}

/**
 * Pure JVM-testable session event guard addressing upstream `yazinsai/tilawa` live-recitation
 * boundary false positives:
 * - **`#172` (*isti'adha* opening suppression):** suppresses premature `"added_word"` /
 *   `"wrong_word"` checker alerts emitted while the reciter opens with *isti'adha*
 *   ("أعوذ بالله من الشيطان الرجيم") before the tracker achieves its first `"locked"` position
 *   inside the recitation window (`<= ISTIADHA_GUARD_WINDOW_MS`).
 * - **`#177` (declared-passage first-word omission guard):** suppresses unconfirmed early
 *   `"suspected"` `omitted_word` on `(passage.surah, passage.fromAyah, word = 1)` while still
 *   acquiring lock (`!hasLockedInsidePassage`, `confidence < BOUNDARY_CONFIRM_CONFIDENCE`).
 * - **`#87` (declared-passage final-word boundary guard):** suppresses unconfirmed low-confidence
 *   trailing `"added_word"` / `"wrong_word"` emitted on the final ayah after the tracker has
 *   already reached/locked the end of the declared passage (while preserving `"confirmed"` mistakes).
 */
class TilawaSessionEventGuard(
    private val passage: TilawaPassage?,
    private val expectedFinalAyahWordCount: Int? = null,
) {
    private var hasLockedInsidePassage: Boolean = false
    private var lastLockedWord: TilawaWordRef? = null

    fun reset() {
        hasLockedInsidePassage = false
        lastLockedWord = null
    }

    fun onPosition(event: TilawaEvent.Position) {
        val locked = event.lockedWord ?: return
        lastLockedWord = locked
        if (passage == null ||
            (locked.surah == passage.surah && locked.ayah in passage.fromAyah..passage.toAyah)
        ) {
            hasLockedInsidePassage = true
        }
    }

    /**
     * Returns `true` when [event] should be suppressed by the `#172` / `#177` / `#87` guards.
     * Clear events (`resolved` / `uncertain`) are NEVER suppressed so stale markers always dismiss.
     */
    fun shouldSuppressChecker(
        event: TilawaEvent.Checker,
        isSessionEnding: Boolean = false,
    ): Boolean {
        if (event.shouldClear) return false
        val loc = event.location
        val isConfirmed = event.state == "confirmed"

        // #172: Opening isti'adha before first locked Quranic word in passage
        if (!hasLockedInsidePassage &&
            event.timeMs <= ISTIADHA_GUARD_WINDOW_MS &&
            event.errorClass in ISTIADHA_SUPPRESSED_CLASSES
        ) {
            return true
        }

        if (passage != null) {
            val isFirstWordOfPassage =
                loc.surah == passage.surah && loc.ayah == passage.fromAyah && loc.word == 1
            // #177: Early unconfirmed first-word omission during opening acquisition
            if (isFirstWordOfPassage &&
                event.errorClass == "omitted_word" &&
                !isConfirmed &&
                (!hasLockedInsidePassage || event.timeMs <= FIRST_WORD_OMISSION_GUARD_MS) &&
                event.confidence < BOUNDARY_CONFIRM_CONFIDENCE
            ) {
                return true
            }

            // #87: Trailing unconfirmed final-word mismatch / added word at passage end
            val isFinalAyah = loc.surah == passage.surah && loc.ayah == passage.toAyah
            val lockedAtOrPastEnd = lastLockedWord?.let { lw ->
                lw.surah == passage.surah &&
                    (lw.ayah > passage.toAyah || (lw.ayah == passage.toAyah && lw.word >= loc.word))
            } == true
            val isFinalWordByCount = expectedFinalAyahWordCount != null &&
                expectedFinalAyahWordCount > 0 &&
                loc.word >= expectedFinalAyahWordCount
            if (isFinalAyah &&
                !isConfirmed &&
                event.errorClass in FINAL_WORD_GUARD_CLASSES &&
                event.confidence < BOUNDARY_CONFIRM_CONFIDENCE &&
                (isSessionEnding || lockedAtOrPastEnd || isFinalWordByCount)
            ) {
                return true
            }
        }
        return false
    }

    companion object {
        const val ISTIADHA_GUARD_WINDOW_MS: Long = 4_500L
        const val FIRST_WORD_OMISSION_GUARD_MS: Long = 3_000L
        const val BOUNDARY_CONFIRM_CONFIDENCE: Double = 0.85
        private val ISTIADHA_SUPPRESSED_CLASSES: Set<String> = setOf("added_word", "wrong_word")
        private val FINAL_WORD_GUARD_CLASSES: Set<String> = setOf("added_word", "wrong_word")
    }
}

/**
 * Exception raised by Harmony's offline Tilawa v6 LiteRT recitation engine.
 */
class TilawaEngineException(
    val code: String,
    message: String,
    val detail: String? = null,
    cause: Throwable? = null,
) : Exception("$code: $message", cause)

/**
 * Typed stream events from `@tilawa/core` schema v1.
 *
 * Adapted cleanly from MIT-licensed `abdelkareemkobo/tilawa` (`litert-android` @ `a114c72d`)
 * and `yazinsai/tilawa`.
 */
sealed interface TilawaEvent {
    val type: String
    val json: String

    @Immutable
    data class Capabilities(
        val modelVersion: String,
        val referenceVersion: String,
        val supported: List<String>,
        val unsupported: List<String>,
        val backend: String?,
        override val json: String,
    ) : TilawaEvent {
        override val type: String get() = "capabilities"
    }

    @Immutable
    data class Candidate(
        val word: TilawaWordRef,
        val spanStart: TilawaWordRef,
        val spanEnd: TilawaWordRef,
        val confidence: Double,
        val cost: Double,
        val per: Double,
    )

    @Immutable
    data class Position(
        val timeMs: Long,
        val referenceVersion: String,
        val state: String,
        val expected: TilawaWordRef?,
        val observed: List<Candidate>,
        override val json: String,
    ) : TilawaEvent {
        override val type: String get() = "position"

        val isLocked: Boolean
            get() = state == "locked"

        val primaryWord: TilawaWordRef?
            get() = observed.firstOrNull()?.word ?: expected

        /**
         * Word reference strictly when the Tilawa tracker is `"locked"` onto the recitation.
         * Never emits speculative `"acquiring"` or `"ambiguous"` candidates as confirmed recitation.
         */
        val lockedWord: TilawaWordRef?
            get() = if (isLocked) primaryWord else null
    }

    @Immutable
    data class Checker(
        val id: String,
        val timeMs: Long,
        val state: String,
        val errorClass: String,
        val location: TilawaWordRef,
        val expectedPhonemes: String?,
        val observedPhonemes: String?,
        val confidence: Double,
        val occurrence: Int?,
        val due: Boolean,
        override val json: String,
    ) : TilawaEvent {
        override val type: String get() = "checker"

        /** True when the mistake should be surfaced gently to the reciter. */
        val shouldDisplay: Boolean
            get() = state == "confirmed" || (state == "suspected" && due)

        /** True when the reciter self-corrected or evidence became uncertain (dismiss marker). */
        val shouldClear: Boolean
            get() = state == "resolved" || state == "uncertain"
    }

    @Immutable
    data class Other(
        override val type: String,
        override val json: String,
    ) : TilawaEvent

    companion object {
        fun parse(json: String): TilawaEvent {
            val o = try {
                JSONObject(json)
            } catch (_: JSONException) {
                return Other("", json)
            }
            val type = o.optString("type")
            return try {
                when (type) {
                    "capabilities" -> Capabilities(
                        modelVersion = o.getString("modelVersion"),
                        referenceVersion = o.getString("referenceVersion"),
                        supported = o.getJSONArray("supported").toStringList(),
                        unsupported = o.getJSONArray("unsupported").toStringList(),
                        backend = o.optNullableString("backend"),
                        json = json,
                    )
                    "position" -> Position(
                        timeMs = o.getLong("timeMs"),
                        referenceVersion = o.getString("referenceVersion"),
                        state = o.getString("state"),
                        expected = o.optJSONObject("expected")?.toWordRef(),
                        observed = o.getJSONArray("observed").toCandidateList(),
                        json = json,
                    )
                    "checker" -> Checker(
                        id = o.getString("id"),
                        timeMs = o.getLong("timeMs"),
                        state = o.getString("state"),
                        errorClass = o.getString("errorClass"),
                        location = o.getJSONObject("location").toWordRef(),
                        expectedPhonemes = o.optNullableString("expected"),
                        observedPhonemes = o.optNullableString("observed"),
                        confidence = o.getDouble("confidence"),
                        occurrence = if (o.isNull("occurrence")) null else o.getInt("occurrence"),
                        due = o.optBoolean("due"),
                        json = json,
                    )
                    else -> Other(type, json)
                }
            } catch (_: JSONException) {
                Other(type, json)
            }
        }

        private fun JSONObject.optNullableString(key: String): String? =
            if (!has(key) || isNull(key)) null else optString(key)

        private fun JSONObject.toWordRef(): TilawaWordRef =
            TilawaWordRef(getInt("surah"), getInt("ayah"), getInt("word"))

        private fun JSONArray.toStringList(): List<String> =
            List(length()) { getString(it) }

        private fun JSONArray.toCandidateList(): List<Candidate> = List(length()) { i ->
            val item = getJSONObject(i)
            val span = item.getJSONObject("span")
            Candidate(
                word = item.getJSONObject("word").toWordRef(),
                spanStart = span.getJSONObject("start").toWordRef(),
                spanEnd = span.getJSONObject("end").toWordRef(),
                confidence = item.getDouble("confidence"),
                cost = item.getDouble("cost"),
                per = item.getDouble("per"),
            )
        }
    }
}

/**
 * Bilingual human-readable labels for Tilawa v6 memorization and Tajweed/pronunciation error classes.
 * Raw Tilawa 45-token phonetic strings are NEVER rendered as Quranic text — Harmony always pairs
 * these labels with canonical verbatim Uthmani words resolved from `hqur_v1.q4qr` / `ref-v6-45`.
 */
object TilawaErrorClassLabels {
    fun label(errorClass: String, isArabic: Boolean): String = when (errorClass) {
        "wrong_word" -> if (isArabic) "كلمة مختلفة" else "Wrong word"
        "omitted_word" -> if (isArabic) "كلمة محذوفة" else "Omitted word"
        "added_word" -> if (isArabic) "كلمة زائدة" else "Added word"
        "skipped_passage" -> if (isArabic) "آية أو مقطع متجاوز" else "Skipped passage"
        "short_vowel" -> if (isArabic) "حركة قصيرة (تشكيل)" else "Short vowel (harakah)"
        "long_vowel" -> if (isArabic) "حرف مد" else "Long vowel"
        "vowel_length" -> if (isArabic) "مقدار المد" else "Vowel length"
        "missing_shadda" -> if (isArabic) "تشديد ناقص (شدّة)" else "Missing shaddah"
        "madd_natural" -> if (isArabic) "مد طبيعي" else "Natural madd"
        "tafkheem" -> if (isArabic) "تفخيم / ترقيق" else "Tafkhim (heavy articulation)"
        "ghunna" -> if (isArabic) "غُنّة" else "Ghunnah (nasalization)"
        "qalqalah" -> if (isArabic) "قلقلة" else "Qalqalah (echo)"
        "consonant_h_ha" -> if (isArabic) "مخرج الحاء والهاء" else "Consonant (ح / هـ)"
        "consonant_ain_hamza" -> if (isArabic) "مخرج العين والهمزة" else "Consonant (ع / ء)"
        "consonant_sad_sin" -> if (isArabic) "مخرج الصاد والسين" else "Consonant (ص / س)"
        "consonant_dad_dal" -> if (isArabic) "مخرج الضاد والدال" else "Consonant (ض / د)"
        "consonant_ta_ta" -> if (isArabic) "مخرج الطاء والتاء" else "Consonant (ط / ت)"
        "consonant_qaf_kaf" -> if (isArabic) "مخرج القاف والكاف" else "Consonant (ق / ك)"
        "consonant_dhal_zay" -> if (isArabic) "مخرج الذال والزاي" else "Consonant (ذ / ز)"
        "consonant_tha_sin" -> if (isArabic) "مخرج الثاء والسين" else "Consonant (ث / س)"
        "consonant_zha_dhal" -> if (isArabic) "مخرج الظاء والذال" else "Consonant (ظ / ذ)"
        "consonant_kha_ha" -> if (isArabic) "مخرج الخاء والحاء" else "Consonant (خ / ح)"
        "consonant_shin_sin" -> if (isArabic) "مخرج الشين والسين" else "Consonant (ش / س)"
        "consonant_other" -> if (isArabic) "مخرج حرف" else "Consonant articulation"
        else -> if (isArabic) "ملاحظة تلاوة" else errorClass.replace('_', ' ')
    }

    fun isPronunciationClass(errorClass: String): Boolean =
        errorClass !in setOf("wrong_word", "omitted_word", "added_word", "skipped_passage")
}
