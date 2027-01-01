// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Non-exported (`android:exported="false"`) [BroadcastReceiver] handling inline notification-shade
 * Approve / Deny actions for pending MCP & CUA tool approvals (`Sys #3`, `0` extra Play permissions).
 *
 * Security defense-in-depth:
 * - Non-exported manifest receiver (external apps cannot target it).
 * - Validates explicit action string, 128-bit single-use cryptographic `authToken` via constant-time
 *   `MessageDigest.isEqual`, monotonic `generationId`, and ticket TTL via [HarmonyApprovalNotificationBus].
 * - Fails closed on missing/forged/stale/expired broadcasts without mutating approval state.
 */
class HarmonyApprovalActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val incoming = intent ?: return
        val result = handleDecisionIntent(incoming, HarmonyApprovalNotificationBus.registry)
        if (shouldDismissNotificationAfterDispatch(result)) {
            val hintNotifId = runCatching { incoming.getIntExtra(EXTRA_NOTIFICATION_ID, -1) }.getOrDefault(-1)
            HarmonyNotificationCenter.cancelToolApprovalNotification(
                context = appCtx,
                requestId = result.requestId,
                fallbackNotificationId = hintNotifId,
            )
        }
    }

    companion object {
        const val ACTION_APPROVAL_DECISION: String = "com.harmony.qwen4.action.TOOL_APPROVAL_DECISION"
        const val EXTRA_REQUEST_ID: String = "extra_approval_request_id"
        const val EXTRA_AUTH_TOKEN: String = "extra_approval_auth_token"
        const val EXTRA_GENERATION_ID: String = "extra_approval_generation_id"
        const val EXTRA_DECISION: String = "extra_approval_decision"
        const val EXTRA_NOTIFICATION_ID: String = "extra_approval_notification_id"

        /**
         * Determines whether the notification-shade card should be dismissed after dispatch (#331):
         * - Dismisses on `ACCEPTED` (decision delivered), `EXPIRED` (ticket pruned), and
         *   `UNKNOWN_REQUEST` (already resolved / post-restart stale shade notification).
         * - Security invariant: NEVER dismisses on `INVALID_TOKEN`, `STALE_GENERATION`,
         *   `INVALID_ACTION`, `MISSING_FIELDS`, or `UNSUPPORTED_DECISION` so forged or stale
         *   broadcasts cannot suppress an active valid approval prompt.
         */
        internal fun shouldDismissNotificationAfterDispatch(result: ApprovalDispatchResult): Boolean =
            result.requestId.isNotEmpty() && (
                result.accepted ||
                    result.status == ApprovalDispatchStatus.EXPIRED ||
                    result.status == ApprovalDispatchStatus.UNKNOWN_REQUEST
                )

        fun buildDecisionIntent(
            context: Context,
            requestId: String,
            authToken: String,
            generationId: Long,
            decisionWire: String,
            notificationId: Int = -1,
        ): Intent = Intent(context.applicationContext, HarmonyApprovalActionReceiver::class.java).apply {
            action = ACTION_APPROVAL_DECISION
            data = Uri.parse(
                "harmony-internal://approval/${Uri.encode(requestId)}/$generationId/${Uri.encode(decisionWire)}",
            )
            putExtra(EXTRA_REQUEST_ID, requestId)
            putExtra(EXTRA_AUTH_TOKEN, authToken)
            putExtra(EXTRA_GENERATION_ID, generationId)
            putExtra(EXTRA_DECISION, decisionWire)
            if (notificationId > 0) {
                putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            }
        }

        /**
         * Pure JVM-testable broadcast payload validation and dispatch entrypoint.
         */
        fun handleDecisionPayload(
            action: String?,
            requestId: String?,
            authToken: String?,
            generationId: Long,
            decisionWire: String?,
            registry: ApprovalTicketRegistry,
        ): ApprovalDispatchResult {
            if (action != ACTION_APPROVAL_DECISION) {
                return ApprovalDispatchResult(
                    status = ApprovalDispatchStatus.INVALID_ACTION,
                    requestId = requestId?.trim().orEmpty(),
                )
            }
            return registry.dispatchDecision(
                requestId = requestId,
                authToken = authToken,
                generationId = generationId,
                decisionWire = decisionWire,
            )
        }

        internal fun handleDecisionIntent(
            intent: Intent,
            registry: ApprovalTicketRegistry,
        ): ApprovalDispatchResult = handleDecisionPayload(
            action = intent.action,
            requestId = runCatching { intent.getStringExtra(EXTRA_REQUEST_ID) }.getOrNull(),
            authToken = runCatching { intent.getStringExtra(EXTRA_AUTH_TOKEN) }.getOrNull(),
            generationId = runCatching { intent.getLongExtra(EXTRA_GENERATION_ID, 0L) }.getOrDefault(0L),
            decisionWire = runCatching { intent.getStringExtra(EXTRA_DECISION) }.getOrNull(),
            registry = registry,
        )
    }
}
