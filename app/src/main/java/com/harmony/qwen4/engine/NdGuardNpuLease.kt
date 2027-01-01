// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.os.PowerManager
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Distinct hardware accelerator tenants competing for Qualcomm Hexagon CDSP / HMX / VTCM
 * ownership across Harmony's multimodal pillars.
 */
enum class NpuTenant(
    val wire: String,
    val isPrimary: Boolean,
) {
    LLM_ENGINE("llm_engine", isPrimary = true),
    IMAGE_DIT("image_dit", isPrimary = true),
    OCR_HMX("ocr_hmx", isPrimary = false),
    VOICE_NPU("voice_npu", isPrimary = false),
    PROBE("probe", isPrimary = false);

    companion object {
        fun fromWire(raw: String?): NpuTenant? {
            val cleaned = raw?.trim().orEmpty()
            if (cleaned.isEmpty()) return null
            return entries.firstOrNull { it.wire.equals(cleaned, ignoreCase = true) }
        }
    }
}

/**
 * Structured cross-process NDGuard state parsed from `:engine` broadcast JSON so `:app`
 * (`WaraqaOcrService`, `HtpLifecycleGuardService`, `HarmonyViewModel`) enforces single-owner
 * Hexagon isolation across separate Android process JVMs.
 */
data class NdGuardRemoteState(
    val owner: NpuTenant?,
    val epoch: Long,
    val thermalStatus: Int?,
    val consecutiveLongPrompts: Int?,
    val lastRevokeReason: String = "",
)

/**
 * Clean-room NDGuard (`arXiv:2612.40881`) edge-NPU nondeterminism & thermal contention risk tier.
 *
 * Mobile NPUs (Snapdragon Hexagon HMX) exhibit silent greedy-decoding nondeterminism under
 * thermal pressure or back-to-back / multi-tenant HMX workload contention. Enforcing a single
 * owner and elevating risk on thermal/burst spikes isolates HMX pipelines cleanly.
 */
enum class NdGuardRiskLevel(val wire: String) {
    /** Cool silicon and single-owner isolation; safe for all NPU tenants. */
    NOMINAL("nominal"),

    /** Moderate heat or back-to-back long prompts; block opportunistic secondary NPU tenants. */
    ELEVATED("elevated"),

    /** Severe thermal pressure; block all secondary tenants and flag deterministic CPU fallback. */
    HIGH_CONTENTION("high_contention"),

    /** API 29+ THERMAL_STATUS_CRITICAL+ reached; pre-emptively unload HTP/CDSP immediately. */
    CRITICAL_UNLOAD("critical_unload"),
}

/**
 * Monotonically fenced lease token proving exclusive Hexagon NPU ownership for [tenant].
 * Releasing a stale token whose [leaseId] or [epoch] no longer matches is a safe no-op.
 */
data class NpuLeaseToken(
    val leaseId: Long,
    val epoch: Long,
    val tenant: NpuTenant,
    val acquiredAtElapsedMs: Long,
)

/**
 * Result of attempting to acquire exclusive Hexagon NPU ownership from [NdGuardNpuLease].
 */
data class NpuLeaseAcquireResult(
    val granted: Boolean,
    val token: NpuLeaseToken? = null,
    val activeOwner: NpuTenant? = null,
    val riskLevel: NdGuardRiskLevel = NdGuardRiskLevel.NOMINAL,
    val reason: String = "",
)

/**
 * Immutable telemetry snapshot exported by [NdGuardNpuLease] for diagnostics & unit tests.
 */
data class NdGuardSnapshot(
    val owner: NpuTenant? = null,
    val activeLeaseId: Long = 0L,
    val epoch: Long = 0L,
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val riskLevel: NdGuardRiskLevel = NdGuardRiskLevel.NOMINAL,
    val consecutiveLongPrompts: Int = 0,
    val forceDeterministicCpuFallback: Boolean = false,
    val shouldPreemptUnload: Boolean = false,
    val lastRevokeReason: String = "",
)

/**
 * Clean-room single-owner Hexagon NPU lease guard + thermal-contention risk gate inspired by
 * `NDGuard` (`arXiv:2612.40881`).
 *
 * Hard invariants:
 * 1. **Strict single-owner mutual exclusion:** At most ONE [NpuTenant] owns Hexagon HMX/VTCM at
 *    any instant. Competing tenants fail closed (`granted = false`) instead of overlapping FastRPC
 *    sessions or sharing GPU+NPU memory buffers concurrently.
 * 2. **Monotonic epoch fencing:** Every preemption/revocation increments [epoch]; a late release
 *    by a revoked tenant can NEVER release a newer owner's lease.
 * 3. **Thermal & burst nondeterminism gating:**
 *    - `thermalStatus >= THERMAL_STATUS_CRITICAL` (API 29+) elevates to [NdGuardRiskLevel.CRITICAL_UNLOAD],
 *      blocks all new NPU acquisitions, and signals pre-emptive HTP teardown.
 *    - `thermalStatus >= THERMAL_STATUS_SEVERE` elevates to [NdGuardRiskLevel.HIGH_CONTENTION],
 *      blocks secondary NPU tenants (`OCR_HMX`, `VOICE_NPU`, `PROBE`), and flags
 *      [NdGuardSnapshot.forceDeterministicCpuFallback] for determinism-sensitive paths.
 *    - Rapid back-to-back long prompts (`>= LONG_PROMPT_TOKEN_THRESHOLD` within
 *      `BACK_TO_BACK_WINDOW_MS`) under `MODERATE+` heat elevate to [NdGuardRiskLevel.ELEVATED]
 *      and block opportunistic secondary NPU tenants while keeping the primary tenant isolated.
 */
class NdGuardNpuLease(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    private val longPromptTokenThreshold: Int = DEFAULT_LONG_PROMPT_TOKEN_THRESHOLD,
    private val backToBackWindowMs: Long = DEFAULT_BACK_TO_BACK_WINDOW_MS,
) {
    private val lock = Any()
    private val leaseCounter = AtomicLong(0L)

    private var currentToken: NpuLeaseToken? = null
    private val currentReleaseCallbacks = ArrayList<() -> Unit>()
    private var remotePrimaryOwner: NpuTenant? = null
    private var remotePrimaryEpoch: Long = 0L
    private var epoch: Long = 0L
    private var thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var lastLongPromptAtMs: Long = Long.MIN_VALUE
    private var consecutiveLongPrompts: Int = 0
    private var lastRevokeReason: String = ""

    fun isIdle(): Boolean = synchronized(lock) {
        currentToken == null && remotePrimaryOwner == null
    }

    fun isOwnedBy(tenant: NpuTenant): Boolean = synchronized(lock) {
        currentToken?.tenant == tenant || remotePrimaryOwner == tenant
    }

    fun isTokenActive(token: NpuLeaseToken?): Boolean {
        if (token == null) return false
        return synchronized(lock) {
            val active = currentToken ?: return@synchronized false
            active.leaseId == token.leaseId && active.epoch == token.epoch
        }
    }

    /**
     * Returns `true` ONLY when no local OR remote (`:engine`) NPU tenant holds the lease AND the
     * current NDGuard risk level allows opportunistic secondary NPU offload (e.g., Hybrid HMX OCR).
     */
    fun canAcquireSecondary(nowMs: Long = clockMs()): Boolean = synchronized(lock) {
        if (currentToken != null || remotePrimaryOwner != null) return@synchronized false
        val risk = computeRiskLevelLocked(nowMs)
        risk == NdGuardRiskLevel.NOMINAL
    }

    /**
     * Attempts to acquire exclusive single-owner NPU access for [tenant].
     * Re-entrant calls by the SAME [tenant] fail closed unless [allowSameTenantReacquire] is true
     * (in which case the active token is returned without issuing a duplicate concurrent lease).
     */
    fun tryAcquire(
        tenant: NpuTenant,
        onRevoke: (() -> Unit)? = null,
        allowSameTenantReacquire: Boolean = false,
        nowMs: Long = clockMs(),
    ): NpuLeaseAcquireResult = synchronized(lock) {
        val risk = computeRiskLevelLocked(nowMs)
        val effectiveOwner = currentToken?.tenant ?: remotePrimaryOwner
        if (risk == NdGuardRiskLevel.CRITICAL_UNLOAD) {
            return@synchronized NpuLeaseAcquireResult(
                granted = false,
                activeOwner = effectiveOwner,
                riskLevel = risk,
                reason = "thermal_critical_npu_blocked",
            )
        }
        if (!tenant.isPrimary && risk != NdGuardRiskLevel.NOMINAL) {
            return@synchronized NpuLeaseAcquireResult(
                granted = false,
                activeOwner = effectiveOwner,
                riskLevel = risk,
                reason = "ndguard_secondary_blocked_${risk.wire}",
            )
        }
        val remoteOwner = remotePrimaryOwner
        if (remoteOwner != null) {
            return@synchronized NpuLeaseAcquireResult(
                granted = false,
                activeOwner = remoteOwner,
                riskLevel = risk,
                reason = "npu_owned_by_remote_${remoteOwner.wire}",
            )
        }
        val active = currentToken
        if (active != null) {
            if (allowSameTenantReacquire && active.tenant == tenant) {
                if (onRevoke != null && currentReleaseCallbacks.none { it === onRevoke }) {
                    if (currentReleaseCallbacks.size < MAX_CHAINED_REVOKE_CALLBACKS) {
                        currentReleaseCallbacks.add(onRevoke)
                    }
                }
                return@synchronized NpuLeaseAcquireResult(
                    granted = true,
                    token = active,
                    activeOwner = active.tenant,
                    riskLevel = risk,
                    reason = "reacquired_same_tenant",
                )
            }
            return@synchronized NpuLeaseAcquireResult(
                granted = false,
                activeOwner = active.tenant,
                riskLevel = risk,
                reason = "npu_owned_by_${active.tenant.wire}",
            )
        }

        val nextEpoch = ++epoch
        val token = NpuLeaseToken(
            leaseId = leaseCounter.incrementAndGet(),
            epoch = nextEpoch,
            tenant = tenant,
            acquiredAtElapsedMs = nowMs,
        )
        currentToken = token
        currentReleaseCallbacks.clear()
        if (onRevoke != null) {
            currentReleaseCallbacks.add(onRevoke)
        }
        NpuLeaseAcquireResult(
            granted = true,
            token = token,
            activeOwner = tenant,
            riskLevel = risk,
            reason = "granted",
        )
    }

    /**
     * Releases [token] if and only if it still matches the active `(leaseId, epoch)`.
     * Returns `true` when the active lease was released, `false` for stale/already-revoked tokens.
     */
    fun release(token: NpuLeaseToken?): Boolean {
        if (token == null) return false
        return synchronized(lock) {
            val active = currentToken ?: return@synchronized false
            if (active.leaseId != token.leaseId || active.epoch != token.epoch) {
                return@synchronized false
            }
            currentToken = null
            currentReleaseCallbacks.clear()
            true
        }
    }

    /**
     * Releases the active lease ONLY if currently held by [tenant].
     */
    fun releaseIfOwnedBy(tenant: NpuTenant): Boolean = synchronized(lock) {
        if (currentToken?.tenant != tenant) return@synchronized false
        currentToken = null
        currentReleaseCallbacks.clear()
        true
    }

    /**
     * Cooperatively revokes any active local or mirrored NPU lease, advances the monotonic [epoch]
     * fence, and invokes the owner's teardown callback(s) OUTSIDE the monitor lock to prevent deadlock.
     */
    fun preemptAndRevoke(reason: String): NpuTenant? {
        val revokedTenant: NpuTenant?
        val callbacks: List<() -> Unit>
        synchronized(lock) {
            revokedTenant = currentToken?.tenant ?: remotePrimaryOwner
            callbacks = if (currentReleaseCallbacks.isEmpty()) emptyList() else ArrayList(currentReleaseCallbacks)
            currentToken = null
            currentReleaseCallbacks.clear()
            remotePrimaryOwner = null
            remotePrimaryEpoch = 0L
            epoch++
            lastRevokeReason = reason.trim().ifBlank { "preempted" }
        }
        for (cb in callbacks) {
            runCatching { cb.invoke() }
        }
        return revokedTenant
    }

    /**
     * Mirrors authoritative `:engine` process NPU ownership, thermal status, and burst state into
     * the `:app` process singleton so [WaraqaOcrService] and [HtpLifecycleGuardService] observe
     * real cross-process single-owner state instead of an isolated empty JVM singleton.
     *
     * When a remote primary tenant (`LLM_ENGINE` / `IMAGE_DIT`) becomes active while a local
     * secondary tenant (`OCR_HMX` / `VOICE_NPU`) holds a lease in `:app`, the secondary tenant is
     * immediately revoked outside the lock.
     *
     * Unfenced broadcasts (`remoteEpoch <= 0L`) are rejected once a fenced epoch
     * (`remotePrimaryEpoch > 0L`) has been observed, preventing delayed progress broadcasts from
     * clobbering newer `:engine` ownership state (#329).
     */
    fun syncFromRemoteProcess(
        remoteOwner: NpuTenant?,
        remoteEpoch: Long = 0L,
        remoteThermalStatus: Int? = null,
        remoteConsecutiveLongPrompts: Int? = null,
        remoteRevokeReason: String? = null,
        nowMs: Long = clockMs(),
    ): NdGuardSnapshot {
        var secondaryRevokeCallbacks: List<() -> Unit> = emptyList()
        val snap = synchronized(lock) {
            if (remoteThermalStatus != null &&
                ThermalCoolingHysteresis.isKnownAndroidThermalStatus(remoteThermalStatus)
            ) {
                thermalStatus = remoteThermalStatus
            }
            if (remoteConsecutiveLongPrompts != null && remoteConsecutiveLongPrompts > consecutiveLongPrompts) {
                consecutiveLongPrompts = remoteConsecutiveLongPrompts
                lastLongPromptAtMs = nowMs
            }
            val ownerAccepted: Boolean
            if (remoteOwner == null) {
                val epochAllowed = if (remotePrimaryEpoch > 0L) {
                    remoteEpoch >= remotePrimaryEpoch
                } else {
                    remoteEpoch >= 0L
                }
                ownerAccepted = epochAllowed
                if (epochAllowed) {
                    remotePrimaryOwner = null
                    if (remoteEpoch > 0L) {
                        remotePrimaryEpoch = remoteEpoch
                    }
                }
            } else {
                // Accept monotonically advancing fenced epochs or fresh :engine restart
                // (epoch restarted >= 1 while mirror is idle). Reject unfenced remoteEpoch <= 0L
                // whenever a fenced remotePrimaryEpoch > 0L is already established (#329).
                val epochAllowed = if (remotePrimaryEpoch > 0L) {
                    remoteEpoch > 0L && (remotePrimaryOwner == null || remoteEpoch >= remotePrimaryEpoch)
                } else {
                    remoteEpoch >= 0L
                }
                ownerAccepted = epochAllowed
                if (epochAllowed) {
                    remotePrimaryOwner = remoteOwner
                    if (remoteEpoch > 0L) {
                        remotePrimaryEpoch = remoteEpoch
                    }
                    // Preempt any local secondary NPU tenant in :app when :engine takes primary ownership.
                    val localActive = currentToken
                    if (localActive != null && !localActive.tenant.isPrimary) {
                        secondaryRevokeCallbacks = if (currentReleaseCallbacks.isEmpty()) {
                            emptyList()
                        } else {
                            ArrayList(currentReleaseCallbacks)
                        }
                        currentToken = null
                        currentReleaseCallbacks.clear()
                        epoch++
                        lastRevokeReason = "preempted_by_remote_${remoteOwner.wire}"
                    }
                }
            }
            if (ownerAccepted && !remoteRevokeReason.isNullOrBlank()) {
                lastRevokeReason = remoteRevokeReason.trim()
            }
            buildSnapshotLocked(nowMs)
        }
        for (cb in secondaryRevokeCallbacks) {
            runCatching { cb.invoke() }
        }
        return snap
    }

    /**
     * Clears any mirrored `:engine` ownership when `:engine` stops or dies unexpectedly.
     */
    fun clearRemoteProcessMirror(
        reason: String = "remote_engine_stopped",
        nowMs: Long = clockMs(),
    ): NdGuardSnapshot = synchronized(lock) {
        remotePrimaryOwner = null
        remotePrimaryEpoch = 0L
        if (reason.isNotBlank()) {
            lastRevokeReason = reason.trim()
        }
        buildSnapshotLocked(nowMs)
    }

    /**
     * Serializes the live NDGuard snapshot into an `:engine` state broadcast [JSONObject].
     */
    fun writeSnapshotToJson(
        target: JSONObject,
        nowMs: Long = clockMs(),
    ) {
        val snap = snapshot(nowMs)
        target.put(JSON_KEY_OWNER, snap.owner?.wire.orEmpty())
        target.put(JSON_KEY_EPOCH, snap.epoch)
        target.put(JSON_KEY_THERMAL, snap.thermalStatus)
        target.put(JSON_KEY_RISK, snap.riskLevel.wire)
        target.put(JSON_KEY_LONG_PROMPTS, snap.consecutiveLongPrompts)
        if (snap.lastRevokeReason.isNotEmpty()) {
            target.put(JSON_KEY_REVOKE_REASON, snap.lastRevokeReason)
        }
    }

    /**
     * Parses `:engine`'s `ACTION_ENGINE_STATE_BROADCAST` JSON payload and mirrors it into this
     * process's [NdGuardNpuLease]. Returns `null` if [jsonStr] is invalid JSON.
     */
    fun syncFromStateBroadcastJson(
        jsonStr: String,
        nowMs: Long = clockMs(),
    ): NdGuardSnapshot? {
        val parsed = parseRemoteStateFromJson(jsonStr) ?: return null
        return syncFromRemoteProcess(
            remoteOwner = parsed.owner,
            remoteEpoch = parsed.epoch,
            remoteThermalStatus = parsed.thermalStatus,
            remoteConsecutiveLongPrompts = parsed.consecutiveLongPrompts,
            remoteRevokeReason = parsed.lastRevokeReason,
            nowMs = nowMs,
        )
    }

    /**
     * Updates live OS thermal status (API 29+ `PowerManager.THERMAL_STATUS_*`) and returns the
     * updated [NdGuardSnapshot]. Ignores unknown/out-of-range vendor status codes.
     */
    fun onThermalStatusChanged(
        newStatus: Int,
        nowMs: Long = clockMs(),
    ): NdGuardSnapshot = synchronized(lock) {
        if (ThermalCoolingHysteresis.isKnownAndroidThermalStatus(newStatus)) {
            thermalStatus = newStatus
        }
        buildSnapshotLocked(nowMs)
    }

    /**
     * Records a completed or starting NPU inference turn so back-to-back long prompts under
     * thermal load trigger NDGuard single-owner isolation (`ELEVATED` risk tier).
     */
    fun recordInferenceTurn(
        promptTokens: Int,
        nowMs: Long = clockMs(),
    ): NdGuardSnapshot = synchronized(lock) {
        val safeTokens = promptTokens.coerceAtLeast(0)
        if (safeTokens >= longPromptTokenThreshold) {
            val withinWindow = lastLongPromptAtMs != Long.MIN_VALUE &&
                nowMs >= lastLongPromptAtMs &&
                (nowMs - lastLongPromptAtMs) <= backToBackWindowMs
            consecutiveLongPrompts = if (withinWindow) consecutiveLongPrompts + 1 else 1
            lastLongPromptAtMs = nowMs
        } else if (lastLongPromptAtMs != Long.MIN_VALUE &&
            (nowMs < lastLongPromptAtMs || (nowMs - lastLongPromptAtMs) > backToBackWindowMs)
        ) {
            consecutiveLongPrompts = 0
        }
        buildSnapshotLocked(nowMs)
    }

    fun snapshot(nowMs: Long = clockMs()): NdGuardSnapshot = synchronized(lock) {
        buildSnapshotLocked(nowMs)
    }

    fun resetForTest() = synchronized(lock) {
        currentToken = null
        currentReleaseCallbacks.clear()
        remotePrimaryOwner = null
        remotePrimaryEpoch = 0L
        epoch = 0L
        thermalStatus = PowerManager.THERMAL_STATUS_NONE
        lastLongPromptAtMs = Long.MIN_VALUE
        consecutiveLongPrompts = 0
        lastRevokeReason = ""
    }

    private fun computeRiskLevelLocked(nowMs: Long): NdGuardRiskLevel {
        if (thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) {
            return NdGuardRiskLevel.CRITICAL_UNLOAD
        }
        if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            return NdGuardRiskLevel.HIGH_CONTENTION
        }
        val burstActive = consecutiveLongPrompts >= BACK_TO_BACK_LONG_PROMPT_COUNT &&
            lastLongPromptAtMs != Long.MIN_VALUE &&
            nowMs >= lastLongPromptAtMs &&
            (nowMs - lastLongPromptAtMs) <= backToBackWindowMs
        if (thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE || burstActive) {
            return NdGuardRiskLevel.ELEVATED
        }
        return NdGuardRiskLevel.NOMINAL
    }

    private fun buildSnapshotLocked(nowMs: Long): NdGuardSnapshot {
        val risk = computeRiskLevelLocked(nowMs)
        return NdGuardSnapshot(
            owner = currentToken?.tenant ?: remotePrimaryOwner,
            activeLeaseId = currentToken?.leaseId ?: 0L,
            epoch = maxOf(epoch, remotePrimaryEpoch),
            thermalStatus = thermalStatus,
            riskLevel = risk,
            consecutiveLongPrompts = consecutiveLongPrompts,
            forceDeterministicCpuFallback = risk == NdGuardRiskLevel.HIGH_CONTENTION ||
                risk == NdGuardRiskLevel.CRITICAL_UNLOAD,
            shouldPreemptUnload = risk == NdGuardRiskLevel.CRITICAL_UNLOAD,
            lastRevokeReason = lastRevokeReason,
        )
    }

    companion object {
        const val DEFAULT_LONG_PROMPT_TOKEN_THRESHOLD: Int = 2_048
        const val DEFAULT_BACK_TO_BACK_WINDOW_MS: Long = 30_000L
        const val BACK_TO_BACK_LONG_PROMPT_COUNT: Int = 2
        const val MAX_CHAINED_REVOKE_CALLBACKS: Int = 64

        const val JSON_KEY_OWNER: String = "ndguard_owner"
        const val JSON_KEY_EPOCH: String = "ndguard_epoch"
        const val JSON_KEY_THERMAL: String = "ndguard_thermal"
        const val JSON_KEY_RISK: String = "ndguard_risk"
        const val JSON_KEY_LONG_PROMPTS: String = "ndguard_long_prompts"
        const val JSON_KEY_REVOKE_REASON: String = "ndguard_revoke_reason"

        fun parseRemoteStateFromJson(jsonStr: String): NdGuardRemoteState? = runCatching {
            val obj = JSONObject(jsonStr)
            val hasExplicitOwner = obj.has(JSON_KEY_OWNER)
            val owner = if (hasExplicitOwner) {
                NpuTenant.fromWire(obj.optString(JSON_KEY_OWNER, ""))
            } else {
                // Backward-compatible fallback if broadcast omits explicit ndguard_owner:
                // treat local running engine (not attachedExternal) as LLM_ENGINE owner.
                val running = obj.optBoolean("running", false)
                val external = obj.optBoolean("attached_external", false)
                if (running && !external) NpuTenant.LLM_ENGINE else null
            }
            val epoch = if (obj.has(JSON_KEY_EPOCH)) obj.optLong(JSON_KEY_EPOCH, 0L).coerceAtLeast(0L) else 0L
            val thermal = if (obj.has(JSON_KEY_THERMAL)) obj.optInt(JSON_KEY_THERMAL, -1) else null
            val longPrompts = if (obj.has(JSON_KEY_LONG_PROMPTS)) {
                obj.optInt(JSON_KEY_LONG_PROMPTS, 0).coerceAtLeast(0)
            } else {
                null
            }
            val revokeReason = obj.optString(JSON_KEY_REVOKE_REASON, "")
            NdGuardRemoteState(
                owner = owner,
                epoch = epoch,
                thermalStatus = thermal,
                consecutiveLongPrompts = longPrompts,
                lastRevokeReason = revokeReason,
            )
        }.getOrNull()

        /** Process-wide single-owner Hexagon NPU lease guard (cross-process synced from `:engine`). */
        val shared: NdGuardNpuLease = NdGuardNpuLease()
    }
}
