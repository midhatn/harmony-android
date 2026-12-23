// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

data class CachedFileFingerprint(
    val path: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val sha256: String,
)

/**
 * Persisted `(path, size, mtime) -> SHA-256` verification cache so cold-starting the Models tab
 * never re-hashes multi-GB `.q4rm` / `.q4e` / `.q4d` files on disk unless size or `mtime` changed.
 *
 * Uses atomic `tmp + rename` persistence and zero external Gradle dependencies.
 */
class ModelFingerprintCache(
    private val cacheFile: File,
) {
    private val lock = Any()
    private val entries = linkedMapOf<String, CachedFileFingerprint>()
    private var loaded = false

    fun getOrComputeSha256(
        file: File,
        computeSha: (File) -> String = ResumableHttpDownloader::computeSha256,
    ): Pair<String, Boolean> {
        require(file.isFile) { "Cannot fingerprint non-existent file: ${file.name}" }
        val key = file.canonicalPath
        val size = file.length()
        val mtime = file.lastModified()

        synchronized(lock) {
            ensureLoadedLocked()
            val cached = entries[key]
            if (cached != null &&
                cached.sizeBytes == size &&
                cached.lastModifiedMs == mtime &&
                cached.sha256.length == 64
            ) {
                return cached.sha256 to true
            }
        }

        val freshSha = computeSha(file).trim().lowercase(Locale.ROOT)
        synchronized(lock) {
            ensureLoadedLocked()
            // Re-stat before caching so concurrent replacement/mutation during multi-GB hashing
            // cannot poison the cache with a mismatched (size, mtime, sha256) tuple.
            if (file.isFile &&
                file.length() == size &&
                file.lastModified() == mtime &&
                freshSha.length == 64
            ) {
                entries[key] = CachedFileFingerprint(
                    path = key,
                    sizeBytes = size,
                    lastModifiedMs = mtime,
                    sha256 = freshSha,
                )
                persistLocked()
            }
        }
        return freshSha to false
    }

    fun getCachedIfValid(file: File): String? {
        if (!file.isFile) return null
        val key = file.canonicalPath
        val size = file.length()
        val mtime = file.lastModified()
        synchronized(lock) {
            ensureLoadedLocked()
            val cached = entries[key] ?: return null
            return cached.sha256.takeIf {
                cached.sizeBytes == size && cached.lastModifiedMs == mtime && it.length == 64
            }
        }
    }

    fun invalidate(file: File) {
        val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        synchronized(lock) {
            ensureLoadedLocked()
            if (entries.remove(key) != null) {
                persistLocked()
            }
        }
    }

    fun pruneMissingFiles(): Int {
        synchronized(lock) {
            ensureLoadedLocked()
            val toRemove = entries.keys.filter { !File(it).isFile }
            if (toRemove.isEmpty()) return 0
            toRemove.forEach { entries.remove(it) }
            persistLocked()
            return toRemove.size
        }
    }

    fun entryCount(): Int = synchronized(lock) {
        ensureLoadedLocked()
        entries.size
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!cacheFile.isFile) return
        runCatching {
            val root = JSONObject(cacheFile.readText(Charsets.UTF_8))
            val mapObj = root.optJSONObject("entries") ?: return@runCatching
            val keys = mapObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = mapObj.optJSONObject(k) ?: continue
                val sz = obj.optLong("size", -1L)
                val mt = obj.optLong("mtime", -1L)
                val sha = obj.optString("sha256", "").trim().lowercase(Locale.ROOT)
                if (sz >= 0L && mt >= 0L && sha.length == 64) {
                    entries[k] = CachedFileFingerprint(k, sz, mt, sha)
                }
            }
        }
    }

    private fun persistLocked() {
        runCatching {
            cacheFile.parentFile?.mkdirs()
            val mapObj = JSONObject()
            for ((k, v) in entries) {
                mapObj.put(
                    k,
                    JSONObject().apply {
                        put("size", v.sizeBytes)
                        put("mtime", v.lastModifiedMs)
                        put("sha256", v.sha256)
                    },
                )
            }
            val root = JSONObject().apply {
                put("version", 1)
                put("entries", mapObj)
            }
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.${UUID.randomUUID()}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(root.toString().toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            // Atomic POSIX rename replaces destination without deleting first.
            if (!tmp.renameTo(cacheFile)) {
                tmp.copyTo(cacheFile, overwrite = true)
                tmp.delete()
            }
        }
    }
}
