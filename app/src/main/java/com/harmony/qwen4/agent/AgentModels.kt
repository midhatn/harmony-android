// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.agent

import androidx.compose.runtime.Immutable
import com.harmony.qwen4.mcp.McpServerStore
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/**
 * Five independent non-blocking execution lanes for Harmony's Play-compliant parallel agent control plane.
 */
enum class AgentLane(val wire: String) {
    /** Lane 0: Instant UI / reflex controls — never blocked by inference, media, web, or MCP. */
    TIER0_REFLEX("tier0_reflex"),

    /** Lane 1: On-device Qwen4 deep brain with P0 foreground preemption over P1/P2 agents. */
    TIER1_QWEN4("tier1_qwen4"),

    /** Lane 2: Local FLUX.2 / Ming image generation & Waraqa OCR with step-boundary yield/resume. */
    TIER2_MEDIA_OCR("tier2_media_ocr"),

    /** Lane 3: Concurrent remote MCP tasks (@pc, @mac, @server, @<any>) honoring Policy Firewall. */
    REMOTE_MCP("remote_mcp"),

    /** Lane 4: Play-compliant multi-tab sandboxed in-app WebView CUA (up to 3 parallel tabs). */
    WEBVIEW_CUA("webview_cua");

    companion object {
        fun fromWire(raw: String?): AgentLane =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: TIER0_REFLEX
    }
}

/**
 * Cooperative scheduling priority for Lane 1 (`Qwen4`) and background tasks.
 * `P0_FOREGROUND` user chat strictly preempts `P1_INTERACTIVE_CUA` and `P2_BACKGROUND`.
 */
enum class AgentPriority(val level: Int, val headerValue: String) {
    P0_FOREGROUND(0, "P0"),
    P1_INTERACTIVE_CUA(1, "P1"),
    P2_BACKGROUND(2, "P2");

    companion object {
        fun fromLevel(level: Int): AgentPriority =
            entries.firstOrNull { it.level == level } ?: P2_BACKGROUND
    }
}

enum class TaskRiskTier(val wire: String, val rank: Int) {
    READ_ONLY("read_only", 0),
    DRAFT("draft", 1),
    COMMIT("commit", 2);

    companion object {
        fun fromWire(raw: String?): TaskRiskTier =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: READ_ONLY
    }
}

enum class AgentTaskStatus(val wire: String) {
    QUEUED("queued"),
    RUNNING("running"),
    WAITING_DEPENDENCY("waiting_dependency"),
    WAITING_APPROVAL("waiting_approval"),
    PAUSED_SCREEN_LOCK("paused_screen_lock"),
    PAUSED_RESUMABLE("paused_resumable"),
    RECONCILE_REQUIRED("reconcile_required"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled");

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED

    val isActiveOrPaused: Boolean
        get() = !isTerminal

    companion object {
        fun fromWire(raw: String?): AgentTaskStatus =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: QUEUED
    }
}

enum class AgentPauseReason(val wire: String) {
    NONE(""),
    APP_RESTART("app_restart"),
    BATTERY_LOW("battery_low"),
    BATTERY_CRITICAL("battery_critical"),
    DEVICE_SHUTDOWN("device_shutdown"),
    USER_PAUSED("user_paused");

    companion object {
        fun fromWire(raw: String?): AgentPauseReason =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: NONE
    }
}

/**
 * Structured restart/battery checkpoint stored per task so seamless resume skips already-completed
 * steps (`lastCompletedStepSeq`) and preserves partial streamed output, WebView CUA URL, and dependencies.
 */
@Immutable
data class AgentRecoveryCheckpoint(
    val lastCompletedStepSeq: Int = 0,
    val partialOutput: String = "",
    val webCuaUrl: String = "",
    val dependencyTaskIds: List<String> = emptyList(),
    val pauseReason: AgentPauseReason = AgentPauseReason.NONE,
    val savedAtMs: Long = 0L,
) {
    fun toJsonString(): String = JSONObject().apply {
        put("last_completed_step_seq", lastCompletedStepSeq)
        put("partial_output", AgentBoundedLedger.compactEvidence(partialOutput))
        put("web_cua_url", webCuaUrl)
        put("dependency_task_ids", JSONArray(dependencyTaskIds))
        put("pause_reason", pauseReason.wire)
        put("saved_at_ms", savedAtMs)
    }.toString()

    companion object {
        fun fromJsonString(raw: String?): AgentRecoveryCheckpoint? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = JSONObject(raw)
                val deps = mutableListOf<String>()
                val dArr = obj.optJSONArray("dependency_task_ids")
                if (dArr != null) {
                    for (i in 0 until dArr.length()) {
                        val v = dArr.optString(i, "").trim()
                        if (v.isNotEmpty()) deps += v
                    }
                }
                AgentRecoveryCheckpoint(
                    lastCompletedStepSeq = obj.optInt("last_completed_step_seq", 0).coerceAtLeast(0),
                    partialOutput = obj.optString("partial_output", ""),
                    webCuaUrl = obj.optString("web_cua_url", ""),
                    dependencyTaskIds = deps,
                    pauseReason = AgentPauseReason.fromWire(obj.optString("pause_reason", "")),
                    savedAtMs = obj.optLong("saved_at_ms", 0L),
                )
            }.getOrNull()
        }
    }
}

enum class AgentStepStatus(val wire: String) {
    PENDING("pending"),
    RUNNING("running"),
    WAITING_APPROVAL("waiting_approval"),
    RECONCILE_REQUIRED("reconcile_required"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled");

    companion object {
        fun fromWire(raw: String?): AgentStepStatus =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: PENDING
    }
}

enum class AgentRequestStatus(val wire: String) {
    PENDING("pending"),
    IN_FLIGHT("in_flight"),
    UNCERTAIN_RECONCILE("uncertain_reconcile"),
    APPROVED("approved"),
    DENIED("denied"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled");

    companion object {
        fun fromWire(raw: String?): AgentRequestStatus =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: PENDING
    }
}

/**
 * Immutable Task Capability Envelope locked strictly from the user's original prompt *before*
 * ingesting any untrusted web DOM or remote MCP tool output.
 *
 * Untrusted web pages or MCP responses can NEVER expand [allowedDomains], [allowedMcpHandles],
 * or [maxRiskTier].
 */
@Immutable
data class TaskCapabilityEnvelope(
    val allowedDomains: Set<String> = emptySet(),
    val allowedMcpHandles: Set<String> = emptySet(),
    val maxRiskTier: TaskRiskTier = TaskRiskTier.READ_ONLY,
    val allowSubdomains: Boolean = true,
    val lockedFromPromptSha256: String = "",
    val sealedAtMs: Long = 0L,
) {
    fun isRiskPermitted(required: TaskRiskTier): Boolean = required.rank <= maxRiskTier.rank

    fun isMcpHandleAllowed(rawHandle: String): Boolean {
        if (allowedMcpHandles.isEmpty()) return false
        val norm = McpServerStore.normalizeHandle(rawHandle)
        return allowedMcpHandles.any { McpServerStore.normalizeHandle(it) == norm }
    }

    fun isDomainAllowed(rawUrlOrHost: String): Boolean {
        val trimmed = rawUrlOrHost.trim()
        if (trimmed.isEmpty() || allowedDomains.isEmpty()) return false
        val lower = trimmed.lowercase(Locale.ROOT)

        // Hard-block dangerous non-web schemes unconditionally
        if (
            lower.startsWith("javascript:") ||
            lower.startsWith("file:") ||
            lower.startsWith("content:") ||
            lower.startsWith("data:") ||
            lower.startsWith("intent:") ||
            lower.startsWith("vbscript:") ||
            lower.startsWith("blob:")
        ) {
            return false
        }

        val host = extractNormalizedHost(trimmed) ?: return false
        if (isPrivateOrLoopbackHost(host)) return false
        return allowedDomains.any { allowed ->
            val cleanAllowed = allowed.trim().lowercase(Locale.ROOT).trimStart('.')
            if (cleanAllowed.isEmpty() || isPrivateOrLoopbackHost(cleanAllowed)) {
                false
            } else if (host == cleanAllowed) {
                true
            } else {
                allowSubdomains && host.endsWith(".$cleanAllowed")
            }
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("allowed_domains", JSONArray(allowedDomains.sorted()))
        put("allowed_mcp_handles", JSONArray(allowedMcpHandles.sorted()))
        put("max_risk_tier", maxRiskTier.wire)
        put("allow_subdomains", allowSubdomains)
        put("locked_from_prompt_sha256", lockedFromPromptSha256)
        put("sealed_at_ms", sealedAtMs)
    }

    companion object {
        private val URL_RE = Regex("https?://[^\\s\"'<>\\])]+", RegexOption.IGNORE_CASE)
        private val HANDLE_RE = Regex("(?<![A-Za-z0-9._-])@([a-zA-Z][a-zA-Z0-9_-]{0,19})\\b")
        private val IPV4_RE = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
        private val NUMERIC_IPV4_LABEL_RE = Regex("^(?:0[xX][0-9a-fA-F]+|\\d+)$")
        private val INTEGER_HOST_RE = Regex("^\\d+$")

        /**
         * Rejects loopback, link-local, RFC1918 private LAN, octal/hex/shorthand IPv4, multicast,
         * and non-canonical / IPv4-mapped IPv6 targets so WebView CUA cannot pivot into `127.0.0.1`
         * (`Qwen4` local API) or internal LAN services.
         */
        fun isPrivateOrLoopbackHost(rawHost: String): Boolean {
            val h = rawHost.trim().lowercase(Locale.ROOT).removeSurrounding("[", "]").trimEnd('.')
            if (h.isEmpty()) return true
            if (h == "localhost" || h.endsWith(".localhost") || h == "ip6-localhost" || h == "0.0.0.0") return true
            if (INTEGER_HOST_RE.matches(h) || h.startsWith("0x")) return true

            // Reject non-canonical IPv4 literals (octal 0177.0.0.1, hex 0x7f.0.0.1, shorthand 127.1 / 10.1)
            val labels = h.split('.')
            if (!h.contains(':') && labels.size in 1..4 && labels.all { NUMERIC_IPV4_LABEL_RE.matches(it) }) {
                if (labels.size != 4) return true
                if (labels.any { it.startsWith("0x") || (it.length > 1 && it.startsWith("0")) }) return true
            }

            val m = IPV4_RE.matchEntire(h)
            if (m != null) {
                val a = m.groupValues[1].toIntOrNull() ?: return true
                val b = m.groupValues[2].toIntOrNull() ?: return true
                val c = m.groupValues[3].toIntOrNull() ?: return true
                val d = m.groupValues[4].toIntOrNull() ?: return true
                return isPrivateOrReservedIpv4Octets(a, b, c, d)
            }
            if (h.contains(':')) {
                val cleanV6 = h.substringBefore('%')
                val bytes = parseIpv6ToBytes(cleanV6) ?: return true // fail closed on unparseable IPv6
                return isPrivateOrReservedIpv6Bytes(bytes)
            }
            return false
        }

        private fun isPrivateOrReservedIpv4Octets(a: Int, b: Int, c: Int, d: Int): Boolean {
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return true
            return a == 0 ||
                a == 10 ||
                a == 127 ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127) ||
                a >= 224 // multicast (224.0.0.0/4) & reserved (240.0.0.0/4)
        }

        private fun parseIpv6ToBytes(rawV6: String): ByteArray? {
            if (rawV6.isEmpty()) return null
            val dblIdx = rawV6.indexOf("::")
            if (dblIdx >= 0 && rawV6.indexOf("::", dblIdx + 2) >= 0) return null

            fun parseGroups(segment: String): List<Int>? {
                if (segment.isEmpty()) return emptyList()
                val parts = segment.split(':')
                val out = ArrayList<Int>(parts.size + 1)
                for (i in parts.indices) {
                    val p = parts[i]
                    if (p.isEmpty()) return null
                    if (p.contains('.')) {
                        if (i != parts.lastIndex) return null
                        val v4 = IPV4_RE.matchEntire(p) ?: return null
                        val a = v4.groupValues[1].toIntOrNull() ?: return null
                        val b = v4.groupValues[2].toIntOrNull() ?: return null
                        val c = v4.groupValues[3].toIntOrNull() ?: return null
                        val d = v4.groupValues[4].toIntOrNull() ?: return null
                        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return null
                        out += ((a shl 8) or b)
                        out += ((c shl 8) or d)
                    } else {
                        if (p.length > 4) return null
                        val v = p.toIntOrNull(16) ?: return null
                        if (v !in 0..0xFFFF) return null
                        out += v
                    }
                }
                return out
            }

            val words: IntArray = if (dblIdx >= 0) {
                val left = parseGroups(rawV6.substring(0, dblIdx)) ?: return null
                val right = parseGroups(rawV6.substring(dblIdx + 2)) ?: return null
                val missing = 8 - (left.size + right.size)
                if (missing < 1) return null
                IntArray(8).apply {
                    for (i in left.indices) this[i] = left[i]
                    for (i in right.indices) this[left.size + missing + i] = right[i]
                }
            } else {
                val all = parseGroups(rawV6) ?: return null
                if (all.size != 8) return null
                all.toIntArray()
            }
            val bytes = ByteArray(16)
            for (i in 0 until 8) {
                bytes[i * 2] = ((words[i] ushr 8) and 0xFF).toByte()
                bytes[i * 2 + 1] = (words[i] and 0xFF).toByte()
            }
            return bytes
        }

        private fun isPrivateOrReservedIpv6Bytes(b: ByteArray): Boolean {
            if (b.size != 16) return true
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            val b2 = b[2].toInt() and 0xFF
            val b3 = b[3].toInt() and 0xFF
            val b4 = b[4].toInt() and 0xFF
            val b5 = b[5].toInt() and 0xFF
            // Unspecified :: and loopback ::1
            val first15Zero = (0 until 15).all { b[it] == 0.toByte() }
            if (first15Zero && (b[15] == 0.toByte() || b[15] == 1.toByte())) return true
            // Multicast ff00::/8
            if (b0 == 0xFF) return true
            // Unique local fc00::/7
            if ((b0 and 0xFE) == 0xFC) return true
            // Link-local fe80::/10
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
            // Site-local deprecated fec0::/10
            if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true
            // Discard-only 100::/64 (RFC 6666)
            if (b0 == 0x01 && b1 == 0x00 && (2 until 8).all { b[it] == 0.toByte() }) return true
            // RFC 3056 6to4 2002::/16 (deprecated transition prefix embedding IPv4 in b[2..5])
            if (b0 == 0x20 && b1 == 0x02) return true
            // RFC 4380 Teredo 2001:0000::/32 (tunneling prefix embedding obfuscated IPv4 in b[12..15]^0xFF)
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true
            // Benchmarking 2001:2::/48 (RFC 5180)
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) return true
            // Documentation 2001:db8::/32 (RFC 3849)
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return true
            // NAT64 local-use prefix 64:ff9b:1::/48 (RFC 8215)
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && b4 == 0x00 && b5 == 0x01) return true
            // IPv4-mapped ::ffff:0:0/96
            val isV4Mapped = (0 until 10).all { b[it] == 0.toByte() } &&
                (b[10].toInt() and 0xFF) == 0xFF &&
                (b[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                return isPrivateOrReservedIpv4Octets(
                    b[12].toInt() and 0xFF,
                    b[13].toInt() and 0xFF,
                    b[14].toInt() and 0xFF,
                    b[15].toInt() and 0xFF,
                )
            }
            // IPv4-translated ::ffff:0:0:0/96 (RFC 2765 SIIT, non-globally-routable)
            val isV4Translated = (0 until 8).all { b[it] == 0.toByte() } &&
                (b[8].toInt() and 0xFF) == 0xFF &&
                (b[9].toInt() and 0xFF) == 0xFF &&
                b[10] == 0.toByte() &&
                b[11] == 0.toByte()
            if (isV4Translated) return true
            // IPv4-compatible ::/96 (deprecated)
            val isV4Compat = (0 until 12).all { b[it] == 0.toByte() }
            if (isV4Compat) return true
            // NAT64 well-known prefix 64:ff9b::/96 -> check embedded IPv4
            val isNat64 = b0 == 0x00 && b1 == 0x64 &&
                b2 == 0xFF &&
                b3 == 0x9B &&
                (4 until 12).all { b[it] == 0.toByte() }
            if (isNat64) {
                return isPrivateOrReservedIpv4Octets(
                    b[12].toInt() and 0xFF,
                    b[13].toInt() and 0xFF,
                    b[14].toInt() and 0xFF,
                    b[15].toInt() and 0xFF,
                )
            }
            return false
        }

        fun extractNormalizedHost(rawUrlOrHost: String): String? {
            val trimmed = rawUrlOrHost.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.contains("://")) {
                val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
                val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
                if (scheme != "http" && scheme != "https") return null
                val h = uri.host?.lowercase(Locale.ROOT)?.removeSurrounding("[", "]")?.trimEnd('.').orEmpty()
                return h.takeIf { it.isNotEmpty() }
            }
            if (trimmed.contains(':')) return null // reject unknown schemes without "://"
            val clean = trimmed.substringBefore('/').lowercase(Locale.ROOT).trimEnd('.')
            return clean.takeIf { it.isNotEmpty() && !it.any { ch -> ch.isWhitespace() } }
        }

        /**
         * Derives and seals an immutable [TaskCapabilityEnvelope] strictly from the user's original
         * prompt + explicit UI selections before any untrusted content is fetched.
         */
        fun sealFromUserPrompt(
            userPrompt: String,
            explicitDomains: Set<String> = emptySet(),
            explicitMcpHandles: Set<String> = emptySet(),
            maxRiskTier: TaskRiskTier = TaskRiskTier.READ_ONLY,
            allowSubdomains: Boolean = true,
            nowMs: Long = System.currentTimeMillis(),
        ): TaskCapabilityEnvelope {
            val domains = linkedSetOf<String>()
            for (d in explicitDomains) {
                extractNormalizedHost(d)?.let { domains += it }
            }
            for (m in URL_RE.findAll(userPrompt)) {
                extractNormalizedHost(m.value)?.let { domains += it }
            }

            val handles = linkedSetOf<String>()
            for (h in explicitMcpHandles) {
                handles += McpServerStore.normalizeHandle(h)
            }
            for (m in HANDLE_RE.findAll(userPrompt)) {
                handles += McpServerStore.normalizeHandle(m.groupValues[1])
            }

            val digest = MessageDigest.getInstance("SHA-256")
                .digest(userPrompt.toByteArray(Charsets.UTF_8))
                .joinToString("") { String.format("%02x", it.toInt() and 0xFF) }

            return TaskCapabilityEnvelope(
                allowedDomains = domains.toSet(),
                allowedMcpHandles = handles.toSet(),
                maxRiskTier = maxRiskTier,
                allowSubdomains = allowSubdomains,
                lockedFromPromptSha256 = digest,
                sealedAtMs = nowMs,
            )
        }

        fun fromJson(obj: JSONObject?): TaskCapabilityEnvelope {
            if (obj == null) return TaskCapabilityEnvelope()
            val domains = linkedSetOf<String>()
            val dArr = obj.optJSONArray("allowed_domains")
            if (dArr != null) {
                for (i in 0 until dArr.length()) {
                    val v = dArr.optString(i, "").trim().lowercase(Locale.ROOT)
                    if (v.isNotEmpty()) domains += v
                }
            }
            val handles = linkedSetOf<String>()
            val hArr = obj.optJSONArray("allowed_mcp_handles")
            if (hArr != null) {
                for (i in 0 until hArr.length()) {
                    val v = hArr.optString(i, "").trim()
                    if (v.isNotEmpty()) handles += McpServerStore.normalizeHandle(v)
                }
            }
            return TaskCapabilityEnvelope(
                allowedDomains = domains,
                allowedMcpHandles = handles,
                maxRiskTier = TaskRiskTier.fromWire(obj.optString("max_risk_tier", TaskRiskTier.READ_ONLY.wire)),
                allowSubdomains = obj.optBoolean("allow_subdomains", true),
                lockedFromPromptSha256 = obj.optString("locked_from_prompt_sha256", ""),
                sealedAtMs = obj.optLong("sealed_at_ms", 0L),
            )
        }
    }
}

/**
 * Compact bounded ledger caps (`BRIEF=240`, `EVIDENCE=2000`, `TAIL=3`) preventing raw screenshots
 * or full web DOM trees from bloating Qwen4's context window or SQLite WAL rows.
 */
object AgentBoundedLedger {
    const val BRIEF_MAX_CHARS: Int = 240
    const val EVIDENCE_MAX_CHARS: Int = 2_000
    const val TAIL_MAX_STEPS: Int = 3

    fun compactBrief(raw: String): String = capString(raw.replace(Regex("\\s+"), " ").trim(), BRIEF_MAX_CHARS)

    fun compactEvidence(raw: String): String = capString(raw.trim(), EVIDENCE_MAX_CHARS)

    fun tailSteps(steps: List<AgentStepRecord>): List<AgentStepRecord> =
        steps.sortedBy { it.seq }.takeLast(TAIL_MAX_STEPS)

    fun buildBoundedContextSummary(task: AgentTaskRecord, steps: List<AgentStepRecord>): String = buildString {
        appendLine("Task ${task.id} [${task.lane.wire} · ${task.status.wire}]: ${compactBrief(task.brief.ifBlank { task.title })}")
        if (task.evidence.isNotBlank()) {
            appendLine("Evidence: ${compactEvidence(task.evidence)}")
        }
        val tail = tailSteps(steps)
        if (tail.isNotEmpty()) {
            appendLine("Recent steps (${tail.size}/${steps.size}):")
            for (s in tail) {
                appendLine("- #${s.seq} [${s.status.wire}] ${s.label}: ${capString(s.detail, 180)}")
            }
        }
        if (!task.uncertainCallId.isNullOrBlank()) {
            appendLine("RECONCILE_REQUIRED: uncertain_call_id=${task.uncertainCallId} (do NOT blindly replay)")
        }
    }.trim()

    private fun capString(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val suffix = "…"
        return text.take((maxChars - suffix.length).coerceAtLeast(0)) + suffix
    }
}

@Immutable
data class AgentTaskRecord(
    val id: String,
    val title: String,
    val lane: AgentLane,
    val priority: AgentPriority = AgentPriority.P2_BACKGROUND,
    val status: AgentTaskStatus = AgentTaskStatus.QUEUED,
    val envelope: TaskCapabilityEnvelope = TaskCapabilityEnvelope(),
    val brief: String = "",
    val evidence: String = "",
    val uncertainCallId: String? = null,
    val isForegroundUserTask: Boolean = false,
    val startedAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = startedAtMs,
    val finishedAtMs: Long = 0L,
    val errorMessage: String = "",
    val resumeReason: String = "",
    val checkpointJson: String = "",
)

@Immutable
data class AgentStepRecord(
    val id: String,
    val taskId: String,
    val seq: Int,
    val label: String,
    val lane: AgentLane,
    val status: AgentStepStatus = AgentStepStatus.PENDING,
    val detail: String = "",
    val startedAtMs: Long = System.currentTimeMillis(),
    val finishedAtMs: Long = 0L,
)

@Immutable
data class AgentRequestRecord(
    val id: String,
    val taskId: String,
    val stepId: String,
    val callId: String,
    val target: String,
    val actionKind: String,
    val sideEffecting: Boolean,
    val status: AgentRequestStatus = AgentRequestStatus.PENDING,
    val redactedPayloadJson: String = "{}",
    val createdAtMs: Long = System.currentTimeMillis(),
    val resolvedAtMs: Long = 0L,
)

@Immutable
data class AgentEventRecord(
    val id: Long = 0L,
    val taskId: String,
    val eventType: String,
    val lane: AgentLane,
    val detail: String,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * Play-safe WebView CUA interaction mode:
 * - [AUTONOMOUS_APPROVED]: executes sandboxed WebView actions strictly after explicit user approval.
 * - [TEACH_GUIDE_ONLY]: "point without controlling" — highlights and explains step-by-step UI
 *   actions for the user to tap themselves without executing autonomous clicks, typing, or submits.
 */
enum class CuaExecutionMode(val wire: String) {
    AUTONOMOUS_APPROVED("autonomous_approved"),
    TEACH_GUIDE_ONLY("teach_guide_only"),
}

@Immutable
data class CuaTeachGuideStep(
    val taskId: String,
    val tabId: String,
    val url: String,
    val stepNumber: Int,
    val elementMarkId: Int,
    val targetLabel: String,
    val normBoxSummary: String = "",
    val instructionEn: String,
    val instructionAr: String,
    val highlightJs: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
)

@Immutable
data class PendingWebActionApproval(
    val approvalId: String,
    val taskId: String,
    val tabId: String,
    val url: String,
    val actionKind: String,
    val targetLabel: String,
    val detail: String,
    val normBoxLabel: String = "",
)

@Immutable
data class AgentTaskUiCard(
    val task: AgentTaskRecord,
    val currentStepLabel: String,
    val steps: List<AgentStepRecord>,
    val elapsedMs: Long,
)

@Immutable
data class MultiAgentUiSnapshot(
    val cards: List<AgentTaskUiCard> = emptyList(),
    val screenLockedPaused: Boolean = false,
    val pendingWebApproval: PendingWebActionApproval? = null,
    val lowBatteryBannerEn: String = "",
    val lowBatteryBannerAr: String = "",
    val batteryCriticalPaused: Boolean = false,
    val cuaExecutionMode: CuaExecutionMode = CuaExecutionMode.AUTONOMOUS_APPROVED,
    val activeTeachGuideStep: CuaTeachGuideStep? = null,
) {
    val activeCount: Int
        get() = cards.count { it.task.status.isActiveOrPaused }

    val pausedResumableCount: Int
        get() = cards.count { it.task.status == AgentTaskStatus.PAUSED_RESUMABLE }

    val hasAnyVisibleWork: Boolean
        get() = cards.any { it.task.status.isActiveOrPaused } ||
            pendingWebApproval != null ||
            activeTeachGuideStep != null ||
            lowBatteryBannerEn.isNotBlank()
}
