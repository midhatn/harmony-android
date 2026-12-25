// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.BIDI_LRI
import com.harmony.qwen4.ui.BIDI_PDI
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.collapsedStateDesc
import com.harmony.qwen4.ui.computeTableColumnWidthsDp
import com.harmony.qwen4.ui.deleteCustomProfileDesc
import com.harmony.qwen4.ui.expandedStateDesc
import com.harmony.qwen4.ui.formatOnboardingEta
import com.harmony.qwen4.ui.fullPhotoDesc
import com.harmony.qwen4.ui.gotItLabel
import com.harmony.qwen4.ui.importAudioNoteDesc
import com.harmony.qwen4.ui.jsErrorPrefix
import com.harmony.qwen4.ui.linesCountLabel
import com.harmony.qwen4.ui.lockedEngineDesc
import com.harmony.qwen4.ui.openFullPhotoLabel
import com.harmony.qwen4.ui.openPreviewLabel
import com.harmony.qwen4.ui.sharePhotoDesc
import com.harmony.qwen4.ui.speechSpeedDesc
import com.harmony.qwen4.ui.turnOffModeDesc
import com.harmony.qwen4.ui.voicePersonaDesc
import com.harmony.qwen4.ui.voiceQualityStepDesc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression & static-invariant suite for A-4: WCAG 2.2 AA Accessibility, 200% font scaling,
 * TalkBack semantics (headings, live regions, merged toggleable rows, bilingual descriptions),
 * minimum 48dp touch targets, and Arabic RTL mirroring across all Compose UI screens.
 */
class V302A11yRtlFontScaleUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile || direct.isDirectory) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile || fromRoot.isDirectory) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun containsArabicScript(value: String): Boolean =
        value.any { it in '\u0600'..'\u06FF' }

    @Test
    fun xmlResourcesEnglishAndArabicHaveExactKeyParityAndBilingualCopyDescriptions() {
        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()

        val keyRegex = Regex("""<string\s+name="([^"]+)">([^<]*)</string>""")
        val enMap = keyRegex.findAll(enXml).associate { it.groupValues[1] to it.groupValues[2] }
        val arMap = keyRegex.findAll(arXml).associate { it.groupValues[1] to it.groupValues[2] }

        val missingInAr = enMap.keys - arMap.keys
        val extraInAr = arMap.keys - enMap.keys
        assertTrue("Keys missing in values-ar/strings.xml: $missingInAr", missingInAr.isEmpty())
        assertTrue("Extra keys in values-ar/strings.xml: $extraInAr", extraInAr.isEmpty())

        val copyKeys = listOf(
            "api_hub_copy_base_url_cd",
            "api_hub_copy_adb_cd",
            "api_hub_copy_token_cd",
            "api_hub_copy_mcp_url_cd",
        )
        for (key in copyKeys) {
            val enVal = enMap[key].orEmpty()
            val arVal = arMap[key].orEmpty()
            assertTrue("English XML key $key must be non-blank", enVal.isNotBlank())
            assertTrue("Arabic XML key $key must contain Arabic script (got '$arVal')", containsArabicScript(arVal))
        }
    }

    @Test
    fun localizedTalkBackHelpersReturnBilingualCopyForEnglishAndArabic() {
        val pairs = listOf(
            EnglishStrings.gotItLabel to ArabicStrings.gotItLabel,
            EnglishStrings.fullPhotoDesc to ArabicStrings.fullPhotoDesc,
            EnglishStrings.sharePhotoDesc to ArabicStrings.sharePhotoDesc,
            EnglishStrings.expandedStateDesc to ArabicStrings.expandedStateDesc,
            EnglishStrings.collapsedStateDesc to ArabicStrings.collapsedStateDesc,
            EnglishStrings.openFullPhotoLabel to ArabicStrings.openFullPhotoLabel,
            EnglishStrings.openPreviewLabel to ArabicStrings.openPreviewLabel,
            EnglishStrings.importAudioNoteDesc to ArabicStrings.importAudioNoteDesc,
            EnglishStrings.lockedEngineDesc to ArabicStrings.lockedEngineDesc,
            EnglishStrings.deleteCustomProfileDesc to ArabicStrings.deleteCustomProfileDesc,
            EnglishStrings.jsErrorPrefix to ArabicStrings.jsErrorPrefix,
            EnglishStrings.turnOffModeDesc("Web Search") to ArabicStrings.turnOffModeDesc("بحث الويب"),
            EnglishStrings.voicePersonaDesc("Tariq") to ArabicStrings.voicePersonaDesc("طارق"),
            EnglishStrings.speechSpeedDesc("1.25x") to ArabicStrings.speechSpeedDesc("1.25x"),
            EnglishStrings.voiceQualityStepDesc("Studio") to ArabicStrings.voiceQualityStepDesc("استوديو"),
            EnglishStrings.linesCountLabel(42) to ArabicStrings.linesCountLabel(42),
        )
        for ((en, ar) in pairs) {
            assertTrue("English TalkBack label must be non-blank", en.isNotBlank())
            assertTrue("Arabic TalkBack label must contain Arabic script (got '$ar')", containsArabicScript(ar))
            assertNotEquals("Arabic label should differ from English fallback ('$en')", en, ar)
        }
        assertTrue(
            "Arabic linesCountLabel must isolate digits strictly LTR",
            ArabicStrings.linesCountLabel(42).contains("${BIDI_LRI}42${BIDI_PDI}"),
        )
    }

    @Test
    fun onboardingEtaLocalizesAndIsolatesLtrDigitsInArabic() {
        assertEquals("calculating…", formatOnboardingEta(-1L, isArabic = false))
        assertTrue(containsArabicScript(formatOnboardingEta(-1L, isArabic = true)))
        assertFalse(formatOnboardingEta(-1L, isArabic = true).contains("calculating"))

        assertEquals("45s", formatOnboardingEta(45L, isArabic = false))
        assertEquals("${BIDI_LRI}45s${BIDI_PDI}", formatOnboardingEta(45L, isArabic = true))

        assertEquals("2m 15s", formatOnboardingEta(135L, isArabic = false))
        assertEquals("${BIDI_LRI}2m 15s${BIDI_PDI}", formatOnboardingEta(135L, isArabic = true))

        assertEquals("1h 02m", formatOnboardingEta(3720L, isArabic = false))
        assertEquals("${BIDI_LRI}1h 02m${BIDI_PDI}", formatOnboardingEta(3720L, isArabic = true))
    }

    @Test
    fun tableColumnWidthsPreserveDefaultAndScaleAt200PercentFontScale() {
        val headers = listOf("#", "اسم الميزة", "الوصف التفصيلي الطويل جداً")
        val rows = listOf(listOf("1", "صوت", "نص وصف طويل يتجاوز عشرين حرفاً"))

        // Backward-compatible 1.0x widths
        val base = computeTableColumnWidthsDp(headers, rows, colCount = 3)
        assertEquals(listOf(64, 96, 164), base)

        // 200% font scale widens columns cleanly (capped at 1.6x to keep horizontal scroll manageable)
        val scaled200 = computeTableColumnWidthsDp(headers, rows, colCount = 3, fontScale = 2.0f)
        assertEquals(listOf(102, 153, 262), scaled200)
        for (i in base.indices) {
            assertTrue("Column $i must widen at 200% font scale", scaled200[i] > base[i])
        }
    }

    @Test
    fun directionalIconsUseAutoMirroredAcrossAllComposeScreens() {
        val uiDir = resolveAppFile("src/main/java/com/harmony/qwen4/ui")
        val ktFiles = uiDir.listFiles { f -> f.isFile && f.extension == "kt" }.orEmpty()
        assertTrue("Expected Compose UI source files", ktFiles.size >= 15)

        val nonMirroredDirectional = Regex(
            """Icons\.(Default|Filled|Outlined|Rounded)\.(ArrowBack|ArrowForward|Send|ChevronRight|ChevronLeft|KeyboardArrowRight|KeyboardArrowLeft|VolumeUp|VolumeDown|VolumeOff|AltRoute|Reply|Forward|Redo|Undo|ExitToApp|Logout|Login|OpenInNew|Launch|NavigateNext|NavigateBefore|ArrowRight|ArrowLeft|ReadMore|Backspace|KeyboardTab|Shortcut)\b""",
        )
        val autoMirroredFiles = mutableSetOf<String>()
        for (file in ktFiles) {
            val content = file.readText()
            val bad = nonMirroredDirectional.find(content)
            assertTrue(
                "${file.name} uses non-AutoMirrored directional icon '${bad?.value}' — must use Icons.AutoMirrored.*",
                bad == null,
            )
            if (content.contains("Icons.AutoMirrored.")) {
                autoMirroredFiles.add(file.name)
            }
        }
        assertTrue(
            "Expected Icons.AutoMirrored usage in navigation/chat screens (found $autoMirroredFiles)",
            autoMirroredFiles.containsAll(
                listOf("ApiHubScreen.kt", "ApiIntegrationsScreen.kt", "ChatScreen.kt", "ModelsScreen.kt"),
            ),
        )
    }

    @Test
    fun touchTargetsHeadingsLiveRegionsAndRtlGuardsAreEnforcedAcrossUiScreens() {
        val uiDir = resolveAppFile("src/main/java/com/harmony/qwen4/ui")
        val ktFiles = uiDir.listFiles { f -> f.isFile && f.extension == "kt" }.orEmpty()

        // Zero IconButtons cramped below 48.dp across all Compose screens
        val smallIconButton = Regex("""IconButton\([^)]*size\((1\d|2\d|3\d|4[0-7])\.dp\)""")
        for (file in ktFiles) {
            val match = smallIconButton.find(file.readText())
            assertTrue("${file.name} has IconButton smaller than 48.dp: ${match?.value}", match == null)
        }

        // Key screens expose TalkBack headings and polite live regions
        val headingFiles = listOf(
            "HarmonyApp.kt",
            "ApiHubScreen.kt",
            "ApiIntegrationsScreen.kt",
            "ChatScreen.kt",
            "CreativeStudioSheet.kt",
            "ImageGenComponents.kt",
            "LiveArtifactPreview.kt",
            "LiveVoiceScreen.kt",
            "MarkdownMessage.kt",
            "McpServersSection.kt",
            "ModelsScreen.kt",
            "MultiAgentPanel.kt",
        )
        for (name in headingFiles) {
            val src = File(uiDir, name).readText()
            assertTrue("$name must mark section/screen headers with heading()", src.contains("heading()"))
        }

        val liveRegionFiles = headingFiles + "OfflineSpeechDialogs.kt"
        for (name in liveRegionFiles) {
            val src = File(uiDir, name).readText()
            assertTrue("$name must announce dynamic status updates with LiveRegionMode.Polite", src.contains("LiveRegionMode.Polite"))
        }

        // Merged toggleable switch rows prevent TalkBack double-focus
        for (name in listOf("ApiIntegrationsScreen.kt", "ModelsScreen.kt", "CreativeStudioSheet.kt", "ApiHubScreen.kt")) {
            val src = File(uiDir, name).readText()
            assertTrue("$name must use toggleable(role = Role.Switch) on Switch rows", src.contains("toggleable("))
            assertTrue("$name must use Switch(..., onCheckedChange = null) inside toggleable rows", src.contains("onCheckedChange = null"))
        }

        // RTL scroll-fade reversal & full-height drawBehind in StreamingTableMarkdown
        val tableSrc = File(uiDir, "StreamingTableMarkdown.kt").readText()
        assertTrue(tableSrc.contains("LocalLayoutDirection.current == LayoutDirection.Rtl"))
        assertTrue(tableSrc.contains("matchParentSize()"))
        assertFalse("StreamingTableMarkdown must not hardcode .height(48.dp) fade", tableSrc.contains(".height(48.dp)"))

        // Specific fixed-height & touch-target regressions never return
        val apiHubSrc = File(uiDir, "ApiHubScreen.kt").readText()
        assertFalse("ApiHubScreen back IconButton must not shrink to 44.dp", apiHubSrc.contains("Modifier.size(44.dp)"))
        assertTrue(apiHubSrc.contains("R.string.api_hub_copy_base_url_cd"))
        assertTrue(apiHubSrc.contains("R.string.api_hub_copy_token_cd"))

        val chatSrc = File(uiDir, "ChatScreen.kt").readText()
        assertFalse("ChatScreen must not hardcode English 'Close' contentDescription", chatSrc.contains("contentDescription = \"Close\""))
        assertFalse("ChatScreen must not hardcode English 'Full photo' contentDescription", chatSrc.contains("contentDescription = \"Full photo\""))
        assertFalse("ChatScreen must not hardcode English 'Share photo' contentDescription", chatSrc.contains("contentDescription = \"Share photo\""))
        assertFalse("ChatScreen must not hardcode English 'Got it' label", chatSrc.contains("Text(\"Got it\")"))
        assertTrue(chatSrc.contains("strings.expandedStateDesc"))
        assertTrue(chatSrc.contains("strings.collapsedStateDesc"))

        val liveVoiceSrc = File(uiDir, "LiveVoiceScreen.kt").readText()
        assertFalse("LiveVoiceScreen captions must not clamp lineHeight to 23.sp (breaks Arabic & 200% scale)", liveVoiceSrc.contains("lineHeight = 23.sp"))
        assertTrue(liveVoiceSrc.contains("strings.importAudioNoteDesc"))
        // Prevent TalkBack audio collision: streaming Live Voice assistant captions must NOT carry LiveRegionMode.Polite
        val captionLiveRegion = Regex("""text\s*=\s*state\.liveVoiceCaptionAssistant[^}]*LiveRegionMode\.Polite""")
        assertFalse(
            "LiveVoiceScreen must not attach LiveRegionMode.Polite to streaming assistant captions",
            captionLiveRegion.containsMatchIn(liveVoiceSrc),
        )

        // Prevent TalkBack timer/token spam on reasoning trace & per-tick MB/s download counters
        assertFalse(
            "ChatScreen must not wrap ticking reasoning timer/tokens in LiveRegionMode.Polite",
            chatSrc.contains("if (stillThinking) liveRegion = LiveRegionMode.Polite"),
        )
        val perTickSpeedLiveRegion = Regex("""MB/s[^}]*LiveRegionMode\.Polite""")
        val harmonyAppSrc = File(uiDir, "HarmonyApp.kt").readText()
        val modelsSrc = File(uiDir, "ModelsScreen.kt").readText()
        assertFalse("HarmonyApp must not spam TalkBack on per-tick MB/s progress", perTickSpeedLiveRegion.containsMatchIn(harmonyAppSrc))
        assertFalse("ModelsScreen must not spam TalkBack on per-tick MB/s progress", perTickSpeedLiveRegion.containsMatchIn(modelsSrc))
        assertFalse("ModelsScreen Pause button must be localized EN/AR", modelsSrc.contains("Text(\"Pause\")"))

        val imgSrc = File(uiDir, "ImageGenComponents.kt").readText()
        assertTrue(imgSrc.contains("PaddingValues(horizontal = 4.dp, vertical = 8.dp)"))
        assertTrue(imgSrc.contains("strings.openFullPhotoLabel"))
    }
}
