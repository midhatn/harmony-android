// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Failure classes for the first-boot known-answer silicon sanity check.
 *
 * [isConclusive] verdicts describe the model output itself and are persisted against the
 * install/OTA fingerprint key so the automatic check runs exactly once. Transport problems
 * ([ENGINE_ERROR], [TIMEOUT]) are NOT conclusive and leave the key unmarked so the check retries
 * on the next engine start instead of raising a false alarm.
 */
enum class SanityFailure(val wire: String, val isConclusive: Boolean) {
    NONE("pass", true),
    EMPTY_OUTPUT("empty_output", true),
    NON_FINITE("nan_or_inf", true),
    REPEATED_GARBAGE("repeated_garbage", true),
    WRONG_ANSWER("wrong_answer", true),
    ENGINE_ERROR("engine_error", false),
    TIMEOUT("timeout", false),
    ;

    companion object {
        fun fromWire(raw: String?): SanityFailure =
            entries.firstOrNull { it.wire == raw?.trim() } ?: ENGINE_ERROR
    }
}

/**
 * Outcome of one silicon self-check run. Deliberately holds NO model output text, so it can be
 * copied into diagnostics without ever carrying chat content.
 */
data class SiliconSanityResult(
    val failure: SanityFailure,
    val latencyMs: Long,
    val checkedAtEpochMs: Long,
    val fingerprintKey: String,
    val manual: Boolean = false,
) {
    val passed: Boolean get() = failure == SanityFailure.NONE
}

/**
 * Lightweight deterministic known-answer test (KAT) for the on-device NPU path.
 *
 * Asks the loaded model a single closed-form arithmetic question (`17 * 23`) and validates the
 * reply is non-empty, contains no `NaN`/`Inf` markers, is not a repeated-punctuation garbage
 * stream (the classic `"!!!!!!!!"` signature of broken dequant / wrong-ISA kernels), and contains
 * the exact answer `391`. Keyed by `Build.FINGERPRINT` + `Build.SOC_MODEL` + app `versionCode` +
 * engine build ID so it runs automatically once per install / OTA / engine update.
 */
object SiliconSanityCheck {

    const val KAT_EXPECTED_ANSWER: String = "391"
    const val KAT_SYSTEM_PROMPT: String = "You are a calculator. Reply with only the final number."
    const val KAT_USER_PROMPT: String = "What is 17 * 23?"
    const val KAT_MAX_TOKENS: Int = 32
    const val DEFAULT_TIMEOUT_MS: Long = 30_000L
    const val KEY_SCHEMA_VERSION: String = "kat-v1"

    private val ANSWER_RE = Regex("""(?<![0-9])391(?![0-9])""")
    private val NON_FINITE_RE = Regex("""(?i)(?<![a-z])(-?nan|-?inf(inity)?)(?![a-z])""")
    private val REPEATED_PUNCT_RE = Regex("""([^\p{L}\p{N}\s])\1{5,}""")
    private val THINK_BLOCK_RE = Regex("""(?is)<think>.*?</think>""")
    private val UNCLOSED_THINK_RE = Regex("""(?is)<think>.*$""")

    /** Classifies the raw model reply; never throws. */
    fun evaluate(rawOutput: String?): SanityFailure {
        val rawTrimmed = rawOutput.orEmpty().trim()
        if (rawTrimmed.isEmpty()) return SanityFailure.EMPTY_OUTPUT
        if (NON_FINITE_RE.containsMatchIn(rawTrimmed)) return SanityFailure.NON_FINITE
        if (isRepeatedGarbage(rawTrimmed)) return SanityFailure.REPEATED_GARBAGE
        val text = rawTrimmed
            .replace(THINK_BLOCK_RE, "")
            .replace(UNCLOSED_THINK_RE, "")
            .trim()
        if (text.isEmpty()) return SanityFailure.EMPTY_OUTPUT
        if (NON_FINITE_RE.containsMatchIn(text)) return SanityFailure.NON_FINITE
        if (isRepeatedGarbage(text)) return SanityFailure.REPEATED_GARBAGE
        if (!ANSWER_RE.containsMatchIn(text)) return SanityFailure.WRONG_ANSWER
        return SanityFailure.NONE
    }

    /**
     * Detects degenerate decode streams: U+FFFD replacement chars, NUL/control bytes, 6+ identical
     * consecutive punctuation chars (`"!!!!!!!!"`), or a long reply made of <= 2 distinct chars.
     */
    fun isRepeatedGarbage(text: String): Boolean {
        if (text.isEmpty()) return false
        if (text.indexOf('\uFFFD') >= 0) return true
        if (text.any { it.code < 0x20 && it != '\n' && it != '\r' && it != '\t' }) return true
        if (REPEATED_PUNCT_RE.containsMatchIn(text)) return true
        val compact = text.filterNot { it.isWhitespace() }
        if (compact.length >= 8 && compact.toSet().size <= 2 && compact.none { it.isDigit() }) return true
        return false
    }

    /**
     * Stable SHA-256 key over the device/OS build, SoC, app version and engine build. Any change
     * (OTA, app update, engine update) produces a new key and re-arms the automatic check. The raw
     * fingerprint is hashed so it is never persisted verbatim.
     */
    fun buildFingerprintKey(
        buildFingerprint: String,
        socModel: String,
        appVersionCode: Long,
        engineBuildId: String,
    ): String {
        val material = listOf(
            KEY_SCHEMA_VERSION,
            buildFingerprint.trim(),
            socModel.trim(),
            appVersionCode.toString(),
            engineBuildId.trim(),
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** `true` when no conclusive verdict has been recorded for [currentKey] yet. */
    fun shouldAutoRun(lastConclusiveKey: String?, currentKey: String): Boolean =
        currentKey.isNotBlank() && lastConclusiveKey != currentKey

    /**
     * `true` when an automatic background KAT must defer so it never contends with an active user
     * chat turn or an already busy/unloaded engine.
     */
    fun shouldDeferAutoRun(
        engineRunning: Boolean,
        modelLoaded: Boolean,
        engineBusy: Boolean,
        userGenerating: Boolean,
        sanityRunning: Boolean,
    ): Boolean = !engineRunning || !modelLoaded || engineBusy || userGenerating || sanityRunning

    /**
     * Only conclusive PASS/FAIL verdicts latch the per-session auto-run guard; transient transport
     * errors (`TIMEOUT`, `ENGINE_ERROR`) leave the guard unlatched so the check retries cleanly.
     */
    fun shouldLatchSessionAutoRun(result: SiliconSanityResult): Boolean = result.failure.isConclusive

    /**
     * Extracts a compact engine build ID (`<release_tag>@<commit[0:12]>`) from the bundled
     * `ENGINE_VERSION.json` asset. Returns `"unknown"` on malformed input.
     */
    fun parseEngineBuildId(engineVersionJson: String?): String = runCatching {
        val obj = JSONObject(engineVersionJson.orEmpty())
        val tag = obj.optString("engine_release_tag").trim()
        val commit = obj.optString("engine_commit").trim().take(12)
        when {
            tag.isNotEmpty() && commit.isNotEmpty() -> "$tag@$commit"
            tag.isNotEmpty() -> tag
            commit.isNotEmpty() -> commit
            else -> "unknown"
        }
    }.getOrDefault("unknown")

    fun readEngineBuildId(context: Context): String = runCatching {
        context.assets.open("ENGINE_VERSION.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.map { parseEngineBuildId(it) }.getOrDefault("unknown")

    /**
     * Runs the KAT through [generate] (which must return the model's plain reply text) and
     * classifies it. Exceptions map to [SanityFailure.ENGINE_ERROR]; exceeding [timeoutMs] maps to
     * [SanityFailure.TIMEOUT]. Coroutine cancellation is always propagated.
     */
    suspend fun run(
        fingerprintKey: String,
        generate: suspend () -> String?,
        clockMs: () -> Long = System::currentTimeMillis,
        monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        manual: Boolean = false,
    ): SiliconSanityResult {
        val start = monotonicMs()
        var timedOut = false
        val failure = try {
            val reply = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { Result.success(generate()) }
            if (reply == null) {
                timedOut = true
                SanityFailure.TIMEOUT
            } else {
                evaluate(reply.getOrNull())
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            SanityFailure.ENGINE_ERROR
        }
        val elapsed = (monotonicMs() - start).coerceAtLeast(0L)
        return SiliconSanityResult(
            failure = failure,
            latencyMs = if (timedOut) timeoutMs else elapsed,
            checkedAtEpochMs = clockMs(),
            fingerprintKey = fingerprintKey,
            manual = manual,
        )
    }

    /** Short user-facing banner shown ONLY when a conclusive check fails. */
    fun failureBanner(result: SiliconSanityResult, isArabic: Boolean): String? {
        if (result.passed || !result.failure.isConclusive) return null
        return if (isArabic) {
            "فشل الفحص الذاتي لشريحة المعالجة (${result.failure.wire}) — قد تكون الإجابات غير موثوقة على هذا الجهاز. افتح خيارات المطور ← نسخ التشخيص."
        } else {
            "Silicon self-check failed (${result.failure.wire}) — answers may be unreliable on this device. Open Developer Options → Copy Diagnostics."
        }
    }
}

/**
 * App-private (`MODE_PRIVATE`) persistence for the last silicon self-check verdict.
 */
class SiliconSanityStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val lastConclusiveKey: String?
        get() = prefs.getString(KEY_LAST_CONCLUSIVE, null)

    fun load(): SiliconSanityResult? {
        if (!prefs.contains(KEY_FAILURE)) return null
        return SiliconSanityResult(
            failure = SanityFailure.fromWire(prefs.getString(KEY_FAILURE, null)),
            latencyMs = prefs.getLong(KEY_LATENCY, 0L),
            checkedAtEpochMs = prefs.getLong(KEY_CHECKED_AT, 0L),
            fingerprintKey = prefs.getString(KEY_FINGERPRINT, "").orEmpty(),
            manual = prefs.getBoolean(KEY_MANUAL, false),
        )
    }

    fun save(result: SiliconSanityResult) {
        prefs.edit().apply {
            putString(KEY_FAILURE, result.failure.wire)
            putLong(KEY_LATENCY, result.latencyMs)
            putLong(KEY_CHECKED_AT, result.checkedAtEpochMs)
            putString(KEY_FINGERPRINT, result.fingerprintKey)
            putBoolean(KEY_MANUAL, result.manual)
            if (result.failure.isConclusive) putString(KEY_LAST_CONCLUSIVE, result.fingerprintKey)
        }.apply()
    }

    private companion object {
        const val PREFS_NAME = "harmony_silicon_sanity"
        const val KEY_LAST_CONCLUSIVE = "last_conclusive_key"
        const val KEY_FAILURE = "last_failure"
        const val KEY_LATENCY = "last_latency_ms"
        const val KEY_CHECKED_AT = "last_checked_at"
        const val KEY_FINGERPRINT = "last_fingerprint_key"
        const val KEY_MANUAL = "last_manual"
    }
}
