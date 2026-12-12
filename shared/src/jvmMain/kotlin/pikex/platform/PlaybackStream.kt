// SPDX-License-Identifier: AGPL-3.0-only
// Adapts Piko's PlaybackSessionPreparer and PikoMediaProxy from the bundled reference checkout.
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package pikex.platform

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.nihildigit.pikpak.BlockStore
import io.github.nihildigit.pikpak.BufferBudget
import io.github.nihildigit.pikpak.ConsumerIntent
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.PikPakException
import io.github.nihildigit.pikpak.PikPakFileCache
import io.github.nihildigit.pikpak.PikPakFileHandle
import io.github.nihildigit.pikpak.RangeSource
import io.github.nihildigit.pikpak.PikPakStreamReader
import io.github.nihildigit.pikpak.PlaybackBufferSnapshot
import io.github.nihildigit.pikpak.FileReactivatingException
import io.github.nihildigit.pikpak.RangeReader
import io.github.nihildigit.pikpak.ReadEndReason
import io.github.nihildigit.pikpak.ServiceIntent
import io.github.nihildigit.pikpak.UrlExpiredException
import io.github.nihildigit.pikpak.UrlRequest
import io.github.nihildigit.pikpak.fileCache
import io.github.nihildigit.pikpak.internal.FileReactivationCoordinator
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpMethod
import io.ktor.http.encodedPath
import io.ktor.utils.io.readAvailable
import java.io.IOException
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.StateFlow
import pikex.library.CatalogFailure
import pikex.library.MediaLink
import pikex.playback.PlaybackTransport
import pikex.playback.StreamIssue

internal fun PikPakClient.keepDriveReadOnly() {
    apiClient.plugin(HttpSend).intercept { request ->
        // A fileHandle can try to recreate a missing file. Reject that request before sending it.
        if (request.url.encodedPath.startsWith("/drive/") && request.method != HttpMethod.Get && request.method != HttpMethod.Head) {
            throw CatalogFailure("网盘播放按只读方式访问")
        }
        execute(request)
    }
}

const val REFERENCE_VIDEO_BYTES_PER_SECOND = 1_250_000L

fun playbackCacheByteLimit(seconds: Int, bytesPerSecond: Long? = null): Long {
    val duration = seconds.coerceIn(60, 600).toLong()
    val rate = bytesPerSecond?.takeIf { it > 0 } ?: REFERENCE_VIDEO_BYTES_PER_SECOND
    val heapLimit = (Runtime.getRuntime().maxMemory() / 4).coerceAtMost(1024 * MIB)
    return rate.coerceAtMost(Long.MAX_VALUE / duration).times(duration).coerceAtMost(heapLimit)
}

internal class PlaybackBlockStore(private var capacity: Long = playbackCacheByteLimit(60)) : BlockStore {
    private val blocks = LinkedHashMap<Pair<String, Long>, ByteArray>(16, .75f, true)
    private var retainedBytes = 0L
    val size: Long get() = synchronized(blocks) { retainedBytes }
    val limit: Long get() = synchronized(blocks) { capacity }

    override suspend fun read(file: String, offset: Long, length: Int): ByteArray? = synchronized(blocks) {
        blocks[file to offset]?.takeIf { it.size >= length }?.copyOf(length)
    }

    override suspend fun write(file: String, offset: Long, bytes: ByteArray) {
        synchronized(blocks) {
            if (bytes.isEmpty() || bytes.size > capacity) return
            retainedBytes += bytes.size - (blocks.put(file to offset, bytes.copyOf())?.size ?: 0)
            trim()
        }
    }

    fun resize(bytes: Long) = synchronized(blocks) {
        capacity = bytes
        trim()
    }

    private fun trim() {
        val oldest = blocks.values.iterator()
        while (retainedBytes > capacity && oldest.hasNext()) {
            retainedBytes -= oldest.next().size
            oldest.remove()
        }
    }

    fun clear() = synchronized(blocks) { blocks.clear(); retainedBytes = 0L }
}

private data class PlaybackSource(val range: RangeSource, val reactivating: StateFlow<Boolean>, val close: () -> Unit)

private fun rangeSource(client: PikPakClient, url: suspend (UrlRequest) -> String): PlaybackSource {
    val activation = FileReactivationCoordinator(client)
    val reader = RangeReader(client, url, connectionBudget = client.connectionBudget, gate = null, coordinator = activation)
    return PlaybackSource(reader, activation.isReactivating, reader::close)
}

internal class PlaybackStream private constructor(
    client: PikPakClient,
    size: Long,
    private val mediaRate: Long?,
    private val cooldown: PlaybackCooldown?,
    private val source: PlaybackSource,
    blockStore: BlockStore? = null,
    storeKey: String = "",
) : PlaybackTransport {
    constructor(client: PikPakClient, size: Long, mediaRate: Long?, cooldown: PlaybackCooldown? = null,
        url: suspend (UrlRequest) -> String,
    ) : this(client, size, mediaRate, cooldown, rangeSource(client, url))

    constructor(client: PikPakClient, handle: PikPakFileHandle, size: Long, mediaRate: Long?,
        cooldown: PlaybackCooldown, blockStore: BlockStore, storeKey: String,
    ) : this(client, size, mediaRate, cooldown,
        PlaybackSource(handle, handle.isReactivating, handle::close), blockStore, storeKey)

    private val jobs = SupervisorJob()
    private val closed = AtomicBoolean()
    override val reactivating = source.reactivating
    private val cache: PikPakFileCache = try {
        client.fileCache(source.range, size, storeKey = storeKey, blockStore = blockStore,
            coroutineContext = jobs, mediaBytesPerSecond = mediaRate)
    } catch (error: Exception) {
        jobs.cancel()
        source.close()
        throw error
    }
    private fun bufferBudget(seconds: Int, maxBytes: Long) = BufferBudget(
        targetBuffer = seconds.seconds,
        maxReadAheadBytes = maxBytes,
        waitingReadAheadBytes = minOf(maxBytes, mediaRate?.coerceAtMost(4 * MIB)?.times(3)
            ?.coerceIn(10 * 256L * 1024, 4 * MIB) ?: (10 * 256L * 1024)),
    )
    private val demand = client.openTransferDemand(ConsumerIntent(service = ServiceIntent.WAITING,
        bufferBudget = bufferBudget(60, playbackCacheByteLimit(60, mediaRate))))
    private val endpoint = try {
        PlaybackEndpoint(::respond)
    } catch (error: Exception) {
        releaseReads()
        throw error
    }
    val address: String get() = endpoint.address
    private var prewarm: Job? = null
    @Volatile private var readIssue: StreamIssue? = null
    override val issue: StreamIssue?
        get() = if ((cooldown?.remainingSeconds() ?: 0) > 0) StreamIssue.RATE_LIMITED else readIssue
    override val receivedBytes: Long get() = cache.receivedBytes

    fun prewarm(startMs: Long, durationMs: Long?, original: Boolean) {
        val ranges = playbackPrewarmRanges(cache.size, startMs, durationMs, original)
        prewarm = cache.prefetch(ranges, demand, PikPakStreamReader.BLOCKING_PRIORITY)
    }

    override fun configureCache(seconds: Int, maxBytes: Long) {
        demand.updateIntent { it.copy(bufferBudget = bufferBudget(seconds, maxBytes)) }
    }

    override fun seek() {
        prewarm?.cancel()
        readIssue = null
        // A buffered seek can keep the current HTTP response open. mpv closes it when opening another range.
        demand.updateIntent { it.copy(service = ServiceIntent.WAITING, playbackSample = null) }
    }

    override fun update(waiting: Boolean, playing: Boolean, bufferedSeconds: Double?) {
        val service = when {
            waiting -> ServiceIntent.WAITING
            playing -> ServiceIntent.PLAYING
            else -> ServiceIntent.PAUSED
        }
        if (service != demand.intent.service) {
            if (service == ServiceIntent.PAUSED) prewarm?.cancel()
            demand.updateIntent { it.copy(service = service) }
        }
        val buffered = bufferedSeconds?.takeIf { it.isFinite() && it >= 0 }?.seconds
        if (buffered != null) demand.reportPlaybackBuffer(
            PlaybackBufferSnapshot(demand.intent.epoch, buffered, TimeSource.Monotonic.markNow(), mediaRate),
        )
    }

    private fun respond(exchange: HttpExchange) {
        val size = cache.size
        val header = exchange.requestHeaders.getFirst("Range")
        val range = playbackRange(header, size)
        val headers = exchange.responseHeaders
        headers.set("Accept-Ranges", "bytes")
        if (range == null) {
            headers.set("Content-Range", "bytes */$size")
            exchange.sendResponseHeaders(416, -1)
            return
        }
        val length = range.last - range.first + 1
        val status = if (header == null) 200 else 206
        headers.set("Content-Type", "application/octet-stream")
        if (status == 206) headers.set("Content-Range", "bytes ${range.first}-${range.last}/$size")
        if (exchange.requestMethod == "HEAD") {
            headers.set("Content-Length", length.toString())
            exchange.sendResponseHeaders(status, -1)
            return
        }
        runBlocking(jobs) {
            val ticket = cache.beginRead(demand, range.first, range.last + 1)
            var reason = ReadEndReason.ConsumerClosed
            var started = false
            var remaining = length
            try {
                val bytes = ByteArray(64 * 1024)
                while (true) {
                    val count = try {
                        ticket.readSome(bytes)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        readIssue = streamIssue(error)
                        reason = ReadEndReason.SourceFailed
                        if (!started) {
                            headers.remove("Content-Range")
                            exchange.sendResponseHeaders(502, -1)
                        }
                        return@runBlocking
                    }
                    if (count < 0) {
                        if (remaining == 0L) reason = ReadEndReason.RangeCompleted
                        else {
                            readIssue = StreamIssue.NETWORK
                            reason = ReadEndReason.SourceFailed
                            if (!started) {
                                headers.remove("Content-Range")
                                exchange.sendResponseHeaders(502, -1)
                            }
                        }
                        break
                    }
                    if (count == 0) continue
                    if (!started) {
                        exchange.sendResponseHeaders(status, length)
                        started = true
                    }
                    exchange.responseBody.write(bytes, 0, count)
                    remaining -= count
                }
            } catch (error: CancellationException) {
                reason = ReadEndReason.Cancelled
                throw error
            } finally {
                ticket.endRead(reason)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        prewarm?.cancel()
        try { releaseReads() } finally { endpoint.close() }
    }

    private fun releaseReads() {
        demand.close()
        jobs.cancel()
        try { cache.close() } finally { source.close() }
    }
}

internal fun playbackPrewarmRanges(size: Long, startMs: Long, durationMs: Long?, original: Boolean): List<LongRange> {
    if (size <= 0) return emptyList()
    val block = 256L * 1024
    // Container indexes can live at either end. Approximate offsets are useful only on the transcodes.
    if (original || startMs <= 0) return listOf(0L until minOf(size, block))
    val ranges = buildList {
        add(0L until minOf(size, 2 * block))
        add(((size - block).coerceAtLeast(0) / block * block) until size)
        if (durationMs != null && startMs < durationMs) {
            val offset = (size * (startMs.toDouble() / durationMs)).toLong().coerceAtMost(size - 1)
            val aligned = offset / block * block
            add(aligned until (aligned + minOf(block, size - aligned)))
        }
    }
    val merged = mutableListOf<LongRange>()
    for (range in ranges.sortedBy { it.first }) {
        val previous = merged.lastOrNull()
        if (previous != null && range.first <= previous.last + 1) {
            merged[merged.lastIndex] = previous.first..maxOf(previous.last, range.last)
        } else merged.add(range)
    }
    return merged
}

// Some links omit the size required by the SDK cache. Relay the player's request through the same CDN client.
internal class PlaybackRelay(private val client: HttpClient, private val link: MediaLink) : PlaybackTransport {
    private val jobs = SupervisorJob()
    private val bytes = AtomicLong()
    private val endpoint = PlaybackEndpoint(::respond)
    val address: String get() = endpoint.address
    @Volatile override var issue: StreamIssue? = null
        private set
    override val receivedBytes: Long get() = bytes.get()

    private fun respond(exchange: HttpExchange) = runBlocking(jobs) {
        val head = exchange.requestMethod == "HEAD"
        val requestedRange = exchange.requestHeaders.getFirst("Range")
        var started = false
        try {
            client.prepareRequest(link.url) {
                method = if (head) HttpMethod.Head else HttpMethod.Get
                header("Accept-Encoding", "identity")
                requestedRange?.let { header("Range", it) }
            }.execute { response ->
                val status = response.status.value
                val expired = link.expiresAtSeconds?.let { it <= Instant.now().epochSecond } == true
                val hint = response.headers["X-Xos-Err-Desc"].orEmpty()
                issue = when {
                    status == 429 -> StreamIssue.RATE_LIMITED
                    hint.trim() == "5" -> StreamIssue.REACTIVATING
                    status == 402 || hint.contains("quota", true) || hint.contains("limit", true) -> StreamIssue.QUOTA
                    status in setOf(401, 403, 404) && (expired || hint.contains("expir", true)) -> StreamIssue.EXPIRED
                    status in setOf(401, 403, 404) -> StreamIssue.ACCESS
                    status >= 500 -> StreamIssue.NETWORK
                    else -> null
                }
                if (issue == StreamIssue.REACTIVATING) {
                    exchange.sendResponseHeaders(503, -1)
                    return@execute
                }
                for (name in listOf("Content-Type", "Content-Range", "Accept-Ranges", "Content-Encoding")) {
                    response.headers[name]?.let { exchange.responseHeaders.set(name, it) }
                }
                val length = response.headers["Content-Length"]?.toLongOrNull()
                if (!head && status in 200..299 && (length == 0L || status == 204 || status == 205 ||
                        (status == 200 && requestedRange != null && !requestedRange.startsWith("bytes=0-", ignoreCase = true)))) {
                    issue = StreamIssue.NETWORK
                    exchange.sendResponseHeaders(502, -1)
                    return@execute
                }
                if (head && length != null) exchange.responseHeaders.set("Content-Length", length.toString())
                val hasBody = !head && status in 200..299 && status !in setOf(204, 205) && length != 0L
                exchange.sendResponseHeaders(status, if (hasBody) length ?: 0 else -1)
                started = true
                if (!hasBody) return@execute
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(64 * 1024)
                var transferred = 0L
                while (true) {
                    val count = channel.readAvailable(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    transferred += count
                    bytes.addAndGet(count.toLong())
                    try {
                        exchange.responseBody.write(buffer, 0, count)
                    } catch (_: IOException) {
                        return@execute
                    }
                }
                if (transferred == 0L || length != null && transferred != length) issue = StreamIssue.NETWORK
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            issue = StreamIssue.NETWORK
            if (!started) exchange.sendResponseHeaders(502, -1)
        }
    }

    override fun seek() {
        issue = null
    }
    override fun update(waiting: Boolean, playing: Boolean, bufferedSeconds: Double?) = Unit
    override fun close() {
        jobs.cancel()
        endpoint.close()
    }
}

private class PlaybackEndpoint(respond: (HttpExchange) -> Unit) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 8)
    private val executor = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(8),
        Thread.ofPlatform().daemon().name("pikex-playback-", 0).factory())
    private val host = "127.0.0.1:${server.address.port}"
    private val path = "/${UUID.randomUUID()}/video"
    val address = "http://$host$path"

    init {
        try {
            server.executor = executor
            server.createContext("/") { exchange ->
                exchange.use {
                    try {
                        if (it.requestURI.rawPath != path || it.requestURI.rawQuery != null || it.requestHeaders.getFirst("Host") != host) {
                            it.sendResponseHeaders(404, -1)
                        } else if (it.requestMethod !in setOf("GET", "HEAD")) {
                            it.responseHeaders.set("Allow", "GET, HEAD")
                            it.sendResponseHeaders(405, -1)
                        } else {
                            it.responseHeaders.set("Cache-Control", "no-store")
                            respond(it)
                        }
                    } catch (_: IOException) {
                        // A player seek or close can interrupt writes to the local socket.
                    } catch (_: CancellationException) {
                    }
                }
            }
            server.start()
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}

private const val MIB = 1024L * 1024L
private val byteRange = Regex("""bytes=([0-9]*)-([0-9]*)""", RegexOption.IGNORE_CASE)

internal fun playbackRange(header: String?, size: Long): LongRange? {
    if (size <= 0) return null
    if (header == null) return 0L until size
    val parts = byteRange.matchEntire(header.trim())?.groupValues ?: return null
    val (start, end) = parts.drop(1)
    if (start.isEmpty()) {
        val suffix = end.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return (size - suffix).coerceAtLeast(0) until size
    }
    val first = start.toLongOrNull()?.takeIf { it < size } ?: return null
    val last = if (end.isEmpty()) size - 1 else end.toLongOrNull()?.coerceAtMost(size - 1) ?: return null
    return (first..last).takeUnless { it.isEmpty() }
}

private fun streamIssue(error: Exception): StreamIssue {
    val cause = generateSequence<Throwable>(error) { it.cause }.take(8).filterIsInstance<PikPakException>().firstOrNull()
        ?: return StreamIssue.NETWORK
    val hint = cause.xosErrorDescription.orEmpty() + " " + cause.errorMessage
    return when {
        cause.httpStatus == 429 -> StreamIssue.RATE_LIMITED
        cause is FileReactivatingException || cause.xosErrorDescription?.trim() == "5" -> StreamIssue.REACTIVATING
        cause.httpStatus == 402 || hint.contains("quota", true) || hint.contains("vip", true) -> StreamIssue.QUOTA
        cause is UrlExpiredException || hint.contains("expired", true) -> StreamIssue.EXPIRED
        cause.httpStatus in setOf(401, 403, 404) -> StreamIssue.ACCESS
        else -> StreamIssue.NETWORK
    }
}
