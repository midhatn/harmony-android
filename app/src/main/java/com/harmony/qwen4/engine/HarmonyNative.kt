// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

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
        if (loadAttempted.compareAndSet(false, true)) {
            try {
                System.loadLibrary("harmony_engine")
                isNativeLoaded = true
                nativeLoadError = null
            } catch (t: Throwable) {
                isNativeLoaded = false
                nativeLoadError = "${t::class.java.simpleName}: ${t.message ?: "library unavailable"}"
            }
        }
        return isNativeLoaded
    }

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
            val err = (nativeLoadError ?: "native library not loaded").replace("\"", "'")
            return """{"running":false,"backend":"unavailable","model_loaded":false,"error_msg":"$err"}"""
        }
        return try {
            nativeGetTelemetryJson()
        } catch (t: Throwable) {
            val err = (t.message ?: "telemetry error").replace("\"", "'")
            """{"running":false,"backend":"unavailable","model_loaded":false,"error_msg":"$err"}"""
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
            val err = (nativeLoadError ?: "native library not loaded").replace("\"", "'")
            return """{"has_cdsprpc":false,"has_i8mm":false,"mem_avail_mb":0,"page_size":4096,"error_msg":"$err"}"""
        }
        return try {
            nativeProbeDeviceJson(dspLibDir)
        } catch (t: Throwable) {
            val err = (t.message ?: "probe error").replace("\"", "'")
            """{"has_cdsprpc":false,"has_i8mm":false,"mem_avail_mb":0,"page_size":4096,"error_msg":"$err"}"""
        }
    }

    /**
     * Live pre-download FastRPC Unsigned PD + Q4_OP_PING + 64 KiB dma40 probe (<1 s).
     * Gracefully falls back to `safeProbeDeviceJson()` if linked against an older `libharmony_engine.so`
     * that predates `nativeProbeNpuFastRpc`.
     */
    fun safeProbeNpuFastRpc(dspLibDir: String): String {
        if (!ensureLoaded()) {
            val err = (nativeLoadError ?: "native library not loaded").replace("\"", "'")
            return """{"ok":false,"stage":"dlopen_engine","rc":-1001,"rc_hex":"0xfffffc17","reason":"$err","has_cdsprpc":false,"dsp_device_present":false,"dsp_skel_found":false,"unsigned_pd_ok":false,"ping_ok":false,"vtcm_mb":0.0,"dma40_ok":false}"""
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
            """{"ok":${basic.hasCdsprpc},"stage":"basic_probe","rc":0,"rc_hex":"0x0","reason":"$reason","has_cdsprpc":${basic.hasCdsprpc},"dsp_device_present":${basic.hasCdsprpc},"dsp_skel_found":true,"unsigned_pd_ok":${basic.hasCdsprpc},"ping_ok":false,"vtcm_mb":0.0,"dma40_ok":false,"mem_total_mb":${basic.memTotalMb},"mem_avail_mb":${basic.memAvailMb},"swap_total_mb":${basic.swapTotalMb}}"""
        } catch (t: Throwable) {
            val err = (t.message ?: "fastrpc probe error").replace("\"", "'")
            """{"ok":false,"stage":"exception","rc":-1,"rc_hex":"0xffffffff","reason":"$err","has_cdsprpc":false,"dsp_device_present":false,"dsp_skel_found":false,"unsigned_pd_ok":false,"ping_ok":false,"vtcm_mb":0.0,"dma40_ok":false}"""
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
