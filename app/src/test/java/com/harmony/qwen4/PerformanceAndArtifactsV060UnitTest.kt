// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.ui.ArtifactExtractor
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.WebArtifact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class PerformanceAndArtifactsV060UnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. SQLite v2 Schema, FTS5 Sanitizer & Pinned Sorting ----

    @Test
    fun sqliteStoreVersionIsTwoAndDefaultPageSizeIsSixty() {
        assertTrue(ChatHistoryStore.DB_VERSION >= 2)
        assertEquals(60, ChatHistoryStore.DEFAULT_PAGE_SIZE)
    }

    @Test
    fun ftsQuerySanitizerHandlesPunctuationReservedWordsAndPrefixWildcards() {
        assertEquals("hexagon* v81*", ChatHistoryStore.sanitizeFtsQuery("hexagon v81"))
        assertEquals("street* sign*", ChatHistoryStore.sanitizeFtsQuery("  \"street\" (sign)!!! "))
        assertEquals("qwen4* speed*", ChatHistoryStore.sanitizeFtsQuery("qwen4 AND OR NOT NEAR speed"))
        assertEquals("", ChatHistoryStore.sanitizeFtsQuery("   \"\" --- ***   "))
        val manyWords = (1..15).joinToString(" ") { "word$it" }
        assertEquals(8, ChatHistoryStore.sanitizeFtsQuery(manyWords).split(" ").size)
    }

    @Test
    fun groupByDateBucketPlacesPinnedFirstAndPreservesUnpinnedBuckets() {
        val now = 1_765_500_000_000L
        val day = 24L * 60L * 60L * 1000L
        val convs = listOf(
            ConversationSummary("c1", "Today unpinned", now - 1000L, now - 1000L, pinned = false),
            ConversationSummary("c2", "Old pinned newest", now - 20 * day, now - 2 * day, pinned = true),
            ConversationSummary("c3", "Older pinned", now - 30 * day, now - 10 * day, pinned = true),
            ConversationSummary("c4", "Yesterday unpinned", now - day - 5000L, now - day - 5000L, pinned = false),
        )
        val grouped = ChatHistoryStore.groupByDateBucket(convs, nowMs = now)
        assertEquals(listOf("Pinned", "Today", "Yesterday"), grouped.map { it.first })
        assertEquals(listOf("c2", "c3"), grouped[0].second.map { it.id })
        assertEquals(listOf("c1"), grouped[1].second.map { it.id })
        assertEquals(listOf("c4"), grouped[2].second.map { it.id })
    }

    // ---- 2. MediaCache Content-Addressed Hashing & Ref Safety ----

    @Test
    fun mediaCacheHashFilenameIsDeterministicSixteenHexJpg() {
        val a1 = MediaCache.hashFilenameForBytes("street-sign-photo-bytes".toByteArray())
        val a2 = MediaCache.hashFilenameForBytes("street-sign-photo-bytes".toByteArray())
        val b = MediaCache.hashFilenameForBytes("different-photo-bytes".toByteArray())
        assertEquals(a1, a2)
        assertNotEquals(a1, b)
        assertTrue("Expected <16hex>.jpg, got $a1", Regex("^[0-9a-f]{16}\\.jpg$").matches(a1))
    }

    @Test
    fun mediaCacheRejectsPathTraversalAndDataUrisAsDiskRefs() {
        assertTrue(MediaCache.isSafeMediaRef("0123456789abcdef.jpg"))
        assertFalse(MediaCache.isSafeMediaRef("../escape.jpg"))
        assertFalse(MediaCache.isSafeMediaRef("sub/dir.jpg"))
        assertFalse(MediaCache.isSafeMediaRef("sub\\dir.jpg"))
        assertFalse(MediaCache.isSafeMediaRef("data:image/jpeg;base64,AAAA"))
        assertFalse(MediaCache.isSafeMediaRef("libharmony.so"))
        assertFalse(MediaCache.isSafeMediaRef(""))
    }

    // ---- 3. True In-Place Long-Conversation Compaction ----

    @Test
    fun compactionSplitReturnsNullForShortChatsAndSplitsLongChatsCleanly() {
        val shortMsgs = List(7) { idx ->
            ConversationCompactor.CompactableMessage(seq = idx, role = if (idx % 2 == 0) "user" else "assistant", content = "Turn $idx")
        }
        assertNull(ConversationCompactor.computeCompactionSplit(shortMsgs, keepRecentCount = 6))

        val longMsgs = List(10) { idx ->
            ConversationCompactor.CompactableMessage(seq = idx, role = if (idx % 2 == 0) "user" else "assistant", content = "Turn $idx")
        }
        val split = ConversationCompactor.computeCompactionSplit(longMsgs, keepRecentCount = 6)
        assertNotNull(split)
        assertEquals(4, split!!.toCompact.size)
        assertEquals(3, split.upToSeq)
        assertEquals(6, split.recentCount)
    }

    @Test
    fun compactionPromptAndFallbackPreserveFactsAndRespectRedaction() {
        val older = listOf(
            ConversationCompactor.CompactableMessage(0, "user", "We are targeting SM8850 Hexagon v81."),
            ConversationCompactor.CompactableMessage(1, "assistant", "SECRET_REDACTED_CONTENT", redacted = true),
            ConversationCompactor.CompactableMessage(2, "assistant", "Confirmed 8 MB VTCM and 16 KB page alignment."),
        )
        val prompt = ConversationCompactor.buildCompactionPrompt(older, existingSummary = "- Prior: ARM64 Android 16")
        assertTrue(prompt.contains("Prior: ARM64 Android 16"))
        assertTrue(prompt.contains("SM8850 Hexagon v81"))
        assertFalse(prompt.contains("SECRET_REDACTED_CONTENT"))

        val fallback = ConversationCompactor.buildExtractiveFallbackSummary(older)
        assertTrue(fallback.contains("SM8850"))
        assertTrue(fallback.contains("8 MB VTCM"))
        assertFalse(fallback.contains("SECRET_REDACTED_CONTENT"))
    }

    @Test
    fun compactedWireMessagesPrependSystemMemoryAndKeepOnlyRecentSeqs() {
        val all = List(8) { idx ->
            ConversationCompactor.CompactableMessage(
                seq = idx,
                role = if (idx % 2 == 0) "user" else "assistant",
                content = "Message #$idx",
                redacted = (idx == 6),
            )
        }
        val wire = ConversationCompactor.buildCompactedWireMessages(
            allMessages = all,
            compactedSummary = "- User wants a 144 Hz Android UI",
            compactedUpToSeq = 3,
            rsiDirective = "Verify step by step.",
        )
        // Expected: [system, seq=4, seq=5, seq=7] (seq=6 redacted, seq<=3 compacted)
        assertEquals(4, wire.size)
        assertEquals("system", wire[0].role)
        assertTrue(wire[0].content.contains("Verify step by step."))
        assertTrue(wire[0].content.contains("144 Hz Android UI"))
        assertEquals(listOf("Message #4", "Message #5", "Message #7"), wire.drop(1).map { it.content })
    }

    @Test
    fun compactedWireMessagesPassesAllNonRedactedWhenUncompacted() {
        val all = listOf(
            ConversationCompactor.CompactableMessage(0, "user", "Hi"),
            ConversationCompactor.CompactableMessage(1, "assistant", "Hello", redacted = false),
            ConversationCompactor.CompactableMessage(2, "assistant", "Hidden", redacted = true),
        )
        val wire = ConversationCompactor.buildCompactedWireMessages(
            allMessages = all,
            compactedSummary = "",
            compactedUpToSeq = -1,
            rsiDirective = "",
        )
        assertEquals(2, wire.size)
        assertEquals(listOf("Hi", "Hello"), wire.map { it.content })
    }

    @Test
    fun artifactExtractorSingleBlockExtractionReturnsNullForNonWebCode() {
        assertNull(ArtifactExtractor.fromSingleCodeBlock("python", "print(1)"))
        assertNull(ArtifactExtractor.fromSingleCodeBlock("html", "   "))
        val single = ArtifactExtractor.fromSingleCodeBlock("htm", "<html><head><title>Demo App</title></head><body>Hi</body></html>")
        assertNotNull(single)
        assertEquals("Demo App", single!!.title)
        assertEquals(WebArtifact.Kind.HTML, single.kind)
    }

    // ---- 4. Sandboxed Offline Live Web / HTML / SVG Previewer ----

    @Test
    fun artifactExtractorDetectsPreviewableLanguagesAndAutoStitchesHtmlCssJs() {
        assertTrue(ArtifactExtractor.isPreviewableLanguage("html"))
        assertTrue(ArtifactExtractor.isPreviewableLanguage("HTML"))
        assertTrue(ArtifactExtractor.isPreviewableLanguage("htm"))
        assertTrue(ArtifactExtractor.isPreviewableLanguage("svg"))
        assertFalse(ArtifactExtractor.isPreviewableLanguage("kotlin"))
        assertFalse(ArtifactExtractor.isPreviewableLanguage("css"))
        assertFalse(ArtifactExtractor.isPreviewableLanguage("javascript"))

        val reply = """
            Here is a live counter widget:

            ```html
            <div id="app"><h1 id="count">0</h1><button id="inc">+1</button></div>
            ```

            ```css
            body { background: #111; color: #fff; }
            ```

            ```javascript
            document.getElementById('inc').onclick = () => {
              const el = document.getElementById('count');
              el.textContent = String(Number(el.textContent) + 1);
            };
            ```
        """.trimIndent()

        val art = ArtifactExtractor.extractFromMarkdown(reply)
        assertNotNull(art)
        assertEquals(WebArtifact.Kind.HTML, art!!.kind)
        assertTrue(art.stitchedCss.contains("background: #111"))
        assertTrue(art.stitchedJs.contains("getElementById('inc')"))

        val html = ArtifactExtractor.buildSandboxedHtml(art, desktopViewport = false)
        assertTrue(html.contains(ArtifactExtractor.STRICT_OFFLINE_CSP))
        assertTrue(html.contains("<style>"))
        assertTrue(html.contains("background: #111"))
        assertTrue(html.contains("<script>"))
        assertTrue(html.contains("getElementById('inc')"))
        assertTrue(html.contains("width=device-width"))
        assertTrue(html.contains(ArtifactExtractor.ERROR_CONSOLE_PREFIX))

        val desktopHtml = ArtifactExtractor.buildSandboxedHtml(art, desktopViewport = true)
        assertTrue(desktopHtml.contains("width=1024"))
    }

    @Test
    fun artifactExtractorInjectsStrictCspIntoFullHtmlDocumentsAndSvg() {
        val fullDoc = WebArtifact(
            kind = WebArtifact.Kind.HTML,
            title = "Clock",
            htmlBody = "<!DOCTYPE html><html><head><title>Clock</title></head><body><main>12:00</main></body></html>",
            stitchedCss = "main { font-size: 32px; }",
            stitchedJs = "console.log('ready');",
        )
        val builtDoc = ArtifactExtractor.buildSandboxedHtml(fullDoc)
        assertTrue(builtDoc.contains("default-src 'none'"))
        assertTrue(builtDoc.contains("connect-src 'none'"))
        assertTrue(builtDoc.contains("window.onerror"))
        assertTrue(builtDoc.contains("main { font-size: 32px; }"))
        assertTrue(builtDoc.contains("console.log('ready');"))

        val svgReply = """
            ```svg
            <svg viewBox="0 0 100 100" xmlns="http://www.w3.org/2000/svg"><circle cx="50" cy="50" r="40" fill="#38bdf8"/></svg>
            ```
        """.trimIndent()
        val svgArt = ArtifactExtractor.extractFromMarkdown(svgReply)
        assertNotNull(svgArt)
        assertEquals(WebArtifact.Kind.SVG, svgArt!!.kind)
        val builtSvg = ArtifactExtractor.buildSandboxedHtml(svgArt)
        assertTrue(builtSvg.contains(ArtifactExtractor.STRICT_OFFLINE_CSP))
        assertTrue(builtSvg.contains("<circle cx=\"50\""))
    }

    @Test
    fun liveArtifactPreviewHardensWebViewAndForbidsJavascriptInterface() {
        val src = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveArtifactPreview.kt").readText()
        assertTrue(src.contains("blockNetworkLoads = true"))
        assertTrue(src.contains("allowFileAccess = false"))
        assertTrue(src.contains("allowContentAccess = false"))
        assertTrue(src.contains("domStorageEnabled = false"))
        assertTrue(src.contains("databaseEnabled = false"))
        assertTrue(src.contains("WebSettings.MIXED_CONTENT_NEVER_ALLOW"))
        assertFalse("Must NEVER expose @JavascriptInterface to untrusted generated JS", src.contains("addJavascriptInterface"))
    }

    // ---- 5. 144 Hz Markdown LRU Cache & Offline Read Aloud TTS ----

    @Test
    fun markdownParserCachedReturnsIdenticalAstAndRespectsBound() {
        MarkdownParser.clearParsedCache()
        val md = "# Heading\n\nHello **world** with `code`."
        val first = MarkdownParser.parseCached(md)
        val second = MarkdownParser.parseCached(md)
        assertSame("Completed Markdown AST must hit LRU cache without re-parsing", first, second)

        for (i in 0 until MarkdownParser.PARSED_CACHE_MAX_SIZE + 20) {
            val res = MarkdownParser.parseCached("Unique message #$i")
            assertEquals(1, res.size)
        }
    }

    @Test
    fun stripMarkdownForSpeechProducesCleanNaturalSpokenText() {
        val md = """
            # Quick Summary

            Check **this result** and [the docs](https://example.com) with `fast_path()`.

            ```kotlin
            fun secretCode() = 42
            ```

            - Item one
            - *Item two*
        """.trimIndent()

        val spoken = OfflineTtsController.stripMarkdownForSpeech(md)
        assertTrue(spoken.contains("Quick Summary"))
        assertTrue(spoken.contains("this result"))
        assertTrue(spoken.contains("the docs"))
        assertTrue(spoken.contains("fast_path()"))
        assertTrue(spoken.contains("code snippet."))
        assertFalse(spoken.contains("https://example.com"))
        assertFalse(spoken.contains("secretCode"))
        assertFalse(spoken.contains("**"))
        assertFalse(spoken.contains("```"))
    }

    // ---- 6. Play Store Zero-Permission & v0.6.0 Version Contract ----

    @Test
    fun manifestHasZeroNewPermissionsAndVersionIs060Code6() {
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val forbidden = setOf(
            "android.permission.CAMERA",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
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

        val gradleText = resolveAppFile("build.gradle.kts").readText()
        assertTrue(Regex("versionCode\\s*=\\s*([6-9]|[1-9]\\d+)").containsMatchIn(gradleText))
        assertTrue(Regex("versionName\\s*=\\s*\"(0\\.[6-9]|[1-9]\\d*\\.\\d+)\\.").containsMatchIn(gradleText))
    }
}
