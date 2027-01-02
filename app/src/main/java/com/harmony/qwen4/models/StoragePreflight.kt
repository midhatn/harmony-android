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

data class LegacyLicenseCleanupReport(
    val deletedFilenames: List<String>,
    val freedBytes: Long,
)

enum class V4ToV5UpgradeStrategy {
    /** Every required v5.0 artifact is already installed on disk. */
    ALREADY_ON_V5,

    /**
     * Sufficient free UFS space for delta download (`free >= delta + 256 MiB`): download &
     * SHA-256 verify v5.0 alongside runnable v4.1 trunk, then atomically reclaim v4 files.
     */
    SHADOW_DOWNLOAD_THEN_ATOMIC_RECLAIM,

    /**
     * Free space is tight, but reclaiming retired non-trunk files (`Nuqta-0.8B`, `Reflex`,
     * `Supertonic-3`, orphans) frees enough headroom without touching the runnable `v4.1` trunk.
     */
    PRE_RECLAIM_NON_TRUNK_THEN_SHADOW,

    /**
     * Tight 128 GB UFS device: requires explicit user confirmation to reclaim superseded v4.1
     * trunk before downloading v5.0 (NEVER silently deletes a runnable trunk).
     */
    CONFIRM_TRUNK_RECLAIM_BEFORE_DOWNLOAD,

    /** Not enough free space even after accounting for all reclaimable v4 files. */
    INSUFFICIENT_STORAGE_EVEN_AFTER_RECLAIM,
}

data class V4ToV5UpgradePlan(
    val strategy: V4ToV5UpgradeStrategy,
    val reusableUnchangedFilenames: List<String>,
    val reusableBytes: Long,
    val deltaDownloadArtifacts: List<ModelArtifact>,
    val deltaDownloadBytes: Long,
    val reclaimableNonTrunkFiles: List<File>,
    val reclaimableNonTrunkBytes: Long,
    val reclaimableLegacyTrunkFiles: List<File>,
    val reclaimableLegacyTrunkBytes: Long,
    val availableBytes: Long,
    val shortfallBytes: Long,
    val humanMessage: String,
)

data class V4ToV5ReclaimResult(
    val committed: Boolean,
    val reclaimedFilenames: List<String>,
    val reclaimedBytes: Long,
    val preservedSharedFilenames: List<String>,
    val missingOrCorruptTargetFilenames: List<String>,
    val humanMessage: String,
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

    /**
     * Legacy OpenRAIL-M / non-Apache-firewall model weights & license artifacts auto-removed on
     * Harmony v5.0 startup and upgrade flows.
     */
    val LEGACY_FORBIDDEN_LICENSE_BASENAMES: Set<String> = setOf(
        "supertonic3_q8.q4aud",
        "supertonic3_q4.q4aud",
        "yunet_q8.q4aud",
        "audar_tts_v1_flash_neucodec_q8.q4aud",
        "bigscience_open_rail_m.txt",
        "audarai_open_license_1_0.txt",
    )

    private val OPTIONAL_PACK_REPLACEMENT_ROLES: Map<String, ModelRole> = mapOf(
        "cohere_2b_uniform_q4_decq8.q4aud" to ModelRole.AUDIO_PACK,
        "vae_flux2_v8_bf16.q4img" to ModelRole.IMAGE_PACK,
    )

    /**
     * Retired non-trunk v4.x files safe to reclaim BEFORE downloading v5.0 without ever breaking
     * a user's currently runnable `v4.1` Core trunk fallback.
     */
    val LEGACY_NON_TRUNK_RETIRED_FILENAMES: Set<String> = setOf(
        "nuqta_08b_harmony_v8_uthmani_v6_q8.q4vo",
        "qwen35_0.8b_reflex_v1.q4rf",
        "supertonic3_q8.q4aud",
        "supertonic3_q4.q4aud",
        "yunet_q8.q4aud",
        "audar_tts_v1_flash_neucodec_q8.q4aud",
        "silma_tts_v1_vocos_q8.q4aud",
        "silma_tts_v1_vocos24k_q8.q4aud",
        "qwen3_asr_06b_q4.q4aud",
    )

    /**
     * Superseded v4.x Core / Voice / Image artifacts reclaimed atomically ONLY AFTER replacement
     * v5.0 artifacts are 100% SHA-256-verified on disk (never reclaiming shared unchanged files).
     */
    val LEGACY_V4_SUPERSEDED_CORE_FILENAMES: Set<String> = setOf(
        ModelCatalog.V8_TRUNK_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V7_TRUNK_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V6B_TRUNK_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V5A_TRUNK_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V4_TRUNK_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V8_EXPERT_PERM_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V8_EXPERT_FREQ_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V8_DFLASH2_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V7_DFLASH2_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V6B_DFLASH2_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V6B_DFLASH2_FITQ_T4_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V5A_DFLASH2_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V4_DFLASH2_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V8_LM_HEAD_OVERLAY_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V8_LM_HEAD_COMPANION_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V8_ACE_GSP_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V8_FRSPEC_VOCAB_FILENAME.lowercase(Locale.ROOT),
        ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME.lowercase(Locale.ROOT),
        "${ModelCatalog.V6B_LM_HEAD_OVERLAY_FILENAME}.json".lowercase(Locale.ROOT),
        ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME.lowercase(Locale.ROOT),
        "${ModelCatalog.V6B_SWIFT_OVERLAY_FILENAME}.json".lowercase(Locale.ROOT),
        ModelCatalog.V5A_OVERLAY_FILENAME.lowercase(Locale.ROOT),
        "${ModelCatalog.V5A_OVERLAY_FILENAME}.json".lowercase(Locale.ROOT),
        ModelCatalog.V4_OVERLAY_FILENAME.lowercase(Locale.ROOT),
        "${ModelCatalog.V4_OVERLAY_FILENAME}.json".lowercase(Locale.ROOT),
        "nuqta_08b_harmony_v8_uthmani_v6_q8.q4vo",
        "qwen35_0.8b_reflex_v1.q4rf",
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
                mustDeleteCorruptFile = true,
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
                mustDeleteCorruptFile = true,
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

    private fun stripSidecarSuffixes(name: String): String {
        var cur = name.lowercase(Locale.ROOT)
        for (suffix in listOf(".part.meta", ".part", ".import.tmp", ".tmp", ".manifest.json", ".json")) {
            if (cur.endsWith(suffix)) {
                cur = cur.removeSuffix(suffix)
            }
        }
        return cur
    }

    /**
     * Automatically purges legacy OpenRAIL-M (`supertonic3_q8.q4aud`, `supertonic3_q4.q4aud`,
     * `BIGSCIENCE_OPEN_RAIL_M.txt`) and WIDER-FACE/non-firewall (`yunet_q8.q4aud`,
     * `AUDARAI_OPEN_LICENSE_1_0.txt`) artifacts & sidecars from app-writable directories while
     * preserving all Apache-2.0/MIT/BSD/CC-BY-3.0 models untouched.
     */
    fun purgeLegacyForbiddenLicenseArtifacts(
        modelsRootDir: File,
        audioSubdir: File = File(modelsRootDir, "audio"),
        extraWritableDirs: List<File> = emptyList(),
    ): LegacyLicenseCleanupReport {
        val scanDirs = linkedSetOf<File>()
        for (dir in listOf(modelsRootDir, audioSubdir) + extraWritableDirs) {
            if (dir.isDirectory && dir.canRead()) {
                scanDirs += dir
            }
        }
        val deleted = mutableListOf<String>()
        var freed = 0L
        val seenPaths = HashSet<String>()
        for (dir in scanDirs) {
            val canonicalDir = runCatching { dir.canonicalFile }.getOrElse { continue }
            for (child in canonicalDir.listFiles().orEmpty()) {
                if (!child.isFile) continue
                val canonicalChild = runCatching { child.canonicalFile }.getOrElse { continue }
                if (!seenPaths.add(canonicalChild.path)) continue
                val lowerName = canonicalChild.name.lowercase(Locale.ROOT)
                val baseName = stripSidecarSuffixes(lowerName)
                val isForbidden = lowerName in LEGACY_FORBIDDEN_LICENSE_BASENAMES ||
                    baseName in LEGACY_FORBIDDEN_LICENSE_BASENAMES
                if (!isForbidden) continue
                val sz = canonicalChild.length().coerceAtLeast(0L)
                if (canonicalChild.delete()) {
                    deleted += canonicalChild.name
                    freed += sz
                }
            }
        }
        return LegacyLicenseCleanupReport(
            deletedFilenames = deleted.sorted(),
            freedBytes = freed,
        )
    }

    /**
     * Plans an in-place `v4.2.2 -> v5.0` Core upgrade without triggering the `41.2 GiB` UFS cliff:
     * - Reuses unchanged files (`engram_page4k_q4.q4e2`, `qwen4_vision_q8.q4v`, `tokenizer.q4t`,
     *   `ple_warmseed_226k.bin`, `hqur_v1.q4qr`, `waraqa_turath_h96_q8.q4ocr`) in-place (`0 B` DL).
     * - Computes exact delta bytes required for new `v5.0` weights + `256 MiB` safety headroom.
     * - Prefers Shadow-then-Atomic-Reclaim so `v4.1` trunk remains runnable until `v5.0` verifies;
     *   reclaims non-trunk retired files first if tight; NEVER silently deletes the runnable `v4.1`
     *   trunk without explicit user confirmation.
     */
    fun planV4ToV5Upgrade(
        localFiles: List<LocalModelFile>,
        targetV5Artifacts: List<ModelArtifact>,
        availableBytes: Long,
        headroomBytes: Long = DEFAULT_HEADROOM_BYTES,
        replacesLegacyFiles: List<String> = emptyList(),
    ): V4ToV5UpgradePlan {
        val completeByLower = localFiles
            .filter { !it.isPartial && it.file.isFile }
            .associateBy { it.file.name.lowercase(Locale.ROOT) }
        val targetNamesLower = HashSet<String>()
        val reusable = mutableListOf<String>()
        var reusableBytes = 0L
        val deltaArts = mutableListOf<ModelArtifact>()
        var deltaBytes = 0L

        for (art in targetV5Artifacts) {
            val key = art.filename.lowercase(Locale.ROOT)
            targetNamesLower += key
            val existing = completeByLower[key]
            val primaryReusable = existing != null &&
                (art.sizeBytes <= 0L || existing.sizeBytes == art.sizeBytes)
            val compName = art.companionFilename
            val compReusable = if (compName.isBlank()) {
                true
            } else {
                val cKey = compName.lowercase(Locale.ROOT)
                targetNamesLower += cKey
                val compFile = existing?.file?.parentFile?.let { File(it, compName) }
                compFile != null && compFile.isFile &&
                    (art.companionSizeBytes <= 0L || compFile.length() == art.companionSizeBytes)
            }
            if (primaryReusable && compReusable) {
                reusable += art.filename
                reusableBytes += existing!!.sizeBytes.coerceAtLeast(0L)
                if (compName.isNotBlank()) {
                    reusableBytes += art.companionSizeBytes.coerceAtLeast(0L)
                }
            } else {
                deltaArts += art
                if (!primaryReusable) deltaBytes += art.sizeBytes.coerceAtLeast(0L)
                if (!compReusable) deltaBytes += art.companionSizeBytes.coerceAtLeast(0L)
            }
        }

        val targetRoles = targetV5Artifacts.map { it.role }.toSet()
        val supersededSet = (
            LEGACY_V4_SUPERSEDED_CORE_FILENAMES +
                LEGACY_NON_TRUNK_RETIRED_FILENAMES +
                replacesLegacyFiles.map { it.lowercase(Locale.ROOT) }
            ).filterNot { name ->
                val requiredRole = OPTIONAL_PACK_REPLACEMENT_ROLES[name]
                requiredRole != null && requiredRole !in targetRoles
            }.toSet()

        val nonTrunkReclaim = mutableListOf<File>()
        val trunkReclaim = mutableListOf<File>()
        for ((lower, local) in completeByLower) {
            if (lower in targetNamesLower) continue // NEVER reclaim a file shared/reused by v5.0!
            if (lower !in supersededSet) continue
            if (local.role == ModelRole.TRUNK) {
                trunkReclaim += local.file
            } else {
                nonTrunkReclaim += local.file
            }
        }
        val nonTrunkBytes = nonTrunkReclaim.sumOf { it.length().coerceAtLeast(0L) }
        val trunkBytes = trunkReclaim.sumOf { it.length().coerceAtLeast(0L) }
        val safeAvail = availableBytes.coerceAtLeast(0L)
        val safeHeadroom = headroomBytes.coerceAtLeast(0L)

        if (deltaArts.isEmpty()) {
            return V4ToV5UpgradePlan(
                strategy = V4ToV5UpgradeStrategy.ALREADY_ON_V5,
                reusableUnchangedFilenames = reusable.sorted(),
                reusableBytes = reusableBytes,
                deltaDownloadArtifacts = emptyList(),
                deltaDownloadBytes = 0L,
                reclaimableNonTrunkFiles = nonTrunkReclaim,
                reclaimableNonTrunkBytes = nonTrunkBytes,
                reclaimableLegacyTrunkFiles = trunkReclaim,
                reclaimableLegacyTrunkBytes = trunkBytes,
                availableBytes = safeAvail,
                shortfallBytes = 0L,
                humanMessage = "Harmony v5.0 Core is already installed (${formatMiB(nonTrunkBytes + trunkBytes)} legacy v4 storage ready to reclaim).",
            )
        }

        val neededTotal = deltaBytes + safeHeadroom
        val strategy: V4ToV5UpgradeStrategy
        val shortfall: Long
        val msg: String
        when {
            safeAvail >= neededTotal -> {
                strategy = V4ToV5UpgradeStrategy.SHADOW_DOWNLOAD_THEN_ATOMIC_RECLAIM
                shortfall = 0L
                msg = "Ready to upgrade to Harmony v5.0: reusing ${formatMiB(reusableBytes)} in-place, downloading ${formatMiB(deltaBytes)} delta, then reclaiming ${formatMiB(nonTrunkBytes + trunkBytes)} v4 storage."
            }
            safeAvail + nonTrunkBytes >= neededTotal -> {
                strategy = V4ToV5UpgradeStrategy.PRE_RECLAIM_NON_TRUNK_THEN_SHADOW
                shortfall = 0L
                msg = "Reclaiming ${formatMiB(nonTrunkBytes)} retired non-trunk files first keeps v4.1 runnable while downloading ${formatMiB(deltaBytes)} Harmony v5.0 delta."
            }
            safeAvail + nonTrunkBytes + trunkBytes >= neededTotal -> {
                strategy = V4ToV5UpgradeStrategy.CONFIRM_TRUNK_RECLAIM_BEFORE_DOWNLOAD
                shortfall = (neededTotal - safeAvail - nonTrunkBytes).coerceAtLeast(0L)
                msg = "Tight storage: confirm reclaiming ${formatMiB(nonTrunkBytes + trunkBytes)} v4 storage before downloading ${formatMiB(deltaBytes)} Harmony v5.0 delta."
            }
            else -> {
                strategy = V4ToV5UpgradeStrategy.INSUFFICIENT_STORAGE_EVEN_AFTER_RECLAIM
                shortfall = (neededTotal - safeAvail - nonTrunkBytes - trunkBytes).coerceAtLeast(0L)
                msg = "Need ${formatMiB(shortfall)} more free storage even after reclaiming ${formatMiB(nonTrunkBytes + trunkBytes)} legacy v4 files."
            }
        }
        return V4ToV5UpgradePlan(
            strategy = strategy,
            reusableUnchangedFilenames = reusable.sorted(),
            reusableBytes = reusableBytes,
            deltaDownloadArtifacts = deltaArts,
            deltaDownloadBytes = deltaBytes,
            reclaimableNonTrunkFiles = nonTrunkReclaim,
            reclaimableNonTrunkBytes = nonTrunkBytes,
            reclaimableLegacyTrunkFiles = trunkReclaim,
            reclaimableLegacyTrunkBytes = trunkBytes,
            availableBytes = safeAvail,
            shortfallBytes = shortfall,
            humanMessage = msg,
        )
    }

    /**
     * Fail-closed atomic post-upgrade storage reclaim:
     * 1. Verifies EVERY required target v5.0 artifact (and companion) exists on disk with exact
     *    size AND passing SHA-256 via [verifyFileSha256].
     * 2. If ANY target file is missing or fails SHA-256, deletes **ZERO** legacy v4 trunk/core
     *    files (preserving runnable `v4.1` trunk fallback 100%) and returns `committed = false`.
     * 3. Once 100% verified, deletes superseded v4 files + forbidden OpenRAIL-M assets while
     *    STRICTLY preserving every file shared/reused by [targetV5Artifacts].
     */
    fun commitAtomicV4ToV5Reclaim(
        modelsRootDir: File,
        audioSubdir: File = File(modelsRootDir, "audio"),
        targetV5Artifacts: List<ModelArtifact>,
        replacesLegacyFiles: List<String> = emptyList(),
        verifyFileSha256: (File, String) -> Boolean = { file, expected ->
            ModelRepository.verifyFileSha256Sync(file, expected).first
        },
    ): V4ToV5ReclaimResult {
        if (targetV5Artifacts.isEmpty()) {
            return V4ToV5ReclaimResult(
                committed = false,
                reclaimedFilenames = emptyList(),
                reclaimedBytes = 0L,
                preservedSharedFilenames = emptyList(),
                missingOrCorruptTargetFilenames = listOf("<empty_target_manifest>"),
                humanMessage = "Refusing atomic v4->v5 reclaim: empty v5.0 target artifact list.",
            )
        }

        val protectedTargetLower = HashSet<String>()
        val missingOrCorrupt = mutableListOf<String>()

        fun dirForRole(role: ModelRole): File = when (role) {
            ModelRole.AUDIO_PACK -> audioSubdir
            ModelRole.IMAGE_PACK -> File(modelsRootDir, "image")
            else -> modelsRootDir
        }

        for (art in targetV5Artifacts) {
            val safeName = ModelCatalog.sanitizeFilename(art.filename)
            protectedTargetLower += safeName.lowercase(Locale.ROOT)
            val f = File(dirForRole(art.role), safeName)
            val sizeOk = f.isFile && (art.sizeBytes <= 0L || f.length() == art.sizeBytes)
            val shaOk = sizeOk && SHA256_HEX_RE.matches(art.sha256.trim().lowercase(Locale.ROOT)) &&
                verifyFileSha256(f, art.sha256)
            if (art.required && !shaOk) {
                missingOrCorrupt += safeName
            }
            if (art.companionFilename.isNotBlank()) {
                val safeComp = ModelCatalog.sanitizeFilename(art.companionFilename)
                protectedTargetLower += safeComp.lowercase(Locale.ROOT)
                val cf = File(dirForRole(art.role), safeComp)
                val cSizeOk = cf.isFile && (art.companionSizeBytes <= 0L || cf.length() == art.companionSizeBytes)
                val cShaClean = art.companionSha256.trim().lowercase(Locale.ROOT)
                val cShaOk = cSizeOk &&
                    SHA256_HEX_RE.matches(cShaClean) &&
                    verifyFileSha256(cf, cShaClean)
                if (art.required && !cShaOk) {
                    missingOrCorrupt += safeComp
                }
            }
        }

        if (missingOrCorrupt.isNotEmpty()) {
            return V4ToV5ReclaimResult(
                committed = false,
                reclaimedFilenames = emptyList(),
                reclaimedBytes = 0L,
                preservedSharedFilenames = protectedTargetLower.sorted(),
                missingOrCorruptTargetFilenames = missingOrCorrupt.sorted(),
                humanMessage = "Aborted v4->v5 reclaim (kept v4.1 runnable): ${missingOrCorrupt.size} v5.0 target file(s) missing or failed SHA-256.",
            )
        }

        val targetRoles = targetV5Artifacts.map { it.role }.toSet()
        val reclaimSet = (
            (
                LEGACY_V4_SUPERSEDED_CORE_FILENAMES +
                    LEGACY_NON_TRUNK_RETIRED_FILENAMES +
                    LEGACY_FORBIDDEN_LICENSE_BASENAMES +
                    replacesLegacyFiles.map { ModelCatalog.sanitizeFilename(it).lowercase(Locale.ROOT) }
                ).filterNot { name ->
                    val requiredRole = OPTIONAL_PACK_REPLACEMENT_ROLES[name]
                    requiredRole != null && requiredRole !in targetRoles
                }.toSet()
            ) - protectedTargetLower

        val reclaimed = mutableListOf<String>()
        var freed = 0L
        val scanDirs = listOf(modelsRootDir, audioSubdir, File(modelsRootDir, "image"))
            .filter { it.isDirectory && it.canRead() }
        for (dir in scanDirs) {
            for (child in dir.listFiles().orEmpty()) {
                if (!child.isFile) continue
                val lower = child.name.lowercase(Locale.ROOT)
                val base = stripSidecarSuffixes(lower)
                if (lower in protectedTargetLower || base in protectedTargetLower) continue
                if (lower in reclaimSet || base in reclaimSet) {
                    val sz = child.length().coerceAtLeast(0L)
                    if (child.delete()) {
                        reclaimed += child.name
                        freed += sz
                    }
                }
            }
        }

        return V4ToV5ReclaimResult(
            committed = true,
            reclaimedFilenames = reclaimed.sorted(),
            reclaimedBytes = freed,
            preservedSharedFilenames = protectedTargetLower.sorted(),
            missingOrCorruptTargetFilenames = emptyList(),
            humanMessage = "Upgraded to Harmony v5.0 and reclaimed ${reclaimed.size} legacy v4 file(s) (${formatMiB(freed)} freed).",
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
