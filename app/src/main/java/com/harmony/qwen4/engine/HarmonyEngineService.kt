// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.system.Os
import androidx.core.app.NotificationCompat
import com.harmony.qwen4.MainActivity
import com.harmony.qwen4.R
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.models.ModelRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var startJob: Job? = null
    private var probeJob: Job? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockAcquireElapsedMs: Long = 0L
    private var wifiLock: WifiManager.WifiLock? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    @Volatile
    private var activePort: Int = HarmonyPreferences.DEFAULT_PORT

    @Volatile
    private var activeBindHost: String = "127.0.0.1"

    @Volatile
    private var activeModelLabel: String = "Standby"

    @Volatile
    private var keepLoaded: Boolean = false

    @Volatile
    private var attachedExternal: Boolean = false

    @Volatile
    private var lastError: String = ""

    private var lastNotifTitle: String = ""
    private var lastNotifText: String = ""

    private val healthClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(400, TimeUnit.MILLISECONDS)
        .readTimeout(400, TimeUnit.MILLISECONDS)
        .writeTimeout(400, TimeUnit.MILLISECONDS)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        registerThermalListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEngineAndSelf()
                return START_NOT_STICKY
            }
            ACTION_PROBE -> {
                runIsolatedFastRpcProbe()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val cfg = StartConfig.fromIntent(intent, this)
                activePort = cfg.port
                activeBindHost = cfg.bindHost
                activeModelLabel = File(cfg.modelPath).name.ifBlank { "Qwen4-35B-A3B" }
                keepLoaded = cfg.keepEngineLoaded
                lastError = ""

                enterForeground(
                    title = "Harmony Engine Starting…",
                    text = "1/4 Preparing NPU runtime • ${cfg.bindHost}:${cfg.port}/v1",
                )
                launchEngine(cfg)
            }
        }
        return START_NOT_STICKY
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
        startJob?.cancel()
        startJob = scope.launch {
            // 1. Validate LAN security invariant
            val bindErr = HarmonyPreferences.validateBindConfig(cfg.bindHost, cfg.apiKey)
            if (bindErr != null) {
                failAndStop("Harmony Engine Blocked", bindErr)
                return@launch
            }

            // 2. 400 ms health probe: attach cleanly if Termux / adb shell server is already live
            val externalHealth = probeLoopbackHealth(cfg.port)
            if (externalHealth != null && !HarmonyNative.safeIsRunning()) {
                attachedExternal = true
                activeModelLabel = externalHealth.modelProfile.ifBlank { "External Daemon" }
                recordProcessBreadcrumb("phase=ATTACHED_EXTERNAL;port=${cfg.port}")
                updateNotificationIfChanged(
                    title = "Harmony Attached (External) • $activeModelLabel",
                    text = "127.0.0.1:${cfg.port}/v1 • MemAvail ${externalHealth.memAvailMb.toInt()} MiB",
                )
                broadcastState(running = true, attached = true, loadStage = "4/4 Ready (External)")
                startMonitorLoop()
                requestTileRefresh()
                return@launch
            }

            // 3. Stage 1/4: Extract matching Hexagon DSP skeleton atomically (0644)
            recordProcessBreadcrumb("phase=EXTRACT_SKEL")
            broadcastState(running = false, loadStage = "1/4 Extracting Hexagon NPU…")
            val skel = DspSkelExtractor.extractIfNeeded(this@HarmonyEngineService)

            // 4. Verify required model & tokenizer files exist
            val modelFile = File(cfg.modelPath)
            val tokFile = File(cfg.tokenizerPath)
            if (!modelFile.isFile || modelFile.length() <= 0L) {
                val msg = "Model file missing. Download Qwen4 in Welcome or Models tab first."
                failAndStop("Harmony Engine Idle", msg)
                return@launch
            }
            if (!tokFile.isFile || tokFile.length() <= 0L) {
                val msg = "Tokenizer (tokenizer.q4t) missing. Download it in the Models tab."
                failAndStop("Harmony Engine Idle", msg)
                return@launch
            }

            // 5. Stage 2/4: Physical MemTotal + MemAvailable preflight (immune to OEM virtual RAM)
            recordProcessBreadcrumb("phase=PREFLIGHT")
            broadcastState(running = false, loadStage = "2/4 Mapping DMA-BUF…")
            val memInfo = MemoryGuard.readPhysicalMemInfo(this@HarmonyEngineService)
            val preflight = MemoryGuard.evaluatePreflight(
                memAvailMb = memInfo.memAvailMb,
                modelBytes = modelFile.length(),
                requestedBudgetMb = cfg.ramBudgetMb,
                memTotalMb = memInfo.memTotalMb,
                swapTotalMb = memInfo.swapTotalMb,
            )
            if (!preflight.allowed) {
                failAndStop("Harmony RAM Guard", preflight.reason)
                return@launch
            }

            // 6. Stage 3/4: Start native C11 Hexagon / ARM64 engine & loopback HTTP server
            val dspDir = if (!cfg.forceCpuFallback && skel.skelPresent) skel.dspDirPath else ""
            recordProcessBreadcrumb("phase=LOAD_WEIGHTS;budget=${preflight.recommendedRamBudgetMb};arch=${skel.selectedArch ?: "cpu"}")
            updateNotificationIfChanged(
                title = "Loading $activeModelLabel…",
                text = "3/4 Loading Qwen4 weights… (${preflight.recommendedRamBudgetMb} MiB budget)",
            )
            broadcastState(running = false, loadStage = "3/4 Loading Qwen4 weights…")

            attachedExternal = false
            if (cfg.stateCacheEnabled && cfg.stateCacheDir.isNotBlank()) {
                runCatching { File(cfg.stateCacheDir).mkdirs() }
            }
            // Apply V1.1 / v0.4.0 engine knobs cleanly via Os.setenv/unsetenv before nativeStartServer (0 JNI ABI breaks!)
            applyV11Environment(cfg, memInfo.memTotalMb)
            val rc = HarmonyNative.safeStartServer(
                modelPath = modelFile.absolutePath,
                engramPath = cfg.engramPath.takeIf { it.isNotBlank() && File(it).isFile } ?: "",
                tokenizerPath = tokFile.absolutePath,
                dflash2Path = cfg.dflash2Path.takeIf { it.isNotBlank() && File(it).isFile } ?: "",
                visionPath = cfg.visionPath.takeIf { it.isNotBlank() && File(it).isFile } ?: "",
                dspLibDir = dspDir,
                bindHost = cfg.bindHost,
                port = cfg.port,
                apiKey = cfg.apiKey,
                maxContext = cfg.maxContext,
                ramBudgetMb = preflight.recommendedRamBudgetMb,
                enableShortlist = if (cfg.enableShortlist) 1 else 0,
                moeTier2Mode = cfg.moeTier2Mode,
            )

            if (rc != 0) {
                val nativeErr = HarmonyNative.nativeLoadError
                val msg = if (!nativeErr.isNullOrBlank()) {
                    "Native engine unavailable ($nativeErr)"
                } else {
                    "Engine failed to start (rc=$rc)"
                }
                failAndStop("Harmony Engine Error", msg)
                return@launch
            }

            recordProcessBreadcrumb("phase=RUNNING;budget=${preflight.recommendedRamBudgetMb};arch=${skel.selectedArch ?: "cpu"}")
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null) {
                HarmonyNative.safeSetThermalStatus(pm.currentThermalStatus)
            }

            broadcastState(running = true, attached = false, loadStage = "4/4 Ready")
            startMonitorLoop()
            requestTileRefresh()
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

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var lastActivityElapsedMs = SystemClock.elapsedRealtime()
            var lastTotalReqs = -1L

            while (isActive) {
                val busy: Boolean
                if (attachedExternal) {
                    val h = probeLoopbackHealth(activePort)
                    if (h == null) {
                        stopEngineAndSelf()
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
                        if (lastError.isBlank()) lastError = "Engine stopped."
                        stopEngineAndSelf()
                        break
                    }
                    busy = HarmonyNative.safeIsBusy()
                    syncPowerLocks(busy = busy, lanMode = activeBindHost != "127.0.0.1")

                    val tel = EngineTelemetry.fromJson(
                        HarmonyNative.safeGetTelemetryJson(),
                        fallbackPort = activePort,
                        fallbackHost = activeBindHost,
                    )
                    if (busy || (tel.totalRequests > lastTotalReqs && lastTotalReqs >= 0L)) {
                        lastActivityElapsedMs = SystemClock.elapsedRealtime()
                    }
                    lastTotalReqs = tel.totalRequests

                    // 15-minute Idle Auto-Unload (monotonic clock, immune to NTP/timezone jumps)
                    val idleElapsedMs = SystemClock.elapsedRealtime() - lastActivityElapsedMs
                    if (!keepLoaded && !busy && idleElapsedMs >= IDLE_AUTO_UNLOAD_MS) {
                        lastError = "Idle 15 min: unloaded model to free RAM (auto-reloads on next prompt)."
                        stopEngineAndSelf()
                        break
                    }

                    val memMb = MemoryGuard.readMemAvailableMb(this@HarmonyEngineService)
                    val tpsSuffix = if (tel.lastWriteTps > 0.1) {
                        String.format(" • %.1f tok/s", tel.lastWriteTps)
                    } else {
                        ""
                    }
                    val label = tel.modelProfile.ifBlank { activeModelLabel }
                    val keepTag = if (keepLoaded) " • Pinned" else ""
                    updateNotificationIfChanged(
                        title = "$label • ${tel.backend}$tpsSuffix",
                        text = "$activeBindHost:$activePort/v1 • MemAvail $memMb MiB$keepTag",
                    )
                }

                // Adaptive wake cadence: 1 s while generating, 30 s when idle (30x fewer wakeups!)
                delay(if (busy) BUSY_POLL_INTERVAL_MS else IDLE_POLL_INTERVAL_MS)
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

    private fun syncPowerLocks(busy: Boolean, lanMode: Boolean) {
        if (busy) {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HarmonyQwen4::InferenceWake")?.apply {
                    setReferenceCounted(false)
                }
            }
            val nowElapsed = SystemClock.elapsedRealtime()
            val needsRenew = wakeLock?.isHeld != true ||
                (nowElapsed - lastWakeLockAcquireElapsedMs) >= WAKELOCK_RENEW_INTERVAL_MS
            if (needsRenew) {
                wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
                lastWakeLockAcquireElapsedMs = nowElapsed
            }

            if (lanMode) {
                if (wifiLock == null) {
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    @Suppress("DEPRECATION")
                    val mode = WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    wifiLock = wm?.createWifiLock(mode, "HarmonyQwen4::LanLowLatency")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                }
            } else {
                releaseWifiLock()
            }
        } else {
            releaseWakeLock()
            releaseWifiLock()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
            // Safe cleanup
        } finally {
            lastWakeLockAcquireElapsedMs = 0L
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {
            // Safe cleanup
        }
    }

    private fun registerThermalListener() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            HarmonyNative.safeSetThermalStatus(status)
        }
        thermalListener = listener
        try {
            pm.addThermalStatusListener(listener)
        } catch (_: Throwable) {
            // Ignore on emulators lacking thermal HAL
        }
    }

    private fun unregisterThermalListener() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val listener = thermalListener ?: return
        try {
            pm.removeThermalStatusListener(listener)
        } catch (_: Throwable) {
            // Ignore
        }
        thermalListener = null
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

    private fun stopEngineAndSelf() {
        monitorJob?.cancel()
        startJob?.cancel()
        releaseWakeLock()
        releaseWifiLock()
        if (!attachedExternal) {
            HarmonyNative.safeStopServer()
        }
        attachedExternal = false
        recordProcessBreadcrumb("phase=STOPPED")
        broadcastState(running = false, error = lastError)
        requestTileRefresh()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        startJob?.cancel()
        probeJob?.cancel()
        releaseWakeLock()
        releaseWifiLock()
        unregisterThermalListener()
        if (!attachedExternal) {
            HarmonyNative.safeStopServer()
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
        }
        nm.createNotificationChannel(channel)
    }

    private fun enterForeground(title: String, text: String) {
        lastNotifTitle = title
        lastNotifText = text
        val notif = buildNotification(title, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotificationIfChanged(title: String, text: String) {
        if (title == lastNotifTitle && text == lastNotifText) return
        lastNotifTitle = title
        lastNotifText = text
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(title, text))
    }

    private fun buildNotification(title: String, text: String): Notification {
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
            Intent(this, HarmonyEngineService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_harmony)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop & Unload", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun broadcastState(
        running: Boolean,
        attached: Boolean = false,
        loadStage: String = "",
        error: String = "",
    ) {
        val payload = JSONObject().apply {
            put("running", running)
            put("attached_external", attached)
            put("port", activePort)
            put("bind_host", activeBindHost)
            put("model_profile", activeModelLabel)
            put("load_stage", loadStage)
            put("error_msg", error)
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
        val prefixCacheRamSlots: Int = HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
        val moeTopK: Int = HarmonyPreferences.DEFAULT_MOE_TOP_K,
        val prefillGpuShare: Int = HarmonyPreferences.DEFAULT_PREFILL_GPU_SHARE,
        val stateCacheEnabled: Boolean = HarmonyPreferences.DEFAULT_STATE_CACHE_ENABLED,
        val stateCacheDir: String = "",
        val stateCacheMaxMb: Int = HarmonyPreferences.DEFAULT_STATE_CACHE_MAX_MB,
        val twoPassPrefillEnabled: Boolean = HarmonyPreferences.DEFAULT_TWO_PASS_PREFILL,
        val twoPassKSuper: Int = HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER,
    ) {
        companion object {
            fun fromIntent(intent: Intent?, context: Context): StartConfig {
                val baseDir = File(context.noBackupFilesDir, "models")
                val defaultModel = File(baseDir, "Qwen4-35B-A3B-Harmony-V5A_fitq_10g_ac.q4rm").takeIf { it.isFile }?.absolutePath
                    ?: File(baseDir, "Qwen4-35B-A3B-Harmony-V4_fitq_10g_ac.q4rm").takeIf { it.isFile }?.absolutePath
                    ?: File(baseDir, "V4_fitq_10g_base.q4rm").absolutePath
                val defaultTok = File(baseDir, "tokenizer.q4t").absolutePath
                val defaultEngram = File(baseDir, "engram_page4k_q4.q4e2").takeIf { it.isFile }?.absolutePath
                    ?: File(baseDir, "engram_page4k_i8.q4e2").absolutePath
                val defaultDflash = File(baseDir, "dflash2_harmony_v5_ac_swift_w4q8.q4d").takeIf { it.isFile }?.absolutePath
                    ?: File(baseDir, "dflash2_oceanz_hvx_w4q8.q4d").takeIf { it.isFile }?.absolutePath
                    ?: File(baseDir, "dflash2_hvx_w4q8.q4d").absolutePath
                val defaultVision = File(baseDir, "qwen4_vision_q8.q4v").absolutePath

                return StartConfig(
                    modelPath = intent?.getStringExtra(EXTRA_MODEL_PATH)?.ifBlank { defaultModel } ?: defaultModel,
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
        private const val WAKELOCK_TIMEOUT_MS = 10L * 60L * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 5L * 60L * 1000L

        const val ACTION_START = "com.harmony.qwen4.action.START_ENGINE"
        const val ACTION_STOP = "com.harmony.qwen4.action.STOP_ENGINE"
        const val ACTION_PROBE = "com.harmony.qwen4.action.PROBE_NPU"
        const val ACTION_ENGINE_STATE_BROADCAST = "com.harmony.qwen4.action.ENGINE_STATE"
        const val ACTION_PROBE_RESULT_BROADCAST = "com.harmony.qwen4.action.PROBE_RESULT"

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
        const val EXTRA_PREFIX_CACHE_RAM_SLOTS = "extra_prefix_cache_ram_slots"
        const val EXTRA_MOE_TOP_K = "extra_moe_top_k"
        const val EXTRA_PREFILL_GPU_SHARE = "extra_prefill_gpu_share"
        const val EXTRA_STATE_CACHE_ENABLED = "extra_state_cache_enabled"
        const val EXTRA_STATE_CACHE_DIR = "extra_state_cache_dir"
        const val EXTRA_STATE_CACHE_MAX_MB = "extra_state_cache_max_mb"
        const val EXTRA_TWO_PASS_PREFILL_ENABLED = "extra_two_pass_prefill_enabled"
        const val EXTRA_TWO_PASS_K_SUPER = "extra_two_pass_k_super"
        const val EXTRA_STATE_JSON = "extra_state_json"
        const val EXTRA_PROBE_JSON = "extra_probe_json"

        const val ENV_DENSE_OVERLAY = "HARMONY_DENSE_OVERLAY"
        const val ENV_PREFIX_CACHE_RAM_SLOTS = "HARMONY_PREFIX_CACHE_RAM_SLOTS"
        const val ENV_MOE_TOP_K = "HARMONY_MOE_TOP_K"
        const val ENV_PREFILL_GPU_SHARE = "HARMONY_PREFILL_GPU_SHARE"
        const val ENV_STATE_CACHE_DIR = "HARMONY_STATE_CACHE_DIR"
        const val ENV_STATE_CACHE_MAX_MB = "HARMONY_STATE_CACHE_MAX_MB"
        const val ENV_PREFILL_MODE = "HARMONY_PREFILL_MODE"
        const val ENV_K_SUPER = "HARMONY_K_SUPER"

        /**
         * Pure deterministic V1.1 / v0.4.0 environment plan matching `src/android_jni.c` (0 JNI ABI breaks):
         * - non-null value -> `Os.setenv(key, value, true)`
         * - null value     -> `Os.unsetenv(key)` (fail-closed default / Auto)
         */
        fun buildV11EnvPlan(cfg: StartConfig, memTotalMb: Long): Map<String, String?> {
            val validOverlay = cfg.denseOverlayPath.takeIf {
                it.isNotBlank() && ModelRepository.isOverlayReady(File(it))
            }
            val clampedRamSlots = HarmonyPreferences.clampPrefixCacheRamSlots(cfg.prefixCacheRamSlots)
            val ramSlotsVal = if (clampedRamSlots < 0) null else clampedRamSlots.toString()
            val effTopK = HarmonyPreferences.resolveEffectiveMoeTopK(cfg.moeTopK, memTotalMb)
            val topKVal = if (effTopK > HarmonyPreferences.DEFAULT_MOE_TOP_K) effTopK.toString() else null
            // Wave-13B two-pass layer-major prefill runs Solo NPU (forces GPU share to 0% cleanly)
            val gpuShareVal = if (cfg.twoPassPrefillEnabled) {
                "0"
            } else {
                HarmonyPreferences.clampPrefillGpuShare(cfg.prefillGpuShare).toString()
            }
            val cleanStateDir = cfg.stateCacheDir.trim()
            val stateDirVal = if (cfg.stateCacheEnabled && cleanStateDir.isNotBlank()) cleanStateDir else null
            val stateMaxMbVal = if (stateDirVal != null) {
                HarmonyPreferences.clampStateCacheMaxMb(cfg.stateCacheMaxMb).toString()
            } else {
                null
            }
            val prefillModeVal = if (cfg.twoPassPrefillEnabled) "two-pass" else null
            val kSuperVal = if (cfg.twoPassPrefillEnabled) {
                HarmonyPreferences.clampTwoPassKSuper(cfg.twoPassKSuper).toString()
            } else {
                null
            }

            return linkedMapOf(
                ENV_DENSE_OVERLAY to validOverlay,
                ENV_PREFIX_CACHE_RAM_SLOTS to ramSlotsVal,
                ENV_MOE_TOP_K to topKVal,
                ENV_PREFILL_GPU_SHARE to gpuShareVal,
                ENV_STATE_CACHE_DIR to stateDirVal,
                ENV_STATE_CACHE_MAX_MB to stateMaxMbVal,
                ENV_PREFILL_MODE to prefillModeVal,
                ENV_K_SUPER to kSuperVal,
            )
        }

        /**
         * Equivalent native CLI flags (`src/cli_main.c`) for diagnostics & parity verification.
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

        private fun applyV11Environment(cfg: StartConfig, memTotalMb: Long) {
            val plan = buildV11EnvPlan(cfg, memTotalMb)
            for ((key, value) in plan) {
                runCatching {
                    if (value != null) {
                        Os.setenv(key, value, true)
                    } else {
                        Os.unsetenv(key)
                    }
                }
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
                putExtra(EXTRA_PREFIX_CACHE_RAM_SLOTS, cfg.prefixCacheRamSlots)
                putExtra(EXTRA_MOE_TOP_K, cfg.moeTopK)
                putExtra(EXTRA_PREFILL_GPU_SHARE, cfg.prefillGpuShare)
                putExtra(EXTRA_STATE_CACHE_ENABLED, cfg.stateCacheEnabled)
                putExtra(EXTRA_STATE_CACHE_DIR, cfg.stateCacheDir)
                putExtra(EXTRA_STATE_CACHE_MAX_MB, cfg.stateCacheMaxMb)
                putExtra(EXTRA_TWO_PASS_PREFILL_ENABLED, cfg.twoPassPrefillEnabled)
                putExtra(EXTRA_TWO_PASS_K_SUPER, cfg.twoPassKSuper)
            }
        }

        fun buildStopIntent(context: Context): Intent {
            return Intent(context, HarmonyEngineService::class.java).apply {
                action = ACTION_STOP
            }
        }

        fun buildProbeIntent(context: Context): Intent {
            return Intent(context, HarmonyEngineService::class.java).apply {
                action = ACTION_PROBE
            }
        }
    }
}
