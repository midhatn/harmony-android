// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.harmony.qwen4.ocr.WaraqaPageResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Deterministic cache key binding an attachment URI to its content metadata (`sizeBytes` +
 * `lastModifiedMs`) and processing [variant] (e.g., `"img:1024"`, `"doc"`, `"ocr"`, `"doc_chunks"`).
 *
 * Any in-place modification to the underlying file changes `(sizeBytes, lastModifiedMs)`, producing
 * a different [keyHash] so stale cached payloads are automatically invalidated and evicted.
 */
data class AttachmentCacheKey(
    val uriString: String,
    val sizeBytes: Long = -1L,
    val lastModifiedMs: Long = -1L,
    val variant: String = VARIANT_DEFAULT,
) {
    /** Logical slot identifying the attachment + processing kind independent of file version. */
    val slotKey: String = "${uriString.trim()}\u0000${variant.trim()}"

    /** Full content-versioned SHA-256 hash (`uri + size + mtime + variant`). */
    val keyHash: String = computeKeyHash(uriString, sizeBytes, lastModifiedMs, variant)

    companion object {
        const val VARIANT_DEFAULT: String = "default"
        const val VARIANT_DOCUMENT: String = "doc"
        const val VARIANT_DOC_CHUNKS: String = "doc_chunks"
        const val VARIANT_OCR: String = "ocr"

        fun imageVariant(maxDim: Int): String = "img:${maxDim.coerceAtLeast(64)}"

        fun computeKeyHash(
            uriString: String,
            sizeBytes: Long,
            lastModifiedMs: Long,
            variant: String,
        ): String {
            val md = MessageDigest.getInstance("SHA-256")
            fun feed(s: String) {
                val b = s.toByteArray(Charsets.UTF_8)
                md.update(b.size.toString().toByteArray(Charsets.UTF_8))
                md.update(':'.code.toByte())
                md.update(b)
                md.update('\u0000'.code.toByte())
            }
            feed(uriString.trim())
            feed(sizeBytes.toString())
            feed(lastModifiedMs.toString())
            feed(variant.trim())
            return md.digest().joinToString("") { "%02x".format(Locale.US, it) }
        }
    }
}

/**
 * Pre-processed attachment payload stored inside [SpeculativeAttachmentPrewarmer]'s bounded RAM LRU.
 * Never retains raw `android.graphics.Bitmap` instances so memory stays compact and GC-friendly.
 */
sealed interface PrewarmedAttachmentPayload {
    data class ImagePayload(
        val attachment: MediaAttachment,
        val normalizedMaxDim: Int,
    ) : PrewarmedAttachmentPayload

    data class DocumentPayload(
        val document: AttachedDocument,
    ) : PrewarmedAttachmentPayload

    data class DocumentChunksPayload(
        val documentId: String,
        val chunks: List<DocumentChunk>,
    ) : PrewarmedAttachmentPayload

    data class OcrPayload(
        val pageResult: WaraqaPageResult,
    ) : PrewarmedAttachmentPayload
}

data class SpeculativePrewarmStats(
    val hits: Int = 0,
    val misses: Int = 0,
    val inFlightJoins: Int = 0,
    val cancellations: Int = 0,
    val evictions: Int = 0,
    val staleInvalidations: Int = 0,
    val activeJobs: Int = 0,
    val cachedEntries: Int = 0,
)

/**
 * Lifecycle-aware, cancellable speculative background attachment pre-processor (`Dispatchers.IO`).
 *
 * The instant a user adds an image or Office/PDF document — while they spend 5–10 seconds typing
 * their question — Harmony immediately runs off-main-thread image decode/resize/normalization,
 * Office `.docx`/`.xlsx`/`.pptx`/`.pdf` extraction + chunking, and optional Waraqa Arabic OCR
 * pre-extraction so tapping Send hits RAM immediately (`0` wasted duplicate work).
 *
 * Safety & memory guarantees:
 * - Bounded access-order LRU cache strictly `<= maxCacheEntries` (default `2` items).
 * - Keyed by content URI + `(sizeBytes, lastModifiedMs)` hash; changing size or mtime immediately
 *   cancels and invalidates stale entries for that URI.
 * - Instantly cancels in-flight work and frees cached entries when the user removes an attachment
 *   ([cancelForUri]) or leaves the screen / switches chat / trims memory ([cancelAll]).
 */
class SpeculativeAttachmentPrewarmer(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val clockMs: () -> Long = { monotonicClockMs() },
    private val maxEntryAgeMs: Long = DEFAULT_ENTRY_TTL_MS,
) {
    val maxEntries: Int = maxCacheEntries.coerceIn(1, MAX_ALLOWED_CACHE_ENTRIES)

    private data class CacheEntry(
        val key: AttachmentCacheKey,
        val payload: PrewarmedAttachmentPayload,
        val storedAtMs: Long,
    )

    private data class InFlightEntry(
        val key: AttachmentCacheKey,
        val deferred: Deferred<PrewarmedAttachmentPayload?>,
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(maxEntries + 1, 0.75f, true) {}
    private val inFlight = LinkedHashMap<String, InFlightEntry>()
    private var cacheClearGeneration: Long = 0L
    private val uriInvalidationGeneration = LinkedHashMap<String, Long>()
    private val slotInvalidationGeneration = LinkedHashMap<String, Long>()

    private var hitsCount: Int = 0
    private var missesCount: Int = 0
    private var inFlightJoinsCount: Int = 0
    private var cancellationsCount: Int = 0
    private var evictionsCount: Int = 0
    private var staleInvalidationsCount: Int = 0

    fun stats(): SpeculativePrewarmStats = synchronized(lock) {
        SpeculativePrewarmStats(
            hits = hitsCount,
            misses = missesCount,
            inFlightJoins = inFlightJoinsCount,
            cancellations = cancellationsCount,
            evictions = evictionsCount,
            staleInvalidations = staleInvalidationsCount,
            activeJobs = inFlight.size,
            cachedEntries = cache.size,
        )
    }

    /**
     * Non-suspending cache probe returning a fresh cached payload or `null` on miss/expiry.
     */
    fun peekCached(key: AttachmentCacheKey): PrewarmedAttachmentPayload? = synchronized(lock) {
        val now = clockMs()
        val entry = cache[key.keyHash] ?: return null
        if (isExpired(entry, now)) {
            cache.remove(key.keyHash)
            staleInvalidationsCount++
            return null
        }
        entry.payload
    }

    /**
     * Starts off-main-thread (`Dispatchers.IO`) speculative pre-processing immediately if [key] is
     * neither cached nor already in flight. Invalidates any stale entry sharing [key.slotKey] with
     * older `(sizeBytes, lastModifiedMs)`.
     */
    fun prewarm(
        key: AttachmentCacheKey,
        work: suspend () -> PrewarmedAttachmentPayload?,
    ): Job {
        val toCancel = ArrayList<Deferred<*>>()
        var newlyCreated: Deferred<PrewarmedAttachmentPayload?>? = null
        val resultJob: Job = synchronized(lock) {
            val now = clockMs()
            invalidateStaleForSlotLocked(key, toCancel)

            val existing = cache[key.keyHash]
            if (existing != null) {
                if (!isExpired(existing, now)) {
                    CompletableDeferred(existing.payload)
                } else {
                    cache.remove(key.keyHash)
                    staleInvalidationsCount++
                    val active = inFlight[key.keyHash]
                    if (active != null && !active.deferred.isCompleted && !active.deferred.isCancelled) {
                        active.deferred
                    } else {
                        createTrackedDeferredLocked(key, work).also { newlyCreated = it }
                    }
                }
            } else {
                val active = inFlight[key.keyHash]
                if (active != null && !active.deferred.isCompleted && !active.deferred.isCancelled) {
                    active.deferred
                } else {
                    createTrackedDeferredLocked(key, work).also { newlyCreated = it }
                }
            }
        }
        toCancel.forEach { it.cancel() }
        newlyCreated?.start()
        return resultJob
    }

    /**
     * Consumes a pre-warmed payload on Send (or attachment completion):
     * 1. **Instant cache hit**: returns immediately (`0` recomputation) if cached & fresh.
     * 2. **In-flight join**: awaits the already-running speculative coroutine if in flight (`0` duplicate work).
     * 3. **Fallback miss**: runs [fallbackCompute] on [ioDispatcher] (caching only when [retainInCache] is `true`).
     *
     * Distinguishes caller cancellation from speculative-deferred cancellation (e.g. `onTrimMemory()` or
     * `setUiForeground(false)` when opening a second picker), cleanly recovering via [fallbackCompute]
     * whenever the caller coroutine itself is still active.
     */
    suspend fun awaitOrCompute(
        key: AttachmentCacheKey,
        retainInCache: Boolean = true,
        fallbackCompute: suspend () -> PrewarmedAttachmentPayload?,
    ): PrewarmedAttachmentPayload? {
        val toCancel = ArrayList<Deferred<*>>()
        var newlyCreated: Deferred<PrewarmedAttachmentPayload?>? = null
        var joinedExisting = false
        var immediateHit: PrewarmedAttachmentPayload? = null
        var runUncachedDirect = false
        val cleanUri = key.uriString.trim()
        val slotKey = key.slotKey
        var startClearGen = 0L
        var startUriGen = 0L
        var startSlotGen = 0L
        val targetDeferred: Deferred<PrewarmedAttachmentPayload?>? = synchronized(lock) {
            val now = clockMs()
            invalidateStaleForSlotLocked(key, toCancel)
            startClearGen = cacheClearGeneration
            startUriGen = uriInvalidationGeneration[cleanUri] ?: 0L
            startSlotGen = slotInvalidationGeneration[slotKey] ?: 0L

            val cached = cache[key.keyHash]
            if (cached != null) {
                if (!isExpired(cached, now)) {
                    hitsCount++
                    immediateHit = cached.payload
                    null
                } else {
                    cache.remove(key.keyHash)
                    staleInvalidationsCount++
                    val active = inFlight[key.keyHash]
                    if (active != null && !active.deferred.isCompleted && !active.deferred.isCancelled) {
                        joinedExisting = true
                        inFlightJoinsCount++
                        active.deferred
                    } else {
                        missesCount++
                        if (retainInCache) {
                            createTrackedDeferredLocked(key, fallbackCompute).also { newlyCreated = it }
                        } else {
                            runUncachedDirect = true
                            null
                        }
                    }
                }
            } else {
                val active = inFlight[key.keyHash]
                if (active != null && !active.deferred.isCompleted && !active.deferred.isCancelled) {
                    joinedExisting = true
                    inFlightJoinsCount++
                    active.deferred
                } else {
                    missesCount++
                    if (retainInCache) {
                        createTrackedDeferredLocked(key, fallbackCompute).also { newlyCreated = it }
                    } else {
                        runUncachedDirect = true
                        null
                    }
                }
            }
        }
        toCancel.forEach { it.cancel() }
        newlyCreated?.start()
        if (immediateHit != null) return immediateHit
        if (runUncachedDirect) {
            return withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                try {
                    fallbackCompute()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
        }

        val result = try {
            targetDeferred?.await()
        } catch (ce: CancellationException) {
            // Re-throw ONLY if the caller coroutine itself was cancelled; if only the shared
            // speculative deferred was cancelled (e.g. onTrimMemory / picker onStop), recover cleanly!
            currentCoroutineContext().ensureActive()
            return withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val recovered = try {
                    fallbackCompute()
                } catch (ce2: CancellationException) {
                    throw ce2
                } catch (_: Throwable) {
                    null
                }
                if (recovered != null && retainInCache) {
                    synchronized(lock) {
                        val stillValidToCache = cacheClearGeneration == startClearGen &&
                            (uriInvalidationGeneration[cleanUri] ?: 0L) == startUriGen &&
                            (slotInvalidationGeneration[slotKey] ?: 0L) == startSlotGen
                        if (stillValidToCache) {
                            putLruLocked(key, recovered)
                        }
                    }
                }
                recovered
            }
        } catch (_: Throwable) {
            null
        }
        if (joinedExisting && result != null) {
            synchronized(lock) { hitsCount++ }
        }
        return result
    }

    /**
     * Cancels in-flight speculative prewarm jobs while optionally preserving completed RAM cache
     * entries (used when `Activity.onStop` fires while opening a second photo/document picker).
     */
    fun cancelSpeculativePrewarms(clearCache: Boolean = false) {
        cancelAll(clearCache = clearCache)
    }

    /**
     * Instantly cancels every in-flight pre-warm job AND frees every cached entry associated with
     * [uriString] (e.g., when the user removes a pending photo or document before sending).
     */
    fun cancelForUri(uriString: String) {
        val cleanUri = uriString.trim()
        if (cleanUri.isEmpty()) return
        val toCancel = ArrayList<Deferred<*>>()
        synchronized(lock) {
            bumpGenerationMapLocked(uriInvalidationGeneration, cleanUri)
            val flightIt = inFlight.entries.iterator()
            while (flightIt.hasNext()) {
                val e = flightIt.next()
                if (e.value.key.uriString.trim() == cleanUri) {
                    toCancel += e.value.deferred
                    flightIt.remove()
                    cancellationsCount++
                }
            }
            val cacheIt = cache.entries.iterator()
            while (cacheIt.hasNext()) {
                val e = cacheIt.next()
                if (e.value.key.uriString.trim() == cleanUri) {
                    cacheIt.remove()
                }
            }
        }
        toCancel.forEach { it.cancel() }
    }

    /**
     * Instantly cancels ALL in-flight speculative pre-processing jobs and optionally clears the
     * bounded RAM cache (invoked when leaving the screen, switching chats, on memory trim, or `onCleared`).
     */
    fun cancelAll(clearCache: Boolean = true) {
        val toCancel = ArrayList<Deferred<*>>()
        synchronized(lock) {
            for (entry in inFlight.values) {
                toCancel += entry.deferred
                cancellationsCount++
            }
            inFlight.clear()
            if (clearCache) {
                cacheClearGeneration++
                uriInvalidationGeneration.clear()
                slotInvalidationGeneration.clear()
                cache.clear()
            }
        }
        toCancel.forEach { it.cancel() }
    }

    fun onTrimMemory() {
        cancelAll(clearCache = true)
    }

    private fun isExpired(entry: CacheEntry, nowMs: Long): Boolean =
        maxEntryAgeMs > 0L && (nowMs - entry.storedAtMs) > maxEntryAgeMs

    private fun invalidateStaleForSlotLocked(
        incoming: AttachmentCacheKey,
        outToCancel: MutableList<Deferred<*>>,
    ) {
        var invalidatedAny = false
        val cacheIt = cache.entries.iterator()
        while (cacheIt.hasNext()) {
            val e = cacheIt.next()
            if (e.value.key.slotKey == incoming.slotKey && e.key != incoming.keyHash) {
                cacheIt.remove()
                staleInvalidationsCount++
                invalidatedAny = true
            }
        }
        val flightIt = inFlight.entries.iterator()
        while (flightIt.hasNext()) {
            val e = flightIt.next()
            if (e.value.key.slotKey == incoming.slotKey && e.key != incoming.keyHash) {
                outToCancel += e.value.deferred
                flightIt.remove()
                staleInvalidationsCount++
                cancellationsCount++
                invalidatedAny = true
            }
        }
        if (invalidatedAny) {
            bumpGenerationMapLocked(slotInvalidationGeneration, incoming.slotKey)
        }
    }

    private fun bumpGenerationMapLocked(map: LinkedHashMap<String, Long>, key: String) {
        val next = (map.remove(key) ?: 0L) + 1L
        map[key] = next
        while (map.size > MAX_TRACKED_GENERATION_KEYS) {
            val eldest = map.entries.firstOrNull()?.key ?: break
            map.remove(eldest)
        }
    }

    private fun createTrackedDeferredLocked(
        key: AttachmentCacheKey,
        work: suspend () -> PrewarmedAttachmentPayload?,
    ): Deferred<PrewarmedAttachmentPayload?> {
        lateinit var holder: InFlightEntry
        val deferred = scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                coroutineContext.ensureActive()
                val payload = work()
                coroutineContext.ensureActive()
                if (payload != null) {
                    synchronized(lock) {
                        // Store ONLY if this exact in-flight job is still registered (not cancelled/superseded)
                        if (inFlight[key.keyHash] === holder) {
                            putLruLocked(key, payload)
                        }
                    }
                }
                payload
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } finally {
                synchronized(lock) {
                    if (inFlight[key.keyHash] === holder) {
                        inFlight.remove(key.keyHash)
                    }
                }
            }
        }
        holder = InFlightEntry(key = key, deferred = deferred)
        inFlight[key.keyHash] = holder
        return deferred
    }

    private fun putLruLocked(key: AttachmentCacheKey, payload: PrewarmedAttachmentPayload) {
        cache[key.keyHash] = CacheEntry(
            key = key,
            payload = payload,
            storedAtMs = clockMs(),
        )
        while (cache.size > maxEntries) {
            val eldestKey = cache.entries.firstOrNull()?.key ?: break
            cache.remove(eldestKey)
            evictionsCount++
        }
    }

    companion object {
        const val DEFAULT_MAX_CACHE_ENTRIES: Int = 2
        const val MAX_ALLOWED_CACHE_ENTRIES: Int = 2
        const val DEFAULT_ENTRY_TTL_MS: Long = 5L * 60_000L
        private const val MAX_TRACKED_GENERATION_KEYS: Int = 512

        internal fun monotonicClockMs(): Long {
            val rt = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
            return if (rt > 0L) rt else System.nanoTime() / 1_000_000L
        }

        /**
         * Queries `(sizeBytes, lastModifiedMs)` for a `content://` or `file://` URI without reading
         * its full stream. Checks `DocumentsContract.COLUMN_LAST_MODIFIED`, `MediaStore.DATE_MODIFIED`,
         * and `File.lastModified()` for `file://` URIs.
         */
        fun resolveUriMetadata(context: Context, uri: Uri): Pair<Long, Long> {
            if ("file".equals(uri.scheme, ignoreCase = true)) {
                val p = uri.path?.takeIf { it.isNotBlank() }
                if (p != null) {
                    val f = File(p)
                    if (f.isFile) {
                        return f.length() to f.lastModified()
                    }
                }
            }
            var size = -1L
            var mtime = -1L
            runCatching {
                val projection = arrayOf(
                    OpenableColumns.SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                )
                context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                            size = c.getLong(sizeIdx)
                        }
                        val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                        if (modIdx >= 0 && !c.isNull(modIdx)) {
                            mtime = c.getLong(modIdx)
                        }
                    }
                }
            }
            if (size < 0L) {
                runCatching {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(OpenableColumns.SIZE)
                            if (idx >= 0 && !c.isNull(idx)) {
                                size = c.getLong(idx)
                            }
                        }
                    }
                }
            }
            if (mtime < 0L) {
                runCatching {
                    context.contentResolver.query(
                        uri,
                        arrayOf(MediaStore.MediaColumns.DATE_MODIFIED),
                        null,
                        null,
                        null,
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                            if (idx >= 0 && !c.isNull(idx)) {
                                val raw = c.getLong(idx)
                                if (raw > 0L) {
                                    // MediaStore.DATE_MODIFIED is in seconds; normalize to ms
                                    mtime = if (raw < 10_000_000_000L) raw * 1_000L else raw
                                }
                            }
                        }
                    }
                }
            }
            return size to mtime
        }

        /**
         * Builds a deterministic content-addressed [AttachmentCacheKey] for an encoded data URI or
         * media ref (used for speculative Waraqa Arabic OCR pre-extraction on attached images).
         */
        fun buildOcrKeyForMediaRef(refOrDataUri: String): AttachmentCacheKey {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(refOrDataUri.toByteArray(Charsets.UTF_8))
            val digest = md.digest().take(12).joinToString("") { "%02x".format(Locale.US, it) }
            return AttachmentCacheKey(
                uriString = "media://$digest",
                sizeBytes = refOrDataUri.length.toLong(),
                lastModifiedMs = 0L,
                variant = AttachmentCacheKey.VARIANT_OCR,
            )
        }

        /**
         * Builds a deterministic [AttachmentCacheKey] for speculative large-document chunking.
         * Independent of `convId` so chunks pre-warmed on a brand-new chat hit immediately when
         * `sendMessageInternal` assigns the conversation UUID (zero redundant re-chunking!).
         */
        fun buildDocChunksKey(doc: AttachedDocument): AttachmentCacheKey =
            AttachmentCacheKey(
                uriString = "doc://${doc.id}",
                sizeBytes = doc.extractedText.length.toLong(),
                lastModifiedMs = doc.estimatedTokens.toLong(),
                variant = AttachmentCacheKey.VARIANT_DOC_CHUNKS,
            )
    }
}
