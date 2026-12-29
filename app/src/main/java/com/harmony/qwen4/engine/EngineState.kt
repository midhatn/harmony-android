// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import androidx.compose.runtime.Immutable
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class ReleaseProof(
    val ownerEpoch: Long = 0L,
    val vtcmReleased: Boolean = false,
    val hmxReleased: Boolean = false,
    val vulkanDestroyed: Boolean = false,
    val dmaBufSlabsFreed: Boolean = false,
) {
    val isComplete: Boolean
        get() = ownerEpoch > 0L && vtcmReleased && hmxReleased && vulkanDestroyed && dmaBufSlabsFreed
}

@Immutable
data class AdaptiveSpecCounters(
    val downshifts: Long = 0L,
    val upshifts: Long = 0L,
    val treeOffSteps: Long = 0L,
    val finalK: Int = 0,
    val k0Steps: Long = 0L,
    val k0Sam: Long = 0L,
    val reprobes: Long = 0L,
    val confTrims: Long = 0L,
) {
    val hasAnyActivity: Boolean
        get() = downshifts > 0L ||
            upshifts > 0L ||
            treeOffSteps > 0L ||
            finalK > 0 ||
            k0Steps > 0L ||
            k0Sam > 0L ||
            reprobes > 0L ||
            confTrims > 0L

    fun formatDiagnostics(): String {
        if (!hasAnyActivity) return ""
        val parts = mutableListOf<String>()
        if (finalK > 0) parts += "final_k=$finalK"
        if (downshifts > 0L || upshifts > 0L) parts += "down=$downshifts · up=$upshifts"
        if (treeOffSteps > 0L) parts += "tree_off=$treeOffSteps"
        parts += "k0_steps=$k0Steps · k0_sam=$k0Sam · reprobes=$reprobes · conf_trims=$confTrims"
        return parts.joinToString(" · ")
    }

    companion object {
        private val ADAPTIVE_SPEC_LOG_PREFIX_RE = Regex("""\badaptive_spec\s*:\s*(.+)$""")
        private val KV_TOKEN_RE = Regex("""\b([a-zA-Z0-9_]+)=(-?\d+)\b""")

        private fun optNonNegLong(obj: JSONObject, vararg keys: String): Long {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    return obj.optLong(k, 0L).coerceAtLeast(0L)
                }
            }
            return 0L
        }

        private fun optNonNegInt(obj: JSONObject, vararg keys: String): Int {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    return obj.optInt(k, 0).coerceAtLeast(0)
                }
            }
            return 0
        }

        fun fromJsonObject(obj: JSONObject): AdaptiveSpecCounters {
            val nested = obj.optJSONObject("adaptive_spec")
            fun readLong(vararg keys: String): Long {
                if (nested != null) {
                    val v = optNonNegLong(nested, *keys)
                    if (v > 0L || keys.any { nested.has(it) && !nested.isNull(it) }) return v
                }
                return optNonNegLong(obj, *keys)
            }
            fun readInt(vararg keys: String): Int {
                if (nested != null) {
                    val v = optNonNegInt(nested, *keys)
                    if (v > 0 || keys.any { nested.has(it) && !nested.isNull(it) }) return v
                }
                return optNonNegInt(obj, *keys)
            }
            return AdaptiveSpecCounters(
                downshifts = readLong("adaptive_spec_downshifts", "downshifts"),
                upshifts = readLong("adaptive_spec_upshifts", "upshifts"),
                treeOffSteps = readLong("adaptive_spec_tree_off_steps", "tree_off_steps"),
                finalK = readInt("adaptive_spec_final_k", "final_k"),
                k0Steps = readLong("adaptive_spec_k0_steps", "k0_bypass_steps", "k0_steps"),
                k0Sam = readLong("adaptive_spec_k0_sam", "k0_sam_fb_steps", "k0_sam"),
                reprobes = readLong("adaptive_spec_reprobes", "k0_reprobes", "reprobes"),
                confTrims = readLong("adaptive_spec_conf_trims", "conf_cutoff_trims", "conf_trims"),
            )
        }

        /**
         * Parses native C `q4_adaptive_spec_format_summary()` diagnostics lines emitted by
         * Engine PR `#274`/`#280`:
         * `[q4-npu] adaptive_spec: downshifts=3 upshifts=1 tree_off_steps=14 final_k=4 k0_steps=12 k0_sam=5 reprobes=2 conf_trims=4`
         */
        fun parseLogLine(line: String): AdaptiveSpecCounters? {
            val match = ADAPTIVE_SPEC_LOG_PREFIX_RE.find(line) ?: return null
            val payload = match.groupValues[1]
            val kvs = HashMap<String, Long>()
            for (m in KV_TOKEN_RE.findAll(payload)) {
                val raw = m.groupValues[2].toLongOrNull() ?: continue
                kvs[m.groupValues[1].lowercase(Locale.ROOT)] = raw.coerceAtLeast(0L)
            }
            if (kvs.isEmpty()) return null
            val recognized = listOf(
                "downshifts", "upshifts", "tree_off_steps", "final_k",
                "k0_steps", "k0_bypass_steps", "k0_sam", "k0_sam_fb_steps",
                "reprobes", "k0_reprobes", "conf_trims", "conf_cutoff_trims",
            )
            if (recognized.none { it in kvs }) return null
            return AdaptiveSpecCounters(
                downshifts = kvs["downshifts"] ?: 0L,
                upshifts = kvs["upshifts"] ?: 0L,
                treeOffSteps = kvs["tree_off_steps"] ?: 0L,
                finalK = (kvs["final_k"] ?: 0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                k0Steps = kvs["k0_steps"] ?: kvs["k0_bypass_steps"] ?: 0L,
                k0Sam = kvs["k0_sam"] ?: kvs["k0_sam_fb_steps"] ?: 0L,
                reprobes = kvs["reprobes"] ?: kvs["k0_reprobes"] ?: 0L,
                confTrims = kvs["conf_trims"] ?: kvs["conf_cutoff_trims"] ?: 0L,
            )
        }
    }
}

/**
 * Native `:engine` PR `#320` `"kv_aead"` telemetry snapshot parsed from `/health` &
 * `HarmonyNative.nativeGetTelemetryJson()`.
 */
@Immutable
data class NativeKvAeadTelemetry(
    val enabled: Boolean = false,
    val active: Boolean = false,
    val shredded: Boolean = false,
    val sessionEpoch: Long = 0L,
    val shredEvents: Long = 0L,
    val lastShredNs: Long = 0L,
    val lastShredReason: String = "none",
    val hasLiveField: Boolean = false,
) {
    companion object {
        fun fromJsonObject(root: JSONObject): NativeKvAeadTelemetry {
            val obj = root.optJSONObject("kv_aead") ?: return NativeKvAeadTelemetry()
            return NativeKvAeadTelemetry(
                enabled = obj.optBoolean("enabled", false),
                active = obj.optBoolean("active", false),
                shredded = obj.optBoolean("shredded", false),
                sessionEpoch = obj.optLong("session_epoch", 0L).coerceAtLeast(0L),
                shredEvents = obj.optLong("shred_events", 0L).coerceAtLeast(0L),
                lastShredNs = obj.optLong("last_shred_ns", 0L).coerceAtLeast(0L),
                lastShredReason = obj.optString("last_shred_reason", "none").trim().take(32).ifEmpty { "none" },
                hasLiveField = true,
            )
        }
    }
}

/**
 * Native `:engine` PR `#320` `"hkv_policy"` telemetry snapshot parsed from `/health` &
 * `HarmonyNative.nativeGetTelemetryJson()`.
 */
@Immutable
data class NativeHkvPolicyTelemetry(
    val refreshInterval: Int = 0,
    val stagger: Boolean = false,
    val driftCosTau: Double = 0.0,
    val allowRi16: Boolean = false,
    val hasLiveField: Boolean = false,
) {
    companion object {
        fun fromJsonObject(root: JSONObject): NativeHkvPolicyTelemetry {
            val obj = root.optJSONObject("hkv_policy") ?: return NativeHkvPolicyTelemetry()
            return NativeHkvPolicyTelemetry(
                refreshInterval = obj.optInt("refresh_interval", 0).coerceAtLeast(0),
                stagger = obj.optBoolean("stagger", false),
                driftCosTau = obj.optDouble("drift_cos_tau", 0.0)
                    .takeIf { it.isFinite() && it >= 0.0 && it <= 1.0 } ?: 0.0,
                allowRi16 = obj.optBoolean("allow_ri16", false),
                hasLiveField = true,
            )
        }
    }
}

@Immutable
data class EngineTelemetry(
    val running: Boolean = false,
    val attachedExternal: Boolean = false,
    val backend: String = "stopped",
    val modelLoaded: Boolean = false,
    val modelProfile: String = "",
    val port: Int = 8080,
    val bindHost: String = "127.0.0.1",
    val memTotalMb: Double = 0.0,
    val memAvailMb: Double = 0.0,
    val swapTotalMb: Double = 0.0,
    val dmaBufMb: Double = 0.0,
    val vmRssMb: Double = 0.0,
    val activeRequests: Int = 0,
    val totalRequests: Long = 0,
    val lastWriteTps: Double = 0.0,
    val lastReadTps: Double = 0.0,
    val lastZeroMissTps: Double = 0.0,
    val adaptiveK4Cycles: Long = 0L,
    val adaptiveK6Cycles: Long = 0L,
    val adaptiveK8Cycles: Long = 0L,
    val emaPHat: Double = 0.0,
    val treeCycles: Long = 0L,
    val treeForkHits: Long = 0L,
    val treeMeanForks: Double = 0.0,
    val engramOdirect: Boolean = false,
    val dspAvailable: Boolean = false,
    val visionLoaded: Boolean = false,
    val busy: Boolean = false,
    val thermalStatus: Int = 0,
    val loadStage: String = "",
    val errorMsg: String = "",
    val ownerEpoch: Long = 0L,
    val leaseActive: Boolean = false,
    val releaseProof: ReleaseProof? = null,
    val flashAdapterKv: FlashAdapterKvTelemetry = FlashAdapterKvTelemetry(),
    val adaptiveSpec: AdaptiveSpecCounters = AdaptiveSpecCounters(),
    val fastRpcRttMs: Double = 0.0,
    val fastRpcP95Ms: Double = 0.0,
    val adpfActive: Boolean = false,
    val q4Perf: Q4PerfFastPathTelemetry = Q4PerfFastPathTelemetry(),
    val kvAead: NativeKvAeadTelemetry = NativeKvAeadTelemetry(),
    val hkvPolicy: NativeHkvPolicyTelemetry = NativeHkvPolicyTelemetry(),
) {
    val baseUrl: String
        get() = "http://127.0.0.1:$port/v1"

    val totalAdaptiveCycles: Long
        get() = (adaptiveK4Cycles.coerceAtLeast(0L) +
            adaptiveK6Cycles.coerceAtLeast(0L) +
            adaptiveK8Cycles.coerceAtLeast(0L))

    val hasAdaptiveStats: Boolean
        get() = totalAdaptiveCycles > 0L || adaptiveSpec.hasAnyActivity

    val hasTreeStats: Boolean
        get() = treeCycles > 0L

    fun formatAdaptiveCompact(): String {
        if (totalAdaptiveCycles <= 0L) return ""
        val pClamped = emaPHat.takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(0.0, 1.0) ?: 0.0
        return String.format(
            Locale.US,
            "K4/6/8 %d/%d/%d (p=%.2f)",
            adaptiveK4Cycles,
            adaptiveK6Cycles,
            adaptiveK8Cycles,
            pClamped,
        )
    }

    fun formatAdaptiveDiagnostics(): String {
        if (!hasAdaptiveStats) return "Inactive (fixed K)"
        val parts = mutableListOf<String>()
        if (totalAdaptiveCycles > 0L) {
            val pClamped = emaPHat.takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(0.0, 1.0) ?: 0.0
            parts += String.format(
                Locale.US,
                "K4=%d · K6=%d · K8=%d · ema_p_hat=%.3f",
                adaptiveK4Cycles,
                adaptiveK6Cycles,
                adaptiveK8Cycles,
                pClamped,
            )
        }
        val specSummary = adaptiveSpec.formatDiagnostics()
        if (specSummary.isNotEmpty()) {
            parts += specSummary
        }
        return parts.joinToString(" · ")
    }

    fun formatTreeCompact(): String {
        if (!hasTreeStats) return ""
        val fClamped = treeMeanForks.takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(0.0, 2.0) ?: 0.0
        return String.format(
            Locale.US,
            "Tree %d/%d (%.2ff)",
            treeForkHits,
            treeCycles,
            fClamped,
        )
    }

    fun formatTreeDiagnostics(): String {
        if (!hasTreeStats) return "Inactive (linear)"
        val fClamped = treeMeanForks.takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(0.0, 2.0) ?: 0.0
        return String.format(
            Locale.US,
            "cycles=%d · fork_hits=%d · mean_forks=%.2f",
            treeCycles,
            treeForkHits,
            fClamped,
        )
    }

    fun formatSpecTelemetryCompact(): String {
        return listOf(formatAdaptiveCompact(), formatTreeCompact())
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
    }

    companion object {
        fun fromJson(json: String, fallbackPort: Int = 8080, fallbackHost: String = "127.0.0.1"): EngineTelemetry {
            return try {
                fromJsonObject(JSONObject(json), fallbackPort = fallbackPort, fallbackHost = fallbackHost)
            } catch (_: Throwable) {
                EngineTelemetry(port = fallbackPort, bindHost = fallbackHost, errorMsg = "Malformed telemetry JSON")
            }
        }

        fun fromJsonObject(
            obj: JSONObject,
            fallbackPort: Int = 8080,
            fallbackHost: String = "127.0.0.1",
        ): EngineTelemetry {
            return try {
                val statusOk = obj.optString("status", "") == "ok"
                val running = obj.optBoolean("running", statusOk)
                val backend = obj.optString("backend", if (running) "cpu-ref" else "stopped")
                val modelName = obj.optString("model_profile", "").ifBlank { obj.optString("model", "") }
                val rawPort = obj.optInt("port", fallbackPort)
                val resolvedPort = if (rawPort > 0) rawPort else fallbackPort
                val resolvedHost = obj.optString("bind_host", "").ifBlank { fallbackHost }
                val busy = obj.optBoolean("busy", obj.optInt("active_requests", 0) > 0)
                val fastRpcRtt = obj.optDouble("fastrpc_rtt_ms", obj.optDouble("dsp_roundtrip_ms", 0.0))
                    .takeIf { it.isFinite() && it > 0.0 && it <= FastRpcRttTracker.MAX_VALID_RTT_MS } ?: 0.0
                if (fastRpcRtt > 0.0) {
                    FastRpcRttTracker.shared.recordSample(fastRpcRtt)
                }
                val fastRpcP95 = obj.optDouble("fastrpc_p95_ms", 0.0)
                    .takeIf { it.isFinite() && it > 0.0 && it <= FastRpcRttTracker.MAX_VALID_RTT_MS } ?: 0.0
                EngineTelemetry(
                    running = running,
                    attachedExternal = obj.optBoolean("attached_external", false),
                    backend = backend,
                    modelLoaded = obj.optBoolean("model_loaded", running && modelName.isNotBlank()),
                    modelProfile = modelName,
                    port = resolvedPort,
                    bindHost = resolvedHost,
                    memTotalMb = obj.optDouble("mem_total_mb", 0.0),
                    memAvailMb = obj.optDouble("mem_avail_mb", 0.0),
                    swapTotalMb = obj.optDouble("swap_total_mb", 0.0),
                    dmaBufMb = obj.optDouble("dma_buf_mb", 0.0),
                    vmRssMb = obj.optDouble("vm_rss_mb", 0.0),
                    activeRequests = obj.optInt("active_requests", if (busy) 1 else 0),
                    totalRequests = obj.optLong("total_requests", 0L),
                    lastWriteTps = obj.optDouble("last_write_tps", obj.optDouble("write_tok_s", 0.0)),
                    lastReadTps = obj.optDouble("last_read_tps", obj.optDouble("read_tok_s", 0.0)),
                    lastZeroMissTps = obj.optDouble("last_zero_miss_tps", obj.optDouble("zero_miss_tok_s", 0.0)),
                    adaptiveK4Cycles = obj.optLong("adaptive_k4_cycles", 0L).coerceAtLeast(0L),
                    adaptiveK6Cycles = obj.optLong("adaptive_k6_cycles", 0L).coerceAtLeast(0L),
                    adaptiveK8Cycles = obj.optLong("adaptive_k8_cycles", 0L).coerceAtLeast(0L),
                    emaPHat = obj.optDouble("ema_p_hat", 0.0)
                        .takeIf { !it.isNaN() && !it.isInfinite() }
                        ?.coerceIn(0.0, 1.0) ?: 0.0,
                    treeCycles = obj.optLong("tree_cycles", 0L).coerceAtLeast(0L),
                    treeForkHits = obj.optLong("tree_fork_hits", 0L).coerceAtLeast(0L),
                    treeMeanForks = obj.optDouble("tree_mean_forks", 0.0)
                        .takeIf { !it.isNaN() && !it.isInfinite() }
                        ?.coerceIn(0.0, 2.0) ?: 0.0,
                    engramOdirect = obj.optBoolean("engram_odirect", obj.optBoolean("engram_o_direct", false)),
                    dspAvailable = obj.optBoolean(
                        "dsp_available",
                        backend.contains("dsp", ignoreCase = true) || backend.contains("hexagon", ignoreCase = true),
                    ),
                    visionLoaded = obj.optBoolean("vision", false),
                    busy = busy,
                    thermalStatus = obj.optInt("thermal_status", 0),
                    loadStage = obj.optString("load_stage", ""),
                    errorMsg = obj.optString("error_msg", ""),
                    ownerEpoch = obj.optLong("owner_epoch", 0L).coerceAtLeast(0L),
                    leaseActive = obj.optBoolean("lease_active", false),
                    releaseProof = obj.optJSONObject("release_proof")?.let { rp ->
                        ReleaseProof(
                            ownerEpoch = rp.optLong("owner_epoch", 0L).coerceAtLeast(0L),
                            vtcmReleased = rp.optBoolean("vtcm_released", false),
                            hmxReleased = rp.optBoolean("hmx_released", false),
                            vulkanDestroyed = rp.optBoolean("vulkan_destroyed", false),
                            dmaBufSlabsFreed = rp.optBoolean("dmabuf_slabs_freed", false),
                        )
                    },
                    flashAdapterKv = FlashAdapterKvTelemetry.fromJsonObject(obj),
                    adaptiveSpec = AdaptiveSpecCounters.fromJsonObject(obj),
                    fastRpcRttMs = fastRpcRtt,
                    fastRpcP95Ms = fastRpcP95,
                    adpfActive = obj.optBoolean("adpf_active", false),
                    q4Perf = Q4PerfFastPathTelemetry.fromJsonObject(obj),
                    kvAead = NativeKvAeadTelemetry.fromJsonObject(obj),
                    hkvPolicy = NativeHkvPolicyTelemetry.fromJsonObject(obj),
                )
            } catch (_: Throwable) {
                EngineTelemetry(port = fallbackPort, bindHost = fallbackHost, errorMsg = "Malformed telemetry JSON")
            }
        }
    }
}

@Immutable
data class DeviceProbe(
    val hasCdsprpc: Boolean = false,
    val hasI8mm: Boolean = false,
    val memTotalMb: Long = 0L,
    val memAvailMb: Long = 0L,
    val swapTotalMb: Long = 0L,
    val pageSize: Long = 4096L,
    val errorMsg: String = "",
) {
    companion object {
        fun fromJson(json: String): DeviceProbe {
            return try {
                val obj = JSONObject(json)
                DeviceProbe(
                    hasCdsprpc = obj.optBoolean("has_cdsprpc", false),
                    hasI8mm = obj.optBoolean("has_i8mm", false),
                    memTotalMb = obj.optDouble("mem_total_mb", 0.0).toLong(),
                    memAvailMb = obj.optDouble("mem_avail_mb", 0.0).toLong(),
                    swapTotalMb = obj.optDouble("swap_total_mb", 0.0).toLong(),
                    pageSize = obj.optLong("page_size", 4096L),
                    errorMsg = obj.optString("error_msg", ""),
                )
            } catch (_: Throwable) {
                DeviceProbe(errorMsg = "Malformed probe JSON")
            }
        }
    }
}

/**
 * Result of isolated `:engine` live FastRPC Unsigned PD + Q4_OP_PING + 64 KiB dma40 probe (<1 s).
 */
@Immutable
data class FastRpcProbeResult(
    val ok: Boolean = false,
    val stage: String = "untested",
    val rc: Int = 0,
    val rcHex: String = "0x0",
    val reason: String = "",
    val hasCdsprpc: Boolean = false,
    val dspDevicePresent: Boolean = false,
    val dspSkelFound: Boolean = false,
    val unsignedPdOk: Boolean = false,
    val pingOk: Boolean = false,
    val vtcmMb: Double = 0.0,
    val dma40Ok: Boolean = false,
    val memTotalMb: Long = 0L,
    val memAvailMb: Long = 0L,
    val swapTotalMb: Long = 0L,
    val pingRttMs: Double = 0.0,
) {
    val humanDiagnosis: String
        get() = explainAeeError(rcHex, reason, ok, stage, vtcmMb, dma40Ok)

    companion object {
        fun fromJson(json: String): FastRpcProbeResult {
            return try {
                val o = JSONObject(json)
                val pingRtt = o.optDouble("ping_rtt_ms", o.optDouble("rtt_ms", 0.0))
                    .takeIf { it.isFinite() && it > 0.0 && it <= FastRpcRttTracker.MAX_VALID_RTT_MS } ?: 0.0
                if (pingRtt > 0.0) {
                    FastRpcRttTracker.shared.recordSample(pingRtt)
                }
                FastRpcProbeResult(
                    ok = o.optBoolean("ok", false),
                    stage = o.optString("stage", "unknown"),
                    rc = o.optInt("rc", 0),
                    rcHex = o.optString("rc_hex", "0x0"),
                    reason = o.optString("reason", ""),
                    hasCdsprpc = o.optBoolean("has_cdsprpc", false),
                    dspDevicePresent = o.optBoolean("dsp_device_present", false),
                    dspSkelFound = o.optBoolean("dsp_skel_found", false),
                    unsignedPdOk = o.optBoolean("unsigned_pd_ok", false),
                    pingOk = o.optBoolean("ping_ok", false),
                    vtcmMb = o.optDouble("vtcm_mb", 0.0),
                    dma40Ok = o.optBoolean("dma40_ok", false),
                    memTotalMb = o.optDouble("mem_total_mb", 0.0).toLong(),
                    memAvailMb = o.optDouble("mem_avail_mb", 0.0).toLong(),
                    swapTotalMb = o.optDouble("swap_total_mb", 0.0).toLong(),
                    pingRttMs = pingRtt,
                )
            } catch (_: Throwable) {
                FastRpcProbeResult(ok = false, stage = "parse_error", reason = "Malformed FastRPC probe JSON")
            }
        }

        fun explainAeeError(
            rcHex: String,
            rawReason: String,
            ok: Boolean,
            stage: String,
            vtcmMb: Double = 0.0,
            dma40Ok: Boolean = false,
        ): String {
            if (ok) {
                val vtcm = if (vtcmMb > 0.0) String.format(" • %.1f MiB VTCM", vtcmMb) else ""
                val dma = if (dma40Ok) " • dma40 OK" else ""
                return "Hexagon NPU Unsigned PD verified$vtcm$dma"
            }
            val code = rcHex.lowercase().trim()
            val mapped = when (code) {
                "0x80000414" -> "AEE_EUNSUPPORTED (0x80000414): This OEM/SoC firmware does not expose Unsigned PD FastRPC; Harmony will use ARM64 CPU fallback."
                "0x80000415" -> "AEE_EPRIVLEVEL (0x80000415): OEM firmware restricted DSP privilege level for apps; Harmony will use ARM64 CPU fallback."
                "0x80000481" -> "AEE_EUNSIGNEDMOD (0x80000481): Unsigned Hexagon DSP module blocked by OEM policy; ARM64 CPU fallback active."
                "0x80000600" -> "AEE_ERPC (0x80000600): FastRPC transport error opening CDSP session; ARM64 CPU fallback active."
                "0x8000040d" -> "AEE_EBADSTATE (0x8000040D): Hexagon CDSP session reset or bad state; retry or use ARM64 CPU fallback."
                "0x80000406" -> "AEE_ENOSUCHMOD (0x80000406): Matching Hexagon DSP skeleton not found for this SoC."
                else -> null
            }
            return mapped ?: rawReason.ifBlank { "NPU probe stopped at stage '$stage' ($rcHex); ARM64 CPU fallback active." }
        }
    }
}

data class PhysicalMemInfo(
    val memTotalMb: Long,
    val memAvailMb: Long,
    val swapTotalMb: Long,
    val swapFreeMb: Long = -1L,
)

data class MemoryPreflightResult(
    val allowed: Boolean,
    val memTotalMb: Long,
    val memAvailMb: Long,
    val swapTotalMb: Long,
    val estimatedNeedMb: Long,
    val recommendedRamBudgetMb: Int,
    val reason: String,
)

data class LmkdExitEvent(
    val processName: String,
    val reason: Int,
    val status: Int,
    val timestampMs: Long,
    val stateSummary: String,
    val description: String = "",
    val pssKb: Long = 0L,
    val rssKb: Long = 0L,
)

/**
 * Pure bounded auto-rebind state machine for unexpected `:engine` process death while `:app`
 * is active (`[P1-4]`). Caps retries inside a rolling window so persistent startup errors never
 * spin-loop the device.
 */
class EngineRebindPolicy(
    private val maxAttemptsInWindow: Int = MAX_AUTO_REBIND_ATTEMPTS,
    private val windowMs: Long = REBIND_WINDOW_MS,
    private val coalesceWindowMs: Long = DEATH_COALESCE_WINDOW_MS,
) {
    private val attemptTimestamps = ArrayDeque<Long>()
    private var rebindInFlight: Boolean = false
    private var lastRebindDeathMs: Long = Long.MIN_VALUE

    data class Decision(
        val shouldRebind: Boolean,
        val attemptNumber: Int,
        val backoffMs: Long,
    )

    enum class RecoveryOutcome {
        /** Caller won the single-flight slot and must schedule bounded auto-rebind after [RecoveryAction.backoffMs]. */
        START_REBIND,
        /** Concurrent callback (`binder_death` / `service_disconnected` / `binding_died` / `telemetry_drop`) for the same crash. */
        COALESCED_IN_FLIGHT,
        /** Rebind is disallowed (backgrounded / no trunk) or rolling retry budget is genuinely exhausted. */
        EXHAUSTED_OR_DISALLOWED,
    }

    data class RecoveryAction(
        val outcome: RecoveryOutcome,
        val attemptNumber: Int,
        val backoffMs: Long,
    )

    val isRebindInFlight: Boolean
        @Synchronized get() = rebindInFlight

    val recordedAttemptsCount: Int
        @Synchronized get() = attemptTimestamps.size

    @Synchronized
    fun evaluateUnexpectedDeath(nowMs: Long): Decision {
        while (attemptTimestamps.isNotEmpty() && (nowMs - attemptTimestamps.first()) > windowMs) {
            attemptTimestamps.removeFirst()
        }
        if (attemptTimestamps.size >= maxAttemptsInWindow) {
            return Decision(shouldRebind = false, attemptNumber = attemptTimestamps.size, backoffMs = 0L)
        }
        attemptTimestamps.addLast(nowMs)
        val attempt = attemptTimestamps.size
        val backoff = (1_000L shl (attempt - 1).coerceAtMost(3)).coerceAtMost(5_000L)
        return Decision(shouldRebind = true, attemptNumber = attempt, backoffMs = backoff)
    }

    /**
     * Atomically deduplicates multi-callback death storms (`IBinder.DeathRecipient`,
     * `onServiceDisconnected`, `onBindingDied`, `telemetry_drop`) BEFORE consuming rolling budget
     * or updating the status banner (`[P1-4]` / Round-2 `[P1-B]`).
     */
    @Synchronized
    fun tryBeginCrashRecovery(nowMs: Long, canRebind: Boolean): RecoveryAction {
        val withinCoalesceBurst = lastRebindDeathMs != Long.MIN_VALUE &&
            (nowMs - lastRebindDeathMs) in 0L..coalesceWindowMs
        if (rebindInFlight || withinCoalesceBurst) {
            return RecoveryAction(
                outcome = RecoveryOutcome.COALESCED_IN_FLIGHT,
                attemptNumber = attemptTimestamps.size,
                backoffMs = 0L,
            )
        }
        if (!canRebind) {
            return RecoveryAction(
                outcome = RecoveryOutcome.EXHAUSTED_OR_DISALLOWED,
                attemptNumber = attemptTimestamps.size,
                backoffMs = 0L,
            )
        }
        val decision = evaluateUnexpectedDeath(nowMs)
        if (!decision.shouldRebind) {
            return RecoveryAction(
                outcome = RecoveryOutcome.EXHAUSTED_OR_DISALLOWED,
                attemptNumber = decision.attemptNumber,
                backoffMs = 0L,
            )
        }
        rebindInFlight = true
        lastRebindDeathMs = nowMs
        return RecoveryAction(
            outcome = RecoveryOutcome.START_REBIND,
            attemptNumber = decision.attemptNumber,
            backoffMs = decision.backoffMs,
        )
    }

    @Synchronized
    fun onRebindLaunchFinished() {
        rebindInFlight = false
    }

    /**
     * Clears the single-crash burst coalesce marker once a new `:engine` binder connects, while
     * keeping the rolling attempt window intact until `health.modelLoaded` confirms healthy recovery.
     */
    @Synchronized
    fun onEngineReconnected() {
        rebindInFlight = false
        lastRebindDeathMs = Long.MIN_VALUE
    }

    @Synchronized
    fun reset() {
        attemptTimestamps.clear()
        rebindInFlight = false
        lastRebindDeathMs = Long.MIN_VALUE
    }

    companion object {
        const val MAX_AUTO_REBIND_ATTEMPTS = 2
        const val REBIND_WINDOW_MS = 60_000L
        const val DEATH_COALESCE_WINDOW_MS = 3_000L
    }
}

data class SelfHealDecision(
    val detectedCrash: Boolean,
    val latestTimestampMs: Long,
    val newRamBudgetMb: Int,
    val recommendCpuFallback: Boolean,
    val userBanner: String,
)

object MemoryGuard {
    private const val MIN_OS_HEADROOM_MB = 1536L
    private const val MIN_16GB_OS_HEADROOM_MB = 1280L
    private const val SIXTEEN_GB_HEADROOM_RAMP_START_AVAIL_MB = 8000L
    private const val SIXTEEN_GB_HEADROOM_RAMP_END_AVAIL_MB = 8500L
    private const val MIN_8GB_OS_HEADROOM_MB = 640L
    private const val MIN_PHYSICAL_RAM_FOR_35B_MB = 9728L // 9.5 GiB physical DRAM floor (legacy 12 GB+ mode)
    private const val MIN_PHYSICAL_RAM_FOR_8GB_ELASTIC_MB = DeviceMemoryTierPolicy.EIGHT_GB_MIN_TOTAL_RAM_MB // 6.0 GiB (all real 8 GB phones)
    private const val EIGHT_GB_DMA40_CAP_MB = DeviceMemoryTierPolicy.EIGHT_GB_DMA40_CAP_MB // <= 3.0 GiB elastic cap on 8 GB phones
    private const val EIGHT_GB_MIN_WORKING_SET_MB = 1536L
    private const val TWELVE_GB_UPPER_MB = 13312L         // <= 13 GiB physical -> 12 GB phone tier
    private const val TWELVE_GB_DMA40_CAP_MB = 6656L      // <= 6.5 GiB reclaim-exempt cap on 12 GB phones
    const val MIN_SELF_HEAL_BUDGET_MB = 3072
    const val MIN_SELF_HEAL_BUDGET_8GB_MB = 1536
    const val SELF_HEAL_STEP_DOWN_MB = 1024

    /**
     * Computes OS headroom aligned with merged Engine PR `#269` (`q4_compute_safe_ram_budget`):
     * - 8 GB elastic tier (`6,144..9,999 MiB` physical DRAM): `640 MiB` (paired with `<= 3.0 GiB` elastic cap).
     * - 12 GB tier (`10,000..13,312 MiB` physical DRAM) & unknown `memTotalMb <= 0`: conservative `1,536 MiB`.
     * - 16 GB+ tier (`> 13,312 MiB` physical DRAM):
     *   - `memAvailMb >= 8,500 MiB` -> `1,280 MiB` (`+256 MiB` extra MoE cache RAM while keeping OS safe).
     *   - `8,000 < memAvailMb < 8,500 MiB` -> smooth monotonic linear ramp `1,536 -> 1,280 MiB` (zero cliff).
     *   - `memAvailMb <= 8,000 MiB` -> conservative `1,536 MiB`.
     */
    fun computeOsHeadroomMb(
        memTotalMb: Long,
        memAvailMb: Long,
        allow8GbElasticMode: Boolean = true,
    ): Long {
        val is8GbElasticTier = allow8GbElasticMode &&
            memTotalMb in MIN_PHYSICAL_RAM_FOR_8GB_ELASTIC_MB until DeviceMemoryTierPolicy.TWELVE_GB_MIN_TOTAL_RAM_MB
        if (is8GbElasticTier) return MIN_8GB_OS_HEADROOM_MB
        val is16GbPlus = memTotalMb > TWELVE_GB_UPPER_MB
        if (!is16GbPlus) return MIN_OS_HEADROOM_MB
        return when {
            memAvailMb >= SIXTEEN_GB_HEADROOM_RAMP_END_AVAIL_MB -> MIN_16GB_OS_HEADROOM_MB
            memAvailMb > SIXTEEN_GB_HEADROOM_RAMP_START_AVAIL_MB -> {
                val span = SIXTEEN_GB_HEADROOM_RAMP_END_AVAIL_MB - SIXTEEN_GB_HEADROOM_RAMP_START_AVAIL_MB
                val delta = memAvailMb - SIXTEEN_GB_HEADROOM_RAMP_START_AVAIL_MB
                val reduction = ((MIN_OS_HEADROOM_MB - MIN_16GB_OS_HEADROOM_MB) * delta) / span
                (MIN_OS_HEADROOM_MB - reduction).coerceIn(MIN_16GB_OS_HEADROOM_MB, MIN_OS_HEADROOM_MB)
            }
            else -> MIN_OS_HEADROOM_MB
        }
    }

    /**
     * Parses Linux `/proc/meminfo` text to extract true physical `MemTotal`, `MemAvailable`,
     * `SwapTotal`, and `SwapFree` (explicitly isolating OEM virtual RAM / ZRAM exhaustion).
     */
    fun parseProcMemInfo(raw: String): PhysicalMemInfo {
        var totalKb = 0L
        var availKb = 0L
        var swapTotalKb = 0L
        var swapFreeKb = -1L
        for (line in raw.lineSequence()) {
            when {
                line.startsWith("MemTotal:") -> totalKb = extractKb(line)
                line.startsWith("MemAvailable:") -> availKb = extractKb(line)
                line.startsWith("SwapTotal:") -> swapTotalKb = extractKb(line)
                line.startsWith("SwapFree:") -> swapFreeKb = extractKb(line)
            }
        }
        return PhysicalMemInfo(
            memTotalMb = totalKb / 1024L,
            memAvailMb = availKb / 1024L,
            swapTotalMb = swapTotalKb / 1024L,
            swapFreeMb = if (swapFreeKb >= 0L) swapFreeKb / 1024L else -1L,
        )
    }

    private fun extractKb(line: String): Long {
        return line.substringAfter(":").trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0L
    }

    /**
     * Evaluates whether loading a model trunk is safe strictly against **physical `MemTotal`**
     * and kernel `MemAvailable` — ignoring OEM virtual RAM (`SwapTotal`) which cannot back
     * reclaim-exempt `dma40` / `rpcmem` buffers.
     *
     * When [allow8GbElasticMode] is `true` (used by `HarmonyEngineService` for automatic 8 GB
     * elastic chunk-paged execution), real 8 GB phones (`6,144..9,999 MiB` physical DRAM, matching
     * [DeviceMemoryTierPolicy.classifyRamTier]) run automatically under a strict `<= 3.0 GiB`
     * elastic budget cap, while `< 6.0 GiB` phones remain hard-blocked even with OEM RAM Plus swap.
     */
    fun evaluatePreflight(
        memAvailMb: Long,
        modelBytes: Long,
        requestedBudgetMb: Int = 0,
        memTotalMb: Long = 0L,
        swapTotalMb: Long = 0L,
        allow8GbElasticMode: Boolean = false,
    ): MemoryPreflightResult {
        if (memAvailMb <= 0L) {
            return MemoryPreflightResult(
                allowed = false,
                memTotalMb = memTotalMb,
                memAvailMb = memAvailMb,
                swapTotalMb = swapTotalMb,
                estimatedNeedMb = 4096L,
                recommendedRamBudgetMb = 0,
                reason = "Unable to read available RAM; aborting load safely.",
            )
        }
        val modelMb = (modelBytes + (1024L * 1024L - 1L)) / (1024L * 1024L)
        val isLarge35B = modelMb >= 4096L
        val minPhysicalMb = if (allow8GbElasticMode) {
            MIN_PHYSICAL_RAM_FOR_8GB_ELASTIC_MB
        } else {
            MIN_PHYSICAL_RAM_FOR_35B_MB
        }

        // Strict physical MemTotal guard (ignores OEM RAM Plus swap!)
        if (isLarge35B && memTotalMb in 1L until minPhysicalMb) {
            val swapNote = if (swapTotalMb >= 2048L) {
                " (OEM Virtual RAM/Swap ${swapTotalMb / 1024} GB cannot back NPU DMA buffers.)"
            } else {
                ""
            }
            val requiredLabel = if (allow8GbElasticMode) ">= 6.0 GiB (8 GB device)" else ">= 9.5 GiB"
            return MemoryPreflightResult(
                allowed = false,
                memTotalMb = memTotalMb,
                memAvailMb = memAvailMb,
                swapTotalMb = swapTotalMb,
                estimatedNeedMb = minPhysicalMb,
                recommendedRamBudgetMb = 0,
                reason = "Physical RAM too low (${String.format("%.1f", memTotalMb / 1024.0)} GiB DRAM; $requiredLabel required for Qwen4-35B).$swapNote Use Preview Demo or Custom HTTPS Endpoint mode.",
            )
        }

        val is8GbElasticTier = allow8GbElasticMode &&
            memTotalMb in MIN_PHYSICAL_RAM_FOR_8GB_ELASTIC_MB until DeviceMemoryTierPolicy.TWELVE_GB_MIN_TOTAL_RAM_MB
        val osHeadroomMb = computeOsHeadroomMb(
            memTotalMb = memTotalMb,
            memAvailMb = memAvailMb,
            allow8GbElasticMode = allow8GbElasticMode,
        )
        val minWorkingSetMb = when {
            is8GbElasticTier -> EIGHT_GB_MIN_WORKING_SET_MB
            isLarge35B -> 2560L
            else -> maxOf(512L, modelMb / 2L)
        }
        val safeAvailBudgetMb = (memAvailMb - osHeadroomMb).coerceAtLeast(0L)

        // Cap 8 GB phones (< 10,000 MiB) at <= 3.0 GiB elastic budget; 12 GB phones at <= 6.5 GiB; unlock full budget on 16 GB+
        val physicalTierCapMb = when {
            is8GbElasticTier -> EIGHT_GB_DMA40_CAP_MB
            memTotalMb in DeviceMemoryTierPolicy.TWELVE_GB_MIN_TOTAL_RAM_MB..TWELVE_GB_UPPER_MB -> TWELVE_GB_DMA40_CAP_MB
            !allow8GbElasticMode && memTotalMb in MIN_PHYSICAL_RAM_FOR_35B_MB until DeviceMemoryTierPolicy.TWELVE_GB_MIN_TOTAL_RAM_MB -> TWELVE_GB_DMA40_CAP_MB
            else -> Long.MAX_VALUE
        }
        val effectiveCapMb = minOf(safeAvailBudgetMb, physicalTierCapMb)
        val targetBudgetMb = if (requestedBudgetMb > 0) {
            minOf(requestedBudgetMb.toLong(), effectiveCapMb)
        } else {
            minOf(modelMb + 1024L, effectiveCapMb)
        }

        if (effectiveCapMb < minWorkingSetMb) {
            return MemoryPreflightResult(
                allowed = false,
                memTotalMb = memTotalMb,
                memAvailMb = memAvailMb,
                swapTotalMb = swapTotalMb,
                estimatedNeedMb = minWorkingSetMb + osHeadroomMb,
                recommendedRamBudgetMb = 0,
                reason = "Insufficient MemAvailable (${memAvailMb} MiB). Need at least " +
                    "${minWorkingSetMb + osHeadroomMb} MiB to load safely without OS OOM.",
            )
        }

        val tierTag = when (physicalTierCapMb) {
            EIGHT_GB_DMA40_CAP_MB -> " [8 GB elastic tier cap <= 3.0 GiB]"
            TWELVE_GB_DMA40_CAP_MB -> " [12 GB tier cap <= 6.5 GiB]"
            else -> ""
        }
        return MemoryPreflightResult(
            allowed = true,
            memTotalMb = memTotalMb,
            memAvailMb = memAvailMb,
            swapTotalMb = swapTotalMb,
            estimatedNeedMb = minWorkingSetMb + osHeadroomMb,
            recommendedRamBudgetMb = targetBudgetMb.toInt().coerceAtLeast(1024),
            reason = "OK (${memAvailMb} MiB free, budget ${targetBudgetMb} MiB$tierTag)",
        )
    }

    /**
     * Pure deterministic evaluator for `ApplicationExitInfo` `:engine` crashes:
     * steps down `ramBudgetMb` by `-1024 MiB` on `REASON_LOW_MEMORY` / `SIGKILL` (down to
     * [MIN_SELF_HEAL_BUDGET_8GB_MB] on `TIER_8GB`/`SUB_8GB` or [MIN_SELF_HEAL_BUDGET_MB] on
     * `>= 12 GB`, never increasing an already-lower budget), and caches CPU fallback if a native
     * driver fault occurred during `phase=PROBE`.
     */
    fun evaluateEngineExitHistory(
        exits: List<LmkdExitEvent>,
        lastHandledTs: Long,
        currentBudgetMb: Int,
        defaultStartingBudgetMb: Int = 8192,
        memTotalMb: Long = 0L,
    ): SelfHealDecision {
        val relevant = exits
            .filter { it.processName.endsWith(":engine") && it.timestampMs > lastHandledTs }
            .maxByOrNull { it.timestampMs }
            ?: return SelfHealDecision(false, lastHandledTs, currentBudgetMb, false, "")

        // [P1-4] Only confirmed OS low-memory kills (REASON_LOW_MEMORY, or REASON_SIGNALED with
        // explicit OS lmkd/oom description) should slash the user's RAM budget. Generic SIGKILL
        // (REASON_SIGNALED status=9 with unknown/empty description) must NOT falsely downgrade RAM.
        val descLower = relevant.description.lowercase()
        val signaledWithExplicitLmkProof = relevant.reason == ApplicationExitInfo.REASON_SIGNALED &&
            relevant.status == 9 &&
            (descLower.contains("lmk") || descLower.contains("low memory") || descLower.contains("oom"))
        val isLmkd = relevant.reason == ApplicationExitInfo.REASON_LOW_MEMORY || signaledWithExplicitLmkProof
        val isNativeCrash = relevant.reason == ApplicationExitInfo.REASON_CRASH_NATIVE

        if (isNativeCrash && relevant.stateSummary.contains("phase=PROBE", ignoreCase = true)) {
            return SelfHealDecision(
                detectedCrash = true,
                latestTimestampMs = relevant.timestampMs,
                newRamBudgetMb = currentBudgetMb,
                recommendCpuFallback = true,
                userBanner = "Self-healed: Vendor NPU driver faulted during probe; cached ARM64 CPU fallback cleanly.",
            )
        }

        if (isLmkd || isNativeCrash) {
            val tier = DeviceMemoryTierPolicy.classifyRamTier(memTotalMb)
            val is8GbOrBelow = tier == DeviceRamTier.TIER_8GB || tier == DeviceRamTier.SUB_8GB
            val minBudgetMb = if (is8GbOrBelow) MIN_SELF_HEAL_BUDGET_8GB_MB else MIN_SELF_HEAL_BUDGET_MB
            val effectiveDefaultStartMb = if (is8GbOrBelow) {
                minOf(defaultStartingBudgetMb, EIGHT_GB_DMA40_CAP_MB.toInt())
            } else {
                defaultStartingBudgetMb
            }
            val baseBudget = if (currentBudgetMb > 0) currentBudgetMb else effectiveDefaultStartMb
            val stepped = minOf(baseBudget, (baseBudget - SELF_HEAL_STEP_DOWN_MB).coerceAtLeast(minBudgetMb))
            val cause = if (isLmkd) "Android lmkd low-memory kill" else "native engine termination"
            return SelfHealDecision(
                detectedCrash = true,
                latestTimestampMs = relevant.timestampMs,
                newRamBudgetMb = stepped,
                recommendCpuFallback = false,
                userBanner = "Self-healed after previous $cause: lowered RAM budget to ${stepped} MiB for stability.",
            )
        }

        return SelfHealDecision(false, relevant.timestampMs, currentBudgetMb, false, "")
    }

    fun inspectHistoricalEngineExits(context: Context): List<LmkdExitEvent> {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
            val list = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            list.map { info ->
                val summary = info.processStateSummary?.toString(Charsets.UTF_8).orEmpty()
                LmkdExitEvent(
                    processName = info.processName.orEmpty(),
                    reason = info.reason,
                    status = info.status,
                    timestampMs = info.timestamp,
                    stateSummary = summary,
                    description = info.description.orEmpty(),
                    pssKb = info.pss,
                    rssKb = info.rss,
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun readPhysicalMemInfo(context: Context): PhysicalMemInfo {
        try {
            val file = File("/proc/meminfo")
            if (file.canRead()) {
                val parsed = parseProcMemInfo(file.readText())
                if (parsed.memAvailMb > 0L || parsed.memTotalMb > 0L) {
                    return parsed
                }
            }
        } catch (_: Throwable) {
            // Fall back to ActivityManager
        }
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            PhysicalMemInfo(
                memTotalMb = mi.totalMem / (1024L * 1024L),
                memAvailMb = mi.availMem / (1024L * 1024L),
                swapTotalMb = 0L,
                swapFreeMb = -1L,
            )
        } catch (_: Throwable) {
            PhysicalMemInfo(0L, 0L, 0L, -1L)
        }
    }

    /**
     * Reads a live memory snapshot combining `ActivityManager.MemoryInfo` (`totalMem`, `availMem`,
     * `lowMemory`) with Linux `/proc/meminfo` (`MemTotal`, `MemAvailable`, `SwapTotal`, `SwapFree`)
     * for RAM-tier-aware leasing (8 GB / 12 GB / 16 GB+) and ZRAM exhaustion detection.
     */
    fun readLiveMemorySnapshot(context: Context): LiveMemorySnapshot {
        val proc = try {
            val file = File("/proc/meminfo")
            if (file.canRead()) parseProcMemInfo(file.readText()) else PhysicalMemInfo(0L, 0L, 0L, -1L)
        } catch (_: Throwable) {
            PhysicalMemInfo(0L, 0L, 0L, -1L)
        }
        val mi = ActivityManager.MemoryInfo()
        val hasAm = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                am.getMemoryInfo(mi)
                true
            } else {
                false
            }
        }.getOrDefault(false)

        val totalBytes = when {
            hasAm && mi.totalMem > 0L -> mi.totalMem
            proc.memTotalMb > 0L -> proc.memTotalMb * 1024L * 1024L
            else -> 0L
        }
        val amAvailBytes = if (hasAm && mi.availMem > 0L) mi.availMem else 0L
        return LiveMemorySnapshot(
            totalMemBytes = totalBytes,
            availMemBytes = amAvailBytes,
            procMemAvailMb = proc.memAvailMb,
            swapTotalMb = proc.swapTotalMb,
            swapFreeMb = proc.swapFreeMb,
            lowMemoryFlag = hasAm && mi.lowMemory,
        )
    }

    fun readMemAvailableMb(context: Context): Long = readPhysicalMemInfo(context).memAvailMb
}

/**
 * Play-safe per-OEM background survival guidance (strictly opens standard App Info settings;
 * NEVER declares `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).
 */
object OemBackgroundGuidance {
    @Immutable
    data class Guide(
        val oemName: String,
        val steps: String,
    )

    fun forManufacturer(manufacturer: String = Build.MANUFACTURER.orEmpty()): Guide {
        val m = manufacturer.lowercase()
        return when {
            m.contains("samsung") -> Guide(
                oemName = "Samsung One UI",
                steps = "App Info -> Battery -> Unrestricted (prevents Sleeping Apps from killing :engine during Hermes/Termux sessions).",
            )
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> Guide(
                oemName = "Xiaomi HyperOS",
                steps = "App Info -> Battery Saver -> No restrictions, and enable Background Autostart if keeping the local API active.",
            )
            m.contains("oneplus") || m.contains("oppo") || m.contains("realme") -> Guide(
                oemName = "OnePlus / OPPO ColorOS",
                steps = "App Info -> Battery Usage -> Allow background activity (prevents Hans freezer from suspending :engine).",
            )
            m.contains("nubia") || m.contains("zte") || m.contains("redmagic") -> Guide(
                oemName = "RedMagic OS",
                steps = "App Info -> Battery -> Allow background running (recommended for persistent Hermes/Termux API serving).",
            )
            else -> Guide(
                oemName = manufacturer.ifBlank { "Android" },
                steps = "App Info -> App Battery Usage -> Allow background usage / Unrestricted for long local API sessions.",
            )
        }
    }
}

/**
 * Structured `arm30a` / Harmony v0.4.0 engine capability summary surfaced in
 * Diagnostics / About without cluttering the chat screen.
 */
@Immutable
data class EngineCapabilities(
    val engineFamily: String,
    val fitqKernelStatus: String,
    val dflash2Status: String,
    val swiftOverlayStatus: String,
    val q4pcRamLruStatus: String,
    val modelSourceStatus: String = "Official Harmony Catalog · Locked Engine",
) {
    companion object {
        const val ENGINE_TARGET_LABEL = "arm30a-ready (V5-A + V4 compatible)"

        fun resolve(
            socTier: DspSkelExtractor.SupportTier,
            telemetry: EngineTelemetry,
            installedTrunkFilename: String,
            installedDrafterFilename: String,
            overlayInstalledReady: Boolean,
            swiftOverlayEnabled: Boolean,
            prefixCacheRamSlots: Int,
            prefixCacheDiskFiles: Int,
            memTotalMb: Long,
            activeCustomProfileName: String = "",
        ): EngineCapabilities {
            val isV5aTrunk = installedTrunkFilename.contains("v5a", ignoreCase = true) ||
                installedTrunkFilename.contains("harmony-v5", ignoreCase = true)
            val fitqStatus = when {
                socTier == DspSkelExtractor.SupportTier.BETA_SM8975 ->
                    "FITQ 4-Code + V5-A FITQ-t4 HMX Zero-Day Beta (SM8975 Hexagon v81+)"
                socTier == DspSkelExtractor.SupportTier.BETA_SM8950 ->
                    "FITQ 4-Code + V5-A FITQ-t4 HMX Zero-Day Beta (SM8950 Hexagon v81+)"
                socTier == DspSkelExtractor.SupportTier.BETA_SM8845 ->
                    if (isV5aTrunk) {
                        "V5-A FITQ-t4 HMX Zero-Day Beta (SM8845 Hexagon v81)"
                    } else {
                        "FITQ 4-Code + V5-A FITQ-t4 HMX Beta (SM8845 Hexagon v81)"
                    }
                socTier == DspSkelExtractor.SupportTier.BETA_SM8835 ->
                    "FITQ 4-Code + V5-A FITQ-t4 HMX Zero-Day Beta (SM8835 Hexagon v81)"
                socTier == DspSkelExtractor.SupportTier.BETA_FUTURE_FLAGSHIP ->
                    "FITQ 4-Code + V5-A FITQ-t4 HMX Zero-Day Beta (Snapdragon Flagship Hexagon v81+)"
                socTier == DspSkelExtractor.SupportTier.BETA_SM8750 ->
                    "FITQ 4-Code + V5-A FITQ-t4 HMX Beta (SM8750 Hexagon v79)"
                telemetry.dspAvailable || socTier == DspSkelExtractor.SupportTier.VERIFIED_SM8850 ->
                    if (isV5aTrunk) {
                        "V5-A FITQ-t4 HMX (8T HVX + Deep-HMX)"
                    } else {
                        "FITQ 4-Code + V5-A FITQ-t4 HMX Ready (Hexagon v81)"
                    }
                else -> "ARM64 NEON / i8mm CPU Fallback"
            }

            val dflash2 = when {
                installedDrafterFilename.contains("v6b", ignoreCase = true) &&
                    installedDrafterFilename.contains("swift", ignoreCase = true) ->
                    "Unified V6-B Base+Swift Drafter ($installedDrafterFilename)"
                installedDrafterFilename.contains("v5", ignoreCase = true) &&
                    installedDrafterFilename.contains("swift", ignoreCase = true) ->
                    "Unified V5-A Base+Swift Drafter ($installedDrafterFilename)"
                installedDrafterFilename.isNotBlank() ->
                    "DFlash2 Drafter ($installedDrafterFilename)"
                else -> "Not installed (optional 263 MiB)"
            }

            val swift = when {
                overlayInstalledReady && swiftOverlayEnabled -> "Active (+0 B RAM · In-Place .q4sc)"
                overlayInstalledReady -> "Installed · Off (+0 B RAM)"
                else -> "Not downloaded (optional +0 B RAM)"
            }

            val q4pc = when {
                prefixCacheRamSlots == 0 -> "Disk-Only ($prefixCacheDiskFiles .q4pc on F2FS)"
                prefixCacheRamSlots > 0 -> "Sticky L0 RAM LRU ($prefixCacheRamSlots slot(s) · $prefixCacheDiskFiles .q4pc)"
                memTotalMb >= 14_500L || memTotalMb == 0L ->
                    "Sticky L0 RAM LRU (Auto · 2 slots · $prefixCacheDiskFiles .q4pc)"
                else -> "Disk-Backed Auto (<14.5 GiB DRAM · $prefixCacheDiskFiles .q4pc)"
            }

            val modelSource = if (activeCustomProfileName.isNotBlank()) {
                "Custom Model (BYOM: $activeCustomProfileName) · Locked Harmony Engine"
            } else {
                "Official Harmony Catalog · Locked Harmony Engine"
            }

            return EngineCapabilities(
                engineFamily = ENGINE_TARGET_LABEL,
                fitqKernelStatus = fitqStatus,
                dflash2Status = dflash2,
                swiftOverlayStatus = swift,
                q4pcRamLruStatus = q4pc,
                modelSourceStatus = modelSource,
            )
        }
    }
}
