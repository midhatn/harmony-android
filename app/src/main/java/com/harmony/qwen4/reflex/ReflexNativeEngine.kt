// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.reflex

import com.harmony.qwen4.engine.HardwareLeaseState
import java.io.File
import java.security.SecureRandom

/**
 * Dynamic LPDDR5X bus-pacing stages coordinating Tier-0 Reflex ARM64 CPU decoding alongside
 * Hexagon HMX DiT / VAE workloads so Reflex stays instant without contending on memory bandwidth.
 */
enum class ReflexBusPacingStage(val wire: String, val tpsCap: Float) {
    /** Idle / solo Reflex: uncapped (`0.0f` disables artificial pacing). */
    IDLE("idle", 0.0f),

    /** Active HMX DiT diffusion step (`FLUX.2` / `Ming` / `LTX`): cap Reflex at `20 tok/s`. */
    HMX_DIT("hmx_dit", 20.0f),

    /** Memory-heavy VAE decode stage: tighten Reflex cap to `12 tok/s`. */
    VAE("vae", 12.0f),
}

object ReflexBusPacingPolicy {
    const val DIT_TPS_CAP: Float = 20.0f
    const val VAE_TPS_CAP: Float = 12.0f
    const val IDLE_TPS_CAP: Float = 0.0f

    fun tpsCapFor(stage: ReflexBusPacingStage): Float = stage.tpsCap

    /**
     * Maps [HardwareLeaseScheduler] lease state + optional VAE flag directly to the exact
     * LPDDR5X TPS cap (`20 tok/s` during HMX DiT, `12 tok/s` during VAE, `0` when idle).
     */
    fun tpsCapForLeaseState(
        leaseState: HardwareLeaseState,
        isVaePhase: Boolean = false,
    ): Float = when (leaseState) {
        HardwareLeaseState.RUNNING_EPHEMERAL -> if (isVaePhase) VAE_TPS_CAP else DIT_TPS_CAP
        HardwareLeaseState.SUSPENDING,
        HardwareLeaseState.RESUMING,
        -> DIT_TPS_CAP
        HardwareLeaseState.IDLE,
        HardwareLeaseState.RUNNING_STAGE,
        HardwareLeaseState.VERIFYING_MEM_AVAIL,
        HardwareLeaseState.AWAITING_PID_DEATH,
        HardwareLeaseState.CANCELLED,
        HardwareLeaseState.FAILED,
        HardwareLeaseState.FAULT_RECONCILE,
        -> IDLE_TPS_CAP
    }
}

interface ReflexBackend {
    val isAvailable: Boolean
    val unavailableReason: String
    fun open(q4rfPath: String, numThreads: Int, maxCtx: Int, coreMask: Long, busPaceMaxTokS: Float, verifySha256: Boolean): Long
    fun reset(handle: Long)
    fun setBusPace(handle: Long, maxTokS: Float): Int
    fun setCoreAffinity(handle: Long, coreMask: Long): Long
    fun cancel(handle: Long)
    fun clearCancel(handle: Long)
    fun prefill(handle: Long, tokenIds: IntArray): Int
    fun step(handle: Long, tokenId: Int, temperature: Float, topK: Int, topP: Float, seed: Long): Int
    fun generate(handle: Long, promptIds: IntArray, maxNewTokens: Int, temperature: Float, topK: Int, topP: Float, seed: Long): IntArray?
    fun getStatsJson(handle: Long): String
    fun close(handle: Long)
    fun slotCreate(handle: Long): Int
    fun slotReset(handle: Long, slotId: Int): Int
    fun slotSelect(handle: Long, slotId: Int): Int
    fun slotDestroy(handle: Long, slotId: Int): Int
    fun setTpsCap(handle: Long, maxTps: Float): Int
    fun routeIntentJson(
        handle: Long,
        promptIds: IntArray,
        routeTokenIds: IntArray,
        handleTokenIds: IntArray,
        enforceNoneForLocal: Boolean,
    ): String?
}

object NativeReflexBackend : ReflexBackend {
    override val isAvailable: Boolean get() = ReflexNativeBridge.isLibraryLoaded
    override val unavailableReason: String get() = ReflexNativeBridge.loadError.ifBlank { "libharmony_reflex_engine.so not loaded" }

    override fun open(q4rfPath: String, numThreads: Int, maxCtx: Int, coreMask: Long, busPaceMaxTokS: Float, verifySha256: Boolean): Long =
        ReflexNativeBridge.nativeOpen(q4rfPath, numThreads, maxCtx, coreMask, busPaceMaxTokS, verifySha256)

    override fun reset(handle: Long) = ReflexNativeBridge.nativeReset(handle)
    override fun setBusPace(handle: Long, maxTokS: Float): Int = ReflexNativeBridge.nativeSetBusPace(handle, maxTokS)
    override fun setCoreAffinity(handle: Long, coreMask: Long): Long = ReflexNativeBridge.nativeSetCoreAffinity(handle, coreMask)
    override fun cancel(handle: Long) = ReflexNativeBridge.nativeCancel(handle)
    override fun clearCancel(handle: Long) = ReflexNativeBridge.nativeClearCancel(handle)
    override fun prefill(handle: Long, tokenIds: IntArray): Int = ReflexNativeBridge.nativePrefill(handle, tokenIds)
    override fun step(handle: Long, tokenId: Int, temperature: Float, topK: Int, topP: Float, seed: Long): Int =
        ReflexNativeBridge.nativeStep(handle, tokenId, temperature, topK, topP, seed)

    override fun generate(handle: Long, promptIds: IntArray, maxNewTokens: Int, temperature: Float, topK: Int, topP: Float, seed: Long): IntArray? =
        ReflexNativeBridge.nativeGenerate(handle, promptIds, maxNewTokens, temperature, topK, topP, seed)

    override fun getStatsJson(handle: Long): String = ReflexNativeBridge.nativeGetStatsJson(handle) ?: "{}"
    override fun close(handle: Long) = ReflexNativeBridge.nativeClose(handle)
    override fun slotCreate(handle: Long): Int = ReflexNativeBridge.nativeSlotCreate(handle)
    override fun slotReset(handle: Long, slotId: Int): Int = ReflexNativeBridge.nativeSlotReset(handle, slotId)
    override fun slotSelect(handle: Long, slotId: Int): Int = ReflexNativeBridge.nativeSlotSelect(handle, slotId)
    override fun slotDestroy(handle: Long, slotId: Int): Int = ReflexNativeBridge.nativeSlotDestroy(handle, slotId)
    override fun setTpsCap(handle: Long, maxTps: Float): Int = ReflexNativeBridge.nativeSetTpsCap(handle, maxTps)
    override fun routeIntentJson(
        handle: Long,
        promptIds: IntArray,
        routeTokenIds: IntArray,
        handleTokenIds: IntArray,
        enforceNoneForLocal: Boolean,
    ): String? = ReflexNativeBridge.nativeRouteIntentJson(handle, promptIds, routeTokenIds, handleTokenIds, enforceNoneForLocal)
}

/**
 * Fail-closed Tier-0 Reflex Kotlin engine wrapper (`libharmony_reflex_engine.so` + `.q4rf` weights).
 *
 * - Never crashes if `libharmony_reflex_engine.so` or a `.q4rf` model file is absent.
 * - Exposes dynamic LPDDR5X bus pacing (`20 tok/s` during HMX DiT, `12 tok/s` during VAE, `0` when idle)
 *   coupled to [HardwareLeaseState].
 * - Supports 1..4 resident slots, `< 1 ms` atomic cancel, and zero-alloc intent routing JSON.
 */
class ReflexNativeEngine(
    private val backend: ReflexBackend = NativeReflexBackend,
) {
    private val lock = Any()

    // Dedicated borrow-refcount monitor guarding `handle` so fast lock-free controls
    // (`cancel`, `clearCancel`, `applyTpsCap`) never block behind `generate()`, while
    // `closeLocked()` ALWAYS drains every active borrow before calling `backend.close(h)` (#242.1).
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val handleLock = Object()
    private var handle: Long = 0L
    private var activeHandleBorrows: Int = 0
    private var loadedModelPath: String = ""

    @Volatile
    var currentTpsCap: Float = ReflexBusPacingPolicy.IDLE_TPS_CAP
        private set

    val isLibraryAvailable: Boolean
        get() = backend.isAvailable

    val isReady: Boolean
        get() = synchronized(handleLock) { handle != 0L }

    private inline fun <T> withBorrowedHandle(defaultValue: T, block: (Long) -> T): T {
        val h = synchronized(handleLock) {
            val current = handle
            if (current == 0L) return defaultValue
            activeHandleBorrows++
            current
        }
        return try {
            block(h)
        } finally {
            synchronized(handleLock) {
                activeHandleBorrows--
                if (activeHandleBorrows == 0) {
                    handleLock.notifyAll()
                }
            }
        }
    }

    fun hasModelFile(q4rfFile: File?): Boolean =
        q4rfFile != null && q4rfFile.isFile && q4rfFile.length() > 0L && q4rfFile.name.endsWith(".q4rf", ignoreCase = true)

    fun openIfAvailable(
        q4rfFile: File?,
        numThreads: Int = 2,
        maxCtx: Int = 2048,
        coreMask: Long = 0L,
        busPaceMaxTokS: Float = currentTpsCap,
        verifySha256: Boolean = true,
    ): Boolean = synchronized(lock) {
        if (!backend.isAvailable || !hasModelFile(q4rfFile)) return@synchronized false
        val path = q4rfFile!!.absolutePath
        val alreadyOpen = synchronized(handleLock) { handle != 0L && loadedModelPath == path }
        if (alreadyOpen) return@synchronized true
        closeLocked()
        val safePace = if (busPaceMaxTokS.isNaN() || busPaceMaxTokS.isInfinite() || busPaceMaxTokS < 0f) {
            0.0f
        } else {
            busPaceMaxTokS
        }
        val opened = runCatching {
            backend.open(path, numThreads.coerceIn(1, 8), maxCtx.coerceIn(256, 8192), coreMask, safePace, verifySha256)
        }.getOrDefault(0L)
        if (opened == 0L) return@synchronized false
        synchronized(handleLock) {
            handle = opened
            loadedModelPath = path
        }
        currentTpsCap = safePace
        true
    }

    fun applyBusPacing(stage: ReflexBusPacingStage): Float {
        val cap = ReflexBusPacingPolicy.tpsCapFor(stage)
        applyTpsCap(cap)
        return cap
    }

    fun applyLeasePacing(leaseState: HardwareLeaseState, isVaePhase: Boolean = false): Float {
        val cap = ReflexBusPacingPolicy.tpsCapForLeaseState(leaseState, isVaePhase)
        applyTpsCap(cap)
        return cap
    }

    fun applyTpsCap(maxTps: Float): Boolean {
        val safeCap = if (maxTps.isNaN() || maxTps.isInfinite() || maxTps < 0f) 0f else maxTps
        currentTpsCap = safeCap
        return withBorrowedHandle(false) { h ->
            runCatching { backend.setTpsCap(h, safeCap) == 0 }.getOrDefault(false)
        }
    }

    fun createSlot(): Int = synchronized(lock) {
        val h = synchronized(handleLock) { handle }
        if (h == 0L) return@synchronized ERR_UNAVAILABLE
        runCatching { backend.slotCreate(h) }.getOrDefault(ERR_UNAVAILABLE)
    }

    fun selectSlot(slotId: Int): Boolean = synchronized(lock) {
        val h = synchronized(handleLock) { handle }
        if (h == 0L) return@synchronized false
        runCatching { backend.slotSelect(h, slotId) == 0 }.getOrDefault(false)
    }

    fun resetSlot(slotId: Int): Boolean = synchronized(lock) {
        val h = synchronized(handleLock) { handle }
        if (h == 0L) return@synchronized false
        runCatching { backend.slotReset(h, slotId) == 0 }.getOrDefault(false)
    }

    fun destroySlot(slotId: Int): Boolean = synchronized(lock) {
        val h = synchronized(handleLock) { handle }
        if (h == 0L) return@synchronized false
        runCatching { backend.slotDestroy(h, slotId) == 0 }.getOrDefault(false)
    }

    fun cancel() {
        withBorrowedHandle(Unit) { h ->
            runCatching { backend.cancel(h) }
        }
    }

    fun clearCancel() {
        withBorrowedHandle(Unit) { h ->
            runCatching { backend.clearCancel(h) }
        }
    }

    fun prefill(tokenIds: IntArray): Int = synchronized(lock) {
        val h = synchronized(handleLock) { handle }
        if (h == 0L || tokenIds.isEmpty()) return@synchronized ERR_UNAVAILABLE
        runCatching { backend.prefill(h, tokenIds) }.getOrDefault(ERR_UNAVAILABLE)
    }

    fun step(
        tokenId: Int,
        temperature: Float = 0.0f,
        topK: Int = 1,
        topP: Float = 1.0f,
        seed: Long = nextEntropySeed(),
    ): Int = synchronized(lock) {
        val h = synchronized(handleLock) { handle }
        if (h == 0L) return@synchronized ERR_UNAVAILABLE
        runCatching { backend.step(h, tokenId, temperature, topK, topP, seed) }.getOrDefault(ERR_UNAVAILABLE)
    }

    fun generate(
        promptIds: IntArray,
        maxNewTokens: Int = 32,
        temperature: Float = 0.0f,
        topK: Int = 1,
        topP: Float = 1.0f,
        seed: Long = nextEntropySeed(),
    ): IntArray? = synchronized(lock) {
        val h = synchronized(handleLock) { handle }
        if (h == 0L || promptIds.isEmpty() || maxNewTokens <= 0) return@synchronized null
        runCatching {
            backend.generate(h, promptIds, maxNewTokens.coerceIn(1, 512), temperature, topK, topP, seed)
        }.getOrNull()
    }

    fun routeIntentJson(
        promptIds: IntArray,
        routeTokenIds: IntArray,
        handleTokenIds: IntArray,
        enforceNoneForLocal: Boolean = true,
    ): String? = synchronized(lock) {
        val h = synchronized(handleLock) { handle }
        if (h == 0L || promptIds.isEmpty()) return@synchronized null
        runCatching {
            backend.routeIntentJson(h, promptIds, routeTokenIds, handleTokenIds, enforceNoneForLocal)
        }.getOrNull()
    }

    fun statsJson(): String = synchronized(lock) {
        val h = synchronized(handleLock) { handle }
        if (h == 0L) return@synchronized """{"available":${backend.isAvailable},"ready":false,"tps_cap":$currentTpsCap}"""
        runCatching { backend.getStatsJson(h) }.getOrDefault("{}")
    }

    fun close() {
        // Cooperatively abort any active generate() call BEFORE waiting on lock, safely borrowing
        // the native handle so a concurrent close() cannot free it mid-cancel().
        withBorrowedHandle(Unit) { h ->
            runCatching { backend.cancel(h) }
        }
        synchronized(lock) {
            closeLocked()
        }
    }

    private fun closeLocked() {
        val handleToClose = synchronized(handleLock) {
            val h = handle
            handle = 0L
            loadedModelPath = ""
            if (h == 0L) return
            var interrupted = false
            while (activeHandleBorrows > 0) {
                try {
                    handleLock.wait()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
            h
        }
        runCatching { backend.close(handleToClose) }
    }

    companion object {
        const val ERR_UNAVAILABLE: Int = -99
        private val entropyRng = SecureRandom()

        /**
         * Generates a live runtime entropy seed (`SecureRandom` XOR `System.nanoTime()`),
         * avoiding any fixed constant default seed while keeping explicit caller seeds deterministic.
         */
        fun nextEntropySeed(): Long {
            val mixed = entropyRng.nextLong() xor System.nanoTime()
            return if (mixed == 0L) 1L else mixed
        }
    }
}
