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
import java.util.zip.ZipEntry
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private fun ltrIso(token: String): String = "\u2066$token\u2069"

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
    /** NIST SP 800-38D single-key invocation cap matching native `Q4_AEAD_MAX_NONCE_COUNT`. */
    const val MAX_NONCE_COUNT: Long = 0xFFFFFFFFL
    const val MIN_ARTIFACT_KIND: Short = 1
    const val MAX_ARTIFACT_KIND: Short = 5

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
    val nativeEngineSyncStatus: String = "not_running",
    val nativeEngineShredConfirmed: Boolean = false,
) {
    fun formatRedactedReportLine(refreshMode: HorizonKvRefreshMode): String {
        val aeadLabel = if (aeadEnabled) "ON (AES-256-GCM ephemeral, Q4AE v1)" else "OFF"
        val shredPart = if (totalShredEvents > 0L) {
            val us = (lastShredElapsedNs.coerceAtLeast(0L) / 1000L)
            " | shreds=$totalShredEvents (last=${us}us, reason=$lastShredReason, purged=${lastPurgedFiles}f, engine=$nativeEngineSyncStatus)"
        } else {
            " | shreds=0 (0 ms crypto-shred armed, engine=$nativeEngineSyncStatus)"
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
        val engineSuffix = when (nativeEngineSyncStatus) {
            "shredded" -> if (isArabic) " · المحرك: مؤكد" else " · engine: shredded"
            "aead_disabled" -> if (isArabic) " · المحرك: AEAD معطّل" else " · engine: AEAD OFF"
            "http_failed" -> if (isArabic) " · المحرك: تعذر المزامنة" else " · engine: sync failed"
            else -> ""
        }
        val shredTxt = if (totalShredEvents > 0L) {
            val us = (lastShredElapsedNs.coerceAtLeast(0L) / 1000L)
            if (isArabic) {
                "تمزيق صفري: ${ltrIso(totalShredEvents.toString())} (${ltrIso("${us}µs")})$engineSuffix"
            } else {
                "Shreds: $totalShredEvents (${us}µs)$engineSuffix"
            }
        } else {
            if (isArabic) "جاهز للتمزيق الفوري (${ltrIso("0 ms")})" else "0 ms shred armed"
        }
        return if (isArabic) {
            val aeadPart = if (aeadEnabled) "${ltrIso("AEAD")} ${ltrIso(aeadTxt)}" else "${ltrIso("AEAD")} $aeadTxt"
            "${ltrIso(rLabel)} · $aeadPart · $shredTxt"
        } else {
            "$rLabel · AEAD $aeadTxt · $shredTxt"
        }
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
        if (shredded || nonceCounter < 0L || nonceCounter >= KvAeadContainerConstants.MAX_NONCE_COUNT) return null
        if (artifactKind !in KvAeadContainerConstants.MIN_ARTIFACT_KIND..KvAeadContainerConstants.MAX_ARTIFACT_KIND) return null
        if (generationId < 0L) return null
        val counter = nonceCounter++
        val nonce = ByteArray(KvAeadContainerConstants.NONCE_BYTES)
        System.arraycopy(nonceSalt, 0, nonce, 0, 4)
        // Exact wire parity with native src/q4_kv_aead.c (aead_wr_be64): big-endian 64-bit counter in nonce[4..11]
        ByteBuffer.wrap(nonce, 4, 8).order(ByteOrder.BIG_ENDIAN).putLong(counter)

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
     * Fails closed (`null`) on shredded session, epoch/flags/kind/generation mismatch, corrupt
     * header, or GCM tag tamper.
     */
    fun openContainer(
        container: ByteArray,
        callerAad: ByteArray = ByteArray(0),
        expectedArtifactKind: Short? = null,
        expectedGenerationId: Long? = null,
    ): ByteArray? = synchronized(lock) {
        if (shredded || container.size < KvAeadContainerConstants.HEADER_BYTES) return null
        val hb = ByteBuffer.wrap(container, 0, KvAeadContainerConstants.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val magic = hb.getInt(0)
        val version = hb.getShort(4)
        val artifactKind = hb.getShort(6)
        val flags = hb.getInt(8)
        val aadLen = hb.getInt(12)
        val generationId = hb.getLong(16)
        val ptLen = hb.getLong(24)
        val fileEpoch = hb.getInt(44)
        if (magic != KvAeadContainerConstants.MAGIC_Q4AE || version != KvAeadContainerConstants.FILE_VERSION) return null
        if (flags != 0) return null
        if (artifactKind !in KvAeadContainerConstants.MIN_ARTIFACT_KIND..KvAeadContainerConstants.MAX_ARTIFACT_KIND) return null
        if (expectedArtifactKind != null && artifactKind != expectedArtifactKind) return null
        if (generationId < 0L) return null
        if (expectedGenerationId != null && generationId != expectedGenerationId) return null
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
                    n.endsWith(".q4ph", ignoreCase = true) ||
                    n.contains(".q4ae.tmp", ignoreCase = true) ||
                    n.contains(".q4state.dlog.tmp", ignoreCase = true) ||
                    n.contains(".q4ph.tmp", ignoreCase = true)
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
                "في وضع الاستعداد · بانتظار ملخص ${ltrIso("[q4:perf]")} من المحرك"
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
                "تحذير مسار بطيء (${ltrIso(p)}): ${ltrIso("$on/$total")} نشط · ${ltrIso(degraded)}"
            } else {
                "Slow-path warning ($p): $on/$total ON · $degraded"
            }
        } else {
            if (isArabic) {
                "مسارات سريعة (${ltrIso(p)}): ${ltrIso("$on/$total")} نشط · 0 تراجع غير متوقع"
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
                    "rot_in_rej", "rot_in_reject", "rot_in_rejects" -> rotRej = v.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    "dmabuf_sync_fb", "dmabuf_sync_fallback", "dmabuf_sync_fallbacks" -> dmabufFb = v.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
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
         * Parses optional `"q4_perf"` JSON object and/or `"q4_perf_line"` string from `/health`
         * telemetry, merging both so structured anomaly counters from `"q4_perf"` are never
         * discarded when `"q4_perf_line"` is also present.
         */
        fun fromJsonObject(root: JSONObject): Q4PerfFastPathTelemetry {
            val line = root.optString("q4_perf_line", "").trim()
            val lineParsed = if (line.isNotEmpty()) parseLogLine(line) else null
            val nested = root.optJSONObject("q4_perf")
            if (nested == null) {
                return lineParsed ?: Q4PerfFastPathTelemetry()
            }
            val nestedLine = nested.optString("line", "").trim()
            val nestedLineParsed = if (nestedLine.isNotEmpty()) parseLogLine(nestedLine) else null
            val nestedPaths = LinkedHashMap<String, String>()
            val pathsObj = nested.optJSONObject("paths")
            if (pathsObj != null) {
                for (k in KNOWN_PATHS) {
                    if (pathsObj.has(k) && !pathsObj.isNull(k)) {
                        nestedPaths[k] = pathsObj.optString(k, "").trim().take(40)
                    }
                }
            } else {
                for (k in KNOWN_PATHS) {
                    if (nested.has(k) && !nested.isNull(k)) {
                        nestedPaths[k] = nested.optString(k, "").trim().take(40)
                    }
                }
            }
            val mergedPaths = LinkedHashMap<String, String>()
            nestedLineParsed?.let { mergedPaths.putAll(it.pathStates) }
            mergedPaths.putAll(nestedPaths)
            lineParsed?.let { mergedPaths.putAll(it.pathStates) }

            val nestedPillar = nested.optString("pillar", "").trim().lowercase(Locale.ROOT).take(16)
            val mergedPillar = (lineParsed?.pillar?.ifBlank { null })
                ?: nestedPillar.ifBlank { null }
                ?: nestedLineParsed?.pillar.orEmpty()

            val nestedScalar = nested.optLong("scalar_fallbacks", nested.optLong("scalar_fb", 0L)).coerceAtLeast(0L)
            val nestedTile32 = nested.optLong("tile32_scalar_fallbacks", nested.optLong("tile32_fb", 0L)).coerceAtLeast(0L)
            val nestedRotRej = nested.optLong(
                "rot_in_rejects",
                nested.optLong("rot_in_reject", nested.optLong("rot_in_rej", 0L)),
            ).coerceAtLeast(0L)
            val nestedDmabuf = nested.optLong(
                "dmabuf_sync_fallbacks",
                nested.optLong("dmabuf_sync_fallback", nested.optLong("dmabuf_sync_fb", 0L)),
            ).coerceAtLeast(0L)

            return Q4PerfFastPathTelemetry(
                pillar = mergedPillar,
                pathStates = mergedPaths,
                strictFastPath = (lineParsed?.strictFastPath == true) ||
                    (nestedLineParsed?.strictFastPath == true) ||
                    nested.optBoolean("strict", nested.optBoolean("strict_fastpath", false)),
                hasWarnPrefix = (lineParsed?.hasWarnPrefix == true) ||
                    (nestedLineParsed?.hasWarnPrefix == true) ||
                    nested.optBoolean("warn", nested.optBoolean("has_unexpected_slowpath", false)),
                scalarFallbacks = maxOf(lineParsed?.scalarFallbacks ?: 0L, nestedLineParsed?.scalarFallbacks ?: 0L, nestedScalar),
                tile32ScalarFallbacks = maxOf(lineParsed?.tile32ScalarFallbacks ?: 0L, nestedLineParsed?.tile32ScalarFallbacks ?: 0L, nestedTile32),
                rotInRejects = maxOf(lineParsed?.rotInRejects ?: 0L, nestedLineParsed?.rotInRejects ?: 0L, nestedRotRej),
                dmabufSyncFallbacks = maxOf(lineParsed?.dmabufSyncFallbacks ?: 0L, nestedLineParsed?.dmabufSyncFallbacks ?: 0L, nestedDmabuf),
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
    val inspectedFromApk: Boolean = false,
) {
    /** Fail-closed: requires at least 1 inspected native `.so` (`0/0` NEVER vacuously passes!). */
    val allNativeLibs16KbAligned: Boolean
        get() = totalNativeLibs > 0 && misalignedLibNames.isEmpty() && aligned16KbLibs == totalNativeLibs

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
        val sourceTag = if (inspectedFromApk) "apk" else "dir"
        val elfStatus = when {
            totalNativeLibs <= 0 -> "FAIL (0/0 native libs found)"
            allNativeLibs16KbAligned -> "PASS ($aligned16KbLibs/$totalNativeLibs PT_LOAD>=16KB, src=$sourceTag)"
            else -> "FAIL ($aligned16KbLibs/$totalNativeLibs, src=$sourceTag, bad=${misalignedLibNames.joinToString(",")})"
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
            "توافق ${ltrIso("Android 16")} (${ltrIso(okBadge)}): صفحة ${ltrIso("${pageKb}KB")} · مكتبات ${ltrIso("16KB")} (${ltrIso("$aligned16KbLibs/$totalNativeLibs")}) · أذونات ${ltrIso(requestedPermissionsCount.toString())} (محظور=${ltrIso(forbiddenPermissionsFound.size.toString())})"
        } else {
            "Android 16 Check ($okBadge): ${pageKb}KB page · 16KB ELF ($aligned16KbLibs/$totalNativeLibs) · perms=$requestedPermissionsCount (forbidden=${forbiddenPermissionsFound.size})"
        }
    }
}

/**
 * Clean-room runtime diagnostic probe checking:
 * 1. Process kernel page size (`Os.sysconf(_SC_PAGESIZE)` -> `4096 B` or `16384 B`).
 * 2. Every ELF64 `.so` in `applicationInfo.nativeLibraryDir` OR (when `extractNativeLibs="false"` /
 *    `useLegacyPackaging = false` leaves `nativeLibraryDir` empty) inside `sourceDir` +
 *    `splitSourceDirs` APKs (`lib/<abi>/<name>.so` uncompressed `STORED`, ZIP data offset `% 16384 == 0`,
 *    and every ELF64 `PT_LOAD` `p_align` power-of-2 `>= 16 KB` with `(p_offset % 16KB) == (p_vaddr % 16KB)`).
 * 3. Live requested permissions against Harmony's exact Google Play ceiling (`PLAY_PERMS <= 12`,
 *    `FORBIDDEN_PERMS == 0` matching `.github/workflows/android-ci.yml`).
 */
object Android16RuntimeComplianceProbe {
    const val PAGE_SIZE_16KB: Long = 16_384L
    const val MAX_PLAY_PERMISSIONS: Int = 12
    private const val ELF_PT_LOAD: Int = 1
    private const val MAX_PHDR_COUNT: Int = 512
    private const val MAX_PHDR_TABLE_BYTES: Int = 256 * 1024
    private const val ZIP_EOCD_SIG: Int = 0x06054b50
    private const val ZIP_CD_SIG: Int = 0x02014b50
    private const val ZIP_LFH_SIG: Int = 0x04034b50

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

    private data class Elf64PhdrMeta(
        val ePhoff: Long,
        val ePhentsize: Int,
        val ePhnum: Int,
        val tableBytes: Int,
    )

    private fun isPowerOfTwo(v: Long): Boolean = v > 0L && (v and (v - 1L)) == 0L

    private fun parseElf64HeaderMeta(ehdrBytes: ByteArray): Elf64PhdrMeta? {
        if (ehdrBytes.size < 64) return null
        val isElf = ehdrBytes[0] == 0x7F.toByte() &&
            ehdrBytes[1] == 'E'.code.toByte() &&
            ehdrBytes[2] == 'L'.code.toByte() &&
            ehdrBytes[3] == 'F'.code.toByte()
        if (!isElf || ehdrBytes[4] != 2.toByte() || ehdrBytes[5] != 1.toByte()) return null
        val bb = ByteBuffer.wrap(ehdrBytes, 0, 64).order(ByteOrder.LITTLE_ENDIAN)
        val ePhoff = bb.getLong(32)
        val ePhentsize = bb.getShort(54).toInt() and 0xFFFF
        val ePhnum = bb.getShort(56).toInt() and 0xFFFF
        if (ePhoff < 0L || ePhentsize < 56 || ePhnum <= 0 || ePhnum > MAX_PHDR_COUNT) return null
        val tableBytesLong = ePhentsize.toLong() * ePhnum.toLong()
        if (tableBytesLong <= 0L || tableBytesLong > MAX_PHDR_TABLE_BYTES.toLong()) return null
        return Elf64PhdrMeta(
            ePhoff = ePhoff,
            ePhentsize = ePhentsize,
            ePhnum = ePhnum,
            tableBytes = tableBytesLong.toInt(),
        )
    }

    private fun inspectElf64ProgramHeaders(
        phdrBytes: ByteArray,
        ePhentsize: Int,
        ePhnum: Int,
    ): ElfAlignmentResult {
        val needed = ePhentsize.toLong() * ePhnum.toLong()
        if (phdrBytes.size.toLong() < needed) {
            return ElfAlignmentResult(isElf64 = true, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val bb = ByteBuffer.wrap(phdrBytes).order(ByteOrder.LITTLE_ENDIAN)
        val aligns = ArrayList<Long>(ePhnum)
        var allCongruent = true
        val pageMask = PAGE_SIZE_16KB - 1L
        for (i in 0 until ePhnum) {
            val off = i * ePhentsize
            val pType = bb.getInt(off)
            if (pType == ELF_PT_LOAD) {
                val pOffset = bb.getLong(off + 8)
                val pVaddr = bb.getLong(off + 16)
                val pAlign = bb.getLong(off + 48)
                aligns += pAlign
                if ((pOffset and pageMask) != (pVaddr and pageMask)) {
                    allCongruent = false
                }
            }
        }
        val ok = aligns.isNotEmpty() &&
            allCongruent &&
            aligns.all { it >= PAGE_SIZE_16KB && isPowerOfTwo(it) }
        return ElfAlignmentResult(isElf64 = true, aligned16Kb = ok, ptLoadAlignments = aligns)
    }

    /**
     * Pure JVM ELF64 `PT_LOAD` parser verifying every loadable segment has power-of-2
     * `p_align >= 0x4000` (`16 KB`) AND `(p_offset % 0x4000) == (p_vaddr % 0x4000)`.
     */
    fun inspectElf64PageAlignment(headerBytes: ByteArray): ElfAlignmentResult {
        if (headerBytes.size < 64) {
            return ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val isElf = headerBytes[0] == 0x7F.toByte() &&
            headerBytes[1] == 'E'.code.toByte() &&
            headerBytes[2] == 'L'.code.toByte() &&
            headerBytes[3] == 'F'.code.toByte()
        if (!isElf || headerBytes[4] != 2.toByte() || headerBytes[5] != 1.toByte()) {
            return ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val meta = parseElf64HeaderMeta(headerBytes)
            ?: return ElfAlignmentResult(isElf64 = true, aligned16Kb = false, ptLoadAlignments = emptyList())
        if (meta.ePhoff > headerBytes.size.toLong() || meta.ePhoff > headerBytes.size.toLong() - meta.tableBytes.toLong()) {
            return ElfAlignmentResult(isElf64 = true, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val phdrSlice = headerBytes.copyOfRange(meta.ePhoff.toInt(), meta.ePhoff.toInt() + meta.tableBytes)
        return inspectElf64ProgramHeaders(phdrSlice, meta.ePhentsize, meta.ePhnum)
    }

    private fun inspectElfFromRaf(raf: RandomAccessFile, baseOffset: Long, regionLength: Long): ElfAlignmentResult {
        if (baseOffset < 0L || regionLength < 64L || baseOffset > raf.length() - 64L) {
            return ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val ehdr = ByteArray(64)
        raf.seek(baseOffset)
        raf.readFully(ehdr)
        val isElf = ehdr[0] == 0x7F.toByte() &&
            ehdr[1] == 'E'.code.toByte() &&
            ehdr[2] == 'L'.code.toByte() &&
            ehdr[3] == 'F'.code.toByte()
        if (!isElf || ehdr[4] != 2.toByte() || ehdr[5] != 1.toByte()) {
            return ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val meta = parseElf64HeaderMeta(ehdr)
            ?: return ElfAlignmentResult(isElf64 = true, aligned16Kb = false, ptLoadAlignments = emptyList())
        if (meta.ePhoff > regionLength - meta.tableBytes.toLong()) {
            return ElfAlignmentResult(isElf64 = true, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val phdrPos = baseOffset + meta.ePhoff
        if (phdrPos < baseOffset || phdrPos > raf.length() - meta.tableBytes.toLong()) {
            return ElfAlignmentResult(isElf64 = true, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        val phdrs = ByteArray(meta.tableBytes)
        raf.seek(phdrPos)
        raf.readFully(phdrs)
        return inspectElf64ProgramHeaders(phdrs, meta.ePhentsize, meta.ePhnum)
    }

    /**
     * Seeks directly to `e_phoff` (never truncating at 64 KiB) to validate ELF64 `PT_LOAD`
     * power-of-2 `>= 16 KB` alignment and offset/vaddr congruence.
     */
    fun inspectElfFile(soFile: File): ElfAlignmentResult {
        if (!soFile.isFile || !soFile.canRead() || soFile.length() < 64L) {
            return ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
        return runCatching {
            RandomAccessFile(soFile, "r").use { raf ->
                inspectElfFromRaf(raf, baseOffset = 0L, regionLength = raf.length())
            }
        }.getOrElse {
            ElfAlignmentResult(isElf64 = false, aligned16Kb = false, ptLoadAlignments = emptyList())
        }
    }

    private data class ApkSoEntryResult(
        val libName: String,
        val aligned16Kb: Boolean,
    )

    /**
     * Inspects `lib/<abi>/<name>.so` directly inside APK/split-APK ZIP archives when
     * `extractNativeLibs="false"` (`useLegacyPackaging = false`) leaves `nativeLibraryDir` empty.
     * Verifies BOTH uncompressed `STORED` 16 KB ZIP data-offset alignment (`dataOffset % 16384 == 0`)
     * AND ELF64 `PT_LOAD` 16 KB alignment + congruence.
     */
    private fun inspectApkArchiveNativeLibs(
        apkFile: File,
        preferredAbis: List<String>,
    ): List<ApkSoEntryResult> {
        if (!apkFile.isFile || !apkFile.canRead() || apkFile.length() < 22L) return emptyList()
        return runCatching {
            RandomAccessFile(apkFile, "r").use { raf ->
                val fileLen = raf.length()
                val tailLen = minOf(fileLen, 65_535L + 22L).toInt()
                val tailStart = fileLen - tailLen
                val tail = ByteArray(tailLen)
                raf.seek(tailStart)
                raf.readFully(tail)
                val tailBb = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)

                var eocdIdx = -1
                for (i in tailLen - 22 downTo 0) {
                    if (tailBb.getInt(i) == ZIP_EOCD_SIG) {
                        val commentLen = tailBb.getShort(i + 20).toInt() and 0xFFFF
                        if (i + 22 + commentLen == tailLen) {
                            eocdIdx = i
                            break
                        }
                    }
                }
                if (eocdIdx < 0) return@use emptyList()

                val cdEntries = tailBb.getShort(eocdIdx + 10).toInt() and 0xFFFF
                val cdSize = tailBb.getInt(eocdIdx + 12).toLong() and 0xFFFFFFFFL
                val cdOffset = tailBb.getInt(eocdIdx + 16).toLong() and 0xFFFFFFFFL
                if (cdEntries <= 0 || cdSize <= 0L || cdSize > 32L * 1024L * 1024L ||
                    cdOffset < 0L || cdOffset + cdSize > fileLen
                ) {
                    return@use emptyList()
                }

                val cdBuf = ByteArray(cdSize.toInt())
                raf.seek(cdOffset)
                raf.readFully(cdBuf)
                val cdBb = ByteBuffer.wrap(cdBuf).order(ByteOrder.LITTLE_ENDIAN)

                data class RawZipSo(
                    val abi: String,
                    val libName: String,
                    val method: Int,
                    val uncompSize: Long,
                    val localHeaderOffset: Long,
                )

                val discovered = mutableListOf<RawZipSo>()
                var pos = 0
                var seen = 0
                while (seen < cdEntries && pos + 46 <= cdBuf.size) {
                    if (cdBb.getInt(pos) != ZIP_CD_SIG) break
                    val method = cdBb.getShort(pos + 10).toInt() and 0xFFFF
                    val uncompSize = cdBb.getInt(pos + 24).toLong() and 0xFFFFFFFFL
                    val fnameLen = cdBb.getShort(pos + 28).toInt() and 0xFFFF
                    val extraLen = cdBb.getShort(pos + 30).toInt() and 0xFFFF
                    val commentLen = cdBb.getShort(pos + 32).toInt() and 0xFFFF
                    val localHdrOff = cdBb.getInt(pos + 42).toLong() and 0xFFFFFFFFL
                    val nextPos = pos + 46 + fnameLen + extraLen + commentLen
                    if (nextPos > cdBuf.size) break
                    val entryName = String(cdBuf, pos + 46, fnameLen, Charsets.UTF_8)
                    if (entryName.startsWith("lib/") && entryName.endsWith(".so", ignoreCase = true)) {
                        val parts = entryName.split('/')
                        if (parts.size == 3 && parts[1].isNotEmpty() && parts[2].isNotEmpty()) {
                            discovered += RawZipSo(
                                abi = parts[1],
                                libName = parts[2],
                                method = method,
                                uncompSize = uncompSize,
                                localHeaderOffset = localHdrOff,
                            )
                        }
                    }
                    pos = nextPos
                    seen++
                }
                if (discovered.isEmpty()) return@use emptyList()

                val targetAbi = preferredAbis.firstOrNull { abi -> discovered.any { it.abi == abi } }
                    ?: discovered.first().abi
                val lfh = ByteArray(30)
                val lfhBb = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN)
                discovered
                    .filter { it.abi == targetAbi }
                    .sortedBy { it.libName }
                    .map { item ->
                        if (item.method != ZipEntry.STORED) {
                            return@map ApkSoEntryResult(libName = item.libName, aligned16Kb = false)
                        }
                        if (item.localHeaderOffset < 0L || item.localHeaderOffset > fileLen - 30L) {
                            return@map ApkSoEntryResult(libName = item.libName, aligned16Kb = false)
                        }
                        raf.seek(item.localHeaderOffset)
                        raf.readFully(lfh)
                        if (lfhBb.getInt(0) != ZIP_LFH_SIG) {
                            return@map ApkSoEntryResult(libName = item.libName, aligned16Kb = false)
                        }
                        val lfNameLen = lfhBb.getShort(26).toInt() and 0xFFFF
                        val lfExtraLen = lfhBb.getShort(28).toInt() and 0xFFFF
                        val dataOffset = item.localHeaderOffset + 30L + lfNameLen.toLong() + lfExtraLen.toLong()
                        val zipAligned = (dataOffset % PAGE_SIZE_16KB == 0L)
                        val elfRes = inspectElfFromRaf(raf, baseOffset = dataOffset, regionLength = item.uncompSize)
                        ApkSoEntryResult(
                            libName = item.libName,
                            aligned16Kb = zipAligned && elfRes.aligned16Kb,
                        )
                    }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Pure JVM directory/APK + permission evaluator for deterministic unit testing and live Android execution.
     */
    fun evaluate(
        kernelPageSizeBytes: Long,
        nativeLibDir: File?,
        requestedPermissions: Collection<String>,
        isPlayFlavor: Boolean,
        apkFiles: Collection<File> = emptyList(),
        preferredAbis: List<String> = listOf("arm64-v8a"),
    ): Android16RuntimeComplianceSnapshot {
        var totalSo = 0
        var alignedSo = 0
        var fromApk = false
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
        // When extractNativeLibs="false" (useLegacyPackaging = false), nativeLibraryDir has 0 .so
        // files: inspect uncompressed 16 KB-aligned lib/<abi>/*.so directly inside source/split APKs.
        if (totalSo == 0 && apkFiles.isNotEmpty()) {
            val seenNames = LinkedHashSet<String>()
            val effectiveAbis = preferredAbis.filter { it.isNotBlank() }.ifEmpty { listOf("arm64-v8a") }
            for (apk in apkFiles.distinctBy { it.absolutePath }) {
                val apkEntries = inspectApkArchiveNativeLibs(apk, effectiveAbis)
                for (entry in apkEntries) {
                    if (!seenNames.add(entry.libName)) continue
                    fromApk = true
                    totalSo++
                    if (entry.aligned16Kb) {
                        alignedSo++
                    } else {
                        badNames += entry.libName.take(48)
                    }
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
            inspectedFromApk = fromApk,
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
        val appInfo = runCatching { context.applicationInfo }.getOrNull()
        val nativeDir = appInfo?.nativeLibraryDir?.takeIf { it.isNotBlank() }?.let(::File)
        val apkFiles = buildList {
            appInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            appInfo?.splitSourceDirs?.forEach { splitPath ->
                if (!splitPath.isNullOrBlank()) add(File(splitPath))
            }
        }
        val supportedAbis = runCatching { Build.SUPPORTED_ABIS?.toList().orEmpty() }.getOrDefault(emptyList())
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
            apkFiles = apkFiles,
            preferredAbis = supportedAbis.ifEmpty { listOf("arm64-v8a") },
        )
    }
}
