// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.harmony.qwen4.ui.HarmonyViewModel
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/**
 * Per-process cryptographic launch-token gate used by non-exported [ShortcutEntryActivity] to
 * authenticate trusted internal shortcut, dynamic-conversation, widget, and Quick Settings tile
 * handoffs to exported [MainActivity].
 *
 * Each process generates a fresh 128-bit random UUID via [SecureRandom]. Because
 * [ShortcutEntryActivity] has `android:exported="false"`, external apps cannot reach it to obtain
 * the process token, and constant-time comparison rejects forged or stale tokens.
 */
class ShortcutLaunchTokenGate(
    private val random: SecureRandom = SecureRandom(),
) {
    val processToken: String = generateRandomUuid(random)

    fun isValid(candidate: String?): Boolean {
        val clean = candidate?.trim().orEmpty()
        if (clean.length != processToken.length) return false
        return MessageDigest.isEqual(
            clean.toByteArray(Charsets.UTF_8),
            processToken.toByteArray(Charsets.UTF_8),
        )
    }

    companion object {
        private fun generateRandomUuid(random: SecureRandom): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            // RFC 4122 version 4 & variant bits
            bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
            bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
            val bb = ByteBuffer.wrap(bytes)
            val msb = bb.long
            val lsb = bb.long
            return UUID(msb, lsb).toString()
        }
    }
}

/**
 * Non-exported (`android:exported="false"`) `Theme.NoDisplay` trampoline activity for Harmony's
 * launcher shortcuts, dynamic recent-conversation shortcuts, home-screen widget buttons, and
 * Quick Settings tile launches.
 *
 * Stamps the live process's random UUID launch token onto the forwarded [MainActivity] intent
 * and finishes immediately, preventing external apps from spoofing privileged internal entrypoints.
 */
class ShortcutEntryActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val incoming = intent ?: return
            val action = incoming.action?.trim().orEmpty()
            if (!isAllowedShortcutAction(action)) return

            val conversationId = sanitizeConversationId(incoming.getStringExtra(EXTRA_CONVERSATION_ID))
            if (action == ACTION_OPEN_CONVERSATION && conversationId.isEmpty()) return

            val forward = Intent(this, MainActivity::class.java).apply {
                this.action = action
                flags = FORWARD_FLAGS
                putExtra(EXTRA_LAUNCH_TOKEN, processTokenGate.processToken)
                if (conversationId.isNotEmpty()) {
                    putExtra(EXTRA_CONVERSATION_ID, conversationId)
                }
            }
            runCatching { startActivity(forward) }
        } finally {
            finish()
        }
    }

    companion object {
        const val ACTION_OPEN_CONVERSATION: String = "com.harmony.qwen4.SHORTCUT_OPEN_CONVERSATION"
        const val ACTION_WIDGET_NEW_CHAT: String = "com.harmony.qwen4.WIDGET_NEW_CHAT"
        const val ACTION_WIDGET_VOICE: String = "com.harmony.qwen4.WIDGET_VOICE"
        const val ACTION_WIDGET_CAMERA_OCR: String = "com.harmony.qwen4.WIDGET_CAMERA_OCR"
        const val ACTION_WIDGET_IMAGE_STUDIO: String = "com.harmony.qwen4.WIDGET_IMAGE_STUDIO"
        const val ACTION_QS_TILE_OPEN: String = "com.harmony.qwen4.QS_TILE_OPEN"

        const val EXTRA_LAUNCH_TOKEN: String = "com.harmony.qwen4.extra.SHORTCUT_LAUNCH_TOKEN"
        const val EXTRA_CONVERSATION_ID: String = "com.harmony.qwen4.extra.CONVERSATION_ID"

        const val ENTRY_LAUNCH_FLAGS: Int =
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP

        const val FORWARD_FLAGS: Int =
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP

        private val ALLOWED_ACTIONS: Set<String> = setOf(
            HarmonyViewModel.SHORTCUT_NEW_CHAT,
            HarmonyViewModel.SHORTCUT_PHOTO_QA,
            HarmonyViewModel.SHORTCUT_TOGGLE_API,
            ACTION_OPEN_CONVERSATION,
            ACTION_WIDGET_NEW_CHAT,
            ACTION_WIDGET_VOICE,
            ACTION_WIDGET_CAMERA_OCR,
            ACTION_WIDGET_IMAGE_STUDIO,
            ACTION_QS_TILE_OPEN,
        )

        private val SAFE_CONV_ID_RE = Regex("""^[A-Za-z0-9._:-]{1,128}$""")

        internal val processTokenGate: ShortcutLaunchTokenGate = ShortcutLaunchTokenGate()

        fun isAllowedShortcutAction(action: String?): Boolean =
            action != null && action.trim() in ALLOWED_ACTIONS

        fun sanitizeConversationId(raw: String?): String {
            val clean = raw?.trim().orEmpty()
            return if (SAFE_CONV_ID_RE.matches(clean)) clean else ""
        }

        fun isValidLaunchToken(token: String?): Boolean = processTokenGate.isValid(token)

        fun isTrustedLaunchIntent(intent: Intent?): Boolean {
            if (intent == null) return false
            val action = intent.action?.trim().orEmpty()
            if (!isAllowedShortcutAction(action)) return false
            val token = runCatching { intent.getStringExtra(EXTRA_LAUNCH_TOKEN) }.getOrNull()
            return isValidLaunchToken(token)
        }

        fun buildIntent(
            context: Context,
            action: String,
            conversationId: String? = null,
        ): Intent {
            require(isAllowedShortcutAction(action)) { "Unsupported shortcut action: $action" }
            return Intent(context.applicationContext, ShortcutEntryActivity::class.java).apply {
                this.action = action
                addFlags(ENTRY_LAUNCH_FLAGS)
                val safeConvId = sanitizeConversationId(conversationId)
                if (safeConvId.isNotEmpty()) {
                    putExtra(EXTRA_CONVERSATION_ID, safeConvId)
                }
            }
        }
    }
}
