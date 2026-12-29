// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.ui.HarmonyWidthClass
import com.harmony.qwen4.ui.computeAdaptiveSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

class AdaptiveAndHardeningV070UnitTest {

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
    fun computeAdaptiveSpecCoversCoverScreensPhonesFoldablesTabletsLandscapeAnd200FontScale() {
        val cover320 = computeAdaptiveSpec(widthDp = 320, heightDp = 720, fontScale = 1.0f)
        assertEquals(HarmonyWidthClass.COMPACT, cover320.widthClass)
        assertEquals(1, cover320.starterColumns)
        assertFalse(cover320.usePermanentDrawer)
        assertFalse(cover320.useSplitPreview)
        assertFalse(cover320.isCompactHeight)

        val phone360 = computeAdaptiveSpec(widthDp = 360, heightDp = 800, fontScale = 1.0f)
        assertEquals(HarmonyWidthClass.COMPACT, phone360.widthClass)
        assertEquals(2, phone360.starterColumns)

        val phone412 = computeAdaptiveSpec(widthDp = 412, heightDp = 915, fontScale = 1.0f)
        assertEquals(HarmonyWidthClass.COMPACT, phone412.widthClass)
        assertEquals(2, phone412.starterColumns)

        val phone200Font = computeAdaptiveSpec(widthDp = 412, heightDp = 915, fontScale = 2.0f)
        assertEquals(HarmonyWidthClass.COMPACT, phone200Font.widthClass)
        assertEquals(1, phone200Font.starterColumns)

        val foldable600 = computeAdaptiveSpec(widthDp = 600, heightDp = 800, fontScale = 1.0f)
        assertEquals(HarmonyWidthClass.MEDIUM, foldable600.widthClass)
        assertEquals(2, foldable600.starterColumns)
        assertFalse(foldable600.usePermanentDrawer)
        assertFalse(foldable600.useSplitPreview)

        val tablet840 = computeAdaptiveSpec(widthDp = 840, heightDp = 900, fontScale = 1.0f)
        assertEquals(HarmonyWidthClass.EXPANDED, tablet840.widthClass)
        assertEquals(4, tablet840.starterColumns)
        assertTrue(tablet840.usePermanentDrawer)
        assertTrue(tablet840.useSplitPreview)

        val tablet1280 = computeAdaptiveSpec(widthDp = 1280, heightDp = 800, fontScale = 1.0f)
        assertEquals(HarmonyWidthClass.EXPANDED, tablet1280.widthClass)
        assertEquals(4, tablet1280.starterColumns)
        assertTrue(tablet1280.usePermanentDrawer)
        assertTrue(tablet1280.useSplitPreview)

        val landscape400 = computeAdaptiveSpec(widthDp = 840, heightDp = 400, fontScale = 1.0f)
        assertTrue(landscape400.isCompactHeight)
        assertEquals(HarmonyWidthClass.EXPANDED, landscape400.widthClass)

        val tabletop = computeAdaptiveSpec(
            widthDp = 674,
            heightDp = 841,
            fontScale = 1.0f,
            isTabletop = true,
            hasSeparatingHinge = true,
        )
        assertEquals(HarmonyWidthClass.MEDIUM, tabletop.widthClass)
        assertTrue(tabletop.isTabletop)
        assertTrue(tabletop.hasSeparatingHinge)
    }

    @Test
    fun webResearchEngineBlocksLoopbackPrivateLinkLocalCgnatUlaAndAllowsPublicIps() {
        fun v4(a: Int, b: Int, c: Int, d: Int): InetAddress =
            InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))

        val blocked = listOf(
            v4(127, 0, 0, 1), // IPv4 loopback
            v4(0, 0, 0, 0), // unspecified
            v4(10, 0, 0, 1), // RFC-1918 10/8
            v4(172, 16, 0, 5), // RFC-1918 172.16/12
            v4(192, 168, 1, 10), // RFC-1918 192.168/16
            v4(169, 254, 169, 254), // link-local / cloud metadata
            v4(100, 64, 0, 1), // CGNAT 100.64/10
            InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 }), // IPv6 ::1
            InetAddress.getByAddress(ByteArray(16)), // IPv6 ::
            InetAddress.getByAddress(ByteArray(16).apply { this[0] = 0xFD.toByte(); this[15] = 1 }), // ULA fc00::/7
            InetAddress.getByAddress(ByteArray(16).apply { this[0] = 0xFE.toByte(); this[1] = 0x80.toByte(); this[15] = 1 }), // fe80::1
            InetAddress.getByAddress(
                byteArrayOf(
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0xFF.toByte(), 0xFF.toByte(),
                    127, 0, 0, 1,
                ),
            ), // ::ffff:127.0.0.1
        )
        for (addr in blocked) {
            assertTrue("Expected blocked non-public IP: $addr", WebResearchEngine.isBlockedInetAddress(addr))
        }

        val allowed = listOf(
            v4(1, 1, 1, 1),
            v4(8, 8, 8, 8),
            v4(93, 184, 216, 34),
            InetAddress.getByAddress(
                byteArrayOf(
                    0x26, 0x06, 0x28, 0x00, 0x02, 0x20, 0x00, 0x01,
                    0x02, 0x48, 0x18, 0x93.toByte(), 0x25, 0xC8.toByte(), 0x19, 0x46,
                ),
            ),
        )
        for (addr in allowed) {
            assertFalse("Expected allowed public IP: $addr", WebResearchEngine.isBlockedInetAddress(addr))
        }
    }

    @Test
    fun buildGradleDisablesLanguageSplitAndStripsDependencyAndVcsMetadata() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("enableSplit = false"))
        assertTrue(gradle.contains("dependenciesInfo"))
        assertTrue(gradle.contains("includeInApk = false"))
        assertTrue(gradle.contains("includeInBundle = false"))
        assertTrue(gradle.contains("vcsInfo"))
        assertTrue(gradle.contains("include = false"))
        assertTrue(gradle.contains("enableV1Signing = false"))
        assertTrue(gradle.contains("enableV2Signing = true"))
        assertTrue(gradle.contains("enableV3Signing = true"))
        assertTrue(gradle.contains("androidx.window:window:"))
        assertTrue(gradle.contains("androidx.lifecycle:lifecycle-runtime-compose:"))
        assertTrue(gradle.contains("androidx.profileinstaller:profileinstaller:"))
    }

    @Test
    fun liveArtifactPreviewHandlesOnRenderProcessGoneAndSplitsPaneCleanly() {
        val src = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveArtifactPreview.kt").readText()
        assertTrue(src.contains("override fun onRenderProcessGone("))
        assertTrue(src.contains("fun LiveArtifactPaneContent("))
        assertTrue(src.contains("onRelease ="))
        assertTrue(src.contains("decorFitsSystemWindows = false"))
        assertTrue(src.contains("writeNamedExportFile(") || src.contains("writeShareableExportFile("))
    }

    @Test
    fun modelTransferJobServiceUsesConcurrentHashMapAndCoroutineIsActive() {
        val src = resolveAppFile("src/main/java/com/harmony/qwen4/models/ModelDownloadWorker.kt").readText()
        assertTrue(src.contains("ConcurrentHashMap<Int, Job>()"))
        assertTrue(src.contains("CoroutineStart.LAZY"))
        assertTrue(src.contains("!coroutineContext.isActive"))
    }

    @Test
    fun cameraCapturePathsSurviveProcessDeathViaRememberSaveable() {
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("var pendingCameraPath by rememberSaveable"))
        val liveSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        assertTrue(liveSrc.contains("var pendingCameraPath by rememberSaveable"))
    }

    @Test
    fun filePathsXmlDeclaresExportsAndSharedMediaAndMediaCacheUsesUuidShares() {
        val fp = resolveAppFile("src/main/res/xml/file_paths.xml").readText()
        assertTrue(fp.contains("path=\"camera_captures/\""))
        assertTrue(fp.contains("path=\"exports/\""))
        assertTrue(fp.contains("path=\"shared_media/\""))

        val cacheSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaCache.kt").readText()
        assertTrue(cacheSrc.contains("fun writeShareableExportFile("))
        assertTrue(cacheSrc.contains("UUID.randomUUID()"))
    }

    @Test
    fun dspSkelExtractorRemovesHiddenSystemPropertiesReflection() {
        val src = resolveAppFile("src/main/java/com/harmony/qwen4/engine/DspSkelExtractor.kt").readText()
        assertFalse(
            "Hidden android.os.SystemProperties reflection must be removed for Play Pre-Launch compliance",
            src.contains("android.os.SystemProperties"),
        )
        assertTrue(src.contains("waitFor(2, TimeUnit.SECONDS)"))
    }

    @Test
    fun baselineAndStartupProfilesExistWithValidHrfRules() {
        val baseline = resolveAppFile("src/main/baseline-prof.txt")
        val startup = resolveAppFile("src/main/baselineProfiles/startup-prof.txt")
        assertTrue(baseline.isFile)
        assertTrue(startup.isFile)

        val bText = baseline.readText()
        val sText = startup.readText()
        for (cls in listOf("MainActivity;", "ChatScreenKt;", "HarmonyViewModel;", "ChatHistoryStore;", "MarkdownParser;", "MediaCache;")) {
            assertTrue("baseline-prof.txt missing $cls", bText.contains(cls))
            assertTrue("startup-prof.txt missing $cls", sText.contains(cls))
        }
    }

    @Test
    fun ciDependabotAndReleaseWorkflowsAreConfiguredProperly() {
        val dep = resolveRepoFile(".github/dependabot.yml")
        assertTrue(dep.isFile)
        assertTrue(dep.readText().contains("package-ecosystem: \"gradle\""))
        assertTrue(dep.readText().contains("package-ecosystem: \"github-actions\""))

        val rel = resolveRepoFile(".github/workflows/release.yml")
        assertTrue(rel.isFile)
        val relText = rel.readText()
        assertTrue(relText.contains("bundlePlayRelease"))
        assertTrue(relText.contains("assembleSideloadRelease"))
        assertTrue(relText.contains("SHA256SUMS.txt"))
        assertTrue(relText.contains("actions/attest-build-provenance"))
        assertTrue(relText.contains("ZIPALIGN"))
        assertTrue(relText.contains("-c -P 16 4"))

        val ci = resolveRepoFile(".github/workflows/android-ci.yml").readText()
        assertTrue(ci.contains("contents: read"))
        assertTrue(ci.contains(":app:assemblePlayDebug"))
        assertTrue(ci.contains(":app:assembleSideloadDebug"))
        assertTrue(ci.contains(":app:processPlayReleaseMainManifest"))
        assertTrue(ci.contains("-c -P 16 4"))
        assertTrue(ci.contains("ENGINE_VERSION.json"))
        assertTrue(ci.contains("\n  verify:\n"))

        val ciVerify = resolveRepoFile(".github/workflows/ci-verify.yml").readText()
        assertTrue(ciVerify.contains("contents: read"))
        assertTrue(ciVerify.contains("Hygiene, ENGINE_VERSION Schema & Zero-Binary Gate"))
        assertTrue(ciVerify.contains("Dual-Flavor Unit Tests, Play Lint & Merged Manifest Audit"))
        assertTrue(ciVerify.contains(":app:testPlayDebugUnitTest"))
        assertTrue(ciVerify.contains(":app:testSideloadDebugUnitTest"))
        assertTrue(ciVerify.contains(":app:lintVitalPlayRelease"))
        assertTrue(ciVerify.contains(":app:processPlayReleaseMainManifest"))
    }

    @Test
    fun harmonyAppAndChatScreenWireAdaptiveDrawerSplitPreviewKeyboardAndMemoryTrim() {
        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("PermanentNavigationDrawer"))
        assertTrue(appSrc.contains("collectAsStateWithLifecycle()"))
        assertTrue(appSrc.contains("var dest by rememberSaveable"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("LiveArtifactPaneContent("))
        assertTrue(chatSrc.contains("onPreviewKeyEvent"))
        assertTrue(chatSrc.contains("Key.Enter"))
        assertTrue(chatSrc.contains("sizeIn(minWidth = 48.dp, minHeight = 48.dp)"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("MediaCache.clearMemoryCache()"))
        assertTrue(vmSrc.contains("MarkdownParser.clearParsedCache()"))
        assertTrue(vmSrc.contains("historyStore.close()"))
        assertTrue(vmSrc.contains("appContext.stopService("))
    }

    @Test
    fun engineServiceApiClientMediaEncoderAndTileServiceEnforceP0Invariants() {
        val engSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engSrc.contains("private fun failAndStop("))
        assertTrue(engSrc.contains("SystemClock.elapsedRealtime()"))

        val apiSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/HarmonyApiClient.kt").readText()
        assertTrue(apiSrc.contains("invokeOnCompletion"))
        assertTrue(apiSrc.contains("if (t is CancellationException) throw t"))

        val encSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaEncoder.kt").readText()
        assertFalse("MediaEncoder must stream via BitmapFactory without full-file readBytes()", encSrc.contains(".readBytes()"))

        val tileSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyApiTileService.kt").readText()
        assertTrue(tileSrc.contains("withContext(Dispatchers.Main)"))
    }

    @Test
    fun fasilaSansFontAndProguardFullModeRulesArePresent() {
        val fasila = resolveAppFile("src/main/res/font/fasila_sans_variable.ttf")
        assertTrue(fasila.isFile)
        assertTrue(fasila.length() > 500_000L)
        val ibmFiles = fasila.parentFile!!.listFiles { _, name -> name.startsWith("ibm_plex_sans_arabic_") }.orEmpty()
        assertTrue(ibmFiles.isEmpty())

        val proguard = resolveAppFile("proguard-rules.pro").readText()
        assertTrue(proguard.contains("includedescriptorclasses"))
        assertTrue(proguard.contains("-keepclassmembers enum com.harmony.qwen4.**"))
        assertTrue(proguard.contains("public <init>(android.content.Context, androidx.work.WorkerParameters);"))
    }
}
