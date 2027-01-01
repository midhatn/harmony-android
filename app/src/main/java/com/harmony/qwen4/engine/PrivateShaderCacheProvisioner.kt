// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.util.Locale

/**
 * Provisioner for app-private `0700` OpenCL & Vulkan shader/pipeline cache paths consumed by
 * Harmony's native engines (`src_img/q4_img_vae_ocl.c` via `HARMONY_OCL_CACHE_DIR` and
 * `src/tier2_gpu_vk.c` via `Q4_VK_PIPELINE_CACHE`).
 *
 * Security & correctness invariants (`#129` + `#3960` + `#3945`):
 * - Uses Android's OS-managed `context.codeCacheDir` (falling back to `context.cacheDir` only if
 *   unavailable), which is app-private, excluded from cloud backup, and auto-cleared on APK upgrade.
 * - Strictly refuses world-writable / shared directories (`/tmp`, `/data/local/tmp`, `/sdcard`,
 *   `/storage/emulated`, relative paths, `..` traversals) and pre-planted symlinks.
 * - Enforces POSIX mode `0700` (`S_IRWXU`, zero group/other write bits: `(st_mode & 0022) == 0`)
 *   matching `ocl_dir_is_private()` and `q4_vk_pipeline_cache_load_file()` verbatim, unlocking
 *   warm OpenCL v10 VAE binary hits (`bin=hit`, saving ~965 ms cold compile per FLUX.2 run) and
 *   warm Vulkan `FITQ2` Pass-B pipeline hits across `:engine` restarts.
 */
object PrivateShaderCacheProvisioner {

    const val OPENCL_CACHE_SUBDIR: String = "harmony_ocl_cache"
    const val VULKAN_CACHE_SUBDIR: String = "harmony_vk_cache"
    const val FLASHKV_CACHE_SUBDIR: String = "harmony_flashkv"
    const val VULKAN_CACHE_FILENAME: String = "q4_vk_pipeline_cache.bin"
    const val POSIX_MODE_0700: Int = 0x1C0 // octal 0700 (owner rwx only)
    const val POSIX_MODE_0600: Int = 0x180 // octal 0600 (owner rw only)
    const val POSIX_GROUP_OTHER_MASK: Int = 0x3F // octal 0077 (zero group/other rwx bits)
    const val POSIX_GROUP_OTHER_WRITE_MASK: Int = 0x12 // octal 0022
    const val STALE_TMP_AGE_MS: Long = 10L * 60L * 1000L

    private val FORBIDDEN_PATH_PREFIXES = listOf(
        "/tmp",
        "/var/tmp",
        "/data/tmp",
        "/data/local/tmp",
        "/dev/shm",
        "/sdcard",
        "/storage/emulated",
        "/storage/self",
        "/mnt/sdcard",
        "/mnt/user",
    )

    /**
     * Returns `true` if [rawPath] is blank, relative, traverses `..`, or targets a shared /
     * world-writable root prohibited by `#129`.
     */
    fun isForbiddenSharedPath(rawPath: String): Boolean {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return true
        val normalized = trimmed.replace('\\', '/')
        if (normalized.contains('\u0000')) return true
        if (!normalized.startsWith("/") && !(normalized.length >= 3 && normalized[1] == ':' && normalized[2] == '/')) {
            return true
        }
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) return true
        val lower = normalized.lowercase(Locale.ROOT)
        for (prefix in FORBIDDEN_PATH_PREFIXES) {
            if (lower == prefix || lower.startsWith("$prefix/")) return true
        }
        return false
    }

    /**
     * Pure path/filesystem verification that [dirPath] is an existing, non-symlink, non-shared
     * directory safe to export as `HARMONY_OCL_CACHE_DIR`.
     */
    fun isSafePrivateDirectoryPath(dirPath: String): Boolean {
        val trimmed = dirPath.trim()
        if (isForbiddenSharedPath(trimmed)) return false
        val dir = File(trimmed)
        if (isSymbolicLinkSafe(dir)) return false
        if (!dir.isDirectory || !dir.canRead() || !dir.canWrite()) return false
        val canonical = runCatching { dir.canonicalFile }.getOrNull() ?: return false
        if (isForbiddenSharedPath(canonical.absolutePath) || isSymbolicLinkSafe(canonical)) return false
        return true
    }

    /**
     * Pure path/filesystem verification that [filePath] resides inside a safe private directory
     * and is not a pre-planted symlink or directory, safe to export as `Q4_VK_PIPELINE_CACHE`.
     */
    fun isSafePrivateFilePath(filePath: String): Boolean {
        val trimmed = filePath.trim()
        if (isForbiddenSharedPath(trimmed)) return false
        if (trimmed.endsWith("/") || trimmed.endsWith("\\")) return false
        val file = File(trimmed)
        val parent = file.parentFile ?: return false
        if (!isSafePrivateDirectoryPath(parent.absolutePath)) return false
        if (isSymbolicLinkSafe(file)) return false
        if (file.exists() && !file.isFile) return false
        val canonicalParent = runCatching { parent.canonicalFile }.getOrNull() ?: return false
        if (isForbiddenSharedPath(canonicalParent.absolutePath)) return false
        return true
    }

    /**
     * Provisions an owner-only `0700` private subdirectory under [baseDir], rejecting symlinks
     * and shared roots and pruning stale orphan `*.tmp.*` crash debris.
     */
    fun provisionPrivateDirectory(
        baseDir: File,
        subdirName: String,
        enforceOwnerOnly0700: (File) -> Boolean = ::applyAndVerifyOwnerOnly0700,
        nowMs: Long = System.currentTimeMillis(),
    ): File? {
        val cleanSub = subdirName.trim()
        if (cleanSub.isEmpty() || cleanSub.contains('/') || cleanSub.contains('\\') || cleanSub.contains("..")) {
            return null
        }
        val basePath = baseDir.absolutePath
        if (isForbiddenSharedPath(basePath) || isSymbolicLinkSafe(baseDir)) {
            return null
        }
        if (!baseDir.exists()) {
            runCatching { baseDir.mkdirs() }
        }
        if (!baseDir.isDirectory || isSymbolicLinkSafe(baseDir)) {
            return null
        }

        val target = File(baseDir, cleanSub)
        if (isSymbolicLinkSafe(target)) {
            // Fail closed on pre-planted symlinks (never follow!)
            runCatching { target.delete() }
            if (isSymbolicLinkSafe(target) || target.exists()) return null
        }
        if (target.exists() && !target.isDirectory) {
            return null
        }
        if (!target.exists() && !target.mkdirs() && !target.isDirectory) {
            return null
        }
        if (isSymbolicLinkSafe(target) || !target.isDirectory) {
            return null
        }
        if (!enforceOwnerOnly0700(target)) {
            return null
        }
        val canonical = runCatching { target.canonicalFile }.getOrElse { target }
        if (isForbiddenSharedPath(canonical.absolutePath) || isSymbolicLinkSafe(canonical)) {
            return null
        }
        pruneStaleTempFiles(canonical, nowMs = nowMs)
        return canonical
    }

    /**
     * Provisions `<codeCacheDir>/harmony_ocl_cache` (`0700`) for `HARMONY_OCL_CACHE_DIR`
     * (`src_img/q4_img_vae_ocl.c`, unlocking warm Adreno 840 OpenCL v10 VAE `bin=hit`).
     */
    fun provisionOpenClCacheDir(context: Context): String? {
        val base = resolveAppCodeCacheBase(context) ?: return null
        val dir = provisionPrivateDirectory(base, OPENCL_CACHE_SUBDIR) ?: return null
        return dir.absolutePath.takeIf { isSafePrivateDirectoryPath(it) }
    }

    /**
     * Provisions `<cacheDir>/harmony_flashkv` (`0700`) for `HARMONY_CACHE_DIR`
     * (`src/q4_flashadapter_kv.c:fa_resolve_temp_dir()`), giving FlashAdapter-KV an
     * app-private writable F2FS spill directory for `>16,384`-token contexts on Android
     * (files are created with `O_CREAT|O_EXCL|O_NOFOLLOW`, unlinked immediately on open,
     * and encrypted with ephemeral AES-256-GCM AEAD).
     */
    fun provisionFlashKvCacheDir(context: Context): String? {
        val base = runCatching { context.cacheDir }.getOrNull()
            ?: resolveAppCodeCacheBase(context)
            ?: return null
        val dir = provisionPrivateDirectory(base, FLASHKV_CACHE_SUBDIR) ?: return null
        return dir.absolutePath.takeIf { isSafePrivateDirectoryPath(it) }
    }

    /**
     * Provisions `<codeCacheDir>/harmony_vk_cache/q4_vk_pipeline_cache.bin` (parent dir `0700`)
     * for `Q4_VK_PIPELINE_CACHE` (`src/tier2_gpu_vk.c`, unlocking warm Vulkan `FITQ2` Pass-B).
     */
    fun provisionVulkanPipelineCacheFilePath(context: Context): String? {
        val base = resolveAppCodeCacheBase(context) ?: return null
        return provisionVulkanPipelineCacheFileInBase(base)
    }

    internal fun provisionVulkanPipelineCacheFileInBase(
        baseDir: File,
        enforceOwnerOnly0700: (File) -> Boolean = ::applyAndVerifyOwnerOnly0700,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        val dir = provisionPrivateDirectory(
            baseDir = baseDir,
            subdirName = VULKAN_CACHE_SUBDIR,
            enforceOwnerOnly0700 = enforceOwnerOnly0700,
            nowMs = nowMs,
        ) ?: return null
        val cacheFile = File(dir, VULKAN_CACHE_FILENAME)
        if (isSymbolicLinkSafe(cacheFile)) {
            runCatching { cacheFile.delete() }
            if (isSymbolicLinkSafe(cacheFile) || cacheFile.exists()) return null
        }
        if (cacheFile.exists()) {
            if (!cacheFile.isFile) return null
            if (!verifyExistingRegularFileOwnerOnly(cacheFile)) return null
        }
        val path = cacheFile.absolutePath
        return path.takeIf { isSafePrivateFilePath(it) }
    }

    /**
     * Removes stale orphan `*.tmp.*` files left behind if a native process was killed mid-atomic-save,
     * strictly skipping symlinks, directories, and live cache `.bin` files.
     */
    fun pruneStaleTempFiles(
        cacheDir: File,
        nowMs: Long = System.currentTimeMillis(),
        staleAgeMs: Long = STALE_TMP_AGE_MS,
    ): Int {
        if (!cacheDir.isDirectory || isSymbolicLinkSafe(cacheDir)) return 0
        val entries = cacheDir.listFiles() ?: return 0
        var removed = 0
        for (entry in entries) {
            if (isSymbolicLinkSafe(entry) || !entry.isFile) continue
            val name = entry.name
            val isTemp = name.contains(".tmp.") || name.endsWith(".tmp")
            if (!isTemp) continue
            val ageMs = (nowMs - entry.lastModified()).coerceAtLeast(0L)
            if (ageMs >= staleAgeMs) {
                if (runCatching { entry.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
        }
        return removed
    }

    private fun resolveAppCodeCacheBase(context: Context): File? =
        runCatching { context.codeCacheDir }.getOrNull()
            ?: runCatching { context.cacheDir }.getOrNull()

    private fun isSymbolicLinkSafe(file: File): Boolean = runCatching {
        Files.isSymbolicLink(file.toPath())
    }.getOrDefault(false)

    private fun applyAndVerifyOwnerOnly0700(dir: File): Boolean {
        // Real Android path: Os.chmod(0700) + Os.lstat verification matching native C checks.
        // Strictly fail closed on ErrnoException (EPERM/ELOOP/ENOENT) or non-owner/loose mode!
        try {
            Os.chmod(dir.absolutePath, POSIX_MODE_0700)
            val st = Os.lstat(dir.absolutePath)
            if (st != null) {
                val isDir = OsConstants.S_ISDIR(st.st_mode)
                val ownedBySelf = st.st_uid == Os.getuid()
                val noGroupOtherBits = (st.st_mode and POSIX_GROUP_OTHER_MASK) == 0
                return isDir && ownedBySelf && noGroupOtherBits
            }
            // st == null occurs only on pure-JVM unit-test android.jar stubs (returnDefaultValues = true)
        } catch (_: ErrnoException) {
            return false
        } catch (t: Throwable) {
            if (!isAndroidStubNotMocked(t)) return false
        }
        return runCatching {
            dir.setReadable(false, false)
            dir.setReadable(true, true)
            dir.setWritable(false, false)
            dir.setWritable(true, true)
            dir.setExecutable(false, false)
            dir.setExecutable(true, true)
            dir.isDirectory && dir.canRead() && dir.canWrite()
        }.getOrDefault(false)
    }

    private fun verifyExistingRegularFileOwnerOnly(file: File): Boolean {
        try {
            val st = Os.lstat(file.absolutePath)
            if (st != null) {
                val isReg = OsConstants.S_ISREG(st.st_mode)
                val ownedBySelf = st.st_uid == Os.getuid()
                if (!isReg || !ownedBySelf) return false
                if ((st.st_mode and POSIX_GROUP_OTHER_MASK) != 0) {
                    Os.chmod(file.absolutePath, POSIX_MODE_0600)
                    val st2 = Os.lstat(file.absolutePath) ?: return false
                    if (!OsConstants.S_ISREG(st2.st_mode) || st2.st_uid != Os.getuid()) return false
                    if ((st2.st_mode and POSIX_GROUP_OTHER_MASK) != 0) return false
                }
                return true
            }
        } catch (_: ErrnoException) {
            return false
        } catch (t: Throwable) {
            if (!isAndroidStubNotMocked(t)) return false
        }
        return file.isFile && !isSymbolicLinkSafe(file)
    }

    private fun isAndroidStubNotMocked(t: Throwable): Boolean =
        t is RuntimeException && t.message.orEmpty().contains("not mocked", ignoreCase = true)
}
