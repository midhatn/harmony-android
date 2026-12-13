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

/**
 * Lightweight transparent Activity launched via `TileService.startActivityAndCollapse()`
 * so starting `HarmonyEngineService` from the Quick Settings shade executes inside a
 * legitimate foreground Activity context (preventing Android 14–16
 * `ForegroundServiceStartNotAllowedException`), then finishes immediately (~30 ms).
 */
class TileStartProxyActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cmd = intent?.getStringExtra(EXTRA_COMMAND) ?: CMD_START
        val prefs = HarmonyPreferences(this)
        if (cmd == CMD_STOP) {
            startService(HarmonyEngineService.buildStopIntent(this))
        } else {
            val repo = ModelRepository(this)
            val cfg = repo.buildStartConfig(prefs)
            ContextCompat.startForegroundService(
                this,
                HarmonyEngineService.buildStartIntent(this, cfg),
            )
        }
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, HarmonyApiTileService::class.java),
            )
        }
        finish()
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
