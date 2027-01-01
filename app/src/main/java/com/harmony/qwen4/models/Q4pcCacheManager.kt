// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import android.content.Context
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Android 16 Background-Safe `.q4state` v2 / `Q4PC` Prefix Cache Manager.
 *
 * Architectural & Play-Store Survival Guarantees:
 * - Relocates persistent `.q4state` v2 snapshots from volatile `cacheDir/q4state/` to
 *   `noBackupFilesDir/q4pc_v2/` (immune to Android 16 sudden `cacheDir` wipes, zero Cloud Backup).
 * - Keeps `cacheDir/handoff_suspend.q4state` strictly ephemeral for `:engine <-> :image` handoffs.
 * - Default-ON gated on `StatFs.availableBytes >= 4 GiB` with storage-tiered LRU budget
 *   (`1024 MiB` on `<= 128 GB` phones, `2048 MiB` on `>= 256 GB` phones).
 * - Dynamic `StatFs` backpressure: `< 3 GiB` free -> shrinks cap to `256 MiB`;
 *   `< 1.5 GiB` free -> pauses disk writes & evicts non-pinned slots cleanly.
 * - Binary `Q4ST`/`Q4PC` header validation (`model_fp_sha256` at exact byte offset `112` matching
 *   C11 `q4_pc_hdr_t`) automatically purges stale checkpoints across trunk upgrades (`V4 -> V5-A`).
 * - Strict Incognito Zero-Disk Invariance: `isIncognito == true` NEVER writes to `noBackupFilesDir/q4pc_v2/`.
 * - Always executed inside `:engine` Foreground Service (`HarmonyEngineService`), never UI `Activity.onStop`.
 */
object Q4pcCacheManager {

    const val CANONICAL_SUBDIR = "q4pc_v2"
    const val LEGACY_CACHE_SUBDIR = "q4state"
    const val LEGACY_PREFIX_CACHE_SUBDIR = "models/prefix_cache"

    // Exact C11 q4_pc_hdr_t & PR #307 HorizonKV v0.5.1 / AEAD binary constants
    const val MAGIC_Q4PC: Int = 0x43503451 // "Q4PC" LE
    const val MAGIC_Q4ST: Int = 0x54533451 // "Q4ST" LE
    const val MAGIC_Q4AE: Int = 0x45413451 // "Q4AE" LE (PR #307 AES-256-GCM at-rest container)
    const val MAGIC_Q4DL: Int = 0x4C443451 // "Q4DL" LE (PR #307 .q4state.dlog append-only delta log)
    const val MAGIC_Q4PH: Int = 0x48503451 // "Q4PH" LE (PR #307 HorizonKV session phase manifest)
    const val VERSION_Q4PC: Int = 1
    const val VERSION_Q4ST: Int = 2
    const val HEADER_BYTES: Int = 4096
    const val MODEL_FP_OFFSET: Int = 112
    const val MODEL_FP_LEN: Int = 32
    const val MIN_HEADER_READ_BYTES: Int = MODEL_FP_OFFSET + MODEL_FP_LEN

    // Storage tiers & StatFs backpressure thresholds
    const val STORAGE_TIER_256GB_THRESHOLD_BYTES: Long = 180L * 1024L * 1024L * 1024L
    const val DEFAULT_CAP_128GB_MB: Int = 1024
    const val DEFAULT_CAP_256GB_MB: Int = 2048
    const val BACKPRESSURE_SHRUNK_CAP_MB: Int = 256
    const val MIN_FREE_DEFAULT_ON_BYTES: Long = 4L * 1024L * 1024L * 1024L
    const val BACKPRESSURE_SHRINK_FREE_BYTES: Long = 3L * 1024L * 1024L * 1024L
    const val BACKPRESSURE_PAUSE_FREE_BYTES: Long = 1536L * 1024L * 1024L // 1.5 GiB
    const val TTL_MS: Long = 14L * 24L * 60L * 60L * 1000L
    const val DEFAULT_LIVE_ORPHAN_TMP_GRACE_MS: Long = 5L * 60L * 1000L
    const val STORAGE_STATS_UNKNOWN: Long = -1L

    private const val MIB: Long = 1024L * 1024L
    private val activeTempPaths = ConcurrentHashMap.newKeySet<String>()

    private data class SurvivorSnapshot(
        val file: File,
        val name: String,
        val isPinned: Boolean,
        val lastModified: Long,
        val length: Long,
    )

    private fun canonicalKey(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

    internal fun registerActiveTempFileForTest(file: File) {
        activeTempPaths.add(canonicalKey(file))
    }

    internal fun unregisterActiveTempFileForTest(file: File) {
        activeTempPaths.remove(canonicalKey(file))
    }

    data class CacheBudgetDecision(
        val effectiveEnabled: Boolean,
        val pauseDiskWrites: Boolean,
        val maxBytes: Long,
        val maxMb: Int,
    )

    data class LegacyCleanupReport(
        val deletedFiles: Int,
        val bytesFreed: Long,
    )

    data class MaintenanceReport(
        val deletedOrphans: Int,
        val deletedExpired: Int,
        val deletedFpMismatch: Int,
        val deletedLru: Int,
        val bytesFreed: Long,
        val remainingFiles: Int,
        val remainingBytes: Long,
        val pauseDiskWrites: Boolean,
        val effectiveCapBytes: Long,
    ) {
        val totalDeleted: Int
            get() = deletedOrphans + deletedExpired + deletedFpMismatch + deletedLru
    }

    /**
     * Returns the canonical persistent `.q4state` v2 directory (`<noBackupFilesDir>/q4pc_v2`).
     * Intentionally lazy: does NOT create the directory on disk until actually written.
     */
    fun canonicalCacheDir(context: Context): File =
        File(context.noBackupFilesDir, CANONICAL_SUBDIR)

    fun canonicalCacheDir(noBackupFilesDir: File): File =
        File(noBackupFilesDir, CANONICAL_SUBDIR)

    /**
     * Resolves storage-tiered base cap: `1024 MiB` on `<= 128 GB` devices, `2048 MiB` on `>= 256 GB` devices.
     */
    fun baseCapMbForTotalStorage(totalStorageBytes: Long): Int =
        if (totalStorageBytes in 1L until STORAGE_TIER_256GB_THRESHOLD_BYTES) {
            DEFAULT_CAP_128GB_MB
        } else {
            DEFAULT_CAP_256GB_MB
        }

    /**
     * Evaluates effective cache enablement & byte cap under live `StatFs` storage pressure and Incognito mode.
     */
    fun resolveBudget(
        prefEnabled: Boolean,
        availableBytes: Long,
        totalStorageBytes: Long,
        isIncognito: Boolean = false,
        requireDefaultOnFreeFloor: Boolean = false,
    ): CacheBudgetDecision {
        if (isIncognito || !prefEnabled) {
            return CacheBudgetDecision(
                effectiveEnabled = false,
                pauseDiskWrites = true,
                maxBytes = 0L,
                maxMb = 0,
            )
        }
        val baseMb = baseCapMbForTotalStorage(totalStorageBytes)
        if (availableBytes < 0L) {
            // StatFs unavailable (STORAGE_STATS_UNKNOWN sentinel): fall back safely to base cap.
            // Note: availableBytes == 0L is a real full disk and MUST pause writes below!
            return CacheBudgetDecision(
                effectiveEnabled = true,
                pauseDiskWrites = false,
                maxBytes = baseMb.toLong() * MIB,
                maxMb = baseMb,
            )
        }
        if (availableBytes < BACKPRESSURE_PAUSE_FREE_BYTES) {
            return CacheBudgetDecision(
                effectiveEnabled = false,
                pauseDiskWrites = true,
                maxBytes = 0L,
                maxMb = 0,
            )
        }
        // Check default-ON 4 GiB free floor BEFORE 3 GiB shrink tier so the budget stays strictly monotonic!
        if (requireDefaultOnFreeFloor && availableBytes < MIN_FREE_DEFAULT_ON_BYTES) {
            return CacheBudgetDecision(
                effectiveEnabled = false,
                pauseDiskWrites = true,
                maxBytes = 0L,
                maxMb = 0,
            )
        }
        if (availableBytes < BACKPRESSURE_SHRINK_FREE_BYTES) {
            val shrunkMb = minOf(baseMb, BACKPRESSURE_SHRUNK_CAP_MB)
            return CacheBudgetDecision(
                effectiveEnabled = true,
                pauseDiskWrites = false,
                maxBytes = shrunkMb.toLong() * MIB,
                maxMb = shrunkMb,
            )
        }
        return CacheBudgetDecision(
            effectiveEnabled = true,
            pauseDiskWrites = false,
            maxBytes = baseMb.toLong() * MIB,
            maxMb = baseMb,
        )
    }

    /**
     * Reads `(availableBytes, totalBytes)` for [path] using `StatFs`, returning
     * `(STORAGE_STATS_UNKNOWN, STORAGE_STATS_UNKNOWN)` (`-1L, -1L`) on error so a genuinely full
     * disk (`0L` free) is never confused with unavailable `StatFs`.
     */
    fun queryStorageStats(path: File): Pair<Long, Long> = runCatching {
        val target = if (path.exists()) path else (path.parentFile ?: path)
        val sf = StatFs(target.absolutePath)
        sf.availableBytes to sf.totalBytes
    }.getOrDefault(STORAGE_STATS_UNKNOWN to STORAGE_STATS_UNKNOWN)

    /**
     * Reads `model_fp_sha256[32]` at exact offset `112` from a `Q4ST` (v2) or `Q4PC` (v1) binary file.
     * Returns a lowercase 64-char hex string, or `null` if the file is truncated or has invalid magic.
     */
    fun readModelFpSha256Hex(file: File): String? {
        if (!file.isFile || file.length() < MIN_HEADER_READ_BYTES.toLong()) return null
        return runCatching {
            val buf = ByteArray(MIN_HEADER_READ_BYTES)
            RandomAccessFile(file, "r").use { raf ->
                raf.readFully(buf)
            }
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val magic = bb.getInt(0)
            if (magic != MAGIC_Q4ST && magic != MAGIC_Q4PC) return@runCatching null
            val sb = StringBuilder(MODEL_FP_LEN * 2)
            for (i in 0 until MODEL_FP_LEN) {
                sb.append(String.format("%02x", buf[MODEL_FP_OFFSET + i].toInt() and 0xFF))
            }
            sb.toString()
        }.getOrNull()
    }

    /**
     * One-time cleanup of legacy `<cacheDir>/q4state/` and `<noBackupFilesDir>/models/prefix_cache/` `.q4pc`
     * directories after migrating persistent snapshots to `noBackupFilesDir/q4pc_v2/`.
     * Leaves any non-cache user files untouched.
     */
    fun migrateAndCleanLegacyCaches(
        noBackupFilesDir: File,
        cacheDir: File,
    ): LegacyCleanupReport {
        var deleted = 0
        var freed = 0L

        val legacyQ4State = File(cacheDir, LEGACY_CACHE_SUBDIR)
        if (legacyQ4State.isDirectory) {
            legacyQ4State.listFiles()?.forEach { f ->
                if (f.isFile && isStateOrPrefixArtifact(f.name)) {
                    val sz = f.length()
                    if (f.delete()) {
                        deleted++
                        freed += sz
                    }
                }
            }
            if (legacyQ4State.listFiles()?.isEmpty() == true) {
                runCatching { legacyQ4State.delete() }
            }
        }

        val legacyPrefix = File(noBackupFilesDir, LEGACY_PREFIX_CACHE_SUBDIR)
        if (legacyPrefix.isDirectory) {
            legacyPrefix.listFiles()?.forEach { f ->
                if (f.isFile && isStateOrPrefixArtifact(f.name)) {
                    val sz = f.length()
                    if (f.delete()) {
                        deleted++
                        freed += sz
                    }
                }
            }
            if (legacyPrefix.listFiles()?.isEmpty() == true) {
                runCatching { legacyPrefix.delete() }
            }
        }

        // Sweep any crashed ephemeral handoff temp siblings inside cacheDir (never touches active non-tmp suspend file)
        cacheDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("handoff_suspend.q4state.tmp")) {
                val sz = f.length()
                if (f.delete()) {
                    deleted++
                    freed += sz
                }
            }
        }

        return LegacyCleanupReport(deletedFiles = deleted, bytesFreed = freed)
    }

    /**
     * Executes deterministic maintenance inside `noBackupFilesDir/q4pc_v2/`:
     * 1. Sweeps orphan `*.tmp` / `*.tmp.*` files left by killed/crashed writes.
     * 2. Purges entries older than 14 days (`TTL_MS`).
     * 3. Purges entries whose `Q4ST`/`Q4PC` header `model_fp_sha256` != [activeModelFpSha256Hex]
     *    (automatic space reclaim across `V4 -> V5-A` trunk upgrades!).
     * 4. Applies dynamic `StatFs` backpressure (`< 3 GiB` -> `256 MiB`, `< 1.5 GiB` -> evict non-pinned slots)
     *    and LRU-evicts oldest-accessed snapshots down to the effective byte budget.
     */
    fun maintainCacheDir(
        q4pcDir: File,
        activeModelFpSha256Hex: String = "",
        availableBytes: Long = Long.MAX_VALUE,
        totalStorageBytes: Long = 256L * 1024L * 1024L * 1024L,
        nowMs: Long = System.currentTimeMillis(),
        pinnedSlotPrefix: String = "l0_sticky",
        activeSessionEpoch: Long? = null,
        orphanTmpGraceMs: Long = DEFAULT_LIVE_ORPHAN_TMP_GRACE_MS,
    ): MaintenanceReport {
        val budget = resolveBudget(
            prefEnabled = true,
            availableBytes = availableBytes,
            totalStorageBytes = totalStorageBytes,
            isIncognito = false,
        )
        if (!q4pcDir.isDirectory) {
            return MaintenanceReport(
                deletedOrphans = 0,
                deletedExpired = 0,
                deletedFpMismatch = 0,
                deletedLru = 0,
                bytesFreed = 0L,
                remainingFiles = 0,
                remainingBytes = 0L,
                pauseDiskWrites = budget.pauseDiskWrites,
                effectiveCapBytes = budget.maxBytes,
            )
        }

        var deletedOrphans = 0
        var deletedExpired = 0
        var deletedFpMismatch = 0
        var deletedLru = 0
        var bytesFreed = 0L

        val activeFpNorm = activeModelFpSha256Hex.trim().lowercase()
        val enforceFp = activeFpNorm.length == 64
        val survivors = mutableListOf<File>()

        for (f in q4pcDir.listFiles().orEmpty()) {
            if (!f.isFile) continue
            val name = f.name
            if (isOrphanTempName(name)) {
                // Never delete an in-flight writeAtomicSnapshot() temp file, and during live sessions
                // apply an age grace window before sweeping external `.tmp` files (#241.3).
                if (canonicalKey(f) in activeTempPaths) {
                    continue
                }
                if (activeSessionEpoch != null && orphanTmpGraceMs > 0L) {
                    val tmpAgeMs = nowMs - f.lastModified()
                    if (tmpAgeMs < orphanTmpGraceMs) {
                        continue
                    }
                }
                val sz = f.length()
                if (f.delete()) {
                    deletedOrphans++
                    bytesFreed += sz
                }
                continue
            }
            if (!isStateSnapshotName(name)) continue

            // 14-day TTL sweep
            val ageMs = nowMs - f.lastModified()
            if (ageMs > TTL_MS) {
                val sz = f.length()
                if (f.delete()) {
                    deletedExpired++
                    bytesFreed += sz
                }
                continue
            }

            // Trunk fingerprint mismatch & corrupt/truncated header purge (V4 -> V5-A upgrade auto-reclaim).
            // Validate PR #307 AEAD / Delta-Log / Phase-Manifest headers strictly:
            // - Prior-process ephemeral `.q4ae` files are permanently undecryptable -> purge immediately.
            // - 4-byte truncated/corrupt files are NEVER preserved.
            if (isValidRetainableV42Artifact(f, activeSessionEpoch)) {
                survivors += f
                continue
            }
            if (name.endsWith(".q4ae", ignoreCase = true) ||
                name.endsWith(".q4state.dlog", ignoreCase = true) ||
                name.endsWith(".q4ph", ignoreCase = true)
            ) {
                val sz = f.length()
                if (f.delete()) {
                    deletedFpMismatch++
                    bytesFreed += sz
                }
                continue
            }
            val fileFp = readModelFpSha256Hex(f)
            if (fileFp == null || (enforceFp && fileFp != activeFpNorm)) {
                val sz = f.length()
                if (f.delete()) {
                    deletedFpMismatch++
                    bytesFreed += sz
                }
                continue
            }

            survivors += f
        }

        // Dynamic backpressure & LRU eviction
        val isPinned: (File) -> Boolean = { file ->
            pinnedSlotPrefix.isNotBlank() && file.name.startsWith(pinnedSlotPrefix, ignoreCase = true)
        }

        if (budget.pauseDiskWrites) {
            // < 1.5 GiB free: evict every non-pinned slot cleanly
            val iter = survivors.iterator()
            while (iter.hasNext()) {
                val f = iter.next()
                if (!isPinned(f)) {
                    val sz = f.length()
                    if (f.delete()) {
                        deletedLru++
                        bytesFreed += sz
                        iter.remove()
                    }
                }
            }
        } else {
            var totalBytes = survivors.sumOf { it.length() }
            if (totalBytes > budget.maxBytes) {
                // Snapshot lastModified/length once BEFORE TimSort so concurrent mtime updates
                // can never violate the comparator's strict weak ordering contract (#241.3).
                val evictionOrder = survivors.map { f ->
                    SurvivorSnapshot(
                        file = f,
                        name = f.name,
                        isPinned = isPinned(f),
                        lastModified = f.lastModified(),
                        length = f.length(),
                    )
                }.sortedWith(
                    compareBy<SurvivorSnapshot> { it.isPinned }
                        .thenBy { it.lastModified }
                        .thenBy { it.name },
                )
                val evictedSet = HashSet<String>()
                for (snap in evictionOrder) {
                    if (totalBytes <= budget.maxBytes) break
                    val sz = snap.file.length().coerceAtLeast(0L)
                    if (snap.file.delete()) {
                        deletedLru++
                        bytesFreed += sz
                        totalBytes = (totalBytes - sz).coerceAtLeast(0L)
                        evictedSet += snap.name
                    }
                }
                survivors.removeAll { it.name in evictedSet }
            }
        }

        val remBytes = survivors.sumOf { it.length() }
        return MaintenanceReport(
            deletedOrphans = deletedOrphans,
            deletedExpired = deletedExpired,
            deletedFpMismatch = deletedFpMismatch,
            deletedLru = deletedLru,
            bytesFreed = bytesFreed,
            remainingFiles = survivors.size,
            remainingBytes = remBytes,
            pauseDiskWrites = budget.pauseDiskWrites,
            effectiveCapBytes = budget.maxBytes,
        )
    }

    /**
     * Atomically writes a `.q4state` snapshot (`tmp -> fd.sync() -> rename`) with strict Incognito
     * zero-disk invariance and `< 1.5 GiB` backpressure enforcement.
     */
    fun writeAtomicSnapshot(
        q4pcDir: File,
        filename: String,
        payload: ByteArray,
        isIncognito: Boolean,
        availableBytes: Long = Long.MAX_VALUE,
    ): Boolean {
        if (isIncognito) return false
        if (availableBytes in 0L until BACKPRESSURE_PAUSE_FREE_BYTES) return false
        val safeName = sanitizeSnapshotFilename(filename) ?: return false
        if (!q4pcDir.exists() && !q4pcDir.mkdirs()) return false
        val dest = File(q4pcDir, safeName)
        val tmp = File(q4pcDir, "$safeName.tmp.${System.nanoTime()}")
        val tmpKey = canonicalKey(tmp)
        activeTempPaths.add(tmpKey)
        return try {
            FileOutputStream(tmp).use { fos ->
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.isFile) return false
            // Atomically replace destination without destructively deleting dest before verifying
            // the replacement succeeds (#241.3).
            val moved = runCatching {
                Files.move(
                    tmp.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                true
            }.getOrElse {
                runCatching {
                    Files.move(
                        tmp.toPath(),
                        dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                    true
                }.getOrElse {
                    tmp.isFile && tmp.renameTo(dest)
                }
            }
            if (!moved) {
                runCatching { tmp.delete() }
            }
            moved
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            false
        } finally {
            activeTempPaths.remove(tmpKey)
        }
    }

    /**
     * Deterministic conversation-scoped snapshot filename so chat deletion cascades cleanly
     * without prefix collisions across conversation IDs sharing an underscore prefix (#241.3).
     */
    fun conversationSnapshotFilename(convId: String, anchorTag: String = "latest"): String {
        val safeConv = sanitizeToken(convId).ifBlank { "default" }
        val safeTag = sanitizeToken(anchorTag).ifBlank { "latest" }
        return "conv_${safeConv}.${safeTag}.q4state"
    }

    /**
     * Chat-delete cascade: deletes every `.q4state` / `.q4pc` / `.tmp` file belonging to [convId],
     * using strict conversation-ID boundary matching so `"work"` never deletes `"work_2"` and
     * `"l0"` never deletes pinned `"l0_sticky_system.q4state"` (#241.3).
     */
    fun deleteConversationSnapshots(q4pcDir: File, convId: String): Pair<Int, Long> {
        val safeConv = sanitizeToken(convId)
        if (safeConv.isBlank() || !q4pcDir.isDirectory) return 0 to 0L
        var removed = 0
        var freed = 0L
        val canonicalPrefix = "conv_${safeConv}."
        val legacyPrefix = "conv_${safeConv}_"
        val barePrefix = "${safeConv}."
        for (f in q4pcDir.listFiles().orEmpty()) {
            if (!f.isFile) continue
            val name = f.name
            if (!isStateOrPrefixArtifact(name)) continue
            if (isOrphanTempName(name) && canonicalKey(f) in activeTempPaths) continue
            // Never delete pinned L0 sticky slots via conversation-delete cascade.
            if (name.startsWith("l0_sticky", ignoreCase = true)) continue
            val stem = stripSnapshotArtifactExtensions(name)
            val matchesCanonical = stem.startsWith(canonicalPrefix, ignoreCase = true)
            val matchesBare = stem.equals(safeConv, ignoreCase = true)
            val matchesLegacy = if (!stem.contains('.') && stem.startsWith(legacyPrefix, ignoreCase = true)) {
                val remainder = stem.substring(legacyPrefix.length)
                remainder.isNotEmpty() && !remainder.contains('_')
            } else {
                false
            }
            if (matchesCanonical || matchesBare || matchesLegacy) {
                val sz = f.length()
                if (f.delete()) {
                    removed++
                    freed += sz
                }
            }
        }
        return removed to freed
    }

    private fun stripSnapshotArtifactExtensions(rawName: String): String {
        var cur = rawName
        val tmpIdx = cur.indexOf(".tmp", ignoreCase = true)
        if (tmpIdx > 0) {
            cur = cur.substring(0, tmpIdx)
        }
        val exts = arrayOf(".q4state.dlog", ".q4state", ".q4pc", ".q4ks", ".q4ae", ".q4ph")
        for (ext in exts) {
            if (cur.endsWith(ext, ignoreCase = true)) {
                return cur.substring(0, cur.length - ext.length)
            }
        }
        return cur
    }

    /**
     * Clears every `.q4state` / `.q4pc` / `.tmp` artifact inside [q4pcDir] (used on Clear All Chats / Clear State Cache).
     */
    fun clearAllSnapshots(q4pcDir: File): Pair<Int, Long> {
        if (!q4pcDir.isDirectory) return 0 to 0L
        var removed = 0
        var freed = 0L
        for (f in q4pcDir.listFiles().orEmpty()) {
            if (!f.isFile || !isStateOrPrefixArtifact(f.name)) continue
            val sz = f.length()
            if (f.delete()) {
                removed++
                freed += sz
            }
        }
        return removed to freed
    }

    private fun isValidRetainableV42Artifact(file: File, activeSessionEpoch: Long?): Boolean {
        if (!file.isFile) return false
        val len = file.length()
        if (len < 16L) return false
        return runCatching {
            val headLen = minOf(len, 64L).toInt()
            val buf = ByteArray(headLen)
            RandomAccessFile(file, "r").use { it.readFully(buf) }
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val magic = bb.getInt(0)
            when (magic) {
                MAGIC_Q4AE -> {
                    // Ephemeral Q4AE containers require a complete 64-byte v1 header AND an active
                    // matching in-process session epoch; prior-process `.q4ae` files are permanently
                    // undecryptable and MUST be purged on cold start/maintenance.
                    if (activeSessionEpoch == null || len < 64L || headLen < 64) return@runCatching false
                    val version = bb.getShort(4)
                    val artifactKind = bb.getShort(6)
                    val flags = bb.getInt(8)
                    val aadLen = bb.getInt(12)
                    val generationId = bb.getLong(16)
                    val ptLen = bb.getLong(24)
                    val fileEpoch = bb.getInt(44)
                    version == 1.toShort() &&
                        artifactKind in 1..5 &&
                        flags == 0 &&
                        aadLen >= 0 &&
                        generationId >= 0L &&
                        ptLen >= 0L &&
                        64L + ptLen == len &&
                        fileEpoch == (activeSessionEpoch and 0xFFFFFFFFL).toInt()
                }
                MAGIC_Q4DL, MAGIC_Q4PH -> {
                    // Reject 4-byte corrupt stubs; require at least 16 bytes for delta-log / phase header.
                    len >= 16L
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    internal fun isOrphanTempName(name: String): Boolean =
        name.endsWith(".tmp", ignoreCase = true) ||
            name.contains(".tmp.", ignoreCase = true)

    private fun isStateSnapshotName(name: String): Boolean =
        name.endsWith(".q4state", ignoreCase = true) ||
            name.endsWith(".q4state.dlog", ignoreCase = true) ||
            name.endsWith(".q4pc", ignoreCase = true) ||
            name.endsWith(".q4ks", ignoreCase = true) ||
            name.endsWith(".q4ae", ignoreCase = true) ||
            name.endsWith(".q4ph", ignoreCase = true)

    private fun isStateOrPrefixArtifact(name: String): Boolean =
        isStateSnapshotName(name) || isOrphanTempName(name)

    private fun sanitizeToken(raw: String): String =
        raw.trim().replace(Regex("[^A-Za-z0-9_-]"), "_").take(96)

    private fun sanitizeSnapshotFilename(raw: String): String? {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isBlank() || base.contains("..")) return null
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
        if (!isStateSnapshotName(cleaned)) return null
        return cleaned
    }
}
