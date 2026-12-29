// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.os.PowerManager
import com.harmony.qwen4.engine.AceGspVerifier
import com.harmony.qwen4.engine.AdaptiveSpecCounters
import com.harmony.qwen4.engine.Android16RuntimeComplianceSnapshot
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.FlashAdapterKvTelemetry
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.KvAeadShredTelemetry
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.Q4PerfFastPathTelemetry
import com.harmony.qwen4.engine.SiliconSanityResult
import com.harmony.qwen4.engine.VoiceNpuStatus
import com.harmony.qwen4.engine.VoiceNpuStatusResolver
import java.util.Locale

/**
 * Strictly non-PII technical snapshot for 1-tap "Copy Diagnostics" inside Developer Options.
 *
 * Deliberately accepts ZERO chat text, ZERO user prompts, ZERO Wi-Fi SSIDs, ZERO IP addresses,
 * ZERO MAC addresses, and ZERO device serial numbers.
 */
data class DiagnosticsSnapshot(
    val appVersionName: String,
    val appVersionCode: Long,
    val flavorLabel: String,
    val androidApi: Int,
    val androidRelease: String,
    val buildId: String,
    val socModel: String,
    val hardware: String,
    val supportedAbis: List<String>,
    val socTierLabel: String,
    val totalRamMb: Long,
    val availRamMb: Long,
    val ramTier: DeviceRamTier,
    val thermalStatusCode: Int,
    val engineBuildId: String,
    val engineRunning: Boolean,
    val engineBackend: String,
    val siliconSanity: SiliconSanityResult? = null,
    val moeCacheMode: MoeCacheMode = MoeCacheMode.LOSSLESS,
    val aceColdMissSkipEnabled: Boolean = false,
    val aceGspVerified: Boolean = false,
    val aceGspReason: String = "missing",
    val voiceNpuStatus: VoiceNpuStatus = VoiceNpuStatus.AUTO_CPU_FALLBACK,
    val voiceAudioBackend: String = "",
    val contextMaxTokens: Int = HarmonyPreferences.DEFAULT_MAX_CONTEXT,
    val flashAdapterKv: FlashAdapterKvTelemetry = FlashAdapterKvTelemetry(),
    val adaptiveSpec: AdaptiveSpecCounters = AdaptiveSpecCounters(),
    val horizonKvRefreshMode: HorizonKvRefreshMode = HorizonKvRefreshMode.DEFAULT,
    val kvAeadTelemetry: KvAeadShredTelemetry = KvAeadShredTelemetry(),
    val q4Perf: Q4PerfFastPathTelemetry = Q4PerfFastPathTelemetry(),
    val runtimeCompliance: Android16RuntimeComplianceSnapshot? = null,
    val extraNotes: List<String> = emptyList(),
)

/**
 * Builds a concise, copy-ready Markdown diagnostics block for bug reports & silicon triage while
 * enforcing zero PII leakage (no chat text, no prompts, no Wi-Fi SSIDs, no IPs, no MACs, no
 * serial numbers, no emails, no filesystem paths, and no secret tokens).
 */
object DiagnosticsReportBuilder {

    const val MAX_REPORT_BYTES: Int = 32 * 1024 // 32 KiB concise ceiling

    private val ANY_IPV4_RE = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")
    private val ANY_IPV6_RE = Regex(
        """(?<![0-9A-Fa-f:])(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4}(?:\.\d{1,3}){0,3}(?:%[A-Za-z0-9._-]+)?(?![0-9A-Fa-f:])""",
    )
    private val MAC_ADDR_RE = Regex("""(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b""")
    private val WIFI_SSID_RE = Regex(
        """(?i)\b(?:wifi[_-]?ssid|bssid|ssid)\s*[:=]\s*(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;|]+)""",
    )
    private val SERIAL_ID_RE = Regex(
        """(?i)\b(?:ro\.serialno|serial(?:[_-]?no|[_-]?number)?|imei|meid|android[_-]?id)\s*[:=]\s*(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;|]+)""",
    )
    private val EMAIL_RE = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")

    fun formatRamTierLabel(tier: DeviceRamTier): String = when (tier) {
        DeviceRamTier.SUB_8GB -> "<8GB"
        DeviceRamTier.TIER_8GB -> "8GB"
        DeviceRamTier.TIER_12GB -> "12GB"
        DeviceRamTier.TIER_16GB_PLUS -> "16GB+"
    }

    fun formatThermalStatus(statusCode: Int): String {
        val label = when (statusCode) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
        return "$label ($statusCode)"
    }

    fun formatSiliconSanitySummary(result: SiliconSanityResult?): String {
        if (result == null) return "NOT_RUN"
        val status = if (result.passed) "PASS" else "FAIL (${result.failure.wire})"
        return "$status · ${result.latencyMs.coerceAtLeast(0L)} ms"
    }

    /**
     * Defense-in-depth scrubber removing ALL IPv4/IPv6 addresses, MAC addresses, Wi-Fi SSIDs,
     * hardware serials/IMEIs, emails, tokens, URIs, and filesystem paths.
     */
    fun scrubPii(raw: String): String {
        if (raw.isEmpty()) return ""
        var out = DiagnosticReportBuilder.redactSensitiveText(raw)
        out = WIFI_SSID_RE.replace(out, "[REDACTED_SSID]")
        out = SERIAL_ID_RE.replace(out, "[REDACTED_SERIAL]")
        out = MAC_ADDR_RE.replace(out, "[REDACTED_MAC]")
        out = EMAIL_RE.replace(out, "[REDACTED_EMAIL]")
        out = ANY_IPV6_RE.replace(out) { m ->
            val candidate = m.value
            val withoutZone = candidate.substringBefore('%')
            // Preserve plain HH:MM:SS timestamps (3 colon-separated 1-2 digit decimal groups)
            if (Regex("""^\d{1,2}:\d{2}:\d{2}$""").matches(withoutZone)) {
                candidate
            } else if (withoutZone.count { it == ':' } < 2 || withoutZone.all { it == ':' }) {
                candidate
            } else {
                val parsed = DiagnosticReportBuilder.parseNumericIpv6Bytes(withoutZone)
                if (parsed != null) "[REDACTED_IP]" else candidate
            }
        }
        out = ANY_IPV4_RE.replace(out) { m ->
            val a = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val b = m.groupValues[2].toIntOrNull() ?: return@replace m.value
            val c = m.groupValues[3].toIntOrNull() ?: return@replace m.value
            val d = m.groupValues[4].toIntOrNull() ?: return@replace m.value
            if (a in 0..255 && b in 0..255 && c in 0..255 && d in 0..255) {
                "[REDACTED_IP]"
            } else {
                m.value
            }
        }
        return out
    }

    /**
     * Produces a concise Markdown diagnostics snapshot suitable for 1-tap clipboard copy.
     */
    fun buildMarkdownReport(
        snapshot: DiagnosticsSnapshot,
        maxBytes: Int = MAX_REPORT_BYTES,
    ): String {
        val abis = snapshot.supportedAbis.filter { it.isNotBlank() }.ifEmpty { listOf("unknown") }.joinToString(", ")
        val soc = snapshot.socModel.trim().ifEmpty { "unknown" }
        val hw = snapshot.hardware.trim().ifEmpty { "unknown" }
        val buildClean = sanitizeBuildToken(snapshot.buildId)
        val releaseClean = snapshot.androidRelease.trim().ifEmpty { "unknown" }
        val ramTierLabel = formatRamTierLabel(snapshot.ramTier)
        val thermalLabel = formatThermalStatus(snapshot.thermalStatusCode)
        val sanityLabel = formatSiliconSanitySummary(snapshot.siliconSanity)
        val engineId = snapshot.engineBuildId.trim().ifEmpty { "unknown" }
        val backend = snapshot.engineBackend.trim().ifEmpty { "stopped" }

        val raw = buildString {
            appendLine("### Harmony Diagnostics (PII-Free)")
            appendLine(
                "- **App:** v${snapshot.appVersionName.trim()} (code ${snapshot.appVersionCode}, ${snapshot.flavorLabel.trim()}) | Engine: $engineId",
            )
            appendLine("- **Android:** API ${snapshot.androidApi} (Android $releaseClean) | Build: $buildClean")
            appendLine("- **SoC / Hardware / ABI:** $soc / $hw | $abis | Tier: ${snapshot.socTierLabel.trim().ifEmpty { "unknown" }}")
            appendLine(
                String.format(
                    Locale.US,
                    "- **RAM:** %d MiB total (%d MiB avail) | Harmony Tier: %s",
                    snapshot.totalRamMb.coerceAtLeast(0L),
                    snapshot.availRamMb.coerceAtLeast(0L),
                    ramTierLabel,
                ),
            )
            appendLine("- **Thermal Status:** $thermalLabel")
            appendLine("- **Silicon Self-Check:** $sanityLabel")
            appendLine("- **Engine State:** running=${snapshot.engineRunning} | backend=$backend")
            appendLine("- **8 GB MoE Cache Mode:** ${snapshot.moeCacheMode.diagnosticLabel}")
            appendLine(
                "- **ACE Cold-Miss Skip (Eq. 4):** ${
                    AceGspVerifier.formatRedactedStatus(
                        enabled = snapshot.aceColdMissSkipEnabled,
                        verified = snapshot.aceGspVerified,
                        reason = snapshot.aceGspReason,
                    )
                }",
            )
            appendLine(
                "- **Voice NPU Offload (CDSP Hypervisor):** ${
                    VoiceNpuStatusResolver.formatDiagnosticStatus(
                        status = snapshot.voiceNpuStatus,
                        audioBackend = snapshot.voiceAudioBackend,
                    )
                }",
            )
            appendLine(
                "- **FlashAdapter-KV (Long-Context):** ${
                    snapshot.flashAdapterKv.formatRedactedReportLine(snapshot.contextMaxTokens)
                }",
            )
            if (snapshot.adaptiveSpec.hasAnyActivity) {
                appendLine("- **Adaptive Spec (v4.1):** ${snapshot.adaptiveSpec.formatDiagnostics()}")
            }
            appendLine(
                "- **HorizonKV v0.5.1 + AEAD Shred (v4.2):** ${
                    snapshot.kvAeadTelemetry.formatRedactedReportLine(snapshot.horizonKvRefreshMode)
                }",
            )
            appendLine("- **Fast-Path Telemetry (`[q4:perf]`):** ${snapshot.q4Perf.formatRedactedReportLine()}")
            snapshot.runtimeCompliance?.let { comp ->
                appendLine("- **Android 16 16KB & Play Compliance:** ${comp.formatRedactedReportLine()}")
            }
            val notes = snapshot.extraNotes.map { it.trim() }.filter { it.isNotEmpty() }
            if (notes.isNotEmpty()) {
                appendLine("- **Notes:**")
                for (note in notes) {
                    appendLine("  - $note")
                }
            }
        }
        val scrubbed = scrubPii(raw)
        return DiagnosticReportBuilder.truncateUtf16SurrogateSafe(scrubbed, maxBytes)
    }

    private fun sanitizeBuildToken(raw: String): String {
        val cleaned = raw.trim().replace(Regex("""[^A-Za-z0-9._-]"""), "").take(48)
        return cleaned.ifEmpty { "unknown" }
    }
}
