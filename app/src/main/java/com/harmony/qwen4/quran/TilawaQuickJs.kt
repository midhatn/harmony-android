// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.quran

import java.nio.ByteBuffer

/**
 * Minimal JNI bridge to Harmony's in-tree `libtilawa.so` (QuickJS 2026-06-04 + native C Kaldi
 * 80-dim log-mel `__fbank` + native C DP alignment `__tilawaLocalStepV1`).
 *
 * Every method MUST be invoked strictly on the single dedicated Tilawa engine thread that created
 * this instance. ProGuard keeps `native <methods>` and `host(...)` verbatim.
 */
internal class TilawaQuickJs(
    private val onHost: (op: String, arg: String?, buffers: Array<ByteBuffer>?) -> Any?,
) {
    private var ptr: Long = create()

    fun eval(code: ByteArray, name: String) {
        check(ptr != 0L) { "TilawaQuickJs is closed" }
        eval(ptr, code, name)
    }

    fun call(fn: String, arg: String, pcm: FloatArray? = null): String? {
        check(ptr != 0L) { "TilawaQuickJs is closed" }
        return call(ptr, fn, arg, pcm)
    }

    fun close() {
        if (ptr != 0L) {
            val h = ptr
            ptr = 0L
            free(h)
        }
    }

    /** Invoked directly by `tilawa_jni.c` for JS `globalThis.__host(op, arg, buffers)`. */
    @Suppress("unused")
    private fun host(op: String, arg: String?, buffers: Array<ByteBuffer>?): Any? =
        onHost(op, arg, buffers)

    private external fun create(): Long
    private external fun eval(ptr: Long, code: ByteArray, name: String)
    private external fun call(ptr: Long, fn: String, arg: String, pcm: FloatArray?): String?
    private external fun free(ptr: Long)

    companion object {
        @Volatile
        private var nativeLoaded: Boolean = false

        @Volatile
        private var loadError: String? = null

        fun ensureLoaded(): Boolean {
            if (nativeLoaded) return true
            synchronized(this) {
                if (nativeLoaded) return true
                return try {
                    System.loadLibrary("tilawa")
                    nativeLoaded = true
                    loadError = null
                    true
                } catch (t: UnsatisfiedLinkError) {
                    loadError = t.message ?: "UnsatisfiedLinkError loading libtilawa.so"
                    false
                } catch (t: Throwable) {
                    loadError = t.message ?: t.javaClass.simpleName
                    false
                }
            }
        }

        fun lastLoadError(): String? = loadError
    }
}
