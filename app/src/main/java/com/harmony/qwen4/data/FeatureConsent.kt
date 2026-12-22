// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * First-time prominent disclosures and Play Store legal constants.
 *
 * Harmony follows Android's minimum-permissions model (zero `CAMERA` and zero
 * `FOREGROUND_SERVICE_MICROPHONE` permissions). Optional foreground-only Full-Duplex Barge-In
 * microphone access (`RECORD_AUDIO`) displays a clear prominent disclosure before requesting
 * runtime permission and degrades seamlessly to zero-permission `RecognizerIntent` if declined.
 */
enum class FeatureConsentType(
    val title: String,
    val disclosure: String,
    val positiveLabel: String,
    val negativeLabel: String,
) {
    CAMERA(
        title = "Use Camera with Harmony",
        disclosure = "Harmony opens your phone's Camera app to capture a photo. " +
            "Photos are processed privately on your device and saved only in app storage — " +
            "never uploaded to any server. Harmony does not request background camera access.",
        positiveLabel = "Continue to Camera",
        negativeLabel = "Not now",
    ),
    VOICE(
        title = "Use Voice with Harmony",
        disclosure = "Harmony prioritizes 100% on-device offline speech recognition and offline " +
            "text-to-speech so your voice never leaves this phone. In Live Voice, optional foreground-only " +
            "microphone access enables real-time Full-Duplex Barge-In with hardware echo cancellation " +
            "(released immediately when you leave or hang up). If declined, Harmony uses zero-permission " +
            "offline-first speech recognition and never uses non-offline system speech without explicit " +
            "consent (blocked in Temporary / Incognito chats). All AI replies run 100% locally.",
        positiveLabel = "Continue to Voice",
        negativeLabel = "Not now",
    ),
    FULL_DUPLEX_MIC(
        title = "Enable On-Device Full-Duplex Microphone?",
        disclosure = "100% on-device — your voice never leaves this phone. Harmony uses your microphone " +
            "strictly while Harmony Live is open in the foreground for real-time speech recognition and " +
            "instant barge-in interruption, with zero background recording and zero cloud audio uploads. " +
            "The microphone is released immediately when you leave the screen or tap End. " +
            "If you choose Not now, Live Voice still works using zero-permission tap-to-talk dictation.",
        positiveLabel = "Allow On-Device Mic",
        negativeLabel = "Use Tap-to-Talk Instead",
    ),
    WEB_RESEARCH(
        title = "Enable Optional Web Research?",
        disclosure = "Harmony is offline by default. When you enable Web Search, Deep Research, or Read Link, " +
            "only your search query or link URL is sent over HTTPS to public search providers " +
            "(DuckDuckGo, Wikipedia, or your custom endpoint) and fetched webpages. " +
            "Your chat history and AI model remain 100% on your device.",
        positiveLabel = "Allow Web Research",
        negativeLabel = "Stay Offline",
    );
}

object FeatureConsent {
    const val PRIVACY_POLICY_URL =
        "https://github.com/midhatn/harmony-android/blob/main/play-store/PRIVACY_POLICY.md"

    const val INDEPENDENT_APP_DISCLAIMER =
        "Harmony is an independent open-source app and is not affiliated with or endorsed by " +
            "Alibaba Cloud, Qwen, Qualcomm, or Hugging Face."
}
