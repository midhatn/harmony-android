// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 1:1 JNI bridge to `libharmony_engine.so` (`src/android_jni.c`).
 *
 * Strictly zero per-token JNI callbacks: tokens stream directly from native C
 * `http_server.c` over `127.0.0.1:<port>/v1/chat/completions`.
 */
object HarmonyNative {
    private val loadAttempted = AtomicBoolean(false)

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var nativeLoadError: String? = null
        private set

    fun ensureLoaded(): Boolean {
        if (isNativeLoaded) return true
        if (loadAttempted.get()) return isNativeLoaded
        return ensureLoadedSynchronized()
    }

    @Synchronized
    private fun ensureLoadedSynchronized(): Boolean {
        if (loadAttempted.get()) return isNativeLoaded
        try {
            System.loadLibrary("harmony_engine")
            isNativeLoaded = true
            nativeLoadError = null
        } catch (t: Throwable) {
            isNativeLoaded = false
            nativeLoadError = "${t::class.java.simpleName}: ${t.message ?: "library unavailable"}"
        } finally {
            loadAttempted.set(true)
        }
        return isNativeLoaded
    }

    internal fun buildTelemetryErrorJson(errorMsg: String): String = JSONObject().apply {
        put("running", false)
        put("backend", "unavailable")
        put("model_loaded", false)
        put("error_msg", errorMsg)
    }.toString()

    internal fun buildProbeDeviceErrorJson(errorMsg: String): String = JSONObject().apply {
        put("has_cdsprpc", false)
        put("has_i8mm", false)
        put("mem_avail_mb", 0)
        put("page_size", 4096)
        put("error_msg", errorMsg)
    }.toString()

    internal fun buildFastRpcErrorJson(stage: String, rc: Int, rcHex: String, reason: String): String = JSONObject().apply {
        put("ok", false)
        put("stage", stage)
        put("rc", rc)
        put("rc_hex", rcHex)
        put("reason", reason)
        put("has_cdsprpc", false)
        put("dsp_device_present", false)
        put("dsp_skel_found", false)
        put("unsigned_pd_ok", false)
        put("ping_ok", false)
        put("vtcm_mb", 0.0)
        put("dma40_ok", false)
    }.toString()

    @JvmStatic
    external fun nativeStartServer(
        modelPath: String,
        engramPath: String,
        tokenizerPath: String,
        dflash2Path: String,
        visionPath: String,
        dspLibDir: String,
        bindHost: String,
        port: Int,
        apiKey: String,
        maxContext: Int,
        ramBudgetMb: Int,
        enableShortlist: Int,
        moeTier2Mode: String,
    ): Int

    @JvmStatic
    external fun nativeStopServer()

    @JvmStatic
    external fun nativeIsRunning(): Boolean

    @JvmStatic
    external fun nativeIsBusy(): Boolean

    @JvmStatic
    external fun nativeGetTelemetryJson(): String

    @JvmStatic
    external fun nativeSetThermalStatus(androidThermalStatus: Int)

    @JvmStatic
    external fun nativeProbeDeviceJson(dspLibDir: String): String

    @JvmStatic
    external fun nativeProbeNpuFastRpc(dspLibDir: String): String

    // Additive Phase A (v1.0+) Single-Accelerator Lease hooks — gracefully detected via UnsatisfiedLinkError
    @JvmStatic
    external fun nativeSuspendEngine(statePath: String, timeoutMs: Int): Int

    @JvmStatic
    external fun nativeResumeEngine(statePath: String): Int

    @JvmStatic
    external fun nativeIsSuspended(): Boolean

    @Volatile
    private var suspendResumeKnownUnsupported: Boolean = false

    const val RC_SUSPEND_UNSUPPORTED: Int = -1003

    fun isSuspendResumeSupported(): Boolean = isNativeLoaded && !suspendResumeKnownUnsupported

    fun safeStartServer(
        modelPath: String,
        engramPath: String,
        tokenizerPath: String,
        dflash2Path: String,
        visionPath: String,
        dspLibDir: String,
        bindHost: String,
        port: Int,
        apiKey: String,
        maxContext: Int,
        ramBudgetMb: Int,
        enableShortlist: Int,
        moeTier2Mode: String,
    ): Int {
        if (!ensureLoaded()) return -1001
        return try {
            nativeStartServer(
                modelPath = modelPath,
                engramPath = engramPath,
                tokenizerPath = tokenizerPath,
                dflash2Path = dflash2Path,
                visionPath = visionPath,
                dspLibDir = dspLibDir,
                bindHost = bindHost,
                port = port,
                apiKey = apiKey,
                maxContext = maxContext,
                ramBudgetMb = ramBudgetMb,
                enableShortlist = enableShortlist,
                moeTier2Mode = moeTier2Mode,
            )
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "UnsatisfiedLinkError"
            -1002
        }
    }

    fun safeStopServer() {
        if (!isNativeLoaded) return
        try {
            nativeStopServer()
        } catch (_: Throwable) {
            // Safe teardown on non-ARM64 / unit tests
        }
    }

    fun safeIsRunning(): Boolean {
        if (!isNativeLoaded) return false
        return try {
            nativeIsRunning()
        } catch (_: Throwable) {
            false
        }
    }

    fun safeIsBusy(): Boolean {
        if (!isNativeLoaded) return false
        return try {
            nativeIsBusy()
        } catch (_: Throwable) {
            false
        }
    }

    fun safeGetTelemetryJson(): String {
        if (!ensureLoaded()) {
            return buildTelemetryErrorJson(nativeLoadError ?: "native library not loaded")
        }
        return try {
            nativeGetTelemetryJson()
        } catch (t: Throwable) {
            buildTelemetryErrorJson(t.message ?: "telemetry error")
        }
    }

    fun safeSetThermalStatus(androidThermalStatus: Int) {
        if (!isNativeLoaded) return
        try {
            nativeSetThermalStatus(androidThermalStatus)
        } catch (_: Throwable) {
            // Ignore when running without native backend
        }
    }

    fun safeProbeDeviceJson(dspLibDir: String): String {
        if (!ensureLoaded()) {
            return buildProbeDeviceErrorJson(nativeLoadError ?: "native library not loaded")
        }
        return try {
            nativeProbeDeviceJson(dspLibDir)
        } catch (t: Throwable) {
            buildProbeDeviceErrorJson(t.message ?: "probe error")
        }
    }

    /**
     * Live pre-download FastRPC Unsigned PD + Q4_OP_PING + 64 KiB dma40 probe (<1 s).
     * Gracefully falls back to `safeProbeDeviceJson()` if linked against an older `libharmony_engine.so`
     * that predates `nativeProbeNpuFastRpc`.
     */
    fun safeProbeNpuFastRpc(dspLibDir: String): String {
        if (!ensureLoaded()) {
            return buildFastRpcErrorJson(
                stage = "dlopen_engine",
                rc = -1001,
                rcHex = "0xfffffc17",
                reason = nativeLoadError ?: "native library not loaded",
            )
        }
        return try {
            nativeProbeNpuFastRpc(dspLibDir)
        } catch (_: UnsatisfiedLinkError) {
            // Older libharmony_engine.so without nativeProbeNpuFastRpc: synthesize clean fallback from safeProbeDeviceJson
            val basic = DeviceProbe.fromJson(safeProbeDeviceJson(dspLibDir))
            val reason = if (basic.hasCdsprpc) {
                "libcdsprpc detected (full Unsigned PD ping requires updated engine library)"
            } else {
                "libcdsprpc unavailable; ARM64 CPU backend active"
            }
            JSONObject().apply {
                put("ok", basic.hasCdsprpc)
                put("stage", "basic_probe")
                put("rc", 0)
                put("rc_hex", "0x0")
                put("reason", reason)
                put("has_cdsprpc", basic.hasCdsprpc)
                put("dsp_device_present", basic.hasCdsprpc)
                put("dsp_skel_found", true)
                put("unsigned_pd_ok", basic.hasCdsprpc)
                put("ping_ok", false)
                put("vtcm_mb", 0.0)
                put("dma40_ok", false)
                put("mem_total_mb", basic.memTotalMb)
                put("mem_avail_mb", basic.memAvailMb)
                put("swap_total_mb", basic.swapTotalMb)
            }.toString()
        } catch (t: Throwable) {
            buildFastRpcErrorJson(
                stage = "exception",
                rc = -1,
                rcHex = "0xffffffff",
                reason = t.message ?: "fastrpc probe error",
            )
        }
    }

    /**
     * Suspends the live Qwen4 engine atomically, spilling `.q4state` v2 to [statePath] and
     * releasing all FastRPC/DMA-BUF/Vulkan/VTCM allocations while keeping `:engine` alive.
     * Returns `0` on success, [RC_SUSPEND_UNSUPPORTED] if linked against a pre-Phase-A `.so`.
     */
    fun safeSuspendEngine(statePath: String, timeoutMs: Int = 8_000): Int {
        if (!isNativeLoaded) return -1001
        if (suspendResumeKnownUnsupported) return RC_SUSPEND_UNSUPPORTED
        return try {
            nativeSuspendEngine(statePath, timeoutMs)
        } catch (_: UnsatisfiedLinkError) {
            suspendResumeKnownUnsupported = true
            RC_SUSPEND_UNSUPPORTED
        } catch (_: Throwable) {
            -2
        }
    }

    /**
     * Resumes a suspended Qwen4 engine and restores `.q4state` v2 (`0` = state restored,
     * `1` = cold resume without state file, [RC_SUSPEND_UNSUPPORTED] on pre-Phase-A `.so`).
     */
    fun safeResumeEngine(statePath: String): Int {
        if (!isNativeLoaded) return -1001
        if (suspendResumeKnownUnsupported) return RC_SUSPEND_UNSUPPORTED
        return try {
            nativeResumeEngine(statePath)
        } catch (_: UnsatisfiedLinkError) {
            suspendResumeKnownUnsupported = true
            RC_SUSPEND_UNSUPPORTED
        } catch (_: Throwable) {
            -2
        }
    }

    fun safeIsSuspended(): Boolean {
        if (!isNativeLoaded || suspendResumeKnownUnsupported) return false
        return try {
            nativeIsSuspended()
        } catch (_: UnsatisfiedLinkError) {
            suspendResumeKnownUnsupported = true
            false
        } catch (_: Throwable) {
            false
        }
    }
}
