// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import java.io.File
import java.util.Locale

data class StoragePreflightResult(
    val ok: Boolean,
    val remainingBytesNeeded: Long,
    val headroomBytes: Long,
    val totalRequiredBytes: Long,
    val availableBytes: Long,
    val shortfallBytes: Long,
    val humanMessage: String,
)

enum class Http416Action {
    /** Existing `.part` file matches server `Content-Range` total length exactly -> proceed to SHA-256 verify! */
    COMPLETE_AS_IS,

    /** Local `.part` is oversized/stale or server length mismatch -> delete `.part`/`.part.meta` and restart cleanly! */
    RESET_AND_RETRY,
}

data class ReclaimableEntry(
    val file: File,
    val sizeBytes: Long,
    val kind: ReclaimKind,
)

enum class ReclaimKind {
    ORPHAN_TEMP_FILE,
    RETIRED_MODEL_DIR,
}

data class ReclaimableStorageReport(
    val entries: List<ReclaimableEntry>,
    val totalReclaimableBytes: Long,
    val orphanTempFileCount: Int,
    val retiredDirCount: Int,
)

data class SupplementalShaVerifyResult(
    val ok: Boolean,
    val role: ModelRole,
    val filename: String,
    val expectedSha256: String,
    val actualSha256: String,
    val mustDeleteCorruptFile: Boolean,
    val blocksSilentDegradation: Boolean,
    val errorMessage: String = "",
)

/**
 * Download reliability & storage hygiene guardrails:
 * 1. **Storage Preflight (`+256 MiB` headroom):** verifies `freeBytes >= remainingBytes + 256 MiB`
 *    before starting or resuming any model transfer.
 * 2. **HTTP `416 Range Not Satisfiable` Recovery:** parses `Content-Range: bytes * /<total>` and
 *    decides deterministically between [Http416Action.COMPLETE_AS_IS] and [Http416Action.RESET_AND_RETRY].
 * 3. **Retired / Orphan Model Reclaim:** enumerates and reclaims stale `.tmp`/`.part`/`.part.meta`/
 *    `.import.tmp` files and retired legacy model directories in 1 tap.
 * 4. **Strict Supplemental `DFlash2` SHA-256 Gate:** fails loudly (`blocksSilentDegradation = true`)
 *    whenever a `DFlash2` drafter fails SHA-256 verification instead of silently degrading decode speed.
 */
object StoragePreflight {

    const val DEFAULT_HEADROOM_BYTES: Long = 256L * 1024L * 1024L // +256 MiB safety headroom
    private val CONTENT_RANGE_TOTAL_RE = Regex("""(?i)bytes\s+(?:\*|\d+-\d+)/(\d+)""")
    private val SHA256_HEX_RE = Regex("""^[0-9a-f]{64}$""")

    val DEFAULT_RETIRED_DIR_PREFIXES: Set<String> = setOf(
        "retired_",
        "legacy_",
        "v3_deprecated",
        "flux2_klein_legacy",
    )

    fun checkDownloadSpace(
        requiredBytes: Long,
        alreadyDownloadedBytes: Long = 0L,
        availableBytes: Long,
        headroomBytes: Long = DEFAULT_HEADROOM_BYTES,
    ): StoragePreflightResult {
        val req = requiredBytes.coerceAtLeast(0L)
        val already = alreadyDownloadedBytes.coerceIn(0L, req)
        val remaining = (req - already).coerceAtLeast(0L)
        val safeHeadroom = headroomBytes.coerceAtLeast(0L)
        val totalNeeded = remaining + safeHeadroom
        val avail = availableBytes.coerceAtLeast(0L)
        val shortfall = (totalNeeded - avail).coerceAtLeast(0L)
        val ok = shortfall == 0L
        val msg = if (ok) {
            "Storage preflight OK (${formatMiB(avail)} free for ${formatMiB(remaining)} + ${formatMiB(safeHeadroom)} headroom)"
        } else {
            "Need ${formatMiB(shortfall)} more free storage (${formatMiB(remaining)} remaining + ${formatMiB(safeHeadroom)} headroom)"
        }
        return StoragePreflightResult(
            ok = ok,
            remainingBytesNeeded = remaining,
            headroomBytes = safeHeadroom,
            totalRequiredBytes = totalNeeded,
            availableBytes = avail,
            shortfallBytes = shortfall,
            humanMessage = msg,
        )
    }

    /**
     * Parses `Content-Range` total byte length (e.g., `bytes * /12345` or `bytes 0-99/12345`).
     */
    fun parseContentRangeTotalBytes(contentRangeHeader: String?): Long? {
        if (contentRangeHeader.isNullOrBlank()) return null
        val m = CONTENT_RANGE_TOTAL_RE.find(contentRangeHeader.trim()) ?: return null
        return m.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
    }

    /**
     * Deterministically resolves an HTTP `416 Range Not Satisfiable` response during resumable downloads.
     */
    fun resolveHttp416(
        existingPartBytes: Long,
        contentRangeHeader: String?,
        expectedSizeBytes: Long,
    ): Http416Action {
        if (existingPartBytes <= 0L) return Http416Action.RESET_AND_RETRY
        val serverTotal = parseContentRangeTotalBytes(contentRangeHeader)
            ?: expectedSizeBytes.takeIf { it > 0L }
            ?: return Http416Action.RESET_AND_RETRY
        return if (existingPartBytes == serverTotal) {
            Http416Action.COMPLETE_AS_IS
        } else {
            Http416Action.RESET_AND_RETRY
        }
    }

    /**
     * Scans [modelsDir] for orphaned `.tmp`/`.part`/`.part.meta`/`.import.tmp` files (excluding
     * active downloads) AND retired model subdirectories eligible for 1-tap space reclamation.
     */
    fun scanReclaimableStorage(
        modelsDir: File,
        activeFilenames: Set<String> = emptySet(),
        retiredDirNames: Set<String> = emptySet(),
    ): ReclaimableStorageReport {
        if (!modelsDir.isDirectory) {
            return ReclaimableStorageReport(emptyList(), 0L, 0, 0)
        }
        val found = mutableListOf<ReclaimableEntry>()
        var orphanCount = 0
        var retiredCount = 0
        val children = modelsDir.listFiles().orEmpty()
        for (child in children) {
            if (child.isFile) {
                val n = child.name
                val isTemp = n.endsWith(".part") ||
                    n.endsWith(".part.meta") ||
                    n.endsWith(".import.tmp") ||
                    n.endsWith(".tmp")
                if (!isTemp) continue
                val base = n
                    .removeSuffix(".part.meta")
                    .removeSuffix(".part")
                    .removeSuffix(".import.tmp")
                    .removeSuffix(".tmp")
                if (base in activeFilenames) continue
                found += ReclaimableEntry(child, child.length(), ReclaimKind.ORPHAN_TEMP_FILE)
                orphanCount++
            } else if (child.isDirectory) {
                val lower = child.name.lowercase(Locale.ROOT)
                val isRetired = child.name in retiredDirNames ||
                    DEFAULT_RETIRED_DIR_PREFIXES.any { lower.startsWith(it) }
                if (isRetired) {
                    val dirBytes = computeDirectoryBytes(child)
                    found += ReclaimableEntry(child, dirBytes, ReclaimKind.RETIRED_MODEL_DIR)
                    retiredCount++
                }
            }
        }
        return ReclaimableStorageReport(
            entries = found.sortedByDescending { it.sizeBytes },
            totalReclaimableBytes = found.sumOf { it.sizeBytes },
            orphanTempFileCount = orphanCount,
            retiredDirCount = retiredCount,
        )
    }

    /**
     * Deletes every entry in [report] and returns `(deletedCount, freedBytes)`.
     */
    fun reclaimStorage(report: ReclaimableStorageReport): Pair<Int, Long> {
        var deleted = 0
        var freed = 0L
        for (entry in report.entries) {
            val ok = if (entry.file.isDirectory) entry.file.deleteRecursively() else entry.file.delete()
            if (ok) {
                deleted++
                freed += entry.sizeBytes
            }
        }
        return deleted to freed
    }

    /**
     * Strict supplemental artifact SHA-256 verification gate:
     * - For [ModelRole.DFLASH2], [ModelRole.VISION], and [ModelRole.OVERLAY], any SHA-256 mismatch
     *   (or missing/malformed expected SHA when [requirePinnedHash] is `true`) **fails loudly**
     *   with `mustDeleteCorruptFile = true` and `blocksSilentDegradation = true`, ensuring Harmony
     *   never silently falls back to unaccelerated decode without notifying the user!
     */
    fun verifySupplementalArtifactStrict(
        filename: String,
        role: ModelRole,
        expectedSha256: String,
        actualSha256: String,
        requirePinnedHash: Boolean = (
            role == ModelRole.DFLASH2 ||
                role == ModelRole.VISION ||
                role == ModelRole.OVERLAY
            ),
    ): SupplementalShaVerifyResult {
        val normExpected = expectedSha256.trim().lowercase(Locale.ROOT)
        val normActual = actualSha256.trim().lowercase(Locale.ROOT)

        if (requirePinnedHash && !SHA256_HEX_RE.matches(normExpected)) {
            return SupplementalShaVerifyResult(
                ok = false,
                role = role,
                filename = filename,
                expectedSha256 = normExpected,
                actualSha256 = normActual,
                mustDeleteCorruptFile = false,
                blocksSilentDegradation = true,
                errorMessage = "Strict SHA-256 verification required for ${role.name} ($filename): missing pinned 64-hex hash.",
            )
        }
        if (normExpected.isNotEmpty() && !SHA256_HEX_RE.matches(normExpected)) {
            return SupplementalShaVerifyResult(
                ok = false,
                role = role,
                filename = filename,
                expectedSha256 = normExpected,
                actualSha256 = normActual,
                mustDeleteCorruptFile = false,
                blocksSilentDegradation = true,
                errorMessage = "Malformed expected SHA-256 for ${role.name} ($filename): must be 64 lowercase hex characters.",
            )
        }
        if (!SHA256_HEX_RE.matches(normActual)) {
            return SupplementalShaVerifyResult(
                ok = false,
                role = role,
                filename = filename,
                expectedSha256 = normExpected,
                actualSha256 = normActual,
                mustDeleteCorruptFile = true,
                blocksSilentDegradation = true,
                errorMessage = "Missing or malformed computed SHA-256 for ${role.name} ($filename).",
            )
        }
        if (normExpected.isNotEmpty() && normActual != normExpected) {
            return SupplementalShaVerifyResult(
                ok = false,
                role = role,
                filename = filename,
                expectedSha256 = normExpected,
                actualSha256 = normActual,
                mustDeleteCorruptFile = true,
                blocksSilentDegradation = true,
                errorMessage = "SHA-256 mismatch for ${role.name} ($filename): got ${normActual.take(12)}…, expected ${normExpected.take(12)}…. Aborting to prevent silent decode degradation.",
            )
        }
        return SupplementalShaVerifyResult(
            ok = true,
            role = role,
            filename = filename,
            expectedSha256 = normExpected,
            actualSha256 = normActual,
            mustDeleteCorruptFile = false,
            blocksSilentDegradation = false,
        )
    }

    private fun computeDirectoryBytes(dir: File): Long {
        var total = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    private fun formatMiB(bytes: Long): String {
        val mib = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mib >= 1024.0) {
            String.format(Locale.US, "%.2f GiB", mib / 1024.0)
        } else {
            String.format(Locale.US, "%.0f MiB", mib)
        }
    }
}
