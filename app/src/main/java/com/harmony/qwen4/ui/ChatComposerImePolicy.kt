// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.intl.LocaleList

/**
 * Native Android IME & keyboard personalization policy for Harmony's chat composer and
 * secret API-key fields (WhatsApp / Chrome / Signal 2026 best-practice parity):
 *
 * - **Normal Chat (`!isIncognito`):** Full native Android keyboard adaptation (`Sentences`,
 *   `autoCorrectEnabled = true`, `KeyboardType.Text`, `ImeAction.Default`, bilingual `hintLocales`,
 *   ZERO `IME_FLAG_NO_PERSONALIZED_LEARNING`, ZERO `TYPE_TEXT_FLAG_NO_SUGGESTIONS`) so Gboard,
 *   Samsung Keyboard, and SwiftKey surface learned words, phrases, emails, URLs, and bilingual
 *   predictions inherently.
 * - **Temporary / Incognito Chat (`isIncognito == true`) & API Key Fields:** Explicitly sets
 *   `EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING` and `InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS`
 *   via Compose's official `InterceptPlatformTextInput` so keyboards never learn private inputs.
 */
object ChatComposerImePolicy {

    const val INPUT_TYPE_CLASS_TEXT = InputType.TYPE_CLASS_TEXT
    const val INPUT_TYPE_FLAG_CAP_SENTENCES = InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
    const val INPUT_TYPE_FLAG_AUTO_CORRECT = InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
    const val INPUT_TYPE_FLAG_MULTI_LINE = InputType.TYPE_TEXT_FLAG_MULTI_LINE
    const val INPUT_TYPE_FLAG_NO_SUGGESTIONS = InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    const val IME_FLAG_NO_PERSONALIZED_LEARNING = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING

    /**
     * Builds bilingual hint locales ordered with the active UI language first so Gboard and
     * Samsung Keyboard seamlessly surface English + Arabic predictions.
     */
    fun buildBilingualHintLocales(isArabicUi: Boolean): LocaleList = if (isArabicUi) {
        LocaleList(Locale("ar"), Locale("en"))
    } else {
        LocaleList(Locale("en"), Locale("ar"))
    }

    /**
     * Exact WhatsApp-parity chat composer [KeyboardOptions]:
     * - Normal chat: `Sentences`, `autoCorrectEnabled = true`, `Text`, `Default`, bilingual hints.
     * - Incognito chat: `Sentences`, `autoCorrectEnabled = false`, `Text`, `Default`, bilingual hints.
     */
    fun buildComposerKeyboardOptions(
        isIncognito: Boolean,
        isArabicUi: Boolean = false,
    ): KeyboardOptions = KeyboardOptions(
        capitalization = KeyboardCapitalization.Sentences,
        autoCorrectEnabled = !isIncognito,
        keyboardType = KeyboardType.Text,
        imeAction = ImeAction.Default,
        hintLocales = buildBilingualHintLocales(isArabicUi),
    )

    /**
     * Hardened [KeyboardOptions] for Settings API-key fields (never learn secrets).
     */
    fun buildSecretFieldKeyboardOptions(): KeyboardOptions = KeyboardOptions(
        capitalization = KeyboardCapitalization.None,
        autoCorrectEnabled = false,
        keyboardType = KeyboardType.Password,
        imeAction = ImeAction.Done,
    )

    /**
     * Pure bitmask transform applied inside [IncognitoKeyboardScope] when incognito/secret mode
     * is active: enables `IME_FLAG_NO_PERSONALIZED_LEARNING` and `TYPE_TEXT_FLAG_NO_SUGGESTIONS`
     * while clearing `TYPE_TEXT_FLAG_AUTO_CORRECT`.
     */
    fun applyIncognitoEditorInfoFlags(inputType: Int, imeOptions: Int): Pair<Int, Int> {
        val nextInput = (inputType or INPUT_TYPE_FLAG_NO_SUGGESTIONS) and INPUT_TYPE_FLAG_AUTO_CORRECT.inv()
        val nextIme = imeOptions or IME_FLAG_NO_PERSONALIZED_LEARNING
        return nextInput to nextIme
    }

    /**
     * Pure verification helper matching normal-chat `EditorInfo` expectations: ensures text class,
     * sentence capitalization, auto-correct, and multiline are enabled with neither
     * `TYPE_TEXT_FLAG_NO_SUGGESTIONS` nor `IME_FLAG_NO_PERSONALIZED_LEARNING`.
     */
    fun applyNormalChatEditorInfoFlags(inputType: Int, imeOptions: Int): Pair<Int, Int> {
        val required = INPUT_TYPE_CLASS_TEXT or
            INPUT_TYPE_FLAG_CAP_SENTENCES or
            INPUT_TYPE_FLAG_AUTO_CORRECT or
            INPUT_TYPE_FLAG_MULTI_LINE
        val nextInput = (inputType or required) and INPUT_TYPE_FLAG_NO_SUGGESTIONS.inv()
        val nextIme = imeOptions and IME_FLAG_NO_PERSONALIZED_LEARNING.inv()
        return nextInput to nextIme
    }
}

/**
 * Wraps any Compose text input with `InterceptPlatformTextInput` strictly when [enabled] is `true`
 * (Incognito Chat or API key fields) and keys on [enabled] so toggling Incognito immediately
 * restarts the Android IME session with updated `EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING`.
 *
 * When [enabled] is `false` (Normal Chat), renders [content] directly with zero interception so
 * Gboard / Samsung Keyboard / SwiftKey personalized learning works 100% natively!
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun IncognitoKeyboardScope(
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    key(enabled) {
        if (enabled) {
            InterceptPlatformTextInput(
                interceptor = { request, nextHandler ->
                    nextHandler.startInputMethod(
                        PlatformTextInputMethodRequest { outAttributes ->
                            request.createInputConnection(outAttributes).also {
                                val (nextInput, nextIme) = ChatComposerImePolicy.applyIncognitoEditorInfoFlags(
                                    inputType = outAttributes.inputType,
                                    imeOptions = outAttributes.imeOptions,
                                )
                                outAttributes.inputType = nextInput
                                outAttributes.imeOptions = nextIme
                            }
                        },
                    )
                },
                content = content,
            )
        } else {
            content()
        }
    }
}
