// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * First-time prominent disclosures and Play Store legal constants.
 *
 * Even though Harmony follows Android's minimum-permissions model (zero `CAMERA` and zero
 * `RECORD_AUDIO` permissions), each sensitive capability displays a clear one-time consent
 * dialog before its first use and can be reset anytime from Settings.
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
        disclosure = "Harmony prioritizes Android's on-device offline speech recognition packs and offline " +
            "text-to-speech so your voice stays private. If an offline speech pack is missing, Harmony helps " +
            "you download one and will never use system speech servers without your explicit consent " +
            "(and never in Temporary / Incognito chats). All AI replies run 100% locally.",
        positiveLabel = "Continue to Voice",
        negativeLabel = "Not now",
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
