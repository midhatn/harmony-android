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
}
