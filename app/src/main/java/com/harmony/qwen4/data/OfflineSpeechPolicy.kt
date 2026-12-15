// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import android.speech.RecognizerIntent
import java.util.Locale

/**
 * Result of checking Android's on-device speech recognition pack availability for a target language.
 *
 * Uses zero `RECORD_AUDIO` permission: relies exclusively on Android's public API 31+ / 33+
 * on-device recognition availability & support queries.
 */
enum class OfflinePackState {
    /** Offline speech pack for the target language family is installed on-device. */
    INSTALLED,

    /** Offline speech pack is not installed yet, but Android reports it is downloadable on-device. */
    DOWNLOADABLE,

    /** Offline speech pack is already queued / downloading on-device. */
    DOWNLOADING,

    /**
     * Device is on API 31–32, has no on-device recognizer, timed out, errored, or does not list
     * an offline pack for the requested language family.
     */
    UNVERIFIABLE,
}

data class OfflinePackCheckResult(
    val state: OfflinePackState,
    val matchedLanguageTag: String?,
    val targetLanguageTag: String,
    val errorCode: Int? = null,
)

sealed interface VoiceLaunchDecision {
    /** Installed offline pack confirmed — launch RecognizerIntent with EXTRA_PREFER_OFFLINE = true. */
    data class LaunchOffline(val languageTag: String) : VoiceLaunchDecision

    /** User previously granted explicit opt-in system speech fallback (Normal chats ONLY). */
    data class LaunchSystemFallback(val languageTag: String) : VoiceLaunchDecision

    /** Normal chat with no installed offline pack and no prior system-server consent -> show 2-step gate. */
    data class PromptOfflinePackOrConsent(val packResult: OfflinePackCheckResult) : VoiceLaunchDecision

    /**
     * Temporary / Incognito chat hard-lock: NEVER route voice audio to system speech servers,
     * even if the user previously opted into system speech fallback for normal chats.
     */
    data class BlockedInIncognito(val packResult: OfflinePackCheckResult) : VoiceLaunchDecision
}

/**
 * Pure-JVM inspectable description of the RecognizerIntent parameters built for a voice launch.
 */
data class VoiceIntentSpec(
    val action: String,
    val languageModel: String,
    val languageTag: String,
    val preferOffline: Boolean,
    val prompt: String,
) {
    fun toIntent(): Intent = Intent(action).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, languageModel)
        putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
        putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
    }
}

/**
 * Pure-JVM inspectable description of an OEM Settings fallback target for managing offline speech packs.
 */
data class SettingsFallbackTarget(
    val action: String?,
    val packageName: String? = null,
    val className: String? = null,
) {
    fun toIntent(): Intent = Intent().apply {
        if (!action.isNullOrBlank()) {
            this.action = action
        }
        if (!packageName.isNullOrBlank() && !className.isNullOrBlank()) {
            component = ComponentName(packageName, className)
        }
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/**
 * Pure, JVM-testable offline-first Android speech recognition policy engine.
 *
 * Guarantees:
 * 1. Exact BCP-47 region-qualified tags (fixes bare `"ar"` failing Android 13–16 offline matching).
 * 2. Offline-first enforcement (`EXTRA_PREFER_OFFLINE = true`) whenever an on-device pack is installed.
 * 3. Hard Incognito lock: Temporary / Incognito chats NEVER fall back to system speech servers,
 *    overriding any prior normal-chat system-speech opt-in.
 * 4. Explicit opt-in consent required before launching system-server speech recognition in normal chats.
 */
object OfflineSpeechPolicy {
    const val DEFAULT_ENGLISH_TAG = "en-US"
    const val DEFAULT_ARABIC_TAG = "ar-SA"
    const val GOOGLE_VOICE_SEARCH_PACKAGE = "com.google.android.googlequicksearchbox"
    const val GOOGLE_VOICE_SEARCH_SETTINGS_CLASS =
        "com.google.android.apps.gsa.settingsui.VoiceSearchPreferences"
    const val ACTION_TTS_SETTINGS = "com.android.settings.TTS_SETTINGS"

    fun normalizeBcp47(rawTag: String): String {
        val cleaned = rawTag.trim().replace('_', '-')
        if (cleaned.isEmpty() || cleaned.equals("und", ignoreCase = true)) return ""
        val parts = cleaned.split('-').filter { it.isNotBlank() }
        if (parts.isEmpty()) return ""
        return parts.mapIndexed { idx, part ->
            when {
                idx == 0 -> part.lowercase(Locale.ROOT)
                part.length == 2 && part.all { it.isLetter() } -> part.uppercase(Locale.ROOT)
                part.length == 4 && part.all { it.isLetter() } ->
                    part.lowercase(Locale.ROOT).replaceFirstChar { it.uppercase(Locale.ROOT) }
                else -> part
            }
        }.joinToString("-")
    }

    fun primaryLanguageSubtag(tag: String): String =
        normalizeBcp47(tag).substringBefore('-').lowercase(Locale.ROOT)

    /**
     * Resolves a region-qualified BCP-47 language tag suitable for Android 13–16
     * `checkRecognitionSupport`, `triggerModelDownload`, and `RecognizerIntent`.
     * Never returns bare `"ar"` or bare `"en"`.
     */
    fun resolveTargetLanguageTag(
        isArabicUi: Boolean,
        deviceLocaleTag: String = Locale.getDefault().toLanguageTag(),
    ): String {
        val normalizedDevice = normalizeBcp47(deviceLocaleTag)
        val devicePrimary = primaryLanguageSubtag(normalizedDevice)
        val deviceHasSubtag = normalizedDevice.contains('-')

        if (isArabicUi) {
            return if (devicePrimary == "ar" && deviceHasSubtag) {
                normalizedDevice
            } else {
                DEFAULT_ARABIC_TAG
            }
        }

        if (normalizedDevice.isBlank()) return DEFAULT_ENGLISH_TAG
        if (devicePrimary == "en") {
            return if (deviceHasSubtag) normalizedDevice else DEFAULT_ENGLISH_TAG
        }
        if (devicePrimary == "ar") {
            // User explicitly selected English UI on an Arabic-locale device -> default to en-US
            return DEFAULT_ENGLISH_TAG
        }
        return if (deviceHasSubtag) normalizedDevice else DEFAULT_ENGLISH_TAG
    }

    /**
     * Matches an available BCP-47 language list from `RecognitionSupport` against [primaryLang]
     * (`"ar"`, `"en"`, etc.), returning the exact tag string reported by Android's speech service.
     *
     * Priority:
     * 1. Exact case-insensitive match with [preferredTag] (e.g., `"ar-SA"` or `"en-GB"`).
     * 2. Region-qualified canonical default for that family (`"ar-SA"` / `"en-US"`).
     * 3. First region-qualified tag in that language family (e.g., `"ar-EG"` over bare `"ar"`).
     * 4. First matching tag in that language family.
     */
    fun findMatchingLanguageTag(
        primaryLang: String,
        availableTags: List<String>,
        preferredTag: String? = null,
    ): String? {
        val normalizedPrimary = primaryLanguageSubtag(primaryLang)
        if (normalizedPrimary.isBlank() || availableTags.isEmpty()) return null

        val matches = availableTags.filter { candidate ->
            val trimmed = candidate.trim()
            trimmed.isNotEmpty() && primaryLanguageSubtag(trimmed) == normalizedPrimary
        }
        if (matches.isEmpty()) return null

        val normalizedPreferred = preferredTag?.let(::normalizeBcp47).orEmpty()
        if (normalizedPreferred.isNotEmpty()) {
            matches.firstOrNull { normalizeBcp47(it).equals(normalizedPreferred, ignoreCase = true) }
                ?.let { return it.trim() }
        }

        val canonicalDefault = when (normalizedPrimary) {
            "ar" -> DEFAULT_ARABIC_TAG
            "en" -> DEFAULT_ENGLISH_TAG
            else -> null
        }
        if (canonicalDefault != null) {
            matches.firstOrNull { normalizeBcp47(it).equals(canonicalDefault, ignoreCase = true) }
                ?.let { return it.trim() }
        }

        matches.firstOrNull { normalizeBcp47(it).contains('-') }
            ?.let { return it.trim() }

        return matches.first().trim()
    }

    /**
     * Classifies Android `RecognitionSupport` language lists into a deterministic [OfflinePackCheckResult].
     */
    fun classifySupportLists(
        targetLanguageTag: String,
        installedLanguages: List<String>,
        pendingLanguages: List<String>,
        supportedLanguages: List<String>,
    ): OfflinePackCheckResult {
        val normalizedTarget = normalizeBcp47(targetLanguageTag).ifBlank { DEFAULT_ENGLISH_TAG }
        val primaryLang = primaryLanguageSubtag(normalizedTarget)

        findMatchingLanguageTag(primaryLang, installedLanguages, normalizedTarget)?.let { matched ->
            return OfflinePackCheckResult(
                state = OfflinePackState.INSTALLED,
                matchedLanguageTag = matched,
                targetLanguageTag = matched,
            )
        }

        findMatchingLanguageTag(primaryLang, pendingLanguages, normalizedTarget)?.let { matched ->
            return OfflinePackCheckResult(
                state = OfflinePackState.DOWNLOADING,
                matchedLanguageTag = matched,
                targetLanguageTag = matched,
            )
        }

        findMatchingLanguageTag(primaryLang, supportedLanguages, normalizedTarget)?.let { matched ->
            return OfflinePackCheckResult(
                state = OfflinePackState.DOWNLOADABLE,
                matchedLanguageTag = matched,
                targetLanguageTag = matched,
            )
        }

        return OfflinePackCheckResult(
            state = OfflinePackState.UNVERIFIABLE,
            matchedLanguageTag = null,
            targetLanguageTag = normalizedTarget,
        )
    }

    /**
     * Core offline-first privacy state machine.
     *
     * Rules:
     * - `INSTALLED` -> `LaunchOffline(matchedTag)` in BOTH Normal and Incognito chats.
     * - Non-`INSTALLED` + `isIncognito == true` -> `BlockedInIncognito` (HARD LOCK — overrides consent!).
     * - Non-`INSTALLED` + Normal + `voiceOnlineFallbackConsented == true` -> `LaunchSystemFallback`.
     * - Non-`INSTALLED` + Normal + `voiceOnlineFallbackConsented == false` -> `PromptOfflinePackOrConsent`.
     */
    fun resolveVoiceLaunchDecision(
        packResult: OfflinePackCheckResult,
        isIncognito: Boolean,
        voiceOnlineFallbackConsented: Boolean,
    ): VoiceLaunchDecision {
        if (packResult.state == OfflinePackState.INSTALLED) {
            val resolvedTag = packResult.matchedLanguageTag?.takeIf { it.isNotBlank() }
                ?: packResult.targetLanguageTag
            return VoiceLaunchDecision.LaunchOffline(resolvedTag)
        }
        if (isIncognito) {
            return VoiceLaunchDecision.BlockedInIncognito(packResult)
        }
        if (voiceOnlineFallbackConsented) {
            return VoiceLaunchDecision.LaunchSystemFallback(packResult.targetLanguageTag)
        }
        return VoiceLaunchDecision.PromptOfflinePackOrConsent(packResult)
    }

    fun buildVoiceIntentSpec(
        languageTag: String,
        prompt: String,
        preferOffline: Boolean,
    ): VoiceIntentSpec = VoiceIntentSpec(
        action = RecognizerIntent.ACTION_RECOGNIZE_SPEECH,
        languageModel = RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
        languageTag = normalizeBcp47(languageTag).ifBlank { DEFAULT_ENGLISH_TAG },
        preferOffline = preferOffline,
        prompt = prompt,
    )

    fun buildRecognizerIntent(
        languageTag: String,
        prompt: String,
        preferOffline: Boolean,
    ): Intent = buildVoiceIntentSpec(
        languageTag = languageTag,
        prompt = prompt,
        preferOffline = preferOffline,
    ).toIntent()

    fun buildModelCheckIntent(languageTag: String): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        val tag = normalizeBcp47(languageTag).ifBlank { DEFAULT_ENGLISH_TAG }
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
    }

    /**
     * Ordered OEM fallback cascade for opening Android's offline speech pack management screen.
     */
    fun settingsFallbackCascade(): List<SettingsFallbackTarget> = listOf(
        SettingsFallbackTarget(action = Settings.ACTION_VOICE_INPUT_SETTINGS),
        SettingsFallbackTarget(
            action = null,
            packageName = GOOGLE_VOICE_SEARCH_PACKAGE,
            className = GOOGLE_VOICE_SEARCH_SETTINGS_CLASS,
        ),
        SettingsFallbackTarget(action = ACTION_TTS_SETTINGS),
        SettingsFallbackTarget(action = Settings.ACTION_LOCALE_SETTINGS),
        SettingsFallbackTarget(action = Settings.ACTION_SETTINGS),
    )

    /**
     * Returns true when a `RecognizerIntent` failure result code indicates an offline-pack /
     * speech-service error (as opposed to normal success or user back-press cancellation).
     */
    fun isOfflinePackErrorResultCode(resultCode: Int): Boolean = when (resultCode) {
        RecognizerIntent.RESULT_NETWORK_ERROR,
        RecognizerIntent.RESULT_CLIENT_ERROR,
        RecognizerIntent.RESULT_NO_MATCH,
        RecognizerIntent.RESULT_SERVER_ERROR,
        RecognizerIntent.RESULT_AUDIO_ERROR,
        -> true
        else -> false
    }
}
