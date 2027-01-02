// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.PowerManager
import com.harmony.qwen4.data.DiagnosticReportBuilder
import com.harmony.qwen4.data.DiagnosticsReportBuilder
import com.harmony.qwen4.data.DiagnosticsSnapshot
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.engine.AceGspVerifier
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FlashAdapterKvTelemetry
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.SanityFailure
import com.harmony.qwen4.engine.SiliconSanityResult
import com.harmony.qwen4.engine.VoiceNpuStatus
import com.harmony.qwen4.engine.VoiceNpuStatusResolver
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyUiState
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.ui.aceGspStatusLabel
import com.harmony.qwen4.ui.devContextApplyRestartBtn
import com.harmony.qwen4.ui.devContextMemorySubtitle
import com.harmony.qwen4.ui.devContextMemoryTitle
import com.harmony.qwen4.ui.devContextRestartingToast
import com.harmony.qwen4.ui.devContextSetToast
import com.harmony.qwen4.ui.devDiagnosticsAceSkipLabel
import com.harmony.qwen4.ui.devDiagnosticsBatterySettingsBtn
import com.harmony.qwen4.ui.devDiagnosticsCheckingSiliconBtn
import com.harmony.qwen4.ui.devDiagnosticsCopyBtn
import com.harmony.qwen4.ui.devDiagnosticsFlashAdapterLabel
import com.harmony.qwen4.ui.devDiagnosticsMoeCacheLabel
import com.harmony.qwen4.ui.devDiagnosticsProbingNpuBtn
import com.harmony.qwen4.ui.devDiagnosticsRunNpuProbeBtn
import com.harmony.qwen4.ui.devDiagnosticsRunSiliconBtn
import com.harmony.qwen4.ui.devDiagnosticsSectionTitle
import com.harmony.qwen4.ui.devDiagnosticsVoiceNpuLabel
import com.harmony.qwen4.ui.devV41AceImportBtn
import com.harmony.qwen4.ui.devV41AceSkipSubtitle
import com.harmony.qwen4.ui.devV41AceSkipTitle
import com.harmony.qwen4.ui.devV41MoeCacheModeSubtitle
import com.harmony.qwen4.ui.devV41MoeCacheModeTitle
import com.harmony.qwen4.ui.devV41SectionSubtitle
import com.harmony.qwen4.ui.devV41SectionTitle
import com.harmony.qwen4.ui.devV41VoiceNpuSubtitle
import com.harmony.qwen4.ui.devV41VoiceNpuTitle
import com.harmony.qwen4.ui.moeCacheModeDetail
import com.harmony.qwen4.ui.moeCacheModeLabel
import com.harmony.qwen4.ui.voiceNpuStatusLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive JVM unit test suite for Harmony v4.1 Android Developer Options Controls & Diagnostics:
 * 1. Preference persistence & defaults (`MoeCacheMode`, `aceColdMissSkipEnabled`,
 *    `voiceHexagonNpuOffloadEnabled`) via SharedPreferences round-trip & unknown-wire fail-closed checks.
 * 2. Engine env-flag generation (`Q4_CECAR_MODE`/`BETA`/`KAPPA`, verified-only `Q4_ACE_GSP_PATH`
 *    & `Q4_ACE_GSP_SHA256`, `HARMONY_VOICE_NPU_OFFLOAD`) and live Voice Hexagon NPU vs CPU fallback.
 * 3. Strict 5-item Consumer Settings & 3-Option Model Catalog invariant guards (ZERO leakage into
 *    consumer Settings or ModelsScreen).
 * 4. Complete EN + AR bilingual string parity across all v4.1 controls & diagnostics.
 * 5. `FlashAdapter-KV` Primal-Dual LRU + 1-Bit XNOR long-context telemetry parsing & PII-redacted
 *    diagnostics formatting (zero secrets/paths/IPs/SSIDs/MACs/serials/emails).
 */
class V41DeveloperOptionsControlsUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun buildSyntheticQ4acBytes(
        magic: Int = AceGspVerifier.MAGIC_Q4AC,
        version: Int = AceGspVerifier.VERSION_V1,
        flags: Int = AceGspVerifier.FLAG_HAS_CRC32 or (1 shl 2),
        nLayers: Int = AceGspVerifier.NUM_LAYERS,
        nExperts: Int = AceGspVerifier.NUM_EXPERTS,
        encoding: Int = AceGspVerifier.ENC_FP16,
        protectedTopR: Int = 4,
        maxSkips: Int = 3,
        corruptPayloadCrc: Boolean = false,
        corruptHeaderCrc: Boolean = false,
    ): ByteArray {
        val bytes = ByteArray(AceGspVerifier.EXPECTED_FILE_BYTES.toInt())
        // Populate deterministic FP16 1.0 (0x3C00) GSP payload across 40 x 256 entries
        var off = AceGspVerifier.HEADER_BYTES
        for (i in 0 until (AceGspVerifier.NUM_LAYERS * AceGspVerifier.NUM_EXPERTS)) {
            bytes[off++] = 0x00
            bytes[off++] = 0x3C
        }
        val payloadCrc = AceGspVerifier.crc32Ieee(
            bytes,
            AceGspVerifier.HEADER_BYTES,
            AceGspVerifier.GSP_PAYLOAD_BYTES,
        )
        val bb = ByteBuffer.wrap(bytes, 0, AceGspVerifier.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, magic)
        bb.putInt(4, version)
        bb.putInt(8, AceGspVerifier.HEADER_BYTES)
        bb.putInt(12, flags)
        bb.putShort(16, nLayers.toShort())
        bb.putShort(18, nExperts.toShort())
        bb.putShort(20, encoding.toShort())
        bytes[22] = protectedTopR.toByte()
        bytes[23] = maxSkips.toByte()
        bb.putInt(24, 0)
        bb.putInt(28, if (corruptPayloadCrc) payloadCrc xor 0x1 else payloadCrc)
        bb.putInt(32, AceGspVerifier.GSP_PAYLOAD_BYTES)
        bb.putFloat(36, 0.702448f)
        bb.putFloat(40, 1.98f)
        bb.putFloat(44, 0.85f)
        bb.putFloat(48, 0.35f)
        bb.putFloat(52, 1.0f)
        bb.putFloat(56, 0.65f)

        val hdrCrc = AceGspVerifier.crc32Ieee(bytes, 0, AceGspVerifier.HEADER_BYTES)
        bb.putInt(24, if (corruptHeaderCrc) hdrCrc xor 0x1 else hdrCrc)
        return bytes
    }

    private fun createInMemorySharedPreferences(): Pair<SharedPreferences, MutableMap<String, Any?>> {
        val store = linkedMapOf<String, Any?>()
        lateinit var editor: SharedPreferences.Editor
        val pending = linkedMapOf<String, Any?>()
        val removals = linkedSetOf<String>()
        var clearFlag = false

        fun flush() {
            if (clearFlag) {
                store.clear()
                clearFlag = false
            }
            for (k in removals) store.remove(k)
            removals.clear()
            store.putAll(pending)
            pending.clear()
        }

        editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "putString", "putInt", "putLong", "putFloat", "putBoolean", "putStringSet" -> {
                    val key = args[0] as String
                    pending[key] = args[1]
                    removals.remove(key)
                    editor
                }
                "remove" -> {
                    val key = args[0] as String
                    pending.remove(key)
                    removals.add(key)
                    editor
                }
                "clear" -> {
                    pending.clear()
                    removals.clear()
                    clearFlag = true
                    editor
                }
                "commit" -> {
                    flush()
                    true
                }
                "apply" -> {
                    flush()
                    null
                }
                else -> editor
            }
        } as SharedPreferences.Editor

        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> (store[args[0] as String] as? String) ?: (args[1] as? String)
                "getBoolean" -> (store[args[0] as String] as? Boolean) ?: (args[1] as Boolean)
                "getInt" -> (store[args[0] as String] as? Int) ?: (args[1] as Int)
                "getLong" -> (store[args[0] as String] as? Long) ?: (args[1] as Long)
                "getFloat" -> (store[args[0] as String] as? Float) ?: (args[1] as Float)
                "contains" -> store.containsKey(args[0] as String)
                "getAll" -> LinkedHashMap(store)
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences

        return prefs to store
    }

    private fun createMockContextWithPrefs(prefs: SharedPreferences): Context =
        object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }

    // =========================================================================
    // 1. Preference Persistence & Defaults
    // =========================================================================

    @Test
    fun v41PreferencesPersistRoundTripAndFailClosedOnUnknownWireValues() {
        assertEquals(MoeCacheMode.LOSSLESS, HarmonyPreferences.DEFAULT_MOE_CACHE_MODE)
        // v5.0 Rule-1 Silicon Verdict: Q4AC-GSP + Auto PD-LRU enabled by default (fail-closed when
        // no verified GSP table is present on disk; AR ACE hard-off; Sacred Quran b=0 hard-locked).
        assertTrue(HarmonyPreferences.DEFAULT_ACE_COLD_MISS_SKIP)
        assertFalse(HarmonyPreferences.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD)
        assertFalse(VoiceNpuStatusResolver.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD)

        val defaultUi = HarmonyUiState()
        assertEquals(MoeCacheMode.LOSSLESS, defaultUi.moeCacheMode)
        assertTrue(defaultUi.aceColdMissSkipEnabled)
        assertFalse(defaultUi.aceGspVerified)
        assertFalse(defaultUi.voiceHexagonNpuOffloadEnabled)
        assertEquals(VoiceNpuStatus.AUTO_CPU_FALLBACK, defaultUi.voiceNpuStatus)

        val (sp, rawStore) = createInMemorySharedPreferences()
        val prefs = HarmonyPreferences(createMockContextWithPrefs(sp))

        // Initial defaults (Q4AC-GSP auto-activates fail-closed when verified; Voice NPU OFF)
        assertEquals(MoeCacheMode.LOSSLESS, prefs.moeCacheMode)
        assertTrue(prefs.aceColdMissSkipEnabled)
        assertFalse(prefs.voiceHexagonNpuOffloadEnabled)

        // Round-trip Balanced (CECAR) + ACE OFF/ON; Voice Hexagon HMX removed in v5.0 -> stays OFF
        prefs.moeCacheMode = MoeCacheMode.BALANCED_CECAR
        prefs.aceColdMissSkipEnabled = false
        prefs.voiceHexagonNpuOffloadEnabled = true

        val prefsReloaded = HarmonyPreferences(createMockContextWithPrefs(sp))
        assertEquals(MoeCacheMode.BALANCED_CECAR, prefsReloaded.moeCacheMode)
        assertFalse(prefsReloaded.aceColdMissSkipEnabled)
        assertFalse("Voice Hexagon HMX removed in v5.0 -> stays OFF", prefsReloaded.voiceHexagonNpuOffloadEnabled)
        prefsReloaded.aceColdMissSkipEnabled = true
        assertTrue(prefs.aceColdMissSkipEnabled)

        // Round-trip Voice NPU back OFF
        prefsReloaded.voiceHexagonNpuOffloadEnabled = false
        assertFalse(prefs.voiceHexagonNpuOffloadEnabled)

        // Round-trip Max Speed (Primal-Dual LRU)
        prefsReloaded.moeCacheMode = MoeCacheMode.MAX_SPEED_PD_LRU
        assertEquals(MoeCacheMode.MAX_SPEED_PD_LRU, prefs.moeCacheMode)

        // Fail-closed on corrupt/unknown wire string stored on disk (both v5 JSON flags & legacy key)
        rawStore["v5_feature_flags_json"] = """{"v41_moe_cache_mode":"corrupt_unknown_policy"}"""
        assertEquals(MoeCacheMode.LOSSLESS, prefs.moeCacheMode)
        rawStore.remove("v5_feature_flags_json")
        rawStore["v41_moe_cache_mode"] = "corrupt_unknown_policy"
        assertEquals(MoeCacheMode.LOSSLESS, prefs.moeCacheMode)
        assertEquals(MoeCacheMode.LOSSLESS, MoeCacheMode.fromWire(null))
        assertEquals(MoeCacheMode.LOSSLESS, MoeCacheMode.fromWire(""))
        assertEquals(MoeCacheMode.BALANCED_CECAR, MoeCacheMode.fromWire("FIXED"))
        assertEquals(MoeCacheMode.MAX_SPEED_PD_LRU, MoeCacheMode.fromWire("pd_lru"))
    }

    // =========================================================================
    // 2. Engine Env-Flag Generation (8 GB MoE Cache, ACE Eq. 4, Voice NPU)
    // =========================================================================

    @Test
    fun moeCacheModesMapToExactV41EngineCecarAndPrimalDualLruEnvFlags() {
        fun baseCfg(mode: MoeCacheMode) = HarmonyEngineService.StartConfig(
            modelPath = "",
            engramPath = "",
            tokenizerPath = "",
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 32_768,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
            moeCacheMode = mode,
        )

        // Default: Lossless (FlashMoE/AdapMoE, 0.000 KLD) -> ALL CECAR env vars unset!
        val envLossless = HarmonyEngineService.buildV11EnvPlan(baseCfg(MoeCacheMode.LOSSLESS), memTotalMb = 8_192L)
        assertNull(envLossless[HarmonyEngineService.ENV_CECAR_MODE])
        assertNull(envLossless[HarmonyEngineService.ENV_CECAR_BETA])
        assertNull(envLossless[HarmonyEngineService.ENV_CECAR_KAPPA])

        // Balanced (CECAR): -24.3% UFS misses, beta=0.10, +0 B, top-1 protected
        val envCecar = HarmonyEngineService.buildV11EnvPlan(baseCfg(MoeCacheMode.BALANCED_CECAR), memTotalMb = 8_192L)
        assertEquals("fixed", envCecar[HarmonyEngineService.ENV_CECAR_MODE])
        assertEquals("0.10", envCecar[HarmonyEngineService.ENV_CECAR_BETA])
        assertNull(envCecar[HarmonyEngineService.ENV_CECAR_KAPPA])

        // Max Speed (Primal-Dual LRU): -28.6% UFS misses, kappa=2.5, +0 B, top-1 protected
        val envPdLru = HarmonyEngineService.buildV11EnvPlan(baseCfg(MoeCacheMode.MAX_SPEED_PD_LRU), memTotalMb = 8_192L)
        assertEquals("pdlru", envPdLru[HarmonyEngineService.ENV_CECAR_MODE])
        assertNull(envPdLru[HarmonyEngineService.ENV_CECAR_BETA])
        assertEquals("2.5", envPdLru[HarmonyEngineService.ENV_CECAR_KAPPA])
    }

    @Test
    fun aceColdMissSkipActivatesOnlyWhenEnabledAndQ4acBinaryIsVerified() {
        val dir = tempFolder.newFolder("ace_gsp_test")
        val validBytes = buildSyntheticQ4acBytes()
        val validSha = AceGspVerifier.sha256Hex(validBytes)
        val validFile = File(dir, AceGspVerifier.FILENAME).apply { writeBytes(validBytes) }

        // Direct verifier checks
        val okRes = AceGspVerifier.verifyFile(validFile, expectedSha256 = validSha)
        assertTrue(okRes.verified)
        assertEquals(20_736L, okRes.actualSizeBytes)
        assertEquals(4, okRes.protectedTopR)

        // Corrupt variants fail closed
        assertFalse(AceGspVerifier.verifyBytes(ByteArray(1024), validSha).verified)
        assertEquals("invalid_size", AceGspVerifier.verifyBytes(ByteArray(1024), validSha).reason)

        val elfBytes = buildSyntheticQ4acBytes(magic = AceGspVerifier.MAGIC_ELF)
        assertEquals("blocked_elf_binary", AceGspVerifier.verifyBytes(elfBytes, null).reason)

        val badMagic = buildSyntheticQ4acBytes(magic = 0xDEADBEEF.toInt())
        assertEquals("bad_magic", AceGspVerifier.verifyBytes(badMagic, null).reason)

        val badHdrCrc = buildSyntheticQ4acBytes(corruptHeaderCrc = true)
        assertEquals("crc32_mismatch", AceGspVerifier.verifyBytes(badHdrCrc, null).reason)

        val badPayCrc = buildSyntheticQ4acBytes(corruptPayloadCrc = true)
        assertEquals("crc32_mismatch", AceGspVerifier.verifyBytes(badPayCrc, null).reason)

        val wrongShaRes = AceGspVerifier.verifyFile(validFile, expectedSha256 = "0".repeat(64))
        assertFalse(wrongShaRes.verified)
        assertEquals("sha256_mismatch", wrongShaRes.reason)

        val badProtR = buildSyntheticQ4acBytes(protectedTopR = 2)
        assertEquals("invalid_guardrails", AceGspVerifier.verifyBytes(badProtR, null).reason)

        fun cfgForAce(enabled: Boolean, path: String, expectedSha: String) = HarmonyEngineService.StartConfig(
            modelPath = "",
            engramPath = "",
            tokenizerPath = "",
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 32_768,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
            aceColdMissSkipEnabled = enabled,
            aceGspPath = path,
            aceGspExpectedSha256 = expectedSha,
        )

        // 1. Toggle OFF even with verified file -> strictly unset (+0 B)
        val envOff = HarmonyEngineService.buildV11EnvPlan(cfgForAce(false, validFile.absolutePath, validSha), 8_192L)
        assertNull(envOff[HarmonyEngineService.ENV_ACE_GSP_PATH])
        assertNull(envOff[HarmonyEngineService.ENV_ACE_GSP_SHA256])

        // 2. Toggle ON with missing file -> fail-closed unset
        val missingPath = File(dir, "missing_q4ac.bin").absolutePath
        val envMissing = HarmonyEngineService.buildV11EnvPlan(cfgForAce(true, missingPath, validSha), 8_192L)
        assertNull(envMissing[HarmonyEngineService.ENV_ACE_GSP_PATH])
        assertNull(envMissing[HarmonyEngineService.ENV_ACE_GSP_SHA256])

        // 3. Toggle ON with wrong SHA-256 -> fail-closed unset
        val envWrongSha = HarmonyEngineService.buildV11EnvPlan(cfgForAce(true, validFile.absolutePath, "f".repeat(64)), 8_192L)
        assertNull(envWrongSha[HarmonyEngineService.ENV_ACE_GSP_PATH])
        assertNull(envWrongSha[HarmonyEngineService.ENV_ACE_GSP_SHA256])

        // 4. Toggle ON with verified Q4AC file -> exports exact path & SHA-256!
        val envActive = HarmonyEngineService.buildV11EnvPlan(cfgForAce(true, validFile.absolutePath, validSha), 8_192L)
        assertEquals(validFile.absolutePath, envActive[HarmonyEngineService.ENV_ACE_GSP_PATH])
        assertEquals(validSha, envActive[HarmonyEngineService.ENV_ACE_GSP_SHA256])

        // Optional local real-artifact check when HARMONY_REAL_Q4AC_PATH is passed (zero hardcoded local paths!)
        val realPath = System.getenv("HARMONY_REAL_Q4AC_PATH")?.trim().orEmpty()
        if (realPath.isNotEmpty()) {
            val realFile = File(realPath)
            if (realFile.isFile) {
                val realRes = AceGspVerifier.verifyFile(realFile)
                assertTrue("Real q4ac_v7_gsp.bin must pass full Q4AC v1 + CRC32 + SHA-256 verification", realRes.verified)
                assertEquals(AceGspVerifier.EXPECTED_SHA256, realRes.sha256Hex)
                assertEquals(20_736L, realRes.actualSizeBytes)
                assertTrue(realRes.protectedTopR >= 4)
            }
        }

        // Multi-directory discovery skips corrupt copy and locates verified file cleanly
        val dirBad = tempFolder.newFolder("ace_dir_bad")
        val dirGood = tempFolder.newFolder("ace_dir_good")
        File(dirBad, AceGspVerifier.FILENAME).writeBytes(badPayCrc)
        File(dirGood, AceGspVerifier.FILENAME).writeBytes(validBytes)
        val located = AceGspVerifier.locateVerifiedInDirs(listOf(dirBad, dirGood), expectedSha256 = validSha)
        assertTrue(located.verified)
        assertEquals(File(dirGood, AceGspVerifier.FILENAME).absolutePath, located.filePath)

        // End-to-end StartConfig / ModelRepository / HarmonyEngineService wiring verification
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        for (tok in listOf(
            "EXTRA_MOE_CACHE_MODE",
            "EXTRA_ACE_COLD_MISS_SKIP",
            "EXTRA_ACE_GSP_PATH",
            "EXTRA_VOICE_NPU_OFFLOAD",
            "ENV_CECAR_MODE",
            "ENV_CECAR_BETA",
            "ENV_CECAR_KAPPA",
            "ENV_ACE_GSP_PATH",
            "ENV_ACE_GSP_SHA256",
            "ENV_VOICE_NPU_OFFLOAD",
            "AceGspVerifier.isVerifiedFile(",
        )) {
            assertTrue("HarmonyEngineService must wire '$tok'", svcSrc.contains(tok))
        }
        val repoSrc = resolveAppFile("src/main/java/com/harmony/qwen4/models/ModelRepository.kt").readText()
        assertTrue(repoSrc.contains("verifyAceGspArtifact("))
        assertTrue(repoSrc.contains("importVerifiedAceGspBytes("))
        assertTrue(repoSrc.contains("moeCacheMode = prefs.moeCacheMode"))
        assertTrue(repoSrc.contains("aceColdMissSkipEnabled = prefs.aceColdMissSkipEnabled"))
        assertTrue(repoSrc.contains("voiceHexagonNpuOffloadEnabled = prefs.voiceHexagonNpuOffloadEnabled"))
    }

    @Test
    fun voiceHexagonNpuOffloadEnvLiveCapabilitiesAndStatusResolutionWorkEndToEnd() {
        // Frozen JNI export count unchanged (15 total: 11 legacy + 3 Smart Turn v3 + 1 v5.0 streaming ASR)
        val nativeMethods = HarmonyAudioNative::class.java.declaredMethods.filter { Modifier.isNative(it.modifiers) }
        assertEquals(HarmonyAudioNative.TOTAL_JNI_EXPORT_COUNT, nativeMethods.size)
        assertEquals(15, nativeMethods.size)

        // Capabilities JSON parsing for additive "npu_audio_hmx"
        val capsNpu = HarmonyAudioNative.parseCapabilitiesJson(
            """{"native_loaded":true,"asr_ready":true,"tts_ready":true,"backend":"hexagon_cdsp_hmx","npu_audio_hmx":true}""",
            nativeLoadedFallback = true,
        )
        assertTrue(capsNpu.npuAudioHmxSupported)
        assertEquals("hexagon_cdsp_hmx", capsNpu.backend)

        val capsLegacy = HarmonyAudioNative.parseCapabilitiesJson(
            """{"native_loaded":true,"asr_ready":true,"tts_ready":true,"backend":"neon_i8mm"}""",
            nativeLoadedFallback = true,
        )
        assertFalse(capsLegacy.npuAudioHmxSupported)
        assertEquals("neon_i8mm", capsLegacy.backend)

        // Non-opening OfflineAudioOrchestrator.queryCapabilities() must NOT open .q4aud weights
        val openCalls = AtomicInteger(0)
        val fakeAudioBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long {
                openCalls.incrementAndGet()
                return 42L
            }
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String =
                """{"native_loaded":true,"backend":"cdsp_hmx","npu_audio_hmx":true}"""
        }
        val orch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("aud_models"),
            scratchDir = tempFolder.newFolder("aud_scratch"),
            backend = fakeAudioBackend,
        )
        val queried = orch.queryCapabilities()
        assertEquals("queryCapabilities must never open model weights", 0, openCalls.get())
        assertTrue(queried.npuAudioHmxSupported)
        orch.setVoiceHexagonNpuOffloadEnabled(false)
        assertFalse(orch.isVoiceHexagonNpuOffloadEnabled())
        orch.setVoiceHexagonNpuOffloadEnabled(true)
        assertTrue(orch.isVoiceHexagonNpuOffloadEnabled())

        // Status resolution across all 4 runtime regimes
        assertEquals(
            VoiceNpuStatus.HEXAGON_NPU_ACTIVE,
            VoiceNpuStatusResolver.resolve(
                offloadEnabled = true,
                audioNativeLoaded = true,
                audioNpuHmxSupported = true,
                hasCdsprpc = true,
                forceCpuFallback = false,
            ),
        )
        assertEquals(
            VoiceNpuStatus.AUTO_CPU_FALLBACK,
            VoiceNpuStatusResolver.resolve(
                offloadEnabled = true,
                audioNativeLoaded = true,
                audioNpuHmxSupported = false,
                hasCdsprpc = true,
                forceCpuFallback = false,
            ),
        )
        assertEquals(
            VoiceNpuStatus.DISABLED_CPU_ONLY,
            VoiceNpuStatusResolver.resolve(
                offloadEnabled = false,
                audioNativeLoaded = true,
                audioNpuHmxSupported = true,
                hasCdsprpc = true,
                forceCpuFallback = false,
            ),
        )
        assertEquals(
            VoiceNpuStatus.DISABLED_CPU_ONLY,
            VoiceNpuStatusResolver.resolve(
                offloadEnabled = true,
                audioNativeLoaded = true,
                audioNpuHmxSupported = true,
                hasCdsprpc = true,
                forceCpuFallback = true,
            ),
        )
        assertEquals(
            VoiceNpuStatus.AUDIO_ENGINE_UNAVAILABLE,
            VoiceNpuStatusResolver.resolve(
                offloadEnabled = true,
                audioNativeLoaded = false,
                audioNpuHmxSupported = false,
                hasCdsprpc = false,
                forceCpuFallback = false,
            ),
        )

        // Env flag wiring in HarmonyEngineService.buildV11EnvPlan (aligned with Engine PR #263: explicit "1" opt-in, "0" default/off)
        val envOptIn = HarmonyEngineService.buildV11EnvPlan(
            HarmonyEngineService.StartConfig(
                modelPath = "", engramPath = "", tokenizerPath = "", dflash2Path = "", visionPath = "",
                bindHost = "127.0.0.1", port = 8080, apiKey = "", maxContext = 32_768,
                ramBudgetMb = 0, enableShortlist = true, moeTier2Mode = "dma40",
                voiceHexagonNpuOffloadEnabled = true,
                forceCpuFallback = false,
            ),
            memTotalMb = 12_288L,
        )
        assertEquals("1", envOptIn[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])

        val envOff = HarmonyEngineService.buildV11EnvPlan(
            HarmonyEngineService.StartConfig(
                modelPath = "", engramPath = "", tokenizerPath = "", dflash2Path = "", visionPath = "",
                bindHost = "127.0.0.1", port = 8080, apiKey = "", maxContext = 32_768,
                ramBudgetMb = 0, enableShortlist = true, moeTier2Mode = "dma40",
                voiceHexagonNpuOffloadEnabled = false,
                forceCpuFallback = false,
            ),
            memTotalMb = 12_288L,
        )
        assertEquals("0", envOff[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])

        val envForceCpu = HarmonyEngineService.buildV11EnvPlan(
            HarmonyEngineService.StartConfig(
                modelPath = "", engramPath = "", tokenizerPath = "", dflash2Path = "", visionPath = "",
                bindHost = "127.0.0.1", port = 8080, apiKey = "", maxContext = 32_768,
                ramBudgetMb = 0, enableShortlist = true, moeTier2Mode = "dma40",
                voiceHexagonNpuOffloadEnabled = true,
                forceCpuFallback = true,
            ),
            memTotalMb = 12_288L,
        )
        assertEquals("0", envForceCpu[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])
    }

    // =========================================================================
    // 3. Strict 5-Item Consumer Settings & 3-Option Model Catalog Invariant Guard
    // =========================================================================

    @Test
    fun consumerSettingsStayStrictlyFiveItemsAndModelCatalogStaysStrictlyThreePacks() {
        // 5-item Consumer Settings spec untouched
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

        // 3-Option Model Catalog untouched
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)
        assertEquals(
            listOf(HarmonyPackId.CORE_AI, HarmonyPackId.VOICE, HarmonyPackId.IMAGE_GENERATION),
            HarmonyPackCatalog.USER_VISIBLE_PACKS.map { it.id },
        )

        // All v4.1 controls live strictly inside DeveloperOptionsScreen, ZERO inside normal Settings!
        val apiSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val normalStart = apiSrc.indexOf("fun ApiIntegrationsScreen(")
        val devStart = apiSrc.indexOf("fun DeveloperOptionsScreen(")
        assertTrue(normalStart >= 0 && devStart > normalStart)
        val normalBody = apiSrc.substring(normalStart, devStart)
        val devBody = apiSrc.substring(devStart)

        val v41DevTokens = listOf(
            "devV41SectionTitle",
            "devV41MoeCacheModeTitle",
            "MoeCacheMode.entries",
            "setMoeCacheMode(",
            "devV41AceSkipTitle",
            "setAceColdMissSkipEnabled(",
            "devAceGspPicker",
            "devV41VoiceNpuTitle",
            "setVoiceHexagonNpuOffloadEnabled(",
            "voiceNpuStatusLabel(",
            "devDiagnosticsFlashAdapterLabel",
            "flashAdapterKv.formatUiSummary(",
        )
        for (token in v41DevTokens) {
            assertFalse("5-item Consumer Settings MUST NOT contain v4.1 dev control '$token'", normalBody.contains(token))
            assertTrue("DeveloperOptionsScreen MUST wire v4.1 control '$token'", devBody.contains(token))
        }

        // ModelsScreen remains 100% free of v4.1 engine controls
        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        for (token in listOf("MoeCacheMode", "setAceColdMissSkipEnabled", "setVoiceHexagonNpuOffloadEnabled", "q4ac_v7_gsp")) {
            assertFalse("3-Option ModelsScreen MUST NOT contain '$token'", modelsSrc.contains(token))
        }
    }

    // =========================================================================
    // 4. Bilingual English & Arabic String Parity
    // =========================================================================

    @Test
    fun allV41DeveloperOptionsAndDiagnosticsStringsHaveFullEnArParity() {
        val pairs = mutableListOf(
            EnglishStrings.devV41SectionTitle to ArabicStrings.devV41SectionTitle,
            EnglishStrings.devV41SectionSubtitle to ArabicStrings.devV41SectionSubtitle,
            EnglishStrings.devV41MoeCacheModeTitle to ArabicStrings.devV41MoeCacheModeTitle,
            EnglishStrings.devV41MoeCacheModeSubtitle to ArabicStrings.devV41MoeCacheModeSubtitle,
            EnglishStrings.devV41AceSkipTitle to ArabicStrings.devV41AceSkipTitle,
            EnglishStrings.devV41AceSkipSubtitle to ArabicStrings.devV41AceSkipSubtitle,
            EnglishStrings.devV41AceImportBtn to ArabicStrings.devV41AceImportBtn,
            EnglishStrings.devV41VoiceNpuTitle to ArabicStrings.devV41VoiceNpuTitle,
            EnglishStrings.devV41VoiceNpuSubtitle to ArabicStrings.devV41VoiceNpuSubtitle,
            EnglishStrings.devDiagnosticsSectionTitle to ArabicStrings.devDiagnosticsSectionTitle,
            EnglishStrings.devDiagnosticsFlashAdapterLabel to ArabicStrings.devDiagnosticsFlashAdapterLabel,
            EnglishStrings.devDiagnosticsMoeCacheLabel to ArabicStrings.devDiagnosticsMoeCacheLabel,
            EnglishStrings.devDiagnosticsAceSkipLabel to ArabicStrings.devDiagnosticsAceSkipLabel,
            EnglishStrings.devDiagnosticsVoiceNpuLabel to ArabicStrings.devDiagnosticsVoiceNpuLabel,
            EnglishStrings.devDiagnosticsCopyBtn to ArabicStrings.devDiagnosticsCopyBtn,
            EnglishStrings.devDiagnosticsRunNpuProbeBtn to ArabicStrings.devDiagnosticsRunNpuProbeBtn,
            EnglishStrings.devDiagnosticsProbingNpuBtn to ArabicStrings.devDiagnosticsProbingNpuBtn,
            EnglishStrings.devDiagnosticsRunSiliconBtn to ArabicStrings.devDiagnosticsRunSiliconBtn,
            EnglishStrings.devDiagnosticsCheckingSiliconBtn to ArabicStrings.devDiagnosticsCheckingSiliconBtn,
            EnglishStrings.devDiagnosticsBatterySettingsBtn to ArabicStrings.devDiagnosticsBatterySettingsBtn,
            EnglishStrings.devContextMemoryTitle("32K") to ArabicStrings.devContextMemoryTitle("32K"),
            EnglishStrings.devContextMemorySubtitle to ArabicStrings.devContextMemorySubtitle,
            EnglishStrings.devContextSetToast("32K") to ArabicStrings.devContextSetToast("32K"),
            EnglishStrings.devContextRestartingToast("32K") to ArabicStrings.devContextRestartingToast("32K"),
            EnglishStrings.devContextApplyRestartBtn("32K") to ArabicStrings.devContextApplyRestartBtn("32K"),
            EnglishStrings.imageGen.mingPromptEnhanceSubtitle to ArabicStrings.imageGen.mingPromptEnhanceSubtitle,
            EnglishStrings.imageGen.transparentRgbaSubtitle to ArabicStrings.imageGen.transparentRgbaSubtitle,
        )

        for (mode in MoeCacheMode.entries) {
            pairs += EnglishStrings.moeCacheModeLabel(mode) to ArabicStrings.moeCacheModeLabel(mode)
            pairs += EnglishStrings.moeCacheModeDetail(mode) to ArabicStrings.moeCacheModeDetail(mode)
        }
        for (status in VoiceNpuStatus.entries) {
            pairs += EnglishStrings.voiceNpuStatusLabel(status) to ArabicStrings.voiceNpuStatusLabel(status)
        }
        for (pair in listOf(
            Triple(true, true, "verified"),
            Triple(true, false, "missing"),
            Triple(false, true, "verified"),
            Triple(false, false, "missing"),
        )) {
            pairs += EnglishStrings.aceGspStatusLabel(pair.first, pair.second, pair.third) to
                ArabicStrings.aceGspStatusLabel(pair.first, pair.second, pair.third)
        }

        // FlashAdapter-KV UI summary EN + AR (both standby and active telemetry)
        val standbyFa = FlashAdapterKvTelemetry()
        pairs += standbyFa.formatUiSummary(131_072, isArabic = false) to standbyFa.formatUiSummary(131_072, isArabic = true)
        val liveFa = FlashAdapterKvTelemetry(
            active = true,
            pdLruEnabled = true,
            pdLruHits = 840L,
            pdLruMisses = 160L,
            pdLruPi = 0.42,
            xnor1BitActive = true,
            idxMode = "xnor1b",
            pagesSpilled = 512L,
        )
        pairs += liveFa.formatUiSummary(131_072, isArabic = false) to liveFa.formatUiSummary(131_072, isArabic = true)

        for ((en, ar) in pairs) {
            assertTrue("English copy must not be blank", en.isNotBlank())
            assertTrue("Arabic copy must not be blank", ar.isNotBlank())
            assertNotEquals("Arabic translation must differ from English: $en", en, ar)
            assertTrue("Arabic string must contain Arabic script: '$ar'", OfflineTtsController.containsArabicScript(ar))
        }
    }

    @Test
    fun devOpsCopyPolishAndAndroid16InstrumentedTestContractsMatchV4Catalog() {
        // 1. Polished DevOps Prompt Enhance & Transparent PNG subtitles use accurate FLUX.2 / Image Generation copy (zero legacy Ming-Image)
        for (subtitle in listOf(
            EnglishStrings.imageGen.mingPromptEnhanceSubtitle,
            ArabicStrings.imageGen.mingPromptEnhanceSubtitle,
            EnglishStrings.imageGen.transparentRgbaSubtitle,
            ArabicStrings.imageGen.transparentRgbaSubtitle,
        )) {
            assertFalse("DevOps image subtitle must not mention legacy Ming: $subtitle", subtitle.contains("Ming", ignoreCase = true))
            assertTrue("DevOps image subtitle must reference FLUX.2: $subtitle", subtitle.contains("FLUX.2"))
        }

        // 2. Context Memory Length localized cleanly under AR RTL and strictly inside DeveloperOptionsScreen
        assertEquals("Context Memory Length (32K)", EnglishStrings.devContextMemoryTitle("32K"))
        assertTrue(ArabicStrings.devContextMemoryTitle("32K").contains("32K"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.devContextMemoryTitle("32K")))

        val screenSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val normalStart = screenSrc.indexOf("fun ApiIntegrationsScreen(")
        val devStart = screenSrc.indexOf("fun DeveloperOptionsScreen(")
        val normalBody = screenSrc.substring(normalStart, devStart)
        val devBody = screenSrc.substring(devStart)
        assertFalse("5-item Consumer Settings must NOT contain devContextMemoryTitle", normalBody.contains("devContextMemoryTitle("))
        assertTrue("DeveloperOptionsScreen must use localized devContextMemoryTitle", devBody.contains("devContextMemoryTitle("))
        assertFalse("DeveloperOptionsScreen must not hardcode English 'Context Memory Length ('", devBody.contains("\"Context Memory Length ("))

        // 3. HarmonyUiInstrumentedTest aligns with live v4.1.0 13-artifact Core AI & FLUX.2-klein-4B Universal ET_N/2 (~4.3 GB) defaults
        assertEquals(13, ModelCatalog.defaultBundleArtifacts(EngramChoice.Q4_FAST).size)
        val defaultPack = ImageModelCatalog.defaultOfficialPack()
        assertEquals(ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id, defaultPack.id)
        assertEquals("4.3 GB", ImageModelCatalog.formatPackSizeGb(defaultPack.totalDiskBytes))

        val uiTestSrc = resolveAppFile("src/androidTest/java/com/harmony/qwen4/HarmonyUiInstrumentedTest.kt").readText()
        assertTrue(uiTestSrc.contains("assertEquals(\"Expected exactly 13 Core AI artifacts\", 13, coreBundle.size)"))
        assertTrue(uiTestSrc.contains("ArabicStrings.packCoreDownloadCta("))
        assertTrue(uiTestSrc.contains("ImageModelCatalog.defaultOfficialPack()"))
        assertTrue(uiTestSrc.contains("EnglishStrings.devDiagnosticsSectionTitle"))
        assertFalse(uiTestSrc.contains("+16.1 GB"))
        assertFalse(uiTestSrc.contains("MING_IMAGE_02_PACK"))
        assertFalse(uiTestSrc.contains("Hardware Diagnostics & Background Survival"))
    }

    // =========================================================================
    // 5. FlashAdapter-KV Telemetry Parsing & Redacted Diagnostics Formatting
    // =========================================================================

    @Test
    fun engineTelemetryParsesFlashAdapterKvNestedAndFlatJsonAndRedactsDiagnosticsZeroPii() {
        // 5A. Nested JSON object parsing (Primal-Dual LRU + 1-Bit XNOR + Exact-Mean Residual)
        val nestedJson = """
            {
              "status": "ok",
              "running": true,
              "backend": "hexagon-v81",
              "model_profile": "V7-FITQ2",
              "flashadapter_kv": {
                "active": true,
                "pd_lru_enabled": true,
                "pd_lru_hits": 912,
                "pd_lru_misses": 88,
                "pd_lru_pi": 0.375,
                "pd_lru_lambda": 0.140,
                "xnor_1b": true,
                "idx_mode": "xnor1b",
                "residual_mean_enabled": true,
                "d0_prefetch_hits": 244,
                "d0_sync_cold_misses": 12,
                "pages_spilled": 1024,
                "o_direct_active": true,
                "index_dram_mb": 5.0
              }
            }
        """.trimIndent()
        val telNested = EngineTelemetry.fromJson(nestedJson)
        assertTrue(telNested.flashAdapterKv.active)
        assertTrue(telNested.flashAdapterKv.pdLruEnabled)
        assertEquals(912L, telNested.flashAdapterKv.pdLruHits)
        assertEquals(88L, telNested.flashAdapterKv.pdLruMisses)
        assertEquals(91.2, telNested.flashAdapterKv.pdLruHitRatePct, 0.05)
        assertTrue(telNested.flashAdapterKv.xnor1BitActive)
        assertTrue(telNested.flashAdapterKv.residualMeanEnabled)
        assertEquals(1024L, telNested.flashAdapterKv.pagesSpilled)
        assertTrue(telNested.flashAdapterKv.oDirectActive)
        assertTrue(telNested.flashAdapterKv.resolvedIndexModeLabel.contains("1-Bit XNOR"))

        // 5B. Flat JSON parsing & legacy backward compatibility (no flashadapter fields -> Standby)
        val flatJson = """
            {
              "status": "ok",
              "running": true,
              "backend": "hexagon-v81",
              "flashadapter_active": true,
              "flashadapter_pd_lru": true,
              "flashadapter_pd_lru_hits": 50,
              "flashadapter_pd_lru_misses": 50,
              "flashadapter_idx_mode": "tq4b"
            }
        """.trimIndent()
        val telFlat = EngineTelemetry.fromJson(flatJson)
        assertTrue(telFlat.flashAdapterKv.hasLiveMetrics)
        assertEquals(50.0, telFlat.flashAdapterKv.pdLruHitRatePct, 0.05)
        assertFalse(telFlat.flashAdapterKv.xnor1BitActive)
        assertTrue(telFlat.flashAdapterKv.resolvedIndexModeLabel.contains("TQ-4b"))

        val legacyTel = EngineTelemetry.fromJson("""{"status":"ok","running":true,"backend":"hexagon-v81"}""")
        assertFalse(legacyTel.flashAdapterKv.hasLiveMetrics)
        assertTrue(legacyTel.flashAdapterKv.formatRedactedReportLine(131_072).contains("Standby"))
        assertTrue(legacyTel.flashAdapterKv.formatRedactedReportLine(131_072).contains("Primal-Dual LRU"))
        assertTrue(legacyTel.flashAdapterKv.formatRedactedReportLine(131_072).contains("1-Bit XNOR"))

        // 5C. Markdown Copy Diagnostics includes all v4.1 controls + FlashAdapter-KV & scrubs ALL PII/secrets!
        val fakeSecret = "hrm_" + "cafebabe".repeat(8)
        val fakeIp = listOf("203", "0", "113", "77").joinToString(".")
        val fakeSsid = "HomePrivateWifi"
        val fakeEmail = "devuser" + "@example.net"
        val mdReport = DiagnosticsReportBuilder.buildMarkdownReport(
            DiagnosticsSnapshot(
                appVersionName = "4.1.0",
                appVersionCode = 19L,
                flavorLabel = "play",
                androidApi = 36,
                androidRelease = "16",
                buildId = "BP2A.250605.031",
                socModel = "SM8850",
                hardware = "qcom",
                supportedAbis = listOf("arm64-v8a"),
                socTierLabel = "VERIFIED_SM8850 (v81)",
                totalRamMb = 8_192L,
                availRamMb = 4_200L,
                ramTier = DeviceRamTier.TIER_8GB,
                thermalStatusCode = PowerManager.THERMAL_STATUS_NONE,
                engineBuildId = "v4.1.0@e94e0c300000",
                engineRunning = true,
                engineBackend = "hexagon-v81",
                siliconSanity = SiliconSanityResult(
                    failure = SanityFailure.NONE,
                    latencyMs = 240L,
                    checkedAtEpochMs = 1_750_000_000_000L,
                    fingerprintKey = "b".repeat(64),
                ),
                moeCacheMode = MoeCacheMode.MAX_SPEED_PD_LRU,
                aceColdMissSkipEnabled = true,
                aceGspVerified = true,
                aceGspReason = "verified",
                voiceNpuStatus = VoiceNpuStatus.HEXAGON_NPU_ACTIVE,
                voiceAudioBackend = "hexagon_cdsp_hmx",
                contextMaxTokens = 131_072,
                flashAdapterKv = telNested.flashAdapterKv,
                extraNotes = listOf(
                    "Authorization: Bearer $fakeSecret",
                    "peer=$fakeIp",
                    "wifi_ssid=$fakeSsid",
                    "email=$fakeEmail",
                    "local=/data/user/0/com.harmony.qwen4/no_backup/models/q4ac_v7_gsp.bin",
                ),
            ),
        )

        // All v4.1 diagnostics fields present
        assertTrue(mdReport.contains("8 GB MoE Cache Mode"))
        assertTrue(mdReport.contains("Primal-Dual LRU kappa=2.5"))
        assertTrue(mdReport.contains("ACE Cold-Miss Skip (Eq. 4)"))
        assertTrue(mdReport.contains("ACTIVE (q4ac_v7_gsp.bin verified"))
        assertTrue(mdReport.contains("Voice NPU Offload (CDSP Hypervisor)"))
        assertTrue(mdReport.contains("Hexagon NPU Active (CDSP Hypervisor HMX)"))
        assertTrue(mdReport.contains("FlashAdapter-KV (Long-Context)"))
        assertTrue(mdReport.contains("PD-LRU=ON"))
        assertTrue(mdReport.contains("XNOR-1b=ON"))
        assertTrue(mdReport.contains("max_ctx=128K"))

        // Zero PII / secret / path leaks
        assertFalse(mdReport.contains(fakeSecret))
        assertFalse(mdReport.contains(fakeIp))
        assertFalse(mdReport.contains(fakeSsid))
        assertFalse(mdReport.contains(fakeEmail))
        assertFalse(mdReport.contains("/data/user/0/"))
        assertTrue(mdReport.contains("[REDACTED_TOKEN]"))
        assertTrue(mdReport.contains("[REDACTED_IP]"))
        assertTrue(mdReport.contains("[REDACTED_SSID]"))
        assertTrue(mdReport.contains("[REDACTED_EMAIL]"))
        assertTrue(mdReport.contains("[REDACTED_PATH]"))

        // 5D. Redacted report & ViewModel buildDiagnosticsText also surface FlashAdapter-KV cleanly
        val probe = DeviceProbe(hasCdsprpc = true, hasI8mm = true, memTotalMb = 8_192L, memAvailMb = 4_200L)
        val fullRedacted = DiagnosticReportBuilder.buildRedactedReport(
            appVersion = "4.1.0",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = probe,
            telemetry = telNested,
            memAvailMb = 4_200L,
            installedCount = 9,
            modelsUsedMb = 23_000L,
            storageFreeMb = 50_000L,
            contextMaxTokens = 131_072,
            extraLogLines = listOf("token=$fakeSecret path=/data/local/tmp/secret.bin"),
        )
        assertTrue(fullRedacted.contains("FlashAdapter-KV: PD-LRU=ON"))
        assertTrue(fullRedacted.contains("XNOR-1b=ON"))
        assertFalse(fullRedacted.contains(fakeSecret))
        assertFalse(fullRedacted.contains("/data/local/tmp/"))

        val vmText = HarmonyViewModel.buildDiagnosticsText(
            appVersion = "4.1.0",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = probe,
            telemetry = telNested,
            memAvailMb = 4_200L,
            installedCount = 9,
            modelsUsedMb = 23_000L,
            storageFreeMb = 50_000L,
            contextMaxTokens = 131_072,
        )
        assertTrue(vmText.contains("FlashAdapter-KV: PD-LRU=ON"))
        assertTrue(vmText.contains("XNOR-1b=ON"))
    }
}
