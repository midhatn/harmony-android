// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.harmony.qwen4.mcp.McpLocalServerHandler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Bounded in-memory snapshot of an incoming notification that exposes a native Android [RemoteInput]
 * reply action (zero disk storage, secret-redacted text preview).
 */
data class CapturedReplyableNotification(
    val key: String,
    val packageName: String,
    val senderTitle: String,
    val previewText: String,
    val postedAtMs: Long,
    val remoteInputResultKey: String,
)

/**
 * Pure JVM-testable confirmation & dispatch registry backing [SideloadNotificationReplyBridge].
 * Enforces explicit user confirmation (`userConfirmed == true`) before sending ANY reply.
 */
object SideloadNotificationReplyStore {
    const val MAX_CACHED_NOTIFICATIONS: Int = 32

    private const val OTP_DIGITS = "0-9\\u0660-\\u0669\\u06F0-\\u06F9"

    private val OTP_CONTEXT_RE = Regex(
        "(?i)(?:otp|code|passcode|verification|2fa|mfa|pin|token|رمز(?:\\s+التحقق)?)[^${OTP_DIGITS}\\n]{0,20}([${OTP_DIGITS}]{4,8})(?![${OTP_DIGITS}])|" +
            "(?<![${OTP_DIGITS}])([${OTP_DIGITS}]{4,8})(?![${OTP_DIGITS}])(?=[^\\n]{0,24}(?i:is your|verification|otp|code|passcode|2fa|رمز))",
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, CapturedReplyableNotification>()
    private val dispatchers = ConcurrentHashMap<String, (String) -> Boolean>()

    private val _notifications = MutableStateFlow<List<CapturedReplyableNotification>>(emptyList())
    val notifications: StateFlow<List<CapturedReplyableNotification>> = _notifications.asStateFlow()

    fun redactNotificationText(raw: String): String {
        val secretRedacted = McpLocalServerHandler.redactSecrets(raw.trim())
        return OTP_CONTEXT_RE.replace(secretRedacted) { m ->
            val code = m.groupValues[1].ifEmpty { m.groupValues[2] }
            if (code.isNotEmpty()) m.value.replace(code, "[REDACTED_OTP]") else "[REDACTED_OTP]"
        }
    }

    fun upsert(
        item: CapturedReplyableNotification,
        replyDispatcher: (String) -> Boolean,
    ) {
        synchronized(lock) {
            val redacted = item.copy(
                senderTitle = redactNotificationText(item.senderTitle).take(120),
                previewText = redactNotificationText(item.previewText).take(400),
            )
            entries.remove(redacted.key)
            entries[redacted.key] = redacted
            dispatchers[redacted.key] = replyDispatcher
            while (entries.size > MAX_CACHED_NOTIFICATIONS) {
                val eldestKey = entries.entries.firstOrNull()?.key ?: break
                entries.remove(eldestKey)
                dispatchers.remove(eldestKey)
            }
            _notifications.value = entries.values.toList().reversed()
        }
    }

    fun remove(key: String) {
        synchronized(lock) {
            entries.remove(key)
            dispatchers.remove(key)
            _notifications.value = entries.values.toList().reversed()
        }
    }

    /**
     * Sends a reply through the captured `RemoteInput` action STRICTLY when [userConfirmed] is `true`.
     * Fails closed with `false` whenever confirmation is absent or reply text is blank.
     */
    fun sendConfirmedReply(
        key: String,
        replyText: String,
        userConfirmed: Boolean,
    ): Boolean {
        if (!userConfirmed) return false
        val cleanReply = replyText.trim().take(1024)
        if (cleanReply.isEmpty()) return false
        // Consume the entry atomically so a captured PendingIntent can never be replayed twice.
        val dispatcher = synchronized(lock) {
            val d = dispatchers.remove(key) ?: return false
            entries.remove(key)
            _notifications.value = entries.values.toList().reversed()
            d
        }
        return runCatching { dispatcher(cleanReply) }.getOrDefault(false)
    }

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
            dispatchers.clear()
            _notifications.value = emptyList()
        }
    }
}

/**
 * Sideload-Only `NotificationListenerService` + `RemoteInput` capture & explicit-confirmation
 * reply bridge (`AND-05`).
 *
 * Strictly isolated inside `app/src/sideload/` and `app/src/sideload/AndroidManifest.xml`
 * (`BIND_NOTIFICATION_LISTENER_SERVICE` — NEVER compiled into or declared in the Play AAB!).
 */
class SideloadNotificationReplyBridge : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val statusBarNotif = sbn ?: return
        // Never capture or reply to Harmony's own notifications.
        if (statusBarNotif.packageName == packageName) return
        val notif = statusBarNotif.notification ?: return
        val actions = notif.actions ?: return
        for (action in actions) {
            val remoteInput = action.remoteInputs?.firstOrNull { !it.resultKey.isNullOrBlank() } ?: continue
            val pendingIntent: PendingIntent = action.actionIntent ?: continue
            val extras = notif.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
                ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            val item = CapturedReplyableNotification(
                key = statusBarNotif.key,
                packageName = statusBarNotif.packageName.orEmpty(),
                senderTitle = title.ifBlank { statusBarNotif.packageName.orEmpty() },
                previewText = text,
                postedAtMs = statusBarNotif.postTime,
                remoteInputResultKey = remoteInput.resultKey,
            )
            val appCtx = applicationContext
            SideloadNotificationReplyStore.upsert(item) { confirmedReply ->
                val fillIn = Intent()
                val bundle = Bundle().apply {
                    putCharSequence(remoteInput.resultKey, confirmedReply)
                }
                RemoteInput.addResultsToIntent(arrayOf(remoteInput), fillIn, bundle)
                runCatching {
                    pendingIntent.send(appCtx, 0, fillIn)
                    true
                }.getOrDefault(false)
            }
            break
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        SideloadNotificationReplyStore.remove(key)
    }

    override fun onListenerDisconnected() {
        SideloadNotificationReplyStore.clearAll()
        super.onListenerDisconnected()
    }
}
