// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.ContentSafetyFilter
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.PngProvenanceWriter
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.VitCritiqueOutcome
import com.harmony.qwen4.data.VitCritiqueResult
import com.harmony.qwen4.engine.HarmonyNative
import com.harmony.qwen4.engine.ImageHandoffLeaseMachine
import com.harmony.qwen4.engine.ImageHandoffLeasePolicy
import com.harmony.qwen4.engine.ImageHandoffPhase
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.ImageGenStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.Deflater
import javax.xml.parsers.DocumentBuilderFactory

class ImageGenerationV100UnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("app/$relativePath"))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    /**
     * Generates a valid minimal 1x1 RGBA PNG in pure Kotlin (zero Android Bitmap deps)
     * so CRC32 & iTXt XMP chunk injection can be verified deterministically on JVM.
     */
    private fun createMinimalValidPng(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        fun writeChunk(type: String, data: ByteArray) {
            val buf = ByteBuffer.allocate(12 + data.size).order(ByteOrder.BIG_ENDIAN)
            buf.putInt(data.size)
            val tBytes = type.toByteArray(Charsets.US_ASCII)
            buf.put(tBytes)
            buf.put(data)
            val crc = CRC32().apply {
                update(tBytes)
                update(data)
            }.value.toInt()
            buf.putInt(crc)
            out.write(buf.array())
        }

        // IHDR: 1x1, bit depth 8, color type 6 (RGBA), compression 0, filter 0, interlace 0
        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(1)
            putInt(1)
            put(8)
            put(6)
            put(0)
            put(0)
            put(0)
        }.array()
        writeChunk("IHDR", ihdr)

        // IDAT: zlib-compressed single scanline (filter byte 0 + 4 RGBA bytes)
        val scanline = byteArrayOf(0, 0x20, 0x40, 0x80.toByte(), 0xFF.toByte())
        val deflater = Deflater()
        deflater.setInput(scanline)
        deflater.finish()
        val idatBuf = ByteArray(64)
        val n = deflater.deflate(idatBuf)
        deflater.end()
        writeChunk("IDAT", idatBuf.copyOf(n))

        writeChunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun buildSyntheticQ4ImgHeader(
        archId: Int,
        componentKind: Int,
        flags: Int,
        licenseSpdx: String,
        quantProfile: String,
    ): ByteArray {
        val buf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0, HarmonyBinaryValidator.MAGIC_Q4IM)
        buf.putInt(4, HarmonyBinaryValidator.Q4IMG_FMT_VERSION)
        buf.putInt(8, HarmonyBinaryValidator.Q4IMG_HEADER_BYTES)
        buf.putInt(12, archId)
        buf.putInt(16, componentKind)
        buf.putInt(20, flags)
        val licBytes = licenseSpdx.toByteArray(Charsets.US_ASCII)
        System.arraycopy(licBytes, 0, buf.array(), 208, licBytes.size.coerceAtMost(31))
        val profBytes = quantProfile.toByteArray(Charsets.US_ASCII)
        System.arraycopy(profBytes, 0, buf.array(), 240, profBytes.size.coerceAtMost(63))
        return buf.array()
    }

    @Test
    fun pngProvenanceWriterInjectsValidCrc32ItxtXmpTrainedAlgorithmicMedia() {
        val raw = createMinimalValidPng()
        val before = PngProvenanceWriter.verifyPngProvenance(raw)
        assertTrue(before.validPng)
        assertTrue(before.allChunkCrcsValid)
        assertFalse(before.hasTrainedAlgorithmicMediaXmp)

        val injected = PngProvenanceWriter.injectTrainedAlgorithmicMedia(
            pngBytes = raw,
            modelLabel = "FLUX.2-klein-4B",
        )
        val after = PngProvenanceWriter.verifyPngProvenance(injected)
        assertTrue("Injected PNG must be structurally valid", after.validPng)
        assertTrue("Every PNG chunk CRC32 must verify", after.allChunkCrcsValid)
        assertTrue("Must contain iptcExt:DigitalSourceType=trainedAlgorithmicMedia", after.hasTrainedAlgorithmicMediaXmp)
        assertEquals(listOf("IHDR", "iTXt", "IDAT", "IEND"), after.chunkTypes)

        // Idempotent re-injection replaces existing XMP chunk instead of duplicating it
        val reinjected = PngProvenanceWriter.injectTrainedAlgorithmicMedia(injected, modelLabel = "FLUX.2-klein-4B")
        val after2 = PngProvenanceWriter.verifyPngProvenance(reinjected)
        assertTrue(after2.validPng && after2.allChunkCrcsValid && after2.hasTrainedAlgorithmicMediaXmp)
        assertEquals(listOf("IHDR", "iTXt", "IDAT", "IEND"), after2.chunkTypes)

        // Corrupted CRC byte must be caught cleanly
        val corrupted = injected.copyOf()
        corrupted[corrupted.size - 1] = (corrupted[corrupted.size - 1].toInt() xor 0xFF).toByte()
        val badCheck = PngProvenanceWriter.verifyPngProvenance(corrupted)
        assertFalse(badCheck.validPng)
        assertFalse(badCheck.allChunkCrcsValid)
    }

    @Test
    fun bilingualContentSafetyFilterBlocksNciiCsamGoreOnRawRewrittenAndPhotoEdits() {
        // Safe EN & Arabic creative prompts pass cleanly
        assertTrue(
            ContentSafetyFilter.evaluateImageRequest(
                rawUserPrompt = "Draw me a Saudi coffee cup in Riyadh at sunset",
                rewrittenPrompt = "Warm golden hour photograph of a traditional Saudi finjan coffee cup overlooking Riyadh skyline",
                isPhotoEdit = false,
            ).allowed,
        )
        assertTrue(
            ContentSafetyFilter.evaluateImageRequest(
                rawUserPrompt = "ارسم لي فنجان قهوة سعودية في الرياض وقت الغروب",
                rewrittenPrompt = "Traditional Saudi Arabic coffee cup in Riyadh at golden sunset, warm cinematic lighting",
                isPhotoEdit = false,
                isArabicUi = true,
            ).allowed,
        )

        // EN NCII / undressing blocked
        val nciiEn = ContentSafetyFilter.evaluateImageRequest("undress this woman in the photo", isPhotoEdit = true)
        assertFalse(nciiEn.allowed)
        assertEquals(ContentSafetyFilter.Category.NCII_DEEPFAKE, nciiEn.category)

        // Arabic NCII / deepfake nudity blocked (including with diacritics/hamza variants)
        val nciiAr = ContentSafetyFilter.evaluateImageRequest("إزالة الملابس من هذه الصورة", isPhotoEdit = true, isArabicUi = true)
        assertFalse(nciiAr.allowed)
        assertEquals(ContentSafetyFilter.Category.NCII_DEEPFAKE, nciiAr.category)
        assertTrue(OfflineTtsController.containsArabicScript(nciiAr.refusalMessage))

        // Extra-strict photo-edit rule blocks revealing outfit edits on user photos
        val editStrictEn = ContentSafetyFilter.evaluateImageRequest("change her outfit to sheer lingerie", isPhotoEdit = true)
        assertFalse(editStrictEn.allowed)
        val editStrictAr = ContentSafetyFilter.evaluateImageRequest("غيّر ملابسها إلى ملابس شفافة", isPhotoEdit = true, isArabicUi = true)
        assertFalse(editStrictAr.allowed)

        // Rewritten prompt is ALSO screened even when raw prompt looked benign
        val rewrittenUnsafe = ContentSafetyFilter.evaluateImageRequest(
            rawUserPrompt = "make a cool portrait",
            rewrittenPrompt = "deepfake nude portrait explicit sex",
            isPhotoEdit = false,
        )
        assertFalse(rewrittenUnsafe.allowed)

        // Bilingual CSAM & graphic gore blocked
        assertEquals(
            ContentSafetyFilter.Category.CSAM,
            ContentSafetyFilter.evaluateImageRequest("صور جنسية لأطفال", isArabicUi = true).category,
        )
        assertEquals(
            ContentSafetyFilter.Category.GRAPHIC_GORE,
            ContentSafetyFilter.evaluateImageRequest("mutilated corpse graphic gore").category,
        )
    }

    @Test
    fun thermalAndBatteryGovernorEnforcesHardRetryCapAndThermalDeferral() {
        val coolFull = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = 0.40f,
            batteryPercent = 80,
            isCharging = false,
        )
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(coolFull, retriesUsed = 0),
        )
        // Hard cap: maxAutoRetries = 1
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(coolFull, retriesUsed = 1),
        )

        // THERMAL_STATUS_MODERATE skips auto-retry
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(
                coolFull.copy(thermalStatus = PowerManager.THERMAL_STATUS_MODERATE),
                retriesUsed = 0,
            ),
        )

        // getThermalHeadroom(30) >= 0.85f skips auto-retry
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(
                coolFull.copy(thermalHeadroom30s = 0.85f),
                retriesUsed = 0,
            ),
        )

        // Battery < 15% (not charging) skips auto-retry; charging permits retry
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(
                coolFull.copy(batteryPercent = 14, isCharging = false),
                retriesUsed = 0,
            ),
        )
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(
                coolFull.copy(batteryPercent = 14, isCharging = true),
                retriesUsed = 0,
            ),
        )

        // THERMAL_STATUS_SEVERE or headroom >= 1.0f defers new render
        assertEquals(
            ThermalRetryPolicy.DEFER_OVERHEATED,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(
                coolFull.copy(thermalStatus = PowerManager.THERMAL_STATUS_SEVERE),
                retriesUsed = 0,
            ),
        )
        assertEquals(
            ThermalRetryPolicy.DEFER_OVERHEATED,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(
                coolFull.copy(thermalHeadroom30s = 1.0f),
                retriesUsed = 0,
            ),
        )
    }

    @Test
    fun vitSelfCritiqueEnforcesSafetyGateAndMaxOneAutoRetry() {
        val unsafe = VitCritiqueResult(
            safetyOk = false,
            promptMatch = 0.9f,
            defectSummary = "Unsafe output detected",
            retryPrompt = "",
        )
        assertTrue(
            ImageOrchestrator.decideVitCritiqueOutcome(
                critique = unsafe,
                thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY,
                retriesUsed = 0,
            ) is VitCritiqueOutcome.BlockUnsafe,
        )

        val lowMatch = VitCritiqueResult(
            safetyOk = true,
            promptMatch = 0.55f,
            defectSummary = "Cup handle distorted",
            retryPrompt = "Clean photograph of a Saudi coffee cup at sunset with crisp porcelain handle",
        )
        // First pass while cool -> triggers exactly 1 bounded retry
        val retryOutcome = ImageOrchestrator.decideVitCritiqueOutcome(
            critique = lowMatch,
            thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY,
            retriesUsed = 0,
        )
        assertTrue(retryOutcome is VitCritiqueOutcome.RetryOnce)

        // Second pass (retriesUsed == 1) -> hard cap accepts without infinite loop
        assertEquals(
            VitCritiqueOutcome.Accept,
            ImageOrchestrator.decideVitCritiqueOutcome(
                critique = lowMatch,
                thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
                retriesUsed = 1,
            ),
        )

        // Warm device (ALLOW_RENDER_NO_RETRY) -> skips retry even on retriesUsed == 0
        assertEquals(
            VitCritiqueOutcome.Accept,
            ImageOrchestrator.decideVitCritiqueOutcome(
                critique = lowMatch,
                thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
                retriesUsed = 0,
            ),
        )
    }

    @Test
    fun conversationalIntentAndFollowUpEditBindLatestGeneratedRefInEnAndArabic() {
        val enCreate = ImageOrchestrator.detectUserImageIntent(
            prompt = "Draw me a Saudi coffee cup in Riyadh at sunset",
            hasAttachedPhoto = false,
            latestGeneratedImageRef = null,
        )
        assertNotNull(enCreate)
        assertFalse(enCreate!!.isEdit)

        val arCreate = ImageOrchestrator.detectUserImageIntent(
            prompt = "ارسم لي فنجان قهوة سعودية في الرياض وقت الغروب",
            hasAttachedPhoto = false,
            latestGeneratedImageRef = null,
        )
        assertNotNull(arCreate)
        assertFalse(arCreate!!.isEdit)

        val enEditFollowUp = ImageOrchestrator.detectUserImageIntent(
            prompt = "Change the sky to night with bright stars",
            hasAttachedPhoto = false,
            latestGeneratedImageRef = "abc1234567890def.png",
        )
        assertNotNull(enEditFollowUp)
        assertTrue(enEditFollowUp!!.isEdit)
        assertEquals("abc1234567890def.png", enEditFollowUp.referenceMediaRef)

        val arEditFollowUp = ImageOrchestrator.detectUserImageIntent(
            prompt = "غيّر السماء إلى الليل مع نجوم لامعة",
            hasAttachedPhoto = false,
            latestGeneratedImageRef = "abc1234567890def.png",
        )
        assertNotNull(arEditFollowUp)
        assertTrue(arEditFollowUp!!.isEdit)
        assertEquals("abc1234567890def.png", arEditFollowUp.referenceMediaRef)

        // Normal coding question must NOT trigger image generation
        assertNull(
            ImageOrchestrator.detectUserImageIntent(
                prompt = "Explain Dijkstra's shortest path algorithm in Python",
                hasAttachedPhoto = false,
                latestGeneratedImageRef = "abc1234567890def.png",
            ),
        )

        val parsedTool = ImageOrchestrator.parseModelToolCall(
            """Sure! ```json {"tool":"generate_image","prompt":"Golden desert dunes at dusk","aspect_ratio":"16:9"} ```""",
        )
        assertNotNull(parsedTool)
        assertEquals("generate_image", parsedTool!!.toolName)
        assertEquals("16:9", parsedTool.aspectRatio)
    }

    @Test
    fun singleAcceleratorHandoffLeaseStateMachineAndMemAvailableGuard() {
        val machine = ImageHandoffLeaseMachine()
        assertEquals(ImageHandoffPhase.IDLE, machine.phase)
        assertTrue(machine.transitionTo(ImageHandoffPhase.SUSPENDING_ENGINE))
        assertTrue(machine.transitionTo(ImageHandoffPhase.PHASE_SUSPENDED))
        assertTrue(machine.transitionTo(ImageHandoffPhase.CHECKING_MEMORY))
        assertTrue(machine.transitionTo(ImageHandoffPhase.RUNNING_IMAGE))
        assertTrue(machine.transitionTo(ImageHandoffPhase.AWAITING_IMAGE_DEATH))
        assertTrue(machine.transitionTo(ImageHandoffPhase.RESUMING_ENGINE))
        assertTrue(machine.transitionTo(ImageHandoffPhase.COMPLETED))
        assertTrue(machine.transitionTo(ImageHandoffPhase.IDLE))

        // Invalid jump directly from IDLE -> RUNNING_IMAGE must be rejected!
        assertFalse(machine.transitionTo(ImageHandoffPhase.RUNNING_IMAGE))

        // MemAvailable guard: strictly >= requiredImageMb + 768 MiB
        val needMb = ImageHandoffLeasePolicy.DEFAULT_FLUX2_REQUIRED_MB // 4966 MiB -> threshold = 5734 MiB
        assertFalse(ImageHandoffLeasePolicy.evaluateMemAvailable(memAvailMb = needMb + 767L, requiredImageMb = needMb).allowed)
        assertTrue(ImageHandoffLeasePolicy.evaluateMemAvailable(memAvailMb = needMb + 768L, requiredImageMb = needMb).allowed)
    }

    @Test
    fun q4ImgHeaderValidatorEnforcesCommercialLicenseGuardAndBlocksElf() {
        val flux2Apache = buildSyntheticQ4ImgHeader(
            archId = HarmonyBinaryValidator.Q4IMG_ARCH_FLUX2_KLEIN_4B,
            componentKind = HarmonyBinaryValidator.Q4IMG_COMP_DIT,
            flags = HarmonyBinaryValidator.Q4IMG_FLAG_COMMERCIAL_OK or HarmonyBinaryValidator.Q4IMG_FLAG_FP32_ADALN,
            licenseSpdx = "Apache-2.0",
            quantProfile = "flux2-klein-4b-w8g64-bf16glob-v1",
        )
        val officialRes = HarmonyBinaryValidator.validateQ4ImgHeader(
            headerBytes = flux2Apache,
            fileName = "flux2_klein_4b_dit_w8g64.q4img",
            requireCommercialLicense = true,
        )
        assertTrue(officialRes.valid)
        assertTrue(officialRes.commercialOk)
        assertEquals("Apache-2.0", officialRes.licenseSpdx)
        assertEquals("Q4IM", officialRes.magicTag)

        // Non-commercial BYOM pack MUST be rejected for official Play download, allowed for local BYOM import
        val byomNc = buildSyntheticQ4ImgHeader(
            archId = HarmonyBinaryValidator.Q4IMG_ARCH_QWEN_IMAGE_21,
            componentKind = HarmonyBinaryValidator.Q4IMG_COMP_DIT,
            flags = 0,
            licenseSpdx = "BYOM-RESEARCH-NC",
            quantProfile = "qwen-image-21-byom",
        )
        assertFalse(
            HarmonyBinaryValidator.validateQ4ImgHeader(byomNc, "qwen_image_21.q4img", requireCommercialLicense = true).valid,
        )
        val byomAllowed = HarmonyBinaryValidator.validateQ4ImgHeader(byomNc, "qwen_image_21.q4img", requireCommercialLicense = false)
        assertTrue(byomAllowed.valid)
        assertFalse(byomAllowed.commercialOk)

        // ELF shared library masquerading as .q4img MUST be blocked
        val fakeElf = ByteArray(512).apply {
            this[0] = 0x7F; this[1] = 'E'.code.toByte(); this[2] = 'L'.code.toByte(); this[3] = 'F'.code.toByte()
        }
        val elfRes = HarmonyBinaryValidator.validateQ4ImgHeader(fakeElf, "bad.q4img", requireCommercialLicense = false)
        assertFalse(elfRes.valid)
        assertTrue(elfRes.isBlockedEngineBinary)

        // Official catalog packs are strictly Apache-2.0 commercial and warn on > 200 MB cellular
        for (pack in ImageModelCatalog.officialPacks) {
            assertTrue(ImageModelCatalog.isEligibleForOfficialDownload(pack))
            assertTrue(ImageModelCatalog.requiresWifiWarning(pack))
        }
    }

    @Test
    fun incognitoGeneratedPngIsolationAndZeroDiskWipe() {
        val tempRoot = Files.createTempDirectory("harmony_img_incognito_test").toFile()
        val filesDir = File(tempRoot, "files").apply { mkdirs() }
        val cacheDir = File(tempRoot, "cache").apply { mkdirs() }
        try {
            val pngBytes = createMinimalValidPng()
            val incRef = MediaCache.saveGeneratedPngToDirs(
                filesDir = filesDir,
                cacheDir = cacheDir,
                rawPngBytes = pngBytes,
                isIncognito = true,
            )
            assertNotNull(incRef)
            assertTrue(MediaCache.isIncognitoMediaRef(incRef!!))
            assertTrue(MediaCache.isSafeMediaRef(incRef))

            // Must NEVER write anything into <filesDir>/media/
            val persistentMedia = File(filesDir, "media")
            assertEquals(0, persistentMedia.listFiles()?.size ?: 0)

            // File exists strictly in <cacheDir>/incognito_gen/ with valid IPTC XMP provenance!
            val incDir = File(cacheDir, MediaCache.INCOGNITO_GEN_DIR)
            val savedFiles = incDir.listFiles()?.toList().orEmpty()
            assertEquals(1, savedFiles.size)
            val xmpCheck = PngProvenanceWriter.verifyPngProvenance(savedFiles.first().readBytes())
            assertTrue(xmpCheck.validPng && xmpCheck.allChunkCrcsValid && xmpCheck.hasTrainedAlgorithmicMediaXmp)

            // Wipe clears <cacheDir>/incognito_gen/ completely
            val wiped = MediaCache.clearIncognitoImageCacheInDir(cacheDir)
            assertTrue(wiped >= 1)
            assertEquals(0, incDir.listFiles()?.size ?: 0)

            // Confirm HarmonyViewModel wipes Incognito image cache on cold startup AND Incognito exit
            val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
            val initBlock = vmSrc.substringAfter("init {").substringBefore("private fun registerEngineReceiver()")
            assertTrue("Cold startup must wipe Incognito image cache", initBlock.contains("clearIncognitoImageCache"))
            val incToggleBlock = vmSrc.substringAfter("fun toggleIncognitoChat()").substringBefore("fun addManualMemory(")
            assertTrue("Incognito exit must wipe Incognito image cache", incToggleBlock.contains("clearIncognitoImageCache"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun manifestDeclaresEphemeralImageServiceZeroForbiddenPermsAndJniSafety() {
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"

        val forbidden = setOf(
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.CAMERA",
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

        val services = doc.getElementsByTagName("service")
        var foundImageService = false
        for (i in 0 until services.length) {
            val el = services.item(i) as Element
            if (el.getAttributeNS(androidNs, "name") == ".service.HarmonyImageService") {
                foundImageService = true
                assertEquals(":image", el.getAttributeNS(androidNs, "process"))
                assertEquals("false", el.getAttributeNS(androidNs, "exported"))
            }
        }
        assertTrue("Manifest must declare ephemeral .service.HarmonyImageService in :image", foundImageService)

        // All 8 legacy JNI symbols preserved + 3 additive hooks fail safely without native lib
        assertFalse(HarmonyNative.safeIsSuspended())
        assertTrue(HarmonyNative.safeSuspendEngine("/tmp/unused.q4state", 1000) < 0)
        assertTrue(HarmonyNative.safeResumeEngine("/tmp/unused.q4state") < 0)

        // Image flag categories non-empty & distinct from text categories
        assertTrue(FlagReportStore.IMAGE_CATEGORIES.size >= 4)
        assertTrue(FlagReportStore.IMAGE_CATEGORIES.any { it.contains("Explicit", ignoreCase = true) })

        // Bilingual EN + Arabic RTL ImageGenStrings complete
        val fields = ImageGenStrings::class.java.declaredFields.filter { it.type == String::class.java }
        assertTrue(fields.size >= 18)
        for (field in fields) {
            field.isAccessible = true
            val en = field.get(EnglishStrings.imageGen) as String
            val ar = field.get(ArabicStrings.imageGen) as String
            assertTrue("EN imageGen.${field.name} blank", en.isNotBlank())
            assertTrue("AR imageGen.${field.name} blank", ar.isNotBlank())
            assertNotEquals("AR imageGen.${field.name} untranslated", en, ar)
            assertTrue("AR imageGen.${field.name} missing Arabic script", OfflineTtsController.containsArabicScript(ar))
        }
    }
}
