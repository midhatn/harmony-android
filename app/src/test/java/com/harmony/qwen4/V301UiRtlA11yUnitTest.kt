// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.graphics.Color
import com.harmony.qwen4.agent.AgentLane
import com.harmony.qwen4.agent.AgentTaskRecord
import com.harmony.qwen4.agent.AgentTaskStatus
import com.harmony.qwen4.agent.AgentTaskUiCard
import com.harmony.qwen4.data.AgentPresetKind
import com.harmony.qwen4.data.SlashCommand
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.studio.PreviewViewportPreset
import com.harmony.qwen4.studio.WebUiProjectBundle
import com.harmony.qwen4.ui.AmoledDarkPalette
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.BIDI_LRI
import com.harmony.qwen4.ui.BIDI_PDI
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.LightPalette
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.MdBlock
import com.harmony.qwen4.ui.StreamingTableSplitter
import com.harmony.qwen4.ui.StudioWebViewSandbox
import com.harmony.qwen4.ui.buildInlineMarkdown
import com.harmony.qwen4.ui.computeAdaptiveSpec
import com.harmony.qwen4.ui.computeDisplayedTaskElapsedMs
import com.harmony.qwen4.ui.computeTableColumnWidthsDp
import com.harmony.qwen4.ui.formatApiHubPresetSnippet
import com.harmony.qwen4.ui.formatBearerTokenBitLengthLabel
import com.harmony.qwen4.ui.formatEngineFamilyDiagnostic
import com.harmony.qwen4.ui.formatGentleStatusBanner
import com.harmony.qwen4.ui.formatModelsStorageSummary
import com.harmony.qwen4.ui.formatMultiAgentStripLabel
import com.harmony.qwen4.ui.formatOnboardingStorageLine
import com.harmony.qwen4.ui.isBboxPresetExactMatch
import com.harmony.qwen4.ui.isRtlContent
import com.harmony.qwen4.ui.isolateArabicCommentsInCode
import com.harmony.qwen4.ui.isolateLtr
import com.harmony.qwen4.ui.localizeFlagCategory
import com.harmony.qwen4.ui.normalizeMcpDisplayCopy
import com.harmony.qwen4.ui.parseTypedSlashCommand
import com.harmony.qwen4.ui.resolveEffectiveMcpPort
import com.harmony.qwen4.ui.sanitizeDevSnippetForDisplay
import com.harmony.qwen4.ui.sanitizeManifestNotice
import com.harmony.qwen4.ui.shouldShowLegacyOdeStepChip
import com.harmony.qwen4.ui.stripMarkdownPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

/**
 * Comprehensive JVM unit test suite verifying Android Slice 3 (`v3.0.1`) UI, UX, Arabic/RTL,
 * BiDi isolation, WCAG 2.2 AA contrast, responsive/landscape/320dp/200% font layout, Creative
 * Studio WebView sandboxing, API Hub security & QR fallback, Models & Settings guards, and
 * localization completeness across issues #20-#138.
 */
class V301UiRtlA11yUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun relativeLuminance(color: Color): Double {
        fun channel(v: Float): Double {
            val d = v.toDouble()
            return if (d <= 0.03928) d / 12.92 else ((d + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val l1 = maxOf(relativeLuminance(a), relativeLuminance(b))
        val l2 = minOf(relativeLuminance(a), relativeLuminance(b))
        return (l1 + 0.05) / (l2 + 0.05)
    }

    @Test
    fun landscapePhoneDisablesPermanentDrawerAndSplitPreviewWhileTabletKeepsThem() {
        // #45, #81: Landscape phone (914x411, 840x400) must NOT activate PermanentNavigationDrawer!
        val landscapePhone = computeAdaptiveSpec(widthDp = 914, heightDp = 411)
        assertTrue(landscapePhone.isCompactHeight)
        assertFalse("Landscape phone must not use PermanentDrawer", landscapePhone.usePermanentDrawer)
        assertFalse("Landscape phone must not use SplitPreview", landscapePhone.useSplitPreview)

        val tablet = computeAdaptiveSpec(widthDp = 960, heightDp = 800)
        assertFalse(tablet.isCompactHeight)
        assertTrue("Expanded tablet should use PermanentDrawer", tablet.usePermanentDrawer)
        assertTrue("Expanded tablet should use SplitPreview", tablet.useSplitPreview)

        // #136: 320dp / 200% font scale collapses starter grid to 1 column
        val narrowPhone = computeAdaptiveSpec(widthDp = 320, heightDp = 640)
        assertEquals(1, narrowPhone.starterColumns)
        val largeFont = computeAdaptiveSpec(widthDp = 412, heightDp = 915, fontScale = 2.0f)
        assertEquals(1, largeFont.starterColumns)
    }

    @Test
    fun wcag22ContrastForDarkSwitchesIconsAndErrorContainersPassesAa() {
        // #127: Dark Mode Switch border/thumb outline vs unchecked track surfaceVariant (#1E222D) >= 3.0:1
        val darkSwitchBorderVsTrack = contrastRatio(AmoledDarkPalette.outline, Color(0xFF1E222D))
        assertTrue(
            "Dark Switch outline contrast vs #1E222D track must be >= 3.0:1 (got $darkSwitchBorderVsTrack)",
            darkSwitchBorderVsTrack >= 3.0,
        )

        // #41: Dark Mode chat action icons (onSurfaceVariant on #000000 OLED) >= 7.0:1
        val darkIconVsOled = contrastRatio(AmoledDarkPalette.onSurfaceVariant, AmoledDarkPalette.background)
        assertTrue(
            "Dark onSurfaceVariant on #000000 must be >= 7.0:1 (got $darkIconVsOled)",
            darkIconVsOled >= 7.0,
        )

        // #91: Error container text contrast >= 4.5:1 in BOTH Dark & Light themes
        val darkErrContrast = contrastRatio(AmoledDarkPalette.onErrorContainer, AmoledDarkPalette.errorContainer)
        val lightErrContrast = contrastRatio(LightPalette.onErrorContainer, LightPalette.errorContainer)
        assertTrue("Dark onErrorContainer/errorContainer must be >= 4.5:1 (got $darkErrContrast)", darkErrContrast >= 4.5)
        assertTrue("Light onErrorContainer/errorContainer must be >= 4.5:1 (got $lightErrContrast)", lightErrContrast >= 4.5)
    }

    @Test
    fun arabicLocalizationWerCopyBidiIsolatesAndNoTofuOrOldBranding() {
        // #75 & #134: Arabic FLEURS WER must report verified 6.69% WER (never mistranslated as accuracy or stale 4.35%)
        val arEars = ArabicStrings.audioWorkflow.voiceEarsDetail
        assertFalse("Arabic ASR detail must not mislabel WER as accuracy", arEars.contains("دقة FLEURS العربية 4.35%"))
        assertTrue("Arabic ASR detail must mention WER", arEars.contains("WER"))
        assertTrue("Arabic ASR detail must include verified 6.69% AR WER", arEars.contains("6.69%"))
        assertTrue("Arabic ASR detail must include verified 4.64% EN WER", arEars.contains("4.64%"))

        // #113: Zero U+20C1 tofu glyph in memory placeholder strings
        assertFalse(EnglishStrings.memory.contentPlaceholder.contains('\u20C1'))
        assertFalse(ArabicStrings.memory.contentPlaceholder.contains('\u20C1'))
        assertTrue(EnglishStrings.memory.contentPlaceholder.contains("SAR"))

        // #39, #103: Zero obsolete gemini-pc-mcp branding rendered in UI; harmony_mcp v1.1.0 present
        assertFalse(normalizeMcpDisplayCopy(EnglishStrings.mcp.sectionSubtitle).contains("gemini-pc-mcp"))
        assertFalse(normalizeMcpDisplayCopy(EnglishStrings.mcp.pcPresetSubtitle).contains("gemini-pc-mcp"))
        assertFalse(normalizeMcpDisplayCopy(ArabicStrings.mcp.sectionSubtitle).contains("gemini-pc-mcp"))
        assertFalse(normalizeMcpDisplayCopy(ArabicStrings.mcp.pcPresetSubtitle).contains("gemini-pc-mcp"))
        assertTrue(normalizeMcpDisplayCopy(EnglishStrings.mcp.pcPresetSubtitle).contains("harmony_mcp"))
        assertTrue(normalizeMcpDisplayCopy(ArabicStrings.mcp.pcPresetSubtitle).contains("harmony_mcp"))
        assertTrue(EnglishStrings.audioWorkflow.mcpQuickSetupTitle.contains("harmony_mcp v1.1.0"))
        assertTrue(ArabicStrings.audioWorkflow.mcpQuickSetupTitle.contains("harmony_mcp v1.1.0"))

        // #36, #40: Day-1 Core AI ~22.4 GiB (24.0 GB; optional Image Gen & Voice separate), honest non-Hexagon copy, and no misleading "(Built-In)" on Image Studio Models title
        assertTrue(EnglishStrings.onboardingSubtitle.contains("22.4 GiB"))
        assertTrue(ArabicStrings.onboardingSubtitle.contains("22.4 GiB"))
        assertFalse(EnglishStrings.imageGen.modelsImageStudioSectionTitle.contains("(Built-In)"))
        assertFalse(ArabicStrings.imageGen.modelsImageStudioSectionTitle.contains("(مدمج)"))
        assertFalse(EnglishStrings.hwCpuSlowNoticeBody.contains("slowly on CPU"))

        // #52, #75, #136: Storage formatting isolates LTR values in Arabic with NBSP to prevent 200% wrap splits
        val arStorage = formatModelsStorageSummary(usedGb = 25.1, freeGb = 128.0, isArabic = true)
        assertTrue(arStorage.contains("${BIDI_LRI}25.1\u00A0GB${BIDI_PDI}"))
        assertTrue(arStorage.contains("${BIDI_LRI}128\u00A0GB${BIDI_PDI}"))

        val arOnboardStorage = formatOnboardingStorageLine(
            freeGib = 80.5,
            reqGib = 23.4,
            reqDecimalGb = 25.1,
            enoughSpace = true,
            isArabic = true,
        )
        assertTrue(arOnboardStorage.contains("${BIDI_LRI}80.5 GiB${BIDI_PDI}"))
        assertTrue(arOnboardStorage.contains("${BIDI_LRI}23.4 GiB (25.1 GB)${BIDI_PDI}"))

        // Flag categories localize cleanly into Arabic
        assertTrue(ArabicStrings.localizeFlagCategory("Factually inaccurate").any { it in '\u0600'..'\u06FF' })
        assertEquals("Factually inaccurate", EnglishStrings.localizeFlagCategory("Factually inaccurate"))
    }

    @Test
    fun markdownParserHandlesHrEscapedPipesNestedInlineAndRtlDirection() {
        // #51: --- renders as a horizontal rule block, not raw literal "---" text
        val blocks = MarkdownParser.parse("Intro\n\n---\n\nNext")
        assertTrue(
            "Expected horizontal rule block",
            blocks.any { it is MdBlock.Paragraph && it.isHorizontalRule },
        )

        // #118: splitTableRow respects escaped pipes (\|) and inline code pipes (`a | b`)
        val cells = MarkdownParser.splitTableRow("| `a | b` | foo\\|bar | **bold** |")
        assertEquals(3, cells.size)
        assertEquals("`a | b`", cells[0])
        assertEquals("foo|bar", cells[1])
        assertEquals("**bold**", cells[2])

        // #118: stripDanglingInlineMarkers checks __ pair count accurately
        assertEquals("hello world", MarkdownParser.stripDanglingInlineMarkers("hello world__"))
        assertEquals("__bold__", MarkdownParser.stripDanglingInlineMarkers("__bold__"))

        // #70: nested inline `code` inside **bold** strips raw backticks & bold markers
        val rendered = buildInlineMarkdown("**Run `adb devices` now**", Color.Gray, Color.Cyan)
        assertFalse("Raw backticks must not leak inside bold", rendered.text.contains('`'))
        assertFalse("Raw ** must not leak", rendered.text.contains("**"))
        assertTrue(rendered.text.contains("adb devices"))

        // #95, #104: UAX #9 first-strong BiDi detection
        assertTrue(isRtlContent("مرحباً بك في Harmony"))
        assertFalse(isRtlContent("Welcome to Harmony مرحباً"))
        assertTrue(isRtlContent("1. خطوة أولى بالعربية"))

        // #54: Arabic comments inside code blocks get RLI..PDI isolation
        val isolatedCode = isolateArabicCommentsInCode("val x = 1 // تعليق عربي مع test")
        assertTrue(isolatedCode.contains('\u2067'))
        assertTrue(isolatedCode.contains('\u2069'))

        // #118: StreamingTableSplitter does not swallow normal prose after a table
        val proseAfterTable = "| A | B |\n|---|---|\n| 1 | 2 |\nNormal trailing prose"
        val split = StreamingTableSplitter.splitForStreaming(proseAfterTable, isStreaming = true)
        assertEquals("", split.trailingTableLine)

        // #118: Dynamic column width solver prevents narrow index columns from hogging 120dp
        val widths = computeTableColumnWidthsDp(
            headers = listOf("#", "اسم الميزة", "الوصف التفصيلي الطويل جداً"),
            rows = listOf(listOf("1", "صوت", "نص وصف طويل يتجاوز عشرين حرفاً")),
            colCount = 3,
        )
        assertEquals(listOf(64, 96, 164), widths)
    }

    @Test
    fun creativeStudioWebViewSandboxHandlesJsTemplatesAndHardensCsp() {
        // #89, #106, #133: JS template literals `${count}` and regex backslashes must NOT crash Regex.replace!
        val bundle = WebUiProjectBundle(
            title = "Demo",
            isRtlArabic = false,
            indexHtml = "<!doctype html><html><head><link rel=\"stylesheet\" href=\"styles.css\"></head><body><img src=\"assets/hero.png\"><script src=\"app.js\"></script></body></html>",
            stylesCss = "body { color: #fff; content: '\\2713'; }",
            appJs = "const msg = `Total: \${items.length} \\n \$1`; console.log(msg);",
            assets = mapOf("assets/hero.png" to byteArrayOf(1, 2, 3)),
        )
        val standalone = StudioWebViewSandbox.buildSafeStandalonePreviewHtml(bundle)
        assertTrue(standalone.contains("Total: \${items.length}"))
        assertTrue(standalone.contains("data:image/png;base64,"))
        assertFalse(standalone.contains("<script src=\"app.js\">"))

        val hardened = StudioWebViewSandbox.hardenPreviewHtml(standalone, PreviewViewportPreset.DESKTOP)
        assertTrue(hardened.contains("width=1280"))
        assertTrue(hardened.contains("connect-src 'none'"))
        assertTrue(StudioWebViewSandbox.isAllowedStudioRequestUrl(StudioWebViewSandbox.STUDIO_BASE_URL))
        assertFalse(StudioWebViewSandbox.isAllowedStudioRequestUrl("https://evil.example.com/beacon"))
    }

    @Test
    fun apiHubSecurityPortCollisionMaskingAndBitLengthLabels() {
        // #119: Effective MCP port uses configured port & resolves 65535 collision cleanly
        assertEquals(9090, resolveEffectiveMcpPort(httpPort = 8080, configuredMcpPort = 9090))
        assertEquals(8081, resolveEffectiveMcpPort(httpPort = 8080, configuredMcpPort = 8080))
        assertEquals(65534, resolveEffectiveMcpPort(httpPort = 65535, configuredMcpPort = 65535))

        // #59: Unescape JSON slashes, mask live Bearer token when !revealToken, single-quote curl Authorization header
        val token = "hrm_0123456789abcdef0123456789abcdef0123456789abcdef" // 48 hex = 192-bit
        val rawJson = """{"baseURL":"http:\/\/198.51.100.5:8080\/v1","apiKey":"$token"}"""
        val maskedJson = formatApiHubPresetSnippet(rawJson, AgentPresetKind.OPENCODE, token, revealToken = false)
        assertFalse("Unescaped slashes must not contain \\/", maskedJson.contains("\\/"))
        assertTrue(maskedJson.contains("http://198.51.100.5:8080/v1"))
        assertFalse("Masked snippet must never leak live Bearer token", maskedJson.contains(token))

        val rawCurl = """curl -sS "http://127.0.0.1:8080/v1/chat/completions" -H "Authorization: Bearer $token""""
        val maskedCurl = formatApiHubPresetSnippet(rawCurl, AgentPresetKind.CURL, token, revealToken = false)
        assertTrue("curl Authorization header should use POSIX single quotes", maskedCurl.contains("-H 'Authorization: Bearer "))
        assertFalse("Masked curl must never leak live Bearer token", maskedCurl.contains(token))

        // #59: Bit-length label reports 192-bit for 48-hex tokens instead of hardcoded 128-bit
        assertEquals("Bearer Token (192-bit)", formatBearerTokenBitLengthLabel("Bearer Token (128-bit)", token))

        // #69: Settings Developer Tools snippet sanitizer replaces live key with YOUR_API_KEY by default
        val devSnip = sanitizeDevSnippetForDisplay("api_key = \"$token\"", token, revealLiveKey = false)
        assertFalse(devSnip.contains(token))
        assertTrue(devSnip.contains("YOUR_API_KEY"))

        // #69, #99: Stale arm30a-ready engine family string normalized cleanly
        assertFalse(formatEngineFamilyDiagnostic("arm30a-ready (V5-A + V4 compatible)").contains("arm30a-ready"))
    }

    @Test
    fun multiAgentStripBboxMatchLiveVoiceOdeChipModelsAndChatHelpers() {
        // #91: Reconcile task is NOT miscounted as active running agent, and its timer is frozen!
        val reconcileCard = AgentTaskUiCard(
            task = AgentTaskRecord(
                id = "t1",
                title = "Send email",
                lane = AgentLane.REMOTE_MCP,
                status = AgentTaskStatus.RECONCILE_REQUIRED,
                startedAtMs = 1_000L,
                updatedAtMs = 5_500L,
                finishedAtMs = 0L,
                uncertainCallId = "call_1",
            ),
            currentStepLabel = "Interrupted",
            elapsedMs = 3_600_000L, // stale runaway live elapsed
            steps = emptyList(),
        )
        assertEquals(4_500L, computeDisplayedTaskElapsedMs(reconcileCard))
        val stripLabel = formatMultiAgentStripLabel(listOf(reconcileCard), EnglishStrings.multiAgent, screenLockedPaused = false)
        assertFalse("Reconcile task must not say '1 active agent(s)'", stripLabel.contains("active agent(s)"))
        assertTrue(stripLabel.contains(EnglishStrings.multiAgent.statusReconcileRequired))

        // #133: BBox preset matching checks ALL 4 coordinates (prevents 2 chips active simultaneously)
        assertTrue(isBboxPresetExactMatch("180", "120", "820", "880", "180", "120", "820", "880"))
        assertFalse(isBboxPresetExactMatch("180", "120", "500", "880", "180", "120", "820", "880"))

        // #80: Legacy SILMA ODE chip hidden when Audar-TTS is present or no SILMA installed
        val audarFile = LocalModelFile(
            file = File(AudioModelCatalog.AUDAR_TTS_V1_FLASH_NEUCODEC_PACK.filename),
            role = ModelRole.AUDIO_PACK,
            sizeBytes = 788_900_352L,
            isPartial = false,
        )
        val silmaFile = LocalModelFile(
            file = File(AudioModelCatalog.LEGACY_SILMA_TTS_Q8_FILENAME),
            role = ModelRole.AUDIO_PACK,
            sizeBytes = 186_738_368L,
            isPartial = false,
        )
        assertFalse(shouldShowLegacyOdeStepChip(emptyList()))
        assertFalse(shouldShowLegacyOdeStepChip(listOf(audarFile)))
        assertFalse(shouldShowLegacyOdeStepChip(listOf(audarFile, silmaFile)))
        assertTrue(shouldShowLegacyOdeStepChip(listOf(silmaFile)))

        // #40: ModelsScreen sanitizes raw UnknownHostException notices
        val cleanEn = sanitizeManifestNotice("java.net.UnknownHostException: Unable to resolve host \"huggingface.co\"", isArabic = false)
        assertFalse(cleanEn.contains("UnknownHostException"))
        val cleanAr = sanitizeManifestNotice("java.net.UnknownHostException: huggingface.co", isArabic = true)
        assertFalse(cleanAr.contains("UnknownHostException"))

        // #66, #70: Typed slash commands parse cleanly on Send (with optional arguments)
        val parsedCompact = parseTypedSlashCommand("/COMPACT")
        assertNotNull(parsedCompact)
        assertEquals(SlashCommand.COMPACT, parsedCompact?.first)
        assertEquals("", parsedCompact?.second)

        val parsedSearch = parseTypedSlashCommand("  /search Riyadh weather ")
        assertNotNull(parsedSearch)
        assertEquals(SlashCommand.SEARCH, parsedSearch?.first)
        assertEquals("Riyadh weather", parsedSearch?.second)
        assertNull(parseTypedSlashCommand("/unknowncmd hello"))

        // #47, #138: Markdown preview stripping removes fences/headings/bold/links
        assertEquals(
            "Title Bold code Link",
            stripMarkdownPreview("## Title\n**Bold** `code` [Link](https://example.com)"),
        )

        // #70: GentleStatusPill banner sanitizes internal content:// URIs
        val sanitizedBanner = formatGentleStatusBanner("Could not read file: content://com.android.providers/doc/42 permission denied", isArabic = false)
        assertFalse(sanitizedBanner.contains("content://"))
    }

    @Test
    fun xmlResourcesAndUiSourceInvariantsEnforceInsetsRtlAndSecurityGuards() {
        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        assertTrue(enXml.contains("api_hub_qr_payload_too_large"))
        assertTrue(arXml.contains("api_hub_qr_payload_too_large"))
        assertTrue(enXml.contains("tile_api_starting"))
        assertTrue(arXml.contains("tile_api_starting"))
        assertTrue(enXml.contains("22.4 GiB"))
        assertTrue(arXml.contains("22.4 GiB"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("ContentScale.Fit"))
        assertTrue(chatSrc.contains("chat_bottom_sentinel"))
        assertTrue(chatSrc.contains("parseTypedSlashCommand("))
        assertTrue(chatSrc.contains("navigationBarsPadding()"))
        assertTrue(chatSrc.contains("statusBarsPadding()"))

        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("withContext(Dispatchers.IO) { vm.exportMemoriesJson() }"))
        assertTrue(settingsSrc.contains("DEFAULT_TWO_PASS_K_SUPER"))
        assertFalse("Duplicate unvalidated customSearchInput card must be removed", settingsSrc.contains("customSearchInput"))

        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertTrue(modelsSrc.contains("byomImagePackPicker"))
        assertTrue(modelsSrc.contains("HarmonyPackCatalog.USER_VISIBLE_PACKS"))
        assertFalse(modelsSrc.contains("optionalLayerPacks"))
        assertTrue(modelsSrc.contains("sanitizeManifestNotice("))

        val studioSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/CreativeStudioSheet.kt").readText()
        assertTrue(studioSrc.contains("onRenderProcessGone"))
        assertTrue(studioSrc.contains("buildSafeStandalonePreviewHtml("))
        assertTrue(studioSrc.contains("navigationBarsPadding()"))

        val mcpSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/McpServersSection.kt").readText()
        assertTrue(mcpSrc.contains("Emergency Stop (Kill-Switch)"))
        assertTrue(mcpSrc.contains("PasswordVisualTransformation()"))
    }
}
