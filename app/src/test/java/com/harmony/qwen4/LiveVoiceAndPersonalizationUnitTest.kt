// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.FollowUpSuggester
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.Personalization
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.data.SlashCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LiveVoiceAndPersonalizationUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. SentenceSpeechQueue Streaming TTS Splits & Flush ----

    @Test
    fun sentenceSpeechQueueSplitsStreamingDeltasAtSentenceBoundariesAndCleansMarkdown() {
        val q = SentenceSpeechQueue()
        assertEquals(emptyList<String>(), q.pushDelta("Hello **world**"))
        assertEquals(listOf("Hello world."), q.pushDelta(". How are "))
        assertEquals(listOf("How are you?"), q.pushDelta("you? Great"))
        assertEquals(listOf("Great news!"), q.pushDelta(" news!\nSecond line"))
        assertEquals("Second line", q.flush())
        assertEquals("", q.flush())
    }

    @Test
    fun sentenceSpeechQueueSplitsLongRunOnClausesAtCommaOrSemicolon() {
        val q = SentenceSpeechQueue(clauseSplitThreshold = 80)
        val longClause = "This is a fairly long spoken explanation that keeps going without a period yet, and then continues cleanly"
        val emitted = q.pushDelta(longClause)
        assertEquals(1, emitted.size)
        assertTrue(emitted[0].endsWith(","))
        val tail = q.flush()
        assertEquals("and then continues cleanly", tail)
    }

    @Test
    fun sentenceSpeechQueueHandlesNewlinesAndResetCleanly() {
        val q = SentenceSpeechQueue()
        val out = q.pushDelta("First line\nSecond line\nTail")
        assertEquals(listOf("First line", "Second line"), out)
        q.reset()
        assertEquals("", q.flush())
    }

    // ---- 2. ResponseStyle & Personalization System Directive Composition ----

    @Test
    fun responseStyleParsesNamesCaseInsensitivelyAndDefaultsToNatural() {
        assertEquals(ResponseStyle.NATURAL, ResponseStyle.fromName("unknown"))
        assertEquals(ResponseStyle.NATURAL, ResponseStyle.fromName(""))
        assertEquals(ResponseStyle.CONCISE, ResponseStyle.fromName("concise"))
        assertEquals(ResponseStyle.DETAILED, ResponseStyle.fromName("DETAILED"))
        assertEquals(ResponseStyle.TEACHER, ResponseStyle.fromName("Teacher"))
        assertEquals(ResponseStyle.CODER, ResponseStyle.fromName("coder"))
        assertEquals("", ResponseStyle.NATURAL.systemDirective)
        assertEquals(5, ResponseStyle.entries.size)
    }

    @Test
    fun composeSystemDirectiveIsZeroOverheadWhenAllDefaults() {
        val composed = Personalization.composeSystemDirective(
            style = ResponseStyle.NATURAL,
            customInstructions = "   ",
            rsiDirective = "",
            compactedSummary = "",
            voiceMode = false,
        )
        assertEquals("", composed)
    }

    @Test
    fun composeSystemDirectiveOrdersVoiceStyleCustomRsiAndCompactionDeterministically() {
        val composed = Personalization.composeSystemDirective(
            style = ResponseStyle.CONCISE,
            customInstructions = "Reply in Arabic when I write in Arabic.",
            rsiDirective = "Verify math steps.",
            compactedSummary = "- User asked about SM8850.",
            voiceMode = true,
        )
        val idxVoice = composed.indexOf(Personalization.VOICE_MODE_DIRECTIVE)
        val idxStyle = composed.indexOf(ResponseStyle.CONCISE.systemDirective)
        val idxCustom = composed.indexOf("Reply in Arabic when I write in Arabic.")
        val idxRsi = composed.indexOf("Verify math steps.")
        val idxComp = composed.indexOf("User asked about SM8850.")
        assertTrue(idxVoice >= 0)
        assertTrue(idxVoice < idxStyle)
        assertTrue(idxStyle < idxCustom)
        assertTrue(idxCustom < idxRsi)
        assertTrue(idxRsi < idxComp)
    }

    // ---- 3. Composer "/" Slash Actions ----

    @Test
    fun slashCommandMatchingFiltersCleanlyAndIgnoresNormalTextOrArgs() {
        assertEquals(SlashCommand.entries.toList(), SlashCommand.matching("/"))
        assertEquals(listOf(SlashCommand.LIVE), SlashCommand.matching("/li"))
        assertEquals(listOf(SlashCommand.SNAP), SlashCommand.matching("/SNAP"))
        assertEquals(listOf(SlashCommand.COMPACT), SlashCommand.matching("/comp"))
        assertEquals(listOf(SlashCommand.WEBSITE), SlashCommand.matching("/web"))
        assertEquals(listOf(SlashCommand.TRANSLATE), SlashCommand.matching("/tr"))
        assertEquals(listOf(SlashCommand.NEW), SlashCommand.matching("/n"))
        assertEquals(emptyList<SlashCommand>(), SlashCommand.matching("/live now"))
        assertEquals(emptyList<SlashCommand>(), SlashCommand.matching("/live\nmore"))
        assertEquals(emptyList<SlashCommand>(), SlashCommand.matching("hello /live"))
        assertEquals(emptyList<SlashCommand>(), SlashCommand.matching("/nonexistent"))
    }

    // ---- 4. Zero-Cost Smart Follow-Up Suggester ----

    @Test
    fun followUpSuggesterPrioritizesPhotoWebArtifactCodeAndLongProse() {
        assertEquals(
            listOf("Translate any text", "Tell me more"),
            FollowUpSuggester.suggest("This sign says Main Street.", previousUserHadMedia = true),
        )
        assertEquals(
            listOf("Improve the design", "Add dark mode"),
            FollowUpSuggester.suggest("```html\n<h1>Hi</h1>\n```", previousUserHadMedia = false, hasWebArtifact = true),
        )
        assertEquals(
            listOf("Explain this code", "Add error handling"),
            FollowUpSuggester.suggest("```kotlin\nfun f() = 1\n```", previousUserHadMedia = false, hasWebArtifact = false),
        )
        assertEquals(
            listOf("Make it shorter", "Explain simpler"),
            FollowUpSuggester.suggest("A".repeat(650), previousUserHadMedia = false, hasWebArtifact = false),
        )
        assertEquals(emptyList<String>(), FollowUpSuggester.suggest("Short crisp reply."))
        assertEquals(emptyList<String>(), FollowUpSuggester.suggest("   "))
    }

    // ---- 5. Speech Rate & Custom Instructions Clamping ----

    @Test
    fun preferencesClampSpeechRateCyclePresetsAndBoundCustomInstructions() {
        assertEquals(1.0f, HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE, 0.001f)
        assertEquals(0.85f, HarmonyPreferences.clampSpeechRate(0.2f), 0.001f)
        assertEquals(1.5f, HarmonyPreferences.clampSpeechRate(3.0f), 0.001f)
        assertEquals(1.0f, HarmonyPreferences.clampSpeechRate(Float.NaN), 0.001f)
        assertEquals(1.25f, HarmonyPreferences.nextSpeechRate(1.0f), 0.001f)
        assertEquals(1.5f, HarmonyPreferences.nextSpeechRate(1.25f), 0.001f)
        assertEquals(0.85f, HarmonyPreferences.nextSpeechRate(1.5f), 0.001f)
        assertEquals(1.0f, HarmonyPreferences.nextSpeechRate(0.85f), 0.001f)
        assertEquals("1.0×", HarmonyPreferences.formatSpeechRate(1.0f))
        assertEquals("1.25×", HarmonyPreferences.formatSpeechRate(1.25f))

        val huge = "x".repeat(2500)
        assertEquals(1500, HarmonyPreferences.clampCustomInstructions(huge).length)
        assertEquals("Keep it short", HarmonyPreferences.clampCustomInstructions("  Keep it short  "))
    }

    // ---- 6. Play Permissions Gate (NO FOREGROUND_SERVICE_MICROPHONE, NO CAMERA) ----

    @Test
    fun liveVoiceUsesRecognizerIntentAndDeclaresZeroAudioOrCameraPermissions() {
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

        val liveSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        assertTrue(liveSrc.contains("RecognizerIntent.ACTION_RECOGNIZE_SPEECH"))
        assertTrue(liveSrc.contains("ActivityResultContracts.TakePicture()"))
        assertTrue(liveSrc.contains("Lifecycle.Event.ON_STOP"))
        assertTrue(liveSrc.contains("stopFullDuplexLiveVoice()"))
        assertFalse(liveSrc.contains("FOREGROUND_SERVICE_MICROPHONE"))
    }

    @Test
    fun sentenceSpeechQueueStripsFencedCodeAndPreservesSnakeCase() {
        val q = SentenceSpeechQueue()
        val emitted = q.pushDelta("Call `fast_path()` now.\n```kotlin\nval x = 1\n```\nDone!")
        assertTrue(emitted.any { it.contains("fast_path()") })
        val tail = q.flush()
        assertTrue(tail.contains("Done!"))
    }

    @Test
    fun composeSystemDirectiveSupportsVoiceOnlyAndCustomOnlyIndependently() {
        val voiceOnly = Personalization.composeSystemDirective(voiceMode = true)
        assertEquals(Personalization.VOICE_MODE_DIRECTIVE, voiceOnly)

        val customOnly = Personalization.composeSystemDirective(customInstructions = "Prefer metric units.")
        assertTrue(customOnly.contains("User instructions:"))
        assertTrue(customOnly.contains("Prefer metric units."))
        assertFalse(customOnly.contains(Personalization.VOICE_MODE_DIRECTIVE))
    }

    @Test
    fun slashCommandsAreUniqueSlashPrefixedWithClearCopy() {
        val cmds = SlashCommand.entries.map { it.command }
        assertEquals(cmds.size, cmds.toSet().size)
        for (c in SlashCommand.entries) {
            assertTrue(c.command.startsWith("/"))
            assertTrue(c.title.isNotBlank())
            assertTrue(c.subtitle.isNotBlank())
        }
    }

    @Test
    fun followUpSuggesterPrioritizesPhotoOverCodeOrLongLength() {
        val mediaReplyWithCode = "```html\n<p>Sign</p>\n```\n" + "x".repeat(700)
        assertEquals(
            listOf("Translate any text", "Tell me more"),
            FollowUpSuggester.suggest(mediaReplyWithCode, previousUserHadMedia = true, hasWebArtifact = true),
        )
    }
}
