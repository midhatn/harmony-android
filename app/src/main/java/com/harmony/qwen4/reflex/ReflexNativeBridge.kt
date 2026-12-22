// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.reflex

/**
 * Exact 1:1 JNI bindings matching `src_reflex/harmony_reflex_jni.c` (`libharmony_reflex_engine.so`,
 * 17 native methods + `JNI_OnLoad`/`JNI_OnUnload` = 19 exported symbols).
 *
 * Fail-closed: gracefully reports [isLibraryLoaded] = `false` when `libharmony_reflex_engine.so`
 * is not packaged on this build or device ABI.
 */
object ReflexNativeBridge {

    @Volatile
    var isLibraryLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String = ""
        private set

    init {
        try {
            System.loadLibrary("harmony_reflex_engine")
            isLibraryLoaded = true
        } catch (t: Throwable) {
            isLibraryLoaded = false
            loadError = t.message ?: t.javaClass.simpleName
        }
    }

    @JvmStatic
    external fun nativeOpen(
        q4rfPath: String,
        numThreads: Int,
        maxCtx: Int,
        coreMask: Long,
        busPaceMaxTokS: Float,
        verifySha256: Boolean,
    ): Long

    @JvmStatic
    external fun nativeReset(handle: Long)

    @JvmStatic
    external fun nativeSetBusPace(handle: Long, maxTokS: Float): Int

    @JvmStatic
    external fun nativeSetCoreAffinity(handle: Long, coreMask: Long): Long

    @JvmStatic
    external fun nativeCancel(handle: Long)

    @JvmStatic
    external fun nativePrefill(handle: Long, tokenIds: IntArray): Int

    @JvmStatic
    external fun nativeStep(
        handle: Long,
        tokenId: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        seed: Long,
    ): Int

    @JvmStatic
    external fun nativeGenerate(
        handle: Long,
        promptIds: IntArray,
        maxNewTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        seed: Long,
    ): IntArray?

    @JvmStatic
    external fun nativeGetStatsJson(handle: Long): String?

    @JvmStatic
    external fun nativeClose(handle: Long)

    // Multi-slot / dynamic pacing / atomic cancel / zero-alloc intent router extensions
    @JvmStatic
    external fun nativeSlotCreate(handle: Long): Int

    @JvmStatic
    external fun nativeSlotReset(handle: Long, slotId: Int): Int

    @JvmStatic
    external fun nativeSlotSelect(handle: Long, slotId: Int): Int

    @JvmStatic
    external fun nativeSlotDestroy(handle: Long, slotId: Int): Int

    @JvmStatic
    external fun nativeSetTpsCap(handle: Long, maxTps: Float): Int

    @JvmStatic
    external fun nativeClearCancel(handle: Long)

    @JvmStatic
    external fun nativeRouteIntentJson(
        handle: Long,
        promptIds: IntArray,
        routeTokenIds: IntArray,
        handleTokenIds: IntArray,
        enforceNoneForLocal: Boolean,
    ): String?
}
