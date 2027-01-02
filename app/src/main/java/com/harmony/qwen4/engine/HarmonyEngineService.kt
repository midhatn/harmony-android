// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.system.Os
import com.harmony.qwen4.MainActivity
import com.harmony.qwen4.R
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.LocalApiServerConfig
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.Q4pcCacheManager
import com.harmony.qwen4.models.SafZeroCopyByomMount
import com.harmony.qwen4.models.SafZeroCopyMountSession
import com.harmony.qwen4.service.HarmonyImageService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated `android:process=":engine"` Foreground Service (`specialUse`) hosting
 * `libharmony_engine.so` and its native C `127.0.0.1:8080/v1` OpenAI server.
 *
 * Android 15/16 & Play Store Survival Invariants:
 * - Adaptive monitor cadence: 1 s while actively generating (`busy == true`), dropping to
 *   30 s with diff-gated `NotificationManager.notify()` when idle (30x fewer wakeups).
 * - 15-minute Idle Auto-Unload (reset on every Harmony / Hermes / Termux request) with
 *   explicit opt-in `keepEngineLoaded` override.
 * - `ActivityManager.setProcessStateSummary()` breadcrumbs (`<= 128 B`) enabling `lmkd`
 *   OOM & probe-crash self-healing on next app start.
 * - Strict physical `MemTotal` virtual-RAM guard (immune to OEM RAM Plus / Memory Extension).
 * - Supports isolated `ACTION_PROBE` running `nativeProbeNpuFastRpc()` before downloading 21 GB.
 */
class HarmonyEngineService : Service() {

    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        handleUnexpectedStartupFailure(throwable)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineExceptionHandler)
    private var monitorJob: Job? = null
    private var startJob: Job? = null
    private var probeJob: Job? = null
    private var imageHandoffJob: Job? = null

    @Volatile
    private var lastStartConfig: StartConfig? = null

    @Volatile
    private var imageHandoffInProgress: Boolean = false

    @Volatile
    private var pendingLocalApiRebindAfterHandoff: Boolean = false

    private val stopping = AtomicBoolean(false)
    private val nativeStopDispatched = AtomicBoolean(false)
    private val q4pcMaintenanceInFlight = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private var activeSafMountSession: SafZeroCopyMountSession? = null
    private val generationFence = ServiceGenerationFence()
    private val wakeLockGracePolicy = BoundedWakeLockGracePolicy(
        graceWindowMs = TEARDOWN_WAKELOCK_GRACE_MS,
        activeTimeoutMs = WAKELOCK_TIMEOUT_MS,
    )
    private val lkgStoreLazy = lazy {
        EngineLkgConfigStore(
            storageDir = File(noBackupFilesDir, LKG_STORAGE_SUBDIR),
            isPinnedModelAvailable = { path ->
                SafZeroCopyByomMount.isPathAvailableForEngine(this@HarmonyEngineService, path)
            },
        )
    }

    private fun swapActiveSafMountSession(next: SafZeroCopyMountSession?): SafZeroCopyMountSession? =
        synchronized(lifecycleLock) {
            val prev = activeSafMountSession
            activeSafMountSession = next
            prev
        }

    private fun closeActiveSafMountSession() {
        swapActiveSafMountSession(null)?.close()
    }
    private val lkgHookLazy = lazy { EngineLkgSessionHook(lkgStoreLazy.value) }
    private val lkgHook: EngineLkgSessionHook
        get() = lkgHookLazy.value

    @Volatile
    private var activeLkgFallbackReason: String = ""

    @Volatile
    private var activeImageServiceMessenger: Messenger? = null

    private val powerLockMutex = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockAcquireElapsedMs: Long = 0L

    @Volatile
    private var lastWakeLockInGrace: Boolean = false
    private var wifiLock: WifiManager.WifiLock? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var thermalListenerExecutor: ExecutorService? = null

    @Volatile
    private var activeNpuLeaseToken: NpuLeaseToken? = null

    private fun releaseLlmNpuLease() {
        val tok = activeNpuLeaseToken
        activeNpuLeaseToken = null
        NdGuardNpuLease.shared.release(tok)
        NdGuardNpuLease.shared.releaseIfOwnedBy(NpuTenant.LLM_ENGINE)
    }

    private fun handleUnexpectedStartupFailure(t: Throwable) {
        runCatching {
            android.util.Log.e("HarmonyEngineService", "Engine coroutine failed unexpectedly", t)
        }
        if (!attachedExternal && HarmonyNative.safeIsRunning()) {
            runCatching { HarmonyNative.safeStopServer() }
        }
        releaseLlmNpuLease()
        closeActiveSafMountSession()
        if (lkgHookLazy.isInitialized()) {
            lkgHook.finishActiveBoot(EngineExitKind.STARTUP_CRASH)
        }
        if (!stopping.get()) {
            failAndStop(
                "Harmony Engine Error",
                t.message?.takeIf { it.isNotBlank() } ?: "Engine startup failed (${t::class.java.simpleName})",
            )
        }
    }

    private val thermalForwardLock = Any()

    @Volatile
    private var lastForwardedEngineThermalStatus: Int = Int.MIN_VALUE

    @Volatile
    private var activePort: Int = HarmonyPreferences.DEFAULT_PORT

    @Volatile
    private var activeLocalApiEnabled: Boolean = HarmonyPreferences.DEFAULT_LOCAL_API_SERVER_ENABLED

    @Volatile
    private var activeBindHost: String = "127.0.0.1"

    @Volatile
    private var activeApiKey: String = ""

    @Volatile
    private var activeModelLabel: String = "Standby"

    @Volatile
    private var keepLoaded: Boolean = false

    @Volatile
    private var apiHubKeepAwake: Boolean = false

    @Volatile
    private var attachedExternal: Boolean = false

    @Volatile
    private var lastError: String = ""

    private var lastNotifTitle: String = ""
    private var lastNotifText: String = ""
    private var lastNotifProgress: AgentNotificationProgress? = null

    private val healthClient: OkHttpClient by lazy {
        HarmonyApiClient.sharedBaseOkHttpClient.newBuilder()
            .connectTimeout(400, TimeUnit.MILLISECONDS)
            .readTimeout(400, TimeUnit.MILLISECONDS)
            .writeTimeout(400, TimeUnit.MILLISECONDS)
            .build()
    }

    private val localTrimClient = HarmonyApiClient()

    /**
     * `:engine`-process-local memory pressure & HyperOS no-regrow-churn controller.
     * Receives Android `Service.onTrimMemory(level)` callbacks and proactive `/proc/meminfo`
     * (`MemAvailable` + `SwapFree`) monitor ticks even when the `:app` UI Activity is backgrounded.
     */
    private val serviceMemoryPressureController = MemoryPressureController(
        scope = scope,
        onExecuteElasticTrim = { level, reason ->
            dispatchEngineMemoryTrimAsync(level, reason)
        },
    )

    // Live Binder handle exposed to :app so HarmonyViewModel receives immediate IBinder.DeathRecipient /
    // onServiceDisconnected / onBindingDied callbacks if :engine crashes or is killed live ([P1-4]).
    private val clientMonitorBinder: IBinder = Binder()

    override fun onBind(intent: Intent?): IBinder = clientMonitorBinder

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        registerThermalListener()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            serviceMemoryPressureController.onTrimMemory(level)
        }
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        serviceMemoryPressureController.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    private fun dispatchEngineMemoryTrimAsync(level: ElasticTrimLevel, reason: String) {
        if (attachedExternal || imageHandoffInProgress || !HarmonyNative.safeIsRunning()) return
        val port = activePort
        val key = activeApiKey
        scope.launch {
            recordProcessBreadcrumb("phase=TRIM;lvl=${level.wire};r=${reason.take(24)}")
            val trimWire = when (level) {
                ElasticTrimLevel.CRITICAL_RELEASE -> "critical"
                ElasticTrimLevel.MODERATE_KV -> "moderate"
                else -> "moderate"
            }
            if (level == ElasticTrimLevel.CRITICAL_RELEASE || level == ElasticTrimLevel.MODERATE_KV) {
                localTrimClient.shrinkEngineElastic(port = port, apiKey = key)
            }
            localTrimClient.trimEngineMemory(port = port, apiKey = key, level = trimWire)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val expectedGen = intent.getLongExtra(
                    EXTRA_EXPECTED_GENERATION,
                    ServiceGenerationFence.UNFENCED_GENERATION,
                )
                stopEngineAndSelf(expectedGeneration = expectedGen)
                return START_NOT_STICKY
            }
            ACTION_PROBE -> {
                runIsolatedFastRpcProbe()
                return START_NOT_STICKY
            }
            ACTION_RUN_IMAGE_GENERATION,
            ACTION_RUN_EPHEMERAL_STAGE,
            -> {
                runEphemeralStageJob(intent)
                return START_NOT_STICKY
            }
            ACTION_CANCEL_IMAGE_GENERATION,
            ACTION_CANCEL_EPHEMERAL_STAGE,
            -> {
                cancelActiveImageHandoff()
                return START_NOT_STICKY
            }
            ACTION_SET_API_HUB_KEEP_AWAKE -> {
                val enabled = intent.getBooleanExtra(EXTRA_API_HUB_KEEP_AWAKE, false)
                apiHubKeepAwake = enabled
                val running = HarmonyNative.safeIsRunning() || attachedExternal
                syncPowerLocks(
                    busy = if (running) HarmonyNative.safeIsBusy() else false,
                    lanMode = activeBindHost != "127.0.0.1",
                    engineRunning = running,
                )
                return START_NOT_STICKY
            }
            ACTION_RECONFIGURE_LOCAL_API -> {
                handleReconfigureLocalApi(intent)
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val cfg = StartConfig.fromIntent(intent, this)
                synchronized(lifecycleLock) {
                    stopping.set(false)
                    nativeStopDispatched.set(false)
                    pendingLocalApiRebindAfterHandoff = false
                    synchronized(powerLockMutex) {
                        wakeLockGracePolicy.reset()
                    }
                    generationFence.nextGeneration()
                    lastStartConfig = cfg
                    activePort = cfg.port
                    activeLocalApiEnabled = cfg.localApiServerEnabled
                    activeBindHost = cfg.bindHost
                    activeApiKey = cfg.apiKey
                    activeModelLabel = File(cfg.modelPath).name.ifBlank { "Qwen4-35B-A3B" }
                    keepLoaded = cfg.keepEngineLoaded
                    apiHubKeepAwake = intent?.getBooleanExtra(EXTRA_API_HUB_KEEP_AWAKE, false) ?: false
                    lastError = ""

                    enterForeground(
                        title = "Harmony Engine Starting…",
                        text = "1/4 Preparing NPU runtime • ${cfg.bindHost}:${cfg.port}/v1",
                        progress = AgentNotificationProgress(currentStep = 1, totalSteps = 4, stageLabel = "Preparing NPU runtime"),
                    )
                    launchEngine(cfg)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleReconfigureLocalApi(intent: Intent) {
        val enabled = intent.getBooleanExtra(
            EXTRA_LOCAL_API_ENABLED,
            HarmonyPreferences.DEFAULT_LOCAL_API_SERVER_ENABLED,
        )
        val lanAccess = intent.getBooleanExtra(
            EXTRA_LOCAL_API_LAN_ACCESS,
            LocalApiServerConfig.DEFAULT_LAN_ACCESS,
        )
        val port = intent.getIntExtra(EXTRA_PORT, activePort)
            .coerceIn(LocalApiServerConfig.MIN_PORT, LocalApiServerConfig.MAX_PORT)
        val rawKey = intent.getStringExtra(EXTRA_API_KEY) ?: ""
        val cfg = LocalApiServerConfig(
            enabled = enabled,
            lanAccessEnabled = lanAccess,
            port = port,
            bearerToken = rawKey,
        )
        val err = LocalApiServerConfig.validateForStart(cfg)
        if (err != null) {
            broadcastState(
                running = HarmonyNative.safeIsRunning() || attachedExternal,
                attached = attachedExternal,
                error = err,
            )
            return
        }
        val newBindHost = cfg.effectiveBindHost
        val newPort = cfg.safePort
        val newApiKey = cfg.effectiveServiceApiKey
        val changed = enabled != activeLocalApiEnabled ||
            newBindHost != activeBindHost ||
            newPort != activePort ||
            newApiKey != activeApiKey

        activeLocalApiEnabled = enabled
        activeBindHost = newBindHost
        activePort = newPort
        activeApiKey = newApiKey
        val updatedStart = lastStartConfig?.copy(
            bindHost = newBindHost,
            port = newPort,
            apiKey = newApiKey,
            localApiServerEnabled = enabled,
        )
        if (updatedStart != null) {
            lastStartConfig = updatedStart
        }

        val startInFlight = startJob?.isActive == true
        val nativeRunning = HarmonyNative.safeIsRunning()
        val running = nativeRunning || attachedExternal
        syncPowerLocks(
            busy = if (running) HarmonyNative.safeIsBusy() else false,
            lanMode = newBindHost != "127.0.0.1",
            engineRunning = running,
        )
        if (imageHandoffInProgress) {
            if (changed) {
                pendingLocalApiRebindAfterHandoff = true
            }
            return
        }
        if (!changed || (!nativeRunning && !startInFlight) || attachedExternal || updatedStart == null) {
            val lanWarn = LocalApiServerConfig.formatLanNotificationWarning(
                bindHost = newBindHost,
                lanIpv4 = ApiHubConfig.discoverLocalLanIpv4(),
                port = newPort,
            )
            if (running) {
                updateNotificationIfChanged(
                    title = "$activeModelLabel • Reconfigured",
                    text = if (lanWarn != null) "⚠ $lanWarn" else "$newBindHost:$newPort/v1",
                )
            }
            return
        }

        val prevStartJob = startJob
        prevStartJob?.cancel()
        monitorJob?.cancel()
        startJob = scope.launch {
            try {
                prevStartJob?.cancelAndJoin()
                currentCoroutineContext().ensureActive()
                if (lkgHookLazy.isInitialized()) {
                    lkgHook.finishActiveBoot(EngineExitKind.HEALTHY_STOP)
                }
                generationFence.nextGeneration()
                recordProcessBreadcrumb("phase=RECONFIG_API;host=$newBindHost;port=$newPort")
                updateNotificationIfChanged(
                    title = "$activeModelLabel • Reconfiguring API…",
                    text = "Rebinding $newBindHost:$newPort/v1…",
                )
                broadcastState(running = false, loadStage = "Rebinding local API ($newBindHost:$newPort)…")
                HarmonyNative.safeStopServer()
                releaseLlmNpuLease()
                closeActiveSafMountSession()
                currentCoroutineContext().ensureActive()
                runEngineStartup(updatedStart)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                handleUnexpectedStartupFailure(t)
            }
        }
    }

    private fun runIsolatedFastRpcProbe() {
        probeJob?.cancel()
        probeJob = scope.launch {
            recordProcessBreadcrumb("phase=PROBE;step=extract")
            val skel = DspSkelExtractor.extractIfNeeded(this@HarmonyEngineService)
            recordProcessBreadcrumb("phase=PROBE;arch=${skel.selectedArch ?: "cpu"}")
            val json = HarmonyNative.safeProbeNpuFastRpc(if (skel.skelPresent) skel.dspDirPath else "")
            recordProcessBreadcrumb("phase=PROBE_DONE;arch=${skel.selectedArch ?: "cpu"}")
            val b = Intent(ACTION_PROBE_RESULT_BROADCAST).apply {
                setPackage(packageName)
                putExtra(EXTRA_PROBE_JSON, json)
            }
            sendBroadcast(b)
            if (!HarmonyNative.safeIsRunning() && !attachedExternal) {
                stopSelf()
            }
        }
    }

    private fun launchEngine(cfg: StartConfig) {
        val prevStartJob = startJob
        startJob = scope.launch {
            try {
                prevStartJob?.cancelAndJoin()
                runEngineStartup(cfg)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                handleUnexpectedStartupFailure(t)
            }
        }
    }

    private suspend fun runEngineStartup(cfg: StartConfig) {
        currentCoroutineContext().ensureActive()
        if (stopping.get()) return
        // Serialize behind any in-flight native teardown from a prior Stop/onDestroy in the warm :engine process.
        awaitInFlightNativeStop()
        // Stop any live native server strictly BEFORE closing SAF /proc/self/fd/<N> descriptors (#242.2).
        if (HarmonyNative.safeIsRunning()) {
            if (lkgHookLazy.isInitialized()) {
                lkgHook.finishActiveBoot(EngineExitKind.HEALTHY_STOP)
            }
            runCatching { HarmonyNative.safeStopServer() }
            releaseLlmNpuLease()
        }
        closeActiveSafMountSession()
        currentCoroutineContext().ensureActive()
        if (stopping.get()) return
        // 1. Validate LAN security invariant
        val bindErr = HarmonyPreferences.validateBindConfig(cfg.bindHost, cfg.apiKey)
        if (bindErr != null) {
            failAndStop("Harmony Engine Blocked", bindErr)
            return
        }

        // 2. 400 ms health probe: attach cleanly if Termux / adb shell server is already live
        val externalHealth = probeLoopbackHealth(cfg.port)
        currentCoroutineContext().ensureActive()
        if (externalHealth != null && !HarmonyNative.safeIsRunning()) {
            attachedExternal = true
            activeLkgFallbackReason = ""
            activeModelLabel = externalHealth.modelProfile.ifBlank { "External Daemon" }
            recordProcessBreadcrumb("phase=ATTACHED_EXTERNAL;port=${cfg.port}")
            updateNotificationIfChanged(
                title = "Harmony Attached (External) • $activeModelLabel",
                text = "127.0.0.1:${cfg.port}/v1 • MemAvail ${externalHealth.memAvailMb.toInt()} MiB",
            )
            broadcastState(running = true, attached = true, loadStage = "4/4 Ready (External)")
            startMonitorLoop(startedGeneration = generationFence.currentGeneration())
            requestTileRefresh()
            return
        }

        // 2b. Reconcile any unhandled native :engine crash exits into EngineLkgConfigStore and
        // resolve the effective launch config (2 consecutive startup crashes pin LKG for probation).
        reconcileHistoricalEngineExitsForLkg()
        val lkgResolution = lkgHook.beginLaunch(cfg)
        val launchCfg = lkgResolution.effectiveConfig
        lastStartConfig = launchCfg
        activeModelLabel = SafZeroCopyByomMount.displayNameForPath(
            launchCfg.modelPath,
            fallback = activeModelLabel,
        )
        activeLkgFallbackReason = if (lkgResolution.usedLkgFallback) lkgResolution.reason else ""
        if (lkgResolution.usedLkgFallback) {
            recordProcessBreadcrumb("phase=LKG_FALLBACK;r=${lkgResolution.reason.take(28)}")
            runCatching {
                android.util.Log.w(
                    "HarmonyEngineService",
                    "Pinned LKG fallback active after ${lkgResolution.consecutiveStartupCrashes} startup crashes (${lkgResolution.reason})",
                )
            }
        }

        // 3. Stage 1/4: Extract matching Hexagon DSP skeleton atomically (0644)
        currentCoroutineContext().ensureActive()
        recordProcessBreadcrumb("phase=EXTRACT_SKEL")
        broadcastState(running = false, loadStage = "1/4 Extracting Hexagon NPU…")
        val skel = DspSkelExtractor.extractIfNeeded(this@HarmonyEngineService)
        currentCoroutineContext().ensureActive()

        // 4. Verify required model & tokenizer files exist (and mount any zero-copy SAF content://
        //    BYOM slots in-process as read-only /proc/self/fd/<N> paths with fail-closed validation!)
        val mountOutcome = SafZeroCopyMountSession.mountForStartConfig(
            context = this@HarmonyEngineService,
            cfg = launchCfg,
        )
        val mountSession = when (mountOutcome) {
            is SafZeroCopyMountSession.MountOutcome.Ready -> mountOutcome.session
            is SafZeroCopyMountSession.MountOutcome.Failed -> {
                lkgHook.finishActiveBoot(EngineExitKind.LMKD_OR_EXTERNAL_KILL)
                failAndStop(mountOutcome.title, mountOutcome.message)
                return
            }
        }
        swapActiveSafMountSession(mountSession)?.close()
        activeModelLabel = mountSession.modelDisplayName.ifBlank { activeModelLabel }
        if (mountSession.mountedSlotCount > 0) {
            runCatching {
                android.util.Log.i(
                    "HarmonyEngineService",
                    "Zero-copy SAF BYOM mounted ${mountSession.mountedSlotCount} slot(s) read-only for $activeModelLabel",
                )
            }
        }

        // 5. Stage 2/4: Physical MemTotal + MemAvailable preflight (immune to OEM virtual RAM;
        // automatically enables 8 GB elastic tier cap <= 3.0 GiB without any extra user buttons!)
        var enteredNativeStart = false
        val preflightRecommendedRamBudgetMb: Int
        val effectiveDspDir: String
        val initialThermalStatus: Int
        val pmPreStart: PowerManager?
        val rc: Int
        try {
            recordProcessBreadcrumb("phase=PREFLIGHT")
            broadcastState(running = false, loadStage = "2/4 Mapping DMA-BUF…")
            serviceMemoryPressureController.advanceEpoch()
            val memInfo = MemoryGuard.readPhysicalMemInfo(this@HarmonyEngineService)
            val preflight = MemoryGuard.evaluatePreflight(
                memAvailMb = memInfo.memAvailMb,
                modelBytes = mountSession.modelBytes,
                requestedBudgetMb = launchCfg.ramBudgetMb,
                memTotalMb = memInfo.memTotalMb,
                swapTotalMb = memInfo.swapTotalMb,
                allow8GbElasticMode = true,
            )
            if (!preflight.allowed) {
                closeActiveSafMountSession()
                lkgHook.finishActiveBoot(EngineExitKind.LMKD_OR_EXTERNAL_KILL)
                failAndStop("Harmony RAM Guard", preflight.reason)
                return
            }
            preflightRecommendedRamBudgetMb = preflight.recommendedRamBudgetMb
            val effectiveMaxContext = if (
                DeviceMemoryTierPolicy.classifyRamTier(memInfo.memTotalMb) == DeviceRamTier.TIER_8GB
            ) {
                launchCfg.maxContext.coerceAtMost(DeviceMemoryTierPolicy.EIGHT_GB_DEFAULT_MAX_CONTEXT)
            } else {
                launchCfg.maxContext
            }

            // 6. Stage 3/4: Start native C11 Hexagon / ARM64 engine & loopback HTTP server
            val dspDir = if (!launchCfg.forceCpuFallback && skel.skelPresent) skel.dspDirPath else ""
            recordProcessBreadcrumb("phase=LOAD_WEIGHTS;budget=$preflightRecommendedRamBudgetMb;arch=${skel.selectedArch ?: "cpu"}")
            updateNotificationIfChanged(
                title = "Loading $activeModelLabel…",
                text = "3/4 Loading Qwen4 weights… ($preflightRecommendedRamBudgetMb MiB budget)",
                progress = AgentNotificationProgress(currentStep = 3, totalSteps = 4, stageLabel = "Loading weights"),
            )
            broadcastState(running = false, loadStage = "3/4 Loading Qwen4 weights…")

            attachedExternal = false
            // Android 16 FGS-only Q4PC maintenance: migrate legacy cacheDir/q4state -> noBackupFilesDir/q4pc_v2,
            // sweep orphan *.tmp & >14d TTL entries, and enforce StatFs backpressure before engine startup.
            runCatching { Q4pcCacheManager.migrateAndCleanLegacyCaches(noBackupFilesDir, cacheDir) }
            val (availBytes, totalBytes) = Q4pcCacheManager.queryStorageStats(noBackupFilesDir)
            var effectiveCfg = launchCfg
            if (launchCfg.stateCacheEnabled && launchCfg.stateCacheDir.isNotBlank()) {
                val stateDirFile = File(launchCfg.stateCacheDir)
                val maint = runCatching {
                    Q4pcCacheManager.maintainCacheDir(
                        q4pcDir = stateDirFile,
                        availableBytes = availBytes,
                        totalStorageBytes = totalBytes,
                    )
                }.getOrNull()
                if (maint?.pauseDiskWrites == true) {
                    effectiveCfg = launchCfg.copy(stateCacheEnabled = false, stateCacheDir = "")
                } else {
                    runCatching { stateDirFile.mkdirs() }
                    val effectiveMaxMb = maint?.let { (it.effectiveCapBytes / (1024L * 1024L)).toInt() }
                        ?.takeIf { it > 0 } ?: launchCfg.stateCacheMaxMb
                    effectiveCfg = launchCfg.copy(stateCacheMaxMb = minOf(launchCfg.stateCacheMaxMb, effectiveMaxMb))
                }
            }
            // Apply V1.1 / v0.4.0 engine knobs cleanly via Os.setenv/unsetenv before nativeStartServer (0 JNI ABI breaks!)
            currentCoroutineContext().ensureActive()
            if (stopping.get()) {
                closeActiveSafMountSession()
                return
            }
            // NDGuard pre-start single-owner NPU & API 29+ thermal gate BEFORE initializing Hexagon DSP:
            // fail closed on THERMAL_STATUS_CRITICAL (never start HTP), or fall back to CPU if another tenant owns HMX.
            pmPreStart = getSystemService(Context.POWER_SERVICE) as? PowerManager
            initialThermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pmPreStart != null) {
                runCatching { pmPreStart.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
            } else {
                PowerManager.THERMAL_STATUS_NONE
            }
            val npuGate = evaluatePreStartNpuGate(
                requestedDspDir = dspDir,
                thermalStatus = initialThermalStatus,
                npuLease = NdGuardNpuLease.shared,
            )
            if (!npuGate.allowStart) {
                closeActiveSafMountSession()
                lkgHook.finishActiveBoot(EngineExitKind.HEALTHY_STOP)
                failAndStop(npuGate.failureTitle, npuGate.failureMessage)
                return
            }
            activeNpuLeaseToken = npuGate.token
            effectiveDspDir = npuGate.effectiveDspDir
            if (effectiveDspDir.isNotEmpty()) {
                broadcastState(running = false, loadStage = "3/4 Loading Qwen4 weights…")
            }
            val vkCachePath = PrivateShaderCacheProvisioner.provisionVulkanPipelineCacheFilePath(this@HarmonyEngineService)
            val flashKvDir = PrivateShaderCacheProvisioner.provisionFlashKvCacheDir(this@HarmonyEngineService)
            applyV11Environment(
                effectiveCfg,
                memInfo.memTotalMb,
                vulkanPipelineCachePath = vkCachePath,
                flashKvCacheDirPath = flashKvDir,
            )
            enteredNativeStart = true
            rc = HarmonyNative.safeStartServer(
                modelPath = mountSession.resolvedModelPath,
                engramPath = mountSession.resolvedEngramPath,
                tokenizerPath = mountSession.resolvedTokenizerPath,
                dflash2Path = mountSession.resolvedDflash2Path,
                visionPath = mountSession.resolvedVisionPath,
                dspLibDir = effectiveDspDir,
                bindHost = launchCfg.bindHost,
                port = launchCfg.port,
                apiKey = launchCfg.apiKey,
                maxContext = effectiveMaxContext,
                ramBudgetMb = preflightRecommendedRamBudgetMb,
                enableShortlist = if (launchCfg.enableShortlist) 1 else 0,
                moeTier2Mode = launchCfg.moeTier2Mode,
            )
        } catch (t: Throwable) {
            if (enteredNativeStart && HarmonyNative.safeIsRunning()) {
                runCatching { HarmonyNative.safeStopServer() }
            }
            releaseLlmNpuLease()
            closeActiveSafMountSession()
            if (t is CancellationException && lkgHookLazy.isInitialized()) {
                lkgHook.finishActiveBoot(EngineExitKind.HEALTHY_STOP)
            }
            throw t
        }

        if (!currentCoroutineContext().isActive || stopping.get()) {
            releaseLlmNpuLease()
            lkgHook.finishActiveBoot(EngineExitKind.HEALTHY_STOP)
            if (rc == 0 || HarmonyNative.safeIsRunning()) {
                HarmonyNative.safeStopServer()
            }
            closeActiveSafMountSession()
            currentCoroutineContext().ensureActive()
            return
        }

        if (rc != 0) {
            closeActiveSafMountSession()
            releaseLlmNpuLease()
            lkgHook.finishActiveBoot(EngineExitKind.STARTUP_CRASH)
            val nativeErr = HarmonyNative.nativeLoadError
            val telemetryErr = runCatching {
                EngineTelemetry.fromJson(
                    HarmonyNative.safeGetTelemetryJson(),
                    fallbackPort = launchCfg.port,
                    fallbackHost = launchCfg.bindHost,
                ).errorMsg.trim()
            }.getOrDefault("")
            val msg = formatStartupFailureMessage(
                rc = rc,
                nativeLoadError = nativeErr,
                telemetryErrorMsg = telemetryErr,
            )
            failAndStop("Harmony Engine Error", msg)
            return
        }

        currentCoroutineContext().ensureActive()
        recordProcessBreadcrumb(
            "phase=RUNNING;budget=$preflightRecommendedRamBudgetMb;arch=${if (effectiveDspDir.isNotEmpty()) skel.selectedArch ?: "cpu" else "cpu"}",
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pmPreStart != null) {
            val postThermal = runCatching { pmPreStart.currentThermalStatus }.getOrDefault(initialThermalStatus)
            forwardSerenoEffectiveThermalStatus(postThermal, force = true)
            NdGuardNpuLease.shared.onThermalStatusChanged(postThermal)
        }

        broadcastState(running = true, attached = false, loadStage = "4/4 Ready")
        startMonitorLoop(startedGeneration = generationFence.currentGeneration())
        requestTileRefresh()
    }

    private fun reconcileHistoricalEngineExitsForLkg() {
        runCatching {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val storageDir = File(noBackupFilesDir, LKG_STORAGE_SUBDIR).apply { mkdirs() }
            val wmFile = File(storageDir, LKG_EXIT_WATERMARK_FILENAME)
            val lastTs = runCatching { wmFile.readText(Charsets.UTF_8).trim().toLong() }.getOrDefault(0L)
            val engineProc = "$packageName:engine"
            val exits = am.getHistoricalProcessExitReasons(packageName, 0, 12).map { info ->
                HistoricalEngineExit(
                    processName = info.processName.orEmpty(),
                    reason = info.reason,
                    timestampMs = info.timestamp,
                )
            }
            val nextTs = lkgHook.reconcileHistoricalExits(
                exits = exits,
                engineProcessName = engineProc,
                lastHandledTimestampMs = lastTs,
            )
            if (nextTs > lastTs) {
                wmFile.writeText(nextTs.toString(), Charsets.UTF_8)
            }
        }
    }

    private fun failAndStop(title: String, message: String) {
        lastError = message
        recordProcessBreadcrumb("phase=ERROR;title=${title.take(32)}")
        releaseWakeLock()
        releaseWifiLock()
        broadcastState(running = false, error = message)
        requestTileRefresh()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startMonitorLoop(startedGeneration: Long = generationFence.currentGeneration()) {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var lastActivityElapsedMs = SystemClock.elapsedRealtime()
            var lastTotalReqs = -1L

            while (isActive) {
                if (imageHandoffInProgress) {
                    syncPowerLocks(busy = true, lanMode = false)
                    delay(BUSY_POLL_INTERVAL_MS)
                    continue
                }
                val busy: Boolean
                if (attachedExternal) {
                    val h = probeLoopbackHealth(activePort)
                    if (h == null) {
                        stopEngineAndSelf(expectedGeneration = startedGeneration)
                        break
                    }
                    busy = h.busy
                    if (busy || (h.totalRequests > lastTotalReqs && lastTotalReqs >= 0L)) {
                        lastActivityElapsedMs = SystemClock.elapsedRealtime()
                    }
                    lastTotalReqs = h.totalRequests
                    syncPowerLocks(busy = busy, lanMode = activeBindHost != "127.0.0.1")
                    val memMb = MemoryGuard.readMemAvailableMb(this@HarmonyEngineService)
                    updateNotificationIfChanged(
                        title = "$activeModelLabel • ${if (busy) "Generating" else "Ready"} (External)",
                        text = "127.0.0.1:$activePort/v1 • MemAvail $memMb MiB",
                    )
                } else {
                    if (!HarmonyNative.safeIsRunning()) {
                        if (!stopping.get()) {
                            lkgHook.finishActiveBoot(EngineExitKind.STARTUP_CRASH)
                        }
                        if (lastError.isBlank()) lastError = "Engine stopped."
                        stopEngineAndSelf(expectedGeneration = startedGeneration)
                        break
                    }
                    if (lkgHook.onHealthyHeartbeat(isHealthy = true)) {
                        activeLkgFallbackReason = ""
                        recordProcessBreadcrumb("phase=LKG_PINNED")
                    }
                    busy = HarmonyNative.safeIsBusy()
                    syncPowerLocks(busy = busy, lanMode = activeBindHost != "127.0.0.1")

                    val tel = EngineTelemetry.fromJson(
                        HarmonyNative.safeGetTelemetryJson(),
                        fallbackPort = activePort,
                        fallbackHost = activeBindHost,
                    )
                    val pollRawThermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val pmPoll = getSystemService(Context.POWER_SERVICE) as? PowerManager
                        runCatching { pmPoll?.currentThermalStatus }.getOrNull() ?: PowerManager.THERMAL_STATUS_NONE
                    } else {
                        PowerManager.THERMAL_STATUS_NONE
                    }
                    forwardSerenoEffectiveThermalStatus(pollRawThermal, force = false)
                    if (busy || (tel.totalRequests > lastTotalReqs && lastTotalReqs >= 0L)) {
                        lastActivityElapsedMs = SystemClock.elapsedRealtime()
                    }
                    lastTotalReqs = tel.totalRequests

                    // 15-minute Idle Auto-Unload (monotonic clock, immune to NTP/timezone jumps)
                    val idleElapsedMs = SystemClock.elapsedRealtime() - lastActivityElapsedMs
                    if (!keepLoaded && !busy && idleElapsedMs >= IDLE_AUTO_UNLOAD_MS) {
                        runCatching {
                            val (availB, totalB) = Q4pcCacheManager.queryStorageStats(noBackupFilesDir)
                            Q4pcCacheManager.maintainCacheDir(
                                q4pcDir = Q4pcCacheManager.canonicalCacheDir(this@HarmonyEngineService),
                                availableBytes = availB,
                                totalStorageBytes = totalB,
                            )
                        }
                        lastError = "Idle 15 min: unloaded model to free RAM (auto-reloads on next prompt)."
                        stopEngineAndSelf(expectedGeneration = startedGeneration)
                        break
                    }

                    val liveMem = MemoryGuard.readLiveMemorySnapshot(this@HarmonyEngineService)
                    val memMb = liveMem.effectiveAvailMb
                    serviceMemoryPressureController.evaluateLiveSnapshot(liveMem)
                    val tpsSuffix = if (tel.lastWriteTps > 0.1) {
                        String.format(" • %.1f tok/s", tel.lastWriteTps)
                    } else {
                        ""
                    }
                    val label = tel.modelProfile.ifBlank { activeModelLabel }
                    val keepTag = if (keepLoaded) " • Pinned" else ""
                    val lanWarning = if (activeBindHost != "127.0.0.1") {
                        LocalApiServerConfig.formatLanNotificationWarning(
                            bindHost = activeBindHost,
                            lanIpv4 = ApiHubConfig.discoverLocalLanIpv4(),
                            port = activePort,
                        )
                    } else {
                        null
                    }
                    val notifText = if (lanWarning != null) {
                        "⚠ $lanWarning • MemAvail $memMb MiB$keepTag"
                    } else {
                        "$activeBindHost:$activePort/v1 • MemAvail $memMb MiB$keepTag"
                    }
                    updateNotificationIfChanged(
                        title = "$label • ${tel.backend}$tpsSuffix",
                        text = notifText,
                    )
                }

                // Adaptive wake cadence: 1 s while generating or inside bounded 6 s grace window, 30 s when idle
                delay(if (busy || lastWakeLockInGrace) BUSY_POLL_INTERVAL_MS else IDLE_POLL_INTERVAL_MS)
            }
        }
    }

    private fun recordProcessBreadcrumb(summary: String) {
        runCatching {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val bytes = summary.toByteArray(Charsets.UTF_8).let {
                if (it.size <= 128) it else it.copyOf(128)
            }
            am.setProcessStateSummary(bytes)
        }
    }

    private fun isDeviceCharging(): Boolean {
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        if (bm != null) {
            val chargingFlag = runCatching { bm.isCharging }.getOrNull()
            if (chargingFlag != null) return chargingFlag
        }
        val batteryIntent = runCatching {
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return false
        val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged != 0
    }

    private fun syncPowerLocks(
        busy: Boolean,
        lanMode: Boolean,
        engineRunning: Boolean = true,
        charging: Boolean = isDeviceCharging(),
    ) {
        val baseHoldWake = ApiHubConfig.shouldHoldPartialWakeLock(
            engineRunning = engineRunning,
            apiHubKeepAwakeEnabled = apiHubKeepAwake,
            isBusy = busy,
            isCharging = charging,
        )
        synchronized(powerLockMutex) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val graceDecision = wakeLockGracePolicy.evaluate(
                engineRunning = engineRunning,
                baseShouldHold = baseHoldWake,
                explicitStop = stopping.get(),
                nowElapsedMs = nowElapsed,
            )
            if (graceDecision.shouldHold) {
                if (wakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HarmonyQwen4::InferenceWake")?.apply {
                        setReferenceCounted(false)
                    }
                }
                val wl = wakeLock
                val needsRenew = BoundedWakeLockGracePolicy.shouldRenewWakeLock(
                    isHeld = wl?.isHeld == true,
                    inGraceWindow = graceDecision.inGraceWindow,
                    wasInGraceWindow = lastWakeLockInGrace,
                    nowElapsedMs = nowElapsed,
                    lastAcquireElapsedMs = lastWakeLockAcquireElapsedMs,
                    renewIntervalMs = WAKELOCK_RENEW_INTERVAL_MS,
                )
                if (needsRenew && wl != null) {
                    wl.acquire(graceDecision.acquireTimeoutMs)
                    lastWakeLockAcquireElapsedMs = nowElapsed
                }
                lastWakeLockInGrace = graceDecision.inGraceWindow

                if (lanMode) {
                    if (wifiLock == null) {
                        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                        @Suppress("DEPRECATION")
                        val mode = WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        wifiLock = wm?.createWifiLock(mode, "HarmonyQwen4::LanLowLatency")?.apply {
                            setReferenceCounted(false)
                        }
                    }
                    val wfl = wifiLock
                    if (wfl != null && !wfl.isHeld) {
                        wfl.acquire()
                    }
                } else {
                    releaseWifiLockLocked()
                }
            } else {
                releaseWakeLockLocked()
                releaseWifiLockLocked()
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(powerLockMutex) {
            releaseWakeLockLocked()
        }
    }

    private fun releaseWakeLockLocked() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
            // Safe cleanup
        } finally {
            wakeLockGracePolicy.reset()
            lastWakeLockAcquireElapsedMs = 0L
            lastWakeLockInGrace = false
        }
    }

    private fun releaseWifiLock() {
        synchronized(powerLockMutex) {
            releaseWifiLockLocked()
        }
    }

    private fun releaseWifiLockLocked() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {
            // Safe cleanup
        }
    }

    private fun forwardSerenoEffectiveThermalStatus(
        rawThermalStatus: Int,
        force: Boolean = false,
    ): Int = synchronized(thermalForwardLock) {
        val effective = runCatching {
            val thermalSnap = ThermalTelemetryCache.shared.readFromAndroid(
                context = this,
                overrideRawThermalStatus = rawThermalStatus,
            )
            val fastRpcSnap = FastRpcRttTracker.shared.snapshot()
            resolveSerenoEffectiveEngineThermalStatus(
                rawThermalStatus = rawThermalStatus,
                thermalSnapshot = thermalSnap,
                fastRpcSnapshot = fastRpcSnap,
            )
        }.getOrElse {
            SerenoThermalPacingController.shared.currentDecision()
                .effectiveEngineThermalStatus(rawThermalStatus)
        }
        if (force || effective != lastForwardedEngineThermalStatus) {
            lastForwardedEngineThermalStatus = effective
            HarmonyNative.safeSetThermalStatus(effective)
        }
        effective
    }

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val executor = thermalListenerExecutor?.takeIf { !it.isShutdown }
            ?: Executors.newSingleThreadExecutor { r ->
                Thread(r, "harmony-thermal-cb").apply { isDaemon = true }
            }.also { thermalListenerExecutor = it }
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            forwardSerenoEffectiveThermalStatus(status, force = true)
            val snap = NdGuardNpuLease.shared.onThermalStatusChanged(status)
            // MobiInfer#766 + NDGuard: pre-emptive CDSP teardown on API 29+ THERMAL_STATUS_CRITICAL+
            if ((HtpLifecycleGuardController.shouldPreemptUnloadForThermalStatus(status) || snap.shouldPreemptUnload) &&
                !attachedExternal &&
                !stopping.get()
            ) {
                recordProcessBreadcrumb("phase=THERMAL_CRITICAL_UNLOAD;s=$status")
                lastError = "Critical thermal status ($status): pre-emptively unloaded Hexagon NPU to protect device."
                cancelActiveImageHandoff()
                stopEngineAndSelf()
            }
        }
        thermalListener = listener
        try {
            // 2-arg API 29+ overload keeps thermal callbacks + Binder IPC off :engine Main Thread!
            pm.addThermalStatusListener(executor, listener)
        } catch (_: Throwable) {
            // Ignore on emulators lacking thermal HAL
        }
    }

    private fun unregisterThermalListener() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val listener = thermalListener
        if (pm != null && listener != null) {
            try {
                pm.removeThermalStatusListener(listener)
            } catch (_: Throwable) {
                // Ignore
            }
        }
        thermalListener = null
        thermalListenerExecutor?.let { exec ->
            runCatching { exec.shutdownNow() }
        }
        thermalListenerExecutor = null
    }

    private fun probeLoopbackHealth(port: Int): EngineTelemetry? {
        return try {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/v1/health")
                .get()
                .build()
            healthClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                EngineTelemetry.fromJson(body, fallbackPort = port)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun cancelActiveImageHandoff() {
        val remote = activeImageServiceMessenger
        if (remote != null) {
            runCatching { remote.send(Message.obtain(null, HarmonyImageService.MSG_CANCEL)) }
        }
        imageHandoffJob?.cancel()
    }

    /**
     * Unified Single-Accelerator Lease orchestrator hosted inside `:engine` (the SOLE FGS lease holder):
     * 1. Suspend `:engine`: passes `statePath = ""` in Incognito (`0 B` UFS flash spill!), or
     *    `<cacheDir>/handoff_suspend.q4state` in normal mode -> emits `PHASE_SUSPENDED`
     * 2. Verify physical `/proc/meminfo` `MemAvailable >= requiredImageMb + 768 MiB`
     * 3. Bind ephemeral worker (`:image` or pluggable `ComponentName`) via `BIND_AUTO_CREATE | BIND_IMPORTANT`
     *    + `Binder.linkToDeath`, supporting `1..2` batched slots in ONE worker lifetime
     * 4. Forward live step progress & `< 5 ms` preview frames while updating the FGS notification
     * 5. Unbind & await PID death (`DeathRecipient` + `ActivityManager.runningAppProcesses` + `MemAvailable` rebound)
     * 6. `nativeResumeEngine()` with `250 ms × 3` VTCM-busy linear backoff before clean cold fallback
     */
    private fun runEphemeralStageJob(intent: Intent) {
        val jobId = intent.getStringExtra(EXTRA_IMAGE_JOB_ID).orEmpty()
        val prompt = intent.getStringExtra(EXTRA_IMAGE_PROMPT).orEmpty()
        val refImagePath = intent.getStringExtra(EXTRA_IMAGE_REF_PATH).orEmpty()
        val outPngPath = intent.getStringExtra(EXTRA_IMAGE_OUT_PATH).orEmpty()
        val batchJson = intent.getStringExtra(EXTRA_IMAGE_BATCH_JSON).orEmpty()
        val ditPath = intent.getStringExtra(EXTRA_IMAGE_DIT_PATH).orEmpty()
        val tePath = intent.getStringExtra(EXTRA_IMAGE_TE_PATH).orEmpty()
        val vaePath = intent.getStringExtra(EXTRA_IMAGE_VAE_PATH).orEmpty()
        val modelLabel = intent.getStringExtra(EXTRA_IMAGE_MODEL_LABEL).orEmpty().ifBlank { "FLUX.2-klein-4B" }
        val width = intent.getIntExtra(EXTRA_IMAGE_WIDTH, DeviceMemoryTierPolicy.IMAGE_GEN_DEFAULT_BASE_RESOLUTION)
        val height = intent.getIntExtra(EXTRA_IMAGE_HEIGHT, DeviceMemoryTierPolicy.IMAGE_GEN_DEFAULT_BASE_RESOLUTION)
        val steps = intent.getIntExtra(EXTRA_IMAGE_STEPS, 4)
        val seed = intent.getLongExtra(EXTRA_IMAGE_SEED, System.currentTimeMillis())
        val requiredMb = intent.getLongExtra(EXTRA_IMAGE_REQUIRED_MB, ImageHandoffLeasePolicy.DEFAULT_FLUX2_REQUIRED_MB)
        val isIncognito = intent.getBooleanExtra(EXTRA_IMAGE_IS_INCOGNITO, false)
        val outputRgba = intent.getBooleanExtra(EXTRA_IMAGE_OUTPUT_RGBA, false)
        val layerCount = intent.getIntExtra(EXTRA_IMAGE_LAYER_COUNT, 1).coerceIn(1, 16)
        val requestedDitCacheMb = intent.getIntExtra(EXTRA_IMAGE_DIT_CACHE_MB, 0)
        val requestedEnableGpuVae = intent.getBooleanExtra(EXTRA_IMAGE_ENABLE_GPU_VAE, true)
        val flux2CanvasPath = intent.getStringExtra(EXTRA_IMAGE_FLUX2_CANVAS_PATH).orEmpty()
        val flux2MaskPath = intent.getStringExtra(EXTRA_IMAGE_FLUX2_MASK_PATH).orEmpty()
        val flux2SnapbackLock = intent.getBooleanExtra(EXTRA_IMAGE_FLUX2_SNAPBACK_LOCK, true)
        val flux2DenoiseStrength = intent.getFloatExtra(EXTRA_IMAGE_FLUX2_DENOISE_STRENGTH, 0.0f)
        val flux2DiffDiffusion = intent.getBooleanExtra(EXTRA_IMAGE_FLUX2_DIFF_DIFFUSION, false)
        val flux2MaskFeatherPx = intent.getIntExtra(EXTRA_IMAGE_FLUX2_MASK_FEATHER_PX, 0)
        val flux2Facefix = intent.getBooleanExtra(EXTRA_IMAGE_FLUX2_FACEFIX, false)
        val flux2FacefixDenoise = intent.getFloatExtra(EXTRA_IMAGE_FLUX2_FACEFIX_DENOISE, 0.0f)
        val flux2Stream2Slot = intent.getBooleanExtra(EXTRA_IMAGE_FLUX2_STREAM_2SLOT, false)
        val flux2VaeTiledBpb = intent.getBooleanExtra(EXTRA_IMAGE_FLUX2_VAE_TILED_BPB, false)
        val flux2VaeTilePx = intent.getIntExtra(EXTRA_IMAGE_FLUX2_VAE_TILE_PX, 0)
        val flux2Taef2PreviewPath = intent.getStringExtra(EXTRA_IMAGE_TAEF2_PREVIEW_PATH).orEmpty()
        val flux2UpscalerPath = intent.getStringExtra(EXTRA_IMAGE_UPSCALER_PATH).orEmpty()
        val flux2UpscaleFactor = intent.getIntExtra(
            EXTRA_IMAGE_UPSCALE_FACTOR,
            com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_NONE,
        )
        val upscaleOnly = intent.getBooleanExtra(EXTRA_IMAGE_UPSCALE_ONLY, false)
        val targetServiceClass = intent.getStringExtra(EXTRA_EPHEMERAL_SERVICE_CLASS)
            ?.takeIf { it.isNotBlank() } ?: HarmonyImageService::class.java.name
        val workerProcessSuffix = intent.getStringExtra(EXTRA_EPHEMERAL_PROCESS_SUFFIX)
            ?.takeIf { it.isNotBlank() } ?: HardwareLeaseScheduler.IMAGE_WORKER_SUFFIX

        // Android 12-16 ForegroundServiceDidNotStartInTimeException safety: ALWAYS call enterForeground()
        // before any early-return guard when started via ContextCompat.startForegroundService()!
        if (!imageHandoffInProgress && !HarmonyNative.safeIsRunning() && !attachedExternal) {
            enterForeground(
                title = "Harmony Image Engine",
                text = "Preparing image engine…",
            )
        }

        if (imageHandoffInProgress) {
            broadcastImageResult(jobId, success = false, outPngPath = "", errorMsg = "Another hardware-lease stage is already active")
            return
        }

        val isImageWorker = workerProcessSuffix == HardwareLeaseScheduler.IMAGE_WORKER_SUFFIX
        // Gate 2 Path-A-strict 8 GB unlock: guard `< 8 GB` cleanly BEFORE suspending `:engine`,
        // scope Path-A clamping strictly to `:image` workers, and respect NATIVE_SUPPORTS_PATH_A_STRICT_ENV!
        val initialMemSnap = MemoryGuard.readLiveMemorySnapshot(this)
        val imgCapability = DeviceMemoryTierPolicy.evaluateImageGenerationCapability(initialMemSnap)
        val imgProfile = DeviceMemoryTierPolicy.resolveImageGenExecutionProfile(initialMemSnap)
        if (!imgCapability.supported && isImageWorker) {
            broadcastImageResult(
                jobId = jobId,
                success = false,
                outPngPath = "",
                errorMsg = imgCapability.messageEn,
            )
            if (!HarmonyNative.safeIsRunning() && !attachedExternal) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }
        val effectiveDitCacheMb = if (isImageWorker && (imgProfile.ditCacheMb < 0 || flux2Stream2Slot)) {
            ImageDitCacheMode.PATH_A_STRICT.ditCacheMb
        } else {
            requestedDitCacheMb
        }
        val effectiveEnableGpuVae = if (isImageWorker && effectiveDitCacheMb < 0) true else requestedEnableGpuVae
        val effectiveRequiredMb = HarmonyImageService.resolveEffectiveImageRequiredMb(
            requestedRequiredMb = requiredMb,
            isImageWorker = isImageWorker,
            ditCacheMb = effectiveDitCacheMb,
            profileRequiredMemMb = imgProfile.requiredMemMb,
        )

        val admitted = synchronized(lifecycleLock) {
            if (imageHandoffInProgress || startJob?.isActive == true) {
                false
            } else {
                stopping.set(false)
                nativeStopDispatched.set(false)
                generationFence.nextGeneration()
                enterForeground(
                    title = "Harmony Image Engine",
                    text = "Preparing image engine…",
                )
                imageHandoffInProgress = true
                true
            }
        }
        if (!admitted) {
            broadcastImageResult(jobId, success = false, outPngPath = "", errorMsg = "Another hardware-lease stage or engine startup is already active")
            return
        }

        val launchedHandoffJob = scope.launch {
            val lease = HardwareLeaseMachine()
            lease.transitionTo(HardwareLeaseState.RUNNING_STAGE)
            // Strict zero-disk Incognito: statePath = "" skips .q4state UFS write completely!
            val suspendStatePath = resolveSuspendStatePath(cacheDir, isIncognito)
            val stateFile = suspendStatePath.takeIf { it.isNotBlank() }?.let { File(it) }
            val hadLiveEngine = !attachedExternal && HarmonyNative.safeIsRunning()
            // Capture whether LLM_ENGINE actually held an NPU lease before suspending so Step 6
            // re-acquires LLM_ENGINE strictly BEFORE safeResumeEngine() and never acquires an
            // NPU lease for a CPU-only fallback session (#223 item 10).
            val hadNpuLeaseBeforeSuspend = hadLiveEngine && (activeNpuLeaseToken != null)
            var usedNativeSuspend = false
            var engineSuspendedOrTornDown = false
            var boundConnection: ServiceConnection? = null
            var boundBinder: IBinder? = null
            var boundDeathRecipient: IBinder.DeathRecipient? = null
            var boundRemoteDied: CompletableDeferred<Unit>? = null
            var workerBound = false
            var imageNpuLeaseToken: NpuLeaseToken? = null
            var resultSuccess = false
            var resultCancelled = false
            var resultPngPath = ""
            var resultBatchJson = ""
            var resultError = ""
            var resultElapsedMs = 0L

            try {
                syncPowerLocks(busy = true, lanMode = false)

                // NDGuard thermal pre-flight before suspending LLM or spinning up :image
                val pmImg = getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pmImg != null) {
                    val imgThermal = runCatching { pmImg.currentThermalStatus }
                        .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
                    val thermSnap = NdGuardNpuLease.shared.onThermalStatusChanged(imgThermal)
                    if (thermSnap.shouldPreemptUnload) {
                        resultError = "Critical thermal status ($imgThermal): deferred image generation to protect device."
                        lease.transitionTo(HardwareLeaseState.FAILED)
                        return@launch
                    }
                }

                // Step 1: Suspend `:engine` cleanly if Qwen4 is running.
                if (hadLiveEngine) {
                    if (!isIncognito && q4pcMaintenanceInFlight.compareAndSet(false, true)) {
                        scope.launch(Dispatchers.IO) {
                            try {
                                runCatching {
                                    val (availB, totalB) = Q4pcCacheManager.queryStorageStats(noBackupFilesDir)
                                    Q4pcCacheManager.maintainCacheDir(
                                        q4pcDir = Q4pcCacheManager.canonicalCacheDir(this@HarmonyEngineService),
                                        availableBytes = availB,
                                        totalStorageBytes = totalB,
                                    )
                                }
                            } finally {
                                q4pcMaintenanceInFlight.set(false)
                            }
                        }
                    }
                    lease.transitionTo(HardwareLeaseState.SUSPENDING)
                    recordProcessBreadcrumb("phase=SUSPENDING;incog=$isIncognito")
                    broadcastImageProgress(jobId, ImageHandoffPhase.SUSPENDING_ENGINE.wire, 0, steps)
                    engineSuspendedOrTornDown = true
                    try {
                        val sRc = HarmonyNative.safeSuspendEngine(suspendStatePath, 8_000)
                        if (sRc == 0) {
                            usedNativeSuspend = true
                        } else if (sRc == HarmonyNative.RC_SUSPEND_UNSUPPORTED) {
                            runCatching { HarmonyNative.safeStopServer() }
                            closeActiveSafMountSession()
                        } else {
                            lease.transitionTo(HardwareLeaseState.FAILED)
                            throw IllegalStateException("Could not suspend Qwen4 engine cleanly (rc=$sRc)")
                        }
                        releaseLlmNpuLease()
                    } catch (t: Throwable) {
                        if (!usedNativeSuspend) {
                            // Fail closed (#316): stop native server, close SAF mount FDs, and release
                            // LLM_ENGINE NPU lease before aborting so neither server nor lease leaks.
                            runCatching { HarmonyNative.safeStopServer() }
                            closeActiveSafMountSession()
                        }
                        releaseLlmNpuLease()
                        throw t
                    }
                    recordProcessBreadcrumb("phase=PHASE_SUSPENDED")
                    broadcastImageProgress(jobId, ImageHandoffPhase.PHASE_SUSPENDED.wire, 0, steps)
                }

                // Step 2: Verify physical MemAvailable >= effectiveRequiredMb + 768 MiB
                lease.transitionTo(HardwareLeaseState.VERIFYING_MEM_AVAIL)
                val mem = MemoryGuard.readPhysicalMemInfo(this@HarmonyEngineService)
                val memDecision = ImageHandoffLeasePolicy.evaluateMemAvailable(
                    memAvailMb = mem.memAvailMb,
                    requiredImageMb = effectiveRequiredMb,
                )
                val imgLeaseRes = if (memDecision.allowed) {
                    NdGuardNpuLease.shared.tryAcquire(
                        tenant = NpuTenant.IMAGE_DIT,
                        allowSameTenantReacquire = true,
                    )
                } else {
                    null
                }
                if (!memDecision.allowed) {
                    resultError = memDecision.reason
                    lease.transitionTo(HardwareLeaseState.FAILED)
                } else if (imgLeaseRes != null && !imgLeaseRes.granted) {
                    resultError = "Hexagon NPU busy or thermally gated (${imgLeaseRes.reason})"
                    lease.transitionTo(HardwareLeaseState.FAILED)
                } else {
                    imageNpuLeaseToken = imgLeaseRes?.token
                    val runningStageTitle = if (upscaleOnly) "Upscaling 4×…" else "Creating image…"
                    broadcastState(running = false, loadStage = runningStageTitle)
                    // Step 3: Bind ephemeral worker (`:image` or pluggable service) via BIND_AUTO_CREATE | BIND_IMPORTANT
                    lease.transitionTo(HardwareLeaseState.RUNNING_EPHEMERAL)
                    recordProcessBreadcrumb("phase=RUNNING_EPHEMERAL;mem=${mem.memAvailMb}")
                    broadcastImageProgress(jobId, ImageHandoffPhase.RUNNING_IMAGE.wire, 0, steps)
                    updateNotificationIfChanged(
                        title = runningStageTitle,
                        text = if (upscaleOnly) "4× super-resolution" else "Step 0/$steps",
                        progress = AgentNotificationProgress(currentStep = 0, totalSteps = steps.coerceAtLeast(1), stageLabel = "Image"),
                    )

                    val connected = CompletableDeferred<IBinder?>()
                    val resultBundleDeferred = CompletableDeferred<Bundle?>()
                    val remoteDied = CompletableDeferred<Unit>()
                    val deathRecipient = IBinder.DeathRecipient { remoteDied.complete(Unit) }

                    val replyHandler = object : Handler(Looper.getMainLooper()) {
                        override fun handleMessage(msg: Message) {
                            when (msg.what) {
                                HarmonyImageService.MSG_PROGRESS -> {
                                    val d = msg.data ?: return
                                    val step = d.getInt(HarmonyImageService.KEY_STEP, 0)
                                    val total = d.getInt(HarmonyImageService.KEY_TOTAL_STEPS, steps).coerceAtLeast(1)
                                    val preview = d.getByteArray(HarmonyImageService.KEY_PREVIEW_RGB)
                                    val pw = d.getInt(HarmonyImageService.KEY_PREVIEW_WIDTH, 0)
                                    val ph = d.getInt(HarmonyImageService.KEY_PREVIEW_HEIGHT, 0)
                                    updateNotificationIfChanged(
                                        title = runningStageTitle,
                                        text = if (upscaleOnly) "4× super-resolution" else "Step $step/$total",
                                        progress = AgentNotificationProgress(currentStep = step, totalSteps = total, stageLabel = "Image"),
                                    )
                                    broadcastImageProgress(
                                        jobId = jobId,
                                        phase = ImageHandoffPhase.RUNNING_IMAGE.wire,
                                        step = step,
                                        totalSteps = total,
                                        previewRgb = preview,
                                        previewWidth = pw,
                                        previewHeight = ph,
                                    )
                                }
                                HarmonyImageService.MSG_RESULT -> {
                                    resultBundleDeferred.complete(msg.data)
                                }
                            }
                        }
                    }
                    val replyMessenger = Messenger(replyHandler)

                    val conn = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                            if (service != null) {
                                runCatching { service.linkToDeath(deathRecipient, 0) }
                            }
                            connected.complete(service)
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            remoteDied.complete(Unit)
                            if (!resultBundleDeferred.isCompleted) {
                                resultBundleDeferred.complete(null)
                            }
                        }
                    }
                    boundConnection = conn

                    val bindIntent = Intent().setComponent(ComponentName(packageName, targetServiceClass))
                    val boundOk = bindService(
                        bindIntent,
                        conn,
                        Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                    )
                    if (!boundOk) {
                        boundConnection = null
                        resultError = "Could not start ephemeral worker service ($targetServiceClass)"
                        lease.transitionTo(HardwareLeaseState.FAILED)
                    } else {
                        workerBound = true
                        boundDeathRecipient = deathRecipient
                        boundRemoteDied = remoteDied
                        val binder = withTimeoutOrNull(10_000L) { connected.await() }
                        if (binder == null) {
                            resultError = "Timed out connecting to ephemeral worker ($workerProcessSuffix)"
                        } else {
                            boundBinder = binder
                            val remoteMessenger = Messenger(binder)
                            activeImageServiceMessenger = remoteMessenger
                            val req = if (upscaleOnly) {
                                Message.obtain(null, HarmonyImageService.MSG_UPSCALE).apply {
                                    replyTo = replyMessenger
                                    data = Bundle().apply {
                                        putString(HarmonyImageService.KEY_UPSCALER_PATH, flux2UpscalerPath)
                                        putString(HarmonyImageService.KEY_UPSCALE_IN_PNG_PATH, refImagePath)
                                        putString(HarmonyImageService.KEY_OUT_PNG_PATH, outPngPath)
                                        putInt(HarmonyImageService.KEY_UPSCALE_FACTOR, flux2UpscaleFactor)
                                        putString(HarmonyImageService.KEY_MODEL_LABEL, modelLabel)
                                    }
                                }
                            } else {
                                Message.obtain(null, HarmonyImageService.MSG_GENERATE).apply {
                                    replyTo = replyMessenger
                                    data = Bundle().apply {
                                        putString(HarmonyImageService.KEY_DIT_PATH, ditPath)
                                        putString(HarmonyImageService.KEY_TE_PATH, tePath)
                                        putString(HarmonyImageService.KEY_VAE_PATH, vaePath)
                                        putString(HarmonyImageService.KEY_PROMPT, prompt)
                                        putString(HarmonyImageService.KEY_REF_IMAGE_PATH, refImagePath)
                                        putString(HarmonyImageService.KEY_OUT_PNG_PATH, outPngPath)
                                        if (batchJson.isNotBlank()) {
                                            putString(HarmonyImageService.KEY_BATCH_JSON, batchJson)
                                        }
                                        putString(HarmonyImageService.KEY_MODEL_LABEL, modelLabel)
                                        putInt(HarmonyImageService.KEY_WIDTH, width)
                                        putInt(HarmonyImageService.KEY_HEIGHT, height)
                                        putInt(HarmonyImageService.KEY_STEPS, steps)
                                        putLong(HarmonyImageService.KEY_SEED, seed)
                                        putBoolean(HarmonyImageService.KEY_OUTPUT_RGBA, outputRgba)
                                        putInt(HarmonyImageService.KEY_LAYER_COUNT, layerCount)
                                        putInt(HarmonyImageService.KEY_DIT_CACHE_MB, effectiveDitCacheMb)
                                        putBoolean(HarmonyImageService.KEY_ENABLE_GPU_VAE, effectiveEnableGpuVae)
                                        putString(HarmonyImageService.KEY_CANVAS_IMAGE_PATH, flux2CanvasPath)
                                        putString(HarmonyImageService.KEY_MASK_IMAGE_PATH, flux2MaskPath)
                                        putBoolean(HarmonyImageService.KEY_SNAPBACK_LOCK, flux2SnapbackLock)
                                        putFloat(HarmonyImageService.KEY_DENOISE_STRENGTH, flux2DenoiseStrength)
                                        putBoolean(HarmonyImageService.KEY_DIFF_DIFFUSION, flux2DiffDiffusion)
                                        putInt(HarmonyImageService.KEY_MASK_FEATHER_PX, flux2MaskFeatherPx)
                                        putBoolean(HarmonyImageService.KEY_FACEFIX, flux2Facefix)
                                        putFloat(HarmonyImageService.KEY_FACEFIX_DENOISE, flux2FacefixDenoise)
                                        putBoolean(HarmonyImageService.KEY_STREAM_2SLOT, flux2Stream2Slot)
                                        putBoolean(HarmonyImageService.KEY_VAE_TILED_BPB, flux2VaeTiledBpb)
                                        putInt(HarmonyImageService.KEY_VAE_TILE_PX, flux2VaeTilePx)
                                        putString(HarmonyImageService.KEY_TAEF2_PREVIEW_PATH, flux2Taef2PreviewPath)
                                        putString(HarmonyImageService.KEY_UPSCALER_PATH, flux2UpscalerPath)
                                        putInt(HarmonyImageService.KEY_UPSCALE_FACTOR, flux2UpscaleFactor)
                                    }
                                }
                            }
                            remoteMessenger.send(req)

                            val waitTimeoutMs = if (steps >= 8) 320_000L else 180_000L
                            val resBundle = withTimeoutOrNull(waitTimeoutMs) { resultBundleDeferred.await() }
                            if (resBundle != null) {
                                resultSuccess = resBundle.getBoolean(HarmonyImageService.KEY_SUCCESS, false)
                                resultCancelled = resBundle.getBoolean(HarmonyImageService.KEY_CANCELLED, false)
                                resultPngPath = resBundle.getString(HarmonyImageService.KEY_OUT_PNG_PATH).orEmpty()
                                resultBatchJson = resBundle.getString(HarmonyImageService.KEY_BATCH_RESULTS_JSON).orEmpty()
                                resultError = resBundle.getString(HarmonyImageService.KEY_ERROR_MSG).orEmpty()
                                resultElapsedMs = resBundle.getLong(HarmonyImageService.KEY_ELAPSED_MS, 0L)
                            } else {
                                resultError = "Ephemeral worker ($workerProcessSuffix) interrupted or exited unexpectedly"
                            }

                            // Step 5: Unbind & verify ephemeral PID exit before resuming `:engine`
                            lease.transitionTo(HardwareLeaseState.AWAITING_PID_DEATH)
                            activeImageServiceMessenger = null
                            runCatching { unbindService(conn) }
                            boundConnection = null
                            val diedViaBinder = withTimeoutOrNull(PID_DEATH_BINDER_TIMEOUT_MS) { remoteDied.await() } != null
                            runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                            boundBinder = null
                            boundDeathRecipient = null
                            boundRemoteDied = null
                            if (!diedViaBinder) {
                                awaitWorkerProcessExit(workerProcessSuffix)
                            }
                            workerBound = false
                        }
                    }
                }
            } catch (ce: CancellationException) {
                resultSuccess = false
                resultCancelled = true
                if (resultError.isBlank()) {
                    resultError = "Image generation cancelled"
                }
                lease.transitionTo(HardwareLeaseState.CANCELLED)
                throw ce
            } catch (t: Throwable) {
                resultSuccess = false
                resultError = t.message ?: "Ephemeral hardware-lease stage failed"
                if (!lease.isFaultLatched) {
                    lease.transitionTo(HardwareLeaseState.FAILED)
                }
            } finally {
                // NonCancellable guarantees `:image` PID exit, `:engine` VTCM resume + delay retries,
                // state-file cleanup, `imageHandoffInProgress = false`, and result broadcast ALWAYS
                // run to completion even when `imageHandoffJob` is cancelled mid-handoff.
                withContext(NonCancellable) {
                    try {
                        val pendingRemote = activeImageServiceMessenger
                        activeImageServiceMessenger = null
                        if (resultCancelled && pendingRemote != null) {
                            runCatching { pendingRemote.send(Message.obtain(null, HarmonyImageService.MSG_CANCEL)) }
                        }

                        if (boundConnection != null || workerBound) {
                            lease.transitionTo(HardwareLeaseState.AWAITING_PID_DEATH)
                            boundConnection?.let { c -> runCatching { unbindService(c) } }
                            boundConnection = null
                            val remoteDiedRef = boundRemoteDied
                            val diedViaBinder = if (remoteDiedRef != null) {
                                withTimeoutOrNull(PID_DEATH_BINDER_TIMEOUT_MS) { remoteDiedRef.await() } != null
                            } else {
                                false
                            }
                            boundBinder?.let { b ->
                                boundDeathRecipient?.let { dr -> runCatching { b.unlinkToDeath(dr, 0) } }
                            }
                            boundBinder = null
                            boundDeathRecipient = null
                            boundRemoteDied = null
                            if (!diedViaBinder) {
                                awaitWorkerProcessExit(workerProcessSuffix)
                            }
                            workerBound = false
                        }

                        // Release IMAGE_DIT lease as soon as :image PID has exited, BEFORE resuming or re-launching :engine
                        NdGuardNpuLease.shared.release(imageNpuLeaseToken)
                        NdGuardNpuLease.shared.releaseIfOwnedBy(NpuTenant.IMAGE_DIT)
                        imageNpuLeaseToken = null

                        // Step 6: Deterministically resume `:engine` with 250 ms x 3 VTCM-busy linear backoff
                        // (skip resurrection if stopEngineAndSelf/onDestroy fired, and cold-rebind if local API
                        // settings changed mid-handoff so pre-suspend 0.0.0.0 / revoked keys never resume!)
                        val needsRebindAfterHandoff = pendingLocalApiRebindAfterHandoff
                        pendingLocalApiRebindAfterHandoff = false
                        if (hadLiveEngine && !stopping.get() && scope.isActive) {
                            lease.transitionTo(HardwareLeaseState.RESUMING)
                            recordProcessBreadcrumb("phase=RESUMING_ENGINE")
                            broadcastImageProgress(jobId, ImageHandoffPhase.RESUMING_ENGINE.wire, steps, steps)
                            updateNotificationIfChanged(
                                title = "Resuming Qwen4…",
                                text = "Restoring conversation state…",
                                progress = AgentNotificationProgress(currentStep = 0, totalSteps = 0, stageLabel = "Resuming", indeterminate = true),
                            )
                            if (!engineSuspendedOrTornDown && !needsRebindAfterHandoff) {
                                // Engine was never suspended or torn down (e.g., thermal pre-flight abort);
                                // keep it running without spurious cold reboot and re-anchor monitor generation.
                                updateNotificationIfChanged(
                                    title = "$activeModelLabel • Ready",
                                    text = "127.0.0.1:$activePort/v1",
                                )
                                startMonitorLoop(startedGeneration = generationFence.currentGeneration())
                            } else if (needsRebindAfterHandoff) {
                                if (usedNativeSuspend) {
                                    runCatching { HarmonyNative.safeStopServer() }
                                    closeActiveSafMountSession()
                                }
                                lastStartConfig?.let { cfg -> launchEngine(cfg) }
                            } else if (usedNativeSuspend) {
                                // Re-acquire single-owner LLM_ENGINE NPU lease STRICTLY BEFORE calling
                                // safeResumeEngine() (only when LLM actually held NPU before suspend;
                                // CPU-only sessions stay lease-free) (#223 item 10).
                                val resumeLease = decidePostHandoffResumeLease(
                                    hadNpuLeaseBeforeSuspend = hadNpuLeaseBeforeSuspend,
                                    forceCpuFallback = lastStartConfig?.forceCpuFallback == true,
                                    npuLease = NdGuardNpuLease.shared,
                                )
                                if (!resumeLease.allowNativeResume) {
                                    lastError = resumeLease.failureMessage
                                    stopEngineAndSelf(expectedGeneration = generationFence.currentGeneration())
                                } else {
                                    if (resumeLease.token != null) {
                                        activeNpuLeaseToken = resumeLease.token
                                    }
                                    var resumed = false
                                    for (attempt in 1..VTCM_RESUME_MAX_ATTEMPTS) {
                                        if (stopping.get() || !scope.isActive) break
                                        val rRc = HarmonyNative.safeResumeEngine(suspendStatePath)
                                        if (rRc >= 0) {
                                            resumed = true
                                            break
                                        }
                                        delay(VTCM_RESUME_BACKOFF_STEP_MS * attempt)
                                    }
                                    if (resumed && !stopping.get() && scope.isActive) {
                                        broadcastState(running = true, attached = false, loadStage = "4/4 Ready")
                                        startMonitorLoop(startedGeneration = generationFence.currentGeneration())
                                    } else if (!resumed && !stopping.get() && scope.isActive) {
                                        if (resumeLease.token != null) {
                                            NdGuardNpuLease.shared.release(resumeLease.token)
                                            activeNpuLeaseToken = null
                                        }
                                        runCatching { HarmonyNative.safeStopServer() }
                                        closeActiveSafMountSession()
                                        lastStartConfig?.let { cfg -> launchEngine(cfg) }
                                    } else if (resumeLease.token != null) {
                                        NdGuardNpuLease.shared.release(resumeLease.token)
                                        activeNpuLeaseToken = null
                                    }
                                }
                            } else if (!stopping.get() && scope.isActive) {
                                lastStartConfig?.let { cfg -> launchEngine(cfg) }
                            }
                        } else if (hadLiveEngine && stopping.get() && usedNativeSuspend) {
                            dispatchNativeStopAsync()
                        }
                    } finally {
                        NdGuardNpuLease.shared.release(imageNpuLeaseToken)
                        NdGuardNpuLease.shared.releaseIfOwnedBy(NpuTenant.IMAGE_DIT)
                        imageNpuLeaseToken = null
                        if (stateFile != null && stateFile.exists()) {
                            runCatching { stateFile.delete() }
                        }
                        if (isIncognito) {
                            clearOrphanedSuspendState(cacheDir)
                        }
                        lease.resetToIdle()
                        synchronized(lifecycleLock) {
                            imageHandoffInProgress = false
                        }
                        broadcastImageResult(
                            jobId = jobId,
                            success = resultSuccess,
                            cancelled = resultCancelled,
                            outPngPath = resultPngPath,
                            batchResultsJson = resultBatchJson,
                            errorMsg = resultError,
                            elapsedMs = resultElapsedMs,
                        )
                        if (attachedExternal && !stopping.get() && scope.isActive) {
                            startMonitorLoop(startedGeneration = generationFence.currentGeneration())
                        }
                        if (!hadLiveEngine && !HarmonyNative.safeIsRunning() && !attachedExternal) {
                            broadcastState(running = false)
                            releaseWakeLock()
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
            }
        }
        synchronized(lifecycleLock) {
            imageHandoffJob = launchedHandoffJob
            if (stopping.get()) {
                launchedHandoffJob.cancel()
            }
        }
    }

    private suspend fun awaitWorkerProcessExit(workerProcessSuffix: String) {
        val targetProcName = "$packageName$workerProcessSuffix"
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        repeat(PID_EXIT_POLL_ATTEMPTS) {
            val stillRunning = runCatching {
                am?.runningAppProcesses?.any { it.processName == targetProcName } == true
            }.getOrDefault(false)
            if (!stillRunning) return
            delay(PID_EXIT_POLL_INTERVAL_MS)
        }
    }

    private fun broadcastImageProgress(
        jobId: String,
        phase: String,
        step: Int,
        totalSteps: Int,
        previewRgb: ByteArray? = null,
        previewWidth: Int = 0,
        previewHeight: Int = 0,
    ) {
        val b = Intent(ACTION_IMAGE_GEN_PROGRESS_BROADCAST).apply {
            setPackage(packageName)
            putExtra(EXTRA_IMAGE_JOB_ID, jobId)
            putExtra(EXTRA_IMAGE_PHASE, phase)
            putExtra(EXTRA_IMAGE_STEP, step)
            putExtra(EXTRA_IMAGE_TOTAL_STEPS, totalSteps)
            if (previewRgb != null) {
                putExtra(EXTRA_IMAGE_PREVIEW_RGB, previewRgb)
                putExtra(EXTRA_IMAGE_PREVIEW_WIDTH, previewWidth)
                putExtra(EXTRA_IMAGE_PREVIEW_HEIGHT, previewHeight)
            }
        }
        sendBroadcast(b)
    }

    private fun broadcastImageResult(
        jobId: String,
        success: Boolean,
        outPngPath: String,
        errorMsg: String,
        cancelled: Boolean = false,
        elapsedMs: Long = 0L,
        batchResultsJson: String = "",
    ) {
        val b = Intent(ACTION_IMAGE_GEN_RESULT_BROADCAST).apply {
            setPackage(packageName)
            putExtra(EXTRA_IMAGE_JOB_ID, jobId)
            putExtra(EXTRA_IMAGE_SUCCESS, success)
            putExtra(EXTRA_IMAGE_CANCELLED, cancelled)
            putExtra(EXTRA_IMAGE_OUT_PATH, outPngPath)
            if (batchResultsJson.isNotBlank()) {
                putExtra(EXTRA_IMAGE_BATCH_RESULTS_JSON, batchResultsJson)
            }
            putExtra(EXTRA_IMAGE_ERROR_MSG, errorMsg)
            putExtra(EXTRA_IMAGE_ELAPSED_MS, elapsedMs)
        }
        sendBroadcast(b)
    }

    private fun dispatchNativeStopAsync() {
        if (!nativeStopDispatched.compareAndSet(false, true)) return
        dispatchProcessNativeStopAsync {
            try {
                runCatching { HarmonyNative.safeStopServer() }
            } finally {
                closeActiveSafMountSession()
            }
        }
    }

    private fun stopEngineAndSelf(
        expectedGeneration: Long = ServiceGenerationFence.UNFENCED_GENERATION,
    ) {
        val expectedGen = expectedGeneration
        val shouldDispatchNativeStop: Boolean
        synchronized(lifecycleLock) {
            if (!generationFence.shouldHonorStop(expectedGen)) {
                runCatching {
                    android.util.Log.i(
                        "HarmonyEngineService",
                        "Ignoring stale stopEngineAndSelf (expectedGen=$expectedGen, currentGen=${generationFence.currentGeneration()})",
                    )
                }
                return
            }
            stopping.set(true)
            pendingLocalApiRebindAfterHandoff = false
            apiHubKeepAwake = false
            imageHandoffJob?.cancel()
            monitorJob?.cancel()
            startJob?.cancel()
            shouldDispatchNativeStop = !attachedExternal
            attachedExternal = false
            if (lkgHookLazy.isInitialized()) {
                lkgHook.finishActiveBoot(EngineExitKind.HEALTHY_STOP)
            }
            NdGuardNpuLease.shared.preemptAndRevoke("engine_stopped")
            activeNpuLeaseToken = null
            lastForwardedEngineThermalStatus = Int.MIN_VALUE
            releaseWakeLock()
            releaseWifiLock()
            recordProcessBreadcrumb("phase=STOPPED")
            broadcastState(running = false, error = lastError)
            requestTileRefresh()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        cancelActiveImageHandoff()
        if (shouldDispatchNativeStop) {
            dispatchNativeStopAsync()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // MobiInfer#766 defense-in-depth inside :engine: execute graceful CDSP teardown
        // (htp_iface_stop -> fastrpc_munmap -> rpcmem_free via safeStopServer) before Android
        // SIGKILL on swipe-away from Recents, unless explicit headless API hub keep-awake is active.
        if (!apiHubKeepAwake && !attachedExternal && !stopping.get()) {
            recordProcessBreadcrumb("phase=TASK_REMOVED_TEARDOWN")
            cancelActiveImageHandoff()
            stopEngineAndSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopping.set(true)
        pendingLocalApiRebindAfterHandoff = false
        apiHubKeepAwake = false
        cancelActiveImageHandoff()
        monitorJob?.cancel()
        startJob?.cancel()
        probeJob?.cancel()
        if (lkgHookLazy.isInitialized()) {
            lkgHook.finishActiveBoot(EngineExitKind.LMKD_OR_EXTERNAL_KILL)
        }
        NdGuardNpuLease.shared.preemptAndRevoke("engine_destroyed")
        activeNpuLeaseToken = null
        synchronized(thermalForwardLock) {
            lastForwardedEngineThermalStatus = Int.MIN_VALUE
        }
        releaseWakeLock()
        releaseWifiLock()
        // Notify :app that :engine stopped cleanly (including STOP_SERVICE_DIRECT 60 s idle teardown)
        // so :app never treats intentional unload as an unexpected crash (#223 item 4).
        runCatching { broadcastState(running = false, error = lastError) }
        unregisterThermalListener()
        if (!attachedExternal) {
            dispatchNativeStopAsync()
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_engine_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_engine_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(channel)
    }

    private fun enterForeground(
        title: String,
        text: String,
        progress: AgentNotificationProgress? = null,
    ) {
        lastNotifTitle = title
        lastNotifText = text
        lastNotifProgress = progress
        val notif = buildNotification(title, text, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotificationIfChanged(
        title: String,
        text: String,
        progress: AgentNotificationProgress? = null,
    ) {
        if (title == lastNotifTitle && text == lastNotifText && progress == lastNotifProgress) return
        lastNotifTitle = title
        lastNotifText = text
        lastNotifProgress = progress
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(title, text, progress))
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: AgentNotificationProgress? = null,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            buildStopIntent(this, expectedGeneration = generationFence.currentGeneration()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Android16NotificationProgressCompat.buildEngineNotification(
            context = this,
            channelId = CHANNEL_ID,
            smallIconRes = R.drawable.ic_tile_harmony,
            title = title,
            text = text,
            openIntent = openIntent,
            stopActionLabel = "Stop & Unload",
            stopIntent = stopIntent,
            progress = progress,
        )
    }

    private fun broadcastState(
        running: Boolean,
        attached: Boolean = false,
        loadStage: String = "",
        error: String = "",
        modelLoaded: Boolean = running && error.isBlank(),
    ) {
        val payload = JSONObject().apply {
            put("running", running)
            put("model_loaded", modelLoaded)
            put("attached_external", attached)
            put("port", activePort)
            put("bind_host", activeBindHost)
            put("model_profile", activeModelLabel)
            put("load_stage", loadStage)
            put("error_msg", error)
            if (activeLkgFallbackReason.isNotEmpty()) {
                put("lkg_fallback", true)
                put("lkg_reason", activeLkgFallbackReason)
            }
            NdGuardNpuLease.shared.writeSnapshotToJson(this)
        }.toString()
        val b = Intent(ACTION_ENGINE_STATE_BROADCAST).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE_JSON, payload)
        }
        sendBroadcast(b)
    }

    private fun requestTileRefresh() {
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, HarmonyApiTileService::class.java),
            )
        } catch (_: Throwable) {
            // Optional on devices without QS tiles
        }
    }

    data class StartConfig(
        val modelPath: String,
        val engramPath: String,
        val tokenizerPath: String,
        val dflash2Path: String,
        val visionPath: String,
        val bindHost: String,
        val port: Int,
        val apiKey: String,
        val maxContext: Int,
        val ramBudgetMb: Int,
        val enableShortlist: Boolean,
        val moeTier2Mode: String,
        val keepEngineLoaded: Boolean = false,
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
        val localApiServerEnabled: Boolean = HarmonyPreferences.DEFAULT_LOCAL_API_SERVER_ENABLED,
        val v8AutoEffortEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_AUTO_EFFORT,
        val v8NoiseGateEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_NOISE_GATE,
        val quranDbPath: String = "",
        val engramWarmseedPath: String = "",
        val frspecVocabPath: String = "",
        val expertPermPath: String = "",
        val expertProfilePath: String = "",
        val moeCacheMode: MoeCacheMode = HarmonyPreferences.DEFAULT_MOE_CACHE_MODE,
        val aceColdMissSkipEnabled: Boolean = HarmonyPreferences.DEFAULT_ACE_COLD_MISS_SKIP,
        val aceGspPath: String = "",
        val aceGspExpectedSha256: String = "",
        val voiceHexagonNpuOffloadEnabled: Boolean = HarmonyPreferences.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD,
        val horizonKvRefreshMode: HorizonKvRefreshMode = HarmonyPreferences.DEFAULT_HORIZON_KV_REFRESH_MODE,
        val kvAeadEncryptionEnabled: Boolean = HarmonyPreferences.DEFAULT_KV_AEAD_ENCRYPTION,
        val strictFastPathEnabled: Boolean = HarmonyPreferences.DEFAULT_STRICT_FASTPATH,
    ) {
        companion object {
            fun fromIntent(intent: Intent?, context: Context): StartConfig {
                val baseDir = File(context.noBackupFilesDir, "models")
                val defaultPaths = ModelCatalog.resolveDefaultLocalPaths(baseDir)
                val defaultModel = defaultPaths.modelPath
                val defaultTok = defaultPaths.tokenizerPath
                val defaultEngram = defaultPaths.engramPath
                val defaultDflash = defaultPaths.dflash2Path
                val defaultVision = defaultPaths.visionPath
                val resolvedModelPath = intent?.getStringExtra(EXTRA_MODEL_PATH)?.ifBlank { defaultModel } ?: defaultModel
                val isV50Trunk = ModelCatalog.isV50GenerationFilename(File(resolvedModelPath).name)
                val defaultLmHeadW2 = if (intent != null && intent.hasExtra(EXTRA_LM_HEAD_W2_PATH)) {
                    ""
                } else {
                    val lmCandidates = if (isV50Trunk) {
                        listOf(ModelCatalog.V50_LM_HEAD_OVERLAY_FILENAME)
                    } else {
                        listOf(
                            ModelCatalog.V8_LM_HEAD_OVERLAY_FILENAME,
                            ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME,
                        )
                    }
                    lmCandidates
                        .firstNotNullOfOrNull { name ->
                            File(baseDir, name).takeIf { ModelRepository.isOverlayReady(it) }?.absolutePath
                        }
                        ?: ""
                }
                val defaultQuranDbPath = File(baseDir, ModelCatalog.V8_QURAN_DB_FILENAME)
                    .takeIf { it.isFile && it.length() > 0L }
                    ?.absolutePath
                    ?: ""
                val defaultWarmseedPath = File(baseDir, ModelCatalog.V8_PLE_WARMSEED_FILENAME)
                    .takeIf { it.isFile && it.length() > 0L }
                    ?.absolutePath
                    ?: ""
                val defaultFrspecVocabPath = (if (isV50Trunk) {
                    listOf(ModelCatalog.V50_FRSPEC_VOCAB_FILENAME, ModelCatalog.V8_FRSPEC_VOCAB_FILENAME)
                } else {
                    listOf(ModelCatalog.V8_FRSPEC_VOCAB_FILENAME)
                }).firstNotNullOfOrNull { name ->
                    File(baseDir, name).takeIf { it.isFile && it.length() > 0L }?.absolutePath
                } ?: ""
                val defaultAceGspRes = AceGspVerifier.locateVerifiedOfficialInDirs(
                    dirs = listOf(baseDir),
                    preferV50 = isV50Trunk,
                    requireGenerationMatch = true,
                )
                val defaultAceGspPath = defaultAceGspRes.takeIf { it.verified }?.filePath.orEmpty()
                val resolvedAceGspPath = if (intent != null && intent.hasExtra(EXTRA_ACE_GSP_PATH)) {
                    intent.getStringExtra(EXTRA_ACE_GSP_PATH).orEmpty().trim()
                } else {
                    defaultAceGspPath
                }
                val resolvedAceGspExpectedSha = if (intent != null && intent.hasExtra(EXTRA_ACE_GSP_EXPECTED_SHA256)) {
                    intent.getStringExtra(EXTRA_ACE_GSP_EXPECTED_SHA256).orEmpty().trim()
                } else {
                    AceGspVerifier.expectedSha256ForFilename(File(resolvedAceGspPath).name)
                        ?: if (isV50Trunk) AceGspVerifier.V50_EXPECTED_SHA256 else AceGspVerifier.EXPECTED_SHA256
                }
                // PR #193 P2-1 polish: avoid Main-thread sibling file reads when caller already passed both extras;
                // background buildV11EnvPlan() still performs fail-closed fallback discovery if empty.
                val hasPermExtra = intent != null && intent.hasExtra(EXTRA_EXPERT_PERM_PATH)
                val hasProfileExtra = intent != null && intent.hasExtra(EXTRA_EXPERT_PROFILE_PATH)
                val defaultSidecars = if (!hasPermExtra || !hasProfileExtra) {
                    if (SafZeroCopyByomMount.isContentUri(resolvedModelPath)) {
                        ModelCatalog.TrunkSidecarPaths()
                    } else {
                        ModelCatalog.resolveTrunkSidecarPaths(File(resolvedModelPath))
                    }
                } else {
                    ModelCatalog.TrunkSidecarPaths()
                }

                return StartConfig(
                    modelPath = resolvedModelPath,
                    engramPath = intent?.getStringExtra(EXTRA_ENGRAM_PATH) ?: defaultEngram,
                    tokenizerPath = intent?.getStringExtra(EXTRA_TOKENIZER_PATH)?.ifBlank { defaultTok } ?: defaultTok,
                    dflash2Path = intent?.getStringExtra(EXTRA_DFLASH2_PATH) ?: defaultDflash,
                    visionPath = intent?.getStringExtra(EXTRA_VISION_PATH) ?: defaultVision,
                    bindHost = intent?.getStringExtra(EXTRA_BIND_HOST)?.ifBlank { "127.0.0.1" } ?: "127.0.0.1",
                    port = intent?.getIntExtra(EXTRA_PORT, HarmonyPreferences.DEFAULT_PORT) ?: HarmonyPreferences.DEFAULT_PORT,
                    apiKey = intent?.getStringExtra(EXTRA_API_KEY) ?: "",
                    maxContext = intent?.getIntExtra(EXTRA_MAX_CONTEXT, HarmonyPreferences.DEFAULT_MAX_CONTEXT)
                        ?: HarmonyPreferences.DEFAULT_MAX_CONTEXT,
                    ramBudgetMb = intent?.getIntExtra(EXTRA_RAM_BUDGET_MB, 0) ?: 0,
                    enableShortlist = intent?.getBooleanExtra(EXTRA_ENABLE_SHORTLIST, true) ?: true,
                    moeTier2Mode = intent?.getStringExtra(EXTRA_MOE_TIER2_MODE)?.ifBlank { "dma40" } ?: "dma40",
                    keepEngineLoaded = intent?.getBooleanExtra(EXTRA_KEEP_LOADED, false) ?: false,
                    forceCpuFallback = intent?.getBooleanExtra(EXTRA_FORCE_CPU, false) ?: false,
                    denseOverlayPath = intent?.getStringExtra(EXTRA_DENSE_OVERLAY_PATH) ?: "",
                    lmHeadW2Path = intent?.getStringExtra(EXTRA_LM_HEAD_W2_PATH) ?: defaultLmHeadW2,
                    prefixCacheRamSlots = HarmonyPreferences.clampPrefixCacheRamSlots(
                        intent?.getIntExtra(EXTRA_PREFIX_CACHE_RAM_SLOTS, HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO)
                            ?: HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
                    ),
                    moeTopK = HarmonyPreferences.clampMoeTopK(
                        intent?.getIntExtra(EXTRA_MOE_TOP_K, HarmonyPreferences.DEFAULT_MOE_TOP_K)
                            ?: HarmonyPreferences.DEFAULT_MOE_TOP_K,
                    ),
                    prefillGpuShare = HarmonyPreferences.clampPrefillGpuShare(
                        intent?.getIntExtra(EXTRA_PREFILL_GPU_SHARE, HarmonyPreferences.DEFAULT_PREFILL_GPU_SHARE)
                            ?: HarmonyPreferences.DEFAULT_PREFILL_GPU_SHARE,
                    ),
                    stateCacheEnabled = intent?.getBooleanExtra(
                        EXTRA_STATE_CACHE_ENABLED,
                        HarmonyPreferences.DEFAULT_STATE_CACHE_ENABLED,
                    ) ?: HarmonyPreferences.DEFAULT_STATE_CACHE_ENABLED,
                    stateCacheDir = intent?.getStringExtra(EXTRA_STATE_CACHE_DIR) ?: "",
                    stateCacheMaxMb = HarmonyPreferences.clampStateCacheMaxMb(
                        intent?.getIntExtra(EXTRA_STATE_CACHE_MAX_MB, HarmonyPreferences.DEFAULT_STATE_CACHE_MAX_MB)
                            ?: HarmonyPreferences.DEFAULT_STATE_CACHE_MAX_MB,
                    ),
                    twoPassPrefillEnabled = intent?.getBooleanExtra(
                        EXTRA_TWO_PASS_PREFILL_ENABLED,
                        HarmonyPreferences.DEFAULT_TWO_PASS_PREFILL,
                    ) ?: HarmonyPreferences.DEFAULT_TWO_PASS_PREFILL,
                    twoPassKSuper = HarmonyPreferences.clampTwoPassKSuper(
                        intent?.getIntExtra(EXTRA_TWO_PASS_K_SUPER, HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER)
                            ?: HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER,
                    ),
                    localApiServerEnabled = intent?.getBooleanExtra(
                        EXTRA_LOCAL_API_ENABLED,
                        HarmonyPreferences.DEFAULT_LOCAL_API_SERVER_ENABLED,
                    ) ?: HarmonyPreferences.DEFAULT_LOCAL_API_SERVER_ENABLED,
                    v8AutoEffortEnabled = intent?.getBooleanExtra(
                        EXTRA_V8_AUTO_EFFORT,
                        HarmonyPreferences.DEFAULT_V8_AUTO_EFFORT,
                    ) ?: HarmonyPreferences.DEFAULT_V8_AUTO_EFFORT,
                    v8NoiseGateEnabled = intent?.getBooleanExtra(
                        EXTRA_V8_NOISE_GATE,
                        HarmonyPreferences.DEFAULT_V8_NOISE_GATE,
                    ) ?: HarmonyPreferences.DEFAULT_V8_NOISE_GATE,
                    quranDbPath = if (intent != null && intent.hasExtra(EXTRA_V8_QURAN_DB_PATH)) {
                        intent.getStringExtra(EXTRA_V8_QURAN_DB_PATH).orEmpty().trim()
                    } else {
                        defaultQuranDbPath
                    },
                    engramWarmseedPath = if (intent != null && intent.hasExtra(EXTRA_V8_ENGRAM_WARMSEED_PATH)) {
                        intent.getStringExtra(EXTRA_V8_ENGRAM_WARMSEED_PATH).orEmpty().trim()
                    } else {
                        defaultWarmseedPath
                    },
                    frspecVocabPath = if (intent != null && intent.hasExtra(EXTRA_V8_FRSPEC_VOCAB_PATH)) {
                        intent.getStringExtra(EXTRA_V8_FRSPEC_VOCAB_PATH).orEmpty().trim()
                    } else {
                        defaultFrspecVocabPath
                    },
                    expertPermPath = if (intent != null && intent.hasExtra(EXTRA_EXPERT_PERM_PATH)) {
                        intent.getStringExtra(EXTRA_EXPERT_PERM_PATH).orEmpty().trim()
                    } else {
                        defaultSidecars.expertPermPath
                    },
                    expertProfilePath = if (intent != null && intent.hasExtra(EXTRA_EXPERT_PROFILE_PATH)) {
                        intent.getStringExtra(EXTRA_EXPERT_PROFILE_PATH).orEmpty().trim()
                    } else {
                        defaultSidecars.expertProfilePath
                    },
                    moeCacheMode = MoeCacheMode.fromWire(
                        intent?.getStringExtra(EXTRA_MOE_CACHE_MODE),
                    ),
                    aceColdMissSkipEnabled = intent?.getBooleanExtra(
                        EXTRA_ACE_COLD_MISS_SKIP,
                        HarmonyPreferences.DEFAULT_ACE_COLD_MISS_SKIP,
                    ) ?: HarmonyPreferences.DEFAULT_ACE_COLD_MISS_SKIP,
                    aceGspPath = resolvedAceGspPath,
                    aceGspExpectedSha256 = resolvedAceGspExpectedSha,
                    voiceHexagonNpuOffloadEnabled = intent?.getBooleanExtra(
                        EXTRA_VOICE_NPU_OFFLOAD,
                        HarmonyPreferences.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD,
                    ) ?: HarmonyPreferences.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD,
                    horizonKvRefreshMode = HorizonKvRefreshMode.fromWire(
                        intent?.getStringExtra(EXTRA_HORIZON_KV_REFRESH_MODE),
                    ),
                    kvAeadEncryptionEnabled = intent?.getBooleanExtra(
                        EXTRA_KV_AEAD_ENCRYPTION,
                        HarmonyPreferences.DEFAULT_KV_AEAD_ENCRYPTION,
                    ) ?: HarmonyPreferences.DEFAULT_KV_AEAD_ENCRYPTION,
                    strictFastPathEnabled = intent?.getBooleanExtra(
                        EXTRA_STRICT_FASTPATH,
                        HarmonyPreferences.DEFAULT_STRICT_FASTPATH,
                    ) ?: HarmonyPreferences.DEFAULT_STRICT_FASTPATH,
                )
            }
        }
    }

    companion object {
        const val CHANNEL_ID = "harmony_engine_fgs"
        const val NOTIF_ID = 4101
        const val BUSY_POLL_INTERVAL_MS = 1_000L
        const val IDLE_POLL_INTERVAL_MS = 30_000L
        const val IDLE_AUTO_UNLOAD_MS = 15L * 60L * 1000L
        const val TEARDOWN_WAKELOCK_GRACE_MS = BoundedWakeLockGracePolicy.TEARDOWN_GRACE_MS
        const val EXTRA_EXPECTED_GENERATION = "extra_expected_generation"
        private const val WAKELOCK_TIMEOUT_MS = 10L * 60L * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 5L * 60L * 1000L
        private const val LKG_STORAGE_SUBDIR = "engine_lkg"
        private const val LKG_EXIT_WATERMARK_FILENAME = "last_exit_ts.txt"

        const val ACTION_START = "com.harmony.qwen4.action.START_ENGINE"
        const val ACTION_STOP = "com.harmony.qwen4.action.STOP_ENGINE"
        const val ACTION_BIND_CLIENT = "com.harmony.qwen4.action.BIND_ENGINE_CLIENT"
        const val ACTION_PROBE = "com.harmony.qwen4.action.PROBE_NPU"
        const val ACTION_RUN_IMAGE_GENERATION = "com.harmony.qwen4.action.RUN_IMAGE_GENERATION"
        const val ACTION_CANCEL_IMAGE_GENERATION = "com.harmony.qwen4.action.CANCEL_IMAGE_GENERATION"
        const val ACTION_RUN_EPHEMERAL_STAGE = "com.harmony.qwen4.action.RUN_EPHEMERAL_STAGE"
        const val ACTION_CANCEL_EPHEMERAL_STAGE = "com.harmony.qwen4.action.CANCEL_EPHEMERAL_STAGE"
        const val ACTION_SET_API_HUB_KEEP_AWAKE = "com.harmony.qwen4.action.SET_API_HUB_KEEP_AWAKE"
        const val EXTRA_API_HUB_KEEP_AWAKE = "extra_api_hub_keep_awake"
        const val ACTION_RECONFIGURE_LOCAL_API = "com.harmony.qwen4.action.RECONFIGURE_LOCAL_API"
        const val EXTRA_LOCAL_API_ENABLED = "extra_local_api_enabled"
        const val EXTRA_LOCAL_API_LAN_ACCESS = "extra_local_api_lan_access"
        const val ACTION_ENGINE_STATE_BROADCAST = "com.harmony.qwen4.action.ENGINE_STATE"

        fun buildSetApiHubKeepAwakeIntent(context: Context, enabled: Boolean): Intent =
            Intent(context, HarmonyEngineService::class.java).apply {
                action = ACTION_SET_API_HUB_KEEP_AWAKE
                putExtra(EXTRA_API_HUB_KEEP_AWAKE, enabled)
            }

        fun buildReconfigureLocalApiIntent(context: Context, cfg: LocalApiServerConfig): Intent =
            Intent(context, HarmonyEngineService::class.java).apply {
                action = ACTION_RECONFIGURE_LOCAL_API
                putExtra(EXTRA_LOCAL_API_ENABLED, cfg.enabled)
                putExtra(EXTRA_LOCAL_API_LAN_ACCESS, cfg.lanAccessEnabled)
                putExtra(EXTRA_BIND_HOST, cfg.effectiveBindHost)
                putExtra(EXTRA_PORT, cfg.safePort)
                putExtra(EXTRA_API_KEY, cfg.effectiveServiceApiKey)
            }
        const val ACTION_PROBE_RESULT_BROADCAST = "com.harmony.qwen4.action.PROBE_RESULT"
        const val ACTION_IMAGE_GEN_PROGRESS_BROADCAST = "com.harmony.qwen4.action.IMAGE_GEN_PROGRESS"
        const val ACTION_IMAGE_GEN_RESULT_BROADCAST = "com.harmony.qwen4.action.IMAGE_GEN_RESULT"

        const val SUSPEND_STATE_FILENAME = "handoff_suspend.q4state"
        private const val PID_DEATH_BINDER_TIMEOUT_MS = 2_500L
        private const val PID_EXIT_POLL_INTERVAL_MS = 250L
        private const val PID_EXIT_POLL_ATTEMPTS = 8
        private const val VTCM_RESUME_BACKOFF_STEP_MS = 250L
        private const val VTCM_RESUME_MAX_ATTEMPTS = 3

        /**
         * Resolves the `.q4state` spill path for `nativeSuspendEngine` / `nativeResumeEngine`.
         * Strictly returns `""` in Temporary / Incognito mode so ZERO bytes of Incognito KV/GDN
         * state are ever written to UFS flash (`#1074` / `#1076`).
         */
        fun resolveSuspendStatePath(cacheDir: File, isIncognito: Boolean): String =
            if (isIncognito) "" else File(cacheDir, SUSPEND_STATE_FILENAME).absolutePath

        /**
         * Removes any orphaned `handoff_suspend.q4state` (and `.tmp*` siblings) from [cacheDir].
         */
        fun clearOrphanedSuspendState(cacheDir: File): Int {
            var removed = 0
            cacheDir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val n = f.name
                val isSuspendOrAeadTmp = n.startsWith(SUSPEND_STATE_FILENAME) ||
                    n.endsWith(".q4state.dlog", ignoreCase = true) ||
                    n.endsWith(".q4ae", ignoreCase = true) ||
                    n.endsWith(".q4ph", ignoreCase = true)
                if (isSuspendOrAeadTmp) {
                    if (runCatching { f.delete() }.getOrDefault(false)) removed++
                }
            }
            return removed
        }

        const val EXTRA_EPHEMERAL_SERVICE_CLASS = "extra_ephemeral_service_class"
        const val EXTRA_EPHEMERAL_PROCESS_SUFFIX = "extra_ephemeral_process_suffix"
        const val EXTRA_IMAGE_BATCH_JSON = "extra_image_batch_json"
        const val EXTRA_IMAGE_BATCH_RESULTS_JSON = "extra_image_batch_results_json"

        const val EXTRA_IMAGE_JOB_ID = "extra_image_job_id"
        const val EXTRA_IMAGE_PROMPT = "extra_image_prompt"
        const val EXTRA_IMAGE_REF_PATH = "extra_image_ref_path"
        const val EXTRA_IMAGE_OUT_PATH = "extra_image_out_path"
        const val EXTRA_IMAGE_DIT_PATH = "extra_image_dit_path"
        const val EXTRA_IMAGE_TE_PATH = "extra_image_te_path"
        const val EXTRA_IMAGE_VAE_PATH = "extra_image_vae_path"
        const val EXTRA_IMAGE_MODEL_LABEL = "extra_image_model_label"
        const val EXTRA_IMAGE_WIDTH = "extra_image_width"
        const val EXTRA_IMAGE_HEIGHT = "extra_image_height"
        const val EXTRA_IMAGE_STEPS = "extra_image_steps"
        const val EXTRA_IMAGE_SEED = "extra_image_seed"
        const val EXTRA_IMAGE_REQUIRED_MB = "extra_image_required_mb"
        const val EXTRA_IMAGE_IS_INCOGNITO = "extra_image_is_incognito"
        const val EXTRA_IMAGE_OUTPUT_RGBA = "extra_image_output_rgba"
        const val EXTRA_IMAGE_LAYER_COUNT = "extra_image_layer_count"
        const val EXTRA_IMAGE_DIT_CACHE_MB = "extra_image_dit_cache_mb"
        const val EXTRA_IMAGE_ENABLE_GPU_VAE = "extra_image_enable_gpu_vae"
        const val EXTRA_IMAGE_FLUX2_CANVAS_PATH = "extra_image_flux2_canvas_path"
        const val EXTRA_IMAGE_FLUX2_MASK_PATH = "extra_image_flux2_mask_path"
        const val EXTRA_IMAGE_FLUX2_SNAPBACK_LOCK = "extra_image_flux2_snapback_lock"
        const val EXTRA_IMAGE_FLUX2_DENOISE_STRENGTH = "extra_image_flux2_denoise_strength"
        const val EXTRA_IMAGE_FLUX2_DIFF_DIFFUSION = "extra_image_flux2_diff_diffusion"
        const val EXTRA_IMAGE_FLUX2_MASK_FEATHER_PX = "extra_image_flux2_mask_feather_px"
        const val EXTRA_IMAGE_FLUX2_FACEFIX = "extra_image_flux2_facefix"
        const val EXTRA_IMAGE_FLUX2_FACEFIX_DENOISE = "extra_image_flux2_facefix_denoise"
        const val EXTRA_IMAGE_FLUX2_STREAM_2SLOT = "extra_image_flux2_stream_2slot"
        const val EXTRA_IMAGE_FLUX2_VAE_TILED_BPB = "extra_image_flux2_vae_tiled_bpb"
        const val EXTRA_IMAGE_FLUX2_VAE_TILE_PX = "extra_image_flux2_vae_tile_px"
        const val EXTRA_IMAGE_TAEF2_PREVIEW_PATH = "extra_image_taef2_preview_path"
        const val EXTRA_IMAGE_UPSCALER_PATH = "extra_image_upscaler_path"
        const val EXTRA_IMAGE_UPSCALE_FACTOR = "extra_image_upscale_factor"
        const val EXTRA_IMAGE_UPSCALE_ONLY = "extra_image_upscale_only"
        const val EXTRA_IMAGE_PHASE = "extra_image_phase"
        const val EXTRA_IMAGE_STEP = "extra_image_step"
        const val EXTRA_IMAGE_TOTAL_STEPS = "extra_image_total_steps"
        const val EXTRA_IMAGE_PREVIEW_RGB = "extra_image_preview_rgb"
        const val EXTRA_IMAGE_PREVIEW_WIDTH = "extra_image_preview_width"
        const val EXTRA_IMAGE_PREVIEW_HEIGHT = "extra_image_preview_height"
        const val EXTRA_IMAGE_SUCCESS = "extra_image_success"
        const val EXTRA_IMAGE_CANCELLED = "extra_image_cancelled"
        const val EXTRA_IMAGE_ERROR_MSG = "extra_image_error_msg"
        const val EXTRA_IMAGE_ELAPSED_MS = "extra_image_elapsed_ms"

        const val EXTRA_MODEL_PATH = "extra_model_path"
        const val EXTRA_ENGRAM_PATH = "extra_engram_path"
        const val EXTRA_TOKENIZER_PATH = "extra_tokenizer_path"
        const val EXTRA_DFLASH2_PATH = "extra_dflash2_path"
        const val EXTRA_VISION_PATH = "extra_vision_path"
        const val EXTRA_BIND_HOST = "extra_bind_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_API_KEY = "extra_api_key"
        const val EXTRA_MAX_CONTEXT = "extra_max_context"
        const val EXTRA_RAM_BUDGET_MB = "extra_ram_budget_mb"
        const val EXTRA_ENABLE_SHORTLIST = "extra_enable_shortlist"
        const val EXTRA_MOE_TIER2_MODE = "extra_moe_tier2_mode"
        const val EXTRA_KEEP_LOADED = "extra_keep_loaded"
        const val EXTRA_FORCE_CPU = "extra_force_cpu"
        const val EXTRA_DENSE_OVERLAY_PATH = "extra_dense_overlay_path"
        const val EXTRA_LM_HEAD_W2_PATH = "extra_lm_head_w2_path"
        const val EXTRA_PREFIX_CACHE_RAM_SLOTS = "extra_prefix_cache_ram_slots"
        const val EXTRA_MOE_TOP_K = "extra_moe_top_k"
        const val EXTRA_PREFILL_GPU_SHARE = "extra_prefill_gpu_share"
        const val EXTRA_STATE_CACHE_ENABLED = "extra_state_cache_enabled"
        const val EXTRA_STATE_CACHE_DIR = "extra_state_cache_dir"
        const val EXTRA_STATE_CACHE_MAX_MB = "extra_state_cache_max_mb"
        const val EXTRA_TWO_PASS_PREFILL_ENABLED = "extra_two_pass_prefill_enabled"
        const val EXTRA_TWO_PASS_K_SUPER = "extra_two_pass_k_super"
        const val EXTRA_V8_REFLEX_FASTPATH = "extra_v8_reflex_fastpath"
        const val EXTRA_V8_AUTO_EFFORT = "extra_v8_auto_effort"
        const val EXTRA_V8_NOISE_GATE = "extra_v8_noise_gate"
        const val EXTRA_V8_NOTES_DB_PATH = "extra_v8_notes_db_path"
        const val EXTRA_V8_QURAN_DB_PATH = "extra_v8_quran_db_path"
        const val EXTRA_V8_ENGRAM_WARMSEED_PATH = "extra_v8_engram_warmseed_path"
        const val EXTRA_V8_FRSPEC_VOCAB_PATH = "extra_v8_frspec_vocab_path"
        const val EXTRA_EXPERT_PERM_PATH = "extra_v41_expert_perm_path"
        const val EXTRA_EXPERT_PROFILE_PATH = "extra_v41_expert_profile_path"
        const val EXTRA_MOE_CACHE_MODE = "extra_v41_moe_cache_mode"
        const val EXTRA_ACE_COLD_MISS_SKIP = "extra_v41_ace_cold_miss_skip"
        const val EXTRA_ACE_GSP_PATH = "extra_v41_ace_gsp_path"
        const val EXTRA_ACE_GSP_EXPECTED_SHA256 = "extra_v50_ace_gsp_expected_sha256"
        const val EXTRA_VOICE_NPU_OFFLOAD = "extra_v41_voice_npu_offload"
        const val EXTRA_HORIZON_KV_REFRESH_MODE = "extra_v42_horizon_kv_refresh_mode"
        const val EXTRA_KV_AEAD_ENCRYPTION = "extra_v42_kv_aead_encryption"
        const val EXTRA_STRICT_FASTPATH = "extra_v42_strict_fastpath"
        const val EXTRA_STATE_JSON = "extra_state_json"
        const val EXTRA_PROBE_JSON = "extra_probe_json"

        const val ENV_DENSE_OVERLAY = "HARMONY_DENSE_OVERLAY"
        const val ENV_LM_HEAD_W2 = "Q4_LM_HEAD_W2"
        const val ENV_LM_HEAD_W2_PATH = "Q4_LM_HEAD_W2_PATH"
        const val ENV_GPU_PASS_B = "Q4_GPU_PASS_B"
        const val ENV_PREFIX_CACHE_RAM_SLOTS = "HARMONY_PREFIX_CACHE_RAM_SLOTS"
        const val ENV_MOE_TOP_K = "HARMONY_MOE_TOP_K"
        const val ENV_PREFILL_GPU_SHARE = "HARMONY_PREFILL_GPU_SHARE"
        const val ENV_STATE_CACHE_DIR = "HARMONY_STATE_CACHE_DIR"
        const val ENV_STATE_CACHE_MAX_MB = "HARMONY_STATE_CACHE_MAX_MB"
        const val ENV_PREFILL_MODE = "HARMONY_PREFILL_MODE"
        const val ENV_K_SUPER = "HARMONY_K_SUPER"
        const val ENV_V8_AUTO_EFFORT = "HARMONY_V8_AUTO_EFFORT"
        const val ENV_QURAN_DB = "HARMONY_QURAN_DB"
        const val ENV_ENGRAM_WARMSEED = "HARMONY_ENGRAM_WARMSEED"
        const val ENV_FRSPEC_VOCAB = "HARMONY_FRSPEC_VOCAB"
        const val ENV_EXPERT_PERM = "Q4_EXPERT_PERM"
        const val ENV_EXPERT_PROFILE = "Q4_EXPERT_PROFILE"
        const val ENV_CECAR_MODE = "Q4_CECAR_MODE"
        const val ENV_CECAR_BETA = "Q4_CECAR_BETA"
        const val ENV_CECAR_KAPPA = "Q4_CECAR_KAPPA"
        const val ENV_ACE_GSP_PATH = "Q4_ACE_GSP_PATH"
        const val ENV_ACE_GSP_SHA256 = "Q4_ACE_GSP_SHA256"
        const val ENV_VOICE_NPU_OFFLOAD = "HARMONY_VOICE_NPU_OFFLOAD"
        // Harmony v4.2 Engine PR #307 (HorizonKV v0.5.1 + Ephemeral AEAD) & PR #309 ([q4:perf] strict gate)
        const val ENV_HKV_REFRESH_INTERVAL = "Q4_HKV_REFRESH_INTERVAL"
        const val ENV_HKV_STAGGER = "Q4_HKV_STAGGER"
        const val ENV_HKV_DRIFT_TAU = "Q4_HKV_DRIFT_TAU"
        const val ENV_HKV_ALLOW_RI16 = "Q4_HKV_ALLOW_RI16"
        const val ENV_KV_AEAD = "Q4_KV_AEAD"
        const val ENV_STRICT_FASTPATH = "HARMONY_STRICT_FASTPATH"
        const val ENV_VK_PIPELINE_CACHE = "Q4_VK_PIPELINE_CACHE"
        const val ENV_CACHE_DIR = "HARMONY_CACHE_DIR"

        /**
         * Pure deterministic V1.1 / v0.4.0 environment plan matching `src/android_jni.c` (0 JNI ABI breaks):
         * - non-null value -> `Os.setenv(key, value, true)`
         * - null value     -> `Os.unsetenv(key)` (fail-closed default / Auto)
         */
        fun buildV11EnvPlan(
            cfg: StartConfig,
            memTotalMb: Long,
            vulkanPipelineCachePath: String? = null,
            flashKvCacheDirPath: String? = null,
        ): Map<String, String?> {
            val validOverlay = cfg.denseOverlayPath.takeIf {
                it.isNotBlank() && ModelRepository.isOverlayReady(File(it))
            }
            val validLmHeadW2 = cfg.lmHeadW2Path.takeIf {
                it.isNotBlank() && ModelRepository.isOverlayReady(File(it))
            }
            val clampedRamSlots = HarmonyPreferences.clampPrefixCacheRamSlots(cfg.prefixCacheRamSlots)
            val is8GbTier = DeviceMemoryTierPolicy.classifyRamTier(memTotalMb) == DeviceRamTier.TIER_8GB
            val ramSlotsVal = when {
                is8GbTier -> "0" // 8 GB tier: strictly disk-only prefix cache (0 MiB RAM prefix slots)
                clampedRamSlots < 0 -> null
                else -> clampedRamSlots.toString()
            }
            val effTopK = HarmonyPreferences.resolveEffectiveMoeTopK(cfg.moeTopK, memTotalMb)
            val topKVal = if (effTopK > HarmonyPreferences.DEFAULT_MOE_TOP_K) effTopK.toString() else null
            val clampedGpuShare = HarmonyPreferences.clampPrefillGpuShare(cfg.prefillGpuShare)
            // Two-pass layer-major prefill uses Vulkan INT8 CoopMat Pass B (`Q4_GPU_PASS_B=auto`) for
            // P >= 512 with thermal shedding, while legacy Pass A split stays at 0%.
            val gpuShareVal = if (cfg.twoPassPrefillEnabled) {
                "0"
            } else {
                clampedGpuShare.toString()
            }
            val gpuPassBVal = if (clampedGpuShare > 0) "auto" else "0"
            val cleanStateDir = cfg.stateCacheDir.trim()
            val stateDirVal = if (cfg.stateCacheEnabled && cleanStateDir.isNotBlank()) cleanStateDir else null
            val stateMaxMbVal = if (stateDirVal != null) {
                HarmonyPreferences.clampStateCacheMaxMb(cfg.stateCacheMaxMb).toString()
            } else {
                null
            }
            val prefillModeVal = if (cfg.twoPassPrefillEnabled) "two-pass" else null
            val kSuperVal = if (cfg.twoPassPrefillEnabled) {
                val baseKSuper = HarmonyPreferences.clampTwoPassKSuper(cfg.twoPassKSuper)
                (if (is8GbTier) minOf(baseKSuper, 512) else baseKSuper).toString()
            } else {
                null
            }

            val validQuranDbPath = cfg.quranDbPath.trim().takeIf {
                it.isNotEmpty() && File(it).let { f -> f.isFile && f.length() > 0L }
            }
            val validWarmseedPath = cfg.engramWarmseedPath.trim().takeIf {
                it.isNotEmpty() && File(it).let { f -> f.isFile && f.length() > 0L }
            }
            val validFrspecVocabPath = cfg.frspecVocabPath.trim().takeIf {
                it.isNotEmpty() && File(it).let { f -> f.isFile && f.length() > 0L }
            }
            val modelFileForSidecars = cfg.modelPath.trim()
                .takeIf { it.isNotEmpty() && !SafZeroCopyByomMount.isContentUri(it) }
                ?.let(::File)
            val discoveredSidecars = modelFileForSidecars?.let { ModelCatalog.resolveTrunkSidecarPaths(it) }
                ?: ModelCatalog.TrunkSidecarPaths()
            val explicitPermPath = cfg.expertPermPath.trim().takeIf { p ->
                p.isNotEmpty() && File(p).let { f ->
                    f.isFile && f.length() >= 64L &&
                        HarmonyBinaryValidator.validateFile(f, ModelRole.PROFILE).valid
                }
            }
            val validExpertPermPath = explicitPermPath
                ?: discoveredSidecars.expertPermPath.takeIf { it.isNotEmpty() }
            val explicitProfilePath = cfg.expertProfilePath.trim().takeIf { p ->
                p.isNotEmpty() && File(p).let { f ->
                    f.isFile && f.length() >= 256L &&
                        HarmonyBinaryValidator.validateFile(f, ModelRole.PROFILE).valid
                }
            }
            val validExpertProfilePath = explicitProfilePath
                ?: discoveredSidecars.expertProfilePath.takeIf { it.isNotEmpty() }
            // Harmony v5.0 / v4.1 ACE Cold-Miss Skip (Watch-Your-Norms Eq. 4): fail-closed — ONLY
            // export Q4_ACE_GSP_PATH & Q4_ACE_GSP_SHA256 when toggle is ON AND the paired official
            // Q4AC table (q4ac_v50_gsp.bin or q4ac_v7_gsp.bin) passes full CRC32 + SHA-256 verification!
            val cleanAcePath = cfg.aceGspPath.trim()
            val expectedAceSha = cfg.aceGspExpectedSha256.trim().lowercase(java.util.Locale.ROOT)
                .ifEmpty {
                    if (cleanAcePath.isNotEmpty()) {
                        AceGspVerifier.expectedSha256ForFilename(File(cleanAcePath).name).orEmpty()
                    } else {
                        ""
                    }
                }
            val verifiedAcePath = if (cfg.aceColdMissSkipEnabled && cleanAcePath.isNotEmpty() && expectedAceSha.isNotEmpty()) {
                if (AceGspVerifier.isVerifiedFile(File(cleanAcePath), expectedAceSha)) {
                    cleanAcePath
                } else {
                    null
                }
            } else {
                null
            }
            val verifiedAceShaVal = if (verifiedAcePath != null) {
                expectedAceSha
            } else {
                null
            }
            val voiceNpuEnvVal = VoiceNpuStatusResolver.resolveEnvValue(
                offloadEnabled = cfg.voiceHexagonNpuOffloadEnabled,
                forceCpuFallback = cfg.forceCpuFallback,
            )
            val validVkCachePath = vulkanPipelineCachePath
                ?.trim()
                ?.takeIf { PrivateShaderCacheProvisioner.isSafePrivateFilePath(it) }
            val validFlashKvDir = flashKvCacheDirPath
                ?.trim()
                ?.takeIf { PrivateShaderCacheProvisioner.isSafePrivateDirectoryPath(it) }

            return linkedMapOf(
                ENV_DENSE_OVERLAY to validOverlay,
                ENV_LM_HEAD_W2 to if (validLmHeadW2 == null) "0" else null,
                ENV_LM_HEAD_W2_PATH to validLmHeadW2,
                ENV_GPU_PASS_B to gpuPassBVal,
                ENV_PREFIX_CACHE_RAM_SLOTS to ramSlotsVal,
                ENV_MOE_TOP_K to topKVal,
                ENV_PREFILL_GPU_SHARE to gpuShareVal,
                ENV_STATE_CACHE_DIR to stateDirVal,
                ENV_STATE_CACHE_MAX_MB to stateMaxMbVal,
                ENV_PREFILL_MODE to prefillModeVal,
                ENV_K_SUPER to kSuperVal,
                ENV_V8_AUTO_EFFORT to if (cfg.v8AutoEffortEnabled) "1" else "0",
                ENV_QURAN_DB to validQuranDbPath,
                ENV_ENGRAM_WARMSEED to validWarmseedPath,
                ENV_FRSPEC_VOCAB to validFrspecVocabPath,
                ENV_EXPERT_PERM to validExpertPermPath,
                ENV_EXPERT_PROFILE to validExpertProfilePath,
                ENV_CECAR_MODE to cfg.moeCacheMode.envMode,
                ENV_CECAR_BETA to cfg.moeCacheMode.envBeta,
                ENV_CECAR_KAPPA to cfg.moeCacheMode.envKappa,
                ENV_ACE_GSP_PATH to verifiedAcePath,
                ENV_ACE_GSP_SHA256 to verifiedAceShaVal,
                ENV_VOICE_NPU_OFFLOAD to voiceNpuEnvVal,
                ENV_HKV_REFRESH_INTERVAL to cfg.horizonKvRefreshMode.refreshInterval.toString(),
                ENV_HKV_STAGGER to "1",
                ENV_HKV_DRIFT_TAU to String.format(java.util.Locale.US, "%.2f", cfg.horizonKvRefreshMode.driftCosTau),
                ENV_HKV_ALLOW_RI16 to if (cfg.horizonKvRefreshMode.allowExtendedRi16) "1" else "0",
                ENV_KV_AEAD to if (cfg.kvAeadEncryptionEnabled) "1" else "0",
                ENV_STRICT_FASTPATH to if (cfg.strictFastPathEnabled) "1" else "0",
                ENV_VK_PIPELINE_CACHE to validVkCachePath,
                ENV_CACHE_DIR to validFlashKvDir,
            )
        }

        private val inFlightNativeStopThread = java.util.concurrent.atomic.AtomicReference<Thread?>(null)

        /**
         * Tracks process-wide asynchronous native `safeStopServer()` teardown across Service
         * destroy/recreate in the warm `:engine` process so a subsequent start joins teardown
         * before probing or calling `safeStartServer()`.
         */
        internal fun dispatchProcessNativeStopAsync(
            stopAction: () -> Unit,
        ): Thread {
            val priorRef = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
            lateinit var threadRef: Thread
            threadRef = Thread(
                {
                    try {
                        priorRef.get()?.let { prior ->
                            if (prior !== Thread.currentThread()) {
                                runCatching { prior.join(10_000L) }
                            }
                        }
                        runCatching { stopAction() }
                    } finally {
                        inFlightNativeStopThread.compareAndSet(threadRef, null)
                    }
                },
                "harmony-eng-stop",
            ).apply {
                isDaemon = true
            }
            priorRef.set(inFlightNativeStopThread.getAndSet(threadRef))
            threadRef.start()
            return threadRef
        }

        internal fun awaitInFlightNativeStop(timeoutMs: Long = 10_000L) {
            val t = inFlightNativeStopThread.get() ?: return
            if (t === Thread.currentThread()) return
            runCatching { t.join(timeoutMs.coerceAtLeast(1L)) }
        }

        /**
         * Formats actionable startup failure diagnostics combining native library load error and
         * native `EngineTelemetry.errorMsg` when `safeStartServer()` returns `rc != 0`.
         */
        fun formatStartupFailureMessage(
            rc: Int,
            nativeLoadError: String?,
            telemetryErrorMsg: String?,
        ): String {
            val cleanLoad = nativeLoadError?.trim().orEmpty()
            if (cleanLoad.isNotEmpty()) {
                return "Native engine unavailable ($cleanLoad)"
            }
            val cleanTel = telemetryErrorMsg?.trim().orEmpty()
            return if (cleanTel.isNotEmpty()) {
                "Engine failed to start (rc=$rc): $cleanTel"
            } else {
                "Engine failed to start (rc=$rc)"
            }
        }

        /**
         * Equivalent Wave 13–15 native CLI flags (`src/cli_main.c`) for diagnostics & parity verification.
         */
        fun buildWaveCliFlagsPreview(cfg: StartConfig): List<String> {
            val flags = mutableListOf<String>()
            val cleanStateDir = cfg.stateCacheDir.trim()
            if (cfg.stateCacheEnabled && cleanStateDir.isNotBlank()) {
                flags += "--state-cache-dir"
                flags += cleanStateDir
                flags += "--state-cache-max-mb"
                flags += HarmonyPreferences.clampStateCacheMaxMb(cfg.stateCacheMaxMb).toString()
            }
            if (cfg.twoPassPrefillEnabled) {
                flags += "--prefill-mode"
                flags += "two-pass"
                flags += "--k-super"
                flags += HarmonyPreferences.clampTwoPassKSuper(cfg.twoPassKSuper).toString()
            }
            return flags
        }

        /**
         * Equivalent Harmony v5.0 native CLI flags (`src/cli_main.c`):
         * `--auto-effort`.
         */
        fun buildV8CliFlagsPreview(cfg: StartConfig): List<String> {
            val flags = mutableListOf<String>()
            if (cfg.v8AutoEffortEnabled) {
                flags += "--auto-effort"
            }
            return flags
        }

        /**
         * Complete native CLI launch flag preview combining Wave 13–15 and Harmony V8 flags.
         */
        fun buildFullCliFlagsPreview(cfg: StartConfig): List<String> =
            buildWaveCliFlagsPreview(cfg) + buildV8CliFlagsPreview(cfg)

        private fun applyV11Environment(
            cfg: StartConfig,
            memTotalMb: Long,
            vulkanPipelineCachePath: String? = null,
            flashKvCacheDirPath: String? = null,
        ) {
            val plan = buildV11EnvPlan(
                cfg,
                memTotalMb,
                vulkanPipelineCachePath = vulkanPipelineCachePath,
                flashKvCacheDirPath = flashKvCacheDirPath,
            )
            for ((key, value) in plan) {
                runCatching {
                    if (value != null) {
                        Os.setenv(key, value, true)
                    } else {
                        Os.unsetenv(key)
                    }
                }
            }
            runCatching {
                val lmW2 = plan[ENV_LM_HEAD_W2_PATH]
                val gpuPassB = plan[ENV_GPU_PASS_B]
                android.util.Log.i(
                    "HarmonyEngineService",
                    "v5.0 env plan: W2_LMHEAD=${if (lmW2 != null) File(lmW2).name else "absent"}, " +
                        "Q4_GPU_PASS_B=$gpuPassB, prefill=${plan[ENV_PREFILL_MODE] ?: "single"}, " +
                        "k_super=${plan[ENV_K_SUPER] ?: "off"}, " +
                        "v8_auto_effort=${plan[ENV_V8_AUTO_EFFORT]}, " +
                        "cecar=${plan[ENV_CECAR_MODE] ?: "off"}, " +
                        "ace_gsp=${if (plan[ENV_ACE_GSP_PATH] != null) File(plan[ENV_ACE_GSP_PATH]!!).name else "off"}, " +
                        "voice_npu=${plan[ENV_VOICE_NPU_OFFLOAD] ?: "off"}",
                )
            }
        }

        fun buildStartIntent(context: Context, cfg: StartConfig): Intent {
            return Intent(context, HarmonyEngineService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODEL_PATH, cfg.modelPath)
                putExtra(EXTRA_ENGRAM_PATH, cfg.engramPath)
                putExtra(EXTRA_TOKENIZER_PATH, cfg.tokenizerPath)
                putExtra(EXTRA_DFLASH2_PATH, cfg.dflash2Path)
                putExtra(EXTRA_VISION_PATH, cfg.visionPath)
                putExtra(EXTRA_BIND_HOST, cfg.bindHost)
                putExtra(EXTRA_PORT, cfg.port)
                putExtra(EXTRA_API_KEY, cfg.apiKey)
                putExtra(EXTRA_MAX_CONTEXT, cfg.maxContext)
                putExtra(EXTRA_RAM_BUDGET_MB, cfg.ramBudgetMb)
                putExtra(EXTRA_ENABLE_SHORTLIST, cfg.enableShortlist)
                putExtra(EXTRA_MOE_TIER2_MODE, cfg.moeTier2Mode)
                putExtra(EXTRA_KEEP_LOADED, cfg.keepEngineLoaded)
                putExtra(EXTRA_FORCE_CPU, cfg.forceCpuFallback)
                putExtra(EXTRA_DENSE_OVERLAY_PATH, cfg.denseOverlayPath)
                putExtra(EXTRA_LM_HEAD_W2_PATH, cfg.lmHeadW2Path)
                putExtra(EXTRA_PREFIX_CACHE_RAM_SLOTS, cfg.prefixCacheRamSlots)
                putExtra(EXTRA_MOE_TOP_K, cfg.moeTopK)
                putExtra(EXTRA_PREFILL_GPU_SHARE, cfg.prefillGpuShare)
                putExtra(EXTRA_STATE_CACHE_ENABLED, cfg.stateCacheEnabled)
                putExtra(EXTRA_STATE_CACHE_DIR, cfg.stateCacheDir)
                putExtra(EXTRA_STATE_CACHE_MAX_MB, cfg.stateCacheMaxMb)
                putExtra(EXTRA_TWO_PASS_PREFILL_ENABLED, cfg.twoPassPrefillEnabled)
                putExtra(EXTRA_TWO_PASS_K_SUPER, cfg.twoPassKSuper)
                putExtra(EXTRA_LOCAL_API_ENABLED, cfg.localApiServerEnabled)
                putExtra(EXTRA_V8_AUTO_EFFORT, cfg.v8AutoEffortEnabled)
                putExtra(EXTRA_V8_NOISE_GATE, cfg.v8NoiseGateEnabled)
                putExtra(EXTRA_V8_QURAN_DB_PATH, cfg.quranDbPath)
                putExtra(EXTRA_V8_ENGRAM_WARMSEED_PATH, cfg.engramWarmseedPath)
                putExtra(EXTRA_V8_FRSPEC_VOCAB_PATH, cfg.frspecVocabPath)
                putExtra(EXTRA_EXPERT_PERM_PATH, cfg.expertPermPath)
                putExtra(EXTRA_EXPERT_PROFILE_PATH, cfg.expertProfilePath)
                putExtra(EXTRA_MOE_CACHE_MODE, cfg.moeCacheMode.wire)
                putExtra(EXTRA_ACE_COLD_MISS_SKIP, cfg.aceColdMissSkipEnabled)
                putExtra(EXTRA_ACE_GSP_PATH, cfg.aceGspPath)
                putExtra(EXTRA_ACE_GSP_EXPECTED_SHA256, cfg.aceGspExpectedSha256)
                putExtra(EXTRA_VOICE_NPU_OFFLOAD, cfg.voiceHexagonNpuOffloadEnabled)
                putExtra(EXTRA_HORIZON_KV_REFRESH_MODE, cfg.horizonKvRefreshMode.wire)
                putExtra(EXTRA_KV_AEAD_ENCRYPTION, cfg.kvAeadEncryptionEnabled)
                putExtra(EXTRA_STRICT_FASTPATH, cfg.strictFastPathEnabled)
            }
        }

        fun buildStopIntent(
            context: Context,
            expectedGeneration: Long = ServiceGenerationFence.UNFENCED_GENERATION,
        ): Intent {
            return Intent(context, HarmonyEngineService::class.java).apply {
                action = ACTION_STOP
                if (expectedGeneration > ServiceGenerationFence.UNFENCED_GENERATION) {
                    putExtra(EXTRA_EXPECTED_GENERATION, expectedGeneration)
                }
            }
        }

        fun buildProbeIntent(context: Context): Intent {
            return Intent(context, HarmonyEngineService::class.java).apply {
                action = ACTION_PROBE
            }
        }

        fun buildRunImageGenerationIntent(
            context: Context,
            jobId: String,
            prompt: String,
            refImagePath: String,
            outPngPath: String,
            ditPath: String,
            tePath: String,
            vaePath: String,
            modelLabel: String,
            width: Int,
            height: Int,
            steps: Int,
            seed: Long,
            requiredMb: Long,
            isIncognito: Boolean,
            outputRgba: Boolean = false,
            layerCount: Int = 1,
            ditCacheMb: Int = 0,
            enableGpuVae: Boolean = true,
            flux2Config: com.harmony.qwen4.image.Flux2StudioConfig? = null,
        ): Intent = Intent(context, HarmonyEngineService::class.java).apply {
            action = ACTION_RUN_IMAGE_GENERATION
            putExtra(EXTRA_IMAGE_JOB_ID, jobId)
            putExtra(EXTRA_IMAGE_PROMPT, prompt)
            putExtra(EXTRA_IMAGE_REF_PATH, refImagePath)
            putExtra(EXTRA_IMAGE_OUT_PATH, outPngPath)
            putExtra(EXTRA_IMAGE_DIT_PATH, ditPath)
            putExtra(EXTRA_IMAGE_TE_PATH, tePath)
            putExtra(EXTRA_IMAGE_VAE_PATH, vaePath)
            putExtra(EXTRA_IMAGE_MODEL_LABEL, modelLabel)
            putExtra(EXTRA_IMAGE_WIDTH, width)
            putExtra(EXTRA_IMAGE_HEIGHT, height)
            putExtra(EXTRA_IMAGE_STEPS, steps)
            putExtra(EXTRA_IMAGE_SEED, seed)
            putExtra(EXTRA_IMAGE_REQUIRED_MB, requiredMb)
            putExtra(EXTRA_IMAGE_IS_INCOGNITO, isIncognito)
            putExtra(EXTRA_IMAGE_OUTPUT_RGBA, outputRgba)
            putExtra(EXTRA_IMAGE_LAYER_COUNT, layerCount.coerceIn(1, 16))
            putExtra(EXTRA_IMAGE_DIT_CACHE_MB, ditCacheMb)
            putExtra(EXTRA_IMAGE_ENABLE_GPU_VAE, enableGpuVae)
            if (flux2Config != null) {
                putExtra(EXTRA_IMAGE_FLUX2_CANVAS_PATH, flux2Config.canvasImagePath)
                putExtra(EXTRA_IMAGE_FLUX2_MASK_PATH, flux2Config.maskImagePath)
                putExtra(EXTRA_IMAGE_FLUX2_SNAPBACK_LOCK, flux2Config.snapbackBackgroundLock)
                putExtra(EXTRA_IMAGE_FLUX2_DENOISE_STRENGTH, flux2Config.denoiseStrength)
                putExtra(EXTRA_IMAGE_FLUX2_DIFF_DIFFUSION, flux2Config.diffDiffusion)
                putExtra(EXTRA_IMAGE_FLUX2_MASK_FEATHER_PX, flux2Config.maskFeatherPx)
                putExtra(EXTRA_IMAGE_FLUX2_FACEFIX, flux2Config.facefixEnabled)
                putExtra(EXTRA_IMAGE_FLUX2_FACEFIX_DENOISE, flux2Config.facefixDenoise)
                putExtra(EXTRA_IMAGE_FLUX2_STREAM_2SLOT, flux2Config.stream2SlotEnabled)
                putExtra(EXTRA_IMAGE_FLUX2_VAE_TILED_BPB, flux2Config.vaeTiledBpbEnabled)
                putExtra(EXTRA_IMAGE_FLUX2_VAE_TILE_PX, flux2Config.vaeTilePx)
                putExtra(EXTRA_IMAGE_TAEF2_PREVIEW_PATH, flux2Config.taef2PreviewPath)
                putExtra(EXTRA_IMAGE_UPSCALER_PATH, flux2Config.upscalerModelPath)
                putExtra(EXTRA_IMAGE_UPSCALE_FACTOR, flux2Config.upscaleFactor)
            }
        }

        /**
         * Builds an ephemeral `:image` 4× super-resolution upscale intent (`QuickSRNetLarge`,
         * `BSD-3-Clause`, scratch DIV2K) using the Single-Accelerator Hardware Lease.
         */
        fun buildRunImageUpscaleIntent(
            context: Context,
            jobId: String,
            upscalerModelPath: String,
            inPngPath: String,
            outPngPath: String,
            modelLabel: String,
            isIncognito: Boolean,
            scaleFactor: Int = com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_4X,
        ): Intent = Intent(context, HarmonyEngineService::class.java).apply {
            action = ACTION_RUN_IMAGE_GENERATION
            putExtra(EXTRA_IMAGE_JOB_ID, jobId)
            putExtra(EXTRA_IMAGE_UPSCALE_ONLY, true)
            putExtra(EXTRA_IMAGE_UPSCALER_PATH, upscalerModelPath)
            putExtra(EXTRA_IMAGE_REF_PATH, inPngPath)
            putExtra(EXTRA_IMAGE_OUT_PATH, outPngPath)
            putExtra(EXTRA_IMAGE_UPSCALE_FACTOR, scaleFactor)
            putExtra(EXTRA_IMAGE_MODEL_LABEL, modelLabel)
            putExtra(EXTRA_IMAGE_STEPS, 1)
            putExtra(EXTRA_IMAGE_REQUIRED_MB, 256L)
            putExtra(EXTRA_IMAGE_IS_INCOGNITO, isIncognito)
        }

        fun buildCancelImageGenerationIntent(context: Context): Intent =
            Intent(context, HarmonyEngineService::class.java).apply {
                action = ACTION_CANCEL_IMAGE_GENERATION
            }

        /**
         * Result of [evaluatePreStartNpuGate] executed strictly BEFORE `HarmonyNative.safeStartServer()`.
         */
        data class PreStartNpuGateDecision(
            val allowStart: Boolean,
            val effectiveDspDir: String,
            val token: NpuLeaseToken? = null,
            val failureTitle: String = "",
            val failureMessage: String = "",
            val riskLevel: NdGuardRiskLevel = NdGuardRiskLevel.NOMINAL,
        )

        /**
         * Pure-JVM testable NDGuard pre-start single-owner & API 29+ thermal gate:
         * - Records live thermal status into [npuLease].
         * - When Hexagon DSP is requested (`requestedDspDir.isNotEmpty()`):
         *   - Under `THERMAL_STATUS_CRITICAL` (`CRITICAL_UNLOAD`): **fail closed** (`allowStart = false`)
         *     before touching FastRPC / HTP DSP.
         *   - When another tenant owns the NPU: **fail closed to ARM64 CPU** (`effectiveDspDir = ""`).
         *   - Otherwise acquires `LLM_ENGINE` single-owner lease token BEFORE `safeStartServer()`.
         */
        internal fun evaluatePreStartNpuGate(
            requestedDspDir: String,
            thermalStatus: Int,
            npuLease: NdGuardNpuLease = NdGuardNpuLease.shared,
        ): PreStartNpuGateDecision {
            val snap = npuLease.onThermalStatusChanged(thermalStatus)
            val cleanedDsp = requestedDspDir.trim()
            if (cleanedDsp.isEmpty()) {
                return PreStartNpuGateDecision(
                    allowStart = true,
                    effectiveDspDir = "",
                    token = null,
                    riskLevel = snap.riskLevel,
                )
            }
            val leaseRes = npuLease.tryAcquire(
                tenant = NpuTenant.LLM_ENGINE,
                allowSameTenantReacquire = true,
            )
            if (leaseRes.granted) {
                return PreStartNpuGateDecision(
                    allowStart = true,
                    effectiveDspDir = cleanedDsp,
                    token = leaseRes.token,
                    riskLevel = leaseRes.riskLevel,
                )
            }
            if (leaseRes.riskLevel == NdGuardRiskLevel.CRITICAL_UNLOAD || snap.shouldPreemptUnload) {
                return PreStartNpuGateDecision(
                    allowStart = false,
                    effectiveDspDir = "",
                    token = null,
                    failureTitle = "Harmony Thermal Guard",
                    failureMessage = "Critical thermal status ($thermalStatus): blocked Hexagon NPU startup to protect device.",
                    riskLevel = NdGuardRiskLevel.CRITICAL_UNLOAD,
                )
            }
            return PreStartNpuGateDecision(
                allowStart = true,
                effectiveDspDir = "",
                token = null,
                riskLevel = leaseRes.riskLevel,
            )
        }

        internal data class PostHandoffResumeLeaseDecision(
            val allowNativeResume: Boolean,
            val token: NpuLeaseToken? = null,
            val failureMessage: String = "",
        )

        /**
         * Pure-JVM testable post-handoff `NdGuardNpuLease` re-acquisition helper (#223 item 10):
         * - When [hadNpuLeaseBeforeSuspend] is `false` (CPU-only fallback session) or
         *   [forceCpuFallback] is `true`, resumes without spuriously acquiring `LLM_ENGINE`.
         * - When [hadNpuLeaseBeforeSuspend] is `true`, acquires `LLM_ENGINE` strictly BEFORE
         *   calling `safeResumeEngine()`, failing closed if another tenant owns HMX or thermal
         *   status escalated to `CRITICAL`.
         */
        internal fun decidePostHandoffResumeLease(
            hadNpuLeaseBeforeSuspend: Boolean,
            forceCpuFallback: Boolean,
            npuLease: NdGuardNpuLease = NdGuardNpuLease.shared,
        ): PostHandoffResumeLeaseDecision {
            if (!hadNpuLeaseBeforeSuspend || forceCpuFallback) {
                return PostHandoffResumeLeaseDecision(allowNativeResume = true, token = null)
            }
            val reAcq = npuLease.tryAcquire(
                tenant = NpuTenant.LLM_ENGINE,
                allowSameTenantReacquire = true,
            )
            return if (reAcq.granted && reAcq.token != null) {
                PostHandoffResumeLeaseDecision(allowNativeResume = true, token = reAcq.token)
            } else {
                PostHandoffResumeLeaseDecision(
                    allowNativeResume = false,
                    token = null,
                    failureMessage = "Deferred engine NPU resume (${reAcq.reason})",
                )
            }
        }

        /**
         * Pure-JVM testable M4 SERENO thermal escalation helper for `HarmonyNative.safeSetThermalStatus`:
         * evaluates [serenoPacer] against [thermalSnapshot] + [fastRpcSnapshot] and returns
         * `decision.effectiveEngineThermalStatus(rawThermalStatus)` so cool-skin Hexagon FastRPC
         * blind spots escalate `:engine` to `THERMAL_STATUS_MODERATE (2)` without downgrading higher
         * raw OS thermal statuses or adding new JNI exports.
         */
        internal fun resolveSerenoEffectiveEngineThermalStatus(
            rawThermalStatus: Int,
            thermalSnapshot: com.harmony.qwen4.data.ThermalAndBatterySnapshot,
            fastRpcSnapshot: FastRpcRttSnapshot = FastRpcRttSnapshot(),
            serenoPacer: SerenoThermalPacingController = SerenoThermalPacingController.shared,
        ): Int {
            val decision = serenoPacer.evaluate(
                thermalSnapshot = thermalSnapshot,
                fastRpcSnapshot = fastRpcSnapshot,
            )
            return decision.effectiveEngineThermalStatus(rawThermalStatus)
        }
    }
}
