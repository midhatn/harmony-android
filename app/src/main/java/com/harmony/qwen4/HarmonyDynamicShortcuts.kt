// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lightweight metadata input for publishing dynamic recent-conversation launcher shortcuts.
 */
data class RecentConversationShortcutCandidate(
    val conversationId: String,
    val title: String,
    val updatedAtMs: Long,
    val isIncognito: Boolean = false,
)

/**
 * Pure JVM-testable prepared dynamic shortcut descriptor ready for [ShortcutManagerCompat].
 */
data class PreparedDynamicShortcut(
    val shortcutId: String,
    val conversationId: String,
    val shortLabel: String,
    val longLabel: String,
    val rank: Int,
)

/**
 * Privacy-safe dynamic launcher shortcut manager built on [ShortcutManagerCompat] (zero extra
 * permissions):
 *
 * - Publishes top recent **non-Incognito** conversations routed through non-exported
 *   [ShortcutEntryActivity] (per-process random UUID launch token!).
 * - Strictly excludes Incognito conversations and immediately clears all dynamic shortcuts when
 *   an Incognito session is active or local chat history is wiped.
 * - Clips labels strictly by Unicode code points so Arabic diacritics and emoji surrogate pairs
 *   are never split.
 * - Executes binder IPC on a dedicated single-thread background executor so UI frames stay smooth.
 */
object HarmonyDynamicShortcuts {

    const val STATIC_SHORTCUT_COUNT: Int = 3
    const val MAX_DYNAMIC_CONVERSATION_SHORTCUTS: Int = 2
    const val MAX_SHORT_LABEL_CODE_POINTS: Int = 14
    const val MAX_LONG_LABEL_CODE_POINTS: Int = 28
    private const val SHORTCUT_ID_PREFIX: String = "recent_conv_"

    private val CONTROL_AND_BIDI_OVERRIDE_RE = Regex(
        """[\u0000-\u001F\u007F\u202A-\u202E\u2066-\u2069]""",
    )
    private val MULTI_SPACE_RE = Regex("""\s+""")

    private val ipcExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "harmony-shortcuts-ipc").apply { isDaemon = true }
    }

    /**
     * Computes how many dynamic shortcuts fit cleanly alongside static `shortcuts.xml` entries
     * without exceeding Android's launcher cap.
     */
    fun computeDynamicSlotBudget(
        maxShortcutsPerActivity: Int,
        staticShortcutCount: Int = STATIC_SHORTCUT_COUNT,
        maxDynamicCap: Int = MAX_DYNAMIC_CONVERSATION_SHORTCUTS,
    ): Int {
        if (maxShortcutsPerActivity <= 0 || maxDynamicCap <= 0) return 0
        val available = maxShortcutsPerActivity - staticShortcutCount.coerceAtLeast(0)
        return available.coerceIn(0, maxDynamicCap)
    }

    /**
     * Clips [raw] strictly on Unicode code-point boundaries (never splitting UTF-16 surrogate
     * pairs) after stripping control and BiDi-override characters.
     */
    fun clipLabelByCodePoints(
        raw: String,
        maxCodePoints: Int,
        fallback: String = "Chat",
    ): String {
        val safeMax = maxCodePoints.coerceAtLeast(2)
        val clean = MULTI_SPACE_RE.replace(
            CONTROL_AND_BIDI_OVERRIDE_RE.replace(raw, " "),
            " ",
        ).trim()
        val effective = clean.ifEmpty { fallback.trim().ifEmpty { "Chat" } }
        val totalCodePoints = effective.codePointCount(0, effective.length)
        if (totalCodePoints <= safeMax) return effective
        val cutOffset = effective.offsetByCodePoints(0, safeMax - 1)
        return effective.substring(0, cutOffset).trimEnd() + "…"
    }

    /**
     * Pure JVM-testable dynamic shortcut selection & privacy filter:
     * - Returns an empty list whenever [isIncognitoSession] is `true` (triggers immediate auto-clear).
     * - Excludes any candidate marked `isIncognito = true`, carrying an `incognito` ID prefix, or
     *   having an invalid/blank `conversationId`.
     * - Sorts eligible conversations by most recently updated first and respects [slotBudget].
     */
    fun prepareShortcuts(
        candidates: List<RecentConversationShortcutCandidate>,
        slotBudget: Int = MAX_DYNAMIC_CONVERSATION_SHORTCUTS,
        isIncognitoSession: Boolean = false,
        fallbackLabel: String = "Recent Chat",
    ): List<PreparedDynamicShortcut> {
        if (isIncognitoSession || slotBudget <= 0 || candidates.isEmpty()) return emptyList()

        val seenIds = HashSet<String>()
        val eligible = candidates
            .asSequence()
            .filter { !it.isIncognito }
            .mapNotNull { candidate ->
                val safeConvId = ShortcutEntryActivity.sanitizeConversationId(candidate.conversationId)
                if (safeConvId.isEmpty()) return@mapNotNull null
                if (safeConvId.startsWith("incognito", ignoreCase = true)) return@mapNotNull null
                candidate.copy(conversationId = safeConvId)
            }
            .sortedByDescending { it.updatedAtMs }
            .filter { seenIds.add(it.conversationId) }
            .take(slotBudget)
            .toList()

        return eligible.mapIndexed { idx, item ->
            PreparedDynamicShortcut(
                shortcutId = buildCollisionSafeShortcutId(item.conversationId),
                conversationId = item.conversationId,
                shortLabel = clipLabelByCodePoints(item.title, MAX_SHORT_LABEL_CODE_POINTS, fallbackLabel),
                longLabel = clipLabelByCodePoints(item.title, MAX_LONG_LABEL_CODE_POINTS, fallbackLabel),
                rank = idx,
            )
        }
    }

    /**
     * Builds a `<= 64`-char shortcut ID without truncating long conversation IDs into colliding
     * prefixes (`#339`): when the raw ID exceeds 64 chars, appends a deterministic 16-hex SHA-256
     * digest suffix of the full conversation ID.
     */
    internal fun buildCollisionSafeShortcutId(conversationId: String): String {
        val raw = "$SHORTCUT_ID_PREFIX$conversationId"
        if (raw.length <= 64) return raw
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(conversationId.toByteArray(Charsets.UTF_8))
        val hex16 = digest.take(8).joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
        val maxPrefix = 64 - 1 - hex16.length // 47 chars + '_' + 16 hex = 64 chars exact
        return "${raw.take(maxPrefix)}_$hex16"
    }

    /**
     * Publishes recent non-Incognito conversations to Android's launcher asynchronously via
     * [ShortcutManagerCompat]. Automatically clears all dynamic shortcuts when [isIncognitoSession]
     * is `true` or no eligible conversations remain.
     */
    fun publishRecentConversations(
        context: Context,
        candidates: List<RecentConversationShortcutCandidate>,
        isIncognitoSession: Boolean = false,
    ) {
        val appCtx = context.applicationContext
        val fallbackLabel = runCatching { appCtx.getString(R.string.shortcut_recent_chat_fallback) }
            .getOrDefault("Recent Chat")
        ipcExecutor.execute {
            runCatching {
                if (isIncognitoSession) {
                    ShortcutManagerCompat.removeAllDynamicShortcuts(appCtx)
                    return@runCatching
                }
                val maxPerActivity = ShortcutManagerCompat.getMaxShortcutCountPerActivity(appCtx)
                val budget = computeDynamicSlotBudget(maxPerActivity)
                val prepared = prepareShortcuts(
                    candidates = candidates,
                    slotBudget = budget,
                    isIncognitoSession = false,
                    fallbackLabel = fallbackLabel,
                )
                if (prepared.isEmpty()) {
                    ShortcutManagerCompat.removeAllDynamicShortcuts(appCtx)
                    return@runCatching
                }
                val icon = IconCompat.createWithResource(appCtx, R.drawable.ic_shortcut_harmony)
                val shortcuts = prepared.map { item ->
                    val entryIntent = ShortcutEntryActivity.buildIntent(
                        context = appCtx,
                        action = ShortcutEntryActivity.ACTION_OPEN_CONVERSATION,
                        conversationId = item.conversationId,
                    )
                    ShortcutInfoCompat.Builder(appCtx, item.shortcutId)
                        .setShortLabel(item.shortLabel)
                        .setLongLabel(item.longLabel)
                        .setIcon(icon)
                        .setRank(item.rank)
                        .setIntent(entryIntent)
                        .build()
                }
                ShortcutManagerCompat.setDynamicShortcuts(appCtx, shortcuts)
            }
        }
    }

    /**
     * Immediately removes all dynamic shortcuts (used on Incognito entry and local history wipe).
     */
    fun clearAllDynamicShortcuts(context: Context) {
        val appCtx = context.applicationContext
        ipcExecutor.execute {
            runCatching { ShortcutManagerCompat.removeAllDynamicShortcuts(appCtx) }
        }
    }
}
