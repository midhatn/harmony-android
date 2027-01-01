// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * Outcome of a fast `Range: bytes=0-0` mirror reachability & latency probe.
 */
data class MirrorProbeOutcome(
    val url: String,
    val host: String,
    val reachable: Boolean,
    val acceptsRanges: Boolean = false,
    val totalBytes: Long = -1L,
    val latencyMs: Long = Long.MAX_VALUE,
    val error: String = "",
    val resolvedEndpoint: ResumableHttpDownloader.ResolvedEndpoint? = null,
)

/**
 * Clean-room single-flight fastest-mirror auto-prober with:
 * - Parallel `<= 3 s` `Range: bytes=0-0` probing across `huggingface.co` + `hf-mirror.com` (and
 *   allowlisted mirrors) coalesced per `(host, repoKey)` via in-flight [CompletableDeferred] so
 *   concurrent multi-file pack downloads never stampede mirrors with duplicate probes.
 * - `10 min` failure cooldown (`FAIL_TTL_MS`) so subsequent files in a pack immediately skip
 *   unreachable or stalled mirrors.
 * - `800 ms` primary-source preference slack (`PRIMARY_SLACK_MS`) so `huggingface.co` stays first
 *   unless a mirror is meaningfully faster (`> 800 ms` advantage) or primary is down/cooling down.
 */
class MirrorProbeCoordinator(
    private val probeTimeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
    private val failTtlMs: Long = DEFAULT_FAIL_TTL_MS,
    private val primarySlackMs: Long = DEFAULT_PRIMARY_SLACK_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class CachedProbe(
        val outcome: MirrorProbeOutcome,
        val recordedAtMs: Long,
    )

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<MirrorProbeOutcome>>()
    private val failedUntilByKey = ConcurrentHashMap<String, Long>()
    private val recentOkByKey = ConcurrentHashMap<String, CachedProbe>()

    fun clearCache() {
        inFlight.clear()
        failedUntilByKey.clear()
        recentOkByKey.clear()
    }

    fun probeKeyFor(url: String): String {
        val uri = runCatching { URI(url.trim()) }.getOrNull()
        val host = uri?.host?.lowercase(Locale.ROOT)?.ifBlank { "unknown" } ?: "unknown"
        val port = uri?.port?.takeIf { it > 0 }?.let { ":$it" }.orEmpty()
        val pathSegs = uri?.path.orEmpty().trimStart('/').split('/').filter { it.isNotEmpty() }
        // Group all files under the same (host, owner/repo) together so 1 probe warms the entire pack
        val repoScope = if (pathSegs.size >= 2) "${pathSegs[0]}/${pathSegs[1]}" else pathSegs.firstOrNull().orEmpty()
        return "$host$port/$repoScope"
    }

    fun recordMirrorFailure(url: String) {
        val key = probeKeyFor(url)
        val now = clockMs()
        recentOkByKey.remove(key)
        failedUntilByKey[key] = now + failTtlMs
    }

    fun isInFailCooldown(url: String): Boolean {
        val key = probeKeyFor(url)
        val until = failedUntilByKey[key] ?: return false
        val now = clockMs()
        if (now >= until) {
            failedUntilByKey.remove(key, until)
            return false
        }
        return true
    }

    /**
     * Probes [url] with single-flight coalescing per `(host, repoScope)`: concurrent callers
     * targeting the same mirror share ONE network probe via [CompletableDeferred].
     */
    suspend fun probeSingleFlight(
        url: String,
        probeFn: suspend (String) -> MirrorProbeOutcome,
    ): MirrorProbeOutcome {
        val key = probeKeyFor(url)
        val now = clockMs()

        // Skip immediately if mirror is inside 10-minute failure TTL
        val failUntil = failedUntilByKey[key]
        if (failUntil != null && now < failUntil) {
            return MirrorProbeOutcome(
                url = url,
                host = hostOf(url),
                reachable = false,
                latencyMs = Long.MAX_VALUE,
                error = "Mirror in failure cooldown",
            )
        }

        // Reuse fresh positive probe within short cache window (strip resolvedEndpoint if URL differs!)
        val cachedOk = recentOkByKey[key]
        if (cachedOk != null && (now - cachedOk.recordedAtMs) in 0L until OK_CACHE_TTL_MS) {
            return if (cachedOk.outcome.url == url) {
                cachedOk.outcome
            } else {
                cachedOk.outcome.copy(url = url, resolvedEndpoint = null)
            }
        }

        // Single-flight CompletableDeferred coalescing (loop so if a cancelled leader aborts its
        // deferred while a coalesced waiter is still active, the waiter seamlessly retries without
        // poisoning the mirror's failure cooldown, #242.7).
        while (true) {
            currentCoroutineContext().ensureActive()
            val newDeferred = CompletableDeferred<MirrorProbeOutcome>()
            val existing = inFlight.putIfAbsent(key, newDeferred)
            if (existing != null) {
                val sharedRes = try {
                    existing.await()
                } catch (ce: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
                return if (sharedRes.url == url) {
                    sharedRes
                } else {
                    sharedRes.copy(url = url, resolvedEndpoint = null)
                }
            }

            return try {
                val t0 = clockMs()
                val timed = withTimeoutOrNull(probeTimeoutMs.coerceAtLeast(100L)) {
                    try {
                        probeFn(url)
                    } catch (ce: CancellationException) {
                        // Never swallow CancellationException into reachable=false / 10-min cooldown (#242.7).
                        throw ce
                    } catch (err: Throwable) {
                        MirrorProbeOutcome(
                            url = url,
                            host = hostOf(url),
                            reachable = false,
                            latencyMs = (clockMs() - t0).coerceAtLeast(0L),
                            error = err.message ?: err::class.java.simpleName,
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
                val outcome = timed ?: MirrorProbeOutcome(
                    url = url,
                    host = hostOf(url),
                    reachable = false,
                    latencyMs = probeTimeoutMs,
                    error = "Mirror probe timed out after ${probeTimeoutMs}ms",
                )
                val finishNow = clockMs()
                if (outcome.reachable) {
                    failedUntilByKey.remove(key)
                    recentOkByKey[key] = CachedProbe(outcome, finishNow)
                } else {
                    recentOkByKey.remove(key)
                    failedUntilByKey[key] = finishNow + failTtlMs
                }
                newDeferred.complete(outcome)
                outcome
            } catch (t: Throwable) {
                newDeferred.completeExceptionally(t)
                throw t
            } finally {
                inFlight.remove(key, newDeferred)
            }
        }
    }

    /**
     * Probes all [candidates] in parallel (each bounded by [probeTimeoutMs] and coalesced via
     * [CompletableDeferred]) and returns the optimal ordered failover list:
     * - Reachable mirrors sorted by latency, with [primarySlackMs] (`800 ms`) preference for the
     *   primary URL (`candidates[0]`) so `huggingface.co` remains preferred when close in latency.
     * - Unreachable/cooling-down mirrors kept at the tail only as last-resort fallbacks when ALL
     *   candidates failed probing (so transient offline blips can still surface the real error).
     */
    suspend fun orderMirrorsWithOutcomes(
        candidates: List<String>,
        probeFn: suspend (String) -> MirrorProbeOutcome,
    ): List<MirrorProbeOutcome> {
        val unique = candidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (unique.size <= 1) {
            return unique.map { u ->
                MirrorProbeOutcome(url = u, host = hostOf(u), reachable = true, latencyMs = 0L)
            }
        }

        val active = unique.filterNot { isInFailCooldown(it) }
        val toProbe = if (active.isNotEmpty()) active else unique

        val outcomes = coroutineScope {
            toProbe.map { cand ->
                async(Dispatchers.IO) { probeSingleFlight(cand, probeFn) }
            }.awaitAll()
        }
        val byUrl = outcomes.associateBy { it.url }

        val reachable = outcomes.filter { it.reachable }
        if (reachable.isEmpty()) {
            // Preserve original order so download() attempts primary first and reports a clean error
            return unique.map { u ->
                byUrl[u] ?: MirrorProbeOutcome(url = u, host = hostOf(u), reachable = false)
            }
        }

        val primaryUrl = unique.first()
        val sortedReachable = reachable.sortedBy { it.latencyMs }.toMutableList()
        val primaryOutcome = sortedReachable.firstOrNull { it.url == primaryUrl }
        val fastest = sortedReachable.first()
        if (primaryOutcome != null && primaryOutcome.url != fastest.url) {
            // Keep primary at slot 0 if within primarySlackMs (800 ms) of the fastest mirror
            if (primaryOutcome.latencyMs <= fastest.latencyMs + primarySlackMs) {
                sortedReachable.remove(primaryOutcome)
                sortedReachable.add(0, primaryOutcome)
            }
        }

        val ordered = LinkedHashMap<String, MirrorProbeOutcome>()
        sortedReachable.forEach { ordered[it.url] = it }
        // Append any non-cooling-down remaining candidates as secondary fallbacks
        for (u in unique) {
            if (!isInFailCooldown(u) && u !in ordered) {
                ordered[u] = byUrl[u] ?: MirrorProbeOutcome(url = u, host = hostOf(u), reachable = false)
            }
        }
        return ordered.values.toList()
    }

    suspend fun orderMirrors(
        candidates: List<String>,
        probeFn: suspend (String) -> MirrorProbeOutcome,
    ): List<String> = orderMirrorsWithOutcomes(candidates, probeFn).map { it.url }

    fun orderMirrorsBlocking(
        candidates: List<String>,
        probeFn: (String) -> MirrorProbeOutcome,
    ): List<String> = runBlocking {
        orderMirrors(candidates) { url -> probeFn(url) }
    }

    fun orderMirrorsWithOutcomesBlocking(
        candidates: List<String>,
        probeFn: (String) -> MirrorProbeOutcome,
    ): List<MirrorProbeOutcome> = runBlocking {
        orderMirrorsWithOutcomes(candidates) { url -> probeFn(url) }
    }

    private fun hostOf(url: String): String =
        runCatching { URI(url.trim()).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")

    companion object {
        const val DEFAULT_PROBE_TIMEOUT_MS: Long = 3_000L
        const val DEFAULT_FAIL_TTL_MS: Long = 10L * 60L * 1000L // 10 minutes
        const val DEFAULT_PRIMARY_SLACK_MS: Long = 800L
        const val OK_CACHE_TTL_MS: Long = 2L * 60L * 1000L // 2 minutes

        val shared: MirrorProbeCoordinator = MirrorProbeCoordinator()
    }
}

/**
 * Per-target-file lock registry preventing concurrent WorkManager / UIDT retries from corrupting
 * the same `<destFile>.part` or `<destFile>.part.meta` file simultaneously.
 */
object TargetFileDownloadGuard {
    private class RefCountedLock {
        val lock = ReentrantLock()
        val refs = AtomicInteger(0)
    }

    private val mapLock = Any()
    private val locks = HashMap<String, RefCountedLock>()

    fun <T> withFileLock(destFile: File, block: () -> T): T {
        val key = runCatching { destFile.canonicalPath }.getOrElse { destFile.absolutePath }
        val holder = synchronized(mapLock) {
            val h = locks.getOrPut(key) { RefCountedLock() }
            h.refs.incrementAndGet()
            h
        }
        holder.lock.lock()
        return try {
            block()
        } finally {
            holder.lock.unlock()
            synchronized(mapLock) {
                if (holder.refs.decrementAndGet() <= 0) {
                    locks.remove(key, holder)
                }
            }
        }
    }
}

/**
 * Stall detector for resumable HTTP model downloads:
 * - Resets its idle timer whenever `.part` byte progress advances (even on slow-but-steady links).
 * - Trips [isStalled] once zero bytes advance for `>= stallTimeoutMs` (`20 s` default), triggering
 *   seamless cross-mirror `.part` HTTP Range failover without discarding already-downloaded bytes.
 */
class DownloadStallWatchdog(
    val stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
    initialBytes: Long = 0L,
    nowMs: Long = System.currentTimeMillis(),
) {
    @Volatile
    private var lastBytes: Long = initialBytes.coerceAtLeast(0L)

    @Volatile
    private var lastAdvanceMs: Long = nowMs

    fun onProgress(currentBytes: Long, nowMs: Long = System.currentTimeMillis()) {
        if (currentBytes > lastBytes) {
            lastBytes = currentBytes
            lastAdvanceMs = nowMs
        }
    }

    fun stalledDurationMs(currentBytes: Long, nowMs: Long = System.currentTimeMillis()): Long {
        if (currentBytes > lastBytes) {
            lastBytes = currentBytes
            lastAdvanceMs = nowMs
            return 0L
        }
        return (nowMs - lastAdvanceMs).coerceAtLeast(0L)
    }

    fun isStalled(currentBytes: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        stallTimeoutMs > 0L && stalledDurationMs(currentBytes, nowMs) >= stallTimeoutMs

    companion object {
        const val DEFAULT_STALL_TIMEOUT_MS: Long = 20_000L
    }
}
