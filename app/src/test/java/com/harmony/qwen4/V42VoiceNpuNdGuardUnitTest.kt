// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.NpuTenant
import com.harmony.qwen4.engine.VoiceNpuStatusResolver
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.InstalledAudioPacksStatus
import com.harmony.qwen4.service.HarmonyAudioBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Clean-room `V42_ENGINE_APK_ABI_CONTRACT [M3]` regression tests proving that
 * [OfflineAudioOrchestrator] gates `HARMONY_VOICE_NPU_OFFLOAD` through single-owner
 * [NdGuardNpuLease] (`NpuTenant.VOICE_NPU`) across both `nativeOpen` and `nativeSmartTurnLoad`,
 * fails closed to `"0"` (ARM64 NEON CPU) whenever `:engine` (`LLM_ENGINE`/`IMAGE_DIT`) or
 * `OCR_HMX` or thermal/burst risk holds/gates HMX, and releases the lease cleanly on close.
 */
class V42VoiceNpuNdGuardUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class RecordingAudioBackend(
        private val envMap: Map<String, String>,
        private val openShouldFail: Boolean = false,
        private val smartTurnShouldFail: Boolean = false,
    ) : HarmonyAudioBackend {
        override val isAvailable: Boolean = true
        override val unavailableReason: String = ""

        val envAtOpen = mutableListOf<String?>()
        val envAtSmartTurnLoad = mutableListOf<String?>()
        var closeCount = 0
        var smartTurnUnloadCount = 0
        private var nextHandle = 100L

        override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long {
            envAtOpen += envMap[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD]
            return if (openShouldFail) 0L else ++nextHandle
        }

        override fun close(handle: Long) {
            closeCount++
        }

        override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
        override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
        override fun getCapabilities(handle: Long): String = "{}"

        override fun smartTurnLoad(modelPath: String, nThreads: Int): Long {
            envAtSmartTurnLoad += envMap[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD]
            return if (smartTurnShouldFail) 0L else ++nextHandle
        }

        override fun smartTurnUnload(handle: Long) {
            smartTurnUnloadCount++
        }
    }

    private fun makeFakePackStatus(): InstalledAudioPacksStatus {
        val dir = tempFolder.newFolder("voice_ndguard_packs_${System.nanoTime()}")
        val asr = File(dir, "cohere_asr.q4aud").apply { writeBytes(ByteArray(16)) }
        val tts = File(dir, "supertonic3_q8.q4aud").apply { writeBytes(ByteArray(16)) }
        val st = File(dir, "smart_turn_v32_i8.q4st").apply { writeBytes(ByteArray(16)) }
        return InstalledAudioPacksStatus(
            asrPackFile = asr,
            ttsPackFile = tts,
            asrValid = true,
            ttsValid = true,
            asrModelKind = AudioModelKind.COHERE_ASR2,
            ttsModelKind = AudioModelKind.SUPERTONIC3_TTS,
            smartTurnModelFile = st,
            smartTurnValid = true,
        )
    }

    @Test
    fun voiceNpuOffloadAcquiresSingleOwnerLeaseWhenIdleAndReleasesOnClose() {
        val lease = NdGuardNpuLease()
        val env = LinkedHashMap<String, String>()
        val backend = RecordingAudioBackend(env)
        val packs = makeFakePackStatus()

        val orch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("m1"),
            scratchDir = tempFolder.newFolder("s1"),
            backend = backend,
            packInspector = { packs },
            npuLease = lease,
            envSetter = { k, v -> env[k] = v },
        )

        orch.setVoiceHexagonNpuOffloadEnabled(enabled = true, forceCpuFallback = false)
        assertTrue("Idle NPU should remain free until audio handle actually opens", lease.isIdle())

        var observedHandle = 0L
        orch.withTtsHandle { h ->
            observedHandle = h
            assertTrue("VOICE_NPU lease must be held while native audio handle is open", lease.isOwnedBy(NpuTenant.VOICE_NPU))
            assertTrue(orch.isVoiceNpuLeaseHeld())
        }
        assertTrue(observedHandle > 0L)
        assertEquals(listOf(VoiceNpuStatusResolver.ENV_ENABLED), backend.envAtOpen)

        // Closing audio session immediately releases VOICE_NPU lease & resets env to "0"
        orch.close()
        assertEquals(1, backend.closeCount)
        assertFalse(orch.isVoiceNpuLeaseHeld())
        assertTrue("VOICE_NPU lease must be released cleanly on close()", lease.isIdle())
        assertEquals(VoiceNpuStatusResolver.ENV_CPU_ONLY, env[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])
    }

    @Test
    fun voiceNpuOffloadForcesCpuZeroWhenEngineMirrorsLlmOrImageOwner() {
        val lease = NdGuardNpuLease()
        val env = LinkedHashMap<String, String>()
        val backend = RecordingAudioBackend(env)
        val packs = makeFakePackStatus()

        // :engine holds LLM_ENGINE via cross-process mirror
        lease.syncFromRemoteProcess(remoteOwner = NpuTenant.LLM_ENGINE, remoteEpoch = 1L)

        val orch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("m2"),
            scratchDir = tempFolder.newFolder("s2"),
            backend = backend,
            packInspector = { packs },
            npuLease = lease,
            envSetter = { k, v -> env[k] = v },
        )

        orch.setVoiceHexagonNpuOffloadEnabled(enabled = true, forceCpuFallback = false)
        assertEquals(VoiceNpuStatusResolver.ENV_CPU_ONLY, env[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])

        // Both nativeOpen (TTS/ASR) and nativeSmartTurnLoad MUST see HARMONY_VOICE_NPU_OFFLOAD="0"!
        orch.withTtsHandle { h -> assertTrue(h > 0L) }
        orch.withSmartTurnHandle { h -> assertTrue(h > 0L) }

        assertEquals(listOf(VoiceNpuStatusResolver.ENV_CPU_ONLY), backend.envAtOpen)
        assertEquals(listOf(VoiceNpuStatusResolver.ENV_CPU_ONLY), backend.envAtSmartTurnLoad)
        assertFalse("Must NOT hold VOICE_NPU while LLM_ENGINE owns HMX", orch.isVoiceNpuLeaseHeld())
        assertTrue("LLM_ENGINE ownership must stay intact", lease.isOwnedBy(NpuTenant.LLM_ENGINE))
        orch.close()
    }

    @Test
    fun voiceNpuPreemptedByEngineBroadcastForcesCpuEnvAndReleasesFailedOpen() {
        val lease = NdGuardNpuLease()
        val env = LinkedHashMap<String, String>()
        val packs = makeFakePackStatus()

        // 1. Live VOICE_NPU lease preempted when :engine starts LLM_ENGINE -> env immediately reset to "0"
        val backend = RecordingAudioBackend(env)
        val orch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("m3"),
            scratchDir = tempFolder.newFolder("s3"),
            backend = backend,
            packInspector = { packs },
            npuLease = lease,
            envSetter = { k, v -> env[k] = v },
        )
        orch.setVoiceHexagonNpuOffloadEnabled(enabled = true, forceCpuFallback = false)
        orch.withSmartTurnHandle { h ->
            assertTrue(h > 0L)
            assertTrue(lease.isOwnedBy(NpuTenant.VOICE_NPU))
        }
        assertEquals(listOf(VoiceNpuStatusResolver.ENV_ENABLED), backend.envAtSmartTurnLoad)

        // :engine acquires LLM_ENGINE -> preempts VOICE_NPU callback immediately -> env forced to "0"
        lease.syncFromRemoteProcess(remoteOwner = NpuTenant.LLM_ENGINE, remoteEpoch = 2L)
        assertFalse(orch.isVoiceNpuLeaseHeld())
        assertEquals(VoiceNpuStatusResolver.ENV_CPU_ONLY, env[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])
        orch.close()

        // 2. Failed nativeOpen releases VOICE_NPU immediately (0 leaked leases) & SEVERE thermal forces "0"
        lease.resetForTest()
        val failBackend = RecordingAudioBackend(env, openShouldFail = true)
        val failOrch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("m4"),
            scratchDir = tempFolder.newFolder("s4"),
            backend = failBackend,
            packInspector = { packs },
            npuLease = lease,
            envSetter = { k, v -> env[k] = v },
        )
        failOrch.setVoiceHexagonNpuOffloadEnabled(enabled = true, forceCpuFallback = false)
        failOrch.withTtsHandle { h -> assertEquals(0L, h) }
        assertTrue("Failed nativeOpen must release VOICE_NPU lease immediately", lease.isIdle())

        // Thermal SEVERE -> NDGuard HIGH_CONTENTION forces CPU "0"
        lease.onThermalStatusChanged(PowerManager.THERMAL_STATUS_SEVERE)
        val okBackend = RecordingAudioBackend(env)
        val thermOrch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("m5"),
            scratchDir = tempFolder.newFolder("s5"),
            backend = okBackend,
            packInspector = { packs },
            npuLease = lease,
            envSetter = { k, v -> env[k] = v },
        )
        thermOrch.setVoiceHexagonNpuOffloadEnabled(enabled = true, forceCpuFallback = false)
        thermOrch.withTtsHandle { h -> assertTrue(h > 0L) }
        assertEquals(listOf(VoiceNpuStatusResolver.ENV_CPU_ONLY), okBackend.envAtOpen)
        assertFalse(thermOrch.isVoiceNpuLeaseHeld())
        thermOrch.close()
    }
}
