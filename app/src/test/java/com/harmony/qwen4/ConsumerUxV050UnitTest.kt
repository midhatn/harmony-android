// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.ui.HarmonyUiState
import com.harmony.qwen4.ui.HarmonyViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ConsumerUxV050UnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun defaultPerformanceStatsHudIsOffForCleanConsumerChat() {
        assertFalse(HarmonyPreferences.DEFAULT_SHOW_PERFORMANCE_STATS)
        assertFalse(HarmonyUiState().showPerformanceStats)
    }

    @Test
    fun photoDefaultAndQuickPromptsAreClearAndNonBlank() {
        assertTrue(HarmonyViewModel.DEFAULT_PHOTO_PROMPT.isNotBlank())
        assertTrue(HarmonyViewModel.QUICK_PHOTO_TRANSLATE_PROMPT.isNotBlank())
        assertTrue(HarmonyViewModel.QUICK_PHOTO_EXPLAIN_PROMPT.isNotBlank())
        assertTrue(HarmonyViewModel.DEFAULT_PHOTO_PROMPT.contains("photo", ignoreCase = true))
        assertTrue(HarmonyViewModel.QUICK_PHOTO_TRANSLATE_PROMPT.contains("translate", ignoreCase = true))
        assertTrue(HarmonyViewModel.QUICK_PHOTO_EXPLAIN_PROMPT.contains("Explain", ignoreCase = true))
    }

    @Test
    fun resolveEffectivePromptAutoPromptsWhenPhotoAttachedAndTextBlank() {
        assertEquals(
            HarmonyViewModel.DEFAULT_PHOTO_PROMPT,
            HarmonyViewModel.resolveEffectivePrompt("", hasAttachments = true),
        )
        assertEquals(
            HarmonyViewModel.DEFAULT_PHOTO_PROMPT,
            HarmonyViewModel.resolveEffectivePrompt("   \n\t  ", hasAttachments = true),
        )
    }

    @Test
    fun resolveEffectivePromptReturnsEmptyWhenNoAttachmentsAndTextBlank() {
        assertEquals("", HarmonyViewModel.resolveEffectivePrompt("", hasAttachments = false))
        assertEquals("", HarmonyViewModel.resolveEffectivePrompt("   ", hasAttachments = false))
    }

    @Test
    fun resolveEffectivePromptPreservesTrimmedUserTextWithOrWithoutMedia() {
        assertEquals(
            "What does this street sign say?",
            HarmonyViewModel.resolveEffectivePrompt("  What does this street sign say?  ", hasAttachments = true),
        )
        assertEquals(
            "Summarize this",
            HarmonyViewModel.resolveEffectivePrompt("\nSummarize this\n", hasAttachments = false),
        )
    }

    @Test
    fun pruneStaleCameraFilesRemovesOnlyExpiredCaptures() {
        val dir = tempFolder.newFolder("camera_captures")
        val nowMs = 1_700_000_000_000L
        val stale = File(dir, "snap_old.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(nowMs - 15L * 60L * 1000L)
        }
        val fresh = File(dir, "snap_new.jpg").apply {
            writeBytes(byteArrayOf(4, 5, 6))
            setLastModified(nowMs - 60L * 1000L)
        }

        val removed = MediaEncoder.pruneStaleCameraFiles(dir, nowMs = nowMs)

        assertEquals(1, removed)
        assertFalse("Expired temp camera file must be deleted", stale.exists())
        assertTrue("Fresh temp camera file must remain", fresh.exists())
    }

    @Test
    fun manifestDeclaresFileProviderAndZeroBannedPermissions() {
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"

        val bannedPermissions = setOf(
            "android.permission.CAMERA",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VIDEO",
        )
        val usesPerms = doc.getElementsByTagName("uses-permission")
        for (i in 0 until usesPerms.length) {
            val el = usesPerms.item(i) as Element
            val name = el.getAttributeNS(androidNs, "name")
            assertFalse("Forbidden Play Store permission declared: $name", name in bannedPermissions)
        }

        val providers = doc.getElementsByTagName("provider")
        var foundFileProvider = false
        for (i in 0 until providers.length) {
            val p = providers.item(i) as Element
            if (p.getAttributeNS(androidNs, "name") == "androidx.core.content.FileProvider") {
                foundFileProvider = true
                assertEquals("\${applicationId}.fileprovider", p.getAttributeNS(androidNs, "authorities"))
                assertEquals("false", p.getAttributeNS(androidNs, "exported"))
                assertEquals("true", p.getAttributeNS(androidNs, "grantUriPermissions"))
                val metas = p.getElementsByTagName("meta-data")
                var foundPaths = false
                for (m in 0 until metas.length) {
                    val meta = metas.item(m) as Element
                    if (meta.getAttributeNS(androidNs, "name") == "android.support.FILE_PROVIDER_PATHS") {
                        foundPaths = true
                        assertEquals("@xml/file_paths", meta.getAttributeNS(androidNs, "resource"))
                    }
                }
                assertTrue("FileProvider must declare FILE_PROVIDER_PATHS meta-data", foundPaths)
            }
        }
        assertTrue("Manifest must declare androidx.core.content.FileProvider for full-res TakePicture", foundFileProvider)
    }

    @Test
    fun filePathsXmlScopesCameraCapturesToCacheSubdir() {
        val pathsFile = resolveAppFile("src/main/res/xml/file_paths.xml")
        val dbf = DocumentBuilderFactory.newInstance()
        val doc = dbf.newDocumentBuilder().parse(pathsFile)

        val cachePaths = doc.getElementsByTagName("cache-path")
        var foundCameraCaptures = false
        for (i in 0 until cachePaths.length) {
            val el = cachePaths.item(i) as Element
            if (el.getAttribute("name") == "camera_captures" && el.getAttribute("path") == "camera_captures/") {
                foundCameraCaptures = true
            }
        }
        assertTrue("file_paths.xml must scope camera_captures under cache-path", foundCameraCaptures)
        assertEquals(0, doc.getElementsByTagName("external-path").length)
        assertEquals(0, doc.getElementsByTagName("root-path").length)
    }
}
