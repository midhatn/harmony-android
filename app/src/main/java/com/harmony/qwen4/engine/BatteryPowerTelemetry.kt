// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.util.Locale
import kotlin.math.abs

/**
 * Immutable zero-permission battery power reading sampled from Android's standard
 * [BatteryManager] (`BATTERY_PROPERTY_CURRENT_NOW` + `ACTION_BATTERY_CHANGED` `EXTRA_VOLTAGE`).
 */
data class BatteryPowerSample(
    val powerMw: Double? = null,
    val voltageMv: Int? = null,
    val currentUa: Long? = null,
    val isCharging: Boolean? = null,
    val timestampMs: Long = 0L,
) {
    val isAvailable: Boolean
        get() = powerMw != null && powerMw.isFinite() && powerMw > 0.0

    /**
     * Computes instantaneous energy cost in Joules per generated token (`J/tok`) given
     * [tokensPerSecond], returning `null` when power or throughput is unavailable.
     */
    fun joulesPerToken(tokensPerSecond: Double): Double? {
        val mw = powerMw ?: return null
        if (!mw.isFinite() || mw <= 0.0 || !tokensPerSecond.isFinite() || tokensPerSecond <= 0.0) {
            return null
        }
        return (mw / 1000.0) / tokensPerSecond
    }

    fun formatDiagnosticSummary(tokensPerSecond: Double = 0.0): String {
        val mw = powerMw ?: return "unavailable"
        val voltStr = voltageMv?.let { "${it}mV" } ?: "n/a"
        val currStr = currentUa?.let { "${it}uA" } ?: "n/a"
        val chgStr = isCharging?.toString() ?: "unknown"
        val jpt = joulesPerToken(tokensPerSecond)
        val jptStr = jpt?.let { String.format(Locale.US, " | energy=%.3fJ/tok", it) } ?: ""
        return String.format(Locale.US, "draw=%.1fmW (%s, %s, charging=%s)%s", mw, voltStr, currStr, chgStr, jptStr)
    }
}

/**
 * Aggregated power/energy summary across an inference benchmark or generation session.
 */
data class BatteryPowerSessionSummary(
    val sampleCount: Int = 0,
    val avgPowerMw: Double? = null,
    val peakPowerMw: Double? = null,
    val totalEnergyJoules: Double? = null,
    val joulesPerToken: Double? = null,
)

/**
 * Platform abstraction allowing pure-JVM unit testing of [BatteryPowerTelemetry].
 */
interface BatteryPowerProvider {
    fun readCurrentNowUa(): Long?
    fun readCurrentAverageUa(): Long?
    fun readVoltageMv(): Int?
    fun readIsCharging(): Boolean?
}

/**
 * Zero-extra-permission Android [BatteryManager] live power (`mW`) and energy-per-token (`J/tok`)
 * telemetry collector for Developer Diagnostics & benchmarks (`+0` permissions, `0` Consumer UI items).
 */
class BatteryPowerTelemetry(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
) {
    private val lock = Any()
    private var lastSample: BatteryPowerSample = BatteryPowerSample()

    fun lastSample(): BatteryPowerSample = synchronized(lock) { lastSample }

    fun resetForTest() = synchronized(lock) {
        lastSample = BatteryPowerSample()
    }

    /**
     * Reads and validates a single live power sample from [provider], rejecting broken HAL
     * sentinel values (`Long.MIN_VALUE`, `Int.MIN_VALUE`, `0`, `> 25 A`, or voltage outside
     * `[2_000..15_000] mV`).
     */
    fun read(provider: BatteryPowerProvider, nowMs: Long = clockMs()): BatteryPowerSample {
        val rawVoltage = provider.readVoltageMv()
        val validVoltageMv = rawVoltage?.takeIf { it in MIN_VALID_VOLTAGE_MV..MAX_VALID_VOLTAGE_MV }

        val rawCurrent = provider.readCurrentNowUa()
            ?.takeIf { isValidCurrentUa(it) }
            ?: provider.readCurrentAverageUa()?.takeIf { isValidCurrentUa(it) }

        val charging = provider.readIsCharging()
        val powerMw = if (validVoltageMv != null && rawCurrent != null) {
            computePowerMw(currentUa = rawCurrent, voltageMv = validVoltageMv)
        } else {
            null
        }
        val sample = BatteryPowerSample(
            powerMw = powerMw,
            voltageMv = validVoltageMv,
            currentUa = rawCurrent,
            isCharging = charging,
            timestampMs = nowMs,
        )
        synchronized(lock) {
            lastSample = sample
        }
        return sample
    }

    /**
     * Reads live power directly from Android [BatteryManager] with zero extra permissions.
     */
    fun readFromAndroid(context: Context): BatteryPowerSample {
        val appCtx = context.applicationContext
        val provider = object : BatteryPowerProvider {
            private val bm: BatteryManager? by lazy {
                runCatching { appCtx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager }.getOrNull()
            }
            private val stickyIntent: Intent? by lazy {
                runCatching { appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
            }

            override fun readCurrentNowUa(): Long? = runCatching {
                bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            }.getOrNull()

            override fun readCurrentAverageUa(): Long? = runCatching {
                bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
            }.getOrNull()

            override fun readVoltageMv(): Int? = runCatching {
                val mv = stickyIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
                mv.takeIf { it > 0 }
            }.getOrNull()

            override fun readIsCharging(): Boolean? = runCatching {
                val intent = stickyIntent ?: return@runCatching null
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL ||
                    plugged != 0
            }.getOrNull()
        }
        return read(provider)
    }

    companion object {
        const val MIN_VALID_VOLTAGE_MV: Int = 2_000
        const val MAX_VALID_VOLTAGE_MV: Int = 15_000
        const val MAX_VALID_CURRENT_UA: Long = 25_000_000L // 25 A ceiling

        val shared: BatteryPowerTelemetry = BatteryPowerTelemetry()

        internal fun isValidCurrentUa(rawUa: Long): Boolean {
            if (rawUa == 0L || rawUa == Long.MIN_VALUE || rawUa == Int.MIN_VALUE.toLong()) return false
            val mag = abs(rawUa)
            return mag in 1L..MAX_VALID_CURRENT_UA
        }

        internal fun computePowerMw(currentUa: Long, voltageMv: Int): Double? {
            if (!isValidCurrentUa(currentUa) || voltageMv !in MIN_VALID_VOLTAGE_MV..MAX_VALID_VOLTAGE_MV) {
                return null
            }
            val currentMa = abs(currentUa).toDouble() / 1_000.0
            val voltageV = voltageMv.toDouble() / 1_000.0
            val mw = currentMa * voltageV
            return mw.takeIf { it.isFinite() && it > 0.0 }
        }
    }
}

/**
 * Pure-JVM accumulator integrating [BatteryPowerSample] snapshots across a generation or
 * benchmark run to report average power (`mW`), peak power (`mW`), total energy (`J`), and `J/tok`.
 */
class BatteryPowerSessionTracker {
    private val lock = Any()
    private var sampleCount: Int = 0
    private var sumPowerMw: Double = 0.0
    private var peakPowerMw: Double = 0.0
    private var energyMillijoules: Double = 0.0
    private var prevSample: BatteryPowerSample? = null

    fun record(sample: BatteryPowerSample) = synchronized(lock) {
        val mw = sample.powerMw?.takeIf { it.isFinite() && it > 0.0 } ?: return@synchronized
        sampleCount++
        sumPowerMw += mw
        if (mw > peakPowerMw) peakPowerMw = mw
        val prev = prevSample
        if (prev != null && prev.powerMw != null && sample.timestampMs > prev.timestampMs) {
            val dtSec = (sample.timestampMs - prev.timestampMs).toDouble() / 1_000.0
            // Trapezoidal integration (mW * s = mJ)
            energyMillijoules += 0.5 * (prev.powerMw + mw) * dtSec
        }
        prevSample = sample
    }

    fun summarize(generatedTokens: Int = 0): BatteryPowerSessionSummary = synchronized(lock) {
        if (sampleCount == 0) return@synchronized BatteryPowerSessionSummary()
        val avgMw = sumPowerMw / sampleCount.toDouble()
        val totalJ = if (energyMillijoules > 0.0) energyMillijoules / 1_000.0 else null
        val jpt = if (totalJ != null && generatedTokens > 0) totalJ / generatedTokens.toDouble() else null
        BatteryPowerSessionSummary(
            sampleCount = sampleCount,
            avgPowerMw = avgMw,
            peakPowerMw = peakPowerMw,
            totalEnergyJoules = totalJ,
            joulesPerToken = jpt,
        )
    }

    fun reset() = synchronized(lock) {
        sampleCount = 0
        sumPowerMw = 0.0
        peakPowerMw = 0.0
        energyMillijoules = 0.0
        prevSample = null
    }
}

/**
 * Pure-JVM main-process-only crash evaluator over Android `ApplicationExitInfo` records.
 *
 * Ensures that helper-process exits (`:engine`, `:image_worker`) or OS memory/user stops
 * (`REASON_LOW_MEMORY`, `REASON_USER_REQUESTED`, `REASON_EXIT_SELF`) NEVER falsely trigger a
 * main-app crash banner on next launch — only genuine unhandled Java/native crashes of the exact
 * main UI process ([mainPackageName]) strictly newer than [lastHandledCrashTsMs] are reported.
 */
object MainProcessCrashSentinel {

    data class MainProcessCrashReport(
        val crashCount: Int = 0,
        val latestCrashTimestampMs: Long = 0L,
        val latestReason: Int = 0,
    ) {
        val hasUnhandledMainCrash: Boolean
            get() = crashCount > 0 && latestCrashTimestampMs > 0L
    }

    fun isMainAppProcess(processName: String?, mainPackageName: String): Boolean {
        val proc = processName?.trim().orEmpty()
        val pkg = mainPackageName.trim()
        if (proc.isEmpty() || pkg.isEmpty()) return false
        return proc == pkg
    }

    fun isCrashExitReason(reason: Int): Boolean =
        reason == ApplicationExitInfo.REASON_CRASH ||
            reason == ApplicationExitInfo.REASON_CRASH_NATIVE

    fun evaluateUnhandledMainCrashes(
        exits: List<HistoricalEngineExit>,
        mainPackageName: String,
        lastHandledCrashTsMs: Long,
    ): MainProcessCrashReport {
        val pkg = mainPackageName.trim()
        if (pkg.isEmpty() || exits.isEmpty()) return MainProcessCrashReport()
        val matching = exits
            .asSequence()
            .filter {
                isMainAppProcess(it.processName, pkg) &&
                    it.timestampMs > lastHandledCrashTsMs &&
                    isCrashExitReason(it.reason)
            }
            .sortedBy { it.timestampMs }
            .toList()
        if (matching.isEmpty()) return MainProcessCrashReport()
        val newest = matching.last()
        return MainProcessCrashReport(
            crashCount = matching.size,
            latestCrashTimestampMs = newest.timestampMs,
            latestReason = newest.reason,
        )
    }
}

/**
 * Pure-Kotlin SemVer 2.0.0 parser and pre-release-aware version comparator.
 *
 * Properly handles `v`-prefixed tags, build metadata (`+...` ignored for precedence per SemVer §10),
 * pre-release precedence (`4.0.0-alpha.1 < 4.0.0-beta.4 < 4.0.0-beta.6 < 4.0.0-beta.10 < 4.0.0-rc.1 < 4.0.0`),
 * and alphanumeric pre-release suffixes (`beta6 < beta10`) so pre-release builds always compare
 * deterministically against stable releases.
 */
object ReleaseSemverComparator {

    data class ParsedSemver(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val prerelease: List<String> = emptyList(),
        val buildMetadata: String = "",
    ) : Comparable<ParsedSemver> {
        val isPrerelease: Boolean
            get() = prerelease.isNotEmpty()

        override fun compareTo(other: ParsedSemver): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)

            // SemVer 2.0.0 §11.3: a normal version has higher precedence than a pre-release version
            if (!isPrerelease && !other.isPrerelease) return 0
            if (!isPrerelease) return 1
            if (!other.isPrerelease) return -1

            val lim = minOf(prerelease.size, other.prerelease.size)
            for (i in 0 until lim) {
                val cmp = comparePrereleaseToken(prerelease[i], other.prerelease[i])
                if (cmp != 0) return cmp
            }
            return prerelease.size.compareTo(other.prerelease.size)
        }
    }

    private val CORE_RE = Regex("""^(\d+)(?:\.(\d+))?(?:\.(\d+))?$""")
    private val ALPHA_NUM_SPLIT_RE = Regex("""^([A-Za-z]+)(\d+)$""")

    fun parseOrNull(raw: String?): ParsedSemver? {
        val trimmed = raw?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        if (trimmed.isEmpty()) return null

        val plusIdx = trimmed.indexOf('+')
        val withoutBuild = if (plusIdx >= 0) trimmed.substring(0, plusIdx) else trimmed
        val buildMeta = if (plusIdx >= 0) trimmed.substring(plusIdx + 1) else ""

        val dashIdx = withoutBuild.indexOf('-')
        val corePart = if (dashIdx >= 0) withoutBuild.substring(0, dashIdx) else withoutBuild
        val prePart = if (dashIdx >= 0) withoutBuild.substring(dashIdx + 1) else ""

        val match = CORE_RE.matchEntire(corePart) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        val patch = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0

        val preTokens = if (prePart.isEmpty()) {
            emptyList()
        } else {
            val rawTokens = prePart.split('.')
            if (rawTokens.any { it.isEmpty() }) return null
            // Normalize compact suffixes like "beta6" into ["beta", "6"] so beta6 < beta10!
            rawTokens.flatMap { tok ->
                val split = ALPHA_NUM_SPLIT_RE.matchEntire(tok)
                if (split != null) {
                    listOf(split.groupValues[1].lowercase(Locale.ROOT), split.groupValues[2])
                } else {
                    listOf(tok.lowercase(Locale.ROOT))
                }
            }
        }
        return ParsedSemver(
            major = major,
            minor = minor,
            patch = patch,
            prerelease = preTokens,
            buildMetadata = buildMeta,
        )
    }

    fun compareVersions(a: String?, b: String?): Int? {
        val pa = parseOrNull(a) ?: return null
        val pb = parseOrNull(b) ?: return null
        return pa.compareTo(pb)
    }

    /**
     * Returns `true` iff [candidateVersion] is strictly newer than [currentVersion] AND respects
     * pre-release policy:
     * - Stable users (`!current.isPrerelease`) are NEVER offered a pre-release unless [allowPrerelease] is `true`.
     * - Pre-release users (`current.isPrerelease`) always receive a newer stable release (e.g. `4.2.0-beta.6 -> 4.2.0`).
     */
    fun isUpdateEligible(
        currentVersion: String?,
        candidateVersion: String?,
        allowPrerelease: Boolean = false,
    ): Boolean {
        val cur = parseOrNull(currentVersion) ?: return false
        val cand = parseOrNull(candidateVersion) ?: return false
        if (cand.isPrerelease && !allowPrerelease && !cur.isPrerelease) return false
        return cand > cur
    }

    private fun comparePrereleaseToken(a: String, b: String): Int {
        val na = a.toLongOrNull()
        val nb = b.toLongOrNull()
        return when {
            na != null && nb != null -> na.compareTo(nb)
            na != null -> -1 // SemVer §11.4.3: numeric identifiers always have lower precedence than non-numeric
            nb != null -> 1
            else -> a.compareTo(b)
        }
    }
}
