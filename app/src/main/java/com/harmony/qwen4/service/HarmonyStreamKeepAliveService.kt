// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.harmony.qwen4.MainActivity
import com.harmony.qwen4.R

/**
 * Lightweight `:app`-process `specialUse` Foreground Service active ONLY during an in-flight
 * SSE generation stream (`[P1-5]`).
 *
 * Keeps the `:app` UI process at `PERCEPTIBLE_APP_ADJ` (`oom_score_adj = 200`) instead of
 * dropping immediately to `PREVIOUS_APP_ADJ` (`700`) when the user switches apps or locks the
 * screen mid-stream (both Local NPU and Custom HTTPS modes). Uses `FOREGROUND_SERVICE_DEFERRED`
 * on API 31+ so fast `< 10 s` foreground replies cause zero notification flicker, holds a
 * bounded `5 min` partial wake lock only while streaming, and tears down cleanly the instant
 * generation finishes or aborts. Zero additional Play permissions (`PLAY_PERMS = 11`).
 */
class HarmonyStreamKeepAliveService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseWakeLock()
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val title = intent?.getStringExtra(EXTRA_CONVERSATION_TITLE).orEmpty()
                val isArabic = intent?.getBooleanExtra(EXTRA_IS_ARABIC, false) ?: false
                val notif = buildStreamingNotification(this, title, isArabic)
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
                val promoted = runCatching {
                    ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
                    true
                }.getOrDefault(false)
                if (!promoted) {
                    releaseWakeLock()
                    stopSelf()
                    return START_NOT_STICKY
                }
                acquireBoundedWakeLock()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireBoundedWakeLock() {
        runCatching {
            val wl = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HarmonyQwen4::ActiveStreamKeepAlive")
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
            if (wl != null) {
                wl.acquire(WAKELOCK_TIMEOUT_MS)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Active AI Streaming",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps an in-flight AI reply streaming reliably if you switch apps or lock the screen."
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    companion object {
        const val CHANNEL_ID = "harmony_active_stream_fgs"
        const val NOTIF_ID = 4109
        const val WAKELOCK_TIMEOUT_MS = 5L * 60L * 1000L

        const val ACTION_START = "com.harmony.qwen4.action.START_STREAM_KEEPALIVE"
        const val ACTION_STOP = "com.harmony.qwen4.action.STOP_STREAM_KEEPALIVE"
        const val EXTRA_CONVERSATION_TITLE = "extra_conv_title"
        const val EXTRA_IS_ARABIC = "extra_is_arabic"

        fun buildStartIntent(
            context: Context,
            conversationTitle: String,
            isArabic: Boolean,
        ): Intent = Intent(context, HarmonyStreamKeepAliveService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_CONVERSATION_TITLE, conversationTitle)
            putExtra(EXTRA_IS_ARABIC, isArabic)
        }

        fun buildStopIntent(context: Context): Intent =
            Intent(context, HarmonyStreamKeepAliveService::class.java).apply {
                action = ACTION_STOP
            }

        fun buildStreamingNotification(
            context: Context,
            conversationTitle: String,
            isArabic: Boolean,
        ): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context,
                NOTIF_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val titleText = if (isArabic) "هارموني يواصل كتابة الرد…" else "Harmony is finishing your reply…"
            val bodyText = conversationTitle.trim().take(80).ifBlank {
                if (isArabic) "يتم حفظ الرد محلياً أثناء العمل في الخلفية" else "Streaming and checkpointing reply locally"
            }
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_harmony)
                .setContentTitle(titleText)
                .setContentText(bodyText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
                .setContentIntent(openPi)
                .build()
        }
    }
}
