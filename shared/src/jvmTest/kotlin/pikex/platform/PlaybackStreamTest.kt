package pikex.platform

import com.sun.net.httpserver.HttpServer
import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.PikPakFileHandle
import io.github.nihildigit.pikpak.VariantLink
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.post
import io.github.nihildigit.pikpak.UrlRequest
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.future.await
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import pikex.library.CatalogFailure
import pikex.library.MediaLink
import pikex.playback.StreamIssue

class PlaybackStreamTest {
    @Test
    fun rangeRequestsUseSdkParallelReadsAndRefreshAnExpiredLink() = runBlocking {
        val content = ByteArray(4 * 1024 * 1024) { (it / 257 + it * 17).toByte() }
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val refreshes = AtomicInteger()
        val releaseTail = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(8)
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 8).apply {
            this.executor = executor
            createContext("/expired") { exchange -> exchange.use { it.sendResponseHeaders(403, -1) } }
            createContext("/valid") { exchange ->
                exchange.use {
                    val range = requireNotNull(playbackRange(it.requestHeaders.getFirst("Range"), content.size.toLong()))
                    val reading = active.incrementAndGet()
                    peak.accumulateAndGet(reading, ::maxOf)
                    try {
                        Thread.sleep(75)
                        if (range.first >= 256 * 1024) check(releaseTail.await(15, TimeUnit.SECONDS))
                        it.responseHeaders.set("Content-Range", "bytes ${range.first}-${range.last}/${content.size}")
                        it.sendResponseHeaders(206, range.last - range.first + 1)
                        it.responseBody.write(content, range.first.toInt(), (range.last - range.first + 1).toInt())
                    } finally { active.decrementAndGet() }
                }
            }
            start()
        }
        val endpoint = "http://127.0.0.1:${upstream.address.port}"
        val http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()
        suspend fun request(url: String, range: String? = null, head: Boolean = false): HttpResponse<ByteArray> {
            val builder = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(20))
            range?.let { builder.header("Range", it) }
            if (head) builder.method("HEAD", HttpRequest.BodyPublishers.noBody())
            return http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofByteArray()).await()
        }

        try {
            val client = PikPakClient("fixture", sessionStore = InMemorySessionStore())
            try {
                PlaybackStream(client, content.size.toLong(), 1024 * 1024L) { reason ->
                    if (reason == UrlRequest.Initial) "$endpoint/expired" else {
                        assertTrue(reason is UrlRequest.Expired)
                        refreshes.incrementAndGet()
                        "$endpoint/valid"
                    }
                }.use { stream ->
                    val url = stream.address
                    assertEquals(404, request(url.substringBeforeLast('/') + "/wrong").statusCode())
                    assertEquals(416, request(url, "bytes=${content.size}-").statusCode())
                    val head = request(url, "bytes=-32", head = true)
                    assertEquals(206, head.statusCode())
                    assertEquals("32", head.headers().firstValue("Content-Length").orElse(""))
                    assertEquals(0L, stream.receivedBytes)

                    val end = 2 * 1024 * 1024
                    val streaming = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(20))
                        .header("Range", "bytes=137-${end - 1}").build()
                    val result = http.sendAsync(streaming, HttpResponse.BodyHandlers.ofInputStream()).await()
                    assertEquals(206, result.statusCode())
                    result.body().use { response ->
                        val received = response.readNBytes(512)
                        stream.seek()
                        releaseTail.countDown()
                        assertContentEquals(content.copyOfRange(137, end), received + response.readAllBytes())
                    }
                    assertEquals(1, refreshes.get())
                    assertTrue(peak.get() > 1, "one movie request should use parallel CDN ranges, got peak ${peak.get()}")
                    assertTrue(stream.receivedBytes >= end - 137)
                    assertEquals(null, stream.issue)

                    stream.seek()
                    val suffix = request(url, "bytes=-32")
                    assertEquals(206, suffix.statusCode())
                    assertContentEquals(content.takeLast(32).toByteArray(), suffix.body())
                }
            } finally { client.close() }
        } finally {
            releaseTail.countDown()
            upstream.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun coldCdnResponseReportsReactivationInBothTransports() = runBlocking {
        val hits = AtomicInteger()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 8).apply {
            createContext("/") { exchange -> exchange.use {
                if (hits.incrementAndGet() == 1 || it.requestURI.path == "/relay") {
                    it.responseHeaders.set("X-Xos-Err-Desc", "5")
                    it.sendResponseHeaders(200, -1)
                } else {
                    val range = requireNotNull(playbackRange(it.requestHeaders.getFirst("Range"), 256))
                    it.responseHeaders.set("Content-Range", "bytes ${range.first}-${range.last}/256")
                    val count = (range.last - range.first + 1).toInt()
                    it.sendResponseHeaders(206, count.toLong())
                    it.responseBody.write(ByteArray(count))
                }
            } }
            start()
        }
        val endpoint = "http://127.0.0.1:${upstream.address.port}"
        val client = PikPakClient("fixture", sessionStore = InMemorySessionStore())
        val relayClient = PikPakClient.tunedCdnClient(8)
        val http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()
        try {
            suspend fun request(url: String): Int {
                val request = HttpRequest.newBuilder(URI(url)).header("Range", "bytes=0-31")
                    .timeout(Duration.ofSeconds(15)).build()
                return http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode()
            }
            PlaybackStream(client, 256, null) { endpoint }.use { stream ->
                val active = async { withTimeout(10_000) { stream.reactivating.first { it } } }
                assertEquals(206, request(stream.address))
                assertTrue(active.await())
            }
            PlaybackRelay(relayClient, MediaLink("$endpoint/relay")).use { relay ->
                assertEquals(503, request(relay.address))
                assertEquals(StreamIssue.REACTIVATING, relay.issue)
            }
        } finally {
            client.close()
            relayClient.close()
            upstream.stop(0)
        }
    }

    @Test
    fun reopeningAnSdkFileHandleReusesCachedBytes() = runBlocking {
        val payload = ByteArray(256 * 1024) { it.toByte() }
        val downloads = AtomicInteger()
        val writes = AtomicInteger()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 8).apply {
            createContext("/drive/v1/files") { exchange -> exchange.use { writes.incrementAndGet(); it.sendResponseHeaders(200, -1) } }
            createContext("/video") { exchange -> exchange.use {
                downloads.incrementAndGet()
                val range = checkNotNull(playbackRange(it.requestHeaders.getFirst("Range"), payload.size.toLong()))
                it.responseHeaders.set("Content-Range", "bytes ${range.first}-${range.last}/${payload.size}")
                val count = (range.last - range.first + 1).toInt()
                it.sendResponseHeaders(206, count.toLong())
                it.responseBody.write(payload, range.first.toInt(), count)
            } }
            start()
        }
        val endpoint = "http://127.0.0.1:${upstream.address.port}"
        val api = io.ktor.client.HttpClient(OkHttp)
        val client = PikPakClient("fixture", sessionStore = InMemorySessionStore(), httpClient = api)
        val http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()
        try {
            client.keepDriveReadOnly()
            assertFailsWith<CatalogFailure> { api.post("$endpoint/drive/v1/files") }
            assertEquals(0, writes.get())
            val store = PlaybackBlockStore()
            repeat(2) {
                val handle = PikPakFileHandle(client, gcid = "fixture", size = payload.size.toLong(), name = "fixture.mp4",
                    initialFileId = "fixture", initialLink = VariantLink(url = "$endpoint/video", expiresAt = null),
                    streamSize = payload.size.toLong())
                PlaybackStream(client, handle, payload.size.toLong(), null, PlaybackCooldown(), store, "fixture").use { stream ->
                    val request = HttpRequest.newBuilder(URI(stream.address)).timeout(Duration.ofSeconds(10)).build()
                    val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).await()
                    assertEquals(200, response.statusCode())
                    assertContentEquals(payload, response.body())
                }
            }
            assertEquals(1, downloads.get())
        } finally {
            client.close()
            api.close()
            upstream.stop(0)
        }
    }

    @Test
    fun reducingCacheLimitEvictsOldBlocksAndClearingResetsUsage() = runBlocking {
        val store = PlaybackBlockStore(10)
        store.write("movie", 0, ByteArray(4))
        store.write("movie", 4, ByteArray(4))
        assertEquals(8L, store.size)
        store.resize(4)
        assertEquals(null, store.read("movie", 0, 4))
        assertEquals(4L, store.size)
        assertEquals(4L, store.limit)
        store.clear()
        assertEquals(0L, store.size)
    }

    @Test
    fun resumePrewarmReadsBoundedNonOverlappingRanges() {
        val block = 256L * 1024
        assertEquals(listOf(0L until block), playbackPrewarmRanges(10 * block, 6_000, 10_000, original = true))
        assertEquals(listOf(0L until 2 * block, 6 * block until 7 * block, 9 * block until 10 * block),
            playbackPrewarmRanges(10 * block, 6_000, 10_000, original = false))
        assertEquals(listOf(0L until block), playbackPrewarmRanges(block, 500, 1000, original = false))
    }

    @Test
    fun invalidAndOverflowRangesAreRejected() {
        assertEquals(null, playbackRange("bytes=7-6", 10))
        assertEquals(null, playbackRange("bytes=1-2,8-9", 10))
        assertEquals(null, playbackRange("bytes=99999999999999999999999999-", 10))
        assertEquals(2L..9L, playbackRange("bytes=2-999", 10))
        assertEquals(0L..9L, playbackRange("bytes=-999", 10))
    }

    @Test
    fun relayRejectsEmptyAndUnseekableResponsesInsteadOfReportingPlaybackSuccess() = runBlocking {
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 8).apply {
            createContext("/empty") { exchange -> exchange.use {
                it.responseHeaders.set("Content-Length", "0")
                it.sendResponseHeaders(206, -1)
            } }
            createContext("/ignored") { exchange -> exchange.use {
                it.sendResponseHeaders(200, 8)
                it.responseBody.write(ByteArray(8))
            } }
            start()
        }
        val client = PikPakClient.tunedCdnClient(8)
        val http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()
        try {
            for (path in listOf("empty", "ignored")) {
                val link = MediaLink("http://127.0.0.1:${upstream.address.port}/$path")
                PlaybackRelay(client, link).use { relay ->
                    val request = HttpRequest.newBuilder(URI(relay.address)).header("Range", "bytes=4-")
                        .timeout(Duration.ofSeconds(10)).build()
                    val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).await()
                    assertEquals(502, response.statusCode())
                    assertEquals(StreamIssue.NETWORK, relay.issue)
                    assertEquals(0L, relay.receivedBytes)
                }
            }
        } finally {
            client.close()
            upstream.stop(0)
        }
    }
}
