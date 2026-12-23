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

    private val loadAttempted = AtomicBoolean(false)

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

    fun ensureLoaded(): Boolean {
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

    @JvmStatic
    external fun nativeImageCancel()

    @JvmStatic
    external fun nativeImageClose()

    fun safeImageOpen(
        ditPath: String,
        tePath: String,
        vaePath: String,
        dspLibDir: String,
    ): Int {
        if (!ensureLoaded()) return RC_NOT_LOADED
        return try {
            nativeImageOpen(ditPath, tePath, vaePath, dspLibDir)
        } catch (t: UnsatisfiedLinkError) {
            nativeLoadError = t.message ?: "nativeImageOpen symbol unavailable"
            RC_UNSUPPORTED_SYMBOL
        } catch (t: Throwable) {
            nativeLoadError = t.message ?: "nativeImageOpen failed"
            RC_EXCEPTION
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
        if (!isNativeLoaded) return RC_NOT_LOADED
        return try {
            nativeImageGenerate(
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
        if (!isNativeLoaded) return RC_NOT_LOADED
        return try {
            nativeImageGenerateLayered(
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

    fun safeImageCancel() {
        if (!isNativeLoaded) return
        try {
            nativeImageCancel()
        } catch (_: Throwable) {
            // Safe cooperative cancel
        }
    }

    fun safeImageClose() {
        if (!isNativeLoaded) return
        try {
            nativeImageClose()
        } catch (_: Throwable) {
            // Safe teardown
        }
    }
}
