// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.IncomingIntentParser
import com.harmony.qwen4.data.ParsedIncomingEntry
import com.harmony.qwen4.data.SafPathSecurity
import com.harmony.qwen4.engine.HarmonyQuickTileService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ZeroDevEntrypointsAndReflexUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun incomingIntentParserHandlesProcessTextAndSanitizesControlChars() {
        val raw = "  \u0000\u202EExplain quantum\u0007 entanglement\nconcisely  "
        val parsed = IncomingIntentParser.parse(
            action = "android.intent.action.PROCESS_TEXT",
            mimeType = "text/plain",
            processText = raw,
            processTextReadOnly = true,
        )
        assertTrue(parsed is ParsedIncomingEntry.ProcessText)
        val pt = parsed as ParsedIncomingEntry.ProcessText
        assertEquals("Explain quantum entanglement\nconcisely", pt.promptText)
        assertTrue(pt.readOnly)

        val blank = IncomingIntentParser.parse(
            action = "android.intent.action.PROCESS_TEXT",
            mimeType = "text/plain",
            processText = "  \u0000\u202E  ",
        )
        assertEquals(ParsedIncomingEntry.Ignored, blank)

        val giant = "x".repeat(IncomingIntentParser.MAX_TEXT_CHARS + 500)
        val capped = IncomingIntentParser.parse(
            action = "android.intent.action.PROCESS_TEXT",
            mimeType = "text/plain",
            processText = giant,
        ) as ParsedIncomingEntry.ProcessText
        assertEquals(IncomingIntentParser.MAX_TEXT_CHARS, capped.promptText.length)
    }

    @Test
    fun incomingIntentParserHandlesSendAndSendMultipleSafely() {
        val sharedText = IncomingIntentParser.parse(
            action = "android.intent.action.SEND",
            mimeType = "text/plain",
            extraSubject = "Article Title",
            extraText = "https://example.org/post",
        ) as ParsedIncomingEntry.SharedText
        assertEquals("Article Title", sharedText.subject)
        assertEquals("https://example.org/post", sharedText.text)

        val unsafeSingle = IncomingIntentParser.parse(
            action = "android.intent.action.SEND",
            mimeType = "image/png",
            singleUriString = "file:///data/data/com.harmony.qwen4/shared_prefs/secret.xml",
        )
        assertEquals(ParsedIncomingEntry.Ignored, unsafeSingle)

        val safeSingle = IncomingIntentParser.parse(
            action = "android.intent.action.SEND",
            mimeType = "image/jpeg",
            singleUriString = "content://media/external/images/media/42",
        ) as ParsedIncomingEntry.SharedMediaUris
        assertEquals(listOf("content://media/external/images/media/42"), safeSingle.uriStrings)

        val manyUris = buildList {
            add("file:///sdcard/evil.png")
            add("javascript:alert(1)")
            add("content://media/external/images/media/1")
            add("content://media/external/images/media/1") // duplicate
            for (i in 2..12) {
                add("content://media/external/images/media/$i")
            }
        }
        val multi = IncomingIntentParser.parse(
            action = "android.intent.action.SEND_MULTIPLE",
            mimeType = "image/*",
            multipleUriStrings = manyUris,
        ) as ParsedIncomingEntry.SharedMediaUris
        assertEquals(IncomingIntentParser.MAX_MULTI_SHARE_ITEMS, multi.uriStrings.size)
        assertTrue(multi.uriStrings.all { it.startsWith("content://") })
        assertEquals(multi.uriStrings.distinct().size, multi.uriStrings.size)
    }

    @Test
    fun safPathSecurityEnforcesStrictUriContainmentAndRejectsTraversal() {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FHarmony"
        val ws = SafPathSecurity.parseTreeUriMetadata(treeUri)
        assertNotNull(ws)
        assertTrue(ws!!.isConfigured)
        assertEquals("com.android.externalstorage.documents", ws.authority)
        assertEquals("primary:Documents/Harmony", ws.rootTreeDocId)
        assertEquals("Harmony", ws.displayName)

        // Valid relative paths stay strictly inside workspace root
        assertEquals(
            "primary:Documents/Harmony/notes/todo.md",
            SafPathSecurity.resolveSafeChildDocumentId(ws, "notes/todo.md"),
        )
        assertEquals(
            "primary:Documents/Harmony",
            SafPathSecurity.resolveSafeChildDocumentId(ws, ""),
        )

        // Path traversal / escape attempts MUST all return null
        val evilPaths = listOf(
            "../secret.txt",
            "notes/../../secret.txt",
            "%2e%2e/secret.txt",
            "%252e%252e/secret.txt",
            "notes\\..\\secret.txt",
            "/etc/hosts",
            "primary:Download/secret.txt",
            "notes/bad\u0000name.txt",
            ".",
            "..",
        )
        for (bad in evilPaths) {
            assertNull("Expected traversal rejection for '$bad'", SafPathSecurity.resolveSafeChildDocumentId(ws, bad))
        }

        // Valid child document URI is contained
        val validChildUri =
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FHarmony/document/primary%3ADocuments%2FHarmony%2Freport.txt"
        assertTrue(SafPathSecurity.isUriContainedInWorkspace(ws, validChildUri))

        // Sibling prefix confusion, authority mismatch, non-content scheme, and traversal URIs MUST be rejected
        val evilUris = listOf(
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FHarmony/document/primary%3ADocuments%2FHarmonyEvil%2Fsecret.txt",
            "content://com.other.provider/tree/primary%3ADocuments%2FHarmony/document/primary%3ADocuments%2FHarmony%2Freport.txt",
            "file:///sdcard/Documents/Harmony/report.txt",
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FHarmony/document/primary%3ADocuments%2FHarmony%2F..%2Fsecret.txt",
            "https://example.org/tree/primary%3ADocuments%2FHarmony",
        )
        for (badUri in evilUris) {
            assertFalse("Expected URI containment rejection for '$badUri'", SafPathSecurity.isUriContainedInWorkspace(ws, badUri))
        }

        // Invalid tree URIs cannot initialize a workspace
        assertNull(SafPathSecurity.parseTreeUriMetadata("file:///sdcard/Harmony"))
        assertNull(SafPathSecurity.parseTreeUriMetadata("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2F..%2FSecret"))
    }

    @Test
    fun quickTileSubtitleFormatsActiveAndIdleCounts() {
        assertEquals("3 active", HarmonyQuickTileService.formatSubtitle(3, "3 active", "Ready"))
        assertEquals("Ready", HarmonyQuickTileService.formatSubtitle(0, "0 active", "Ready"))
        assertEquals("جاهز", HarmonyQuickTileService.formatSubtitle(0, "0 نشط", "جاهز"))
    }

    @Test
    fun manifestZeroNewPermissionsAndConsumerEntrypointsRegistered() {
        val mainManifest = locateProjectFile("app/src/main/AndroidManifest.xml")
        val playManifest = locateProjectFile("app/src/play/AndroidManifest.xml")
        val proguardFile = locateProjectFile("app/proguard-rules.pro")
        val enStrings = locateProjectFile("app/src/main/res/values/strings.xml")
        val arStrings = locateProjectFile("app/src/main/res/values-ar/strings.xml")

        val mainPerms = parseActiveUsesPermissions(mainManifest)
        val playPerms = parseActiveUsesPermissions(playManifest)
        val expectedBaselinePerms = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "android.permission.RUN_USER_INITIATED_JOBS",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.WAKE_LOCK",
            "android.permission.RECORD_AUDIO",
            "android.permission.MODIFY_AUDIO_SETTINGS",
            "com.android.alarm.permission.SET_ALARM",
        )
        assertEquals("Only exact Play-approved permissions allowed in main manifest!", expectedBaselinePerms, mainPerms)
        assertTrue("Play flavor overlay must add zero active permissions", playPerms.isEmpty())

        val forbidden = setOf(
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.BIND_ACCESSIBILITY_SERVICE",
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.CAMERA",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "com.termux.permission.RUN_COMMAND",
        )
        assertTrue(mainPerms.intersect(forbidden).isEmpty())

        val mainText = mainManifest.readText()
        assertTrue(mainText.contains("android.intent.action.PROCESS_TEXT"))
        assertTrue(mainText.contains("android.intent.action.SEND"))
        assertTrue(mainText.contains("android.intent.action.SEND_MULTIPLE"))
        assertTrue(mainText.contains("android:name=\".engine.HarmonyQuickTileService\""))
        assertTrue(mainText.contains("android.service.quicksettings.action.QS_TILE"))

        val requiredStringKeys = listOf(
            "process_text_label",
            "tile_harmony_label",
            "tile_harmony_active_agents",
            "tile_harmony_ready",
            "saf_workspace_title",
            "saf_workspace_pick_btn",
            "saf_workspace_clear_btn",
        )
        val enText = enStrings.readText()
        val arText = arStrings.readText()
        for (key in requiredStringKeys) {
            assertTrue("Missing EN string key: $key", enText.contains("name=\"$key\""))
            assertTrue("Missing AR string key: $key", arText.contains("name=\"$key\""))
        }
    }

    private fun locateProjectFile(relFromRepoRoot: String): File {
        val candidates = listOf(
            File(relFromRepoRoot),
            File("..", relFromRepoRoot),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate project file: $relFromRepoRoot from cwd=${File(".").absolutePath}")
    }

    private fun parseActiveUsesPermissions(manifestFile: File): Set<String> {
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val nodes = doc.getElementsByTagName("uses-permission")
        val out = linkedSetOf<String>()
        val androidNs = "http://schemas.android.com/apk/res/android"
        val toolsNs = "http://schemas.android.com/tools"
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as org.w3c.dom.Element
            val toolsNode = el.getAttributeNS(toolsNs, "node")
            if (toolsNode == "remove") continue
            val name = el.getAttributeNS(androidNs, "name").ifBlank { el.getAttribute("android:name") }
            if (name.isNotBlank()) out += name
        }
        return out
    }

}
