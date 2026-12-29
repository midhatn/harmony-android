// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import com.harmony.qwen4.engine.HarmonyEngineService
import java.io.Closeable
import java.io.File
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clean-room zero-copy SAF `ParcelFileDescriptor` read-only mount helper for BYOM model weights.
 *
 * Allows users to mount multi-GB external `.q4rm`, `.q4e`/`.q4e2`, `.q4t`, `.q4d`, and `.q4v`
 * containers directly from Android's Storage Access Framework (`ACTION_OPEN_DOCUMENT` +
 * `FLAG_GRANT_READ_URI_PERMISSION`) without duplicating 10–25 GB onto internal F2FS flash.
 *
 * Security & correctness invariants:
 *  - **Zero new Android permissions** (`PLAY_PERMS=12`, `FORBIDDEN_PERMS=0`).
 *  - **Zero JNI ABI changes:** `:engine` opens each persisted read-only `ParcelFileDescriptor`
 *    in-process and passes `/proc/self/fd/<fd>` (which Linux `open()`/`fopen()` resolves as an
 *    independent read-only file description backed by the regular inode) to `safeStartServer()`.
 *  - **Strict fail-closed validation:** Rejects non-regular/non-seekable providers (`!S_ISREG`,
 *    `ESPIPE`, `size <= 0`), blocks ELF/`.so`/APK/DEX engine binaries, detects raw GGUF with
 *    repack guidance, re-validates headers inside `:engine` at boot (eliminating post-save TOCTOU),
 *    and forbids zero-copy mount for `.q4sc` overlays (which require a sibling `.q4sc.json` file).
 *  - **Deterministic FD lifecycle:** Every opened `ParcelFileDescriptor` is owned by
 *    [SafZeroCopyMountSession] and closed strictly after `HarmonyNative.safeStopServer()` finishes
 *    or immediately on any pre-start failure.
 */
object SafZeroCopyByomMount {

    private const val CONTENT_SCHEME_PREFIX = "content://"

    fun isContentUri(path: String): Boolean =
        path.trim().startsWith(CONTENT_SCHEME_PREFIX, ignoreCase = true)

    /**
     * `.q4sc` dense overlays require a sibling `<name>.q4sc.json` manifest resolved by path suffix
     * inside the native engine, so overlays must remain on regular filesystem paths (Copy Import).
     */
    fun supportsZeroCopyMount(role: ModelRole): Boolean = when (role) {
        ModelRole.TRUNK,
        ModelRole.ENGRAM,
        ModelRole.TOKENIZER,
        ModelRole.DFLASH2,
        ModelRole.VISION,
        -> true
        else -> false
    }

    /**
     * Extracts a clean, human-readable filename from either a regular filesystem path or a SAF
     * `content://` URI (decoding `%2F`/`%3A` segments safely while preserving literal `+` chars).
     */
    fun displayNameForPath(path: String, fallback: String = ""): String {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return fallback
        if (!isContentUri(trimmed)) {
            return File(trimmed).name.ifBlank { fallback }
        }
        val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
        val rawSegment = withoutQuery.substringAfterLast('/')
        if (rawSegment.isBlank()) return fallback
        val decoded = runCatching {
            URLDecoder.decode(rawSegment.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(rawSegment)
        val afterSlash = decoded.substringAfterLast('/')
        val afterColon = afterSlash.substringAfterLast(':')
        val candidate = afterColon.ifBlank { afterSlash }.trim()
        return candidate.ifBlank { fallback }
    }

    fun fallbackDisplayNameForRole(role: ModelRole): String = when (role) {
        ModelRole.TRUNK -> "custom_trunk.q4rm"
        ModelRole.ENGRAM -> "custom_engram.q4e"
        ModelRole.TOKENIZER -> "custom_tokenizer.q4t"
        ModelRole.DFLASH2 -> "custom_drafter.q4d"
        ModelRole.OVERLAY -> "custom_overlay.q4sc"
        ModelRole.VISION -> "custom_vision.q4v"
        else -> "custom_artifact.bin"
    }

    data class MountInspectionResult(
        val uriString: String,
        val displayName: String,
        val sizeBytes: Long,
        val validation: HarmonyBinaryValidator.ValidationResult,
        val newlyPersistedGrant: Boolean = false,
    )

    data class OpenedSlotDescriptor(
        val fd: Int,
        val sizeBytes: Long,
        val isRegularSeekable: Boolean,
        val displayName: String,
        val headerPrefix: ByteArray,
        val closeable: Closeable,
        val isProcFdReopenable: Boolean = true,
    ) {
        val procFdPath: String get() = "/proc/self/fd/$fd"
    }

    /**
     * Injectable read-only slot opener so [SafZeroCopyMountSession] can be unit-tested thoroughly
     * on pure JVM without requiring an Android ContentResolver.
     */
    fun interface SlotFdOpener {
        fun openReadOnly(uriString: String, expectedRole: ModelRole): Result<OpenedSlotDescriptor>
    }

    /**
     * Queries currently persisted read-only SAF URI grants held by this app package/UID.
     */
    fun listPersistedReadUriStrings(context: Context): Set<String> = runCatching {
        context.contentResolver.persistedUriPermissions
            .asSequence()
            .filter { it.isReadPermission }
            .map { it.uri.toString() }
            .toSet()
    }.getOrDefault(emptySet())

    fun hasPersistedReadGrant(context: Context, uriString: String): Boolean {
        if (!isContentUri(uriString)) return false
        val target = uriString.trim()
        return target in listPersistedReadUriStrings(context)
    }

    /**
     * Pure helper computing which newly taken draft SAF URIs are no longer referenced by either
     * active draft slots or any already-saved [CustomModelProfile] and should be released.
     */
    fun computeUnreferencedDraftUrisToRelease(
        newlyTakenDraftUris: Set<String>,
        keptDraftUris: Set<String>,
        savedProfiles: List<CustomModelProfile>,
    ): Set<String> {
        if (newlyTakenDraftUris.isEmpty()) return emptySet()
        val keptNormalized = keptDraftUris
            .asSequence()
            .map { it.trim() }
            .filter { isContentUri(it) }
            .toSet()
        val savedNormalized = savedProfiles
            .asSequence()
            .flatMap { it.allSlotPaths().asSequence() }
            .map { it.trim() }
            .filter { isContentUri(it) }
            .toSet()
        return newlyTakenDraftUris
            .asSequence()
            .map { it.trim() }
            .filter { isContentUri(it) && it !in keptNormalized && it !in savedNormalized }
            .toSet()
    }

    /**
     * Releases persistable read-only SAF URI grants in [candidateUris] that are not in
     * [keptUris] and not referenced by any profile in [savedProfiles].
     */
    fun releaseUnreferencedUris(
        context: Context,
        candidateUris: Set<String>,
        keptUris: Set<String>,
        savedProfiles: List<CustomModelProfile>,
    ): Int {
        val toRelease = computeUnreferencedDraftUrisToRelease(
            newlyTakenDraftUris = candidateUris,
            keptDraftUris = keptUris,
            savedProfiles = savedProfiles,
        )
        if (toRelease.isEmpty()) return 0
        val cr = context.contentResolver
        var released = 0
        for (uriStr in toRelease) {
            val ok = runCatching {
                cr.releasePersistableUriPermission(
                    Uri.parse(uriStr),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
                true
            }.getOrDefault(false)
            if (ok) released++
        }
        return released
    }

    /**
     * Releases persistable read-only SAF URI grants owned solely by [removedProfile] that are not
     * referenced by any profile in [remainingProfiles].
     */
    fun releaseUnreferencedReadGrants(
        context: Context,
        removedProfile: CustomModelProfile,
        remainingProfiles: List<CustomModelProfile>,
    ) {
        releaseUnreferencedUris(
            context = context,
            candidateUris = removedProfile.allSlotPaths().toSet(),
            keptUris = emptySet(),
            savedProfiles = remainingProfiles,
        )
    }

    /**
     * Pure fail-closed validation of an already-opened read-only descriptor before accepting a
     * zero-copy SAF mount (shared by `:app` inspection and `:engine` boot-time re-verification).
     */
    fun validateOpenedDescriptor(
        descriptor: OpenedSlotDescriptor,
        expectedRole: ModelRole,
    ): HarmonyBinaryValidator.ValidationResult {
        if (!supportsZeroCopyMount(expectedRole)) {
            return HarmonyBinaryValidator.ValidationResult(
                valid = false,
                errorMessage = "Zero-copy SAF mount is unsupported for ${expectedRole.label}; use standard Copy Import.",
            )
        }
        val safeName = ModelCatalog.sanitizeFilename(
            descriptor.displayName.ifBlank { fallbackDisplayNameForRole(expectedRole) },
        )
        if (HarmonyBinaryValidator.isBlockedEngineFilename(safeName)) {
            return HarmonyBinaryValidator.validateBytes(ByteArray(0), safeName, expectedRole)
        }
        if (descriptor.fd < 0 || !descriptor.isRegularSeekable || descriptor.sizeBytes <= 0L) {
            return HarmonyBinaryValidator.ValidationResult(
                valid = false,
                errorMessage = "Selected SAF document is not a regular seekable local file; use standard Copy Import instead.",
            )
        }
        if (!descriptor.isProcFdReopenable) {
            return HarmonyBinaryValidator.ValidationResult(
                valid = false,
                errorMessage = "This storage provider blocks direct /proc/self/fd read-only re-open under Android Scoped Storage (EACCES). Turn OFF zero-copy mount to Copy Import instead.",
            )
        }
        return HarmonyBinaryValidator.validateBytes(
            headerBytes = descriptor.headerPrefix,
            fileName = safeName,
            expectedRole = expectedRole,
        )
    }

    /**
     * Takes a persistable read-only SAF permission, verifies regular seekable FD + magic bytes
     * via `Os.pread()` (0 bytes copied to F2FS!), and returns the verified mount inspection result.
     */
    fun inspectAndTakePersistableMount(
        context: Context,
        uri: Uri,
        expectedRole: ModelRole,
    ): MountInspectionResult {
        val uriString = uri.toString()
        val fallbackName = fallbackDisplayNameForRole(expectedRole)
        if (!supportsZeroCopyMount(expectedRole)) {
            return MountInspectionResult(
                uriString = uriString,
                displayName = fallbackName,
                sizeBytes = 0L,
                validation = HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Zero-copy SAF mount is unsupported for ${expectedRole.label}; use standard Copy Import.",
                ),
            )
        }
        val cr = context.contentResolver
        val rawName = queryDisplayName(context, uri)
            ?.takeIf { it.isNotBlank() }
            ?: displayNameForPath(uriString, fallback = fallbackName)
        val safeName = ModelCatalog.sanitizeFilename(rawName)
        if (HarmonyBinaryValidator.isBlockedEngineFilename(safeName)) {
            return MountInspectionResult(
                uriString = uriString,
                displayName = safeName,
                sizeBytes = 0L,
                validation = HarmonyBinaryValidator.validateBytes(ByteArray(0), safeName, expectedRole),
            )
        }

        val hadGrantBefore = hasPersistedReadGrant(context, uriString)
        val persistedOk = hadGrantBefore || (
            runCatching {
                cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            }.getOrDefault(false) && hasPersistedReadGrant(context, uriString)
            )

        if (!persistedOk) {
            return MountInspectionResult(
                uriString = uriString,
                displayName = safeName,
                sizeBytes = 0L,
                validation = HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "This file provider does not support persistent zero-copy access. Turn OFF zero-copy mount to Copy Import instead.",
                ),
            )
        }

        fun releaseFreshGrantOnFailure() {
            if (!hadGrantBefore) {
                runCatching {
                    cr.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }

        val opened = openAndroidSlotDescriptor(context, uriString, expectedRole)
        val desc = opened.getOrElse { err ->
            releaseFreshGrantOnFailure()
            return MountInspectionResult(
                uriString = uriString,
                displayName = safeName,
                sizeBytes = 0L,
                validation = HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = err.message ?: "Unable to open selected document for zero-copy mount.",
                ),
            )
        }
        return desc.closeable.use {
            val validation = validateOpenedDescriptor(desc, expectedRole)
            if (!validation.valid) {
                releaseFreshGrantOnFailure()
            }
            MountInspectionResult(
                uriString = uriString,
                displayName = safeName,
                sizeBytes = desc.sizeBytes,
                validation = validation,
                newlyPersistedGrant = validation.valid && !hadGrantBefore,
            )
        }
    }

    /**
     * Re-validates an already-mounted `content://` URI (checks persisted read grant, regular
     * seekable FD, and Harmony container magic bytes) without copying any data.
     */
    fun validateMountedUri(
        context: Context,
        uriString: String,
        expectedRole: ModelRole,
    ): HarmonyBinaryValidator.ValidationResult {
        val trimmed = uriString.trim()
        if (!isContentUri(trimmed)) {
            return HarmonyBinaryValidator.ValidationResult(
                valid = false,
                errorMessage = "Expected a SAF content:// URI.",
            )
        }
        if (!supportsZeroCopyMount(expectedRole)) {
            return HarmonyBinaryValidator.ValidationResult(
                valid = false,
                errorMessage = "Zero-copy SAF mount is unsupported for ${expectedRole.label}; use standard Copy Import.",
            )
        }
        if (!hasPersistedReadGrant(context, trimmed)) {
            return HarmonyBinaryValidator.ValidationResult(
                valid = false,
                errorMessage = "SAF read permission expired or was revoked. Pick the file again.",
            )
        }
        val opened = openAndroidSlotDescriptor(context, trimmed, expectedRole)
        val desc = opened.getOrElse { err ->
            return HarmonyBinaryValidator.ValidationResult(
                valid = false,
                errorMessage = err.message ?: "Unable to open mounted SAF document.",
            )
        }
        return desc.closeable.use {
            validateOpenedDescriptor(desc, expectedRole)
        }
    }

    /**
     * Engine/background availability check supporting both regular filesystem paths and persisted
     * zero-copy SAF `content://` URIs (checks regular seekable FD with `size > 0`).
     */
    fun isPathAvailableForEngine(context: Context, path: String): Boolean {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return false
        if (!isContentUri(trimmed)) {
            val f = File(trimmed)
            return f.isFile && f.length() > 0L
        }
        if (!hasPersistedReadGrant(context, trimmed)) return false
        val opened = openAndroidSlotDescriptor(context, trimmed, ModelRole.TRUNK)
        val desc = opened.getOrNull() ?: return false
        return desc.closeable.use {
            desc.fd >= 0 && desc.isRegularSeekable && desc.isProcFdReopenable && desc.sizeBytes > 0L
        }
    }

    fun androidSlotOpener(context: Context): SlotFdOpener = SlotFdOpener { uriString, role ->
        openAndroidSlotDescriptor(context, uriString, role)
    }

    private fun openAndroidSlotDescriptor(
        context: Context,
        uriString: String,
        expectedRole: ModelRole,
    ): Result<OpenedSlotDescriptor> {
        val uri = runCatching { Uri.parse(uriString.trim()) }.getOrElse {
            return Result.failure(IllegalArgumentException("Malformed SAF URI."))
        }
        val pfd: ParcelFileDescriptor = try {
            context.contentResolver.openFileDescriptor(uri, "r")
                ?: return Result.failure(IllegalStateException("Provider returned null file descriptor."))
        } catch (t: Throwable) {
            return Result.failure(
                IllegalStateException("Unable to open SAF document (permission revoked or file moved): ${t.message ?: t.javaClass.simpleName}"),
            )
        }

        return try {
            val rawFd = pfd.fd
            val fileDescriptor = pfd.fileDescriptor
            val st = Os.fstat(fileDescriptor)
            val isReg = OsConstants.S_ISREG(st.st_mode)
            val statSize = when {
                st.st_size > 0L -> st.st_size
                pfd.statSize > 0L -> pfd.statSize
                else -> -1L
            }
            if (!isReg || statSize <= 0L) {
                runCatching { pfd.close() }
                return Result.failure(
                    IllegalStateException("Selected SAF document is not a regular seekable local file; use Copy Import instead."),
                )
            }
            // Use Os.pread() at offset 0: proves seekable pread support (pipes throw ESPIPE),
            // never mutates file offset, and never closes the ParcelFileDescriptor!
            val toRead = minOf(statSize, HarmonyBinaryValidator.HEADER_PEEK_BYTES.toLong()).toInt()
            val buf = ByteArray(toRead)
            var totalRead = 0
            while (totalRead < toRead) {
                val n = Os.pread(fileDescriptor, buf, totalRead, toRead - totalRead, totalRead.toLong())
                if (n <= 0) break
                totalRead += n
            }
            val headerBytes = if (totalRead == toRead) buf else buf.copyOf(totalRead)
            // Probe /proc/self/fd/<fd> read-only re-open explicitly: native C engine opens model
            // paths via open("/proc/self/fd/<fd>", O_RDONLY) / fopen(..., "rb"), which re-runs
            // Linux DAC/SELinux/FUSE checks under Scoped Storage (failing with EACCES on providers
            // that disallow procfs symlink re-open). Fail closed here so broken profiles never save!
            val procPath = "/proc/self/fd/$rawFd"
            val procReopenable = try {
                val probeFd = Os.open(procPath, OsConstants.O_RDONLY, 0)
                runCatching { Os.close(probeFd) }
                true
            } catch (_: Throwable) {
                false
            }
            if (!procReopenable) {
                runCatching { pfd.close() }
                return Result.failure(
                    IllegalStateException(
                        "This storage provider blocks direct /proc/self/fd read-only re-open under Android Scoped Storage (EACCES). Turn OFF zero-copy mount to Copy Import instead.",
                    ),
                )
            }
            val displayName = queryDisplayName(context, uri)
                ?.takeIf { it.isNotBlank() }
                ?: displayNameForPath(uriString, fallback = fallbackDisplayNameForRole(expectedRole))
            Result.success(
                OpenedSlotDescriptor(
                    fd = rawFd,
                    sizeBytes = statSize,
                    isRegularSeekable = true,
                    displayName = displayName,
                    headerPrefix = headerBytes,
                    closeable = pfd,
                    isProcFdReopenable = true,
                ),
            )
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            Result.failure(
                IllegalStateException("SAF document does not support seekable read-only access: ${t.message ?: t.javaClass.simpleName}"),
            )
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx)?.trim() else null
            } else {
                null
            }
        }
    }.getOrNull()
}

/**
 * Owns all live read-only SAF `ParcelFileDescriptor`s mounted for a single `:engine` startup
 * session and maps any `content://` slots in [HarmonyEngineService.StartConfig] to
 * `/proc/self/fd/<fd>` paths without changing the JNI ABI.
 *
 * Call [close] strictly after `HarmonyNative.safeStopServer()` completes (or immediately if
 * engine startup fails/cancels before entering native code).
 */
class SafZeroCopyMountSession private constructor(
    val resolvedModelPath: String,
    val modelBytes: Long,
    val modelDisplayName: String,
    val resolvedTokenizerPath: String,
    val tokenizerBytes: Long,
    val resolvedEngramPath: String,
    val resolvedDflash2Path: String,
    val resolvedVisionPath: String,
    val mountedSlotCount: Int,
    private val ownedDescriptors: List<Closeable>,
) : Closeable {

    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (c in ownedDescriptors) {
            runCatching { c.close() }
        }
    }

    sealed interface MountOutcome {
        data class Ready(val session: SafZeroCopyMountSession) : MountOutcome
        data class Failed(val title: String, val message: String) : MountOutcome
    }

    companion object {
        fun mountForStartConfig(
            context: Context,
            cfg: HarmonyEngineService.StartConfig,
        ): MountOutcome = mountForStartConfig(
            cfg = cfg,
            opener = SafZeroCopyByomMount.androidSlotOpener(context),
        )

        /**
         * Resolves both regular filesystem paths and `content://` SAF URIs in [cfg].
         *
         * - Required slots (`modelPath`, `tokenizerPath`): fail closed on missing/unreadable/ELF/
         *   corrupt files, closing every previously opened FD before returning [MountOutcome.Failed].
         * - Optional slots (`engramPath`, `dflash2Path`, `visionPath`): invalid/missing optional
         *   slots are closed and omitted (`""`) matching regular filesystem behavior.
         */
        fun mountForStartConfig(
            cfg: HarmonyEngineService.StartConfig,
            opener: SafZeroCopyByomMount.SlotFdOpener,
            onOptionalSlotSkipped: (ModelRole, String) -> Unit = { _, _ -> },
        ): MountOutcome {
            val owned = mutableListOf<Closeable>()
            var mountedCount = 0

            fun closeAllOwned() {
                for (c in owned) {
                    runCatching { c.close() }
                }
                owned.clear()
            }

            fun resolveSlot(
                rawPath: String,
                role: ModelRole,
                required: Boolean,
            ): Triple<String, Long, String>? {
                val trimmed = rawPath.trim()
                if (trimmed.isEmpty()) {
                    return if (required) null else Triple("", 0L, "")
                }
                if (!SafZeroCopyByomMount.isContentUri(trimmed)) {
                    val f = File(trimmed)
                    return if (f.isFile && f.length() > 0L) {
                        Triple(f.absolutePath, f.length(), f.name)
                    } else if (required) {
                        null
                    } else {
                        Triple("", 0L, "")
                    }
                }
                val opened = opener.openReadOnly(trimmed, role)
                val desc = opened.getOrElse { err ->
                    if (!required) {
                        onOptionalSlotSkipped(role, err.message ?: "open failed")
                        return Triple("", 0L, "")
                    }
                    return null
                }
                val validation = SafZeroCopyByomMount.validateOpenedDescriptor(desc, role)
                if (!validation.valid) {
                    runCatching { desc.closeable.close() }
                    if (!required) {
                        onOptionalSlotSkipped(role, validation.errorMessage)
                        return Triple("", 0L, "")
                    }
                    throw IllegalStateException(
                        validation.errorMessage.ifBlank { "Invalid zero-copy SAF ${role.label.lowercase(Locale.ROOT)} file." },
                    )
                }
                owned += desc.closeable
                mountedCount++
                return Triple(desc.procFdPath, desc.sizeBytes, desc.displayName)
            }

            return try {
                val model = resolveSlot(cfg.modelPath, ModelRole.TRUNK, required = true)
                if (model == null) {
                    closeAllOwned()
                    val msg = if (SafZeroCopyByomMount.isContentUri(cfg.modelPath)) {
                        "Zero-copy SAF model unavailable (permission revoked or external file moved). Re-pick in Developer Options -> BYOM."
                    } else {
                        "Model file missing. Download Qwen4 in Welcome or Models tab first."
                    }
                    return MountOutcome.Failed("Harmony Engine Idle", msg)
                }

                val tok = resolveSlot(cfg.tokenizerPath, ModelRole.TOKENIZER, required = true)
                if (tok == null) {
                    closeAllOwned()
                    val msg = if (SafZeroCopyByomMount.isContentUri(cfg.tokenizerPath)) {
                        "Zero-copy SAF tokenizer unavailable. Re-pick tokenizer or use Official Tokenizer in Developer Options -> BYOM."
                    } else {
                        "Tokenizer (tokenizer.q4t) missing. Download it in the Models tab."
                    }
                    return MountOutcome.Failed("Harmony Engine Idle", msg)
                }

                val engram = resolveSlot(cfg.engramPath, ModelRole.ENGRAM, required = false) ?: Triple("", 0L, "")
                val dflash2 = resolveSlot(cfg.dflash2Path, ModelRole.DFLASH2, required = false) ?: Triple("", 0L, "")
                val vision = resolveSlot(cfg.visionPath, ModelRole.VISION, required = false) ?: Triple("", 0L, "")

                MountOutcome.Ready(
                    SafZeroCopyMountSession(
                        resolvedModelPath = model.first,
                        modelBytes = model.second,
                        modelDisplayName = model.third.ifBlank {
                            SafZeroCopyByomMount.displayNameForPath(cfg.modelPath, fallback = "Qwen4-35B-A3B")
                        },
                        resolvedTokenizerPath = tok.first,
                        tokenizerBytes = tok.second,
                        resolvedEngramPath = engram.first,
                        resolvedDflash2Path = dflash2.first,
                        resolvedVisionPath = vision.first,
                        mountedSlotCount = mountedCount,
                        ownedDescriptors = owned.toList(),
                    ),
                )
            } catch (t: Throwable) {
                closeAllOwned()
                MountOutcome.Failed(
                    title = "Harmony BYOM Guard",
                    message = t.message ?: "Blocked invalid zero-copy SAF BYOM artifact.",
                )
            }
        }
    }
}
