// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.harmony.qwen4.R
import com.harmony.qwen4.ShortcutEntryActivity

/**
 * 1-tap **"Harmony"** Android Quick Settings tile (ZERO permissions, ZERO Developer Options).
 *
 * - Wraps locked-screen taps in `unlockAndRun` so tapping from the lock screen unlocks cleanly
 *   before launching Harmony through non-exported [ShortcutEntryActivity] using Android 14–16
 *   safe `startActivityAndCollapse(PendingIntent)`.
 * - On Android 10+ (API 29+), displays live active parallel-agent count as the tile subtitle.
 */
class HarmonyQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileUi()
    }

    override fun onClick() {
        super.onClick()
        dispatchTileClick(
            isLocked = isLocked,
            unlockAndRunAction = { action -> unlockAndRun(action) },
            launchAction = { launchHarmony() },
        )
    }

    private fun launchHarmony() {
        val launchIntent = ShortcutEntryActivity.buildIntent(
            context = this,
            action = ShortcutEntryActivity.ACTION_QS_TILE_OPEN,
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
        private const val KEY_ACTIVE_AGENT_PID = "active_agent_pid"
        private const val REQUEST_CODE_OPEN_HARMONY = 910

        fun formatSubtitle(activeAgents: Int, activeFmt: String, readyLabel: String): String =
            if (activeAgents > 0) activeFmt else readyLabel

        /**
         * Pure JVM-testable lock-screen-safe Quick Settings click dispatcher: wraps launch in
         * [unlockAndRunAction] whenever the device keyguard is locked.
         */
        fun dispatchTileClick(
            isLocked: Boolean,
            unlockAndRunAction: (Runnable) -> Unit,
            launchAction: () -> Unit,
        ) {
            if (isLocked) {
                unlockAndRunAction(Runnable { launchAction() })
            } else {
                launchAction()
            }
        }

        /**
         * Pure reconciler ensuring stale `active_agent_count` persisted before a crash, force-stop,
         * or reboot never pins the Quick Settings tile in `STATE_ACTIVE` forever.
         */
        fun reconcileActiveAgentCount(
            persistedCount: Int,
            persistedPid: Int,
            currentPid: Int,
        ): Int {
            if (persistedCount <= 0) return 0
            if (persistedPid <= 0 || persistedPid != currentPid) return 0
            return persistedCount
        }

        fun readActiveAgentCount(context: Context): Int = runCatching {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val persisted = prefs.getInt(KEY_ACTIVE_AGENT_COUNT, 0).coerceAtLeast(0)
            val persistedPid = prefs.getInt(KEY_ACTIVE_AGENT_PID, -1)
            val currentPid = android.os.Process.myPid()
            val effective = reconcileActiveAgentCount(persisted, persistedPid, currentPid)
            if (effective == 0 && persisted > 0) {
                prefs.edit()
                    .putInt(KEY_ACTIVE_AGENT_COUNT, 0)
                    .putInt(KEY_ACTIVE_AGENT_PID, currentPid)
                    .apply()
            }
            effective
        }.getOrDefault(0)

        fun updateActiveAgentCount(context: Context, activeCount: Int) {
            val safe = activeCount.coerceAtLeast(0)
            val currentPid = android.os.Process.myPid()
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getInt(KEY_ACTIVE_AGENT_COUNT, -1) == safe &&
                prefs.getInt(KEY_ACTIVE_AGENT_PID, -1) == currentPid
            ) {
                return
            }
            prefs.edit()
                .putInt(KEY_ACTIVE_AGENT_COUNT, safe)
                .putInt(KEY_ACTIVE_AGENT_PID, currentPid)
                .apply()
            runCatching {
                requestListeningState(appCtx, ComponentName(appCtx, HarmonyQuickTileService::class.java))
            }
        }
    }
}
