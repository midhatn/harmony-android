// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.harmony.qwen4.R
import com.harmony.qwen4.data.HarmonyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 1-tap Android Quick Settings tile to start/stop the `:engine` OpenAI server
 * (`http://127.0.0.1:8080/v1`) for Harmony UI, Hermes APK, and Termux.
 *
 * Uses `unlockAndRun` + `startActivityAndCollapse(PendingIntent)` launching transparent
 * `TileStartProxyActivity` so Android 14–16 never throws `ForegroundServiceStartNotAllowedException`.
 */
class HarmonyApiTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(350, TimeUnit.MILLISECONDS)
        .readTimeout(350, TimeUnit.MILLISECONDS)
        .build()

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val prefs = HarmonyPreferences(this)
        val port = prefs.port
        unlockAndRun {
            scope.launch {
                val running = isServerAlive(port)
                val cmd = if (running) TileStartProxyActivity.CMD_STOP else TileStartProxyActivity.CMD_START
                withContext(Dispatchers.Main) {
                    launchTileProxy(cmd)
                    updateTileUi(
                        active = !running,
                        subtitle = if (running) getString(R.string.tile_api_stopping) else "127.0.0.1:$port",
                    )
                }
            }
        }
    }

    private fun launchTileProxy(command: String) {
        val intent = TileStartProxyActivity.buildIntent(this, command)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                if (command == TileStartProxyActivity.CMD_STOP) 902 else 901,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { probeClient.dispatcher.executorService.shutdown() }
        runCatching { probeClient.connectionPool.evictAll() }
        super.onDestroy()
    }

    private fun refreshTile() {
        val port = HarmonyPreferences(this).port
        scope.launch {
            val alive = isServerAlive(port)
            withContext(Dispatchers.Main) {
                updateTileUi(
                    active = alive,
                    subtitle = if (alive) "127.0.0.1:$port" else getString(R.string.tile_api_stopped),
                )
            }
        }
    }

    private fun isServerAlive(port: Int): Boolean {
        return try {
            val req = Request.Builder().url("http://127.0.0.1:$port/v1/health").get().build()
            probeClient.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Throwable) {
            false
        }
    }

    private fun updateTileUi(active: Boolean, subtitle: String) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_api_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        tile.updateTile()
    }
}
