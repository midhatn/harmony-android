// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.service

import java.util.concurrent.atomic.AtomicBoolean

/**
 * `UnsatisfiedLinkError`-safe JNI bridge to `libharmony_image_engine.so` running strictly inside
 * the ephemeral `android:process=":image"` process ([HarmonyImageService]).
 *
 * Designed for zero crashes when the native image library is not yet bundled in pre-v1.0 builds,
 * while locking the exact JNI ABI for Phase B (`FLUX.2-klein-4B` / `Z-Image-Turbo` / BYOM `.q4img`).
 */
object HarmonyImageNative {
    const val RC_NOT_LOADED: Int = -1001
    const val RC_UNSUPPORTED_SYMBOL: Int = -1002
    const val RC_EXCEPTION: Int = -1003
    const val RC_CLOSING: Int = -1004

    internal interface NativeImageOps {
        fun open(ditPath: String, tePath: String, vaePath: String, dspLibDir: String): Int
        fun generate(
            prompt: String,
            refImagePath: String,
            width: Int,
            height: Int,
            steps: Int,
            seed: Long,
            outPngPath: String,
            callback: ImageProgressCallback?,
        ): Int
        fun generateLayered(
            prompt: String,
            refImagePath: String,
            width: Int,
            height: Int,
            steps: Int,
            seed: Long,
            layerCount: Int,
            outputRgba: Boolean,
            outPngPath: String,
            callback: ImageProgressCallback?,
        ): Int
        fun upscale(
            modelPath: String,
            inPngPath: String,
            outPngPath: String,
            scaleFactor: Int,
        ): Int = RC_UNSUPPORTED_SYMBOL
        fun cancel()
        fun close()
    }

    private val defaultOps = object : NativeImageOps {
        override fun open(ditPath: String, tePath: String, vaePath: String, dspLibDir: String): Int =
            nativeImageOpen(ditPath, tePath, vaePath, dspLibDir)

        override fun generate(
            prompt: String,
            refImagePath: String,
            width: Int,
            height: Int,
            steps: Int,
            seed: Long,
            outPngPath: String,
            callback: ImageProgressCallback?,
        ): Int = nativeImageGenerate(
            prompt = prompt,
            refImagePath = refImagePath,
            width = width,
            height = height,
            steps = steps,
            seed = seed,
            outPngPath = outPngPath,
            callback = callback,
        )

        override fun generateLayered(
            prompt: String,
            refImagePath: String,
            width: Int,
            height: Int,
            steps: Int,
            seed: Long,
            layerCount: Int,
            outputRgba: Boolean,
            outPngPath: String,
            callback: ImageProgressCallback?,
        ): Int = nativeImageGenerateLayered(
            prompt = prompt,
            refImagePath = refImagePath,
            width = width,
            height = height,
            steps = steps,
            seed = seed,
            layerCount = layerCount,
            outputRgba = outputRgba,
            outPngPath = outPngPath,
            callback = callback,
        )

        override fun upscale(
            modelPath: String,
            inPngPath: String,
            outPngPath: String,
            scaleFactor: Int,
        ): Int = nativeImageUpscale(
            modelPath = modelPath,
            inPngPath = inPngPath,
            outPngPath = outPngPath,
            scaleFactor = scaleFactor,
        )

        override fun cancel() = nativeImageCancel()

        override fun close() = nativeImageClose()
    }

    @Volatile
    internal var opsOverrideForTest: NativeImageOps? = null

    private val loadAttempted = AtomicBoolean(false)

    // Guards in-flight native JNI calls against concurrent safeImageClose() (#240.3):
    // if safeImageClose() arrives while open/generate is executing in C, close is deferred
    // and executed exactly once when inFlightNativeCalls drains to 0.
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val nativeLifecycleLock = Object()
    private var inFlightNativeCalls: Int = 0
    private var deferredCloseRequested: Boolean = false
    private var closingInProgress: Boolean = false

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var nativeLoadError: String? = null
        private set

    /**
     * Native step-progress callback invoked from C during DiT denoising steps.
     * [previewRgbBytes] carries an optional `< 5 ms` `x0 -> RGB` progressive preview frame.
     * Returning `false` requests immediate cooperative cancellation.
     */
    fun interface ImageProgressCallback {
        fun onStepProgress(
            step: Int,
            totalSteps: Int,
            previewRgbBytes: ByteArray?,
            previewWidth: Int,
            previewHeight: Int,
        ): Boolean
    }

    private fun isBackendReady(): Boolean = opsOverrideForTest != null || isNativeLoaded

    private fun activeOps(): NativeImageOps = opsOverrideForTest ?: defaultOps

    fun hasInFlightNativeCall(): Boolean = synchronized(nativeLifecycleLock) { inFlightNativeCalls > 0 }

    fun awaitCloseIfInProgress(timeoutMs: Long = 2_000L) {
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
        synchronized(nativeLifecycleLock) {
            var interrupted = false
            while (closingInProgress) {
                val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) break
                try {
                    nativeLifecycleLock.wait(remainingMs)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    internal fun resetForTest() {
        synchronized(nativeLifecycleLock) {
            inFlightNativeCalls = 0
            deferredCloseRequested = false
            closingInProgress = false
            nativeLifecycleLock.notifyAll()
        }
        opsOverrideForTest = null
        nativeLoadError = null
    }

    fun ensureLoaded(): Boolean {
        if (opsOverrideForTest != null) return true
        if (isNativeLoaded) return true
        if (loadAttempted.get()) return isNativeLoaded
        return ensureLoadedSynchronized()
    }

    @Synchronized
    private fun ensureLoadedSynchronized(): Boolean {
        if (loadAttempted.get()) return isNativeLoaded
        try {
            System.loadLibrary("harmony_image_engine")
            isNativeLoaded = true
            nativeLoadError = null
        } catch (t: Throwable) {
            isNativeLoaded = false
            nativeLoadError = "${t::class.java.simpleName}: ${t.message ?: "image engine library unavailable"}"
        } finally {
            loadAttempted.set(true)
        }
        return isNativeLoaded
    }

    @JvmStatic
    external fun nativeImageOpen(
        ditPath: String,
        tePath: String,
        vaePath: String,
        dspLibDir: String,
    ): Int

    @JvmStatic
    external fun nativeImageGenerate(
        prompt: String,
        refImagePath: String,
        width: Int,
        height: Int,
        steps: Int,
        seed: Long,
        outPngPath: String,
        callback: ImageProgressCallback?,
    ): Int

    /**
     * Additive `IMG-01` JNI export matching `src_img/q4_img_jni.c:nativeImageGenerateLayered` 1:1:
     * generates decomposed transparent RGBA PNG layers via `Ming-Image-0.2-Design-Layer` (`MIT`).
     */
    @JvmStatic
    external fun nativeImageGenerateLayered(
        prompt: String,
        refImagePath: String,
        width: Int,
        height: Int,
        steps: Int,
        seed: Long,
        layerCount: Int,
        outputRgba: Boolean,
        outPngPath: String,
        callback: ImageProgressCallback?,
    ): Int

    /**
     * Additive Harmony v5.0 JNI export matching `src_img/q4_img_jni.c:nativeImageUpscale` 1:1:
     * runs pure-C11 feathered-tile 4× super-resolution (`QuickSRNetLarge`, `BSD-3-Clause`,
     * scratch DIV2K, `Q4IM` `Q4_IMG_COMP_UPSCALER = 5`).
     */
    @JvmStatic
    external fun nativeImageUpscale(
        modelPath: String,
        inPngPath: String,
        outPngPath: String,
        scaleFactor: Int,
    ): Int

    @JvmStatic
    external fun nativeImageCancel()

    @JvmStatic
    external fun nativeImageClose()

    private inline fun runGuardedNativeCall(
        allowResetDeferredClose: Boolean,
        call: (NativeImageOps) -> Int,
    ): Int {
        synchronized(nativeLifecycleLock) {
            if (allowResetDeferredClose) {
                var interrupted = false
                while (closingInProgress) {
                    try {
                        nativeLifecycleLock.wait()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
                deferredCloseRequested = false
            } else if (closingInProgress || deferredCloseRequested) {
                return RC_CLOSING
            }
            inFlightNativeCalls++
        }
        val ops = activeOps()
        try {
            return call(ops)
        } finally {
            val shouldRunDeferredClose: Boolean
            synchronized(nativeLifecycleLock) {
                inFlightNativeCalls = (inFlightNativeCalls - 1).coerceAtLeast(0)
                if (inFlightNativeCalls == 0 && deferredCloseRequested && !closingInProgress) {
                    deferredCloseRequested = false
                    closingInProgress = true
                    shouldRunDeferredClose = true
                } else {
                    shouldRunDeferredClose = false
                }
                nativeLifecycleLock.notifyAll()
            }
            if (shouldRunDeferredClose) {
                executeNativeCloseFinish(ops)
            }
        }
    }

    private fun executeNativeCloseFinish(ops: NativeImageOps) {
        try {
            ops.close()
        } catch (_: Throwable) {
            // Safe teardown
        } finally {
            synchronized(nativeLifecycleLock) {
                closingInProgress = false
                nativeLifecycleLock.notifyAll()
            }
        }
    }

    fun safeImageOpen(
        ditPath: String,
        tePath: String,
        vaePath: String,
        dspLibDir: String,
    ): Int {
        if (!ensureLoaded()) return RC_NOT_LOADED
        nativeLoadError = null
        return runGuardedNativeCall(allowResetDeferredClose = true) { ops ->
            try {
                ops.open(ditPath, tePath, vaePath, dspLibDir)
            } catch (t: UnsatisfiedLinkError) {
                nativeLoadError = t.message ?: "nativeImageOpen symbol unavailable"
                RC_UNSUPPORTED_SYMBOL
            } catch (t: Throwable) {
                nativeLoadError = t.message ?: "nativeImageOpen failed"
                RC_EXCEPTION
            }
        }
    }

    fun safeImageGenerate(
        prompt: String,
        refImagePath: String,
        width: Int,
        height: Int,
        steps: Int,
        seed: Long,
        outPngPath: String,
        callback: ImageProgressCallback?,
    ): Int {
        if (!isBackendReady()) return RC_NOT_LOADED
        // Clear any stale error (e.g. UnsatisfiedLinkError from layered fallback) before invoking (#240.3).
        nativeLoadError = null
        return runGuardedNativeCall(allowResetDeferredClose = false) { ops ->
            try {
                ops.generate(
                    prompt = prompt,
                    refImagePath = refImagePath,
                    width = width,
                    height = height,
                    steps = steps,
                    seed = seed,
                    outPngPath = outPngPath,
                    callback = callback,
                )
            } catch (t: UnsatisfiedLinkError) {
                nativeLoadError = t.message ?: "nativeImageGenerate symbol unavailable"
                RC_UNSUPPORTED_SYMBOL
            } catch (t: Throwable) {
                nativeLoadError = t.message ?: "nativeImageGenerate failed"
                RC_EXCEPTION
            }
        }
    }

    /**
     * `UnsatisfiedLinkError`-safe wrapper around [nativeImageGenerateLayered] (`IMG-01`).
     */
    fun safeImageGenerateLayered(
        prompt: String,
        refImagePath: String,
        width: Int,
        height: Int,
        steps: Int,
        seed: Long,
        layerCount: Int,
        outputRgba: Boolean,
        outPngPath: String,
        callback: ImageProgressCallback?,
    ): Int {
        if (!isBackendReady()) return RC_NOT_LOADED
        nativeLoadError = null
        return runGuardedNativeCall(allowResetDeferredClose = false) { ops ->
            try {
                ops.generateLayered(
                    prompt = prompt,
                    refImagePath = refImagePath,
                    width = width,
                    height = height,
                    steps = steps,
                    seed = seed,
                    layerCount = layerCount,
                    outputRgba = outputRgba,
                    outPngPath = outPngPath,
                    callback = callback,
                )
            } catch (t: UnsatisfiedLinkError) {
                nativeLoadError = t.message ?: "nativeImageGenerateLayered symbol unavailable"
                RC_UNSUPPORTED_SYMBOL
            } catch (t: Throwable) {
                nativeLoadError = t.message ?: "nativeImageGenerateLayered failed"
                RC_EXCEPTION
            }
        }
    }

    /**
     * `UnsatisfiedLinkError`-safe wrapper around additive [nativeImageUpscale] (`QuickSRNetLarge`
     * 4× in-app Image Studio upscaler, zero legacy JNI ABI break).
     */
    fun safeImageUpscale(
        modelPath: String,
        inPngPath: String,
        outPngPath: String,
        scaleFactor: Int = com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_4X,
    ): Int {
        if (!ensureLoaded()) return RC_NOT_LOADED
        if (modelPath.isBlank() || inPngPath.isBlank() || outPngPath.isBlank()) {
            nativeLoadError = "Missing upscaler model or image path"
            return RC_EXCEPTION
        }
        nativeLoadError = null
        // Stateless upscaler call: never touches `g_img_eng`, so run outside `allowResetDeferredClose`
        // so any deferred `nativeImageClose()` on the FLUX.2 DiT/TE/VAE engine is never cancelled.
        val ops = activeOps()
        return try {
            ops.upscale(
                modelPath = modelPath,
                inPngPath = inPngPath,
                outPngPath = outPngPath,
                scaleFactor = scaleFactor,
            )
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeImageUpscale symbol unavailable"
            RC_UNSUPPORTED_SYMBOL
        } catch (t: Throwable) {
            nativeLoadError = t.message ?: "nativeImageUpscale failed"
            RC_EXCEPTION
        }
    }

    fun safeImageCancel() {
        if (!isBackendReady()) return
        try {
            activeOps().cancel()
        } catch (_: Throwable) {
            // Safe cooperative cancel
        }
    }

    fun safeImageClose() {
        if (!isBackendReady()) return
        // Signal cooperative cancellation first so any in-flight generation exits promptly.
        safeImageCancel()
        val ops = activeOps()
        val closeNow = synchronized(nativeLifecycleLock) {
            when {
                closingInProgress -> false
                inFlightNativeCalls > 0 -> {
                    // Defer native close until the in-flight JNI call returns so native state
                    // is never freed concurrently mid-generation (#240.3).
                    deferredCloseRequested = true
                    false
                }
                else -> {
                    deferredCloseRequested = false
                    closingInProgress = true
                    true
                }
            }
        }
        if (closeNow) {
            executeNativeCloseFinish(ops)
        }
    }
}
