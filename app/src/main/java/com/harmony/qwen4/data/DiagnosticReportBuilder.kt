// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import com.harmony.qwen4.engine.AdpfWorkDurationController
import com.harmony.qwen4.engine.BatteryPowerSample
import com.harmony.qwen4.engine.BatteryPowerTelemetry
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.EngineCapabilities
import com.harmony.qwen4.engine.EngineLkgSessionHook
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FastRpcRttTracker
import com.harmony.qwen4.engine.HistoricalEngineExit
import com.harmony.qwen4.engine.SerenoThermalPacingController
import com.harmony.qwen4.engine.SystemHealthHeadroomMonitor
import com.harmony.qwen4.engine.ThermalTelemetryCache
import java.util.Locale

/**
 * Immutable zero-PII cold-start stage timeline computed from monotonic `Process.getStartElapsedRealtime()`.
 */
data class StartupStageTimelineSnapshot(
    val processStartElapsedMs: Long = 0L,
    val activityCreateElapsedMs: Long = 0L,
    val uiContentSetElapsedMs: Long = 0L,
    val firstResumeElapsedMs: Long = 0L,
    val engineReadyElapsedMs: Long = 0L,
    val modelReadyElapsedMs: Long = 0L,
) {
    val appCreateMs: Long?
        get() = deltaOrNull(processStartElapsedMs, activityCreateElapsedMs)

    val uiContentSetMs: Long?
        get() = deltaOrNull(processStartElapsedMs, uiContentSetElapsedMs)

    val firstResumeMs: Long?
        get() = deltaOrNull(processStartElapsedMs, firstResumeElapsedMs)

    val engineReadyMs: Long?
        get() = deltaOrNull(processStartElapsedMs, engineReadyElapsedMs)

    val modelReadyMs: Long?
        get() = deltaOrNull(processStartElapsedMs, modelReadyElapsedMs)

    fun formatSummaryLine(): String {
        fun fmt(value: Long?): String = if (value != null) "${value}ms" else "n/a"
        return "app_create=${fmt(appCreateMs)} | ui_set=${fmt(uiContentSetMs)} | " +
            "first_resume=${fmt(firstResumeMs)} | engine_ready=${fmt(engineReadyMs)} | " +
            "model_ready=${fmt(modelReadyMs)}"
    }

    companion object {
        private fun deltaOrNull(startMs: Long, stageMs: Long): Long? {
            if (startMs <= 0L || stageMs <= 0L || stageMs < startMs) return null
            return stageMs - startMs
        }
    }
}

/**
 * Thread-safe process-wide startup stage recorder fed by `MainActivity` via
 * `Process.getStartElapsedRealtime()` and `SystemClock.elapsedRealtime()`.
 */
object StartupStageTimeline {
    private val lock = Any()
    private var current = StartupStageTimelineSnapshot()

    fun markActivityCreated(
        processStartElapsedMs: Long = safeProcessStartElapsedMs(),
        nowElapsedMs: Long = safeElapsedRealtimeMs(),
    ): StartupStageTimelineSnapshot = synchronized(lock) {
        if (current.activityCreateElapsedMs == 0L) {
            current = current.copy(
                processStartElapsedMs = processStartElapsedMs.coerceAtLeast(0L),
                activityCreateElapsedMs = nowElapsedMs.coerceAtLeast(0L),
            )
        }
        current
    }

    fun markUiContentSet(
        nowElapsedMs: Long = safeElapsedRealtimeMs(),
    ): StartupStageTimelineSnapshot = synchronized(lock) {
        if (current.uiContentSetElapsedMs == 0L) {
            current = current.copy(uiContentSetElapsedMs = nowElapsedMs.coerceAtLeast(0L))
        }
        current
    }

    fun markFirstResumed(
        nowElapsedMs: Long = safeElapsedRealtimeMs(),
    ): StartupStageTimelineSnapshot? = synchronized(lock) {
        if (current.firstResumeElapsedMs != 0L) return null
        current = current.copy(firstResumeElapsedMs = nowElapsedMs.coerceAtLeast(0L))
        current
    }

    fun markEngineReady(
        nowElapsedMs: Long = safeElapsedRealtimeMs(),
    ): StartupStageTimelineSnapshot = synchronized(lock) {
        if (current.engineReadyElapsedMs == 0L) {
            current = current.copy(engineReadyElapsedMs = nowElapsedMs.coerceAtLeast(0L))
        }
        current
    }

    fun markModelReady(
        nowElapsedMs: Long = safeElapsedRealtimeMs(),
    ): StartupStageTimelineSnapshot = synchronized(lock) {
        if (current.modelReadyElapsedMs == 0L) {
            current = current.copy(modelReadyElapsedMs = nowElapsedMs.coerceAtLeast(0L))
        }
        current
    }

    fun snapshot(): StartupStageTimelineSnapshot = synchronized(lock) { current }

    fun resetForTest() = synchronized(lock) {
        current = StartupStageTimelineSnapshot()
    }

    private fun safeProcessStartElapsedMs(): Long =
        runCatching { Process.getStartElapsedRealtime() }.getOrDefault(0L)

    private fun safeElapsedRealtimeMs(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
}

/**
 * Strictly non-PII diagnostic state of a single Android notification channel.
 */
data class NotificationChannelDiagnostic(
    val channelId: String,
    val importance: Int,
    val blocked: Boolean = importance == NotificationManager.IMPORTANCE_NONE,
)

/**
 * Strictly non-PII Android OS policy, network-block, notification-channel, thermal-hysteresis,
 * and startup-timeline snapshot appended to [DiagnosticReportBuilder.buildRedactedReport].
 */
data class OsPolicyDiagnosticsSnapshot(
    val ignoringBatteryOptimizations: Boolean? = null,
    val dataSaverStatus: String = "UNKNOWN",
    val uidNetworkBlocked: Boolean = false,
    val uidNetworkBlockTransitions: Int = 0,
    val notificationsEnabled: Boolean? = null,
    val notificationChannels: List<NotificationChannelDiagnostic> = emptyList(),
    val thermalRawStatus: Int? = null,
    val thermalEffectiveStatus: Int? = null,
    val thermalCoolingHoldActive: Boolean = false,
    val thermalCoolingHoldRemainingMs: Long = 0L,
    val startupTimeline: StartupStageTimelineSnapshot? = null,
    val cpuHeadroomPct: Float? = null,
    val gpuHeadroomPct: Float? = null,
    val adpfActive: Boolean = false,
    val adpfPreferPowerEfficiency: Boolean = false,
    val adpfTrackedThreads: Int = 0,
    val adpfExcludedFastRpcWaitThreads: Int = 0,
    val fastRpcEwmaRttMs: Double = 0.0,
    val fastRpcBaselineRttMs: Double = 0.0,
    val fastRpcP95RttMs: Double = 0.0,
    val npuThermalBlindSpotActive: Boolean = false,
    val serenoPacingTier: String = "",
    val batteryPowerMw: Double? = null,
    val batteryVoltageMv: Int? = null,
    val batteryCurrentUa: Long? = null,
    val batteryIsCharging: Boolean? = null,
    val batteryEnergyJoulesPerToken: Double? = null,
    val mainProcessCrashCount: Int = 0,
)

/**
 * Privacy-hardened `<= 160 KB` diagnostic report builder (zero user prompts/answers, UTF-16
 * surrogate-safe truncation, deterministic redaction of API keys/tokens, file paths,
 * `content://`/`file://` URIs, and non-loopback IPv4 addresses).
 */
object DiagnosticReportBuilder {

    const val MAX_REPORT_BYTES: Int = 160 * 1024 // 160 KiB hard ceiling
    private const val TRUNCATION_NOTICE = "\n...[truncated at 160 KB safety limit]"

    private val PEM_PRIVATE_KEY_RE = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
    )
    private val JSON_QUOTED_SECRET_RE = Regex(
        """(?i)("(?:\s*(?:authorization|x-api-key|api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|client[_-]?secret|secret|password|passwd|pwd|token|cookie)\s*)"\s*:\s*")([^"\\]{4,})(")""",
    )
    private val AUTH_HEADER_RE = Regex(
        """(?i)\b(authorization\s*[:=]\s*bearer\s+|bearer\s+|x-api-key\s*[:=]\s*|api[_-]?key\s*[:=]\s*|access[_-]?token\s*[:=]\s*|refresh[_-]?token\s*[:=]\s*|password\s*[:=]\s*|secret\s*[:=]\s*)([A-Za-z0-9._~+/=-]{6,})""",
    )
    private val URL_BASIC_AUTH_RE = Regex(
        """(?i)(https?://|wss?://)([^/\s:@]{1,64}):([^/\s@]{1,128})@""",
    )
    private val URL_QUERY_SECRET_RE = Regex(
        """(?i)([?&](?:token|api[_-]?key|key|access[_-]?token|refresh[_-]?token|secret|password|auth)=)([^&\s"'<>)\]]+)""",
    )
    private val JWT_TOKEN_RE = Regex(
        """\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""",
    )
    private val KNOWN_SECRET_TOKEN_RE = Regex(
        """\b(?:hrm_[A-Za-z0-9_-]{12,}|hmcp_[A-Za-z0-9_-]{12,}|sk-proj-[A-Za-z0-9_-]{12,}|sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{16,}|gho_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{20,}|hf_[A-Za-z0-9]{16,}|tvly-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,}|AKIA[0-9A-Z]{16}|xox[baprs]-[0-9A-Za-z-]{12,})\b""",
    )
    private val URI_RE = Regex("""(?i)\b(?:content|file)://[^\s"'<>)\]]+""")
    private val UNIX_PATH_RE = Regex(
        """(?<![A-Za-z0-9_])/(?:data|storage|sdcard|mnt|Users|home|private|var|tmp)/[^\s"'<>)\],;]+""",
    )
    private val WIN_PATH_RE = Regex("""(?i)\b[A-Z]:\\[^\s"'<>)\],;]+""")
    private val MAC_ADDR_RE = Regex("""(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b""")
    private val IPV4_RE = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")
    private val IPV6_CANDIDATE_RE = Regex(
        """(?<![0-9A-Fa-f:])(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4}(?:\.\d{1,3}){0,3}(?:%[A-Za-z0-9._-]+)?(?![0-9A-Fa-f:])""",
    )

    /**
     * Pure-Kotlin RFC 4291 numeric IPv6 literal parser (`#206`): NEVER triggers `getaddrinfo` /
     * DNS lookups (zero network traffic, zero `NetworkOnMainThreadException` on Main thread).
     * Returns the 16-byte IPv6 address or `null` if [raw] is not a strict numeric IPv6 literal.
     */
    internal fun parseNumericIpv6Bytes(raw: String): ByteArray? {
        val s = raw.substringBefore('%').trim()
        if (s.length < 2 || ':' !in s) return null
        if (s.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' && it != ':' && it != '.' }) {
            return null
        }
        val doubleColonIdx = s.indexOf("::")
        val hasCompression = doubleColonIdx >= 0
        if (hasCompression && s.indexOf("::", doubleColonIdx + 2) >= 0) {
            return null
        }

        val leftPart: String
        val rightPart: String
        if (hasCompression) {
            leftPart = s.substring(0, doubleColonIdx)
            rightPart = s.substring(doubleColonIdx + 2)
        } else {
            leftPart = s
            rightPart = ""
        }

        if (leftPart.startsWith(":") || leftPart.endsWith(":") || rightPart.startsWith(":") || rightPart.endsWith(":")) {
            return null
        }

        val leftTokens = if (leftPart.isEmpty()) emptyList() else leftPart.split(':')
        val rightTokens = if (rightPart.isEmpty()) emptyList() else rightPart.split(':')

        val leftHextets = mutableListOf<Int>()
        val rightHextets = mutableListOf<Int>()

        fun parseHextet(tok: String): Int? {
            if (tok.isEmpty() || tok.length > 4) return null
            var acc = 0
            for (ch in tok) {
                val d = Character.digit(ch, 16)
                if (d < 0) return null
                acc = (acc shl 4) or d
            }
            return acc
        }

        fun parseIpv4Tail(tok: String): Pair<Int, Int>? {
            val parts = tok.split('.')
            if (parts.size != 4) return null
            val octets = IntArray(4)
            for (i in 0..3) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
                if (p.length > 1 && p[0] == '0') return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                octets[i] = v
            }
            val hi = (octets[0] shl 8) or octets[1]
            val lo = (octets[2] shl 8) or octets[3]
            return hi to lo
        }

        // IPv4-embedded dotted quad is only valid in the final token of the entire literal
        for ((idx, tok) in leftTokens.withIndex()) {
            if ('.' in tok) {
                if (hasCompression || idx != leftTokens.lastIndex) return null
                val (hi, lo) = parseIpv4Tail(tok) ?: return null
                leftHextets += hi
                leftHextets += lo
            } else {
                val v = parseHextet(tok) ?: return null
                leftHextets += v
            }
        }
        for ((idx, tok) in rightTokens.withIndex()) {
            if ('.' in tok) {
                if (idx != rightTokens.lastIndex) return null
                val (hi, lo) = parseIpv4Tail(tok) ?: return null
                rightHextets += hi
                rightHextets += lo
            } else {
                val v = parseHextet(tok) ?: return null
                rightHextets += v
            }
        }

        val totalExplicit = leftHextets.size + rightHextets.size
        val zerosToInsert = if (hasCompression) {
            if (totalExplicit >= 8) return null
            8 - totalExplicit
        } else {
            if (totalExplicit != 8) return null
            0
        }

        val bytes = ByteArray(16)
        var pos = 0
        for (h in leftHextets) {
            bytes[pos++] = ((h ushr 8) and 0xFF).toByte()
            bytes[pos++] = (h and 0xFF).toByte()
        }
        pos += zerosToInsert * 2
        for (h in rightHextets) {
            bytes[pos++] = ((h ushr 8) and 0xFF).toByte()
            bytes[pos++] = (h and 0xFF).toByte()
        }
        return bytes
    }

    internal fun isLoopbackOrAnyLocalIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        for (i in 0 until 15) {
            if (bytes[i].toInt() != 0) return false
        }
        val last = bytes[15].toInt() and 0xFF
        return last == 0 || last == 1
    }

    /**
     * Redacts API keys/tokens (including JSON-quoted fields, URL Basic Auth, query secrets, JWTs,
     * PEM keys), `content://`/`file://` URIs, filesystem paths, MAC addresses, and non-loopback
     * IPv4/IPv6 addresses while preserving loopback `127.0.0.1`, `0.0.0.0`, and `::1`.
     */
    fun redactSensitiveText(raw: String): String {
        if (raw.isEmpty()) return ""
        var out = PEM_PRIVATE_KEY_RE.replace(raw, "[REDACTED_PRIVATE_KEY]")
        out = JSON_QUOTED_SECRET_RE.replace(out) { m -> "${m.groupValues[1]}[REDACTED_TOKEN]${m.groupValues[3]}" }
        out = URL_BASIC_AUTH_RE.replace(out) { m -> "${m.groupValues[1]}[REDACTED_CRED]@" }
        out = URL_QUERY_SECRET_RE.replace(out) { m -> "${m.groupValues[1]}[REDACTED_TOKEN]" }
        out = AUTH_HEADER_RE.replace(out) { m -> "${m.groupValues[1]}[REDACTED_TOKEN]" }
        out = JWT_TOKEN_RE.replace(out, "[REDACTED_TOKEN]")
        out = KNOWN_SECRET_TOKEN_RE.replace(out, "[REDACTED_TOKEN]")
        out = URI_RE.replace(out, "[REDACTED_URI]")
        out = UNIX_PATH_RE.replace(out, "[REDACTED_PATH]")
        out = WIN_PATH_RE.replace(out, "[REDACTED_PATH]")
        out = MAC_ADDR_RE.replace(out, "[REDACTED_MAC]")
        out = IPV6_CANDIDATE_RE.replace(out) { m ->
            val candidate = m.value
            val withoutZone = candidate.substringBefore('%')
            val lower = withoutZone.lowercase(Locale.ROOT)
            // Keep loopback ::1 and unspecified ::; skip plain HH:MM:SS timestamps (3 colon-separated 2-digit groups)
            if (lower == "::1" || lower == "::") {
                candidate
            } else if (Regex("^\\d{1,2}:\\d{2}:\\d{2}$").matches(withoutZone)) {
                candidate
            } else if (withoutZone.count { it == ':' } < 2 || withoutZone.all { it == ':' }) {
                candidate
            } else {
                val parsed = parseNumericIpv6Bytes(withoutZone)
                if (parsed != null && !isLoopbackOrAnyLocalIpv6(parsed)) {
                    "[REDACTED_IP]"
                } else {
                    candidate
                }
            }
        }
        out = IPV4_RE.replace(out) { m ->
            val a = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val b = m.groupValues[2].toIntOrNull() ?: return@replace m.value
            val c = m.groupValues[3].toIntOrNull() ?: return@replace m.value
            val d = m.groupValues[4].toIntOrNull() ?: return@replace m.value
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) {
                m.value
            } else if ((a == 127 && b == 0 && c == 0 && d == 1) || (a == 0 && b == 0 && c == 0 && d == 0)) {
                m.value
            } else {
                "[REDACTED_IP]"
            }
        }
        return out
    }

    /**
     * Truncates [text] so its UTF-8 byte length is strictly `<= maxBytes` without EVER splitting
     * a UTF-16 surrogate pair (`Character.isHighSurrogate`) or multi-byte UTF-8 code point.
     */
    fun truncateUtf16SurrogateSafe(text: String, maxBytes: Int = MAX_REPORT_BYTES): String {
        val safeMax = maxBytes.coerceAtLeast(64)
        val rawBytes = text.toByteArray(Charsets.UTF_8)
        if (rawBytes.size <= safeMax) return text

        val noticeBytes = TRUNCATION_NOTICE.toByteArray(Charsets.UTF_8)
        val budget = (safeMax - noticeBytes.size).coerceAtLeast(0)
        val sb = StringBuilder()
        var usedBytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val cpUtf8Len = utf8LengthForCodePoint(cp)
            if (usedBytes + cpUtf8Len > budget) break
            sb.appendCodePoint(cp)
            usedBytes += cpUtf8Len
            i += charCount
        }
        sb.append(TRUNCATION_NOTICE)
        return sb.toString()
    }

    private fun utf8LengthForCodePoint(cp: Int): Int = when {
        cp <= 0x7F -> 1
        cp <= 0x7FF -> 2
        cp <= 0xFFFF -> 3
        else -> 4
    }

    private val CHANNEL_ID_SANITIZE_RE = Regex("""[^A-Za-z0-9._-]""")

    /**
     * Collects live, strictly non-PII OS policy telemetry (Doze whitelist, Data Saver,
     * `onBlockedStatusChanged` OEM firewall state, notification channel statuses, thermal cooling
     * hysteresis, and startup stage timeline) with zero additional permissions.
     */
    fun collectOsPolicyDiagnostics(context: Context): OsPolicyDiagnosticsSnapshot {
        val appCtx = context.applicationContext
        val pm = runCatching { appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
        val dozeWhitelisted = runCatching { pm?.isIgnoringBatteryOptimizations(appCtx.packageName) }.getOrNull()
        val dataSaver = NetworkMonitor.formatRestrictBackgroundStatus(
            NetworkMonitor.readRestrictBackgroundStatus(appCtx),
        )
        val blockState = NetworkMonitor.currentBlockState()
        val notifEnabled = runCatching {
            NotificationManagerCompat.from(appCtx).areNotificationsEnabled()
        }.getOrNull()
        val nm = runCatching {
            appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        }.getOrNull()
        val channels = runCatching {
            nm?.notificationChannels.orEmpty().map { ch ->
                NotificationChannelDiagnostic(
                    channelId = sanitizeChannelId(ch.id),
                    importance = ch.importance,
                    blocked = ch.importance == NotificationManager.IMPORTANCE_NONE,
                )
            }.sortedBy { it.channelId }
        }.getOrDefault(emptyList())
        val hyst = ThermalTelemetryCache.shared.currentHysteresisSnapshot()
        val timeline = StartupStageTimeline.snapshot()
        val adpfSnap = AdpfWorkDurationController.shared.snapshot()
        val computeHr = SystemHealthHeadroomMonitor.shared.readFromAndroid(
            context = appCtx,
            activeWorkerTids = adpfSnap.trackedThreadIds.toIntArray(),
            excludedFastRpcWaitTids = adpfSnap.excludedFastRpcWaitThreadIds.toSet(),
        )
        val fastRpcSnap = FastRpcRttTracker.shared.snapshot()
        val serenoDec = SerenoThermalPacingController.shared.currentDecision()
        val powerSample = BatteryPowerTelemetry.shared.readFromAndroid(appCtx)
        val mainProcessCrashCount = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val exits = am?.getHistoricalProcessExitReasons(appCtx.packageName, 0, 16)
                    .orEmpty()
                    .map { info ->
                        HistoricalEngineExit(
                            processName = info.processName.orEmpty(),
                            reason = info.reason,
                            timestampMs = info.timestamp,
                        )
                    }
                EngineLkgSessionHook.evaluateMainProcessCrashes(
                    exits = exits,
                    mainPackageName = appCtx.packageName,
                    lastHandledCrashTsMs = 0L,
                ).crashCount
            } else {
                0
            }
        }.getOrDefault(0)

        return OsPolicyDiagnosticsSnapshot(
            ignoringBatteryOptimizations = dozeWhitelisted,
            dataSaverStatus = dataSaver,
            uidNetworkBlocked = blockState.blocked,
            uidNetworkBlockTransitions = blockState.blockTransitionCount,
            notificationsEnabled = notifEnabled,
            notificationChannels = channels,
            thermalRawStatus = hyst.rawStatus,
            thermalEffectiveStatus = hyst.effectiveStatus,
            thermalCoolingHoldActive = hyst.coolingHoldActive,
            thermalCoolingHoldRemainingMs = hyst.coolingHoldRemainingMs,
            startupTimeline = timeline,
            cpuHeadroomPct = computeHr.cpuHeadroomPct,
            gpuHeadroomPct = computeHr.gpuHeadroomPct,
            adpfActive = adpfSnap.active,
            adpfPreferPowerEfficiency = adpfSnap.preferPowerEfficiency,
            adpfTrackedThreads = adpfSnap.trackedThreadIds.size,
            adpfExcludedFastRpcWaitThreads = adpfSnap.excludedFastRpcWaitThreadIds.size,
            fastRpcEwmaRttMs = fastRpcSnap.ewmaRttMs,
            fastRpcBaselineRttMs = fastRpcSnap.baselineRttMs,
            fastRpcP95RttMs = fastRpcSnap.p95RttMs,
            npuThermalBlindSpotActive = fastRpcSnap.npuThermalBlindSpotDetected,
            serenoPacingTier = serenoDec.tier.wire,
            batteryPowerMw = powerSample.powerMw,
            batteryVoltageMv = powerSample.voltageMv,
            batteryCurrentUa = powerSample.currentUa,
            batteryIsCharging = powerSample.isCharging,
            mainProcessCrashCount = mainProcessCrashCount,
        )
    }

    fun formatOsPolicySection(policy: OsPolicyDiagnosticsSnapshot): String = buildString {
        val dozeLabel = policy.ignoringBatteryOptimizations?.toString() ?: "unknown"
        val dataSaverClean = policy.dataSaverStatus.trim().ifEmpty { "UNKNOWN" }
        val notifLabel = policy.notificationsEnabled?.toString() ?: "unknown"
        appendLine(
            "OS Policy: doze_whitelist=$dozeLabel | data_saver=$dataSaverClean | " +
                "oem_fw_uid_blocked=${policy.uidNetworkBlocked} (transitions=${policy.uidNetworkBlockTransitions.coerceAtLeast(0)}) | " +
                "notifications_enabled=$notifLabel",
        )
        if (policy.notificationChannels.isNotEmpty()) {
            val chSummary = policy.notificationChannels.joinToString(", ") { ch ->
                val safeId = sanitizeChannelId(ch.channelId)
                val stateTag = if (ch.blocked) "blocked" else "ok"
                "$safeId:imp=${ch.importance}($stateTag)"
            }
            appendLine("Notification Channels: $chSummary")
        }
        if (policy.thermalRawStatus != null || policy.thermalEffectiveStatus != null) {
            val rawLabel = policy.thermalRawStatus?.let(::formatThermalStatusName) ?: "UNKNOWN"
            val effLabel = policy.thermalEffectiveStatus?.let(::formatThermalStatusName) ?: "UNKNOWN"
            appendLine(
                "Thermal Hysteresis: raw=$rawLabel | effective=$effLabel | " +
                    "cooling_hold=${policy.thermalCoolingHoldActive} | " +
                    "hold_remaining_ms=${policy.thermalCoolingHoldRemainingMs.coerceAtLeast(0L)}",
            )
        }
        if (policy.cpuHeadroomPct != null ||
            policy.gpuHeadroomPct != null ||
            policy.adpfActive ||
            policy.fastRpcEwmaRttMs > 0.0 ||
            policy.serenoPacingTier.isNotBlank()
        ) {
            val cpuStr = policy.cpuHeadroomPct?.let { String.format(Locale.US, "%.1f%%", it) } ?: "n/a"
            val gpuStr = policy.gpuHeadroomPct?.let { String.format(Locale.US, "%.1f%%", it) } ?: "n/a"
            val rttStr = if (policy.fastRpcEwmaRttMs > 0.0) {
                String.format(
                    Locale.US,
                    "ewma=%.2fms base=%.2fms p95=%.2fms",
                    policy.fastRpcEwmaRttMs,
                    policy.fastRpcBaselineRttMs,
                    policy.fastRpcP95RttMs,
                )
            } else {
                "n/a"
            }
            val tierStr = policy.serenoPacingTier.ifBlank { "nominal" }
            appendLine(
                "ADPF / Headroom: cpu=$cpuStr | gpu=$gpuStr | adpf_active=${policy.adpfActive} | " +
                    "power_eff=${policy.adpfPreferPowerEfficiency} | tids=${policy.adpfTrackedThreads} " +
                    "(excluded_fastrpc=${policy.adpfExcludedFastRpcWaitThreads})",
            )
            appendLine(
                "SERENO / FastRPC: tier=$tierStr | fastrpc_rtt=$rttStr | npu_blindspot=${policy.npuThermalBlindSpotActive}",
            )
        }
        if (policy.batteryPowerMw != null && policy.batteryPowerMw.isFinite() && policy.batteryPowerMw > 0.0) {
            val sample = BatteryPowerSample(
                powerMw = policy.batteryPowerMw,
                voltageMv = policy.batteryVoltageMv,
                currentUa = policy.batteryCurrentUa,
                isCharging = policy.batteryIsCharging,
            )
            val baseSummary = sample.formatDiagnosticSummary()
            val energySuffix = policy.batteryEnergyJoulesPerToken
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.let { String.format(Locale.US, " | energy=%.3fJ/tok", it) }
                ?: ""
            appendLine("Power Telemetry: $baseSummary$energySuffix")
        }
        if (policy.mainProcessCrashCount > 0) {
            appendLine("Main Process Crashes (unhandled): ${policy.mainProcessCrashCount}")
        }
        if (policy.startupTimeline != null) {
            appendLine("Startup Timeline: ${policy.startupTimeline.formatSummaryLine()}")
        }
    }.trimEnd()

    private fun sanitizeChannelId(raw: String?): String =
        CHANNEL_ID_SANITIZE_RE.replace(raw.orEmpty().trim(), "_").take(48).ifEmpty { "unknown" }

    private fun formatThermalStatusName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }

    /**
     * Builds a complete, PII-free, redacted, `<= 160 KB` technical diagnostics snapshot.
     * Deliberately accepts ZERO chat prompts or assistant responses.
     */
    fun buildRedactedReport(
        appVersion: String,
        androidSdk: Int,
        supportedAbis: String,
        probe: DeviceProbe,
        telemetry: EngineTelemetry,
        memAvailMb: Long,
        installedCount: Int,
        modelsUsedMb: Long,
        storageFreeMb: Long,
        socTier: String = "UNSUPPORTED (cpu)",
        memTotalMb: Long = 0L,
        swapTotalMb: Long = 0L,
        fastRpcStage: String = "not_run",
        capabilities: EngineCapabilities? = null,
        contextMaxTokens: Int = HarmonyPreferences.DEFAULT_MAX_CONTEXT,
        extraLogLines: List<String> = emptyList(),
        maxBytes: Int = MAX_REPORT_BYTES,
        osPolicy: OsPolicyDiagnosticsSnapshot? = null,
    ): String {
        val raw = buildString {
            appendLine("=== Harmony: Chat with Qwen4 — Redacted Diagnostics (PII-Free) ===")
            appendLine("App: $appVersion | Android API: $androidSdk | ABIs: $supportedAbis")
            appendLine("SoC Tier: $socTier | PageSize: ${probe.pageSize} B | FastRPC libcdsprpc: ${probe.hasCdsprpc} ($fastRpcStage) | i8mm: ${probe.hasI8mm}")
            appendLine("Engine: running=${telemetry.running} attached_external=${telemetry.attachedExternal} backend=${telemetry.backend}")
            if (capabilities != null) {
                appendLine("Engine Target: ${capabilities.engineFamily}")
                appendLine("Model Source: ${capabilities.modelSourceStatus}")
                appendLine("Capabilities: FITQ=${capabilities.fitqKernelStatus} | DFlash2=${capabilities.dflash2Status} | Swift=${capabilities.swiftOverlayStatus} | Q4PC=${capabilities.q4pcRamLruStatus}")
            }
            appendLine("Model: ${telemetry.modelProfile.ifBlank { "none" }} | Vision: ${telemetry.visionLoaded} | Engram O_DIRECT: ${telemetry.engramOdirect}")
            appendLine("Memory: PhysicalMemTotal=${memTotalMb} MiB | MemAvail=${memAvailMb} MiB | SwapTotal=${swapTotalMb} MiB | VmRSS=${telemetry.vmRssMb.toInt()} MiB | DMA-BUF=${telemetry.dmaBufMb.toInt()} MiB")
            appendLine(
                String.format(
                    Locale.US,
                    "Perf: write=%.2f tok/s | read=%.2f tok/s | zero_miss=%.2f tok/s",
                    telemetry.lastWriteTps,
                    telemetry.lastReadTps,
                    telemetry.lastZeroMissTps,
                ),
            )
            if (telemetry.hasAdaptiveStats) {
                appendLine("Adaptive Spec: ${telemetry.formatAdaptiveDiagnostics()}")
            }
            if (telemetry.hasTreeStats) {
                appendLine("Spine Tree: ${telemetry.formatTreeDiagnostics()}")
            }
            appendLine("FlashAdapter-KV: ${telemetry.flashAdapterKv.formatRedactedReportLine(contextMaxTokens)}")
            appendLine("Fast-Path [q4:perf]: ${telemetry.q4Perf.formatRedactedReportLine()}")
            appendLine("Storage (F2FS no_backup): files=$installedCount | used=${modelsUsedMb} MiB | free=${storageFreeMb} MiB")
            if (osPolicy != null) {
                val enrichedPolicy = if (
                    osPolicy.batteryEnergyJoulesPerToken == null &&
                    osPolicy.batteryPowerMw != null &&
                    telemetry.lastWriteTps > 0.0
                ) {
                    osPolicy.copy(
                        batteryEnergyJoulesPerToken = BatteryPowerSample(powerMw = osPolicy.batteryPowerMw)
                            .joulesPerToken(telemetry.lastWriteTps),
                    )
                } else {
                    osPolicy
                }
                appendLine(formatOsPolicySection(enrichedPolicy))
            }
            if (extraLogLines.isNotEmpty()) {
                appendLine("--- Recent Engine Events (Redacted) ---")
                for (line in extraLogLines) {
                    appendLine(line)
                }
            }
        }
        val redacted = redactSensitiveText(raw)
        return truncateUtf16SurrogateSafe(redacted, maxBytes)
    }
}
