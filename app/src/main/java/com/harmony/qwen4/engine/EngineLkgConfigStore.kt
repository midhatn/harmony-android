// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import com.harmony.qwen4.data.HarmonyPreferences
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Classifies how an `:engine` run ended for 2-strike Last-Known-Good (LKG) rollback decisions.
 *
 * - [STARTUP_CRASH]: Native crash (`SIGSEGV`/`SIGABRT`) or early startup failure before the
 *   2-minute healthy uptime threshold — increments the strike counter.
 * - [LMKD_OR_EXTERNAL_KILL]: OS memory-pressure kill (`REASON_LOW_MEMORY`) or user/external kill —
 *   NEVER increments the config crash strike counter (handled separately by `EngineState` LMKD step-down).
 * - [HEALTHY_STOP]: Graceful user/idle stop.
 */
enum class EngineExitKind {
    HEALTHY_STOP,
    STARTUP_CRASH,
    LMKD_OR_EXTERNAL_KILL,
}

/**
 * Immutable, secret-free JSON-serializable snapshot of tunable [HarmonyEngineService.StartConfig]
 * parameters pinned as Last-Known-Good (LKG).
 *
 * Deliberately excludes ephemeral credentials (`apiKey`) and network bind coordinates (`bindHost`,
 * `port`, `localApiServerEnabled`) so restoring LKG tuning never clobbers live API Hub auth.
 */
data class EngineLkgConfigSnapshot(
    val modelPath: String,
    val engramPath: String,
    val tokenizerPath: String,
    val dflash2Path: String,
    val visionPath: String,
    val maxContext: Int,
    val ramBudgetMb: Int,
    val enableShortlist: Boolean,
    val moeTier2Mode: String,
    val forceCpuFallback: Boolean = false,
    val denseOverlayPath: String = "",
    val lmHeadW2Path: String = "",
    val prefixCacheRamSlots: Int = HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
    val moeTopK: Int = HarmonyPreferences.DEFAULT_MOE_TOP_K,
    val prefillGpuShare: Int = HarmonyPreferences.DEFAULT_PREFILL_GPU_SHARE,
    val stateCacheEnabled: Boolean = HarmonyPreferences.DEFAULT_STATE_CACHE_ENABLED,
    val stateCacheDir: String = "",
    val stateCacheMaxMb: Int = HarmonyPreferences.DEFAULT_STATE_CACHE_MAX_MB,
    val twoPassPrefillEnabled: Boolean = HarmonyPreferences.DEFAULT_TWO_PASS_PREFILL,
    val twoPassKSuper: Int = HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER,
    val v8ReflexFastpathEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_REFLEX_FASTPATH,
    val v8AutoEffortEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_AUTO_EFFORT,
    val v8NoiseGateEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_NOISE_GATE,
    val notesDbPath: String = "",
    val quranDbPath: String = "",
    val engramWarmseedPath: String = "",
    val frspecVocabPath: String = "",
    val expertPermPath: String = "",
    val expertProfilePath: String = "",
    val moeCacheMode: MoeCacheMode = HarmonyPreferences.DEFAULT_MOE_CACHE_MODE,
    val aceColdMissSkipEnabled: Boolean = HarmonyPreferences.DEFAULT_ACE_COLD_MISS_SKIP,
    val aceGspPath: String = "",
    val aceGspExpectedSha256: String = AceGspVerifier.EXPECTED_SHA256,
    val voiceHexagonNpuOffloadEnabled: Boolean = HarmonyPreferences.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD,
) {
    fun clearMissingOptionalSidecars(isFileAvailable: (String) -> Boolean): EngineLkgConfigSnapshot {
        fun keepIfPresent(path: String): String =
            if (path.isNotBlank() && isFileAvailable(path)) path else ""
        return copy(
            engramPath = keepIfPresent(engramPath),
            dflash2Path = keepIfPresent(dflash2Path),
            visionPath = keepIfPresent(visionPath),
            denseOverlayPath = keepIfPresent(denseOverlayPath),
            lmHeadW2Path = keepIfPresent(lmHeadW2Path),
            notesDbPath = keepIfPresent(notesDbPath),
            quranDbPath = keepIfPresent(quranDbPath),
            engramWarmseedPath = keepIfPresent(engramWarmseedPath),
            frspecVocabPath = keepIfPresent(frspecVocabPath),
            expertPermPath = keepIfPresent(expertPermPath),
            expertProfilePath = keepIfPresent(expertProfilePath),
            aceGspPath = keepIfPresent(aceGspPath),
        )
    }

    fun applyTo(requested: HarmonyEngineService.StartConfig): HarmonyEngineService.StartConfig =
        requested.copy(
            modelPath = modelPath,
            engramPath = engramPath,
            tokenizerPath = tokenizerPath,
            dflash2Path = dflash2Path,
            visionPath = visionPath,
            maxContext = maxContext,
            ramBudgetMb = ramBudgetMb,
            enableShortlist = enableShortlist,
            moeTier2Mode = moeTier2Mode,
            forceCpuFallback = forceCpuFallback,
            denseOverlayPath = denseOverlayPath,
            lmHeadW2Path = lmHeadW2Path,
            prefixCacheRamSlots = prefixCacheRamSlots,
            moeTopK = moeTopK,
            prefillGpuShare = prefillGpuShare,
            stateCacheEnabled = stateCacheEnabled,
            stateCacheDir = stateCacheDir,
            stateCacheMaxMb = stateCacheMaxMb,
            twoPassPrefillEnabled = twoPassPrefillEnabled,
            twoPassKSuper = twoPassKSuper,
            v8ReflexFastpathEnabled = v8ReflexFastpathEnabled,
            v8AutoEffortEnabled = v8AutoEffortEnabled,
            v8NoiseGateEnabled = v8NoiseGateEnabled,
            notesDbPath = notesDbPath,
            quranDbPath = quranDbPath,
            engramWarmseedPath = engramWarmseedPath,
            frspecVocabPath = frspecVocabPath,
            expertPermPath = expertPermPath,
            expertProfilePath = expertProfilePath,
            moeCacheMode = moeCacheMode,
            aceColdMissSkipEnabled = aceColdMissSkipEnabled,
            aceGspPath = aceGspPath,
            aceGspExpectedSha256 = aceGspExpectedSha256,
            voiceHexagonNpuOffloadEnabled = voiceHexagonNpuOffloadEnabled,
        )

    fun toJson(): JSONObject = JSONObject().apply {
        put("modelPath", modelPath)
        put("engramPath", engramPath)
        put("tokenizerPath", tokenizerPath)
        put("dflash2Path", dflash2Path)
        put("visionPath", visionPath)
        put("maxContext", maxContext)
        put("ramBudgetMb", ramBudgetMb)
        put("enableShortlist", enableShortlist)
        put("moeTier2Mode", moeTier2Mode)
        put("forceCpuFallback", forceCpuFallback)
        put("denseOverlayPath", denseOverlayPath)
        put("lmHeadW2Path", lmHeadW2Path)
        put("prefixCacheRamSlots", prefixCacheRamSlots)
        put("moeTopK", moeTopK)
        put("prefillGpuShare", prefillGpuShare)
        put("stateCacheEnabled", stateCacheEnabled)
        put("stateCacheDir", stateCacheDir)
        put("stateCacheMaxMb", stateCacheMaxMb)
        put("twoPassPrefillEnabled", twoPassPrefillEnabled)
        put("twoPassKSuper", twoPassKSuper)
        put("v8ReflexFastpathEnabled", v8ReflexFastpathEnabled)
        put("v8AutoEffortEnabled", v8AutoEffortEnabled)
        put("v8NoiseGateEnabled", v8NoiseGateEnabled)
        put("notesDbPath", notesDbPath)
        put("quranDbPath", quranDbPath)
        put("engramWarmseedPath", engramWarmseedPath)
        put("frspecVocabPath", frspecVocabPath)
        put("expertPermPath", expertPermPath)
        put("expertProfilePath", expertProfilePath)
        put("moeCacheMode", moeCacheMode.wire)
        put("aceColdMissSkipEnabled", aceColdMissSkipEnabled)
        put("aceGspPath", aceGspPath)
        put("aceGspExpectedSha256", aceGspExpectedSha256)
        put("voiceHexagonNpuOffloadEnabled", voiceHexagonNpuOffloadEnabled)
    }

    companion object {
        fun fromStartConfig(cfg: HarmonyEngineService.StartConfig): EngineLkgConfigSnapshot =
            EngineLkgConfigSnapshot(
                modelPath = cfg.modelPath,
                engramPath = cfg.engramPath,
                tokenizerPath = cfg.tokenizerPath,
                dflash2Path = cfg.dflash2Path,
                visionPath = cfg.visionPath,
                maxContext = cfg.maxContext,
                ramBudgetMb = cfg.ramBudgetMb,
                enableShortlist = cfg.enableShortlist,
                moeTier2Mode = cfg.moeTier2Mode,
                forceCpuFallback = cfg.forceCpuFallback,
                denseOverlayPath = cfg.denseOverlayPath,
                lmHeadW2Path = cfg.lmHeadW2Path,
                prefixCacheRamSlots = cfg.prefixCacheRamSlots,
                moeTopK = cfg.moeTopK,
                prefillGpuShare = cfg.prefillGpuShare,
                stateCacheEnabled = cfg.stateCacheEnabled,
                stateCacheDir = cfg.stateCacheDir,
                stateCacheMaxMb = cfg.stateCacheMaxMb,
                twoPassPrefillEnabled = cfg.twoPassPrefillEnabled,
                twoPassKSuper = cfg.twoPassKSuper,
                v8ReflexFastpathEnabled = cfg.v8ReflexFastpathEnabled,
                v8AutoEffortEnabled = cfg.v8AutoEffortEnabled,
                v8NoiseGateEnabled = cfg.v8NoiseGateEnabled,
                notesDbPath = cfg.notesDbPath,
                quranDbPath = cfg.quranDbPath,
                engramWarmseedPath = cfg.engramWarmseedPath,
                frspecVocabPath = cfg.frspecVocabPath,
                expertPermPath = cfg.expertPermPath,
                expertProfilePath = cfg.expertProfilePath,
                moeCacheMode = cfg.moeCacheMode,
                aceColdMissSkipEnabled = cfg.aceColdMissSkipEnabled,
                aceGspPath = cfg.aceGspPath,
                aceGspExpectedSha256 = cfg.aceGspExpectedSha256,
                voiceHexagonNpuOffloadEnabled = cfg.voiceHexagonNpuOffloadEnabled,
            )

        fun fromJson(obj: JSONObject?): EngineLkgConfigSnapshot? {
            if (obj == null) return null
            val modelPath = obj.optString("modelPath", "").trim()
            if (modelPath.isEmpty()) return null
            return EngineLkgConfigSnapshot(
                modelPath = modelPath,
                engramPath = obj.optString("engramPath", ""),
                tokenizerPath = obj.optString("tokenizerPath", ""),
                dflash2Path = obj.optString("dflash2Path", ""),
                visionPath = obj.optString("visionPath", ""),
                maxContext = obj.optInt("maxContext", HarmonyPreferences.DEFAULT_MAX_CONTEXT),
                ramBudgetMb = obj.optInt("ramBudgetMb", 4096),
                enableShortlist = obj.optBoolean("enableShortlist", true),
                moeTier2Mode = obj.optString("moeTier2Mode", "auto"),
                forceCpuFallback = obj.optBoolean("forceCpuFallback", false),
                denseOverlayPath = obj.optString("denseOverlayPath", ""),
                lmHeadW2Path = obj.optString("lmHeadW2Path", ""),
                prefixCacheRamSlots = obj.optInt("prefixCacheRamSlots", HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO),
                moeTopK = obj.optInt("moeTopK", HarmonyPreferences.DEFAULT_MOE_TOP_K),
                prefillGpuShare = obj.optInt("prefillGpuShare", HarmonyPreferences.DEFAULT_PREFILL_GPU_SHARE),
                stateCacheEnabled = obj.optBoolean("stateCacheEnabled", HarmonyPreferences.DEFAULT_STATE_CACHE_ENABLED),
                stateCacheDir = obj.optString("stateCacheDir", ""),
                stateCacheMaxMb = obj.optInt("stateCacheMaxMb", HarmonyPreferences.DEFAULT_STATE_CACHE_MAX_MB),
                twoPassPrefillEnabled = obj.optBoolean("twoPassPrefillEnabled", HarmonyPreferences.DEFAULT_TWO_PASS_PREFILL),
                twoPassKSuper = obj.optInt("twoPassKSuper", HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER),
                v8ReflexFastpathEnabled = obj.optBoolean("v8ReflexFastpathEnabled", HarmonyPreferences.DEFAULT_V8_REFLEX_FASTPATH),
                v8AutoEffortEnabled = obj.optBoolean("v8AutoEffortEnabled", HarmonyPreferences.DEFAULT_V8_AUTO_EFFORT),
                v8NoiseGateEnabled = obj.optBoolean("v8NoiseGateEnabled", HarmonyPreferences.DEFAULT_V8_NOISE_GATE),
                notesDbPath = obj.optString("notesDbPath", ""),
                quranDbPath = obj.optString("quranDbPath", ""),
                engramWarmseedPath = obj.optString("engramWarmseedPath", ""),
                frspecVocabPath = obj.optString("frspecVocabPath", ""),
                expertPermPath = obj.optString("expertPermPath", ""),
                expertProfilePath = obj.optString("expertProfilePath", ""),
                moeCacheMode = MoeCacheMode.fromWire(obj.optString("moeCacheMode", "")),
                aceColdMissSkipEnabled = obj.optBoolean("aceColdMissSkipEnabled", HarmonyPreferences.DEFAULT_ACE_COLD_MISS_SKIP),
                aceGspPath = obj.optString("aceGspPath", ""),
                aceGspExpectedSha256 = obj.optString("aceGspExpectedSha256", AceGspVerifier.EXPECTED_SHA256),
                voiceHexagonNpuOffloadEnabled = obj.optBoolean(
                    "voiceHexagonNpuOffloadEnabled",
                    HarmonyPreferences.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD,
                ),
            )
        }
    }
}

data class LkgLaunchResolution(
    val effectiveConfig: HarmonyEngineService.StartConfig,
    val usedLkgFallback: Boolean,
    val inSafeModeProbation: Boolean,
    val consecutiveStartupCrashes: Int,
    val reason: String,
)

data class LkgStoreState(
    val consecutiveStartupCrashes: Int = 0,
    val safeModeActive: Boolean = false,
    val probationActive: Boolean = false,
    val hasPinnedLkg: Boolean = false,
    val lastPinnedAtMs: Long = 0L,
    val lastFallbackReason: String = "",
)

/**
 * Standalone, atomic 2-strike Last-Known-Good (LKG) [HarmonyEngineService.StartConfig] store and
 * startup crash-pin guard ready for a minimal 3-line hook inside `HarmonyEngineService`:
 *
 * 1. `val resolved = lkgStore.prepareLaunch(requestedConfig)` before booting native engine.
 * 2. `lkgStore.onEngineHealthyHeartbeat()` on monitor loop ticks (pins the exact booted config and
 *    resets crash strikes once uninterrupted healthy uptime reaches [healthyUptimeMs] = `120_000 ms`).
 * 3. `lkgStore.recordEngineExit(kind)` when engine exits (`STARTUP_CRASH` increments strike counter;
 *    `LMKD_OR_EXTERNAL_KILL` never causes a false config rollback).
 */
class EngineLkgConfigStore(
    storageDir: File,
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val crashStrikeLimit: Int = DEFAULT_CRASH_STRIKE_LIMIT,
    val healthyUptimeMs: Long = DEFAULT_HEALTHY_UPTIME_MS,
    private val isPinnedModelAvailable: (String) -> Boolean = { path -> path.isNotBlank() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val onPersistError: (message: String, cause: Throwable?) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val stateFile = File(storageDir, STATE_FILENAME)
    private val tempFile = File(storageDir, "$STATE_FILENAME.tmp")

    private var loaded: Boolean = false
    private var consecutiveStartupCrashes: Int = 0
    private var safeModeActive: Boolean = false
    private var probationActive: Boolean = false
    private var pinnedLkg: EngineLkgConfigSnapshot? = null
    private var lastPinnedAtMs: Long = 0L
    private var lastFallbackReason: String = ""

    // Persisted cross-process boot metadata so Process 2 reconciling a historical crash of Process 1
    // knows whether Process 1 already reached healthy uptime (> 2 min) instead of computing uptime=0 (#200).
    private var lastBootStartedAtMs: Long = Long.MIN_VALUE
    private var lastBootStartedWallMs: Long = Long.MIN_VALUE
    private var lastBootMarkedHealthy: Boolean = false

    // In-flight boot session state (captures the EXACT config that booted, immune to later UI edits)
    private var activeBootStartedAtMs: Long = Long.MIN_VALUE
    private var activeBootCandidate: EngineLkgConfigSnapshot? = null
    private var activeBootWasFallback: Boolean = false
    private var activeBootPromotedHealthy: Boolean = false

    fun prepareLaunch(requested: HarmonyEngineService.StartConfig): LkgLaunchResolution = synchronized(lock) {
        ensureLoadedLocked()
        val nowMs = clockMs()

        val shouldFallback = consecutiveStartupCrashes >= crashStrikeLimit
        val effectiveConfig: HarmonyEngineService.StartConfig
        val usedFallback: Boolean
        val reason: String

        if (shouldFallback) {
            safeModeActive = true
            val lkg = pinnedLkg
            if (lkg != null &&
                isPinnedModelAvailable(lkg.modelPath) &&
                isPinnedModelAvailable(lkg.tokenizerPath)
            ) {
                effectiveConfig = lkg.clearMissingOptionalSidecars(isPinnedModelAvailable).applyTo(requested)
                usedFallback = true
                reason = REASON_TWO_STRIKE_LKG_FALLBACK
            } else {
                effectiveConfig = buildConservativeSafeConfig(requested)
                usedFallback = true
                reason = REASON_TWO_STRIKE_SAFE_DEFAULTS
            }
            lastFallbackReason = reason
        } else {
            effectiveConfig = requested
            usedFallback = false
            reason = if (probationActive) REASON_PROBATION_RETRY else REASON_NORMAL_LAUNCH
        }

        // Snapshot the exact config that is actually booting right now.
        activeBootStartedAtMs = nowMs
        activeBootCandidate = EngineLkgConfigSnapshot.fromStartConfig(effectiveConfig)
        activeBootWasFallback = usedFallback
        activeBootPromotedHealthy = false
        lastBootStartedAtMs = nowMs
        lastBootStartedWallMs = wallClockMs()
        lastBootMarkedHealthy = false
        persistLocked()

        LkgLaunchResolution(
            effectiveConfig = effectiveConfig,
            usedLkgFallback = usedFallback,
            inSafeModeProbation = usedFallback || probationActive,
            consecutiveStartupCrashes = consecutiveStartupCrashes,
            reason = reason,
        )
    }

    /**
     * Records a healthy engine heartbeat. Once uninterrupted uptime reaches [healthyUptimeMs]
     * (default `120_000 ms` / 2 minutes), resets startup crash strikes, clears Safe Mode, and pins
     * the exact booted config snapshot as Last-Known-Good.
     *
     * @return `true` on the tick that promotes/pins healthy state; `false` otherwise.
     */
    fun onEngineHealthyHeartbeat(isHealthy: Boolean = true): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        if (!isHealthy || activeBootStartedAtMs == Long.MIN_VALUE || activeBootPromotedHealthy) {
            return false
        }
        val nowMs = clockMs()
        if (nowMs < activeBootStartedAtMs) {
            // Defensive monotonic reset if clock went backwards in tests/emulators.
            activeBootStartedAtMs = nowMs
            return false
        }
        val uptimeMs = nowMs - activeBootStartedAtMs
        if (uptimeMs < healthyUptimeMs) return false

        val booted = activeBootCandidate
        val wasFallback = activeBootWasFallback
        consecutiveStartupCrashes = 0
        safeModeActive = false
        if (wasFallback) {
            // Fallback run succeeded cleanly for 2 min: keep existing LKG pinned (or pin safe
            // defaults if none existed yet) and put the next manual user retry on 2-min probation.
            if (pinnedLkg == null && booted != null) {
                pinnedLkg = booted
                lastPinnedAtMs = nowMs
            }
            probationActive = true
        } else {
            // Normal or probation boot succeeded cleanly for 2 min: promote as new LKG & clear probation!
            if (booted != null) {
                pinnedLkg = booted
                lastPinnedAtMs = nowMs
            }
            probationActive = false
            lastFallbackReason = ""
        }
        activeBootPromotedHealthy = true
        lastBootMarkedHealthy = true
        persistLocked()
        return true
    }

    /**
     * Records how the current (or previous process's historical) boot session terminated.
     *
     * - [EngineExitKind.STARTUP_CRASH] before [healthyUptimeMs] increments `consecutiveStartupCrashes`
     *   (or immediately re-trips [crashStrikeLimit] if the run was under post-recovery probation).
     * - Late crashes after persisted [lastBootMarkedHealthy] or `>= healthyUptimeMs` uptime are NOT
     *   misclassified as startup crashes during Process-2 historical exit reconciliation (`#200`).
     * - [EngineExitKind.LMKD_OR_EXTERNAL_KILL] never increments config crash strikes.
     * - [EngineExitKind.HEALTHY_STOP] promotes healthy reset if uptime already met [healthyUptimeMs].
     */
    fun recordEngineExit(
        kind: EngineExitKind,
        historicalExitWallTimestampMs: Long = Long.MIN_VALUE,
    ): LkgStoreState = synchronized(lock) {
        ensureLoadedLocked()
        val nowMs = clockMs()
        val isCrossProcessReconcile = activeBootStartedAtMs == Long.MIN_VALUE
        val wasMarkedHealthy = if (isCrossProcessReconcile) lastBootMarkedHealthy else activeBootPromotedHealthy
        val uptimeMs = when {
            !isCrossProcessReconcile && nowMs >= activeBootStartedAtMs -> nowMs - activeBootStartedAtMs
            isCrossProcessReconcile &&
                historicalExitWallTimestampMs != Long.MIN_VALUE &&
                lastBootStartedWallMs != Long.MIN_VALUE &&
                historicalExitWallTimestampMs >= lastBootStartedWallMs ->
                historicalExitWallTimestampMs - lastBootStartedWallMs
            isCrossProcessReconcile &&
                lastBootStartedAtMs != Long.MIN_VALUE &&
                nowMs >= lastBootStartedAtMs ->
                nowMs - lastBootStartedAtMs
            else -> 0L
        }

        when (kind) {
            EngineExitKind.STARTUP_CRASH -> {
                if (!wasMarkedHealthy && uptimeMs < healthyUptimeMs) {
                    consecutiveStartupCrashes = if (probationActive && !activeBootWasFallback) {
                        maxOf(consecutiveStartupCrashes + 1, crashStrikeLimit)
                    } else {
                        consecutiveStartupCrashes + 1
                    }
                    if (consecutiveStartupCrashes >= crashStrikeLimit) {
                        safeModeActive = true
                    }
                }
            }
            EngineExitKind.LMKD_OR_EXTERNAL_KILL -> {
                // External kills / LMKD OOM must NEVER falsely poison engine config strike count.
            }
            EngineExitKind.HEALTHY_STOP -> {
                if (!activeBootPromotedHealthy && activeBootStartedAtMs != Long.MIN_VALUE && uptimeMs >= healthyUptimeMs) {
                    onEngineHealthyHeartbeat(isHealthy = true)
                }
            }
        }

        activeBootStartedAtMs = Long.MIN_VALUE
        activeBootCandidate = null
        activeBootWasFallback = false
        activeBootPromotedHealthy = false
        lastBootStartedAtMs = Long.MIN_VALUE
        lastBootStartedWallMs = Long.MIN_VALUE
        lastBootMarkedHealthy = false
        persistLocked()
        snapshotStateLocked()
    }

    fun readState(): LkgStoreState = synchronized(lock) {
        ensureLoadedLocked()
        snapshotStateLocked()
    }

    fun peekPinnedLkg(): EngineLkgConfigSnapshot? = synchronized(lock) {
        ensureLoadedLocked()
        pinnedLkg
    }

    fun clear() = synchronized(lock) {
        loaded = true
        consecutiveStartupCrashes = 0
        safeModeActive = false
        probationActive = false
        pinnedLkg = null
        lastPinnedAtMs = 0L
        lastFallbackReason = ""
        activeBootStartedAtMs = Long.MIN_VALUE
        activeBootCandidate = null
        activeBootWasFallback = false
        activeBootPromotedHealthy = false
        lastBootStartedAtMs = Long.MIN_VALUE
        lastBootStartedWallMs = Long.MIN_VALUE
        lastBootMarkedHealthy = false
        runCatching { stateFile.delete() }
        runCatching { tempFile.delete() }
    }

    private fun snapshotStateLocked(): LkgStoreState = LkgStoreState(
        consecutiveStartupCrashes = consecutiveStartupCrashes,
        safeModeActive = safeModeActive,
        probationActive = probationActive,
        hasPinnedLkg = pinnedLkg != null,
        lastPinnedAtMs = lastPinnedAtMs,
        lastFallbackReason = lastFallbackReason,
    )

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!stateFile.isFile) return
        runCatching {
            val raw = stateFile.readText(Charsets.UTF_8)
            val json = JSONObject(raw)
            val rawVersion = json.opt("version")
            val version = when (rawVersion) {
                is Int -> rawVersion
                is Long -> if (rawVersion in Int.MIN_VALUE..Int.MAX_VALUE) rawVersion.toInt() else -1
                else -> -1
            }
            if (version != SCHEMA_VERSION) {
                throw IllegalStateException(
                    "Unsupported LKG schema version: $rawVersion (expected $SCHEMA_VERSION)",
                )
            }
            consecutiveStartupCrashes = json.optInt("consecutiveStartupCrashes", 0).coerceAtLeast(0)
            safeModeActive = json.optBoolean("safeModeActive", false)
            probationActive = json.optBoolean("probationActive", false)
            lastPinnedAtMs = json.optLong("lastPinnedAtMs", 0L).coerceAtLeast(0L)
            lastFallbackReason = json.optString("lastFallbackReason", "")
            pinnedLkg = EngineLkgConfigSnapshot.fromJson(json.optJSONObject("pinnedLkg"))
            lastBootStartedAtMs = json.optLong("lastBootStartedAtMs", Long.MIN_VALUE)
            lastBootStartedWallMs = json.optLong("lastBootStartedWallMs", Long.MIN_VALUE)
            lastBootMarkedHealthy = json.optBoolean("lastBootMarkedHealthy", false)
        }.onFailure { err ->
            logWarn("Failed to load LKG state from ${stateFile.name}; resetting to clean defaults: ${err.message}", err)
            // Corrupt JSON or unsupported schema version fails closed to clean defaults without crashing startup.
            consecutiveStartupCrashes = 0
            safeModeActive = false
            probationActive = false
            pinnedLkg = null
            lastPinnedAtMs = 0L
            lastFallbackReason = ""
            lastBootStartedAtMs = Long.MIN_VALUE
            lastBootStartedWallMs = Long.MIN_VALUE
            lastBootMarkedHealthy = false
        }
    }

    private fun persistLocked(): Boolean {
        return try {
            stateFile.parentFile?.mkdirs()
            val obj = JSONObject().apply {
                put("version", SCHEMA_VERSION)
                put("consecutiveStartupCrashes", consecutiveStartupCrashes)
                put("safeModeActive", safeModeActive)
                put("probationActive", probationActive)
                put("lastPinnedAtMs", lastPinnedAtMs)
                put("lastFallbackReason", lastFallbackReason)
                put("lastBootStartedAtMs", lastBootStartedAtMs)
                put("lastBootStartedWallMs", lastBootStartedWallMs)
                put("lastBootMarkedHealthy", lastBootMarkedHealthy)
                pinnedLkg?.let { put("pinnedLkg", it.toJson()) }
            }
            val payloadBytes = obj.toString().toByteArray(Charsets.UTF_8)
            FileOutputStream(tempFile).use { fos ->
                fos.write(payloadBytes)
                fos.flush()
                fos.fd.sync()
            }
            val moved = try {
                Files.move(
                    tempFile.toPath(),
                    stateFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                true
            } catch (_: AtomicMoveNotSupportedException) {
                try {
                    Files.move(
                        tempFile.toPath(),
                        stateFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                    true
                } catch (moveErr: Throwable) {
                    logWarn("Atomic move fallback failed for ${stateFile.name}: ${moveErr.message}", moveErr)
                    false
                }
            } catch (moveErr: Throwable) {
                if (tempFile.renameTo(stateFile)) {
                    true
                } else {
                    logWarn(
                        "Atomic rename failed for ${stateFile.name}; preserving prior LKG file: ${moveErr.message}",
                        moveErr,
                    )
                    false
                }
            }
            if (!moved) {
                runCatching { tempFile.delete() }
                onPersistError(
                    "Atomic rename failed for ${stateFile.name}",
                    IOException("Could not atomically replace ${stateFile.name}"),
                )
                return false
            }
            true
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            val msg = "Failed to persist LKG state to ${stateFile.name}: ${t.message ?: t::class.java.simpleName}"
            logWarn(msg, t)
            onPersistError(msg, t)
            false
        }
    }

    private fun logWarn(message: String, cause: Throwable? = null) {
        runCatching {
            if (cause != null) {
                android.util.Log.w(LOG_TAG, message, cause)
            } else {
                android.util.Log.w(LOG_TAG, message)
            }
        }
    }

    companion object {
        private const val LOG_TAG: String = "EngineLkgConfigStore"
        const val SCHEMA_VERSION: Int = 1
        const val STATE_FILENAME: String = "last_known_good_engine_cfg.json"
        const val DEFAULT_CRASH_STRIKE_LIMIT: Int = 2
        const val DEFAULT_HEALTHY_UPTIME_MS: Long = 120_000L // 2 minutes

        const val REASON_NORMAL_LAUNCH: String = "normal"
        const val REASON_PROBATION_RETRY: String = "probation_retry"
        const val REASON_TWO_STRIKE_LKG_FALLBACK: String = "two_strike_lkg_fallback"
        const val REASON_TWO_STRIKE_SAFE_DEFAULTS: String = "two_strike_safe_defaults"

        /**
         * Conservative fallback profile applied when 2 startup crashes occur before any LKG
         * config has ever been pinned.
         */
        fun buildConservativeSafeConfig(
            requested: HarmonyEngineService.StartConfig,
        ): HarmonyEngineService.StartConfig = requested.copy(
            dflash2Path = "",
            denseOverlayPath = "",
            lmHeadW2Path = "",
            moeCacheMode = MoeCacheMode.LOSSLESS,
            aceColdMissSkipEnabled = false,
            prefillGpuShare = HarmonyPreferences.DEFAULT_PREFILL_GPU_SHARE,
            moeTopK = HarmonyPreferences.DEFAULT_MOE_TOP_K,
            twoPassPrefillEnabled = false,
            stateCacheEnabled = false,
            v8ReflexFastpathEnabled = false,
            voiceHexagonNpuOffloadEnabled = false,
        )
    }
}
