// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import com.harmony.qwen4.ui.ChatComposerImePolicy
import com.harmony.qwen4.ui.HarmonyUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatComposerImeTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun normalChatKeyboardOptionsEnableFullNativeAndroidPersonalizationAndBilingualHints() {
        val enOpts = ChatComposerImePolicy.buildComposerKeyboardOptions(
            isIncognito = false,
            isArabicUi = false,
        )
        assertEquals(KeyboardCapitalization.Sentences, enOpts.capitalization)
        assertEquals(true, enOpts.autoCorrectEnabled)
        assertEquals(KeyboardType.Text, enOpts.keyboardType)
        assertEquals(ImeAction.Default, enOpts.imeAction)
        assertNotNull(enOpts.hintLocales)
        assertEquals(listOf("en", "ar"), enOpts.hintLocales!!.map { it.language })

        val arOpts = ChatComposerImePolicy.buildComposerKeyboardOptions(
            isIncognito = false,
            isArabicUi = true,
        )
        assertEquals(KeyboardCapitalization.Sentences, arOpts.capitalization)
        assertEquals(true, arOpts.autoCorrectEnabled)
        assertEquals(KeyboardType.Text, arOpts.keyboardType)
        assertEquals(ImeAction.Default, arOpts.imeAction)
        assertEquals(listOf("ar", "en"), arOpts.hintLocales!!.map { it.language })
    }

    @Test
    fun incognitoChatKeyboardOptionsDisableAutoCorrectWhileKeepingTextType() {
        val incOpts = ChatComposerImePolicy.buildComposerKeyboardOptions(
            isIncognito = true,
            isArabicUi = false,
        )
        assertEquals(KeyboardCapitalization.Sentences, incOpts.capitalization)
        assertEquals(false, incOpts.autoCorrectEnabled)
        assertEquals(KeyboardType.Text, incOpts.keyboardType)
        assertEquals(ImeAction.Default, incOpts.imeAction)
    }

    @Test
    fun editorInfoFlagTransformsEnforceNormalPersonalizationVsIncognitoPrivacy() {
        val baseInput = ChatComposerImePolicy.INPUT_TYPE_CLASS_TEXT or
            ChatComposerImePolicy.INPUT_TYPE_FLAG_CAP_SENTENCES or
            ChatComposerImePolicy.INPUT_TYPE_FLAG_AUTO_CORRECT or
            ChatComposerImePolicy.INPUT_TYPE_FLAG_MULTI_LINE

        // Normal chat keeps personalized learning & suggestions ON, clears NO_SUGGESTIONS & NO_PERSONALIZED_LEARNING
        val (normInput, normIme) = ChatComposerImePolicy.applyNormalChatEditorInfoFlags(
            inputType = baseInput or ChatComposerImePolicy.INPUT_TYPE_FLAG_NO_SUGGESTIONS,
            imeOptions = ChatComposerImePolicy.IME_FLAG_NO_PERSONALIZED_LEARNING,
        )
        assertTrue((normInput and ChatComposerImePolicy.INPUT_TYPE_CLASS_TEXT) != 0)
        assertTrue((normInput and ChatComposerImePolicy.INPUT_TYPE_FLAG_CAP_SENTENCES) != 0)
        assertTrue((normInput and ChatComposerImePolicy.INPUT_TYPE_FLAG_AUTO_CORRECT) != 0)
        assertTrue((normInput and ChatComposerImePolicy.INPUT_TYPE_FLAG_MULTI_LINE) != 0)
        assertEquals(0, normInput and ChatComposerImePolicy.INPUT_TYPE_FLAG_NO_SUGGESTIONS)
        assertEquals(0, normIme and ChatComposerImePolicy.IME_FLAG_NO_PERSONALIZED_LEARNING)

        // Incognito sets IME_FLAG_NO_PERSONALIZED_LEARNING + TYPE_TEXT_FLAG_NO_SUGGESTIONS and clears AUTO_CORRECT
        val (incInput, incIme) = ChatComposerImePolicy.applyIncognitoEditorInfoFlags(
            inputType = baseInput,
            imeOptions = 0,
        )
        assertTrue((incInput and ChatComposerImePolicy.INPUT_TYPE_FLAG_NO_SUGGESTIONS) != 0)
        assertEquals(0, incInput and ChatComposerImePolicy.INPUT_TYPE_FLAG_AUTO_CORRECT)
        assertTrue((incIme and ChatComposerImePolicy.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0)
    }

    @Test
    fun secretApiKeyFieldOptionsDisableSuggestionsAndUsePasswordKeyboard() {
        val secretOpts = ChatComposerImePolicy.buildSecretFieldKeyboardOptions()
        assertEquals(KeyboardCapitalization.None, secretOpts.capitalization)
        assertEquals(false, secretOpts.autoCorrectEnabled)
        assertEquals(KeyboardType.Password, secretOpts.keyboardType)
        assertEquals(ImeAction.Done, secretOpts.imeAction)
    }

    @Test
    fun imeTypingDoesNotBumpComposerExternalVersionWhileExternalMutationsAndSendClearDo() {
        val initial = HarmonyUiState()
        assertEquals("", initial.composerText)
        assertEquals(0L, initial.composerExternalVersion)

        // Rapid IME keystrokes update composerText without bumping composerExternalVersion (zero echo-back)
        val afterA = initial.withImeComposerText("a")
        val afterAb = afterA.withImeComposerText("ab")
        val afterArabic = afterAb.withImeComposerText("مرحبا")
        assertEquals("مرحبا", afterArabic.composerText)
        assertEquals(0L, afterA.composerExternalVersion)
        assertEquals(0L, afterAb.composerExternalVersion)
        assertEquals(0L, afterArabic.composerExternalVersion)

        // Programmatic external mutations (starter chip, voice append, slash fill) bump version monotonically
        val afterChip = afterArabic.withExternalComposerText("Translate clearly to English:\n")
        assertEquals("Translate clearly to English:\n", afterChip.composerText)
        assertEquals(1L, afterChip.composerExternalVersion)

        // Same-frame Send conflation ("" -> IME "hi" -> external Send clear "") MUST still bump version!
        val emptyBeforeSend = HarmonyUiState(composerText = "", composerExternalVersion = 4L)
        val sameFrameTyped = emptyBeforeSend.withImeComposerText("hi")
        val afterSendClear = sameFrameTyped.withExternalComposerText("")
        assertEquals("", afterSendClear.composerText)
        assertEquals(5L, afterSendClear.composerExternalVersion)
        assertTrue(afterSendClear.composerExternalVersion > emptyBeforeSend.composerExternalVersion)
    }

    @Test
    fun chatScreenWiresTextFieldStateContentReceiverAndIncognitoInterceptorCleanly() {
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("rememberTextFieldState("))
        assertTrue(chatSrc.contains("snapshotFlow { composerFieldState.text.toString() }"))
        assertTrue(chatSrc.contains("LaunchedEffect(state.composerExternalVersion)"))
        assertFalse(
            "Must NOT key LaunchedEffect on echoed state.composerText (wipes composing spans on fast typing)",
            chatSrc.contains("LaunchedEffect(state.composerText)"),
        )
        assertTrue(chatSrc.contains("vm.updateComposerTextFromIme("))
        assertTrue(chatSrc.contains("composerFieldState.setTextAndPlaceCursorAtEnd("))
        assertTrue(chatSrc.contains("ChatComposerImePolicy.buildComposerKeyboardOptions("))
        assertTrue(chatSrc.contains("IncognitoKeyboardScope(enabled = state.isIncognito)"))
        assertTrue(chatSrc.contains(".contentReceiver(receiveImageListener)"))
        assertTrue(chatSrc.contains("MediaType.Image"))
        assertTrue(chatSrc.contains(".imePadding()"))
        assertTrue(chatSrc.contains(".onPreviewKeyEvent"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("val composerExternalVersion: Long = 0L"))
        assertTrue(vmSrc.contains("fun updateComposerTextFromIme(text: String)"))
        assertTrue(vmSrc.contains("it.withImeComposerText(text)"))
        assertTrue(vmSrc.contains("it.withExternalComposerText(text)"))
        // Every raw `composerText =` inside copy(...) outside withImeComposerText/withExternalComposerText
        // must be paired with `composerExternalVersion =` right next to it.
        val vmLines = vmSrc.lines()
        vmLines.forEachIndexed { idx, line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("composerText =") && !trimmed.contains("val composerText")) {
                val window = vmLines.subList(maxOf(0, idx - 1), minOf(vmLines.size, idx + 3)).joinToString("\n")
                assertTrue(
                    "External composerText mutation at HarmonyViewModel.kt:${idx + 1} must also update composerExternalVersion",
                    window.contains("composerExternalVersion ="),
                )
            }
        }

        val policySrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatComposerImePolicy.kt").readText()
        assertTrue(policySrc.contains("InterceptPlatformTextInput("))
        assertTrue(policySrc.contains("IME_FLAG_NO_PERSONALIZED_LEARNING"))
        assertTrue(policySrc.contains("key(enabled)"))

        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("IncognitoKeyboardScope(enabled = true)"))
        assertTrue(settingsSrc.contains("ChatComposerImePolicy.buildSecretFieldKeyboardOptions()"))
        assertFalse(
            "Normal chat composer must not hardcode NO_PERSONALIZED_LEARNING directly",
            chatSrc.contains("IME_FLAG_NO_PERSONALIZED_LEARNING"),
        )
    }
}
