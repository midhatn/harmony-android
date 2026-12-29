// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.DiagnosticsReportBuilder
import com.harmony.qwen4.data.DiagnosticsSnapshot
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.engine.Android16RuntimeComplianceProbe
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.KvAeadContainerConstants
import com.harmony.qwen4.engine.KvAeadSessionCryptoShredder
import com.harmony.qwen4.engine.Q4PerfFastPathTelemetry
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.Q4pcCacheManager
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class V42KvAeadAndPerfUnitTest {

    @Test
    fun horizonKvRefreshPolicyEnforcesDriftGuardAndExportsExactEnvVars() {
        // Default R=8 conservative + AEAD ON + strict fastpath OFF
        val defaultCfg = HarmonyEngineService.StartConfig(
            modelPath = "",
            engramPath = "",
            tokenizerPath = "",
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = HarmonyPreferences.DEFAULT_PORT,
            apiKey = "",
            maxContext = HarmonyPreferences.DEFAULT_MAX_CONTEXT,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
        )
        val envDefault = HarmonyEngineService.buildV11EnvPlan(defaultCfg, memTotalMb = 16_384L)
        assertEquals("8", envDefault[HarmonyEngineService.ENV_HKV_REFRESH_INTERVAL])
        assertEquals("1", envDefault[HarmonyEngineService.ENV_HKV_STAGGER])
        assertEquals("0.55", envDefault[HarmonyEngineService.ENV_HKV_DRIFT_TAU])
        assertEquals("0", envDefault[HarmonyEngineService.ENV_HKV_ALLOW_RI16])
        assertEquals("1", envDefault[HarmonyEngineService.ENV_KV_AEAD])
        assertEquals("0", envDefault[HarmonyEngineService.ENV_STRICT_FASTPATH])

        // Opt-in drift-guarded R=16 + strict fastpath ON
        val r16Cfg = defaultCfg.copy(
            horizonKvRefreshMode = HorizonKvRefreshMode.STAGGERED_R16_DRIFT_GUARDED,
            kvAeadEncryptionEnabled = true,
            strictFastPathEnabled = true,
        )
        val envR16 = HarmonyEngineService.buildV11EnvPlan(r16Cfg, memTotalMb = 8_192L)
        assertEquals("16", envR16[HarmonyEngineService.ENV_HKV_REFRESH_INTERVAL])
        assertEquals("1", envR16[HarmonyEngineService.ENV_HKV_ALLOW_RI16])
        assertEquals("0.55", envR16[HarmonyEngineService.ENV_HKV_DRIFT_TAU])
        assertEquals("1", envR16[HarmonyEngineService.ENV_STRICT_FASTPATH])

        // Wire parsing round-trip & unknown fallback -> safe conservative R=8
        assertEquals(HorizonKvRefreshMode.STAGGERED_R16_DRIFT_GUARDED, HorizonKvRefreshMode.fromWire("r16"))
        assertEquals(HorizonKvRefreshMode.STRICT_R1, HorizonKvRefreshMode.fromWire("r1"))
        assertEquals(HorizonKvRefreshMode.CONSERVATIVE_R8, HorizonKvRefreshMode.fromWire("bogus_mode"))
        assertTrue(
            "All modes with refreshInterval > 1 MUST enforce driftCosTau >= 0.55f",
            HorizonKvRefreshMode.entries.filter { it.refreshInterval > 1 }.all {
                it.driftCosTau >= HorizonKvRefreshMode.MIN_DRIFT_COS_TAU
            },
        )
    }

    @Test
    fun kvAeadSessionSealsOpensDetectsTamperAndZeroMsShredsFailClosed() {
        val shredder = KvAeadSessionCryptoShredder()
        assertFalse(shredder.isShredded())
        val payload = "Harmony Qwen4-35B-A3B ephemeral KV state page".toByteArray(Charsets.UTF_8)
        val aad = "layer=3:page=12".toByteArray(Charsets.UTF_8)

        val sealed = shredder.sealContainer(payload, artifactKind = 4, generationId = 7L, callerAad = aad)
        assertNotNull(sealed)
        assertEquals(KvAeadContainerConstants.HEADER_BYTES + payload.size, sealed!!.size)

        // Verify exact Q4AE v1 LE header magic matching Engine PR #307 src/q4_kv_aead.h
        val magic = ByteBuffer.wrap(sealed, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
        assertEquals(KvAeadContainerConstants.MAGIC_Q4AE, magic)

        // Valid open recovers exact plaintext
        val opened = shredder.openContainer(sealed, callerAad = aad)
        assertNotNull(opened)
        assertArrayEquals(payload, opened)

        // Wrong AAD MUST fail closed
        assertNull(shredder.openContainer(sealed, callerAad = "layer=3:page=13".toByteArray(Charsets.UTF_8)))

        // 1-bit ciphertext tamper MUST fail closed
        val tampered = sealed.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        assertNull(shredder.openContainer(tampered, callerAad = aad))

        // Instant 0 ms crypto-shredding makes previously sealed container unrecoverable & blocks new seals
        val shredNs = shredder.shredNow("incognito_exit", rearmFreshSession = false)
        assertTrue("Shred elapsed must be positive ns", shredNs > 0L)
        assertTrue(shredder.isShredded())
        assertNull("Previously sealed ciphertext MUST fail closed after 0 ms shred", shredder.openContainer(sealed, callerAad = aad))
        assertNull("Shredded session MUST refuse new seal calls", shredder.sealContainer(payload, callerAad = aad))

        // Rotating session arms fresh epoch without ever reopening old epoch's ciphertext
        val newEpoch = shredder.rotateSession()
        assertEquals(2L, newEpoch)
        assertFalse(shredder.isShredded())
        assertNull("Old epoch ciphertext MUST remain permanently unrecoverable after rotate", shredder.openContainer(sealed, callerAad = aad))
        val reSealed = shredder.sealContainer(payload, callerAad = aad)
        assertNotNull(reSealed)
        assertArrayEquals(payload, shredder.openContainer(reSealed!!, callerAad = aad))
    }

    @Test
    fun shredAndPurgeRespectsIncognitoIsolationVsClearAllAndPreservesOfficeExports() {
        val root = Files.createTempDirectory("v42_kv_shred_test").toFile()
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val stateDir = File(root, "q4pc_v2").apply { mkdirs() }
        val officeDir = File(cacheDir, "exports/office").apply { mkdirs() }
        try {
            val savedOffice = File(officeDir, "report.docx").apply { writeText("saved office doc") }
            val normalSnap = File(stateDir, "conv_saved_latest.q4state").apply {
                writeBytes(ByteArray(256) { 0x11 })
            }
            val normalDlog = File(stateDir, "conv_saved_latest.q4state.dlog").apply {
                val b = ByteArray(16)
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(0, Q4pcCacheManager.MAGIC_Q4DL)
                writeBytes(b)
            }
            val normalPhase = File(stateDir, "conv_saved_latest.q4ph").apply {
                val b = ByteArray(16)
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(0, Q4pcCacheManager.MAGIC_Q4PH)
                writeBytes(b)
            }
            val ephSuspend = File(cacheDir, HarmonyEngineService.SUSPEND_STATE_FILENAME).apply { writeText("eph") }
            val ephAead = File(cacheDir, "ephemeral_kv.q4ae").apply { writeText("cipher") }

            // 1. Incognito exit: 0 ms shred + sweeps ephemeral cache files, strictly preserves normal stateDir & exports/office
            val shredder = KvAeadSessionCryptoShredder()
            val incogSnap = shredder.shredAndPurgeStateArtifacts(
                stateDir = null,
                cacheDir = cacheDir,
                purgePersistentSnapshots = false,
                reason = "incognito_exit",
            )
            assertEquals(1L, incogSnap.totalShredEvents)
            assertEquals("incognito_exit", incogSnap.lastShredReason)
            assertEquals(2, incogSnap.lastPurgedFiles)
            assertFalse(ephSuspend.exists())
            assertFalse(ephAead.exists())
            assertTrue("Normal exports/office MUST survive Incognito exit", savedOffice.exists())
            assertTrue("Normal saved .q4state MUST survive Incognito exit", normalSnap.exists())
            assertTrue("Normal saved .q4state.dlog MUST survive Incognito exit", normalDlog.exists())
            assertTrue("Normal saved .q4ph MUST survive Incognito exit", normalPhase.exists())

            // 2. Maintenance preserves valid Q4DL & Q4PH headers while purging corrupt unheadered files
            val maint = Q4pcCacheManager.maintainCacheDir(q4pcDir = stateDir)
            assertTrue("Valid Q4DL header must be preserved by maintenance", normalDlog.exists())
            assertTrue("Valid Q4PH header must be preserved by maintenance", normalPhase.exists())
            assertEquals(2, maint.remainingFiles)

            // 3. Clear All: 0 ms shred + purges ALL persistent PR #307 .q4state.dlog / .q4ph / .q4ks / .q4ae files
            val clearSnap = shredder.shredAndPurgeStateArtifacts(
                stateDir = stateDir,
                cacheDir = cacheDir,
                purgePersistentSnapshots = true,
                reason = "clear_all",
            )
            assertEquals(2L, clearSnap.totalShredEvents)
            assertFalse(normalDlog.exists())
            assertFalse(normalPhase.exists())
            assertTrue("Office exports untouched by KV-only shred helper", savedOffice.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun q4PerfFastPathParserMatchesEnginePr309LogAndJsonContracts() {
        val okLine =
            "[q4:perf] pillar=llm hmx_moe=ON hmx_dense=ON hvx_plain8=ON iocoherent_nosync=ON df2_frspec=ON pdlru_gsp=OFF(user_flag) strict=0"
        val okParsed = Q4PerfFastPathTelemetry.parseLogLine(okLine)
        assertNotNull(okParsed)
        assertEquals("llm", okParsed!!.pillar)
        assertEquals(5, okParsed.activeOnCount)
        assertFalse("Expected user_flag OFF must NOT trigger unexpected slow-path warning", okParsed.hasUnexpectedSlowPath)
        assertFalse(okParsed.strictFastPath)

        val warnLine =
            "[q4:perf:warn] pillar=llm hmx_moe=ON hmx_dense=OFF(rot_in_reject) iocoherent_nosync=OFF(dmabuf_sync_fallback) strict=1 scalar_fb=3 rot_in_rej=2"
        val warnParsed = Q4PerfFastPathTelemetry.parseLogLine(warnLine)
        assertNotNull(warnParsed)
        assertTrue(warnParsed!!.hasUnexpectedSlowPath)
        assertTrue(warnParsed.strictFastPath)
        assertEquals(5L, warnParsed.totalAnomalies)
        assertEquals(2, warnParsed.unexpectedOffPaths.size)
        assertTrue(warnParsed.formatRedactedReportLine().startsWith("[q4:perf:warn]"))

        // Embedded inside EngineTelemetry JSON (backward-compatible when omitted!)
        val legacyTelemetry = EngineTelemetry.fromJson("""{"status":"ok","running":true,"backend":"hexagon-v81"}""")
        assertFalse(legacyTelemetry.q4Perf.hasLiveMetrics)

        val v42Telemetry = EngineTelemetry.fromJson(
            """{"status":"ok","running":true,"backend":"hexagon-v81","q4_perf_line":"$okLine"}""",
        )
        assertTrue(v42Telemetry.q4Perf.hasLiveMetrics)
        assertEquals(5, v42Telemetry.q4Perf.activeOnCount)
        assertFalse(v42Telemetry.q4Perf.hasUnexpectedSlowPath)
    }

    @Test
    fun android16RuntimeComplianceProbeVerifies16KbElfAndPlayPermissionsAndPreservesUxInvariants() {
        // Synthetic ELF64 with 2 PT_LOAD segments aligned to 0x4000 (16 KB) -> PASS
        val elf16Kb = buildSyntheticElf64(listOf(0x4000L, 0x4000L))
        val res16 = Android16RuntimeComplianceProbe.inspectElf64PageAlignment(elf16Kb)
        assertTrue(res16.isElf64)
        assertTrue(res16.aligned16Kb)
        assertEquals(listOf(0x4000L, 0x4000L), res16.ptLoadAlignments)

        // Synthetic ELF64 with legacy 4 KB (0x1000) PT_LOAD -> FAIL
        val elf4Kb = buildSyntheticElf64(listOf(0x4000L, 0x1000L))
        val res4 = Android16RuntimeComplianceProbe.inspectElf64PageAlignment(elf4Kb)
        assertTrue(res4.isElf64)
        assertFalse(res4.aligned16Kb)

        // Garbage bytes -> rejected safely
        assertFalse(Android16RuntimeComplianceProbe.inspectElf64PageAlignment("not-an-elf".toByteArray()).isElf64)

        // Full directory + Play 12-perm compliance audit
        val libDir = Files.createTempDirectory("v42_elf16_test").toFile()
        try {
            File(libDir, "libharmony_engine.so").writeBytes(elf16Kb)
            File(libDir, "libharmony_audio_engine.so").writeBytes(elf16Kb)

            val play12Perms = listOf(
                "android.permission.ACCESS_NETWORK_STATE",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                "android.permission.INTERNET",
                "android.permission.MODIFY_AUDIO_SETTINGS",
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.RECEIVE_BOOT_COMPLETED",
                "android.permission.RECORD_AUDIO",
                "android.permission.RUN_USER_INITIATED_JOBS",
                "android.permission.WAKE_LOCK",
                "com.android.alarm.permission.SET_ALARM",
                "com.harmony.qwen4.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            )
            val passSnap = Android16RuntimeComplianceProbe.evaluate(
                kernelPageSizeBytes = 16_384L,
                nativeLibDir = libDir,
                requestedPermissions = play12Perms,
                isPlayFlavor = true,
            )
            assertTrue(passSnap.overallPass)
            assertEquals(2, passSnap.aligned16KbLibs)
            assertEquals(12, passSnap.requestedPermissionsCount)
            assertTrue(passSnap.forbiddenPermissionsFound.isEmpty())

            // Adding a banned Play permission (e.g., FOREGROUND_SERVICE_MICROPHONE or CAMERA) fails closed
            val failPermSnap = Android16RuntimeComplianceProbe.evaluate(
                kernelPageSizeBytes = 16_384L,
                nativeLibDir = libDir,
                requestedPermissions = play12Perms + "android.permission.FOREGROUND_SERVICE_MICROPHONE",
                isPlayFlavor = true,
            )
            assertFalse(failPermSnap.overallPass)
            assertFalse(failPermSnap.permissionsCompliant)
            assertEquals(listOf("android.permission.FOREGROUND_SERVICE_MICROPHONE"), failPermSnap.forbiddenPermissionsFound)

            // DiagnosticsReportBuilder surfaces HorizonKV + AEAD + [q4:perf] + 16KB compliance with ZERO PII
            val md = DiagnosticsReportBuilder.buildMarkdownReport(
                DiagnosticsSnapshot(
                    appVersionName = "4.2.0",
                    appVersionCode = 42000L,
                    flavorLabel = "play",
                    androidApi = 36,
                    androidRelease = "16",
                    buildId = "BP2A",
                    socModel = "SM8850",
                    hardware = "qcom",
                    supportedAbis = listOf("arm64-v8a"),
                    socTierLabel = "flagship",
                    totalRamMb = 16_384L,
                    availRamMb = 10_240L,
                    ramTier = DeviceRamTier.TIER_16GB_PLUS,
                    thermalStatusCode = 0,
                    engineBuildId = "v4.2.0",
                    engineRunning = true,
                    engineBackend = "hexagon-v81",
                    horizonKvRefreshMode = HorizonKvRefreshMode.STAGGERED_R16_DRIFT_GUARDED,
                    q4Perf = Q4PerfFastPathTelemetry.parseLogLine(
                        "[q4:perf] pillar=llm hmx_moe=ON hmx_dense=ON strict=0",
                    )!!,
                    runtimeCompliance = passSnap,
                ),
            )
            assertTrue(md.contains("HorizonKV v0.5.1 + AEAD Shred (v4.2)"))
            assertTrue(md.contains("Fast-Path Telemetry (`[q4:perf]`)"))
            assertTrue(md.contains("Android 16 16KB & Play Compliance"))
            assertTrue(md.contains("PLAY_PERMS=12/12, FORBIDDEN=0"))
        } finally {
            libDir.deleteRecursively()
        }

        // Strict Harmony UX invariants untouched: 5-Item Consumer Settings & 3-Option Models
        assertEquals(5, SettingsSurfaceSpec.NORMAL_USER_SECTION_COUNT)
        assertEquals(
            listOf(
                NormalSettingsSection.AI_MODELS,
                NormalSettingsSection.LANGUAGE,
                NormalSettingsSection.APPEARANCE,
                NormalSettingsSection.ABOUT_AND_STORAGE,
                NormalSettingsSection.DEVELOPER_OPTIONS,
            ),
            SettingsSurfaceSpec.NORMAL_USER_SECTIONS,
        )
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)
        assertEquals(HarmonyPreferences.DEFAULT_HORIZON_KV_REFRESH_MODE, HorizonKvRefreshMode.CONSERVATIVE_R8)
        assertTrue(HarmonyPreferences.DEFAULT_KV_AEAD_ENCRYPTION)
        assertFalse(HarmonyPreferences.DEFAULT_STRICT_FASTPATH)
    }

    private fun buildSyntheticElf64(ptLoadAligns: List<Long>): ByteArray {
        val ehdrSize = 64
        val phdrSize = 56
        val buf = ByteArray(ehdrSize + phdrSize * ptLoadAligns.size)
        buf[0] = 0x7F.toByte()
        buf[1] = 'E'.code.toByte()
        buf[2] = 'L'.code.toByte()
        buf[3] = 'F'.code.toByte()
        buf[4] = 2 // ELFCLASS64
        buf[5] = 1 // ELFDATA2LSB
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(32, ehdrSize.toLong()) // e_phoff
        bb.putShort(54, phdrSize.toShort()) // e_phentsize
        bb.putShort(56, ptLoadAligns.size.toShort()) // e_phnum
        ptLoadAligns.forEachIndexed { idx, align ->
            val off = ehdrSize + idx * phdrSize
            bb.putInt(off, 1) // PT_LOAD
            bb.putLong(off + 48, align) // p_align
        }
        return buf
    }
}
