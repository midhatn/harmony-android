// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.harmony.qwen4.MainActivity
import com.harmony.qwen4.R

/**
 * 1-tap **"Harmony"** Android Quick Settings tile (ZERO permissions, ZERO Developer Options).
 *
 * - Tapping opens Harmony (`MainActivity`) immediately using Android 14–16 safe
 *   `startActivityAndCollapse(PendingIntent)`.
 * - On Android 10+ (API 29+), displays live active parallel-agent count as the tile subtitle.
 */
class HarmonyQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileUi()
    }

    override fun onClick() {
        super.onClick()
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                REQUEST_CODE_OPEN_HARMONY,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(launchIntent)
        }
    }

    private fun refreshTileUi() {
        val tile = qsTile ?: return
        val activeAgents = readActiveAgentCount(this)
        tile.label = getString(R.string.tile_harmony_label)
        tile.state = if (activeAgents > 0) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = formatSubtitle(
                activeAgents = activeAgents,
                activeFmt = getString(R.string.tile_harmony_active_agents, activeAgents),
                readyLabel = getString(R.string.tile_harmony_ready),
            )
        }
        tile.updateTile()
    }

    companion object {
        private const val PREFS_NAME = "harmony_quick_tile"
        private const val KEY_ACTIVE_AGENT_COUNT = "active_agent_count"
        private const val REQUEST_CODE_OPEN_HARMONY = 910

        fun formatSubtitle(activeAgents: Int, activeFmt: String, readyLabel: String): String =
            if (activeAgents > 0) activeFmt else readyLabel

        fun readActiveAgentCount(context: Context): Int = runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_ACTIVE_AGENT_COUNT, 0)
                .coerceAtLeast(0)
        }.getOrDefault(0)

        fun updateActiveAgentCount(context: Context, activeCount: Int) {
            val safe = activeCount.coerceAtLeast(0)
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getInt(KEY_ACTIVE_AGENT_COUNT, -1) == safe) return
            prefs.edit().putInt(KEY_ACTIVE_AGENT_COUNT, safe).apply()
            runCatching {
                requestListeningState(appCtx, ComponentName(appCtx, HarmonyQuickTileService::class.java))
            }
        }
    }
}
