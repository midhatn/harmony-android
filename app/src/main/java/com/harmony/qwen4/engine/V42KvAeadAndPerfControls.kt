// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Harmony v4.2 HorizonKV v0.5.1 Staggered QSA Refresh Policy mapped 1:1 to merged Engine PR `#307`
 * (`src/q4_hkv_v051.h`: `q4_hkv_refresh_policy_t`, `Q4_HKV051_REFRESH_DEFAULT = 8u`,
 * `Q4_HKV051_REFRESH_MAX = 16u`, `Q4_HKV051_DRIFT_TAU_MIN = 0.55f`).
 *
 * Rule-1 Safety Invariant:
 * - Whenever [refreshInterval] > 1, [driftCosTau] is unconditionally locked to `>= 0.55f` and
 *   staggered phase `(step + layer) % R` is enforced (unguarded `ri=16` is impossible).
 */
enum class HorizonKvRefreshMode(
    val wire: String,
    val refreshInterval: Int,
    val allowExtendedRi16: Boolean,
    val driftCosTau: Float,
    val diagnosticLabel: String,
) {
    CONSERVATIVE_R8(
        wire = "r8_staggered",
        refreshInterval = 8,
        allowExtendedRi16 = false,
        driftCosTau = 0.55f,
        diagnosticLabel = "Staggered R=8 (default, cos>=0.55 drift-guarded, peak 2/10 layers)",
    ),
    STAGGERED_R16_DRIFT_GUARDED(
        wire = "r16_staggered_guarded",
        refreshInterval = 16,
        allowExtendedRi16 = true,
        driftCosTau = 0.55f,
        diagnosticLabel = "Staggered R=16 (opt-in, cos>=0.55 drift-guarded, peak 1/10 layers, -14.7% IOPS)",
    ),
    STRICT_R1(
        wire = "r1_strict",
        refreshInterval = 1,
        allowExtendedRi16 = false,
        driftCosTau = 0.55f,
        diagnosticLabel = "Strict R=1 (every-step QSA refresh, zero working-set reuse)",
    );

    companion object {
        val DEFAULT: HorizonKvRefreshMode = CONSERVATIVE_R8
        const val MIN_DRIFT_COS_TAU: Float = 0.55f

        fun fromWire(raw: String?): HorizonKvRefreshMode {
            val norm = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when (norm) {
                "r16", "16", "r16_staggered", "r16_staggered_guarded", "extended_r16" ->
                    STAGGERED_R16_DRIFT_GUARDED
                "r1", "1", "strict", "r1_strict" -> STRICT_R1
                "r8", "8", "r8_staggered", "default", "" -> CONSERVATIVE_R8
                else -> CONSERVATIVE_R8
            }
        }
    }
}

/**
 * Exact wire constants shared with merged Engine PR `#307` (`src/q4_kv_aead.h` & `src/q4_hkv_v051.h`).
 */
object KvAeadContainerConstants {
    const val KEY_BYTES: Int = 32
    const val NONCE_BYTES: Int = 12
    const val TAG_BYTES: Int = 16
    const val TAG_BITS: Int = TAG_BYTES * 8
    const val HEADER_BYTES: Int = 64

    const val MAGIC_Q4AE: Int = 0x45413451 // "Q4AE" LE — AES-256-GCM at-rest container
    const val MAGIC_Q4DL: Int = 0x4C443451 // "Q4DL" LE — .q4state.dlog append-only delta log
    const val MAGIC_Q4PH: Int = 0x48503451 // "Q4PH" LE — HorizonKV session phase manifest
    const val FILE_VERSION: Short = 1
}

/**
 * Strictly PII-free telemetry snapshot for Ephemeral AES-256-GCM AEAD & `0 ms` Crypto-Shredding.
 * Never exposes keys, nonces, tags, or filesystem paths.
 */
@Immutable
data class KvAeadShredTelemetry(
    val aeadEnabled: Boolean = true,
    val sessionEpoch: Long = 1L,
    val activeSessionShredded: Boolean = false,
    val totalShredEvents: Long = 0L,
    val lastShredElapsedNs: Long = 0L,
    val lastShredReason: String = "none",
    val lastPurgedFiles: Int = 0,
    val lastPurgedBytes: Long = 0L,
) {
    fun formatRedactedReportLine(refreshMode: HorizonKvRefreshMode): String {
        val aeadLabel = if (aeadEnabled) "ON (AES-256-GCM ephemeral, Q4AE v1)" else "OFF"
        val shredPart = if (totalShredEvents > 0L) {
            val us = (lastShredElapsedNs.coerceAtLeast(0L) / 1000L)
            " | shreds=$totalShredEvents (last=${us}us, reason=$lastShredReason, purged=${lastPurgedFiles}f)"
        } else {
            " | shreds=0 (0 ms crypto-shred armed)"
        }
        return "Refresh=${refreshMode.diagnosticLabel} | AEAD=$aeadLabel | epoch=$sessionEpoch$shredPart"
    }

    fun formatUiSummary(refreshMode: HorizonKvRefreshMode, isArabic: Boolean): String {
        val rLabel = when (refreshMode) {
            HorizonKvRefreshMode.CONSERVATIVE_R8 -> "R=8 (cos>=0.55)"
            HorizonKvRefreshMode.STAGGERED_R16_DRIFT_GUARDED -> "R=16 (cos>=0.55)"
            HorizonKvRefreshMode.STRICT_R1 -> "R=1"
        }
        val aeadTxt = if (aeadEnabled) "AES-256-GCM" else if (isArabic) "معطّل" else "OFF"
        val shredTxt = if (totalShredEvents > 0L) {
            val us = (lastShredElapsedNs.coerceAtLeast(0L) / 1000L)
            if (isArabic) "تمزيق صفري: $totalShredEvents (${us}µs)" else "Shreds: $totalShredEvents (${us}µs)"
        } else {
            if (isArabic) "جاهز للتمزيق الفوري (0 ms)" else "0 ms shred armed"
        }
        return "$rLabel · AEAD $aeadTxt · $shredTxt"
    }
}

/**
 * Ephemeral AES-256-GCM session key holder & instant `0 ms` Crypto-Shredder mirroring merged
 * Engine PR `#307` (`src/q4_kv_aead.h`).
 *
 * Security Invariants:
 * - Generates a fresh 256-bit ephemeral key + 32-bit random nonce salt from [SecureRandom].
 * - Enforces strictly monotonic 64-bit nonce counters (no GCM nonce reuse).
 * - Seals/opens binary `Q4AE` v1 containers (64-byte LE header bound into GCM AAD).
 * - [shredNow] wipes the raw key & nonce-salt buffers in-place (`Arrays.fill`) in sub-millisecond
 *   time (`0 ms` crypto-shredding) and fails closed on every subsequent seal/open until [rotateSession].
 */
class KvAeadSessionCryptoShredder(
    private val rng: SecureRandom = SecureRandom(),
) {
    private val lock = Any()
    private val epochGen = AtomicLong(1L)
    private val shredEvents = AtomicLong(0L)

    private var keyBytes: ByteArray = ByteArray(KvAeadContainerConstants.KEY_BYTES)
    private var nonceSalt: ByteArray = ByteArray(4)
    private var nonceCounter: Long = 0L
    private var sessionEpoch: Long = 1L
    private var shredded: Boolean = false
    private var lastShredElapsedNs: Long = 0L
    private var lastShredReason: String = "none"
    private var lastPurgedFiles: Int = 0
    private var lastPurgedBytes: Long = 0L

    init {
        generateFreshMaterialLocked()
    }

    private fun generateFreshMaterialLocked() {
        rng.nextBytes(keyBytes)
        rng.nextBytes(nonceSalt)
        nonceCounter = 0L
        shredded = false
    }

    fun isShredded(): Boolean = synchronized(lock) { shredded }

    fun currentEpoch(): Long = synchronized(lock) { sessionEpoch }

    /**
     * Rotates to a fresh ephemeral 256-bit session key (wiping any prior key bytes first).
     */
    fun rotateSession(): Long = synchronized(lock) {
        Arrays.fill(keyBytes, 0.toByte())
        Arrays.fill(nonceSalt, 0.toByte())
        sessionEpoch = epochGen.incrementAndGet()
        generateFreshMaterialLocked()
        sessionEpoch
    }

    /**
     * Seals [plaintext] into a 64-byte-header `Q4AE` v1 AES-256-GCM container binding header bytes
     * `[0..47]` and optional [callerAad] into GCM AAD. Fails closed (`null`) if shredded.
     */
    fun sealContainer(
        plaintext: ByteArray,
        artifactKind: Short = 1,
        generationId: Long = 0L,
        callerAad: ByteArray = ByteArray(0),
    ): ByteArray? = synchronized(lock) {
        if (shredded || nonceCounter < 0L || nonceCounter == Long.MAX_VALUE) return null
        val counter = nonceCounter++
        val nonce = ByteArray(KvAeadContainerConstants.NONCE_BYTES)
        System.arraycopy(nonceSalt, 0, nonce, 0, 4)
        ByteBuffer.wrap(nonce, 4, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(counter)

        val header = ByteArray(KvAeadContainerConstants.HEADER_BYTES)
        val hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        hb.putInt(0, KvAeadContainerConstants.MAGIC_Q4AE)
        hb.putShort(4, KvAeadContainerConstants.FILE_VERSION)
        hb.putShort(6, artifactKind)
        hb.putInt(8, 0)
        hb.putInt(12, callerAad.size)
        hb.putLong(16, generationId)
        hb.putLong(24, plaintext.size.toLong())
        System.arraycopy(nonce, 0, header, 32, KvAeadContainerConstants.NONCE_BYTES)
        hb.putInt(44, (sessionEpoch and 0xFFFFFFFFL).toInt())

        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val keySpec = SecretKeySpec(keyBytes, "AES")
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(KvAeadContainerConstants.TAG_BITS, nonce))
            cipher.updateAAD(header, 0, 48)
            if (callerAad.isNotEmpty()) cipher.updateAAD(callerAad)
            val ctPlusTag = cipher.doFinal(plaintext)
            if (ctPlusTag.size < KvAeadContainerConstants.TAG_BYTES) return null
            val ctLen = ctPlusTag.size - KvAeadContainerConstants.TAG_BYTES
            System.arraycopy(ctPlusTag, ctLen, header, 48, KvAeadContainerConstants.TAG_BYTES)
            val out = ByteArray(KvAeadContainerConstants.HEADER_BYTES + ctLen)
            System.arraycopy(header, 0, out, 0, KvAeadContainerConstants.HEADER_BYTES)
            if (ctLen > 0) System.arraycopy(ctPlusTag, 0, out, KvAeadContainerConstants.HEADER_BYTES, ctLen)
            out
        }.getOrNull()
    }

    /**
     * Authenticates & decrypts a `Q4AE` v1 container created by the active unshredded session.
     * Fails closed (`null`) on shredded session, epoch mismatch, corrupt header, or GCM tag tamper.
     */
    fun openContainer(
        container: ByteArray,
        callerAad: ByteArray = ByteArray(0),
    ): ByteArray? = synchronized(lock) {
        if (shredded || container.size < KvAeadContainerConstants.HEADER_BYTES) return null
        val hb = ByteBuffer.wrap(container, 0, KvAeadContainerConstants.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val magic = hb.getInt(0)
        val version = hb.getShort(4)
        val aadLen = hb.getInt(12)
        val ptLen = hb.getLong(24)
        val fileEpoch = hb.getInt(44)
        if (magic != KvAeadContainerConstants.MAGIC_Q4AE || version != KvAeadContainerConstants.FILE_VERSION) return null
        if (aadLen != callerAad.size) return null
        if (fileEpoch != (sessionEpoch and 0xFFFFFFFFL).toInt()) return null
        val ctLen = container.size - KvAeadContainerConstants.HEADER_BYTES
        if (ptLen < 0L || ptLen != ctLen.toLong()) return null

        val nonce = container.copyOfRange(32, 44)
        val ctPlusTag = ByteArray(ctLen + KvAeadContainerConstants.TAG_BYTES)
        if (ctLen > 0) System.arraycopy(container, KvAeadContainerConstants.HEADER_BYTES, ctPlusTag, 0, ctLen)
        System.arraycopy(container, 48, ctPlusTag, ctLen, KvAeadContainerConstants.TAG_BYTES)

        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val keySpec = SecretKeySpec(keyBytes, "AES")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(KvAeadContainerConstants.TAG_BITS, nonce))
            cipher.updateAAD(container, 0, 48)
            if (callerAad.isNotEmpty()) cipher.updateAAD(callerAad)
            cipher.doFinal(ctPlusTag)
        }.getOrNull()
    }

    /**
     * Instant `0 ms` Crypto-Shredding: wipes key & nonce-salt bytes in-place, marks session
     * permanently shredded, and records elapsed nanoseconds.
     */
    fun shredNow(reason: String, rearmFreshSession: Boolean = false): Long = synchronized(lock) {
        val t0 = System.nanoTime()
        Arrays.fill(keyBytes, 0.toByte())
        Arrays.fill(nonceSalt, 0.toByte())
        nonceCounter = 0L
        shredded = true
        val elapsed = (System.nanoTime() - t0).coerceAtLeast(1L)
        lastShredElapsedNs = elapsed
        lastShredReason = sanitizeReason(reason)
        shredEvents.incrementAndGet()
        if (rearmFreshSession) {
            sessionEpoch = epochGen.incrementAndGet()
            generateFreshMaterialLocked()
        }
        elapsed
    }

    /**
     * Executes `0 ms` crypto-shredding and sweeps ephemeral suspend/AEAD files in [cacheDir]
     * (and, strictly when [purgePersistentSnapshots] is `true` such as Clear All Chats, also
     * purges persistent `.q4state`/`.q4state.dlog`/`.q4pc`/`.q4ks`/`.q4ae`/`.q4ph` files inside
     * [stateDir], NEVER touching `exports/office/` or normal saved snapshots on Incognito exit).
     */
    fun shredAndPurgeStateArtifacts(
        stateDir: File?,
        cacheDir: File?,
        purgePersistentSnapshots: Boolean,
        reason: String,
        rearmFreshSession: Boolean = true,
        aeadEnabled: Boolean = true,
    ): KvAeadShredTelemetry {
        val elapsedNs = shredNow(reason = reason, rearmFreshSession = rearmFreshSession)
        var purgedFiles = 0
        var purgedBytes = 0L

        if (cacheDir != null && cacheDir.isDirectory) {
            cacheDir.listFiles().orEmpty().forEach { f ->
                if (!f.isFile) return@forEach
                val n = f.name
                val isEphemeralKv = n.startsWith(HarmonyEngineService.SUSPEND_STATE_FILENAME) ||
                    n.endsWith(".q4ae", ignoreCase = true) ||
                    n.endsWith(".q4state.dlog", ignoreCase = true) ||
                    n.endsWith(".q4ph", ignoreCase = true)
                if (isEphemeralKv) {
                    val sz = f.length()
                    if (runCatching { f.delete() }.getOrDefault(false)) {
                        purgedFiles++
                        purgedBytes += sz
                    }
                }
            }
        }

        if (purgePersistentSnapshots && stateDir != null && stateDir.isDirectory) {
            val (removed, freed) = com.harmony.qwen4.models.Q4pcCacheManager.clearAllSnapshots(stateDir)
            purgedFiles += removed
            purgedBytes += freed
        }

        synchronized(lock) {
            lastShredElapsedNs = elapsedNs
            lastPurgedFiles = purgedFiles
            lastPurgedBytes = purgedBytes
            return snapshotLocked(aeadEnabled = aeadEnabled)
        }
    }

    fun snapshot(aeadEnabled: Boolean): KvAeadShredTelemetry = synchronized(lock) {
        snapshotLocked(aeadEnabled)
    }

    private fun snapshotLocked(aeadEnabled: Boolean): KvAeadShredTelemetry = KvAeadShredTelemetry(
        aeadEnabled = aeadEnabled,
        sessionEpoch = sessionEpoch,
        activeSessionShredded = shredded,
        totalShredEvents = shredEvents.get(),
        lastShredElapsedNs = lastShredElapsedNs,
        lastShredReason = lastShredReason,
        lastPurgedFiles = lastPurgedFiles,
        lastPurgedBytes = lastPurgedBytes,
    )

    private fun sanitizeReason(raw: String): String =
        raw.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_").take(32).ifEmpty { "manual" }
}

/**
 * Typed `[q4:perf]` fast-path telemetry snapshot mapped 1:1 to merged Engine PR `#309`
 * (`include/q4_perf_state.h`: `q4_perf_state_format_line()` / `[q4:perf]` / `[q4:perf:warn]`).
 */
@Immutable
data class Q4PerfFastPathTelemetry(
    val pillar: String = "",
    val pathStates: Map<String, String> = emptyMap(),
    val strictFastPath: Boolean = false,
    val hasWarnPrefix: Boolean = false,
    val scalarFallbacks: Long = 0L,
    val tile32ScalarFallbacks: Long = 0L,
    val rotInRejects: Long = 0L,
    val dmabufSyncFallbacks: Long = 0L,
) {
    val hasLiveMetrics: Boolean
        get() = pillar.isNotBlank() || pathStates.isNotEmpty() || totalAnomalies > 0L

    val totalAnomalies: Long
        get() = scalarFallbacks.coerceAtLeast(0L) +
            tile32ScalarFallbacks.coerceAtLeast(0L) +
            rotInRejects.coerceAtLeast(0L) +
            dmabufSyncFallbacks.coerceAtLeast(0L)

    val unexpectedOffPaths: List<Pair<String, String>>
        get() = pathStates.entries.mapNotNull { (k, v) ->
            val reason = extractOffReason(v) ?: return@mapNotNull null
            if (reason in UNEXPECTED_REASONS) k to reason else null
        }

    val hasUnexpectedSlowPath: Boolean
        get() = hasWarnPrefix || totalAnomalies > 0L || unexpectedOffPaths.isNotEmpty()

    val activeOnCount: Int
        get() = pathStates.values.count { it == "ON" }

    fun formatRedactedReportLine(): String {
        if (!hasLiveMetrics) {
            return "Standby (awaiting [q4:perf] fast-path summary from :engine; strict=${if (strictFastPath) 1 else 0})"
        }
        val tag = if (hasUnexpectedSlowPath) "[q4:perf:warn]" else "[q4:perf]"
        val pathsPart = pathStates.entries.joinToString(" ") { (k, v) -> "$k=$v" }
        val anomPart = if (totalAnomalies > 0L) {
            " | anomalies(scalar=$scalarFallbacks, tile32=$tile32ScalarFallbacks, rot_in_rej=$rotInRejects, dmabuf_sync=$dmabufSyncFallbacks)"
        } else {
            ""
        }
        return "$tag pillar=${pillar.ifBlank { "llm" }} $pathsPart strict=${if (strictFastPath) 1 else 0}$anomPart".trim()
    }

    fun formatUiSummary(isArabic: Boolean): String {
        if (!hasLiveMetrics) {
            return if (isArabic) {
                "في وضع الاستعداد · بانتظار ملخص [q4:perf] من المحرك"
            } else {
                "Standby · awaiting [q4:perf] summary from :engine"
            }
        }
        val total = pathStates.size
        val on = activeOnCount
        val p = pillar.ifBlank { "llm" }
        return if (hasUnexpectedSlowPath) {
            val degraded = unexpectedOffPaths.joinToString(", ") { "${it.first}(${it.second})" }
                .ifEmpty { "anomalies=$totalAnomalies" }
            if (isArabic) {
                "تحذير مسار بطيء ($p): $on/$total نشط · $degraded"
            } else {
                "Slow-path warning ($p): $on/$total ON · $degraded"
            }
        } else {
            if (isArabic) {
                "مسارات سريعة ($p): $on/$total نشط · 0 تراجع غير متوقع"
            } else {
                "Fast paths ($p): $on/$total ON · 0 unexpected slow-paths"
            }
        }
    }

    companion object {
        val KNOWN_PATHS: Set<String> = setOf(
            "hmx_moe",
            "hmx_dense",
            "hvx_plain8",
            "iocoherent_nosync",
            "df2_frspec",
            "pdlru_gsp",
            "img_etn2_hmx",
            "img_ocl_bin_cache",
            "voice_smmla",
        )

        val UNEXPECTED_REASONS: Set<String> = setOf(
            "rot_in_reject",
            "dmabuf_sync_fallback",
            "scalar_fallback",
            "cache_miss_init",
            "error",
        )

        private val LINE_PREFIX_RE = Regex("""\[q4:perf(:warn)?]\s*(.+)$""")
        private val TOKEN_RE = Regex("""([a-zA-Z0-9_]+)=([A-Za-z0-9_()\-.]+)""")

        private fun extractOffReason(stateValue: String): String? {
            if (!stateValue.startsWith("OFF(") || !stateValue.endsWith(")")) return null
            return stateValue.substring(4, stateValue.length - 1).trim().lowercase(Locale.ROOT)
        }

        /**
         * Parses a native C `q4_perf_state_format_line()` log line emitted by PR `#309`:
         * `[q4:perf] pillar=llm hmx_moe=ON hmx_dense=ON hvx_plain8=ON iocoherent_nosync=ON df2_frspec=ON pdlru_gsp=OFF(user_flag) strict=0`
         */
        fun parseLogLine(line: String): Q4PerfFastPathTelemetry? {
            val match = LINE_PREFIX_RE.find(line) ?: return null
            val warn = match.groupValues[1].isNotEmpty()
            val payload = match.groupValues[2]
            var pillar = ""
            var strict = false
            var scalarFb = 0L
            var tile32Fb = 0L
            var rotRej = 0L
            var dmabufFb = 0L
            val paths = LinkedHashMap<String, String>()

            for (m in TOKEN_RE.findAll(payload)) {
                val k = m.groupValues[1].lowercase(Locale.ROOT)
                val v = m.groupValues[2]
                when (k) {
                    "pillar" -> pillar = v.lowercase(Locale.ROOT).take(16)
                    "strict" -> strict = v == "1" || v.equals("true", ignoreCase = true)
                    "scalar_fb", "scalar_fallbacks" -> scalarFb = v.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    "tile32_fb", "tile32_scalar_fallbacks" -> tile32Fb = v.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    "rot_in_rej", "rot_in_rejects" -> rotRej = v.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    "dmabuf_sync_fb", "dmabuf_sync_fallbacks" -> dmabufFb = v.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    else -> if (k in KNOWN_PATHS) {
                        paths[k] = v.take(40)
                    }
                }
            }
            if (pillar.isEmpty() && paths.isEmpty()) return null
            return Q4PerfFastPathTelemetry(
                pillar = pillar,
                pathStates = paths,
                strictFastPath = strict,
                hasWarnPrefix = warn,
                scalarFallbacks = scalarFb,
                tile32ScalarFallbacks = tile32Fb,
                rotInRejects = rotRej,
                dmabufSyncFallbacks = dmabufFb,
            )
        }

        /**
         * Parses optional `"q4_perf"` JSON object or `"q4_perf_line"` string from `/health` telemetry.
         */
        fun fromJsonObject(root: JSONObject): Q4PerfFastPathTelemetry {
            val line = root.optString("q4_perf_line", "").trim()
            if (line.isNotEmpty()) {
                parseLogLine(line)?.let { return it }
            }
            val nested = root.optJSONObject("q4_perf") ?: return Q4PerfFastPathTelemetry()
            val nestedLine = nested.optString("line", "").trim()
            if (nestedLine.isNotEmpty()) {
                parseLogLine(nestedLine)?.let { return it }
            }
            val paths = LinkedHashMap<String, String>()
            val pathsObj = nested.optJSONObject("paths")
            if (pathsObj != null) {
                for (k in KNOWN_PATHS) {
                    if (pathsObj.has(k) && !pathsObj.isNull(k)) {
                        paths[k] = pathsObj.optString(k, "").trim().take(40)
                    }
                }
            } else {
                for (k in KNOWN_PATHS) {
                    if (nested.has(k) && !nested.isNull(k)) {
                        paths[k] = nested.optString(k, "").trim().take(40)
                    }
                }
            }
            return Q4PerfFastPathTelemetry(
                pillar = nested.optString("pillar", "").trim().lowercase(Locale.ROOT).take(16),
                pathStates = paths,
                strictFastPath = nested.optBoolean("strict", nested.optBoolean("strict_fastpath", false)),
                hasWarnPrefix = nested.optBoolean("warn", nested.optBoolean("has_unexpected_slowpath", false)),
                scalarFallbacks = nested.optLong("scalar_fallbacks", nested.optLong("scalar_fb", 0L)).coerceAtLeast(0L),
                tile32ScalarFallbacks = nested.optLong("tile32_scalar_fallbacks", nested.optLong("tile32_fb", 0L)).coerceAtLeast(0L),
                rotInRejects = nested.optLong("rot_in_rejects", nested.optLong("rot_in_rej", 0L)).coerceAtLeast(0L),
                dmabufSyncFallbacks = nested.optLong("dmabuf_sync_fallbacks", nested.optLong("dmabuf_sync_fb", 0L)).coerceAtLeast(0L),
            )
        }
    }
}

/**
 * Strictly PII-free runtime verification snapshot of Android 15/16 `16 KB` page alignment and
 * Google Play permission compliance (`PLAY_PERMS <= 12`, `FORBIDDEN_PERMS == 0`).
 */
@Immutable
data class Android16RuntimeComplianceSnapshot(
    val kernelPageSizeBytes: Long = 4096L,
    val totalNativeLibs: Int = 0,
    val aligned16KbLibs: Int = 0,
    val misalignedLibNames: List<String> = emptyList(),
    val isPlayFlavor: Boolean = true,
    val requestedPermissionsCount: Int = 0,
    val maxPlayPermissionsCap: Int = Android16RuntimeComplianceProbe.MAX_PLAY_PERMISSIONS,
    val forbiddenPermissionsFound: List<String> = emptyList(),
) {
    val allNativeLibs16KbAligned: Boolean
        get() = misalignedLibNames.isEmpty() && aligned16KbLibs == totalNativeLibs

    val permissionsCompliant: Boolean
        get() = if (isPlayFlavor) {
            forbiddenPermissionsFound.isEmpty() && requestedPermissionsCount <= maxPlayPermissionsCap
        } else {
            true
        }

    val overallPass: Boolean
        get() = allNativeLibs16KbAligned && permissionsCompliant

    fun formatRedactedReportLine(): String {
        val pageKb = (kernelPageSizeBytes.coerceAtLeast(0L) / 1024L)
        val elfStatus = if (allNativeLibs16KbAligned) {
            "PASS ($aligned16KbLibs/$totalNativeLibs PT_LOAD>=16KB)"
        } else {
            "FAIL ($aligned16KbLibs/$totalNativeLibs, bad=${misalignedLibNames.joinToString(",")})"
        }
        val permStatus = if (isPlayFlavor) {
            val tag = if (permissionsCompliant) "PASS" else "FAIL"
            "$tag (PLAY_PERMS=$requestedPermissionsCount/$maxPlayPermissionsCap, FORBIDDEN=${forbiddenPermissionsFound.size})"
        } else {
            "SIDELOAD (perms=$requestedPermissionsCount, forbidden_play=${forbiddenPermissionsFound.size})"
        }
        return "KernelPage=${pageKb}KB | NativeELF=$elfStatus | Perms=$permStatus"
    }

    fun formatUiSummary(isArabic: Boolean): String {
        val pageKb = (kernelPageSizeBytes.coerceAtLeast(0L) / 1024L)
        val okBadge = if (overallPass) "PASS" else "WARN"
        return if (isArabic) {
            "توافق Android 16 ($okBadge): صفحة ${pageKb}KB · مكتبات 16KB ($aligned16KbLibs/$totalNativeLibs) · أذونات $requestedPermissionsCount (محظور=${forbiddenPermissionsFound.size})"
        } else {
            "Android 16 Check ($okBadge): ${pageKb}KB page · 16KB ELF ($aligned16KbLibs/$totalNativeLibs) · perms=$requestedPermissionsCount (forbidden=${forbiddenPermissionsFound.size})"
        }
    }
}

/**
 * Clean-room runtime diagnostic probe checking:
 * 1. Process kernel page size (`Os.sysconf(_SC_PAGESIZE)` -> `4096 B` or `16384 B`).
 * 2. Every ELF64 `.so` in `applicationInfo.nativeLibraryDir` has every `PT_LOAD` segment aligned
 *    to `>= 16 KB` (`0x4000`) and a multiple of `0x4000` (Android 15/16 Play Store mandate).
 * 3. Live requested permissions against Harmony's exact Google Play ceiling (`PLAY_PERMS <= 12`,
 *    `FORBIDDEN_PERMS == 0` matching `.github/workflows/android-ci.yml`).
 */
object Android16RuntimeComplianceProbe {
    const val PAGE_SIZE_16KB: Long = 16_384L
    const val MAX_PLAY_PERMISSIONS: Int = 12
    private const val ELF_PT_LOAD: Int = 1
    private const val MAX_ELF_HEADER_INSPECT_BYTES: Int = 64 * 1024

    /**
     * Exact 15 banned Google Play permissions audited in `.github/workflows/android-ci.yml`.
     */
    val FORBIDDEN_PLAY_PERMISSIONS: Set<String> = setOf(
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
        "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
        "android.permission.FOREGROUND_SERVICE_MICROPHONE",
        "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
        "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
        "android.permission.BIND_ACCESSIBILITY_SERVICE",
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.POST_PROMOTED_NOTIFICATIONS",
        "android.permission.QUERY_ALL_PACKAGES",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "com.termux.permission.RUN_COMMAND",
        "android.permission.CAMERA",
    )

    data class ElfAlignmentResult(
        val isElf64: Boolean,
        val aligned16Kb: Boolean,
        val ptLoadAlignments: List<Long>,
    )

    /**
     * Pure JVM ELF64 `PT_LOAD` `p_align` parser verifying every loadable segment is `>= 0x4000`
     * and an exact multiple of `0x4000` (`16 KB`).
     */
    fun inspectElf64PageAlignment(headerBytes: ByteArray): ElfAlignmentResult {
        if (headerBytes.size < 64) {
            return ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val isElf = headerBytes[0] == 0x7F.toByte() &&
            headerBytes[1] == 'E'.code.toByte() &&
            headerBytes[2] == 'L'.code.toByte() &&
            headerBytes[3] == 'F'.code.toByte()
        val isClass64 = headerBytes[4] == 2.toByte()
        val isLittleEndian = headerBytes[5] == 1.toByte()
        if (!isElf || !isClass64 || !isLittleEndian) {
            return ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val bb = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val ePhoff = bb.getLong(32)
        val ePhentsize = bb.getShort(54).toInt() and 0xFFFF
        val ePhnum = bb.getShort(56).toInt() and 0xFFFF
        if (ePhoff < 0L || ePhentsize < 56 || ePhnum <= 0 || ePhnum > 512) {
            return ElfAlignmentResult(isElf64 = true, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val tableEnd = ePhoff + ePhentsize.toLong() * ePhnum.toLong()
        if (tableEnd > headerBytes.size.toLong()) {
            return ElfAlignmentResult(isElf64 = true, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val aligns = ArrayList<Long>(ePhnum)
        for (i in 0 until ePhnum) {
            val off = (ePhoff + i.toLong() * ePhentsize.toLong()).toInt()
            val pType = bb.getInt(off)
            if (pType == ELF_PT_LOAD) {
                val pAlign = bb.getLong(off + 48)
                aligns += pAlign
            }
        }
        val ok = aligns.isNotEmpty() && aligns.all { it >= PAGE_SIZE_16KB && (it % PAGE_SIZE_16KB == 0L) }
        return ElfAlignmentResult(isElf64 = true, aligned16Kb = ok, ptLoadAlignments = aligns)
    }

    fun inspectElfFile(soFile: File): ElfAlignmentResult {
        if (!soFile.isFile || !soFile.canRead()) {
            return ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val toRead = minOf(soFile.length(), MAX_ELF_HEADER_INSPECT_BYTES.toLong()).toInt()
        if (toRead < 64) {
            return ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val bytes = ByteArray(toRead)
        return runCatching {
            RandomAccessFile(soFile, "r").use { raf -> raf.readFully(bytes) }
            inspectElf64PageAlignment(bytes)
        }.getOrElse {
            ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
    }

    /**
     * Pure JVM directory + permission evaluator for deterministic unit testing and live Android execution.
     */
    fun evaluate(
        kernelPageSizeBytes: Long,
        nativeLibDir: File?,
        requestedPermissions: Collection<String>,
        isPlayFlavor: Boolean,
    ): Android16RuntimeComplianceSnapshot {
        var totalSo = 0
        var alignedSo = 0
        val badNames = mutableListOf<String>()
        if (nativeLibDir != null && nativeLibDir.isDirectory) {
            nativeLibDir.listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".so", ignoreCase = true) }
                .sortedBy { it.name }
                .forEach { so ->
                    totalSo++
                    val res = inspectElfFile(so)
                    if (res.aligned16Kb) {
                        alignedSo++
                    } else {
                        badNames += so.name.take(48)
                    }
                }
        }
        val distinctPerms = requestedPermissions.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        val forbidden = distinctPerms.filter { it in FORBIDDEN_PLAY_PERMISSIONS }
        return Android16RuntimeComplianceSnapshot(
            kernelPageSizeBytes = kernelPageSizeBytes.coerceAtLeast(0L),
            totalNativeLibs = totalSo,
            aligned16KbLibs = alignedSo,
            misalignedLibNames = badNames,
            isPlayFlavor = isPlayFlavor,
            requestedPermissionsCount = distinctPerms.size,
            maxPlayPermissionsCap = MAX_PLAY_PERMISSIONS,
            forbiddenPermissionsFound = forbidden,
        )
    }

    /**
     * Live Android runtime probe (call off-main on `Dispatchers.IO`).
     */
    fun probeRuntime(
        context: Context,
        isPlayFlavor: Boolean,
    ): Android16RuntimeComplianceSnapshot {
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
        val nativeDir = runCatching {
            context.applicationInfo.nativeLibraryDir?.takeIf { it.isNotBlank() }?.let(::File)
        }.getOrNull()
        val perms: List<String> = runCatching {
            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            }
            pkgInfo.requestedPermissions?.toList().orEmpty()
        }.getOrDefault(emptyList())
        return evaluate(
            kernelPageSizeBytes = pageSize,
            nativeLibDir = nativeDir,
            requestedPermissions = perms,
            isPlayFlavor = isPlayFlavor,
        )
    }
}
