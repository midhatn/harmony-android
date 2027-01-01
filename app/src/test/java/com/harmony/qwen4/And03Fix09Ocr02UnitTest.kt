// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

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
    fun phase0PlaySafeManifestDropsSideloadCuaAndPermissionsAcrossAllFlavors() {
        val mainManifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        val playManifest = resolveAppFile("src/play/AndroidManifest.xml").readText()
        val sideloadManifest = resolveAppFile("src/sideload/AndroidManifest.xml").readText()
        assertFalse(mainManifest.contains("SYSTEM_ALERT_WINDOW"))
        assertFalse(mainManifest.contains("FOREGROUND_SERVICE_MEDIA_PROJECTION"))
        assertFalse(mainManifest.contains("BIND_NOTIFICATION_LISTENER_SERVICE"))
        assertTrue(playManifest.contains("SYSTEM_ALERT_WINDOW") && playManifest.contains("tools:node=\"remove\""))
        assertTrue(playManifest.contains("FOREGROUND_SERVICE_MEDIA_PROJECTION") && playManifest.contains("tools:node=\"remove\""))
        assertFalse("Play-banned SideloadScreenCoPilotService must be removed", sideloadManifest.contains("SideloadScreenCoPilotService"))
        assertFalse("Play-banned SideloadNotificationReplyBridge must be removed", sideloadManifest.contains("SideloadNotificationReplyBridge"))
        assertFalse("SYSTEM_ALERT_WINDOW must be removed from sideload manifest", sideloadManifest.contains("android.permission.SYSTEM_ALERT_WINDOW"))
        assertFalse("FOREGROUND_SERVICE_MEDIA_PROJECTION must be removed from sideload manifest", sideloadManifest.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION"))
        assertFalse(resolveAppFile("src/main/java/com/harmony/qwen4/MainActivity.kt").readText().contains("SideloadCuaController"))
    }

    @Test
    fun waraqaTurathH96CatalogEntryIsApache2AndInCoreBundle() {
        assertEquals(ModelRole.OCR_PACK, ModelRole.fromWire("", ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME))
        assertEquals(ModelRole.QURAN_DB, ModelRole.fromWire("", ModelCatalog.V8_QURAN_DB_FILENAME))
        assertEquals(ModelRole.WARMSEED, ModelRole.fromWire("", ModelCatalog.V8_PLE_WARMSEED_FILENAME))

        val turathArt = ModelCatalog.defaultArtifacts.firstOrNull {
            it.filename == ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME
        }
        assertNotNull("Expected waraqa_turath_h96_q8.q4ocr in ModelCatalog", turathArt)
        assertEquals(ModelRole.OCR_PACK, turathArt!!.role)
        assertEquals(ModelCatalog.OCR_WARAQA_TURATH_H96_SIZE_BYTES, turathArt.sizeBytes)
        assertEquals(ModelCatalog.OCR_WARAQA_TURATH_H96_SHA256, turathArt.sha256)
        assertTrue(turathArt.recommended)
        assertTrue(turathArt.description.contains("Apache-2.0"))
        assertTrue(ModelCatalog.isAllowedDownloadUrl(turathArt.downloadUrl))

        val bundle = ModelCatalog.defaultBundleArtifacts()
        assertTrue(bundle.any { it.role == ModelRole.OCR_PACK && it.filename == ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME })
        assertTrue(bundle.any { it.role == ModelRole.QURAN_DB && it.filename == ModelCatalog.V8_QURAN_DB_FILENAME })
        assertTrue(bundle.any { it.role == ModelRole.WARMSEED && it.filename == ModelCatalog.V8_PLE_WARMSEED_FILENAME })

        val vmSrc = ViewModelTestSourceHelper.readCombinedViewModelSourceFromCwd()
        assertTrue(vmSrc.contains("WaraqaOcrService.setSelectedOcrPack("))
    }

    @Test
    fun ocr02PackResolverSelectsTurathH96WhenDownloadedAndFailsClosedWhenMissing() {
        val dir = tempFolder.newFolder("ocr_packs")
        val turathFile = File(dir, "waraqa_turath_h96_q8.q4ocr").apply { writeBytes("Q4OCR001_TURATH_H96".toByteArray()) }
        val missingFile = File(dir, "missing_turath.q4ocr")

        val (fMissing, cMissing) = WaraqaOcrService.resolveModelFileForChoice(
            choice = WaraqaOcrPackChoice.TURATH_H96_PRO,
            externalTurathFile = missingFile,
        )
        assertEquals(null, fMissing)
        assertEquals(WaraqaOcrPackChoice.TURATH_H96_PRO, cMissing)

        val (fPresent, cPresent) = WaraqaOcrService.resolveModelFileForChoice(
            choice = WaraqaOcrPackChoice.TURATH_H96_PRO,
            externalTurathFile = turathFile,
        )
        assertEquals(turathFile, fPresent)
        assertEquals(WaraqaOcrPackChoice.TURATH_H96_PRO, cPresent)

        // Legacy wire values map cleanly to TURATH_H96_PRO in v5.0
        assertEquals(WaraqaOcrPackChoice.TURATH_H96_PRO, WaraqaOcrPackChoice.fromWire("turath_h96_pro"))
        assertEquals(WaraqaOcrPackChoice.TURATH_H96_PRO, WaraqaOcrPackChoice.fromWire("day_one_v1"))
        assertEquals(WaraqaOcrPackChoice.TURATH_H96_PRO, WaraqaOcrPackChoice.fromWire("unknown"))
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
