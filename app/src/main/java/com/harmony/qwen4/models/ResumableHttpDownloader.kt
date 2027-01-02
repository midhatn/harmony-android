// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import android.net.Network
import android.os.StatFs
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * High-throughput 8-stream parallel HTTP `Range` downloader with single-call HF CDN redirect
 * resolution, persistent 32 MiB `.part.meta` chunk resume, `401/403` CDN token auto-refresh,
 * `429 Retry-After` exponential backoff + concurrency step-down (`8 -> 4 -> 2 -> 1`),
 * optional official-mirror fallback, disk-space preflight, and strict SHA-256 verification.
 */
object ResumableHttpDownloader {

    const val DEFAULT_CHUNK_SIZE_BYTES: Long = 32L * 1024L * 1024L // 32 MiB chunks
    const val DEFAULT_PARALLEL_THRESHOLD_BYTES: Long = 64L * 1024L * 1024L // >= 64 MiB uses parallel Range
    const val DEFAULT_MAX_STREAMS: Int = 8
    private const val MAX_REDIRECT_HOPS: Int = 10
    private const val IO_BUF_BYTES: Int = 512 * 1024
    private const val HTML_SNIFF_PEEK_BYTES: Int = 256
    private val SHA256_HEX_64_RE = Regex("^[0-9a-f]{64}$")

    private fun buildParallelClient(): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 12
        }
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val parallelClient: OkHttpClient = buildParallelClient()
    private val noRedirectClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val scopedClientLock = Any()
    private val defaultPublicParallelClient: OkHttpClient = parallelClient.newBuilder()
        .dns(buildValidatedDns(network = null, allowLoopback = false))
        .build()
    private val defaultLoopbackParallelClient: OkHttpClient = parallelClient.newBuilder()
        .dns(buildValidatedDns(network = null, allowLoopback = true))
        .build()
    private val defaultPublicNoRedirectClient: OkHttpClient = noRedirectClient.newBuilder()
        .dns(buildValidatedDns(network = null, allowLoopback = false))
        .build()
    private val defaultLoopbackNoRedirectClient: OkHttpClient = noRedirectClient.newBuilder()
        .dns(buildValidatedDns(network = null, allowLoopback = true))
        .build()
    private val networkParallelClients = WeakHashMap<Network, Pair<OkHttpClient, OkHttpClient>>()
    private val networkNoRedirectClients = WeakHashMap<Network, Pair<OkHttpClient, OkHttpClient>>()

    private val DOTTED_QUAD_RE = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val INTEGER_OR_HEX_HOST_RE = Regex("""^(0x[0-9a-fA-F]+|\d+|0[0-7]+)(\.(0x[0-9a-fA-F]+|\d+|0[0-7]+)){0,3}$""")

    internal fun isLoopbackHost(host: String): Boolean {
        val clean = host.trim().lowercase(Locale.ROOT).trimStart('[').trimEnd(']')
        return clean == "127.0.0.1" || clean == "localhost" || clean == "::1"
    }

    internal fun isInitialLoopbackUrl(url: String): Boolean {
        val host = runCatching { URI(url.trim()).host }.getOrNull() ?: return false
        return isLoopbackHost(host)
    }

    private fun hasLeadingZeroIpv4Octet(host: String): Boolean {
        if (!DOTTED_QUAD_RE.matches(host)) return false
        return host.split('.').any { part -> part.length > 1 && part.startsWith('0') }
    }

    internal fun isBlockedIpv4Bytes(b: ByteArray, allowLoopback: Boolean): Boolean {
        if (b.size != 4) return true
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        if (b0 == 127) return !allowLoopback
        if (b0 == 0) return true // 0.0.0.0/8
        if (b0 == 10) return true // RFC1918 private class-A (/8)
        if (b0 == 100 && (b1 and 0xC0) == 64) return true // CGNAT shared address space (/10)
        if (b0 == 169 && b1 == 254) return true // Link-local / Cloud IMDS (/16)
        if (b0 == 172 && b1 in 16..31) return true // RFC1918 private class-B (/12)
        if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return true // IETF / TEST-NET-1
        if (b0 == 192 && b1 == 168) return true // RFC1918 private class-C (/16)
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return true // Benchmarking 198.18.0.0/15
        if (b0 == 198 && b1 == 51 && b2 == 100) return true // TEST-NET-2
        if (b0 == 203 && b1 == 0 && b2 == 113) return true // TEST-NET-3
        if (b0 >= 224) return true // Multicast / reserved / broadcast
        return false
    }

    internal fun isBlockedDownloadInetAddress(addr: InetAddress, allowLoopback: Boolean): Boolean {
        if (addr.isLoopbackAddress) return !allowLoopback
        if (addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress || addr.isSiteLocalAddress) {
            return true
        }
        val raw = addr.address
        if (addr is Inet4Address || raw.size == 4) {
            return isBlockedIpv4Bytes(raw, allowLoopback)
        }
        if (addr is Inet6Address || raw.size == 16) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            val b2 = raw[2].toInt() and 0xFF
            val b3 = raw[3].toInt() and 0xFF
            // Unspecified ::
            if (raw.all { it.toInt() == 0 }) return true
            // Loopback ::1
            if ((0..14).all { raw[it].toInt() == 0 } && (raw[15].toInt() and 0xFF) == 1) {
                return !allowLoopback
            }
            // ULA fc00::/7
            if ((b0 and 0xFE) == 0xFC) return true
            // Link-local fe80::/10
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
            // Multicast ff00::/8
            if (b0 == 0xFF) return true
            // Discard-only 100::/64
            if (b0 == 0x01 && b1 == 0x00 && (2..7).all { raw[it].toInt() == 0 }) return true
            // Documentation 2001:db8::/32
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return true
            // Benchmarking 2001:2::/48
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 &&
                raw[4].toInt() == 0 && raw[5].toInt() == 0
            ) return true
            // NAT64 well-known 64:ff9b::/96 & local-use 64:ff9b:1::/48
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) return true
            // 6to4 2002::/16
            if (b0 == 0x20 && b1 == 0x02) return true
            // Teredo 2001:0000::/32
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true
            // IPv4-mapped ::ffff:0:0/96
            val isV4Mapped = (0..9).all { raw[it].toInt() == 0 } &&
                (raw[10].toInt() and 0xFF) == 0xFF &&
                (raw[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                return isBlockedIpv4Bytes(raw.copyOfRange(12, 16), allowLoopback)
            }
            // IPv4-translated ::ffff:0:0:0/96
            val isV4Translated = (0..7).all { raw[it].toInt() == 0 } &&
                (raw[8].toInt() and 0xFF) == 0xFF &&
                (raw[9].toInt() and 0xFF) == 0xFF &&
                raw[10].toInt() == 0 &&
                raw[11].toInt() == 0
            if (isV4Translated) return true
            // IPv4-compatible ::/96 (excluding :: and ::1 handled above)
            if ((0..11).all { raw[it].toInt() == 0 }) return true
        }
        return false
    }

    /**
     * Strictly validates every download URL and redirect hop against HTTPS->HTTP downgrade and
     * SSRF into loopback / RFC1918 / link-local / cloud metadata / IPv6 transition ranges.
     */
    internal fun isAllowedRedirectUrl(url: String, allowLoopback: Boolean): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() || it.isWhitespace() }) return false
        val rawUri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val rawHost = rawUri.host?.trim()?.lowercase(Locale.ROOT)?.trimStart('[')?.trimEnd(']').orEmpty()
        if (rawHost.isBlank()) return false
        if (rawUri.rawUserInfo != null) return false
        if (hasLeadingZeroIpv4Octet(rawHost)) return false
        // Block obfuscated single-integer / hex / octal IPv4 literals unless exact loopback when permitted
        if (INTEGER_OR_HEX_HOST_RE.matches(rawHost) && !DOTTED_QUAD_RE.matches(rawHost)) return false

        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        val host = parsed.host.lowercase(Locale.ROOT).trimStart('[').trimEnd(']')
        if (host.isBlank()) return false
        val loopbackHost = isLoopbackHost(host) || isLoopbackHost(rawHost)
        if (parsed.scheme == "http") {
            if (!allowLoopback || !loopbackHost) return false
        } else if (parsed.scheme != "https") {
            return false
        }
        if (loopbackHost && !allowLoopback) return false
        if (DOTTED_QUAD_RE.matches(host) || host.contains(':')) {
            val literalAddr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
            if (isBlockedDownloadInetAddress(literalAddr, allowLoopback)) return false
        }
        return true
    }

    internal fun buildValidatedDns(network: Network?, allowLoopback: Boolean): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val clean = hostname.trim().lowercase(Locale.ROOT).trimStart('[').trimEnd(']')
            if (clean.isBlank() || hasLeadingZeroIpv4Octet(clean)) {
                throw UnknownHostException("Blocked invalid download host: $hostname")
            }
            if (isLoopbackHost(clean) && !allowLoopback) {
                throw UnknownHostException("Blocked loopback download host: $hostname")
            }
            val resolved = if (network != null) {
                network.getAllByName(hostname)?.toList().orEmpty()
            } else {
                Dns.SYSTEM.lookup(hostname)
            }
            if (resolved.isEmpty()) {
                throw UnknownHostException("No addresses resolved for $hostname")
            }
            for (addr in resolved) {
                if (isBlockedDownloadInetAddress(addr, allowLoopback)) {
                    throw UnknownHostException("Blocked download target resolving to non-public address: $hostname")
                }
            }
            return resolved
        }
    }

    private fun resolveClient(
        useParallelPool: Boolean,
        network: Network?,
        allowLoopback: Boolean,
        readTimeoutMsOverride: Long = 0L,
        callTimeoutMsOverride: Long = 0L,
    ): OkHttpClient {
        val baseClient = if (network == null) {
            when {
                useParallelPool && allowLoopback -> defaultLoopbackParallelClient
                useParallelPool -> defaultPublicParallelClient
                allowLoopback -> defaultLoopbackNoRedirectClient
                else -> defaultPublicNoRedirectClient
            }
        } else {
            synchronized(scopedClientLock) {
                val cache = if (useParallelPool) networkParallelClients else networkNoRedirectClients
                val base = if (useParallelPool) parallelClient else noRedirectClient
                val pair = cache.getOrPut(network) {
                    val sf = runCatching { network.socketFactory }.getOrNull()
                    val pub = base.newBuilder().apply {
                        if (sf != null) socketFactory(sf)
                        dns(buildValidatedDns(network, allowLoopback = false))
                    }.build()
                    val loop = base.newBuilder().apply {
                        if (sf != null) socketFactory(sf)
                        dns(buildValidatedDns(network, allowLoopback = true))
                    }.build()
                    pub to loop
                }
                if (allowLoopback) pair.second else pair.first
            }
        }
        if (readTimeoutMsOverride <= 0L && callTimeoutMsOverride <= 0L) return baseClient
        return baseClient.newBuilder().apply {
            if (readTimeoutMsOverride > 0L) {
                val boundedRead = readTimeoutMsOverride.coerceIn(200L, 60_000L)
                readTimeout(boundedRead, TimeUnit.MILLISECONDS)
                if (boundedRead < baseClient.connectTimeoutMillis.toLong()) {
                    connectTimeout(boundedRead, TimeUnit.MILLISECONDS)
                }
            }
            if (callTimeoutMsOverride > 0L) {
                callTimeout(callTimeoutMsOverride.coerceIn(200L, 60_000L), TimeUnit.MILLISECONDS)
            }
        }.build()
    }

    private fun executeWithValidatedRedirects(
        useParallelPool: Boolean,
        initialUrl: String,
        allowLoopback: Boolean,
        networkProvider: (() -> Network?)?,
        readTimeoutMsOverride: Long = 0L,
        buildRequest: (String) -> Request,
    ): Response {
        var curUrl = initialUrl
        for (hop in 0 until MAX_REDIRECT_HOPS) {
            if (!isAllowedRedirectUrl(curUrl, allowLoopback)) {
                throw SecurityException("Blocked unsafe redirect/download URL (hop=$hop)")
            }
            val client = resolveClient(
                useParallelPool = useParallelPool,
                network = networkProvider?.invoke(),
                allowLoopback = allowLoopback,
                readTimeoutMsOverride = readTimeoutMsOverride,
            )
            val resp = client.newCall(buildRequest(curUrl)).execute()
            if (resp.code in listOf(301, 302, 303, 307, 308)) {
                val loc = resp.header("Location")
                val nextUrl = if (loc != null) resp.request.url.resolve(loc)?.toString() else null
                resp.close()
                if (nextUrl == null || !isAllowedRedirectUrl(nextUrl, allowLoopback)) {
                    throw SecurityException("Blocked unsafe redirect target (hop=${hop + 1})")
                }
                curUrl = nextUrl
                continue
            }
            return resp
        }
        throw java.io.IOException("Too many redirects (>$MAX_REDIRECT_HOPS)")
    }

    data class ChunkRange(
        val index: Int,
        val start: Long,
        val endInclusive: Long,
    ) {
        val length: Long
            get() = endInclusive - start + 1L
    }

    data class ChunkMeta(
        val totalBytes: Long,
        val chunkSize: Long,
        val completedChunks: Set<Int>,
        val sourceUrl: String = "",
        val etag: String = "",
        val lastModified: String = "",
    ) {
        fun toJson(): String = JSONObject().apply {
            put("total_bytes", totalBytes)
            put("chunk_size", chunkSize)
            put("source_url", sourceUrl)
            if (etag.isNotBlank()) put("etag", etag)
            if (lastModified.isNotBlank()) put("last_modified", lastModified)
            val arr = JSONArray()
            completedChunks.sorted().forEach { arr.put(it) }
            put("completed_chunks", arr)
        }.toString()

        companion object {
            fun fromJson(raw: String): ChunkMeta? = try {
                val obj = JSONObject(raw)
                val total = obj.optLong("total_bytes", 0L)
                val csize = obj.optLong("chunk_size", DEFAULT_CHUNK_SIZE_BYTES)
                val src = obj.optString("source_url", "")
                val etag = obj.optString("etag", "")
                val lastMod = obj.optString("last_modified", "")
                val arr = obj.optJSONArray("completed_chunks")
                val done = mutableSetOf<Int>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        done += arr.optInt(i)
                    }
                }
                if (total > 0L && csize > 0L) ChunkMeta(total, csize, done, src, etag, lastMod) else null
            } catch (_: Throwable) {
                null
            }

            fun load(metaFile: File): ChunkMeta? {
                if (!metaFile.isFile) return null
                return runCatching { fromJson(metaFile.readText()) }.getOrNull()
            }

            fun save(metaFile: File, meta: ChunkMeta) {
                val parentDir = metaFile.parentFile
                val tmp = File(parentDir, "${metaFile.name}.${UUID.randomUUID()}.tmp")
                try {
                    FileOutputStream(tmp).use { fos ->
                        fos.write(meta.toJson().toByteArray(Charsets.UTF_8))
                        fos.flush()
                        fos.fd.sync()
                    }
                    if (!tmp.renameTo(metaFile)) {
                        FileOutputStream(metaFile).use { fos ->
                            tmp.inputStream().use { input -> input.copyTo(fos) }
                            fos.flush()
                            fos.fd.sync()
                        }
                        tmp.delete()
                    }
                    // Fsync parent directory so the atomic rename entry survives power loss on F2FS/ext4 (#369).
                    if (parentDir != null && parentDir.isDirectory) {
                        try {
                            java.nio.channels.FileChannel.open(
                                parentDir.toPath(),
                                java.nio.file.StandardOpenOption.READ,
                            ).use { ch -> ch.force(true) }
                        } catch (_: UnsupportedOperationException) {
                            // Host filesystems that disallow directory FileChannel open (e.g. Windows NTFS)
                        } catch (_: java.nio.file.AccessDeniedException) {
                            // Host filesystems that disallow directory READ handle
                        }
                    }
                } catch (t: Throwable) {
                    runCatching { if (tmp.exists()) tmp.delete() }
                    throw t
                }
            }
        }
    }

    /**
     * Tracks dynamic worker concurrency step-down (`8 -> 4 -> 2 -> 1`) and `429 Retry-After`
     * exponential backoff cleanly across parallel workers.
     */
    class RateLimitController(initialStreams: Int = DEFAULT_MAX_STREAMS) {
        private val allowedStreams = AtomicInteger(initialStreams.coerceIn(1, 12))
        private val rateLimitHits = AtomicInteger(0)
        private val backoffUntilMs = AtomicLong(0L)

        val currentLimit: Int
            get() = allowedStreams.get()

        fun onRateLimited(retryAfterHeader: String?, nowMs: Long = System.currentTimeMillis()): Long {
            val hits = rateLimitHits.incrementAndGet()
            // Step down concurrency: 8 -> 4 -> 2 -> 1
            while (true) {
                val cur = allowedStreams.get()
                val next = if (cur > 1) maxOf(1, cur / 2) else 1
                if (allowedStreams.compareAndSet(cur, next)) break
            }
            val parsedSec = retryAfterHeader?.trim()?.toLongOrNull()
            val delaySec = parsedSec?.coerceIn(1L, 60L) ?: minOf(30L, 1L shl (hits - 1).coerceAtMost(5))
            val delayMs = delaySec * 1000L
            val target = nowMs + delayMs
            while (true) {
                val prev = backoffUntilMs.get()
                if (target <= prev || backoffUntilMs.compareAndSet(prev, target)) break
            }
            return delayMs
        }

        fun remainingBackoffMs(nowMs: Long = System.currentTimeMillis()): Long {
            return (backoffUntilMs.get() - nowMs).coerceAtLeast(0L)
        }
    }

    internal data class ResumeValidatorMeta(
        val sourceUrl: String,
        val etag: String = "",
        val lastModified: String = "",
        val totalBytes: Long = -1L,
    ) {
        fun toJson(): String = JSONObject().apply {
            put("source_url", sourceUrl)
            if (etag.isNotBlank()) put("etag", etag)
            if (lastModified.isNotBlank()) put("last_modified", lastModified)
            put("total_bytes", totalBytes)
        }.toString()

        companion object {
            fun load(file: File): ResumeValidatorMeta? {
                if (!file.isFile) return null
                return runCatching {
                    val obj = JSONObject(file.readText(Charsets.UTF_8))
                    ResumeValidatorMeta(
                        sourceUrl = obj.optString("source_url", ""),
                        etag = obj.optString("etag", ""),
                        lastModified = obj.optString("last_modified", ""),
                        totalBytes = obj.optLong("total_bytes", -1L),
                    )
                }.getOrNull()
            }

            fun save(file: File, meta: ResumeValidatorMeta) {
                runCatching {
                    val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
                    FileOutputStream(tmp).use { fos ->
                        fos.write(meta.toJson().toByteArray(Charsets.UTF_8))
                        fos.flush()
                        runCatching { fos.fd.sync() }
                    }
                    if (!tmp.renameTo(file)) {
                        tmp.copyTo(file, overwrite = true)
                        tmp.delete()
                    }
                }
            }
        }
    }

    internal fun isStrongEtag(etag: String?): Boolean {
        val clean = etag?.trim().orEmpty()
        if (clean.isEmpty() || clean.contains('\r') || clean.contains('\n')) return false
        return !clean.startsWith("W/", ignoreCase = true)
    }

    internal fun selectIfRangeValidator(etag: String?, lastModified: String?): String? {
        val cleanEtag = etag?.trim().orEmpty()
        if (isStrongEtag(cleanEtag)) return cleanEtag
        val cleanLm = lastModified?.trim().orEmpty()
        if (cleanLm.isNotEmpty() && !cleanLm.contains('\r') && !cleanLm.contains('\n')) return cleanLm
        return null
    }

    internal fun hasConflictingIdentityValidator(
        savedEtag: String?,
        savedLastModified: String?,
        currentEtag: String?,
        currentLastModified: String?,
    ): Boolean {
        val sEtag = savedEtag?.trim().orEmpty()
        val cEtag = currentEtag?.trim().orEmpty()
        if (isStrongEtag(sEtag) && isStrongEtag(cEtag)) {
            return sEtag != cEtag
        }
        val sLm = savedLastModified?.trim().orEmpty()
        val cLm = currentLastModified?.trim().orEmpty()
        if (sLm.isNotEmpty() && cLm.isNotEmpty()) {
            return sLm != cLm
        }
        return false
    }

    data class ResolvedEndpoint(
        val resolvedUrl: String,
        val totalBytes: Long,
        val acceptsRanges: Boolean,
        val linkedSizeBytes: Long = -1L,
        val captivePortalHtmlDetected: Boolean = false,
        val etag: String = "",
        val lastModified: String = "",
    )

    data class Progress(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val bytesPerSec: Long,
        val activeStreams: Int = 1,
        val maxStreams: Int = 1,
        val etaSeconds: Long = -1L,
    )

    data class Result(
        val success: Boolean,
        val destFile: File,
        val sha256: String = "",
        val error: String = "",
        val usedUrl: String = "",
        val parallelUsed: Boolean = false,
        val chunksDownloaded: Int = 0,
    )

    fun computeChunkRanges(totalBytes: Long, chunkSize: Long = DEFAULT_CHUNK_SIZE_BYTES): List<ChunkRange> {
        if (totalBytes <= 0L || chunkSize <= 0L) return emptyList()
        val out = mutableListOf<ChunkRange>()
        var start = 0L
        var idx = 0
        while (start < totalBytes) {
            val end = minOf(totalBytes - 1L, start + chunkSize - 1L)
            out += ChunkRange(idx++, start, end)
            start = end + 1L
        }
        return out
    }

    /**
     * Estimates actual downloaded bytes for a `.part` file without overcounting sparse
     * pre-allocated logical lengths created by `RandomAccessFile.setLength(totalBytes)`:
     * - When a valid `<partFile>.meta` ([ChunkMeta]) exists alongside [partFile], sums ONLY
     *   the byte lengths of chunks recorded in [ChunkMeta.completedChunks].
     * - Falls back to `partFile.length()` only when no valid `.part.meta` exists (single-stream partial).
     */
    fun estimateDownloadedBytes(partFile: File): Long {
        if (!partFile.isFile) return 0L
        val metaFile = File("${partFile.absolutePath}.meta")
        val meta = ChunkMeta.load(metaFile)
        if (meta != null) {
            val ranges = computeChunkRanges(meta.totalBytes, meta.chunkSize)
            if (ranges.isEmpty()) return 0L
            var sum = 0L
            for (r in ranges) {
                if (r.index in meta.completedChunks) {
                    sum += r.length
                }
            }
            return sum.coerceAtMost(meta.totalBytes)
        }
        return partFile.length().coerceAtLeast(0L)
    }

    fun parseContentRangeTotal(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return -1L
        val raw = header.substring(slash + 1).trim()
        if (raw == "*") return -1L
        return raw.toLongOrNull() ?: -1L
    }

    fun parseContentRangeStart(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val m = Regex("""(?i)^bytes\s+(\d+)-(\d+)/(\d+|\*)$""").matchEntire(header.trim()) ?: return -1L
        return m.groupValues[1].toLongOrNull() ?: -1L
    }

    fun parseContentRangeEnd(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val m = Regex("""(?i)^bytes\s+(\d+)-(\d+)/(\d+|\*)$""").matchEntire(header.trim()) ?: return -1L
        return m.groupValues[2].toLongOrNull() ?: -1L
    }

    /**
     * Parses `X-Linked-Size` redirect headers (e.g. Hugging Face `/resolve/main/...` 302 responses)
     * declaring the exact expected artifact byte count before CDN redirection.
     */
    internal fun parseLinkedSizeHeader(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        return header.trim().toLongOrNull()?.takeIf { it > 0L } ?: -1L
    }

    /**
     * Returns `true` when an HTTP `Content-Type` header identifies an HTML document
     * (`text/html` or `application/xhtml+xml`), typical of Wi-Fi captive portals,
     * corporate firewall block pages, or error HTML served instead of a binary model file.
     */
    internal fun isHtmlCaptivePortalContentType(contentType: String?): Boolean {
        if (contentType.isNullOrBlank()) return false
        val mediaType = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return mediaType == "text/html" || mediaType == "application/xhtml+xml"
    }

    private val BINARY_MODEL_EXTENSIONS = setOf(
        ".q4rm",
        ".q4d",
        ".q4img",
        ".q4aud",
        ".q4st",
        ".q4ocr",
        ".q4e2",
        ".q4pc",
        ".q4rf",
        ".q4ep",
        ".q4p",
        ".q4v",
        ".q4t",
        ".q4vo",
        ".q4qr",
        ".q4sc",
        ".q4vp",
        ".q4e",
        ".q4vlocr",
        ".q4ws",
        ".gguf",
        ".tflite",
        ".bin",
        ".onnx",
        ".so",
        ".tar",
        ".zip",
        ".gz",
        ".bz2",
        ".xz",
        ".zst",
        ".safetensors",
    )

    /**
     * Identifies binary model/archive artifact filenames that must never start with HTML markup.
     */
    internal fun isBinaryModelArtifactName(fileName: String): Boolean {
        val lower = fileName.trim().lowercase(Locale.ROOT)
        return BINARY_MODEL_EXTENSIONS.any { ext -> lower.endsWith(ext) }
    }

    /**
     * Sniffs the leading bytes of a response payload for HTML document signatures
     * (`<!DOCTYPE html`, `<html`, `<head>`, `<title>`) so captive portals mislabeling HTML
     * as `application/octet-stream` are rejected before corrupting or deleting `.part` files.
     */
    internal fun looksLikeHtmlPayloadPrefix(bytes: ByteArray, length: Int = bytes.size): Boolean {
        val limit = minOf(length, bytes.size, 256)
        if (limit < 5) return false
        var pos = 0
        // Skip optional UTF-8 BOM (EF BB BF)
        if (limit >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            pos = 3
        }
        while (pos < limit) {
            val c = bytes[pos].toInt() and 0xFF
            if (c == ' '.code || c == '\t'.code || c == '\r'.code || c == '\n'.code) {
                pos++
            } else {
                break
            }
        }
        if (pos >= limit || bytes[pos] != '<'.code.toByte()) return false
        val end = minOf(limit, pos + 32)
        val sb = StringBuilder(end - pos)
        for (i in pos until end) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0 || b > 0x7F) break
            sb.append(b.toChar().lowercaseChar())
        }
        val head = sb.toString()
        if (head.startsWith("<!doctype html")) return true
        if (head.startsWith("<html")) {
            val next = head.getOrNull(5)
            if (next == null || next == '>' || next == '/' || next.isWhitespace()) return true
        }
        if (head.startsWith("<head>") || head.startsWith("<head ")) return true
        if (head.startsWith("<title>")) return true
        return false
    }

    /**
     * Reads up to [maxBytes] (or until EOF / cancellation) into [buf] so fragmented TCP segments
     * delivering `1..4` bytes per `read()` cannot slip past [looksLikeHtmlPayloadPrefix].
     */
    internal fun readPrefixUpTo(
        ins: java.io.InputStream,
        buf: ByteArray,
        maxBytes: Int = HTML_SNIFF_PEEK_BYTES,
        isCancelled: (() -> Boolean)? = null,
    ): Int {
        val target = minOf(maxBytes, buf.size)
        var total = 0
        while (total < target) {
            if (isCancelled?.invoke() == true) break
            val n = ins.read(buf, total, target - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    fun hasSufficientFreeSpace(
        targetDir: File,
        requiredRemainingBytes: Long,
        marginBytes: Long = StoragePreflight.DEFAULT_HEADROOM_BYTES,
    ): Boolean {
        return try {
            targetDir.mkdirs()
            val sf = StatFs(targetDir.absolutePath)
            val total = sf.totalBytes
            val avail = sf.availableBytes
            if (total <= 0L && avail <= 0L) {
                // Default stub StatFs in local JVM unit tests returns (0, 0); fall back to Java File.usableSpace
                val usable = targetDir.usableSpace
                if (usable <= 0L) return true
                return StoragePreflight.checkDownloadSpace(
                    requiredBytes = requiredRemainingBytes,
                    alreadyDownloadedBytes = 0L,
                    availableBytes = usable,
                    headroomBytes = marginBytes,
                ).ok
            }
            if (avail <= 0L) return false
            StoragePreflight.checkDownloadSpace(
                requiredBytes = requiredRemainingBytes,
                alreadyDownloadedBytes = 0L,
                availableBytes = avail,
                headroomBytes = marginBytes,
            ).ok
        } catch (t: Throwable) {
            // Only bypass in local JVM unit tests where android.os.StatFs is not mocked
            val msg = t.message.orEmpty()
            msg.contains("not mocked", ignoreCase = true)
        }
    }

    /**
     * Resolves an HF `/resolve/main/...` URL once via a single `Range: bytes=0-0` probe,
     * following redirects manually to capture the final signed CDN URL + exact file size
     * + `Accept-Ranges: bytes` capability using only ONE HF resolver request.
     */
    fun resolveEndpointOnce(
        sourceUrl: String,
        allowLoopback: Boolean = isInitialLoopbackUrl(sourceUrl),
        networkProvider: (() -> Network?)? = null,
        probeTimeoutMs: Long = 0L,
        isBinaryArtifact: Boolean = false,
    ): ResolvedEndpoint? {
        var curUrl = sourceUrl
        var linkedSizeBytes = -1L
        for (hop in 0 until MAX_REDIRECT_HOPS) {
            if (!isAllowedRedirectUrl(curUrl, allowLoopback)) {
                return null
            }
            val client = resolveClient(
                useParallelPool = false,
                network = networkProvider?.invoke(),
                allowLoopback = allowLoopback,
                readTimeoutMsOverride = probeTimeoutMs,
                callTimeoutMsOverride = probeTimeoutMs,
            )
            val req = Request.Builder()
                .url(curUrl)
                .header("User-Agent", "HarmonyQwen4-Android/1.0")
                .header("Range", "bytes=0-0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val hopLinkedSize = parseLinkedSizeHeader(resp.header("X-Linked-Size"))
                if (hopLinkedSize > 0L) {
                    linkedSizeBytes = hopLinkedSize
                }
                if (resp.code in listOf(301, 302, 303, 307, 308)) {
                    val loc = resp.header("Location") ?: return null
                    val nextUrl = resp.request.url.resolve(loc)?.toString() ?: return null
                    if (!isAllowedRedirectUrl(nextUrl, allowLoopback)) return null
                    curUrl = nextUrl
                    return@use
                }
                if (resp.code == 206 || resp.isSuccessful) {
                    if (isHtmlCaptivePortalContentType(resp.header("Content-Type"))) {
                        return ResolvedEndpoint(
                            resolvedUrl = curUrl,
                            totalBytes = -1L,
                            acceptsRanges = false,
                            linkedSizeBytes = linkedSizeBytes,
                            captivePortalHtmlDetected = true,
                        )
                    }
                }
                if (resp.code == 206) {
                    val crTotal = parseContentRangeTotal(resp.header("Content-Range"))
                    // Never fall back to 1L (the bytes=0-0 probe body length) when Content-Range is missing!
                    return ResolvedEndpoint(
                        resolvedUrl = curUrl,
                        totalBytes = crTotal,
                        acceptsRanges = crTotal > 0L,
                        linkedSizeBytes = linkedSizeBytes,
                        etag = resp.header("ETag").orEmpty().trim(),
                        lastModified = resp.header("Last-Modified").orEmpty().trim(),
                    )
                }
                if (resp.isSuccessful) {
                    if (isBinaryArtifact) {
                        val stream = resp.body?.byteStream()
                        if (stream != null) {
                            val peek = ByteArray(HTML_SNIFF_PEEK_BYTES)
                            val peekLen = runCatching { readPrefixUpTo(stream, peek, HTML_SNIFF_PEEK_BYTES) }.getOrDefault(0)
                            if (peekLen > 0 && looksLikeHtmlPayloadPrefix(peek, peekLen)) {
                                return ResolvedEndpoint(
                                    resolvedUrl = curUrl,
                                    totalBytes = -1L,
                                    acceptsRanges = false,
                                    linkedSizeBytes = linkedSizeBytes,
                                    captivePortalHtmlDetected = true,
                                )
                            }
                        }
                    }
                    val cl = resp.header("Content-Length")?.toLongOrNull() ?: (resp.body?.contentLength() ?: -1L)
                    val ar = resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                    return ResolvedEndpoint(
                        resolvedUrl = curUrl,
                        totalBytes = cl,
                        acceptsRanges = ar && cl > 0L,
                        linkedSizeBytes = linkedSizeBytes,
                        etag = resp.header("ETag").orEmpty().trim(),
                        lastModified = resp.header("Last-Modified").orEmpty().trim(),
                    )
                }
                return null
            }
        }
        return null
    }

    fun download(
        url: String,
        destFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String,
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit,
        mirrors: List<String> = emptyList(),
        maxStreams: Int = DEFAULT_MAX_STREAMS,
        chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
        parallelThresholdBytes: Long = DEFAULT_PARALLEL_THRESHOLD_BYTES,
        allowLoopbackForTest: Boolean = false,
        allowCustomValidatedUrl: Boolean = false,
        customExpectedRole: ModelRole? = null,
        networkProvider: (() -> Network?)? = null,
        requireExpectedSha256: Boolean = false,
        enableAutoMirrorFailover: Boolean = true,
        mirrorCoordinator: MirrorProbeCoordinator = MirrorProbeCoordinator.shared,
        stallTimeoutMs: Long = DownloadStallWatchdog.DEFAULT_STALL_TIMEOUT_MS,
    ): Result {
        val autoMirrors = if (enableAutoMirrorFailover) {
            listOfNotNull(ModelCatalog.deriveHfMirrorUrl(url))
        } else {
            emptyList()
        }
        val allUrls = (listOf(url) + mirrors + autoMirrors).distinct()
        val allowedUrls = allUrls.filter { u ->
            ModelCatalog.isAllowedDownloadUrl(u) ||
                (allowCustomValidatedUrl &&
                    customExpectedRole != null &&
                    CustomModelProfile.validateCustomDownloadUrl(u, customExpectedRole).first == null) ||
                (allowLoopbackForTest && (u.startsWith("http://127.0.0.1:") || u.startsWith("http://localhost:")))
        }
        if (allowedUrls.isEmpty()) {
            val errMsg = if (allowCustomValidatedUrl) {
                "Blocked invalid custom BYOM download URL."
            } else {
                "Blocked non-official download URL. Only ${ModelCatalog.HF_REPO_ID} is permitted."
            }
            return Result(
                success = false,
                destFile = destFile,
                error = errMsg,
            )
        }
        if (requireExpectedSha256) {
            val normExpected = expectedSha256.trim().lowercase(Locale.ROOT)
            if (!SHA256_HEX_64_RE.matches(normExpected)) {
                return Result(
                    success = false,
                    destFile = destFile,
                    error = "Missing or malformed pinned SHA-256 for ${destFile.name} (required for official downloads).",
                )
            }
        }

        return TargetFileDownloadGuard.withFileLock(destFile) {
            if (isCancelled()) {
                return@withFileLock Result(false, destFile, error = "Download paused/cancelled")
            }
            val preResolvedByUrl = HashMap<String, ResolvedEndpoint>()
            val orderedUrls = if (allowedUrls.size > 1 && enableAutoMirrorFailover) {
                val outcomes = mirrorCoordinator.orderMirrorsWithOutcomesBlocking(allowedUrls) { cand ->
                    val allowLoop = allowLoopbackForTest || isInitialLoopbackUrl(cand)
                    val t0 = System.currentTimeMillis()
                    val resolved = runCatching {
                        resolveEndpointOnce(
                            sourceUrl = cand,
                            allowLoopback = allowLoop,
                            networkProvider = networkProvider,
                            probeTimeoutMs = MirrorProbeCoordinator.DEFAULT_PROBE_TIMEOUT_MS,
                            isBinaryArtifact = isBinaryModelArtifactName(destFile.name),
                        )
                    }.getOrNull()
                    val dt = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                    val host = runCatching { URI(cand).host.orEmpty() }.getOrDefault("")
                    val linkedMismatch = resolved != null &&
                        resolved.linkedSizeBytes > 0L &&
                        resolved.totalBytes > 0L &&
                        resolved.totalBytes != resolved.linkedSizeBytes
                    if (resolved != null && !resolved.captivePortalHtmlDetected && !linkedMismatch) {
                        MirrorProbeOutcome(
                            url = cand,
                            host = host,
                            reachable = true,
                            acceptsRanges = resolved.acceptsRanges,
                            totalBytes = resolved.totalBytes,
                            latencyMs = dt,
                            resolvedEndpoint = resolved,
                        )
                    } else {
                        val probeErr = when {
                            resolved?.captivePortalHtmlDetected == true -> "Captive portal HTML response"
                            resolved != null && linkedMismatch -> "X-Linked-Size mismatch (${resolved.linkedSizeBytes} vs ${resolved.totalBytes})"
                            else -> "Probe unreachable"
                        }
                        MirrorProbeOutcome(
                            url = cand,
                            host = host,
                            reachable = false,
                            latencyMs = dt,
                            error = probeErr,
                        )
                    }
                }
                for (o in outcomes) {
                    if (o.resolvedEndpoint != null) {
                        preResolvedByUrl[o.url] = o.resolvedEndpoint
                    }
                }
                outcomes.map { it.url }
            } else {
                allowedUrls
            }

            var lastError = "Download failed"
            for (idx in orderedUrls.indices) {
                val candidateUrl = orderedUrls[idx]
                if (isCancelled()) {
                    return@withFileLock Result(false, destFile, error = "Download paused/cancelled")
                }
                val allowLoopback = allowLoopbackForTest || isInitialLoopbackUrl(candidateUrl)
                val hasAlternateMirror = idx < orderedUrls.lastIndex
                val attempt = downloadFromSingleSource(
                    sourceUrl = candidateUrl,
                    destFile = destFile,
                    expectedSizeBytes = expectedSizeBytes,
                    expectedSha256 = expectedSha256,
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                    maxStreams = maxStreams,
                    chunkSizeBytes = chunkSizeBytes,
                    parallelThresholdBytes = parallelThresholdBytes,
                    allowLoopback = allowLoopback,
                    networkProvider = networkProvider,
                    requireExpectedSha256 = requireExpectedSha256,
                    stallTimeoutMs = stallTimeoutMs,
                    hasAlternateMirror = hasAlternateMirror,
                    // Reuse pre-resolved endpoint only for the immediate primary mirror (idx == 0);
                    // fallback mirrors triggered minutes later always resolve fresh signed CDN URLs.
                    preResolvedEndpoint = if (idx == 0) preResolvedByUrl[candidateUrl] else null,
                )
                if (attempt.success || isCancelled()) {
                    return@withFileLock attempt
                }
                if (hasAlternateMirror) {
                    mirrorCoordinator.recordMirrorFailure(candidateUrl)
                }
                lastError = attempt.error
            }
            Result(success = false, destFile = destFile, error = lastError)
        }
    }

    private fun downloadFromSingleSource(
        sourceUrl: String,
        destFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String,
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit,
        maxStreams: Int,
        chunkSizeBytes: Long,
        parallelThresholdBytes: Long,
        allowLoopback: Boolean,
        networkProvider: (() -> Network?)?,
        requireExpectedSha256: Boolean,
        stallTimeoutMs: Long = DownloadStallWatchdog.DEFAULT_STALL_TIMEOUT_MS,
        hasAlternateMirror: Boolean = false,
        preResolvedEndpoint: ResolvedEndpoint? = null,
    ): Result {
        val parent = destFile.parentFile ?: return Result(false, destFile, error = "Invalid target path")
        parent.mkdirs()
        val partFile = File(parent, "${destFile.name}.part")
        val metaFile = File(parent, "${destFile.name}.part.meta")

        val resolved = preResolvedEndpoint ?: runCatching {
            resolveEndpointOnce(
                sourceUrl = sourceUrl,
                allowLoopback = allowLoopback,
                networkProvider = networkProvider,
                probeTimeoutMs = if (hasAlternateMirror) stallTimeoutMs.coerceIn(1_000L, 10_000L) else 0L,
                isBinaryArtifact = isBinaryModelArtifactName(destFile.name),
            )
        }.getOrNull()
            ?: return Result(
                success = false,
                destFile = destFile,
                error = "Endpoint unavailable or redirect blocked for ${destFile.name}",
                usedUrl = sourceUrl,
            )
        // Fail closed BEFORE touching existing .part / .part.meta on captive portals or X-Linked-Size mismatches!
        if (resolved.captivePortalHtmlDetected) {
            return Result(
                success = false,
                destFile = destFile,
                error = "Captive portal or HTML page received instead of ${destFile.name}. Sign in to your network and retry — partial download preserved.",
                usedUrl = sourceUrl,
            )
        }
        if (resolved.linkedSizeBytes > 0L &&
            resolved.totalBytes > 0L &&
            resolved.totalBytes != resolved.linkedSizeBytes
        ) {
            return Result(
                success = false,
                destFile = destFile,
                error = "Download size mismatch for ${destFile.name}: redirect declared X-Linked-Size=${resolved.linkedSizeBytes} B but endpoint reported ${resolved.totalBytes} B. Partial download preserved.",
                usedUrl = sourceUrl,
            )
        }
        val totalBytes = when {
            resolved.totalBytes > 0L -> resolved.totalBytes
            resolved.linkedSizeBytes > 0L -> resolved.linkedSizeBytes
            expectedSizeBytes > 0L -> expectedSizeBytes
            else -> 0L
        }

        if (resolved.acceptsRanges &&
            totalBytes >= parallelThresholdBytes &&
            maxStreams > 1
        ) {
            return downloadParallel(
                sourceUrl = sourceUrl,
                initialCdnUrl = resolved.resolvedUrl,
                destFile = destFile,
                partFile = partFile,
                metaFile = metaFile,
                totalBytes = totalBytes,
                expectedSha256 = expectedSha256,
                isCancelled = isCancelled,
                onProgress = onProgress,
                maxStreams = maxStreams.coerceIn(2, 8),
                chunkSizeBytes = chunkSizeBytes,
                allowLoopback = allowLoopback,
                networkProvider = networkProvider,
                requireExpectedSha256 = requireExpectedSha256,
                stallTimeoutMs = stallTimeoutMs,
                hasAlternateMirror = hasAlternateMirror,
                resolvedEtag = resolved.etag,
                resolvedLastModified = resolved.lastModified,
            )
        }

        // Seamless fallback to single-stream resumable download for small files or non-Range hosts.
        // Pass metaFile into downloadSingleStream so any pre-existing parallel .part.meta + sparse .part
        // are deleted strictly AFTER response status, Content-Type, X-Linked-Size, and leading payload
        // bytes pass captive-portal validation (never wiping partial progress on a spoofed captive portal!).
        return downloadSingleStream(
            sourceUrl = resolved.resolvedUrl,
            destFile = destFile,
            partFile = partFile,
            expectedSizeBytes = totalBytes,
            expectedSha256 = expectedSha256,
            isCancelled = isCancelled,
            onProgress = onProgress,
            allowLoopback = allowLoopback,
            networkProvider = networkProvider,
            requireExpectedSha256 = requireExpectedSha256,
            stallTimeoutMs = stallTimeoutMs,
            hasAlternateMirror = hasAlternateMirror,
            expectedLinkedSizeBytes = resolved.linkedSizeBytes,
            metaFile = metaFile,
            resolvedEtag = resolved.etag,
            resolvedLastModified = resolved.lastModified,
        )
    }

    private fun downloadParallel(
        sourceUrl: String,
        initialCdnUrl: String,
        destFile: File,
        partFile: File,
        metaFile: File,
        totalBytes: Long,
        expectedSha256: String,
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit,
        maxStreams: Int,
        chunkSizeBytes: Long,
        allowLoopback: Boolean,
        networkProvider: (() -> Network?)?,
        requireExpectedSha256: Boolean,
        stallTimeoutMs: Long = DownloadStallWatchdog.DEFAULT_STALL_TIMEOUT_MS,
        hasAlternateMirror: Boolean = false,
        resolvedEtag: String = "",
        resolvedLastModified: String = "",
    ): Result {
        val parent = destFile.parentFile ?: return Result(false, destFile, error = "Invalid parent dir")
        val chunks = computeChunkRanges(totalBytes, chunkSizeBytes)

        // Load or initialize persistent 32 MiB chunk completion bitmap, invalidating stale progress
        // when the same source rotated its strong ETag / Last-Modified validator (#305).
        val loadedMeta = ChunkMeta.load(metaFile)
        val sameSourceAsMeta = loadedMeta != null &&
            (loadedMeta.sourceUrl.isBlank() || loadedMeta.sourceUrl == sourceUrl)
        val identityMismatchWithMeta = loadedMeta != null &&
            sameSourceAsMeta &&
            hasConflictingIdentityValidator(
                savedEtag = loadedMeta.etag,
                savedLastModified = loadedMeta.lastModified,
                currentEtag = resolvedEtag,
                currentLastModified = resolvedLastModified,
            )
        val existingMeta = loadedMeta?.takeIf {
            !identityMismatchWithMeta &&
                it.totalBytes == totalBytes &&
                it.chunkSize == chunkSizeBytes &&
                partFile.isFile &&
                partFile.length() == totalBytes
        }
        val completedSet = mutableSetOf<Int>()
        val resumingExisting = existingMeta != null
        if (existingMeta != null) {
            completedSet.addAll(existingMeta.completedChunks.filter { it in chunks.indices })
        }
        val activeEtagRef = AtomicReference(
            when {
                isStrongEtag(resolvedEtag) -> resolvedEtag.trim()
                existingMeta != null && sameSourceAsMeta && isStrongEtag(existingMeta.etag) -> existingMeta.etag.trim()
                else -> ""
            },
        )
        val activeLastModifiedRef = AtomicReference(
            when {
                resolvedLastModified.isNotBlank() -> resolvedLastModified.trim()
                existingMeta != null && sameSourceAsMeta && existingMeta.lastModified.isNotBlank() -> existingMeta.lastModified.trim()
                else -> ""
            },
        )

        // Sparse .part files created via RandomAccessFile.setLength() report logical length == totalBytes
        // with ~0 physical blocks allocated for uncompleted chunks; always preflight physical space for
        // the exact sum of uncompleted chunks on BOTH fresh and resumed downloads!
        val remainingPhysicalBytes = chunks
            .filter { it.index !in completedSet }
            .sumOf { it.length }
            .coerceAtLeast(0L)
        if (remainingPhysicalBytes > 0L && !hasSufficientFreeSpace(parent, remainingPhysicalBytes)) {
            return Result(
                success = false,
                destFile = destFile,
                error = "Insufficient free F2FS storage for ${destFile.name} (${remainingPhysicalBytes / (1024 * 1024)} MiB remaining needed).",
            )
        }
        if (!resumingExisting) {
            try {
                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.setLength(totalBytes)
                }
                ChunkMeta.save(
                    metaFile,
                    ChunkMeta(
                        totalBytes = totalBytes,
                        chunkSize = chunkSizeBytes,
                        completedChunks = emptySet(),
                        sourceUrl = sourceUrl,
                        etag = activeEtagRef.get(),
                        lastModified = activeLastModifiedRef.get(),
                    ),
                )
            } catch (t: Throwable) {
                runCatching { partFile.delete() }
                runCatching { metaFile.delete() }
                return Result(
                    success = false,
                    destFile = destFile,
                    error = "Storage I/O error preparing ${destFile.name}: ${t.message ?: t::class.java.simpleName}",
                    usedUrl = sourceUrl,
                    parallelUsed = true,
                )
            }
        }

        val queueLock = Object()
        val pendingQueue = ArrayDeque<ChunkRange>()
        var inFlightChunks = 0
        var alreadyDoneBytes = 0L
        for (c in chunks) {
            if (c.index in completedSet) {
                alreadyDoneBytes += c.length
            } else {
                pendingQueue.addLast(c)
            }
        }

        val totalWrittenBytes = AtomicLong(alreadyDoneBytes)
        val stallWatchdog = DownloadStallWatchdog(
            stallTimeoutMs = stallTimeoutMs,
            initialBytes = alreadyDoneBytes,
        )
        val readTimeoutForMirror = if (hasAlternateMirror && stallTimeoutMs > 0L) stallTimeoutMs else 0L
        val activeWorkers = AtomicInteger(0)
        val downloadedChunkCount = AtomicInteger(0)
        val fatalError = AtomicReference<String?>(null)
        val cdnUrlRef = AtomicReference(initialCdnUrl)
        val cdnRefreshLock = Any()
        val metaLock = Any()
        val rateLimiter = RateLimitController(maxStreams)

        val progressLock = Any()
        var lastEmitMs = System.currentTimeMillis()
        var lastEmitBytes = alreadyDoneBytes

        fun emitProgress(force: Boolean = false) {
            synchronized(progressLock) {
                val now = System.currentTimeMillis()
                if (!force && now - lastEmitMs < 350L) return
                val cur = totalWrittenBytes.get().coerceAtMost(totalBytes)
                val dtMs = (now - lastEmitMs).coerceAtLeast(1L)
                val bps = ((cur - lastEmitBytes).coerceAtLeast(0L) * 1000L) / dtMs
                val rem = (totalBytes - cur).coerceAtLeast(0L)
                val eta = if (bps > 0L) rem / bps else -1L
                onProgress(
                    Progress(
                        bytesDownloaded = cur,
                        totalBytes = totalBytes,
                        bytesPerSec = bps,
                        activeStreams = activeWorkers.get().coerceAtLeast(if (cur < totalBytes) 1 else 0),
                        maxStreams = rateLimiter.currentLimit,
                        etaSeconds = eta,
                    ),
                )
                lastEmitMs = now
                lastEmitBytes = cur
            }
        }

        emitProgress(force = true)

        if (pendingQueue.isNotEmpty()) {
            val workerCount = minOf(maxStreams, pendingQueue.size)
            val pool = Executors.newFixedThreadPool(workerCount)
            val futures = (0 until workerCount).map { workerIdx ->
                pool.submit {
                    val buf = ByteArray(IO_BUF_BYTES)
                    try {
                        RandomAccessFile(partFile, "rw").use { raf ->
                            val ch = raf.channel
                            while (!isCancelled() && fatalError.get() == null) {
                                // Enforce dynamic concurrency step-down when rate-limited (8 -> 4 -> 2 -> 1)
                                if (workerIdx >= rateLimiter.currentLimit) {
                                    break
                                }
                                val waitMs = rateLimiter.remainingBackoffMs()
                                if (waitMs > 0L) {
                                    runCatching { Thread.sleep(minOf(waitMs, 500L)) }
                                    continue
                                }
                                // Wait while other workers still hold in-flight chunks so workerIdx == 0
                                // never exits prematurely before a higher-index worker steps down on 429/503
                                // and re-queues its chunk!
                                val chunk: ChunkRange = synchronized(queueLock) {
                                    var nextChunk: ChunkRange? = null
                                    while (true) {
                                        if (isCancelled() || fatalError.get() != null) break
                                        if (workerIdx >= rateLimiter.currentLimit) break
                                        if (pendingQueue.isNotEmpty()) {
                                            inFlightChunks++
                                            nextChunk = pendingQueue.removeFirst()
                                            break
                                        }
                                        if (inFlightChunks == 0) break
                                        runCatching { queueLock.wait(250L) }
                                    }
                                    nextChunk
                                } ?: break

                                var chunkOk = false
                                var requeueOnStepDown = false
                                try {
                                    var refreshedCdnOnce = false
                                    var attempts = 0
                                    var rateLimitHits = 0
                                    while (attempts < 5 && rateLimitHits < 8 && !isCancelled() && fatalError.get() == null) {
                                        val backoff = rateLimiter.remainingBackoffMs()
                                        if (backoff > 0L) {
                                            runCatching { Thread.sleep(minOf(backoff, 1000L)) }
                                            continue
                                        }
                                        if (workerIdx >= rateLimiter.currentLimit) {
                                            break
                                        }
                                        activeWorkers.incrementAndGet()
                                        var chunkBytesCommitted = 0L
                                        try {
                                            val targetUrl = cdnUrlRef.get()
                                            val ifRangeVal = selectIfRangeValidator(
                                                activeEtagRef.get(),
                                                activeLastModifiedRef.get(),
                                            )
                                            executeWithValidatedRedirects(
                                                useParallelPool = true,
                                                initialUrl = targetUrl,
                                                allowLoopback = allowLoopback,
                                                networkProvider = networkProvider,
                                                readTimeoutMsOverride = readTimeoutForMirror,
                                            ) { hopUrl ->
                                                val rb = Request.Builder()
                                                    .url(hopUrl)
                                                    .header("User-Agent", "HarmonyQwen4-Android/1.0")
                                                    .header("Range", "bytes=${chunk.start}-${chunk.endInclusive}")
                                                if (ifRangeVal != null) {
                                                    rb.header("If-Range", ifRangeVal)
                                                }
                                                rb.get().build()
                                            }.use { resp ->
                                                if ((resp.code == 401 || resp.code == 403) && !refreshedCdnOnce) {
                                                    refreshedCdnOnce = true
                                                    synchronized(cdnRefreshLock) {
                                                        if (cdnUrlRef.get() == targetUrl) {
                                                            val fresh = runCatching {
                                                                resolveEndpointOnce(
                                                                    sourceUrl = sourceUrl,
                                                                    allowLoopback = allowLoopback,
                                                                    networkProvider = networkProvider,
                                                                    isBinaryArtifact = isBinaryModelArtifactName(destFile.name),
                                                                )
                                                            }.getOrNull()
                                                            if (fresh != null) {
                                                                if (fresh.captivePortalHtmlDetected) {
                                                                    fatalError.compareAndSet(
                                                                        null,
                                                                        "Captive portal or HTML page received during CDN refresh for ${destFile.name}. Partial download preserved.",
                                                                    )
                                                                    synchronized(queueLock) { queueLock.notifyAll() }
                                                                } else {
                                                                    cdnUrlRef.set(fresh.resolvedUrl)
                                                                }
                                                            }
                                                        }
                                                    }
                                                    return@use
                                                }
                                                if (resp.code == 429 || resp.code == 503) {
                                                    rateLimitHits++
                                                    rateLimiter.onRateLimited(resp.header("Retry-After"))
                                                    synchronized(queueLock) { queueLock.notifyAll() }
                                                    if (rateLimitHits >= 8 && !isCancelled()) {
                                                        fatalError.compareAndSet(
                                                            null,
                                                            "Chunk ${chunk.index} rate-limited (HTTP ${resp.code}) after $rateLimitHits retries",
                                                        )
                                                        synchronized(queueLock) { queueLock.notifyAll() }
                                                    }
                                                    return@use
                                                }
                                                if (isHtmlCaptivePortalContentType(resp.header("Content-Type"))) {
                                                    fatalError.compareAndSet(
                                                        null,
                                                        "Captive portal or HTML page received on chunk ${chunk.index} for ${destFile.name}. Partial download preserved.",
                                                    )
                                                    synchronized(queueLock) { queueLock.notifyAll() }
                                                    return@use
                                                }
                                                if (resp.code == 200 && chunks.size > 1 && ifRangeVal != null) {
                                                    // Server rejected If-Range because the upstream artifact changed mid-download (#305).
                                                    runCatching { partFile.delete() }
                                                    runCatching { metaFile.delete() }
                                                    fatalError.compareAndSet(
                                                        null,
                                                        "Upstream artifact changed mid-download (If-Range rejected on chunk ${chunk.index}) for ${destFile.name}. Partial download reset.",
                                                    )
                                                    synchronized(queueLock) { queueLock.notifyAll() }
                                                    return@use
                                                }
                                                if (resp.code != 206 && !(resp.code == 200 && chunks.size == 1)) {
                                                    throw IllegalStateException("HTTP ${resp.code} on chunk ${chunk.index}")
                                                }
                                                val respEtag = resp.header("ETag").orEmpty().trim()
                                                val respLastMod = resp.header("Last-Modified").orEmpty().trim()
                                                if (hasConflictingIdentityValidator(
                                                        savedEtag = activeEtagRef.get(),
                                                        savedLastModified = activeLastModifiedRef.get(),
                                                        currentEtag = respEtag,
                                                        currentLastModified = respLastMod,
                                                    )
                                                ) {
                                                    runCatching { partFile.delete() }
                                                    runCatching { metaFile.delete() }
                                                    fatalError.compareAndSet(
                                                        null,
                                                        "Upstream artifact ETag/Last-Modified changed mid-download on chunk ${chunk.index} for ${destFile.name}. Partial download reset.",
                                                    )
                                                    synchronized(queueLock) { queueLock.notifyAll() }
                                                    return@use
                                                }
                                                if (isStrongEtag(respEtag)) {
                                                    activeEtagRef.compareAndSet("", respEtag)
                                                }
                                                if (respLastMod.isNotBlank()) {
                                                    activeLastModifiedRef.compareAndSet("", respLastMod)
                                                }
                                                if (resp.code == 206) {
                                                    val crHeader = resp.header("Content-Range")
                                                    val crStart = parseContentRangeStart(crHeader)
                                                    val crEnd = parseContentRangeEnd(crHeader)
                                                    val crTotal = parseContentRangeTotal(crHeader)
                                                    if (crStart != chunk.start ||
                                                        crEnd != chunk.endInclusive ||
                                                        (crTotal > 0L && crTotal != totalBytes)
                                                    ) {
                                                        throw IllegalStateException(
                                                            "Mismatched Content-Range on chunk ${chunk.index}: expected bytes ${chunk.start}-${chunk.endInclusive}/$totalBytes, got '${crHeader.orEmpty()}'",
                                                        )
                                                    }
                                                }
                                                val body = resp.body ?: throw IllegalStateException("Empty body on chunk ${chunk.index}")
                                                var filePos = chunk.start
                                                var remaining = chunk.length
                                                var checkedHtmlHeader = chunk.start != 0L || !isBinaryModelArtifactName(destFile.name)
                                                body.byteStream().use { ins ->
                                                    while (remaining > 0L) {
                                                        if (isCancelled()) {
                                                            if (chunkBytesCommitted > 0L) {
                                                                totalWrittenBytes.addAndGet(-chunkBytesCommitted)
                                                                chunkBytesCommitted = 0L
                                                            }
                                                            return@use
                                                        }
                                                        val want = minOf(buf.size.toLong(), remaining).toInt()
                                                        val n = if (!checkedHtmlHeader) {
                                                            checkedHtmlHeader = true
                                                            val peekTarget = minOf(HTML_SNIFF_PEEK_BYTES, want)
                                                            val peekN = readPrefixUpTo(ins, buf, peekTarget, isCancelled)
                                                            if (peekN > 0 && looksLikeHtmlPayloadPrefix(buf, peekN)) {
                                                                fatalError.compareAndSet(
                                                                    null,
                                                                    "Captive portal or HTML payload received instead of binary model ${destFile.name}. Partial download preserved.",
                                                                )
                                                                synchronized(queueLock) { queueLock.notifyAll() }
                                                                return@use
                                                            }
                                                            peekN
                                                        } else {
                                                            ins.read(buf, 0, want)
                                                        }
                                                        if (n <= 0) break
                                                        val bb = ByteBuffer.wrap(buf, 0, n)
                                                        while (bb.hasRemaining()) {
                                                            filePos += ch.write(bb, filePos)
                                                        }
                                                        remaining -= n
                                                        chunkBytesCommitted += n
                                                        val newTotal = totalWrittenBytes.addAndGet(n.toLong())
                                                        stallWatchdog.onProgress(newTotal)
                                                        emitProgress(force = false)
                                                    }
                                                }
                                                if (isCancelled()) {
                                                    return@use
                                                }
                                                if (remaining != 0L) {
                                                    if (chunkBytesCommitted > 0L) {
                                                        totalWrittenBytes.addAndGet(-chunkBytesCommitted)
                                                        chunkBytesCommitted = 0L
                                                    }
                                                    throw IllegalStateException("Short read on chunk ${chunk.index} ($remaining B short)")
                                                }
                                                chunkOk = true
                                            }
                                        } catch (se: SecurityException) {
                                            if (chunkBytesCommitted > 0L && !chunkOk) {
                                                totalWrittenBytes.addAndGet(-chunkBytesCommitted)
                                                chunkBytesCommitted = 0L
                                            }
                                            fatalError.compareAndSet(null, se.message ?: "Blocked unsafe redirect")
                                            synchronized(queueLock) { queueLock.notifyAll() }
                                            break
                                        } catch (t: Throwable) {
                                            attempts++
                                            if (chunkBytesCommitted > 0L && !chunkOk) {
                                                totalWrittenBytes.addAndGet(-chunkBytesCommitted)
                                                chunkBytesCommitted = 0L
                                            }
                                            val isStallTimeout = t is java.net.SocketTimeoutException &&
                                                hasAlternateMirror &&
                                                stallTimeoutMs > 0L &&
                                                (stallWatchdog.isStalled(totalWrittenBytes.get()) ||
                                                    stallWatchdog.stalledDurationMs(totalWrittenBytes.get()) >= (stallTimeoutMs * 8L) / 10L)
                                            if (isStallTimeout && !isCancelled()) {
                                                fatalError.compareAndSet(
                                                    null,
                                                    "Mirror stalled on chunk ${chunk.index} after ${stallTimeoutMs}ms — failing over to next mirror",
                                                )
                                                synchronized(queueLock) { queueLock.notifyAll() }
                                                break
                                            }
                                            if (attempts >= 5 && !isCancelled()) {
                                                fatalError.compareAndSet(null, "Chunk ${chunk.index} failed: ${t.message}")
                                                synchronized(queueLock) { queueLock.notifyAll() }
                                            } else {
                                                runCatching { Thread.sleep((250L * attempts).coerceAtMost(2000L)) }
                                            }
                                        } finally {
                                            activeWorkers.decrementAndGet()
                                        }
                                        if (chunkOk) break
                                    }
                                    if (chunkOk) {
                                        downloadedChunkCount.incrementAndGet()
                                        synchronized(metaLock) {
                                            completedSet.add(chunk.index)
                                            try {
                                                ChunkMeta.save(
                                                    metaFile,
                                                    ChunkMeta(
                                                        totalBytes = totalBytes,
                                                        chunkSize = chunkSizeBytes,
                                                        completedChunks = completedSet.toSet(),
                                                        sourceUrl = sourceUrl,
                                                        etag = activeEtagRef.get(),
                                                        lastModified = activeLastModifiedRef.get(),
                                                    ),
                                                )
                                            } catch (t: Throwable) {
                                                fatalError.compareAndSet(null, "Failed persisting chunk metadata: ${t.message ?: t::class.java.simpleName}")
                                            }
                                        }
                                        emitProgress(force = false)
                                    } else if (!isCancelled() && fatalError.get() == null) {
                                        requeueOnStepDown = true
                                    }
                                } finally {
                                    synchronized(queueLock) {
                                        if (requeueOnStepDown) {
                                            pendingQueue.addFirst(chunk)
                                        }
                                        inFlightChunks--
                                        queueLock.notifyAll()
                                    }
                                }
                            }
                            runCatching { raf.fd.sync() }
                        }
                    } catch (t: Throwable) {
                        if (!isCancelled()) {
                            fatalError.compareAndSet(null, "Storage I/O error: ${t.message ?: t::class.java.simpleName}")
                            synchronized(queueLock) { queueLock.notifyAll() }
                        }
                    }
                }
            }
            pool.shutdown()
            futures.forEach { runCatching { it.get() } }
            pool.awaitTermination(30, TimeUnit.SECONDS)
        }

        if (isCancelled()) {
            return Result(false, destFile, error = "Download paused/cancelled", usedUrl = sourceUrl, parallelUsed = true)
        }
        fatalError.get()?.let { err ->
            return Result(false, destFile, error = err, usedUrl = sourceUrl, parallelUsed = true)
        }
        if (completedSet.size != chunks.size) {
            return Result(
                false,
                destFile,
                error = "Incomplete parallel download (${completedSet.size}/${chunks.size} chunks)",
                usedUrl = sourceUrl,
                parallelUsed = true,
            )
        }

        emitProgress(force = true)
        return finalizeAndVerify(
            partFile = partFile,
            metaFile = metaFile,
            destFile = destFile,
            expectedSha256 = expectedSha256,
            usedUrl = sourceUrl,
            parallelUsed = true,
            chunksDownloaded = downloadedChunkCount.get(),
            requireExpectedSha256 = requireExpectedSha256,
        )
    }

    private class LocalStorageWriteException(
        val isPermissionError: Boolean,
        cause: Throwable,
    ) : java.io.IOException(cause.message ?: cause::class.java.simpleName, cause)

    internal const val SINGLE_STREAM_MAX_ATTEMPTS = 4

    internal fun singleStreamRetryBackoffMs(attempt: Int): Long =
        (250L shl (attempt - 1).coerceIn(0, 3)).coerceAtMost(2_000L)

    private fun isRetryableHttpCode(code: Int): Boolean =
        code == 408 || code == 429 || code in 500..599

    private fun sleepWithCancelCheck(totalMs: Long, isCancelled: () -> Boolean): Boolean {
        var remaining = totalMs.coerceAtLeast(0L)
        while (remaining > 0L) {
            if (isCancelled()) return false
            val slice = minOf(remaining, 50L)
            runCatching { Thread.sleep(slice) }
            remaining -= slice
        }
        return !isCancelled()
    }

    private fun downloadSingleStream(
        sourceUrl: String,
        destFile: File,
        partFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String,
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit,
        allowLoopback: Boolean,
        networkProvider: (() -> Network?)?,
        requireExpectedSha256: Boolean,
        stallTimeoutMs: Long = DownloadStallWatchdog.DEFAULT_STALL_TIMEOUT_MS,
        hasAlternateMirror: Boolean = false,
        expectedLinkedSizeBytes: Long = -1L,
        metaFile: File? = null,
        resolvedEtag: String = "",
        resolvedLastModified: String = "",
    ): Result {
        val parent = destFile.parentFile ?: return Result(false, destFile, error = "Invalid target path")
        val validatorFile = File("${partFile.absolutePath}.validator")
        var existingBytes = if (partFile.isFile) partFile.length() else 0L
        val hasParallelMetaInitially = metaFile?.exists() == true
        val existingExceedsExpectedInitially = hasParallelMetaInitially || (expectedSizeBytes > 0L && existingBytes > expectedSizeBytes)
        val remainingEstimate = when {
            expectedSizeBytes <= 0L -> 0L
            existingExceedsExpectedInitially -> expectedSizeBytes
            else -> (expectedSizeBytes - existingBytes).coerceAtLeast(0L)
        }
        if (remainingEstimate > 0L && !hasSufficientFreeSpace(parent, remainingEstimate)) {
            return Result(false, destFile, error = "Insufficient free F2FS storage for ${destFile.name}.")
        }

        val stallWatchdog = DownloadStallWatchdog(
            stallTimeoutMs = stallTimeoutMs,
            initialBytes = if (existingExceedsExpectedInitially) 0L else existingBytes,
        )
        val readTimeoutForMirror = if (hasAlternateMirror && stallTimeoutMs > 0L) stallTimeoutMs else 0L
        var allow416Reset = true
        var allowIdentityReset = true
        var networkAttempts = 0
        while (true) {
            if (isCancelled()) {
                return Result(false, destFile, error = "Download paused/cancelled", usedUrl = sourceUrl)
            }
            existingBytes = if (partFile.isFile) partFile.length() else 0L
            val parallelMeta = metaFile?.takeIf { it.exists() }
            val hasParallelMeta = parallelMeta != null
            val savedValidator = if (existingBytes > 0L && !hasParallelMeta) ResumeValidatorMeta.load(validatorFile) else null
            val sameSourceAsSaved = savedValidator != null &&
                (savedValidator.sourceUrl.isBlank() || savedValidator.sourceUrl == sourceUrl)
            val preflightIdentityMismatch = savedValidator != null && sameSourceAsSaved && hasConflictingIdentityValidator(
                savedEtag = savedValidator.etag,
                savedLastModified = savedValidator.lastModified,
                currentEtag = resolvedEtag,
                currentLastModified = resolvedLastModified,
            )
            // Defer deleting an oversized, stale-validator, or sparse parallel .part/.part.meta until
            // AFTER validating the server response is not a captive-portal HTML page or X-Linked-Size mismatch!
            val requestRangeOffset = if (
                hasParallelMeta ||
                preflightIdentityMismatch ||
                (expectedSizeBytes > 0L && existingBytes > expectedSizeBytes)
            ) {
                0L
            } else {
                existingBytes
            }
            val ifRangeHeader = if (requestRangeOffset > 0L && savedValidator != null && sameSourceAsSaved) {
                selectIfRangeValidator(savedValidator.etag, savedValidator.lastModified)
            } else {
                null
            }

            var retryFromScratch = false
            var transientRetryError: String? = null
            try {
                executeWithValidatedRedirects(
                    useParallelPool = true,
                    initialUrl = sourceUrl,
                    allowLoopback = allowLoopback,
                    networkProvider = networkProvider,
                    readTimeoutMsOverride = readTimeoutForMirror,
                ) { hopUrl ->
                    val reqBuilder = Request.Builder()
                        .url(hopUrl)
                        .header("User-Agent", "HarmonyQwen4-Android/1.0")
                    if (requestRangeOffset > 0L) {
                        reqBuilder.header("Range", "bytes=$requestRangeOffset-")
                        if (ifRangeHeader != null) {
                            reqBuilder.header("If-Range", ifRangeHeader)
                        }
                    }
                    reqBuilder.build()
                }.use { resp ->
                    if (resp.code == 416 && requestRangeOffset > 0L) {
                        when (
                            StoragePreflight.resolveHttp416(
                                existingPartBytes = requestRangeOffset,
                                contentRangeHeader = resp.header("Content-Range"),
                                expectedSizeBytes = expectedSizeBytes,
                            )
                        ) {
                            Http416Action.COMPLETE_AS_IS -> {
                                // Exact byte-length match on disk -> proceed directly to SHA-256 verification.
                            }
                            Http416Action.RESET_AND_RETRY -> {
                                if (!allow416Reset) {
                                    return Result(false, destFile, error = "HTTP 416 persisted after reset for ${destFile.name}")
                                }
                                allow416Reset = false
                                runCatching { partFile.delete() }
                                existingBytes = 0L
                                retryFromScratch = true
                            }
                        }
                    } else if (!resp.isSuccessful) {
                        val httpErr = "HTTP ${resp.code} while downloading ${destFile.name}"
                        if (isRetryableHttpCode(resp.code)) {
                            transientRetryError = httpErr
                        } else {
                            return Result(false, destFile, error = httpErr, usedUrl = sourceUrl)
                        }
                    } else {
                        // Reject captive-portal / firewall HTML responses BEFORE touching or deleting .part!
                        if (isHtmlCaptivePortalContentType(resp.header("Content-Type"))) {
                            return Result(
                                false,
                                destFile,
                                error = "Captive portal or HTML page received instead of ${destFile.name}. Sign in to your network and retry — partial download preserved.",
                                usedUrl = sourceUrl,
                            )
                        }
                        val body = resp.body ?: run {
                            transientRetryError = "Empty response body for ${destFile.name}"
                            return@use
                        }
                        val contentLen = body.contentLength()
                        val crTotal = if (resp.code == 206) parseContentRangeTotal(resp.header("Content-Range")) else -1L
                        val effectiveLinkedSize = parseLinkedSizeHeader(resp.header("X-Linked-Size"))
                            .takeIf { it > 0L }
                            ?: expectedLinkedSizeBytes
                        val declaredResponseTotal = when {
                            resp.code == 206 && crTotal > 0L -> crTotal
                            resp.code == 200 && contentLen > 0L -> contentLen
                            else -> -1L
                        }
                        if (effectiveLinkedSize > 0L &&
                            declaredResponseTotal > 0L &&
                            declaredResponseTotal != effectiveLinkedSize
                        ) {
                            return Result(
                                false,
                                destFile,
                                error = "Download size mismatch for ${destFile.name}: X-Linked-Size=$effectiveLinkedSize B vs response $declaredResponseTotal B. Partial download preserved.",
                                usedUrl = sourceUrl,
                            )
                        }
                        val appendMode = resp.code == 206 && requestRangeOffset > 0L
                        val respEtag = resp.header("ETag").orEmpty().trim()
                        val respLastMod = resp.header("Last-Modified").orEmpty().trim()
                        if (appendMode) {
                            val crHeader = resp.header("Content-Range")
                            val crStart = parseContentRangeStart(crHeader)
                            if (crStart != requestRangeOffset) {
                                return Result(
                                    false,
                                    destFile,
                                    error = "Mismatched Content-Range start offset on HTTP 206 resume (expected $requestRangeOffset, got '${crHeader.orEmpty()}')",
                                    usedUrl = sourceUrl,
                                )
                            }
                            if (savedValidator != null && sameSourceAsSaved && hasConflictingIdentityValidator(
                                    savedEtag = savedValidator.etag,
                                    savedLastModified = savedValidator.lastModified,
                                    currentEtag = respEtag,
                                    currentLastModified = respLastMod,
                                )
                            ) {
                                // Server ignored If-Range and returned 206 for a rotated upstream file (#305):
                                // reset stale .part and restart cleanly from byte 0 instead of splicing!
                                if (!allowIdentityReset) {
                                    return Result(
                                        false,
                                        destFile,
                                        error = "Upstream artifact ETag/Last-Modified mismatch persisted on resume for ${destFile.name}",
                                        usedUrl = sourceUrl,
                                    )
                                }
                                allowIdentityReset = false
                                runCatching { partFile.delete() }
                                runCatching { validatorFile.delete() }
                                existingBytes = 0L
                                retryFromScratch = true
                                return@use
                            }
                        }
                        val effectiveBaseBytes = if (appendMode) existingBytes else 0L
                        val totalBytes = when {
                            crTotal > 0L -> crTotal
                            contentLen > 0L && appendMode -> existingBytes + contentLen
                            contentLen > 0L -> contentLen
                            effectiveLinkedSize > 0L -> effectiveLinkedSize
                            expectedSizeBytes > 0L -> expectedSizeBytes
                            else -> 0L
                        }
                        if (totalBytes > effectiveBaseBytes && !hasSufficientFreeSpace(parent, totalBytes - effectiveBaseBytes)) {
                            return Result(false, destFile, error = "Insufficient free disk space.")
                        }

                        val buf = ByteArray(1024 * 1024)
                        body.byteStream().use { ins ->
                            // Sniff up to 256 leading bytes on fresh/non-append binary responses BEFORE deleting
                            // any existing .part/.part.meta so captive portals spoofing application/octet-stream
                            // (including fragmented 1..4 B TCP segments) fail closed without erasing partial progress.
                            var preReadBytes = 0
                            if (!appendMode && isBinaryModelArtifactName(destFile.name)) {
                                if (isCancelled()) {
                                    return Result(false, destFile, error = "Download paused/cancelled", usedUrl = sourceUrl)
                                }
                                preReadBytes = readPrefixUpTo(ins, buf, HTML_SNIFF_PEEK_BYTES, isCancelled)
                                if (isCancelled()) {
                                    return Result(false, destFile, error = "Download paused/cancelled", usedUrl = sourceUrl)
                                }
                                if (preReadBytes > 0 && looksLikeHtmlPayloadPrefix(buf, preReadBytes)) {
                                    return Result(
                                        false,
                                        destFile,
                                        error = "Captive portal or HTML payload received instead of binary model ${destFile.name}. Partial download preserved.",
                                        usedUrl = sourceUrl,
                                    )
                                }
                                if (preReadBytes <= 0 && (contentLen > 0L || totalBytes > 0L)) {
                                    transientRetryError = "Truncated download stream for ${destFile.name}: received 0/${if (contentLen > 0L) contentLen else totalBytes} bytes"
                                    return@use
                                }
                            }

                            if (!appendMode) {
                                parallelMeta?.let { runCatching { it.delete() } }
                                runCatching { validatorFile.delete() }
                                if (hasParallelMeta || existingBytes > 0L) {
                                    runCatching { partFile.delete() }
                                    existingBytes = 0L
                                }
                            }
                            val effectiveValidatorEtag = respEtag.ifBlank { resolvedEtag.trim() }
                            val effectiveValidatorLm = respLastMod.ifBlank { resolvedLastModified.trim() }
                            if (effectiveValidatorEtag.isNotBlank() || effectiveValidatorLm.isNotBlank()) {
                                ResumeValidatorMeta.save(
                                    validatorFile,
                                    ResumeValidatorMeta(
                                        sourceUrl = sourceUrl,
                                        etag = effectiveValidatorEtag,
                                        lastModified = effectiveValidatorLm,
                                        totalBytes = totalBytes,
                                    ),
                                )
                            }

                            var written = existingBytes
                            var bytesReadThisReq = 0L
                            var lastEmitMs = System.currentTimeMillis()
                            var lastEmitBytes = written

                            val fos = try {
                                FileOutputStream(partFile, appendMode)
                            } catch (se: SecurityException) {
                                throw LocalStorageWriteException(isPermissionError = true, cause = se)
                            } catch (ioe: java.io.IOException) {
                                val msg = ioe.message.orEmpty()
                                val isPerm = msg.contains("EACCES", ignoreCase = true) ||
                                    msg.contains("Permission denied", ignoreCase = true) ||
                                    msg.contains("EROFS", ignoreCase = true)
                                throw LocalStorageWriteException(isPermissionError = isPerm, cause = ioe)
                            }

                            fos.use { outStream ->
                                try {
                                    if (preReadBytes > 0) {
                                        try {
                                            outStream.write(buf, 0, preReadBytes)
                                        } catch (writeErr: java.io.IOException) {
                                            throw LocalStorageWriteException(isPermissionError = false, cause = writeErr)
                                        }
                                        written += preReadBytes
                                        bytesReadThisReq += preReadBytes
                                        stallWatchdog.onProgress(written, System.currentTimeMillis())
                                    }
                                    while (true) {
                                        if (isCancelled()) {
                                            runCatching { outStream.flush() }
                                            return Result(false, destFile, error = "Download paused/cancelled", usedUrl = sourceUrl)
                                        }
                                        val read = ins.read(buf)
                                        if (read <= 0) break
                                        try {
                                            outStream.write(buf, 0, read)
                                        } catch (writeErr: java.io.IOException) {
                                            throw LocalStorageWriteException(isPermissionError = false, cause = writeErr)
                                        }
                                        written += read
                                        bytesReadThisReq += read
                                        val now = System.currentTimeMillis()
                                        stallWatchdog.onProgress(written, now)
                                        if (now - lastEmitMs >= 350L) {
                                            val dtMs = (now - lastEmitMs).coerceAtLeast(1L)
                                            val bps = ((written - lastEmitBytes) * 1000L) / dtMs
                                            val eta = if (bps > 0L && totalBytes > written) (totalBytes - written) / bps else -1L
                                            onProgress(Progress(written, totalBytes, bps, activeStreams = 1, maxStreams = 1, etaSeconds = eta))
                                            lastEmitMs = now
                                            lastEmitBytes = written
                                        }
                                    }
                                } finally {
                                    // Flush partial bytes cleanly on mid-stream TCP RST so HTTP Range resumes from disk!
                                    runCatching { outStream.flush() }
                                }
                                try {
                                    outStream.fd.sync()
                                } catch (syncErr: java.io.IOException) {
                                    throw LocalStorageWriteException(isPermissionError = false, cause = syncErr)
                                }
                            }
                            if (contentLen > 0L && bytesReadThisReq < contentLen) {
                                transientRetryError = "Truncated download stream for ${destFile.name}: received $bytesReadThisReq/$contentLen bytes"
                            } else if (effectiveLinkedSize > 0L && written > effectiveLinkedSize) {
                                return Result(
                                    false,
                                    destFile,
                                    error = "Download size mismatch for ${destFile.name}: received $written B vs X-Linked-Size=$effectiveLinkedSize B.",
                                    usedUrl = sourceUrl,
                                )
                            } else if (totalBytes > 0L && written < totalBytes) {
                                transientRetryError = "Incomplete download for ${destFile.name}: received $written/$totalBytes bytes"
                            } else if (effectiveLinkedSize > 0L && written < effectiveLinkedSize) {
                                transientRetryError = "Incomplete download for ${destFile.name}: received $written/$effectiveLinkedSize bytes (X-Linked-Size)"
                            } else {
                                onProgress(Progress(written, totalBytes, 0L, activeStreams = 1, maxStreams = 1, etaSeconds = 0L))
                            }
                        }
                    }
                }
            } catch (storageErr: LocalStorageWriteException) {
                val label = if (storageErr.isPermissionError) {
                    "Storage permission error writing ${destFile.name}"
                } else {
                    "Storage I/O error writing ${destFile.name}"
                }
                return Result(
                    false,
                    destFile,
                    error = "$label: ${storageErr.message ?: storageErr::class.java.simpleName}",
                    usedUrl = sourceUrl,
                )
            } catch (se: SecurityException) {
                val msg = se.message.orEmpty()
                val errText = if (msg.contains("Blocked unsafe", ignoreCase = true)) {
                    msg
                } else {
                    "Storage permission error writing ${destFile.name}: ${msg.ifBlank { "Permission denied" }}"
                }
                return Result(
                    false,
                    destFile,
                    error = errText,
                    usedUrl = sourceUrl,
                )
            } catch (t: Throwable) {
                if (isCancelled()) {
                    return Result(false, destFile, error = "Download paused/cancelled", usedUrl = sourceUrl)
                }
                val partNow = if (partFile.isFile) partFile.length() else existingBytes
                val stalledOnRead = t is java.net.SocketTimeoutException &&
                    hasAlternateMirror &&
                    stallTimeoutMs > 0L
                if (stalledOnRead) {
                    // Preserve flushed .part bytes on disk and fail over immediately to the next mirror for Range resume!
                    return Result(
                        false,
                        destFile,
                        error = "Mirror stalled after ${stallTimeoutMs}ms at $partNow B — switching mirror",
                        usedUrl = sourceUrl,
                    )
                }
                transientRetryError = "Network error: ${t.message ?: t::class.java.simpleName}"
            }

            if (retryFromScratch) continue
            val retryErr = transientRetryError
            if (retryErr != null) {
                networkAttempts++
                if (networkAttempts >= SINGLE_STREAM_MAX_ATTEMPTS || isCancelled()) {
                    return Result(false, destFile, error = retryErr, usedUrl = sourceUrl)
                }
                if (!sleepWithCancelCheck(singleStreamRetryBackoffMs(networkAttempts), isCancelled)) {
                    return Result(false, destFile, error = "Download paused/cancelled", usedUrl = sourceUrl)
                }
                continue
            }
            break
        }

        return finalizeAndVerify(
            partFile = partFile,
            metaFile = File(parent, "${destFile.name}.part.meta"),
            destFile = destFile,
            expectedSha256 = expectedSha256,
            usedUrl = sourceUrl,
            parallelUsed = false,
            chunksDownloaded = 1,
            requireExpectedSha256 = requireExpectedSha256,
        )
    }

    internal fun finalizeAndVerify(
        partFile: File,
        metaFile: File,
        destFile: File,
        expectedSha256: String,
        usedUrl: String,
        parallelUsed: Boolean,
        chunksDownloaded: Int,
        requireExpectedSha256: Boolean = false,
    ): Result {
        val validatorFile = File("${partFile.absolutePath}.validator")
        return try {
            val normExpected = expectedSha256.trim().lowercase(Locale.ROOT)
            // Fail closed BEFORE streaming multi-GB SHA-256 (#319): reject missing pinned hash
            // when required (official downloads) or malformed/truncated non-blank expected SHA-256.
            if (requireExpectedSha256 && !SHA256_HEX_64_RE.matches(normExpected)) {
                partFile.delete()
                if (metaFile.exists()) metaFile.delete()
                if (validatorFile.exists()) validatorFile.delete()
                return Result(
                    success = false,
                    destFile = destFile,
                    sha256 = "",
                    error = "Missing or malformed pinned SHA-256 for ${destFile.name} (required for official downloads).",
                    usedUrl = usedUrl,
                    parallelUsed = parallelUsed,
                )
            }
            if (normExpected.isNotEmpty() && !SHA256_HEX_64_RE.matches(normExpected)) {
                partFile.delete()
                if (metaFile.exists()) metaFile.delete()
                if (validatorFile.exists()) validatorFile.delete()
                return Result(
                    success = false,
                    destFile = destFile,
                    sha256 = "",
                    error = "Malformed expected SHA-256 for ${destFile.name} (must be 64 hex chars).",
                    usedUrl = usedUrl,
                    parallelUsed = parallelUsed,
                )
            }
            val actualSha = computeSha256(partFile)
            if (normExpected.length == 64 && actualSha != normExpected) {
                partFile.delete()
                if (metaFile.exists()) metaFile.delete()
                if (validatorFile.exists()) validatorFile.delete()
                return Result(
                    success = false,
                    destFile = destFile,
                    sha256 = actualSha,
                    error = "SHA-256 mismatch for ${destFile.name}: got ${actualSha.take(12)}…, expected ${normExpected.take(12)}…",
                    usedUrl = usedUrl,
                    parallelUsed = parallelUsed,
                )
            }

            if (!partFile.renameTo(destFile)) {
                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }
            }
            if (metaFile.exists()) metaFile.delete()
            if (validatorFile.exists()) validatorFile.delete()
            Result(
                success = true,
                destFile = destFile,
                sha256 = actualSha,
                usedUrl = usedUrl,
                parallelUsed = parallelUsed,
                chunksDownloaded = chunksDownloaded,
            )
        } catch (t: Throwable) {
            Result(
                success = false,
                destFile = destFile,
                error = "Storage I/O error finalizing ${destFile.name}: ${t.message ?: t::class.java.simpleName}",
                usedUrl = usedUrl,
                parallelUsed = parallelUsed,
            )
        }
    }

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(2 * 1024 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val digest = md.digest()
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}
