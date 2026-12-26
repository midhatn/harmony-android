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
        if (result.accepted && result.requestId.isNotEmpty()) {
            HarmonyNotificationCenter.cancelToolApprovalNotification(appCtx, result.requestId)
        }
    }

    companion object {
        const val ACTION_APPROVAL_DECISION: String = "com.harmony.qwen4.action.TOOL_APPROVAL_DECISION"
        const val EXTRA_REQUEST_ID: String = "extra_approval_request_id"
        const val EXTRA_AUTH_TOKEN: String = "extra_approval_auth_token"
        const val EXTRA_GENERATION_ID: String = "extra_approval_generation_id"
        const val EXTRA_DECISION: String = "extra_approval_decision"

        fun buildDecisionIntent(
            context: Context,
            requestId: String,
            authToken: String,
            generationId: Long,
            decisionWire: String,
        ): Intent = Intent(context.applicationContext, HarmonyApprovalActionReceiver::class.java).apply {
            action = ACTION_APPROVAL_DECISION
            data = Uri.parse(
                "harmony-internal://approval/${Uri.encode(requestId)}/$generationId/${Uri.encode(decisionWire)}",
            )
            putExtra(EXTRA_REQUEST_ID, requestId)
            putExtra(EXTRA_AUTH_TOKEN, authToken)
            putExtra(EXTRA_GENERATION_ID, generationId)
            putExtra(EXTRA_DECISION, decisionWire)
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
