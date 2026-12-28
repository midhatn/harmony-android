// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.agent.InMemoryAgentStateStore
import com.harmony.qwen4.agent.ParallelAgentOrchestrator
import com.harmony.qwen4.data.IncomingIntentParser
import com.harmony.qwen4.data.ParsedIncomingEntry
import com.harmony.qwen4.data.SafPathSecurity
import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.engine.HarmonyQuickTileService
import com.harmony.qwen4.reflex.ReflexBackend
import com.harmony.qwen4.reflex.ReflexBusPacingPolicy
import com.harmony.qwen4.reflex.ReflexBusPacingStage
import com.harmony.qwen4.reflex.ReflexNativeBridge
import com.harmony.qwen4.reflex.ReflexNativeEngine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier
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
    fun reflexNativeEngineDegradesGracefullyWhenLibraryOrModelUnavailable() {
        val unavailableBackend = FakeReflexBackend(isAvailable = false)
        val engineNoLib = ReflexNativeEngine(unavailableBackend)
        val modelFile = tempFolder.newFile("reflex_test.q4rf").apply { writeBytes(ByteArray(128) { 1 }) }

        assertFalse(engineNoLib.isLibraryAvailable)
        assertFalse(engineNoLib.openIfAvailable(modelFile))
        assertFalse(engineNoLib.isReady)
        assertEquals(ReflexNativeEngine.ERR_UNAVAILABLE, engineNoLib.createSlot())
        assertFalse(engineNoLib.selectSlot(0))
        assertFalse(engineNoLib.resetSlot(0))
        assertFalse(engineNoLib.destroySlot(0))
        assertNull(engineNoLib.routeIntentJson(intArrayOf(1, 2, 3), intArrayOf(10, 11), intArrayOf(20)))
        engineNoLib.cancel()
        engineNoLib.clearCancel()
        val statsNoLib = JSONObject(engineNoLib.statsJson())
        assertFalse(statsNoLib.getBoolean("available"))
        assertFalse(statsNoLib.getBoolean("ready"))

        // Available library, missing or non-.q4rf model -> fail closed cleanly without crashing
        val availableBackend = FakeReflexBackend(isAvailable = true)
        val engineNoModel = ReflexNativeEngine(availableBackend)
        assertFalse(engineNoModel.openIfAvailable(null))
        assertFalse(engineNoModel.openIfAvailable(File(tempFolder.root, "does_not_exist.q4rf")))
        val wrongExt = tempFolder.newFile("weights.bin").apply { writeBytes(ByteArray(64) { 2 }) }
        assertFalse(engineNoModel.openIfAvailable(wrongExt))
        assertFalse(engineNoModel.isReady)
        engineNoModel.close()
    }

    @Test
    fun reflexNativeEnginePacingPolicyMultiSlotRoutingAndCancelIntegration() {
        val backend = FakeReflexBackend(isAvailable = true)
        val engine = ReflexNativeEngine(backend)
        val modelFile = tempFolder.newFile("qwen4_reflex.q4rf").apply { writeBytes(ByteArray(256) { 7 }) }

        assertTrue(engine.openIfAvailable(modelFile, numThreads = 2, maxCtx = 2048))
        assertTrue(engine.isReady)

        // Dynamic LPDDR5X bus pacing stages: DiT -> 20 tok/s, VAE -> 12 tok/s, Idle -> 0 tok/s
        assertEquals(20.0f, ReflexBusPacingPolicy.tpsCapFor(ReflexBusPacingStage.HMX_DIT), 0.001f)
        assertEquals(12.0f, ReflexBusPacingPolicy.tpsCapFor(ReflexBusPacingStage.VAE), 0.001f)
        assertEquals(0.0f, ReflexBusPacingPolicy.tpsCapFor(ReflexBusPacingStage.IDLE), 0.001f)

        assertEquals(20.0f, engine.applyBusPacing(ReflexBusPacingStage.HMX_DIT), 0.001f)
        assertEquals(20.0f, backend.lastTpsCap, 0.001f)
        assertEquals(12.0f, engine.applyBusPacing(ReflexBusPacingStage.VAE), 0.001f)
        assertEquals(12.0f, backend.lastTpsCap, 0.001f)
        assertEquals(0.0f, engine.applyBusPacing(ReflexBusPacingStage.IDLE), 0.001f)
        assertEquals(0.0f, backend.lastTpsCap, 0.001f)

        // HardwareLeaseState integration via ParallelAgentOrchestrator
        val orch = ParallelAgentOrchestrator(
            store = InMemoryAgentStateStore(),
            reflexEngine = engine,
        )
        assertTrue(orch.isReflexEngineReady)
        assertEquals(20.0f, orch.applyReflexLeasePacing(HardwareLeaseState.RUNNING_EPHEMERAL, isVaePhase = false), 0.001f)
        assertEquals(20.0f, engine.currentTpsCap, 0.001f)
        assertEquals(12.0f, orch.applyReflexLeasePacing(HardwareLeaseState.RUNNING_EPHEMERAL, isVaePhase = true), 0.001f)
        assertEquals(12.0f, engine.currentTpsCap, 0.001f)
        assertEquals(0.0f, orch.applyReflexLeasePacing(HardwareLeaseState.IDLE, isVaePhase = false), 0.001f)
        assertEquals(0.0f, engine.currentTpsCap, 0.001f)

        // NaN / negative TPS caps clamp safely to 0.0f
        assertTrue(engine.applyTpsCap(Float.NaN))
        assertEquals(0.0f, engine.currentTpsCap, 0.001f)
        assertTrue(engine.applyTpsCap(-5.0f))
        assertEquals(0.0f, engine.currentTpsCap, 0.001f)

        // Multi-slot + intent routing + orchestrator kill-switch cancel propagation
        val s0 = engine.createSlot()
        val s1 = engine.createSlot()
        assertEquals(0, s0)
        assertEquals(1, s1)
        assertTrue(engine.selectSlot(s1))
        assertTrue(engine.resetSlot(s1))

        val routeJson = engine.routeIntentJson(
            promptIds = intArrayOf(11, 22, 33),
            routeTokenIds = intArrayOf(100, 101, 102, 103),
            handleTokenIds = intArrayOf(200, 201),
            enforceNoneForLocal = true,
        )
        assertNotNull(routeJson)
        assertEquals("LOCAL", JSONObject(routeJson!!).getString("route"))

        orch.cancelAllBackground()
        assertEquals(1, backend.cancelCount)
        engine.clearCancel()
        assertEquals(1, backend.clearCancelCount)

        assertTrue(engine.destroySlot(s1))
        orch.shutdown()
        engine.close()
        assertFalse(engine.isReady)
        assertTrue(backend.closed)
    }

    @Test
    fun reflexNativeBridgeDeclaresAll17JniNativeMethods() {
        val expected = setOf(
            "nativeOpen",
            "nativeReset",
            "nativeSetBusPace",
            "nativeSetCoreAffinity",
            "nativeCancel",
            "nativePrefill",
            "nativeStep",
            "nativeGenerate",
            "nativeGetStatsJson",
            "nativeClose",
            "nativeSlotCreate",
            "nativeSlotReset",
            "nativeSlotSelect",
            "nativeSlotDestroy",
            "nativeSetTpsCap",
            "nativeClearCancel",
            "nativeRouteIntentJson",
        )
        val declaredNative = ReflexNativeBridge::class.java.declaredMethods
            .filter { Modifier.isNative(it.modifiers) && Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
        assertEquals(expected, declaredNative)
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

        val proguardText = proguardFile.readText()
        assertTrue(proguardText.contains("com.harmony.qwen4.reflex.ReflexNativeBridge"))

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

    private class FakeReflexBackend(
        override val isAvailable: Boolean,
    ) : ReflexBackend {
        override val unavailableReason: String = if (isAvailable) "" else "unavailable in test"
        var lastTpsCap: Float = 0.0f
        var cancelCount: Int = 0
        var clearCancelCount: Int = 0
        var closed: Boolean = false
        private var nextSlot = 0
        private val activeSlots = linkedSetOf<Int>()

        override fun open(
            q4rfPath: String,
            numThreads: Int,
            maxCtx: Int,
            coreMask: Long,
            busPaceMaxTokS: Float,
            verifySha256: Boolean,
        ): Long {
            lastTpsCap = busPaceMaxTokS
            return if (isAvailable && q4rfPath.endsWith(".q4rf")) 0x1234L else 0L
        }

        override fun reset(handle: Long) = Unit
        override fun setBusPace(handle: Long, maxTokS: Float): Int {
            lastTpsCap = maxTokS
            return 0
        }

        override fun setCoreAffinity(handle: Long, coreMask: Long): Long = coreMask
        override fun cancel(handle: Long) {
            cancelCount++
        }

        override fun clearCancel(handle: Long) {
            clearCancelCount++
        }

        override fun prefill(handle: Long, tokenIds: IntArray): Int = tokenIds.size
        override fun step(handle: Long, tokenId: Int, temperature: Float, topK: Int, topP: Float, seed: Long): Int = 42
        override fun generate(
            handle: Long,
            promptIds: IntArray,
            maxNewTokens: Int,
            temperature: Float,
            topK: Int,
            topP: Float,
            seed: Long,
        ): IntArray = IntArray(maxNewTokens.coerceAtLeast(1)) { 7 }

        override fun getStatsJson(handle: Long): String =
            """{"available":true,"ready":true,"tps_cap":$lastTpsCap,"slots":${activeSlots.size}}"""

        override fun close(handle: Long) {
            closed = true
            activeSlots.clear()
        }

        override fun slotCreate(handle: Long): Int {
            val id = nextSlot++
            activeSlots += id
            return id
        }

        override fun slotReset(handle: Long, slotId: Int): Int = if (slotId in activeSlots) 0 else -1
        override fun slotSelect(handle: Long, slotId: Int): Int = if (slotId in activeSlots) 0 else -1
        override fun slotDestroy(handle: Long, slotId: Int): Int = if (activeSlots.remove(slotId)) 0 else -1
        override fun setTpsCap(handle: Long, maxTps: Float): Int {
            lastTpsCap = maxTps
            return 0
        }

        override fun routeIntentJson(
            handle: Long,
            promptIds: IntArray,
            routeTokenIds: IntArray,
            handleTokenIds: IntArray,
            enforceNoneForLocal: Boolean,
        ): String = """{"route":"LOCAL","handle":"NONE","confidence":0.99}"""
    }
}
