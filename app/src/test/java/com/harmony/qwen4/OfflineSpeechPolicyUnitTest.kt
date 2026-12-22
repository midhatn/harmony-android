// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.app.Activity
import android.provider.Settings
import android.speech.RecognizerIntent
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.OfflinePackCheckResult
import com.harmony.qwen4.data.OfflinePackState
import com.harmony.qwen4.data.OfflineSpeechPolicy
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.VoiceLaunchDecision
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.VoicePrivacyStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class OfflineSpeechPolicyUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    @Test
    fun bcp47NormalizationAndTargetResolutionFixesBareArabicAndEnglishTags() {
        assertEquals("ar-SA", OfflineSpeechPolicy.normalizeBcp47("ar_sa"))
        assertEquals("en-GB", OfflineSpeechPolicy.normalizeBcp47("EN_gb"))
        assertEquals("zh-Hans-CN", OfflineSpeechPolicy.normalizeBcp47("zh_HANS_cn"))
        assertEquals("", OfflineSpeechPolicy.normalizeBcp47("und"))

        assertEquals("ar-SA", OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = true, deviceLocaleTag = "en-US"))
        assertEquals("ar-SA", OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = true, deviceLocaleTag = "ar"))
        assertEquals("ar-EG", OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = true, deviceLocaleTag = "ar_eg"))
        assertEquals("ar-AE", OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = true, deviceLocaleTag = "ar-AE"))

        assertEquals("en-US", OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = false, deviceLocaleTag = "en"))
        assertEquals("en-GB", OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = false, deviceLocaleTag = "en-GB"))
        assertEquals("en-US", OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = false, deviceLocaleTag = "ar-SA"))
        assertEquals("fr-FR", OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = false, deviceLocaleTag = "fr-FR"))
        assertEquals("en-US", OfflineSpeechPolicy.resolveTargetLanguageTag(isArabicUi = false, deviceLocaleTag = ""))
    }

    @Test
    fun findMatchingLanguageTagMatchesFamilyPrefersDeviceLocaleAndReturnsExactProviderTag() {
        assertEquals(
            "ar-EG",
            OfflineSpeechPolicy.findMatchingLanguageTag(
                primaryLang = "ar",
                availableTags = listOf("en-US", "ar-EG", "ar-SA"),
                preferredTag = "ar-EG",
            ),
        )
        assertEquals(
            "ar-SA",
            OfflineSpeechPolicy.findMatchingLanguageTag(
                primaryLang = "ar",
                availableTags = listOf("en-US", "ar-EG", "ar-SA"),
                preferredTag = "ar-KW",
            ),
        )
        assertEquals(
            "ar-EG",
            OfflineSpeechPolicy.findMatchingLanguageTag(
                primaryLang = "ar",
                availableTags = listOf("en-US", "ar-EG"),
                preferredTag = "ar-SA",
            ),
        )
        assertEquals(
            "ar-EG",
            OfflineSpeechPolicy.findMatchingLanguageTag(
                primaryLang = "ar",
                availableTags = listOf("ar", "ar-EG"),
                preferredTag = "ar-SA",
            ),
        )
        assertEquals(
            "en-GB",
            OfflineSpeechPolicy.findMatchingLanguageTag(
                primaryLang = "en",
                availableTags = listOf("fr-FR", "en-GB"),
                preferredTag = "en-US",
            ),
        )
        assertNull(
            OfflineSpeechPolicy.findMatchingLanguageTag(
                primaryLang = "ja",
                availableTags = listOf("en-US", "ar-SA"),
                preferredTag = "ja-JP",
            ),
        )
    }

    @Test
    fun classifySupportListsPrioritizesInstalledThenDownloadingThenDownloadableThenUnverifiable() {
        val installed = OfflineSpeechPolicy.classifySupportLists(
            targetLanguageTag = "ar-SA",
            installedLanguages = listOf("en-US", "ar-EG"),
            pendingLanguages = listOf("ar-SA"),
            supportedLanguages = listOf("ar-SA", "ar-EG"),
        )
        assertEquals(OfflinePackState.INSTALLED, installed.state)
        assertEquals("ar-EG", installed.matchedLanguageTag)
        assertEquals("ar-EG", installed.targetLanguageTag)

        val downloading = OfflineSpeechPolicy.classifySupportLists(
            targetLanguageTag = "ar-SA",
            installedLanguages = listOf("en-US"),
            pendingLanguages = listOf("ar-SA"),
            supportedLanguages = listOf("ar-SA", "ar-EG"),
        )
        assertEquals(OfflinePackState.DOWNLOADING, downloading.state)
        assertEquals("ar-SA", downloading.matchedLanguageTag)

        val downloadable = OfflineSpeechPolicy.classifySupportLists(
            targetLanguageTag = "ar-SA",
            installedLanguages = listOf("en-US"),
            pendingLanguages = emptyList(),
            supportedLanguages = listOf("ar-SA", "fr-FR"),
        )
        assertEquals(OfflinePackState.DOWNLOADABLE, downloadable.state)
        assertEquals("ar-SA", downloadable.matchedLanguageTag)

        val unverifiable = OfflineSpeechPolicy.classifySupportLists(
            targetLanguageTag = "ar-SA",
            installedLanguages = listOf("en-US"),
            pendingLanguages = emptyList(),
            supportedLanguages = listOf("en-US", "de-DE"),
        )
        assertEquals(OfflinePackState.UNVERIFIABLE, unverifiable.state)
        assertNull(unverifiable.matchedLanguageTag)
        assertEquals("ar-SA", unverifiable.targetLanguageTag)
    }

    @Test
    fun decisionMatrixCoversNormalAndIncognitoHardLockForAllFourPackStates() {
        val installed = OfflinePackCheckResult(OfflinePackState.INSTALLED, "ar-SA", "ar-SA")
        for (incognito in listOf(false, true)) {
            for (consented in listOf(false, true)) {
                val decision = OfflineSpeechPolicy.resolveVoiceLaunchDecision(
                    packResult = installed,
                    isIncognito = incognito,
                    voiceOnlineFallbackConsented = consented,
                )
                assertEquals(
                    "INSTALLED must always launch offline (incognito=$incognito, consented=$consented)",
                    VoiceLaunchDecision.LaunchOffline("ar-SA"),
                    decision,
                )
            }
        }

        val missingStates = listOf(
            OfflinePackCheckResult(OfflinePackState.DOWNLOADABLE, "ar-SA", "ar-SA"),
            OfflinePackCheckResult(OfflinePackState.DOWNLOADING, "ar-SA", "ar-SA"),
            OfflinePackCheckResult(OfflinePackState.UNVERIFIABLE, null, "ar-SA"),
        )

        for (pack in missingStates) {
            // Normal + no consent -> 2-step offline pack / explicit consent prompt
            assertEquals(
                VoiceLaunchDecision.PromptOfflinePackOrConsent(pack),
                OfflineSpeechPolicy.resolveVoiceLaunchDecision(
                    packResult = pack,
                    isIncognito = false,
                    voiceOnlineFallbackConsented = false,
                ),
            )
            // Normal + explicit prior consent -> system speech fallback
            assertEquals(
                VoiceLaunchDecision.LaunchSystemFallback("ar-SA"),
                OfflineSpeechPolicy.resolveVoiceLaunchDecision(
                    packResult = pack,
                    isIncognito = false,
                    voiceOnlineFallbackConsented = true,
                ),
            )
            // Incognito + no consent -> HARD LOCK
            assertEquals(
                VoiceLaunchDecision.BlockedInIncognito(pack),
                OfflineSpeechPolicy.resolveVoiceLaunchDecision(
                    packResult = pack,
                    isIncognito = true,
                    voiceOnlineFallbackConsented = false,
                ),
            )
            // Incognito + PRIOR CONSENT -> HARD LOCK MUST OVERRIDE PRIOR CONSENT!
            assertEquals(
                "Incognito MUST hard-lock offline even when voiceOnlineFallbackConsented=true for ${pack.state}",
                VoiceLaunchDecision.BlockedInIncognito(pack),
                OfflineSpeechPolicy.resolveVoiceLaunchDecision(
                    packResult = pack,
                    isIncognito = true,
                    voiceOnlineFallbackConsented = true,
                ),
            )
        }
    }

    @Test
    fun voiceIntentSpecSetsExtraPreferOfflineAndRegionQualifiedLanguageTag() {
        val offlineSpec = OfflineSpeechPolicy.buildVoiceIntentSpec(
            languageTag = "ar_sa",
            prompt = "Listening…",
            preferOffline = true,
        )
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, offlineSpec.action)
        assertEquals(RecognizerIntent.LANGUAGE_MODEL_FREE_FORM, offlineSpec.languageModel)
        assertEquals("ar-SA", offlineSpec.languageTag)
        assertTrue(offlineSpec.preferOffline)
        assertEquals("Listening…", offlineSpec.prompt)

        val fallbackSpec = OfflineSpeechPolicy.buildVoiceIntentSpec(
            languageTag = "en_gb",
            prompt = "Listening…",
            preferOffline = false,
        )
        assertEquals("en-GB", fallbackSpec.languageTag)
        assertFalse(fallbackSpec.preferOffline)
    }

    @Test
    fun settingsFallbackCascadeFollowsOemResilientOrder() {
        val cascade = OfflineSpeechPolicy.settingsFallbackCascade()
        assertEquals(5, cascade.size)
        assertEquals(Settings.ACTION_VOICE_INPUT_SETTINGS, cascade[0].action)
        assertEquals(OfflineSpeechPolicy.GOOGLE_VOICE_SEARCH_PACKAGE, cascade[1].packageName)
        assertEquals(OfflineSpeechPolicy.GOOGLE_VOICE_SEARCH_SETTINGS_CLASS, cascade[1].className)
        assertEquals(OfflineSpeechPolicy.ACTION_TTS_SETTINGS, cascade[2].action)
        assertEquals(Settings.ACTION_LOCALE_SETTINGS, cascade[3].action)
        assertEquals(Settings.ACTION_SETTINGS, cascade[4].action)
    }

    @Test
    fun offlinePackErrorResultCodesExcludeOkAndCanceled() {
        assertTrue(OfflineSpeechPolicy.isOfflinePackErrorResultCode(RecognizerIntent.RESULT_NETWORK_ERROR))
        assertTrue(OfflineSpeechPolicy.isOfflinePackErrorResultCode(RecognizerIntent.RESULT_CLIENT_ERROR))
        assertTrue(OfflineSpeechPolicy.isOfflinePackErrorResultCode(RecognizerIntent.RESULT_NO_MATCH))
        assertTrue(OfflineSpeechPolicy.isOfflinePackErrorResultCode(RecognizerIntent.RESULT_SERVER_ERROR))
        assertTrue(OfflineSpeechPolicy.isOfflinePackErrorResultCode(RecognizerIntent.RESULT_AUDIO_ERROR))
        assertFalse(OfflineSpeechPolicy.isOfflinePackErrorResultCode(Activity.RESULT_OK))
        assertFalse(OfflineSpeechPolicy.isOfflinePackErrorResultCode(Activity.RESULT_CANCELED))
    }

    @Test
    fun preferencesDefaultAndResetClearVoiceOnlineFallbackConsent() {
        assertFalse(HarmonyPreferences.DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT)
        assertTrue(FeatureConsentType.VOICE.disclosure.contains("offline", ignoreCase = true))
        assertTrue(FeatureConsentType.VOICE.disclosure.contains("speech recognition", ignoreCase = true))

        val prefsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/HarmonyPreferences.kt").readText()
        assertTrue(prefsSrc.contains("KEY_VOICE_ONLINE_FALLBACK_CONSENT"))
        val resetBlock = prefsSrc.substringAfter("fun resetFeatureConsents()").substringBefore("fun ensureApiKeyForLan()")
        assertTrue(
            "HarmonyPreferences.resetFeatureConsents() must reset KEY_VOICE_ONLINE_FALLBACK_CONSENT",
            resetBlock.contains("KEY_VOICE_ONLINE_FALLBACK_CONSENT"),
        )

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val vmResetBlock = vmSrc.substringAfter("fun resetFeatureConsents()").substringBefore("fun setThemeMode(")
        assertTrue(
            "HarmonyViewModel.resetFeatureConsents() must reset voiceOnlineFallbackConsented",
            vmResetBlock.contains("voiceOnlineFallbackConsented = HarmonyPreferences.DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT"),
        )
    }

    @Test
    fun bilingualVoicePrivacyStringsAreCompleteInEnglishAndArabic() {
        val fields = VoicePrivacyStrings::class.java.declaredFields.filter { it.type == String::class.java }
        assertTrue("Expected comprehensive VoicePrivacyStrings catalog (>= 20 fields)", fields.size >= 20)
        for (field in fields) {
            field.isAccessible = true
            val en = field.get(EnglishStrings.voicePrivacy) as String
            val ar = field.get(ArabicStrings.voicePrivacy) as String
            assertTrue("English voicePrivacy.${field.name} must not be blank", en.isNotBlank())
            assertTrue("Arabic voicePrivacy.${field.name} must not be blank", ar.isNotBlank())
            assertNotEquals("Arabic voicePrivacy.${field.name} must be translated", en, ar)
            assertTrue(
                "Arabic voicePrivacy.${field.name} should contain Arabic script",
                OfflineTtsController.containsArabicScript(ar),
            )
        }
    }

    @Test
    fun manifestDeclaresSpeechQueriesAndZeroRecordAudioOrForbiddenPermissions() {
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"

        val forbidden = setOf(
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.CAMERA",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.REQUEST_INSTALL_PACKAGES",
        )
        val perms = doc.getElementsByTagName("uses-permission")
        for (i in 0 until perms.length) {
            val name = (perms.item(i) as Element).getAttributeNS(androidNs, "name")
            assertFalse("Forbidden permission declared: $name", name in forbidden)
        }

        val queriesNodes = doc.getElementsByTagName("queries")
        assertTrue("AndroidManifest.xml must declare <queries> for API 30+ speech visibility", queriesNodes.length >= 1)
        val queriedActions = mutableSetOf<String>()
        for (i in 0 until queriesNodes.length) {
            val qElem = queriesNodes.item(i) as Element
            val actions = qElem.getElementsByTagName("action")
            for (j in 0 until actions.length) {
                queriedActions += (actions.item(j) as Element).getAttributeNS(androidNs, "name")
            }
        }
        assertTrue(
            "<queries> must include android.speech.RecognitionService",
            "android.speech.RecognitionService" in queriedActions,
        )
        assertTrue(
            "<queries> must include android.speech.action.RECOGNIZE_SPEECH",
            "android.speech.action.RECOGNIZE_SPEECH" in queriedActions,
        )
    }

    @Test
    fun uiScreensWireOfflineSpeechGateWithoutBareArabicIntent() {
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        val liveSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()

        assertTrue(chatSrc.contains("rememberOfflineSpeechGate"))
        assertTrue(chatSrc.contains("OfflineSpeechGateDialogs"))
        assertTrue(chatSrc.contains("OfflineSpeechPolicy.buildRecognizerIntent"))
        assertFalse("ChatScreen must not hardcode bare \"ar\" EXTRA_LANGUAGE", chatSrc.contains("putExtra(RecognizerIntent.EXTRA_LANGUAGE, \"ar\")"))

        assertTrue(liveSrc.contains("rememberOfflineSpeechGate"))
        assertTrue(liveSrc.contains("OfflineSpeechGateDialogs"))
        assertTrue(liveSrc.contains("OfflineSpeechPolicy.buildRecognizerIntent"))
        assertFalse("LiveVoiceScreen must not hardcode bare \"ar\" EXTRA_LANGUAGE", liveSrc.contains("putExtra(RecognizerIntent.EXTRA_LANGUAGE, \"ar\")"))

        assertTrue(settingsSrc.contains("setVoiceOnlineFallbackConsented"))
        assertTrue(settingsSrc.contains("OfflineSpeechController.openOfflineSpeechSettings"))
    }
}
