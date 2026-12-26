// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.view.MotionEvent
import com.harmony.app.cua.SideloadCuaController
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ocr.WaraqaOcrPackChoice
import com.harmony.qwen4.ocr.WaraqaOcrService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class And03Fix09Ocr02UnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate app file $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun and03PlayFlavorCompilesStrictNoOpStubWhileSideloadFlavorImplementsDevOptionsCua() {
        val isPlay = BuildConfig.FLAVOR_LABEL == "play"
        if (isPlay) {
            assertFalse("Play flavor SideloadCuaController.isSupported MUST be false", SideloadCuaController.isSupported)
            assertFalse(SideloadCuaController.uiState.value.supported)
            assertFalse(SideloadCuaController.setConsentAndEnabled(enabled = true, consentGranted = true))
            assertFalse(SideloadCuaController.beginAutonomousStep("tap button", 500, 500))
            assertFalse(SideloadCuaController.onHardwareTouchSignal(deviceId = 5, actionMasked = MotionEvent.ACTION_DOWN))
        } else {
            assertTrue("Sideload flavor SideloadCuaController.isSupported MUST be true", SideloadCuaController.isSupported)
            assertTrue(SideloadCuaController.uiState.value.supported)
        }

        // Static source audit: Play flavor stub must contain ZERO forbidden classes/APIs (strip comments)
        val blockCommentRe = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
        val lineCommentRe = Regex("//[^\n]*")
        val playStubCode = lineCommentRe.replace(
            blockCommentRe.replace(
                resolveAppFile("src/play/java/com/harmony/app/cua/SideloadCuaController.kt").readText(),
                "",
            ),
            "",
        )
        for (forbidden in listOf(
            "VirtualDisplay",
            "DisplayManager",
            "DEVELOPMENT_SETTINGS_ENABLED",
            "AccessibilityService",
            "MediaProjection",
            "SYSTEM_ALERT_WINDOW",
        )) {
            assertFalse("Play stub code must NOT reference $forbidden", playStubCode.contains(forbidden))
        }

        // Static source audit: Sideload implementation has Dev Options gate, 3 backends, hardware touch kill switch
        val sideloadSrc = resolveAppFile("src/sideload/java/com/harmony/app/cua/SideloadCuaController.kt").readText()
        assertTrue(sideloadSrc.contains("Settings.Global.DEVELOPMENT_SETTINGS_ENABLED"))
        assertTrue(sideloadSrc.contains("ADB_TLS"))
        assertTrue(sideloadSrc.contains("SHIZUKU"))
        assertTrue(sideloadSrc.contains("VIRTUAL_DISPLAY_MIRROR"))
        assertTrue(sideloadSrc.contains("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY"))
        assertTrue(sideloadSrc.contains("HARDWARE_TOUCH_KILL_SWITCH"))
        assertTrue(sideloadSrc.contains("PearlCursorOverlayState"))
        val sideloadCodeOnly = lineCommentRe.replace(blockCommentRe.replace(sideloadSrc, ""), "")
        assertFalse("Sideload CUA must not use AccessibilityService", sideloadCodeOnly.contains("AccessibilityService"))

        // Manifest separation: sideload-only permissions strictly absent from main, removed in play, sideload-only in sideload
        val mainManifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        val playManifest = resolveAppFile("src/play/AndroidManifest.xml").readText()
        val sideloadManifest = resolveAppFile("src/sideload/AndroidManifest.xml").readText()
        assertFalse(mainManifest.contains("SYSTEM_ALERT_WINDOW"))
        assertFalse(mainManifest.contains("FOREGROUND_SERVICE_MEDIA_PROJECTION"))
        assertFalse(mainManifest.contains("BIND_NOTIFICATION_LISTENER_SERVICE"))
        assertTrue(playManifest.contains("SYSTEM_ALERT_WINDOW") && playManifest.contains("tools:node=\"remove\""))
        assertTrue(playManifest.contains("FOREGROUND_SERVICE_MEDIA_PROJECTION") && playManifest.contains("tools:node=\"remove\""))
        assertTrue(sideloadManifest.contains("android.permission.SYSTEM_ALERT_WINDOW"))
        assertTrue(sideloadManifest.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION"))
        assertTrue(sideloadManifest.contains("SideloadScreenCoPilotService"))
        assertTrue(sideloadManifest.contains("SideloadNotificationReplyBridge"))

        // MainActivity & Settings wiring checks
        val mainActSrc = resolveAppFile("src/main/java/com/harmony/qwen4/MainActivity.kt").readText()
        assertTrue(mainActSrc.contains("SideloadCuaController.onDispatchTouchEvent("))
        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("SideloadCuaController.isSupported && state.sideloadCuaState.developerOptionsEnabled"))
    }

    @Test
    fun fix09AndOcr02CatalogEntriesAreOptionalApache2AndProperlyTyped() {
        assertEquals(ModelRole.REFLEX, ModelRole.fromWire("", ModelCatalog.REFLEX_QWEN35_FILENAME))
        assertEquals(ModelRole.OCR_PACK, ModelRole.fromWire("", ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME))
        assertEquals(ModelRole.OCR_PACK, ModelRole.fromWire("", ModelCatalog.V8_NUQTA_OCR_FILENAME))
        assertEquals(ModelRole.QURAN_DB, ModelRole.fromWire("", ModelCatalog.V8_QURAN_DB_FILENAME))
        assertEquals(ModelRole.WARMSEED, ModelRole.fromWire("", ModelCatalog.V8_PLE_WARMSEED_FILENAME))

        val nuqtaArt = ModelCatalog.defaultArtifacts.firstOrNull {
            it.filename == ModelCatalog.V8_NUQTA_OCR_FILENAME
        }
        assertNotNull("Expected nuqta_08b_harmony_v8_uthmani_v6_q8.q4vo in ModelCatalog", nuqtaArt)
        assertEquals(ModelRole.OCR_PACK, nuqtaArt!!.role)
        assertEquals(952_755_712L, nuqtaArt.sizeBytes)
        assertEquals("a0b2195a3eb35f5b50f52afdc470750443907d562249c9483b98bb88cd745cc1", nuqtaArt.sha256)
        assertTrue(nuqtaArt.recommended)
        assertTrue(nuqtaArt.description.contains("Apache-2.0"))
        assertTrue(ModelCatalog.isAllowedDownloadUrl(nuqtaArt.downloadUrl))

        val bundle = ModelCatalog.defaultBundleArtifacts()
        assertTrue(bundle.any { it.role == ModelRole.OCR_PACK && it.filename == ModelCatalog.V8_NUQTA_OCR_FILENAME })
        assertTrue(bundle.any { it.role == ModelRole.QURAN_DB && it.filename == ModelCatalog.V8_QURAN_DB_FILENAME })
        assertTrue(bundle.any { it.role == ModelRole.WARMSEED && it.filename == ModelCatalog.V8_PLE_WARMSEED_FILENAME })

        // Verify ViewModel activates reflexEngine.openIfAvailable(...) and closes on onCleared()
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("reflexEngine.openIfAvailable("))
        assertTrue(vmSrc.contains("reflexEngine.close()"))
        assertTrue(vmSrc.contains("WaraqaOcrService.setSelectedOcrPack("))
    }

    @Test
    fun ocr02PackResolverSelectsTurathH96WhenDownloadedAndFallsBackToDayOneV1WhenMissing() {
        val dir = tempFolder.newFolder("ocr_packs")
        val bundledV1 = File(dir, "waraqa_v1_q8.q4ocr").apply { writeBytes("Q4OCR001_V1_DATA".toByteArray()) }
        val turathFile = File(dir, "waraqa_turath_h96_q8.q4ocr").apply { writeBytes("Q4OCR001_TURATH_H96".toByteArray()) }
        val missingFile = File(dir, "missing_turath.q4ocr")

        // 1. Day-1 choice always uses bundled Waraqa v1
        val (f1, c1) = WaraqaOcrService.resolveModelFileForChoice(
            choice = WaraqaOcrPackChoice.DAY_ONE_V1,
            bundledModelFile = bundledV1,
            externalTurathFile = turathFile,
        )
        assertEquals(bundledV1, f1)
        assertEquals(WaraqaOcrPackChoice.DAY_ONE_V1, c1)

        // 2. Turath H=96 chosen when NOT downloaded -> graceful fallback to bundled Waraqa v1
        val (f2, c2) = WaraqaOcrService.resolveModelFileForChoice(
            choice = WaraqaOcrPackChoice.TURATH_H96_PRO,
            bundledModelFile = bundledV1,
            externalTurathFile = missingFile,
        )
        assertEquals(bundledV1, f2)
        assertEquals(WaraqaOcrPackChoice.DAY_ONE_V1, c2)

        // 3. Turath H=96 chosen AND present on disk -> switches cleanly to Turath H=96 Pro
        val (f3, c3) = WaraqaOcrService.resolveModelFileForChoice(
            choice = WaraqaOcrPackChoice.TURATH_H96_PRO,
            bundledModelFile = bundledV1,
            externalTurathFile = turathFile,
        )
        assertEquals(turathFile, f3)
        assertEquals(WaraqaOcrPackChoice.TURATH_H96_PRO, c3)

        // Wire parsing round-trip
        assertEquals(WaraqaOcrPackChoice.DAY_ONE_V1, WaraqaOcrPackChoice.fromWire("day_one_v1"))
        assertEquals(WaraqaOcrPackChoice.TURATH_H96_PRO, WaraqaOcrPackChoice.fromWire("turath_h96_pro"))
        assertEquals(WaraqaOcrPackChoice.DAY_ONE_V1, WaraqaOcrPackChoice.fromWire("unknown"))

        // Settings UI wires WaraqaOcrPackChoice selector
        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("WaraqaOcrPackChoice.entries"))
        assertTrue(settingsSrc.contains("vm.setSelectedWaraqaOcrPack("))
    }

    @Test
    fun v6bHarmonyAcTrunkAndOverlaysArePinnedAndPromotedWithV5aV4FallbackIntact() {
        assertEquals(ModelGeneration.V8, ModelCatalog.detectGeneration("Qwen4-35B-A3B-Harmony-V8_fitq2.q4rm"))
        assertEquals(ModelGeneration.V6B, ModelCatalog.detectGeneration(ModelCatalog.V6B_TRUNK_FILENAME))
        assertEquals(ModelGeneration.V6B, ModelCatalog.detectGeneration(ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME))
        assertEquals(ModelGeneration.V6B, ModelCatalog.detectGeneration(ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME))

        // Legacy V6-B / V5-A / V4 trunks are retired from v4.0.0 MidhatN/Harmony-v4 download catalog
        assertFalse(ModelCatalog.defaultArtifacts.any { it.filename == ModelCatalog.V6B_TRUNK_FILENAME })
        assertFalse(ModelCatalog.defaultArtifacts.any { it.filename == ModelCatalog.V5A_TRUNK_FILENAME })
        assertFalse(ModelCatalog.defaultArtifacts.any { it.filename == ModelCatalog.V4_TRUNK_FILENAME })
        assertTrue(ModelCatalog.defaultArtifacts.all { it.downloadUrl.startsWith(ModelCatalog.HF_BASE_URL) })

        // Local pairing helper still matches V6-B Swift overlay when provided in a synthetic catalog
        val syntheticV6b = listOf(
            com.harmony.qwen4.models.ModelArtifact(
                id = "swift_v6b",
                name = "Swift V6B",
                filename = ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME,
                role = ModelRole.OVERLAY,
                sizeBytes = ModelCatalog.V6B_SWIFT_OVERLAY_SIZE_BYTES,
                sha256 = "12588c664b27f27cb83e7c79c639dc001e1f4725557e69e0d4ebd5f906d7dd8f",
                description = "Compat",
                generation = ModelGeneration.V6B,
            ),
        )
        assertEquals(
            ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME,
            ModelCatalog.resolveOverlayForTrunk(ModelCatalog.V6B_TRUNK_FILENAME, syntheticV6b)?.filename,
        )
    }
}
