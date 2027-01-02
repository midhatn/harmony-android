// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import com.harmony.qwen4.R
import com.harmony.qwen4.ShortcutEntryActivity
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpToolApprovalRequest
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM-testable lock-screen redaction copy for Harmony notifications (`Sys #3`).
 *
 * When [includeSensitiveActions] is `false` (keyguard locked), callers MUST omit inline
 * Approve/Deny buttons and suppress private prompts, conversation titles, and tool arguments
 * even on the private notification copy to guard against OEM lock screens that ignore
 * `VISIBILITY_PRIVATE`.
 */
data class RedactedNotificationCopy(
    val title: String,
    val body: String,
    val subText: String?,
    val includeSensitiveActions: Boolean,
)

/**
 * Clean-room lock-screen privacy redaction helpers shared across all Harmony notifications
 * (engine status, stream keep-alive, downloads, background replies, and MCP/CUA approvals).
 */
object HarmonyNotificationPrivacy {

    const val PUBLIC_APP_TITLE_EN: String = "Harmony"
    const val PUBLIC_APP_TITLE_AR: String = "هارموني"

    const val PUBLIC_ENGINE_TEXT_EN: String = "On-device AI active"
    const val PUBLIC_ENGINE_TEXT_AR: String = "الذكاء الاصطناعي المحلي نشط"

    const val PUBLIC_STREAM_TEXT_EN: String = "Finishing private reply on-device"
    const val PUBLIC_STREAM_TEXT_AR: String = "جارٍ إكمال الرد محلياً بخصوصية"

    const val PUBLIC_REPLY_TEXT_EN: String = "Private reply ready"
    const val PUBLIC_REPLY_TEXT_AR: String = "رد خاص جاهز"

    const val PUBLIC_APPROVAL_TEXT_EN: String = "Tool approval required"
    const val PUBLIC_APPROVAL_TEXT_AR: String = "مطلوب موافقة على أداة"

    const val PUBLIC_DOWNLOAD_ACTIVE_TEXT_EN: String = "Model download in progress"
    const val PUBLIC_DOWNLOAD_DONE_TEXT_EN: String = "Model download complete"

    const val PUBLIC_COPILOT_TEXT_EN: String = "Assistant session active"

    fun isKeyguardLocked(context: Context): Boolean = runCatching {
        val km = context.applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        km?.isKeyguardLocked == true
    }.getOrDefault(false)

    /**
     * Produces lock-screen-safe copy for background reply-ready notifications.
     * When [isKeyguardLocked] is true, strips conversation title and reply preview completely.
     */
    fun redactReplyForLockScreen(
        conversationTitle: String,
        replyPreview: String,
        isKeyguardLocked: Boolean,
        isArabic: Boolean,
    ): RedactedNotificationCopy {
        if (isKeyguardLocked) {
            return RedactedNotificationCopy(
                title = if (isArabic) PUBLIC_APP_TITLE_AR else PUBLIC_APP_TITLE_EN,
                body = if (isArabic) PUBLIC_REPLY_TEXT_AR else PUBLIC_REPLY_TEXT_EN,
                subText = null,
                includeSensitiveActions = false,
            )
        }
        val cleanPreview = replyPreview.replace('\n', ' ').trim().take(160).ifBlank {
            if (isArabic) PUBLIC_REPLY_TEXT_AR else PUBLIC_REPLY_TEXT_EN
        }
        val cleanSub = conversationTitle.trim().take(60).ifBlank { null }
        val unlockedTitle = if (isArabic) "رد هارموني جاهز" else "Harmony reply ready"
        return RedactedNotificationCopy(
            title = unlockedTitle,
            body = cleanPreview,
            subText = cleanSub,
            includeSensitiveActions = true,
        )
    }

    /**
     * Produces lock-screen-safe copy for pending MCP/CUA tool approval notifications.
     * When [isKeyguardLocked] is true, strips server name, tool name, and arguments completely
     * AND suppresses inline Approve/Deny action buttons until device unlock.
     */
    fun redactApprovalForLockScreen(
        serverName: String,
        toolName: String,
        riskLabel: String,
        isKeyguardLocked: Boolean,
        isArabic: Boolean,
    ): RedactedNotificationCopy {
        if (isKeyguardLocked) {
            return RedactedNotificationCopy(
                title = if (isArabic) PUBLIC_APP_TITLE_AR else PUBLIC_APP_TITLE_EN,
                body = if (isArabic) PUBLIC_APPROVAL_TEXT_AR else PUBLIC_APPROVAL_TEXT_EN,
                subText = null,
                includeSensitiveActions = false,
            )
        }
        val safeServer = serverName.trim().take(48).ifBlank { "MCP" }
        val safeTool = toolName.trim().take(64).ifBlank { "tool" }
        val safeRisk = riskLabel.trim().take(32)
        val title = if (isArabic) {
            "موافقة مطلوبة: $safeTool"
        } else {
            "Approve tool: $safeTool"
        }
        val body = if (isArabic) {
            if (safeRisk.isNotEmpty()) "$safeServer · $safeRisk" else safeServer
        } else {
            if (safeRisk.isNotEmpty()) "$safeServer • $safeRisk" else safeServer
        }
        return RedactedNotificationCopy(
            title = title,
            body = body,
            subText = safeServer,
            includeSensitiveActions = true,
        )
    }

    /**
     * Produces lock-screen-safe copy for [HarmonyStreamKeepAliveService] so private conversation
     * titles never appear on a locked screen.
     */
    fun redactStreamKeepAliveForLockScreen(
        conversationTitle: String,
        isKeyguardLocked: Boolean,
        isArabic: Boolean,
    ): RedactedNotificationCopy {
        if (isKeyguardLocked) {
            return RedactedNotificationCopy(
                title = if (isArabic) PUBLIC_APP_TITLE_AR else PUBLIC_APP_TITLE_EN,
                body = if (isArabic) PUBLIC_STREAM_TEXT_AR else PUBLIC_STREAM_TEXT_EN,
                subText = null,
                includeSensitiveActions = false,
            )
        }
        val titleText = if (isArabic) "هارموني يواصل كتابة الرد…" else "Harmony is finishing your reply…"
        val bodyText = conversationTitle.trim().take(80).ifBlank {
            if (isArabic) "يتم حفظ الرد محلياً أثناء العمل في الخلفية" else "Streaming and checkpointing reply locally"
        }
        return RedactedNotificationCopy(
            title = titleText,
            body = bodyText,
            subText = null,
            includeSensitiveActions = true,
        )
    }

    /**
     * Builds a minimal redacted public notification suitable for `setPublicVersion(...)`
     * on `NotificationCompat.Builder`. Contains ZERO private chat, filename, or tool payload.
     */
    fun buildRedactedCompatPublicVersion(
        context: Context,
        channelId: String,
        smallIconRes: Int,
        title: String,
        text: String,
        ongoing: Boolean = false,
        category: String = NotificationCompat.CATEGORY_STATUS,
    ): Notification = NotificationCompat.Builder(context, channelId)
        .setSmallIcon(smallIconRes)
        .setContentTitle(title)
        .setContentText(text)
        .setOngoing(ongoing)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setCategory(category)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .build()

    /**
     * Builds a minimal redacted framework [Notification] suitable for `setPublicVersion(...)`
     * on Android 16 `Notification.Builder` (`ProgressStyle`) notifications.
     */
    fun buildRedactedFrameworkPublicVersion(
        context: Context,
        channelId: String,
        smallIconRes: Int,
        title: String,
        text: String,
        ongoing: Boolean = false,
        category: String = Notification.CATEGORY_SERVICE,
    ): Notification = Notification.Builder(context, channelId)
        .setSmallIcon(smallIconRes)
        .setContentTitle(title)
        .setContentText(text)
        .setOngoing(ongoing)
        .setOnlyAlertOnce(true)
        .setCategory(category)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .build()
}

/**
 * Outcome status of validating an inline notification-shade approval broadcast (`Sys #3`).
 */
enum class ApprovalDispatchStatus {
    ACCEPTED,
    INVALID_ACTION,
    MISSING_FIELDS,
    UNKNOWN_REQUEST,
    STALE_GENERATION,
    INVALID_TOKEN,
    EXPIRED,
    UNSUPPORTED_DECISION,
}

/**
 * Active single-use cryptographic approval ticket linking a pending [McpToolApprovalRequest]
 * to its inline notification shade Approve / Deny actions.
 */
data class ApprovalNotificationTicket(
    val requestId: String,
    val generationId: Long,
    val authToken: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val serverName: String,
    val toolName: String,
    val riskLabel: String,
    val isArabic: Boolean,
    val onDecision: (McpApprovalChoice) -> Unit,
)

data class ApprovalDispatchResult(
    val status: ApprovalDispatchStatus,
    val choice: McpApprovalChoice? = null,
    val requestId: String = "",
) {
    val accepted: Boolean
        get() = status == ApprovalDispatchStatus.ACCEPTED && choice != null
}

/**
 * Pure JVM-testable cryptographic nonce + monotonic generation registry for inline shade
 * MCP/CUA tool approval actions (`Sys #3`).
 *
 * Security invariants:
 * - Each registered approval receives a fresh 128-bit [SecureRandom] hex token (32 lowercase hex chars)
 *   and a strictly monotonic `generationId`.
 * - Broadcast validation verifies `requestId`, `generationId`, constant-time `MessageDigest.isEqual`
 *   on `authToken`, ticket TTL expiry, and restricts shade actions strictly to `ALLOW_ONCE` or `DENY`
 *   (NEVER `ALWAYS_ALLOW` from the notification shade).
 * - Tickets are atomically consumed on acceptance (single-use; double-taps and replays fail closed).
 */
class ApprovalTicketRegistry(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val random: SecureRandom = SecureRandom(),
    val ticketTtlMs: Long = DEFAULT_TICKET_TTL_MS,
) {
    private val lock = Any()
    private val generationSeq = AtomicLong(0L)
    private val activeTickets = LinkedHashMap<String, ApprovalNotificationTicket>()

    private fun pruneExpiredLocked(nowMs: Long) {
        val it = activeTickets.entries.iterator()
        while (it.hasNext()) {
            if (nowMs > it.next().value.expiresAtMs) {
                it.remove()
            }
        }
    }

    fun registerTicket(
        request: McpToolApprovalRequest,
        isArabic: Boolean,
        onDecision: (McpApprovalChoice) -> Unit,
    ): ApprovalNotificationTicket {
        val cleanReqId = request.requestId.trim()
        require(cleanReqId.isNotEmpty()) { "Approval requestId must not be blank" }
        val nowMs = clockMs()
        val genId = generationSeq.incrementAndGet()
        val token = generate128BitHexToken(random)
        val ticket = ApprovalNotificationTicket(
            requestId = cleanReqId,
            generationId = genId,
            authToken = token,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + ticketTtlMs.coerceAtLeast(1_000L),
            serverName = request.serverName,
            toolName = request.toolName,
            riskLabel = request.riskTier.wire.replace('_', ' '),
            isArabic = isArabic,
            onDecision = onDecision,
        )
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            activeTickets[cleanReqId] = ticket
        }
        return ticket
    }

    fun peekTicket(requestId: String): ApprovalNotificationTicket? = synchronized(lock) {
        pruneExpiredLocked(clockMs())
        activeTickets[requestId.trim()]
    }

    fun peekAllActiveTickets(): List<ApprovalNotificationTicket> = synchronized(lock) {
        pruneExpiredLocked(clockMs())
        activeTickets.values.toList()
    }

    fun cancelTicket(requestId: String): Boolean = synchronized(lock) {
        activeTickets.remove(requestId.trim()) != null
    }

    fun cancelAll(): Int = synchronized(lock) {
        val count = activeTickets.size
        activeTickets.clear()
        count
    }

    fun dispatchDecision(
        requestId: String?,
        authToken: String?,
        generationId: Long,
        decisionWire: String?,
    ): ApprovalDispatchResult {
        val cleanReqId = requestId?.trim().orEmpty()
        val cleanToken = authToken?.trim().orEmpty()
        val cleanDecision = decisionWire?.trim()?.lowercase(Locale.ROOT).orEmpty()

        if (cleanReqId.isEmpty() || cleanToken.isEmpty() || generationId <= 0L || cleanDecision.isEmpty()) {
            return ApprovalDispatchResult(ApprovalDispatchStatus.MISSING_FIELDS, requestId = cleanReqId)
        }

        val choice = parseShadeDecision(cleanDecision)
            ?: return ApprovalDispatchResult(ApprovalDispatchStatus.UNSUPPORTED_DECISION, requestId = cleanReqId)

        val nowMs = clockMs()
        val matchedTicket: ApprovalNotificationTicket? = synchronized(lock) {
            val ticket = activeTickets[cleanReqId]
                ?: return ApprovalDispatchResult(ApprovalDispatchStatus.UNKNOWN_REQUEST, requestId = cleanReqId)

            if (ticket.generationId != generationId) {
                return ApprovalDispatchResult(ApprovalDispatchStatus.STALE_GENERATION, requestId = cleanReqId)
            }

            if (cleanToken.length != ticket.authToken.length ||
                !MessageDigest.isEqual(
                    cleanToken.toByteArray(Charsets.UTF_8),
                    ticket.authToken.toByteArray(Charsets.UTF_8),
                )
            ) {
                return ApprovalDispatchResult(ApprovalDispatchStatus.INVALID_TOKEN, requestId = cleanReqId)
            }

            if (nowMs > ticket.expiresAtMs) {
                activeTickets.remove(cleanReqId)
                pruneExpiredLocked(nowMs)
                return ApprovalDispatchResult(ApprovalDispatchStatus.EXPIRED, requestId = cleanReqId)
            }

            // Single-use atomic consumption prevents double-tap / replay delivery.
            activeTickets.remove(cleanReqId)
            pruneExpiredLocked(nowMs)
            ticket
        }

        val resolved = matchedTicket
            ?: return ApprovalDispatchResult(ApprovalDispatchStatus.UNKNOWN_REQUEST, requestId = cleanReqId)
        runCatching { resolved.onDecision(choice) }
        return ApprovalDispatchResult(
            status = ApprovalDispatchStatus.ACCEPTED,
            choice = choice,
            requestId = cleanReqId,
        )
    }

    companion object {
        const val TOKEN_HEX_LENGTH: Int = 32 // 128-bit cryptographic nonce
        const val DEFAULT_TICKET_TTL_MS: Long = 5L * 60L * 1000L

        const val DECISION_APPROVE: String = "allow_once"
        const val DECISION_DENY: String = "deny"

        fun parseShadeDecision(wire: String?): McpApprovalChoice? = when (wire?.trim()?.lowercase(Locale.ROOT)) {
            DECISION_APPROVE -> McpApprovalChoice.ALLOW_ONCE
            DECISION_DENY -> McpApprovalChoice.DENY
            else -> null
        }

        fun generate128BitHexToken(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            val hex = StringBuilder(32)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                hex.append(HEX_CHARS[v ushr 4])
                hex.append(HEX_CHARS[v and 0x0F])
            }
            return hex.toString()
        }

        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}

/**
 * Process-wide singleton bus connecting `HarmonyViewModel`'s active approval queue to
 * non-exported [HarmonyApprovalActionReceiver].
 */
object HarmonyApprovalNotificationBus {
    internal val registry: ApprovalTicketRegistry = ApprovalTicketRegistry()

    fun registerTicket(
        request: McpToolApprovalRequest,
        isArabic: Boolean,
        onDecision: (McpApprovalChoice) -> Unit,
    ): ApprovalNotificationTicket = registry.registerTicket(request, isArabic, onDecision)

    fun peekTicket(requestId: String): ApprovalNotificationTicket? = registry.peekTicket(requestId)

    fun cancelTicket(requestId: String): Boolean = registry.cancelTicket(requestId)

    fun cancelAll(): Int = registry.cancelAll()

    fun dispatchDecision(
        requestId: String?,
        authToken: String?,
        generationId: Long,
        decisionWire: String?,
    ): ApprovalDispatchResult = registry.dispatchDecision(
        requestId = requestId,
        authToken = authToken,
        generationId = generationId,
        decisionWire = decisionWire,
    )
}

/**
 * Clean-room lock-screen-safe notification coordinator for background replies and inline shade
 * MCP/CUA tool approval cards (`Sys #3`, `0` extra Play permissions).
 */
object HarmonyNotificationCenter {

    const val CHANNEL_GROUP_ID: String = "harmony_agents_group"
    const val REPLY_CHANNEL_ID: String = "harmony_replies"
    const val APPROVAL_CHANNEL_ID: String = "harmony_tool_approvals"

    private const val REPLY_NOTIF_BASE_ID: Int = 7020
    private const val REPLY_NOTIF_MAX_ID: Int = 7399
    private const val APPROVAL_NOTIF_BASE_ID: Int = 7400
    private val replyNotifIdSeq = java.util.concurrent.atomic.AtomicInteger(REPLY_NOTIF_BASE_ID)
    private val replyNotifIdsByConv = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val approvalNotifIdSeq = java.util.concurrent.atomic.AtomicInteger(APPROVAL_NOTIF_BASE_ID)
    private val approvalRequestCodeSeq = java.util.concurrent.atomic.AtomicInteger(100_000)
    private val approvalNotifIdsByRequest = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private sealed class DeferredUnlockEntry {
        data class Reply(
            val convId: String,
            val convTitle: String,
            val replyBody: String,
            val isArabic: Boolean,
        ) : DeferredUnlockEntry()

        data class Approval(
            val ticket: ApprovalNotificationTicket,
        ) : DeferredUnlockEntry()
    }

    private val deferredLock = Any()
    private val deferredUnlockEntries = LinkedHashMap<String, DeferredUnlockEntry>()
    private var unlockReceiver: BroadcastReceiver? = null
    private var unlockReceiverAppCtx: Context? = null

    internal data class ChannelCopy(
        val groupName: String,
        val replyName: String,
        val replyDescription: String,
        val approvalName: String,
        val approvalDescription: String,
    )

    internal fun channelCopyForLocale(isArabic: Boolean): ChannelCopy = if (isArabic) {
        ChannelCopy(
            groupName = "هارموني والوكلاء المحليون",
            replyName = "ردود هارموني",
            replyDescription = "ينبّهك عند اكتمال رد الذكاء الاصطناعي المحلي أثناء وجود هارموني في الخلفية.",
            approvalName = "موافقات أدوات هارموني",
            approvalDescription = "يطلب موافقتك أو رفضك لإجراءات أدوات MCP أو المساعد المعلّقة في الخلفية.",
        )
    } else {
        ChannelCopy(
            groupName = "Harmony AI & Agents",
            replyName = "Harmony Replies",
            replyDescription = "Notifies when an on-device reply finishes while Harmony is in the background.",
            approvalName = "Harmony Tool Approvals",
            approvalDescription = "Prompts to approve or deny pending MCP or assistant tool actions when Harmony is in the background.",
        )
    }

    fun ensureChannels(
        context: Context,
        isArabic: Boolean = Locale.getDefault().language.equals("ar", ignoreCase = true),
    ) {
        val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val copy = channelCopyForLocale(isArabic)
        val group = NotificationChannelGroup(CHANNEL_GROUP_ID, copy.groupName)
        nm.createNotificationChannelGroup(group)

        val replyCh = NotificationChannel(
            REPLY_CHANNEL_ID,
            copy.replyName,
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = copy.replyDescription
            this.group = CHANNEL_GROUP_ID
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val approvalCh = NotificationChannel(
            APPROVAL_CHANNEL_ID,
            copy.approvalName,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = copy.approvalDescription
            this.group = CHANNEL_GROUP_ID
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(replyCh)
        nm.createNotificationChannel(approvalCh)
    }

    fun replyNotificationTag(convId: String): String = "harmony_reply|${convId.trim().ifEmpty { "default" }}"

    fun replyNotificationId(convId: String): Int {
        val clean = convId.trim()
        if (clean.isEmpty()) return REPLY_NOTIF_BASE_ID
        return replyNotifIdsByConv.computeIfAbsent(clean) {
            // Monotonic per-conversation allocation eliminates 300-bucket hash collisions (#4370 #10).
            val next = replyNotifIdSeq.getAndIncrement()
            if (next >= REPLY_NOTIF_MAX_ID) {
                replyNotifIdSeq.compareAndSet(next + 1, REPLY_NOTIF_BASE_ID)
            }
            next
        }
    }

    fun approvalNotificationTag(requestId: String): String = "harmony_approval|${requestId.trim()}"

    fun approvalNotificationId(requestId: String): Int {
        val clean = requestId.trim()
        if (clean.isEmpty()) return APPROVAL_NOTIF_BASE_ID
        return approvalNotifIdsByRequest.computeIfAbsent(clean) {
            // Monotonic allocation eliminates 300-bucket hash collisions under concurrent prompts (#200).
            val next = approvalNotifIdSeq.getAndIncrement()
            if (next > 50_000) {
                approvalNotifIdSeq.compareAndSet(next + 1, APPROVAL_NOTIF_BASE_ID)
            }
            next
        }
    }

    internal fun nextApprovalPendingIntentRequestCode(): Int {
        val next = approvalRequestCodeSeq.getAndAdd(2)
        if (next > 1_000_000_000) {
            approvalRequestCodeSeq.compareAndSet(next + 2, 100_000)
        }
        return next
    }

    fun postBackgroundReplyReady(
        context: Context,
        convId: String,
        convTitle: String,
        replyBody: String,
        isArabic: Boolean,
        onlyAlertOnce: Boolean = false,
    ) {
        runCatching {
            val appCtx = context.applicationContext
            ensureChannels(appCtx, isArabic = isArabic)
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val locked = HarmonyNotificationPrivacy.isKeyguardLocked(appCtx)
            val copy = HarmonyNotificationPrivacy.redactReplyForLockScreen(
                conversationTitle = convTitle,
                replyPreview = replyBody,
                isKeyguardLocked = locked,
                isArabic = isArabic,
            )
            val notifId = replyNotificationId(convId)
            val tag = replyNotificationTag(convId)

            val openIntent = if (ShortcutEntryActivity.sanitizeConversationId(convId).isNotEmpty()) {
                ShortcutEntryActivity.buildIntent(
                    context = appCtx,
                    action = ShortcutEntryActivity.ACTION_OPEN_CONVERSATION,
                    conversationId = convId,
                ).apply {
                    data = Uri.parse("harmony-internal://reply/${Uri.encode(convId)}")
                }
            } else {
                ShortcutEntryActivity.buildIntent(
                    context = appCtx,
                    action = ShortcutEntryActivity.ACTION_QS_TILE_OPEN,
                )
            }
            val openPi = PendingIntent.getActivity(
                appCtx,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val publicVersion = HarmonyNotificationPrivacy.buildRedactedCompatPublicVersion(
                context = appCtx,
                channelId = REPLY_CHANNEL_ID,
                smallIconRes = R.drawable.ic_tile_harmony,
                title = if (isArabic) HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_AR else HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_EN,
                text = if (isArabic) HarmonyNotificationPrivacy.PUBLIC_REPLY_TEXT_AR else HarmonyNotificationPrivacy.PUBLIC_REPLY_TEXT_EN,
                ongoing = false,
                category = NotificationCompat.CATEGORY_MESSAGE,
            )

            val builder = NotificationCompat.Builder(appCtx, REPLY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_harmony)
                .setContentTitle(copy.title)
                .setContentText(copy.body)
                .setAutoCancel(true)
                .setOnlyAlertOnce(onlyAlertOnce)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setGroup("harmony_conv|${convId.trim().ifEmpty { "default" }}")
                .setContentIntent(openPi)

            if (copy.includeSensitiveActions) {
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(copy.body))
                copy.subText?.let { builder.setSubText(it) }
                builder.addAction(0, if (isArabic) "فتح" else "Open", openPi)
            }

            nm.notify(tag, notifId, builder.build())

            val deferKey = "reply:$tag"
            if (locked) {
                registerDeferredUnlockEntry(
                    appCtx,
                    deferKey,
                    DeferredUnlockEntry.Reply(convId = convId, convTitle = convTitle, replyBody = replyBody, isArabic = isArabic),
                )
            } else {
                removeDeferredUnlockEntry(deferKey)
            }
        }
    }

    fun postToolApprovalRequired(
        context: Context,
        ticket: ApprovalNotificationTicket,
        onlyAlertOnce: Boolean = false,
    ) {
        runCatching {
            val appCtx = context.applicationContext
            ensureChannels(appCtx, isArabic = ticket.isArabic)
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val locked = HarmonyNotificationPrivacy.isKeyguardLocked(appCtx)
            val copy = HarmonyNotificationPrivacy.redactApprovalForLockScreen(
                serverName = ticket.serverName,
                toolName = ticket.toolName,
                riskLabel = ticket.riskLabel,
                isKeyguardLocked = locked,
                isArabic = ticket.isArabic,
            )
            val notifId = approvalNotificationId(ticket.requestId)
            val tag = approvalNotificationTag(ticket.requestId)

            val openIntent = ShortcutEntryActivity.buildIntent(
                context = appCtx,
                action = ShortcutEntryActivity.ACTION_QS_TILE_OPEN,
            ).apply {
                data = Uri.parse("harmony-internal://approval-open/${Uri.encode(ticket.requestId)}/${ticket.generationId}")
            }
            val openPi = PendingIntent.getActivity(
                appCtx,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val publicVersion = HarmonyNotificationPrivacy.buildRedactedCompatPublicVersion(
                context = appCtx,
                channelId = APPROVAL_CHANNEL_ID,
                smallIconRes = R.drawable.ic_tile_harmony,
                title = if (ticket.isArabic) HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_AR else HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_EN,
                text = if (ticket.isArabic) HarmonyNotificationPrivacy.PUBLIC_APPROVAL_TEXT_AR else HarmonyNotificationPrivacy.PUBLIC_APPROVAL_TEXT_EN,
                ongoing = false,
                category = NotificationCompat.CATEGORY_STATUS,
            )

            val builder = NotificationCompat.Builder(appCtx, APPROVAL_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_harmony)
                .setContentTitle(copy.title)
                .setContentText(copy.body)
                .setAutoCancel(false)
                .setOnlyAlertOnce(onlyAlertOnce)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setContentIntent(openPi)

            if (copy.includeSensitiveActions) {
                copy.subText?.let { builder.setSubText(it) }
                val baseReqCode = nextApprovalPendingIntentRequestCode()
                val approvePi = buildApprovalActionPendingIntent(
                    context = appCtx,
                    ticket = ticket,
                    decisionWire = ApprovalTicketRegistry.DECISION_APPROVE,
                    requestCode = baseReqCode,
                    notificationId = notifId,
                )
                val denyPi = buildApprovalActionPendingIntent(
                    context = appCtx,
                    ticket = ticket,
                    decisionWire = ApprovalTicketRegistry.DECISION_DENY,
                    requestCode = baseReqCode + 1,
                    notificationId = notifId,
                )
                val approveAction = NotificationCompat.Action.Builder(
                    0,
                    if (ticket.isArabic) "موافقة" else "Approve",
                    approvePi,
                ).setAuthenticationRequired(true).build()
                val denyAction = NotificationCompat.Action.Builder(
                    0,
                    if (ticket.isArabic) "رفض" else "Deny",
                    denyPi,
                ).setAuthenticationRequired(true).build()
                builder.addAction(approveAction)
                builder.addAction(denyAction)
            }

            nm.notify(tag, notifId, builder.build())

            val deferKey = "approval:${ticket.requestId}"
            if (locked) {
                registerDeferredUnlockEntry(appCtx, deferKey, DeferredUnlockEntry.Approval(ticket))
            } else {
                removeDeferredUnlockEntry(deferKey)
            }
        }
    }

    internal fun trackedApprovalNotificationCount(): Int = approvalNotifIdsByRequest.size

    internal fun currentApprovalNotificationSeq(): Int = approvalNotifIdSeq.get()

    internal fun removeTrackedApprovalNotificationId(requestId: String): Int? {
        val cleanId = requestId.trim()
        if (cleanId.isEmpty()) return null
        return approvalNotifIdsByRequest.remove(cleanId)
    }

    fun cancelToolApprovalNotification(
        context: Context,
        requestId: String,
        fallbackNotificationId: Int = -1,
    ) {
        val cleanId = requestId.trim()
        if (cleanId.isEmpty()) return
        removeDeferredUnlockEntry("approval:$cleanId")
        // Never call approvalNotificationId(cleanId) on a miss — that would permanently leak a map
        // entry and advance approvalNotifIdSeq (#243.5). Instead, remove tracked ID if present and
        // otherwise cancel by fallback ID or activeNotifications tag scan for post-restart cleanup (#331).
        val trackedId = approvalNotifIdsByRequest.remove(cleanId)
        val tag = approvalNotificationTag(cleanId)
        runCatching {
            val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            if (trackedId != null) {
                nm.cancel(tag, trackedId)
                return
            }
            if (fallbackNotificationId > 0) {
                nm.cancel(tag, fallbackNotificationId)
            }
            runCatching {
                nm.activeNotifications?.forEach { sbn ->
                    if (sbn.tag == tag) {
                        nm.cancel(sbn.tag, sbn.id)
                    }
                }
            }
        }
    }

    fun cancelAllApprovalNotifications(context: Context) {
        val activeIds = HarmonyApprovalNotificationBus.registry.peekAllActiveTickets().map { it.requestId }
        for (id in activeIds) {
            cancelToolApprovalNotification(context, id)
        }
    }

    fun clearPendingUnlockReveals() {
        synchronized(deferredLock) {
            deferredUnlockEntries.clear()
            unregisterUnlockReceiverLocked()
        }
    }

    private fun buildApprovalActionPendingIntent(
        context: Context,
        ticket: ApprovalNotificationTicket,
        decisionWire: String,
        requestCode: Int,
        notificationId: Int = -1,
    ): PendingIntent {
        val intent = HarmonyApprovalActionReceiver.buildDecisionIntent(
            context = context,
            requestId = ticket.requestId,
            authToken = ticket.authToken,
            generationId = ticket.generationId,
            decisionWire = decisionWire,
            notificationId = notificationId,
        )
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun registerDeferredUnlockEntry(
        appCtx: Context,
        key: String,
        entry: DeferredUnlockEntry,
    ) {
        synchronized(deferredLock) {
            deferredUnlockEntries[key] = entry
            if (unlockReceiver == null) {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        if (intent?.action != Intent.ACTION_USER_PRESENT) return
                        revealDeferredEntriesOnUnlock(appCtx)
                    }
                }
                val registered = runCatching {
                    val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        @Suppress("UnspecifiedRegisterReceiverFlag")
                        appCtx.registerReceiver(receiver, filter)
                    }
                    true
                }.getOrDefault(false)
                if (registered) {
                    unlockReceiver = receiver
                    unlockReceiverAppCtx = appCtx
                }
            }
        }
    }

    private fun removeDeferredUnlockEntry(key: String) {
        synchronized(deferredLock) {
            deferredUnlockEntries.remove(key)
            if (deferredUnlockEntries.isEmpty()) {
                unregisterUnlockReceiverLocked()
            }
        }
    }

    private fun revealDeferredEntriesOnUnlock(appCtx: Context) {
        val toReveal: List<DeferredUnlockEntry> = synchronized(deferredLock) {
            val copy = deferredUnlockEntries.values.toList()
            deferredUnlockEntries.clear()
            unregisterUnlockReceiverLocked()
            copy
        }
        for (entry in toReveal) {
            when (entry) {
                is DeferredUnlockEntry.Reply -> {
                    postBackgroundReplyReady(
                        context = appCtx,
                        convId = entry.convId,
                        convTitle = entry.convTitle,
                        replyBody = entry.replyBody,
                        isArabic = entry.isArabic,
                        onlyAlertOnce = true,
                    )
                }
                is DeferredUnlockEntry.Approval -> {
                    // Only repost if the approval ticket is still live (not resolved or cancelled while locked).
                    val live = HarmonyApprovalNotificationBus.peekTicket(entry.ticket.requestId)
                    if (live != null && live.generationId == entry.ticket.generationId) {
                        postToolApprovalRequired(
                            context = appCtx,
                            ticket = live,
                            onlyAlertOnce = true,
                        )
                    }
                }
            }
        }
    }

    private fun unregisterUnlockReceiverLocked() {
        val receiver = unlockReceiver ?: return
        val ctx = unlockReceiverAppCtx
        unlockReceiver = null
        unlockReceiverAppCtx = null
        if (ctx != null) {
            runCatching { ctx.unregisterReceiver(receiver) }
        }
    }
}
