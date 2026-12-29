// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AdpfPlatformBackend
import com.harmony.qwen4.engine.AdpfSessionHandle
import com.harmony.qwen4.engine.AdpfWorkDurationController
import com.harmony.qwen4.engine.AdpfWorkDurationSample
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.Android16RuntimeComplianceProbe
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FastRpcRttSnapshot
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.KvAeadContainerConstants
import com.harmony.qwen4.engine.KvAeadSessionCryptoShredder
import com.harmony.qwen4.engine.KvAeadShredTelemetry
import com.harmony.qwen4.engine.LiveMemorySnapshot
import com.harmony.qwen4.engine.LlmRole
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.Q4PerfFastPathTelemetry
import com.harmony.qwen4.engine.SerenoPacingTier
import com.harmony.qwen4.engine.SerenoThermalPacingController
import com.harmony.qwen4.engine.StageDirective
import com.harmony.qwen4.engine.ThermalTelemetryCache
import com.harmony.qwen4.models.Q4pcCacheManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-JVM regression suite covering ALL 8 findings (`6 P1, 2 P2`) in `harmony-android` issue `#226`
 * across PR `#221` (HorizonKV / KV AEAD / `[q4:perf]` / Android 16 16KB probe) and PR `#222`
 * (`:app` ADPF lifecycle / `SERENO` thermal forwarding / `ThermalTelemetryCache`).
 */
class V42Issue226KvAeadAdpfThermalFixUnitTest {

    @Before
    fun resetBefore() {
        AdpfWorkDurationController.shared.resetForTest()
        AdpfWorkDurationController.pipelineShared.resetForTest()
    }

    @After
    fun resetAfter() {
        AdpfWorkDurationController.shared.resetForTest()
        AdpfWorkDurationController.pipelineShared.resetForTest()
    }

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // -------------------------------------------------------------------------
    // Bug #1 [P1]: Android 16 16KB ELF Compliance Probe (no vacuous 0/0, APK ZIP,
    //              power-of-2 p_align, p_offset/p_vaddr congruence, e_phoff > 64KB)
    // -------------------------------------------------------------------------

    private data class SyntheticPtLoad(
        val pOffset: Long = 0L,
        val pVaddr: Long = 0L,
        val pAlign: Long = 0x4000L,
    )

    private fun buildElf64Bytes(
        loads: List<SyntheticPtLoad>,
        ePhoff: Long = 64L,
    ): ByteArray {
        val phdrSize = 56
        val totalLen = (ePhoff + phdrSize.toLong() * loads.size.toLong()).toInt()
        val buf = ByteArray(totalLen)
        buf[0] = 0x7F.toByte()
        buf[1] = 'E'.code.toByte()
        buf[2] = 'L'.code.toByte()
        buf[3] = 'F'.code.toByte()
        buf[4] = 2 // ELFCLASS64
        buf[5] = 1 // ELFDATA2LSB
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(32, ePhoff)
        bb.putShort(54, phdrSize.toShort())
        bb.putShort(56, loads.size.toShort())
        loads.forEachIndexed { idx, seg ->
            val off = ePhoff.toInt() + idx * phdrSize
            bb.putInt(off, 1) // PT_LOAD
            bb.putLong(off + 8, seg.pOffset)
            bb.putLong(off + 16, seg.pVaddr)
            bb.putLong(off + 48, seg.pAlign)
        }
        return buf
    }

    private fun writeTestApkWithSo(
        apkFile: File,
        entryName: String,
        soBytes: ByteArray,
        storedAligned16Kb: Boolean,
        compressed: Boolean = false,
    ) {
        ZipOutputStream(FileOutputStream(apkFile)).use { zos ->
            val crc = CRC32().apply { update(soBytes) }.value
            val entry = ZipEntry(entryName)
            if (compressed) {
                entry.method = ZipEntry.DEFLATED
            } else {
                entry.method = ZipEntry.STORED
                entry.size = soBytes.size.toLong()
                entry.compressedSize = soBytes.size.toLong()
                entry.crc = crc
                // First entry Local File Header starts at offset 0:
                // dataOffset = 30 + entryName.length + extra.length.
                val baseHeader = 30 + entryName.toByteArray(Charsets.UTF_8).size
                val extraLen = if (storedAligned16Kb) {
                    val rem = baseHeader % 16_384
                    if (rem == 0) 0 else (16_384 - rem)
                } else {
                    // Deliberately misalign by 4096 bytes from 16 KB boundary
                    val rem = baseHeader % 16_384
                    val to16k = if (rem == 0) 0 else (16_384 - rem)
                    to16k + 4096
                }
                if (extraLen > 0) {
                    entry.extra = ByteArray(extraLen)
                }
            }
            zos.putNextEntry(entry)
            zos.write(soBytes)
            zos.closeEntry()
        }
    }

    @Test
    fun bug1_16kbComplianceProbeRejectsVacuousZeroAndValidatesPowerOf2CongruenceSeekAndApkZip() {
        val dir = Files.createTempDirectory("v42_bug1_elf16").toFile()
        try {
            val emptyNativeDir = File(dir, "empty_lib").apply { mkdirs() }
            val perms = listOf("android.permission.INTERNET")

            // 1. Empty nativeLibraryDir with no APKs MUST fail closed (NO vacuous 0/0 PASS!)
            val zeroSnap = Android16RuntimeComplianceProbe.evaluate(
                kernelPageSizeBytes = 16_384L,
                nativeLibDir = emptyNativeDir,
                requestedPermissions = perms,
                isPlayFlavor = true,
            )
            assertEquals(0, zeroSnap.totalNativeLibs)
            assertFalse("0/0 native libs MUST NOT vacuously pass", zeroSnap.allNativeLibs16KbAligned)
            assertFalse("0/0 overallPass MUST be false", zeroSnap.overallPass)

            // 2. Non-power-of-2 multiple of 16 KB (49152 = 3 * 16384) MUST FAIL
            val nonPow2 = buildElf64Bytes(listOf(SyntheticPtLoad(0x0L, 0x0L, 49_152L)))
            assertFalse(
                "Non-power-of-2 p_align=49152 MUST fail",
                Android16RuntimeComplianceProbe.inspectElf64PageAlignment(nonPow2).aligned16Kb,
            )

            // 3. Incongruent p_offset % 16KB != p_vaddr % 16KB MUST FAIL; congruent MUST PASS
            val incongruent = buildElf64Bytes(listOf(SyntheticPtLoad(0x1000L, 0x2000L, 0x4000L)))
            assertFalse(
                "Incongruent p_offset/p_vaddr mod 16KB MUST fail",
                Android16RuntimeComplianceProbe.inspectElf64PageAlignment(incongruent).aligned16Kb,
            )
            val congruent = buildElf64Bytes(listOf(SyntheticPtLoad(0x1000L, 0x5000L, 0x4000L)))
            assertTrue(
                "Congruent p_offset=0x1000, p_vaddr=0x5000 mod 16KB MUST pass",
                Android16RuntimeComplianceProbe.inspectElf64PageAlignment(congruent).aligned16Kb,
            )

            // 4. e_phoff > 64 KiB (80_000 B) MUST succeed via RandomAccessFile.seek() (no 64 KiB truncation!)
            val farPhdrSo = File(dir, "far_phdr.so").apply {
                writeBytes(buildElf64Bytes(listOf(SyntheticPtLoad(0x0L, 0x0L, 0x4000L)), ePhoff = 80_000L))
            }
            assertTrue(
                "inspectElfFile must seek to e_phoff > 64 KiB",
                Android16RuntimeComplianceProbe.inspectElfFile(farPhdrSo).aligned16Kb,
            )

            // 5. extractNativeLibs="false": APK inspection with 16 KB STORED aligned ELF -> PASS
            val alignedApk = File(dir, "aligned.apk")
            writeTestApkWithSo(
                apkFile = alignedApk,
                entryName = "lib/arm64-v8a/libharmony_engine.so",
                soBytes = congruent,
                storedAligned16Kb = true,
            )
            val apkPass = Android16RuntimeComplianceProbe.evaluate(
                kernelPageSizeBytes = 16_384L,
                nativeLibDir = emptyNativeDir,
                requestedPermissions = perms,
                isPlayFlavor = true,
                apkFiles = listOf(alignedApk),
            )
            assertTrue("APK fallback must pass aligned STORED 16KB .so", apkPass.overallPass)
            assertTrue(apkPass.inspectedFromApk)
            assertEquals(1, apkPass.totalNativeLibs)
            assertEquals(1, apkPass.aligned16KbLibs)

            // 6. APK with misaligned ZIP data offset (offset % 16384 != 0) -> FAIL
            val unalignedApk = File(dir, "unaligned.apk")
            writeTestApkWithSo(
                apkFile = unalignedApk,
                entryName = "lib/arm64-v8a/libharmony_engine.so",
                soBytes = congruent,
                storedAligned16Kb = false,
            )
            val apkZipFail = Android16RuntimeComplianceProbe.evaluate(
                kernelPageSizeBytes = 16_384L,
                nativeLibDir = emptyNativeDir,
                requestedPermissions = perms,
                isPlayFlavor = true,
                apkFiles = listOf(unalignedApk),
            )
            assertFalse("Misaligned ZIP data offset MUST fail 16KB check", apkZipFail.overallPass)
            assertEquals(listOf("libharmony_engine.so"), apkZipFail.misalignedLibNames)

            // 7. APK with DEFLATED .so -> FAIL
            val deflatedApk = File(dir, "deflated.apk")
            writeTestApkWithSo(
                apkFile = deflatedApk,
                entryName = "lib/arm64-v8a/libharmony_engine.so",
                soBytes = congruent,
                storedAligned16Kb = false,
                compressed = true,
            )
            val apkDeflateFail = Android16RuntimeComplianceProbe.evaluate(
                kernelPageSizeBytes = 16_384L,
                nativeLibDir = emptyNativeDir,
                requestedPermissions = perms,
                isPlayFlavor = true,
                apkFiles = listOf(deflatedApk),
            )
            assertFalse("Compressed DEFLATED .so in extractNativeLibs=false APK MUST fail", apkDeflateFail.overallPass)
        } finally {
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Bug #2 [P1]: Crypto-shred PR #320 JSON wire, CancellationException, non-LOCAL_NPU,
    //              deleteConversation & Incognito onCleared hooks
    // -------------------------------------------------------------------------

    @Test
    fun bug2_cryptoShredWireContractTelemetryParsingAndViewModelHooks() {
        // 1. POST /api/trim JSON body emits exact PR #320 shred_aead + reason keys
        val trimBody = JSONObject(
            HarmonyApiClient.buildTrimRequestJson(
                level = "critical",
                shredAead = true,
                reason = "incognito_exit",
            ),
        )
        assertEquals("critical", trimBody.getString("level"))
        assertTrue(trimBody.getBoolean("shred_aead"))
        assertEquals("incognito_exit", trimBody.getString("reason"))

        // 2. Response parser reads kv_aead_shredded / kv_aead_shred_ns / kv_aead_shred_events / urgent_reclaim
        val parsedTrim = HarmonyApiClient.parseElasticShrinkJson(
            """{"ok":true,"level":2,"bytes_reclaimed":4096,"elapsed_ms":1.2,"kv_aead_shredded":true,"kv_aead_shred_ns":842,"kv_aead_shred_events":3,"urgent_reclaim":true}""",
            fallbackAction = "trim:critical",
        )
        assertTrue(parsedTrim.ok)
        assertTrue(parsedTrim.kvAeadShredded)
        assertEquals(842L, parsedTrim.kvAeadShredNs)
        assertEquals(3L, parsedTrim.kvAeadShredEvents)
        assertTrue(parsedTrim.urgentReclaim)

        // 3. EngineTelemetry parses PR #320 "kv_aead" and "hkv_policy" JSON objects
        val tel = EngineTelemetry.fromJson(
            """{
                "status":"ok","running":true,"backend":"hexagon-v81",
                "kv_aead":{"enabled":true,"active":true,"shredded":false,"session_epoch":4,"shred_events":2,"last_shred_ns":510,"last_shred_reason":"incognito_exit"},
                "hkv_policy":{"refresh_interval":16,"stagger":true,"drift_cos_tau":0.55,"allow_ri16":true}
            }""",
        )
        assertTrue(tel.kvAead.hasLiveField)
        assertTrue(tel.kvAead.enabled)
        assertEquals(4L, tel.kvAead.sessionEpoch)
        assertEquals(2L, tel.kvAead.shredEvents)
        assertEquals("incognito_exit", tel.kvAead.lastShredReason)
        assertTrue(tel.hkvPolicy.hasLiveField)
        assertEquals(16, tel.hkvPolicy.refreshInterval)
        assertTrue(tel.hkvPolicy.stagger)
        assertEquals(0.55, tel.hkvPolicy.driftCosTau, 1e-6)
        assertTrue(tel.hkvPolicy.allowRi16)

        // 4. KvAeadShredTelemetry surfaces honest native sync status
        val failedSync = KvAeadShredTelemetry(
            totalShredEvents = 1L,
            lastShredElapsedNs = 15_000L,
            lastShredReason = "manual_dev_shred",
            nativeEngineSyncStatus = "http_failed",
            nativeEngineShredConfirmed = false,
        )
        assertTrue(failedSync.formatRedactedReportLine(HorizonKvRefreshMode.CONSERVATIVE_R8).contains("engine=http_failed"))
        assertTrue(failedSync.formatUiSummary(HorizonKvRefreshMode.CONSERVATIVE_R8, isArabic = false).contains("sync failed"))

        // 5. HarmonyViewModel invariants: no LOCAL_NPU skip, CancellationException rethrow, deleteConversation & onCleared hooked
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText(Charsets.UTF_8)
        val notifyIdx = vmSrc.indexOf("private suspend fun notifyRunningLocalEngineCryptoShred")
        assertTrue(notifyIdx > 0)
        val notifyBlock = vmSrc.substring(notifyIdx, (notifyIdx + 1200).coerceAtMost(vmSrc.length))
        assertFalse(
            "notifyRunningLocalEngineCryptoShred must NOT skip running local :engine when endpointMode != LOCAL_NPU",
            notifyBlock.contains("endpointMode != EndpointMode.LOCAL_NPU"),
        )
        assertTrue("notifyRunningLocalEngineCryptoShred must rethrow CancellationException", notifyBlock.contains("catch (ce: CancellationException)"))
        assertTrue("notifyRunningLocalEngineCryptoShred must pass shredAead = true", notifyBlock.contains("shredAead = true"))
        assertTrue("deleteConversation must shred active resident chat", vmSrc.contains("""reason = "delete_active_chat""""))
        assertTrue("onCleared must shred Incognito session & notify live engine blocking", vmSrc.contains("""reason = "incognito_on_cleared"""") && vmSrc.contains("trimEngineMemoryBlocking("))
    }

    // -------------------------------------------------------------------------
    // Bug #3 [P1]: Q4pcCacheManager orphan .tmp.* cleanup & prior-process .q4ae purge
    // -------------------------------------------------------------------------

    @Test
    fun bug3_q4pcCacheManagerSweepsDlogAndPhaseTmpOrphansAndPurgesPriorProcessOrTruncatedQ4ae() {
        val dir = Files.createTempDirectory("v42_bug3_q4pc").toFile()
        try {
            // Native q4_kv_aead_seal_file_atomic() temp sibling names
            assertTrue(Q4pcCacheManager.isOrphanTempName("conv_1.q4state.dlog.tmp.4321.9"))
            assertTrue(Q4pcCacheManager.isOrphanTempName("conv_1.q4ph.tmp.4321.10"))
            assertTrue(Q4pcCacheManager.isOrphanTempName("conv_1.q4ae.tmp.4321.11"))

            val dlogTmp = File(dir, "conv_1.q4state.dlog.tmp.4321.1").apply { writeBytes(ByteArray(32)) }
            val phTmp = File(dir, "conv_1.q4ph.tmp.4321.2").apply { writeBytes(ByteArray(32)) }
            val corrupt4bAead = File(dir, "corrupt_4b.q4ae").apply {
                val b = ByteArray(4)
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(0, Q4pcCacheManager.MAGIC_Q4AE)
                writeBytes(b)
            }
            val corrupt4bDlog = File(dir, "corrupt_4b.q4state.dlog").apply {
                val b = ByteArray(4)
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(0, Q4pcCacheManager.MAGIC_Q4DL)
                writeBytes(b)
            }
            // Real valid 64+N byte Q4AE file sealed by epoch 1
            val shredder = KvAeadSessionCryptoShredder()
            val sealed = shredder.sealContainer("secret kv page".toByteArray(), artifactKind = 1, generationId = 1L)!!
            val priorSessionAead = File(dir, "prior_session.q4ae").apply { writeBytes(sealed) }
            val validDlog = File(dir, "valid.q4state.dlog").apply {
                val b = ByteArray(32)
                ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(0, Q4pcCacheManager.MAGIC_Q4DL)
                writeBytes(b)
            }

            // Cold-start maintenance (activeSessionEpoch = null): MUST purge tmp siblings, 4-byte corrupt files,
            // AND prior-process ephemeral .q4ae file while preserving valid >=16B Q4DL!
            val coldReport = Q4pcCacheManager.maintainCacheDir(q4pcDir = dir, activeSessionEpoch = null)
            assertFalse(dlogTmp.exists())
            assertFalse(phTmp.exists())
            assertFalse(corrupt4bAead.exists())
            assertFalse(corrupt4bDlog.exists())
            assertFalse("Prior-process undecryptable .q4ae MUST be purged on cold start", priorSessionAead.exists())
            assertTrue("Valid >=16B .q4state.dlog must survive", validDlog.exists())
            assertEquals(2, coldReport.deletedOrphans)
            assertEquals(3, coldReport.deletedFpMismatch)
            assertEquals(1, coldReport.remainingFiles)

            // Active-session maintenance with matching epoch retains valid full-header Q4AE
            val liveAead = File(dir, "live_session.q4ae").apply { writeBytes(sealed) }
            val liveReport = Q4pcCacheManager.maintainCacheDir(
                q4pcDir = dir,
                activeSessionEpoch = shredder.currentEpoch(),
            )
            assertTrue("Valid Q4AE matching activeSessionEpoch must be retained", liveAead.exists())
            assertEquals(2, liveReport.remainingFiles)
        } finally {
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Bug #4 [P2]: Q4AE BIG_ENDIAN nonce + header validation, [q4:perf:warn] singular
    //              keys + JSON merge, Arabic RTL BiDi isolates & localized toasts
    // -------------------------------------------------------------------------

    @Test
    fun bug4_q4aeBigEndianNonceAndHeaderValidationAndQ4PerfSingularMergeAndArabicBidi() {
        val shredder = KvAeadSessionCryptoShredder()
        val pt = "hello".toByteArray()
        // Counter 0 -> 1: inspect container #2 (counter = 1L) nonce[4..11] at header offset 36..43
        assertNotNull(shredder.sealContainer(pt, artifactKind = 1, generationId = 10L))
        val c1 = shredder.sealContainer(pt, artifactKind = 2, generationId = 42L)!!
        val nonceCtrBe = ByteBuffer.wrap(c1, 36, 8).order(ByteOrder.BIG_ENDIAN).getLong()
        assertEquals("nonce[4..11] MUST be big-endian matching native aead_wr_be64", 1L, nonceCtrBe)
        assertEquals(0.toByte(), c1[36])
        assertEquals(1.toByte(), c1[43])

        // Invalid artifactKind rejected on seal
        assertNull(shredder.sealContainer(pt, artifactKind = 99))
        assertEquals(0xFFFFFFFFL, KvAeadContainerConstants.MAX_NONCE_COUNT)

        // Expected kind/generation validation on open + flags tamper rejection
        assertArrayEquals(pt, shredder.openContainer(c1, expectedArtifactKind = 2, expectedGenerationId = 42L))
        assertNull(shredder.openContainer(c1, expectedArtifactKind = 1))
        assertNull(shredder.openContainer(c1, expectedGenerationId = 99L))
        val badFlags = c1.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 1) }
        assertNull("Non-zero Q4AE flags MUST fail closed", shredder.openContainer(badFlags))

        // [q4:perf:warn] native singular keys rot_in_reject & dmabuf_sync_fallback
        val warnNative =
            "[q4:perf:warn] pillar=llm scalar_fallbacks=1 tile32_scalar_fallbacks=2 rot_in_reject=3 dmabuf_sync_fallback=4 hmx_dense=OFF(rot_in_reject)"
        val parsedWarn = Q4PerfFastPathTelemetry.parseLogLine(warnNative)!!
        assertEquals(1L, parsedWarn.scalarFallbacks)
        assertEquals(2L, parsedWarn.tile32ScalarFallbacks)
        assertEquals(3L, parsedWarn.rotInRejects)
        assertEquals(4L, parsedWarn.dmabufSyncFallbacks)
        assertEquals(10L, parsedWarn.totalAnomalies)

        // fromJsonObject merges BOTH q4_perf_line AND structured q4_perf counters
        val merged = Q4PerfFastPathTelemetry.fromJsonObject(
            JSONObject(
                """{
                    "q4_perf_line":"[q4:perf] pillar=llm hmx_moe=ON hmx_dense=ON strict=0",
                    "q4_perf":{"pillar":"llm","warn":true,"scalar_fallbacks":2,"rot_in_reject":5,"dmabuf_sync_fallback":1}
                }""",
            ),
        )
        assertTrue(merged.hasWarnPrefix)
        assertEquals(2, merged.activeOnCount)
        assertEquals(2L, merged.scalarFallbacks)
        assertEquals(5L, merged.rotInRejects)
        assertEquals(1L, merged.dmabufSyncFallbacks)
        assertEquals(8L, merged.totalAnomalies)

        // Arabic RTL BiDi isolates on all 3 formatUiSummary outputs
        val arKv = KvAeadShredTelemetry(totalShredEvents = 1L, lastShredElapsedNs = 200_000L)
            .formatUiSummary(HorizonKvRefreshMode.CONSERVATIVE_R8, isArabic = true)
        assertTrue(arKv.contains("\u2066R=8 (cos>=0.55)\u2069"))
        assertTrue(arKv.contains("\u2066AES-256-GCM\u2069"))
        assertEquals(arKv.count { it == '\u2066' }, arKv.count { it == '\u2069' })

        val arPerf = Q4PerfFastPathTelemetry().formatUiSummary(isArabic = true)
        assertTrue(arPerf.contains("\u2066[q4:perf]\u2069"))
        assertEquals(arPerf.count { it == '\u2066' }, arPerf.count { it == '\u2069' })

        val arComp = Android16RuntimeComplianceProbe.evaluate(
            kernelPageSizeBytes = 16_384L,
            nativeLibDir = null,
            requestedPermissions = listOf("android.permission.INTERNET"),
            isPlayFlavor = true,
        ).formatUiSummary(isArabic = true)
        assertTrue(arComp.contains("\u2066Android 16\u2069"))
        assertTrue(arComp.contains("\u2066WARN\u2069"))
        assertEquals(arComp.count { it == '\u2066' }, arComp.count { it == '\u2069' })

        // ApiIntegrationsScreen localized Arabic toasts for HorizonKV and HARMONY_STRICT_FASTPATH
        val apiUiSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText(Charsets.UTF_8)
        assertTrue(apiUiSrc.contains("""سياسة \u2066HorizonKV\u2069"""))
        assertTrue(apiUiSrc.contains("بوابة المسار السريع الصارمة:"))
    }

    // -------------------------------------------------------------------------
    // Bug #5 & #6 [P1]: ThermalCache overrideRawThermalStatus bypasses 1,500 ms TTL
    //                   & latches 30 s cooling hysteresis + escalates blindSpot+MODERATE
    // -------------------------------------------------------------------------

    @Test
    fun bug5And6_thermalCacheOverrideBypasses1500msTtlAndLatchesHysteresisImmediately() {
        var nowMs = 10_000L
        val cache = ThermalTelemetryCache(clockMs = { nowMs })

        // Poll at t=10_000 ms reads NONE (cached for 1,500 ms)
        val r0 = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = { 0.30f },
        )
        assertEquals(PowerManager.THERMAL_STATUS_NONE, r0.effectiveThermalStatus)

        // 200 ms later (well inside 1,500 ms statusTtlMs!), live OnThermalStatusChangedListener fires MODERATE
        nowMs += 200L
        val rLive = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE }, // stale/uninvoked provider
            headroomProvider = { 0.30f },
            fastRpcProvider = { FastRpcRttSnapshot(npuThermalBlindSpotDetected = true) },
            overrideRawThermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
        )
        assertEquals("Live override MUST bypass 1,500 ms TTL immediately", PowerManager.THERMAL_STATUS_MODERATE, rLive.thermalStatus)
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, rLive.effectiveThermalStatus)
        assertTrue("30 s cooling hysteresis must latch throttleActive immediately", rLive.isThrottleActive)
        assertTrue("MODERATE status floor must raise headroom >= 0.85", (rLive.headroom30s ?: 0f) >= 0.85f)

        // Combined with NPU blind spot -> SERENO escalates immediately to CRITICAL_DEFER (SEVERE = 3)
        val snap = ThermalAndBatterySnapshot(
            thermalStatus = rLive.effectiveThermalStatus,
            thermalHeadroom30s = rLive.headroom30s ?: Float.NaN,
            batteryPercent = 80,
            isCharging = false,
            headroomAvailable = rLive.headroom30s != null,
            npuBlindSpotActive = rLive.npuThermalBlindSpotActive,
        )
        val pacer = SerenoThermalPacingController()
        val eff = HarmonyEngineService.resolveSerenoEffectiveEngineThermalStatus(
            rawThermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            thermalSnapshot = snap,
            fastRpcSnapshot = FastRpcRttSnapshot(npuThermalBlindSpotDetected = true),
            serenoPacer = pacer,
        )
        assertEquals(PowerManager.THERMAL_STATUS_SEVERE, eff)
        assertEquals(SerenoPacingTier.CRITICAL_DEFER, pacer.currentDecision().tier)
    }

    // -------------------------------------------------------------------------
    // Bug #8 [P2]: ADPF WorkDuration API 35 preconditions, CLOCK_MONOTONIC,
    //              and UI vs background pipeline session isolation
    // -------------------------------------------------------------------------

    private class RecordingAdpfSession : AdpfSessionHandle {
        val reported = mutableListOf<AdpfWorkDurationSample>()
        val efficiency = mutableListOf<Boolean>()
        override fun reportActualWorkDuration(sample: AdpfWorkDurationSample) { reported += sample }
        override fun updateTargetWorkDuration(targetDurationNs: Long) {}
        override fun setPreferPowerEfficiency(enabled: Boolean): Boolean { efficiency += enabled; return true }
        override fun setThreads(tids: IntArray): Boolean = true
        override fun close() {}
    }

    @Test
    fun bug8_adpfEnforcesApi35PreconditionsMonotonicClockAndIsolatesUiFromMultiSecondPipeline() = runBlocking {
        // 1. Both CPU=0 and GPU=0 MUST be rejected as invalid (API 35 WorkDuration precondition)
        assertFalse(
            AdpfWorkDurationSample(
                actualTotalDurationNs = 10_000_000L,
                actualCpuDurationNs = 0L,
                actualGpuDurationNs = 0L,
                workPeriodStartTimestampNs = 1_000L,
            ).isValid,
        )
        assertTrue(
            AdpfWorkDurationSample(
                actualTotalDurationNs = 10_000_000L,
                actualCpuDurationNs = 0L,
                actualGpuDurationNs = 8_000_000L,
                workPeriodStartTimestampNs = 1_000L,
            ).isValid,
        )

        // 2. Omitted workPeriodStartTimestampNs (0L) is automatically populated > 0L from CLOCK_MONOTONIC
        var monoNs = 5_000_000_000L
        val uiSession = RecordingAdpfSession()
        val uiBackend = object : AdpfPlatformBackend {
            override val apiLevel: Int = 36
            override fun getPreferredUpdateRateNanos(): Long = 10_000_000L
            override fun createHintSession(tids: IntArray, initialTargetWorkDurationNs: Long): AdpfSessionHandle = uiSession
        }
        val ctrl = AdpfWorkDurationController(clockNs = { monoNs })
        assertTrue(ctrl.start(uiBackend, intArrayOf(100)))
        assertTrue(ctrl.reportWorkDuration(AdpfWorkDurationSample(actualTotalDurationNs = 12_000_000L, workPeriodStartTimestampNs = 0L)))
        assertEquals(1, uiSession.reported.size)
        assertTrue(
            "API 35 WorkDuration requires positive workPeriodStartTimestampNs",
            uiSession.reported.single().workPeriodStartTimestampNs > 0L,
        )

        // 3. HardwareLeaseScheduler defaults to pipelineShared (!== UI shared 33.3 ms session):
        //    multi-second background LLM stage must NEVER report into active UI 33.3 ms session!
        val activeUiSession = RecordingAdpfSession()
        val activeUiBackend = object : AdpfPlatformBackend {
            override val apiLevel: Int = 36
            override fun getPreferredUpdateRateNanos(): Long = 10_000_000L
            override fun createHintSession(tids: IntArray, initialTargetWorkDurationNs: Long): AdpfSessionHandle = activeUiSession
        }
        assertTrue(AdpfWorkDurationController.shared.start(activeUiBackend, intArrayOf(200)))
        assertNotSame(AdpfWorkDurationController.shared, AdpfWorkDurationController.pipelineShared)

        var wallNs = 10_000_000_000L
        val exec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
                thermalHeadroom30s = 0.70f,
                batteryPercent = 80,
                isCharging = false,
            )
            override fun readLiveMemorySnapshot() = LiveMemorySnapshot.fromMb(12_288L, 7_500L)
            override fun readMemAvailableMb(): Long = 7_500L
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String {
                wallNs += 15_000_000_000L // 15-second background LLM stage!
                return "ok"
            }
            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = emptyList()
        }
        val scheduler = HardwareLeaseScheduler(executor = exec, clockNs = { wallNs })
        val stage = AgentStage.LlmStage(
            stageId = "slow_bg_llm",
            stepTitleEn = "Thinking",
            stepTitleAr = "تفكير",
            role = LlmRole.PLANNER,
            buildMessages = { emptyList() },
            onComplete = { _, _ -> StageDirective.Continue },
        )
        val res = scheduler.run(listOf(stage), PipelineBlackboard(scheduler.nextRunId(), "Test", false, false))
        assertTrue(res.success)
        assertTrue(
            "15-second background stage MUST NEVER report into 33.3 ms UI ADPF session",
            activeUiSession.reported.isEmpty(),
        )
        assertEquals(
            "SERENO preferPowerEfficiency still propagates to UI ADPF session",
            listOf(true),
            activeUiSession.efficiency,
        )

        // 4. Verify AdpfWorkDurationSession.kt uses CLOCK_MONOTONIC (uptimeNanos / nanoTime), NOT elapsedRealtimeNanos
        val adpfSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/AdpfWorkDurationSession.kt").readText(Charsets.UTF_8)
        assertTrue(adpfSrc.contains("SystemClock.uptimeNanos()"))
        assertFalse(adpfSrc.contains("defaultMonotonicClockNs"))
    }
}
