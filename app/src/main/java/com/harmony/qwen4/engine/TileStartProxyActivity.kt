// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.models.ModelRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lightweight transparent Activity launched via `TileService.startActivityAndCollapse()`
 * so starting `HarmonyEngineService` from the Quick Settings shade executes inside a
 * legitimate foreground Activity context (preventing Android 14–16
 * `ForegroundServiceStartNotAllowedException`), performing disk/config work off the main thread.
 */
class TileStartProxyActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cmd = intent?.getStringExtra(EXTRA_COMMAND) ?: CMD_START
        if (cmd == CMD_STOP) {
            runCatching { stopService(Intent(this, HarmonyEngineService::class.java)) }
            requestTileRefresh()
            finish()
            return
        }

        val appCtx = applicationContext
        scope.launch {
            val cfg = withContext(Dispatchers.IO) {
                val prefs = HarmonyPreferences(appCtx)
                val repo = ModelRepository(appCtx)
                repo.buildStartConfig(prefs)
            }
            if (!isFinishing && !isDestroyed) {
                runCatching {
                    ContextCompat.startForegroundService(
                        this@TileStartProxyActivity,
                        HarmonyEngineService.buildStartIntent(this@TileStartProxyActivity, cfg),
                    )
                }
                requestTileRefresh()
                finish()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, HarmonyApiTileService::class.java),
            )
        }
    }

    companion object {
        const val EXTRA_COMMAND = "extra_tile_command"
        const val CMD_START = "start"
        const val CMD_STOP = "stop"

        fun buildIntent(context: Context, command: String): Intent {
            return Intent(context, TileStartProxyActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
                putExtra(EXTRA_COMMAND, command)
            }
        }
    }
}
