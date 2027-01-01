// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews

/**
 * Lightweight push-updated status mode displayed in Harmony's `4×1` home-screen widget.
 */
enum class WidgetStatusMode(val wire: String) {
    READY("ready"),
    ENGINE_ACTIVE("engine_active"),
    AGENTS_RUNNING("agents_running");

    companion object {
        fun fromWire(raw: String?): WidgetStatusMode =
            entries.firstOrNull { it.wire == raw } ?: READY
    }
}

/**
 * Pure JVM-testable descriptor mapping each widget pill view ID to its trusted non-exported
 * [ShortcutEntryActivity] launch action and unique [PendingIntent] request code.
 */
data class WidgetQuickActionSpec(
    val viewId: Int,
    val shortcutAction: String,
    val requestCode: Int,
)

/**
 * Zero-wakeup, bilingual Material You `4×1` quick-launch home-screen widget (`updatePeriodMillis="0"`).
 *
 * - ZERO periodic wakeups, ZERO background services, ZERO extra Play permissions.
 * - Push-updated exclusively on explicit engine/agent state transitions via [pushStatusUpdate].
 * - All 4 quick actions (**New Chat**, **Voice**, **Camera OCR**, **Image Studio**) route through
 *   non-exported [ShortcutEntryActivity], which validates and stamps a per-process random UUID
 *   launch token before forwarding to [MainActivity].
 */
class HarmonyQuickWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetIds.isEmpty()) return
        val state = readPersistedState(context)
        val views = buildRemoteViews(context, state.mode, state.activeAgents)
        for (appWidgetId in appWidgetIds) {
            runCatching { appWidgetManager.updateAppWidget(appWidgetId, views) }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        clearPersistedState(context)
    }

    data class PersistedWidgetState(
        val mode: WidgetStatusMode = WidgetStatusMode.READY,
        val activeAgents: Int = 0,
    )

    companion object {
        private const val PREFS_NAME: String = "harmony_quick_widget"
        private const val KEY_STATUS_MODE: String = "status_mode"
        private const val KEY_ACTIVE_AGENTS: String = "active_agents"

        const val REQ_NEW_CHAT: Int = 9201
        const val REQ_VOICE: Int = 9202
        const val REQ_CAMERA_OCR: Int = 9203
        const val REQ_IMAGE_STUDIO: Int = 9204

        fun quickActionSpecs(): List<WidgetQuickActionSpec> = listOf(
            WidgetQuickActionSpec(
                viewId = R.id.widget_btn_new_chat,
                shortcutAction = ShortcutEntryActivity.ACTION_WIDGET_NEW_CHAT,
                requestCode = REQ_NEW_CHAT,
            ),
            WidgetQuickActionSpec(
                viewId = R.id.widget_btn_voice,
                shortcutAction = ShortcutEntryActivity.ACTION_WIDGET_VOICE,
                requestCode = REQ_VOICE,
            ),
            WidgetQuickActionSpec(
                viewId = R.id.widget_btn_camera_ocr,
                shortcutAction = ShortcutEntryActivity.ACTION_WIDGET_CAMERA_OCR,
                requestCode = REQ_CAMERA_OCR,
            ),
            WidgetQuickActionSpec(
                viewId = R.id.widget_btn_image_studio,
                shortcutAction = ShortcutEntryActivity.ACTION_WIDGET_IMAGE_STUDIO,
                requestCode = REQ_IMAGE_STUDIO,
            ),
        )

        fun formatStatusLabel(
            mode: WidgetStatusMode,
            activeAgents: Int,
            readyLabel: String,
            engineActiveLabel: String,
            activeAgentsFmt: String,
        ): String {
            val safeAgents = activeAgents.coerceAtLeast(0)
            return when {
                mode == WidgetStatusMode.AGENTS_RUNNING && safeAgents > 0 -> activeAgentsFmt
                mode == WidgetStatusMode.ENGINE_ACTIVE -> engineActiveLabel
                else -> readyLabel
            }
        }

        fun buildRemoteViews(
            context: Context,
            mode: WidgetStatusMode,
            activeAgents: Int,
        ): RemoteViews {
            val appCtx = context.applicationContext
            val safeAgents = activeAgents.coerceAtLeast(0)
            val statusText = formatStatusLabel(
                mode = mode,
                activeAgents = safeAgents,
                readyLabel = appCtx.getString(R.string.widget_status_ready),
                engineActiveLabel = appCtx.getString(R.string.widget_status_engine_active),
                activeAgentsFmt = appCtx.getString(R.string.widget_status_active_agents, safeAgents),
            )
            return RemoteViews(appCtx.packageName, R.layout.widget_harmony_quick).apply {
                setTextViewText(R.id.widget_status_text, statusText)
                for (spec in quickActionSpecs()) {
                    val launchIntent = ShortcutEntryActivity.buildIntent(appCtx, spec.shortcutAction)
                    val pi = PendingIntent.getActivity(
                        appCtx,
                        spec.requestCode,
                        launchIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    setOnClickPendingIntent(spec.viewId, pi)
                }
            }
        }

        /**
         * Pure JVM-testable push-update transaction helper (#340): skips unchanged state, invokes
         * [updatePinnedWidgets] BEFORE committing persisted dedupe state, and persists ONLY when
         * either no widgets are pinned or the widget update succeeded (so transient Binder/IPC
         * failures retry on the next push instead of being wedged by stale dedupe prefs).
         */
        internal fun executePushStatusUpdate(
            readPersisted: () -> PersistedWidgetState,
            writePersisted: (WidgetStatusMode, Int) -> Unit,
            updatePinnedWidgets: (WidgetStatusMode, Int) -> Boolean,
            mode: WidgetStatusMode,
            activeAgents: Int = 0,
        ): Boolean {
            val safeAgents = activeAgents.coerceAtLeast(0)
            val prev = readPersisted()
            if (prev.mode == mode && prev.activeAgents == safeAgents) return false

            val updatedOrNoWidgets = runCatching {
                updatePinnedWidgets(mode, safeAgents)
            }.getOrDefault(false)
            if (updatedOrNoWidgets) {
                writePersisted(mode, safeAgents)
            }
            return updatedOrNoWidgets
        }

        /**
         * Push-updates all pinned instances of Harmony's widget on explicit state transitions
         * (no-op when state is unchanged; commits dedupe prefs only after widget update succeeds
         * or when no widgets are currently pinned, #340).
         */
        fun pushStatusUpdate(
            context: Context,
            mode: WidgetStatusMode,
            activeAgents: Int = 0,
        ) {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            executePushStatusUpdate(
                readPersisted = {
                    PersistedWidgetState(
                        mode = WidgetStatusMode.fromWire(prefs.getString(KEY_STATUS_MODE, null)),
                        activeAgents = prefs.getInt(KEY_ACTIVE_AGENTS, 0).coerceAtLeast(0),
                    )
                },
                writePersisted = { nextMode, nextAgents ->
                    prefs.edit()
                        .putString(KEY_STATUS_MODE, nextMode.wire)
                        .putInt(KEY_ACTIVE_AGENTS, nextAgents)
                        .apply()
                },
                updatePinnedWidgets = { nextMode, nextAgents ->
                    val manager = AppWidgetManager.getInstance(appCtx) ?: return@executePushStatusUpdate true
                    val ids = manager.getAppWidgetIds(ComponentName(appCtx, HarmonyQuickWidgetProvider::class.java))
                    if (ids.isEmpty()) return@executePushStatusUpdate true
                    val views = buildRemoteViews(appCtx, nextMode, nextAgents)
                    manager.updateAppWidget(ids, views)
                    true
                },
                mode = mode,
                activeAgents = activeAgents,
            )
        }

        /**
         * Resets widget status back to neutral `READY` (used on history wipe / Incognito).
         */
        fun resetWidgetState(context: Context) {
            pushStatusUpdate(context, WidgetStatusMode.READY, activeAgents = 0)
        }

        private fun readPersistedState(context: Context): PersistedWidgetState = runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            PersistedWidgetState(
                mode = WidgetStatusMode.fromWire(prefs.getString(KEY_STATUS_MODE, null)),
                activeAgents = prefs.getInt(KEY_ACTIVE_AGENTS, 0).coerceAtLeast(0),
            )
        }.getOrDefault(PersistedWidgetState())

        private fun clearPersistedState(context: Context) {
            runCatching {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply()
            }
        }
    }
}
