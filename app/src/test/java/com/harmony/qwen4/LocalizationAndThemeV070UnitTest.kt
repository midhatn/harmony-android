// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.data.SlashCommand
import com.harmony.qwen4.data.ThemeMode
import com.harmony.qwen4.ui.AppStrings
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.resolveIsArabic
import com.harmony.qwen4.ui.stringsForLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class LocalizationAndThemeV070UnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate repo file $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun themeModeDefaultIsSystemAndFromNameRoundTrips() {
        assertEquals(ThemeMode.SYSTEM, HarmonyPreferences.DEFAULT_THEME_MODE)
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromName("system"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromName("DARK"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromName(" light "))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromName("unknown"))
    }

    @Test
    fun appLanguageDefaultIsSystemAndLocaleTagDetectionHandlesArabicVariants() {
        assertEquals(AppLanguage.SYSTEM, HarmonyPreferences.DEFAULT_APP_LANGUAGE)
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromName("system"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromName("ENGLISH"))
        assertEquals(AppLanguage.ARABIC, AppLanguage.fromName(" arabic "))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromName("invalid"))

        assertTrue(AppLanguage.isArabicLocaleTag("ar"))
        assertTrue(AppLanguage.isArabicLocaleTag("ar-SA"))
        assertTrue(AppLanguage.isArabicLocaleTag("ar-EG"))
        assertTrue(AppLanguage.isArabicLocaleTag("ar_AE"))
        assertTrue(AppLanguage.isArabicLocaleTag(" AR-JO "))

        assertFalse(AppLanguage.isArabicLocaleTag("en"))
        assertFalse(AppLanguage.isArabicLocaleTag("en-US"))
        assertFalse(AppLanguage.isArabicLocaleTag("fr-FR"))
        assertFalse(AppLanguage.isArabicLocaleTag("arb"))
        assertFalse(AppLanguage.isArabicLocaleTag(""))
    }

    @Test
    fun resolveIsArabicAndStringsForLanguageRespectUserOverrideAndSystemFallback() {
        val enLocale = Locale.forLanguageTag("en-US")
        val arLocale = Locale.forLanguageTag("ar-SA")

        assertFalse(resolveIsArabic(AppLanguage.SYSTEM, enLocale))
        assertTrue(resolveIsArabic(AppLanguage.SYSTEM, arLocale))
        assertTrue(resolveIsArabic(AppLanguage.ARABIC, enLocale))
        assertFalse(resolveIsArabic(AppLanguage.ENGLISH, arLocale))

        assertEquals(EnglishStrings, stringsForLanguage(false))
        assertEquals(ArabicStrings, stringsForLanguage(true))
    }

    @Test
    fun englishAndArabicStringCatalogsHaveZeroBlankFieldsAndArabicScriptCoverage() {
        assertFalse(EnglishStrings.isArabic)
        assertTrue(ArabicStrings.isArabic)

        val stringFields = AppStrings::class.java.declaredFields.filter { it.type == String::class.java }
        assertTrue("Expected comprehensive AppStrings catalog (>= 120 fields)", stringFields.size >= 120)

        var arabicScriptCount = 0
        for (field in stringFields) {
            field.isAccessible = true
            val enVal = field.get(EnglishStrings) as String
            val arVal = field.get(ArabicStrings) as String
            assertTrue("EnglishStrings.${field.name} must not be blank", enVal.isNotBlank())
            assertTrue("ArabicStrings.${field.name} must not be blank", arVal.isNotBlank())
            if (OfflineTtsController.containsArabicScript(arVal)) {
                arabicScriptCount++
            }
        }
        val ratio = arabicScriptCount.toDouble() / stringFields.size.toDouble()
        assertTrue("Expected >= 95% of ArabicStrings fields to contain Arabic script, got ${(ratio * 100).toInt()}%", ratio >= 0.95)
        assertEquals("English", ArabicStrings.languageEnglish)
        assertEquals("العربية", ArabicStrings.languageArabic)
        assertEquals("هارموني", ArabicStrings.brandName)
    }

    @Test
    fun arabicDateBucketsAndModeHelpersLocalizeCleanly() {
        assertEquals("مثبتة", ArabicStrings.localizeBucket("Pinned"))
        assertEquals("اليوم", ArabicStrings.localizeBucket("Today"))
        assertEquals("أمس", ArabicStrings.localizeBucket("Yesterday"))
        assertEquals("آخر 7 أيام", ArabicStrings.localizeBucket("Previous 7 Days"))
        assertEquals("أقدم", ArabicStrings.localizeBucket("Older"))
        assertEquals("Pinned", EnglishStrings.localizeBucket("Pinned"))

        for (mode in ThemeMode.entries) {
            assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.localizeThemeMode(mode)))
        }
        for (style in ResponseStyle.entries) {
            assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.localizeResponseStyleLabel(style)))
            assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.localizeResponseStyleSubtitle(style)))
        }
        for (mode in listOf(AgentMode.WEB_SEARCH, AgentMode.DEEP_RESEARCH, AgentMode.SERIAL_TEAM)) {
            assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.localizeAgentMode(mode)))
        }
        for (cmd in SlashCommand.entries) {
            val (title, subtitle) = ArabicStrings.localizeSlashCommand(cmd)
            assertTrue("Arabic slash command ${cmd.name} title must use Arabic script", OfflineTtsController.containsArabicScript(title))
            assertTrue("Arabic slash command ${cmd.name} subtitle must use Arabic script", OfflineTtsController.containsArabicScript(subtitle))
        }
    }

    @Test
    fun offlineTtsDetectsArabicScriptAndSplitsArabicPunctuationInSentenceQueue() {
        assertTrue(OfflineTtsController.containsArabicScript("مرحباً بك في هارموني"))
        assertTrue(OfflineTtsController.containsArabicScript("Hello هارموني 123"))
        assertFalse(OfflineTtsController.containsArabicScript("Hello Harmony 123"))
        assertFalse(OfflineTtsController.containsArabicScript("fun main() { println(42) }"))
        assertFalse(OfflineTtsController.containsArabicScript(""))

        val queue = SentenceSpeechQueue()
        val emitted = queue.pushDelta("كيف يمكنني مساعدتك اليوم؟ أنا هنا دائماً.")
        assertEquals(1, emitted.size)
        assertEquals("كيف يمكنني مساعدتك اليوم؟", emitted[0])
        assertEquals("أنا هنا دائماً.", queue.flush())
    }

    @Test
    fun androidManifestDeclaresLocaleConfigAndZeroForbiddenPermissions() {
        val manifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:localeConfig=\"@xml/locales_config\""))
        assertFalse(manifest.contains("android.permission.CAMERA"))
        assertFalse(manifest.contains("android.permission.FOREGROUND_SERVICE_MICROPHONE"))
    }

    @Test
    fun perAppLocaleConfigAndArabicStringsResourcesExistAndAreValid() {
        val localesCfg = resolveAppFile("src/main/res/xml/locales_config.xml").readText()
        assertTrue(localesCfg.contains("android:name=\"en\""))
        assertTrue(localesCfg.contains("android:name=\"ar\""))

        val arStrings = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        assertTrue(arStrings.contains("هارموني: ذكاء خاص بدون إنترنت"))
        assertTrue(arStrings.contains("name=\"app_short_name\">هارموني<"))
        assertTrue(arStrings.contains("name=\"tile_api_label\""))
        assertTrue(arStrings.contains("name=\"notif_channel_engine_name\""))
    }

    @Test
    fun fasilaSansVariableFontIsStagedWithNoIbmPlexLeftAndCreditedInNotice() {
        val fasila = resolveAppFile("src/main/res/font/fasila_sans_variable.ttf")
        assertTrue("Missing staged Fasila Sans variable font file", fasila.isFile)
        assertTrue("Fasila Sans font unexpectedly small (${fasila.length()} B)", fasila.length() > 500_000L)

        val fontDir = fasila.parentFile!!
        val ibmFiles = fontDir.listFiles { _, name -> name.startsWith("ibm_plex_sans_arabic_") }.orEmpty()
        assertTrue("Old IBM Plex Sans Arabic fonts must be removed, found: ${ibmFiles.map { it.name }}", ibmFiles.isEmpty())

        val notice = resolveRepoFile("NOTICE").readText()
        assertTrue(notice.contains("Fasila Sans"))
        assertTrue(notice.contains("MohAlkurdi/fasila"))
        assertTrue(notice.contains("SIL Open Font License"))
        assertTrue(notice.contains("OFL-1.1"))
        assertFalse("NOTICE should no longer credit removed IBM Plex Sans Arabic", notice.contains("IBM Plex Sans Arabic"))
    }

    @Test
    fun lightDefaultAndNightAmoledThemesPreventLaunchFlash() {
        val lightTheme = resolveAppFile("src/main/res/values/themes.xml").readText()
        assertTrue(lightTheme.contains("Theme.Material.Light.NoActionBar"))
        assertTrue(lightTheme.contains("#F8FAFC"))

        val nightTheme = resolveAppFile("src/main/res/values-night/themes.xml").readText()
        assertTrue(nightTheme.contains("#000000"))
    }

    @Test
    fun harmonyThemeDefinesOriginalEmblemAndZeroLetterSpacingArabicTypography() {
        val themeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyTheme.kt").readText()
        assertTrue(themeSrc.contains("fun HarmonyEmblem("))
        assertTrue(themeSrc.contains("val FasilaSansArabic: FontFamily = FontFamily("))
        assertTrue(themeSrc.contains("R.font.fasila_sans_variable"))
        assertTrue(themeSrc.contains("private val ArabicTypography: Typography"))
        assertTrue(themeSrc.contains("letterSpacing = TextUnit.Unspecified"))
        assertTrue(themeSrc.contains("val LocalHarmonyDarkTheme = staticCompositionLocalOf"))
    }

    @Test
    fun markdownAndArtifactPreviewEnforceLtrOnCodeBlocksAndDynamicTheme() {
        val mdSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/MarkdownMessage.kt").readText()
        assertTrue(mdSrc.contains("LocalHarmonyDarkTheme.current"))
        assertTrue(mdSrc.contains("LocalLayoutDirection provides LayoutDirection.Ltr"))
        assertTrue(mdSrc.contains("TextDirection.Content"))

        val previewSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveArtifactPreview.kt").readText()
        assertTrue(previewSrc.contains("LocalHarmonyDarkTheme.current"))
        assertTrue(previewSrc.contains("LocalLayoutDirection provides LayoutDirection.Ltr"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("HarmonyEmblem("))
        assertTrue(chatSrc.contains("LocalHarmonyDarkTheme.current"))
        assertFalse("ChatScreen must use LocalHarmonyDarkTheme instead of raw isSystemInDarkTheme()", chatSrc.contains("isSystemInDarkTheme()"))
    }
}
