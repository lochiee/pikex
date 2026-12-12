package pikex.platform

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpExchange
import io.ktor.client.request.get
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import pikex.library.MediaLink
import pikex.playback.StreamIssue

class NetworkProxyTest {
    @Test fun directBypassesSystemProxyAndSystemRoutesBothRequestTypesThroughIt() {
        val origin = server("direct")
        val proxy = server("system")
        val selector = object : ProxySelector() {
            override fun select(uri: URI) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.address.port)))
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = error("Synthetic proxy unavailable")
        }
        try {
            for (mode in listOf(ProxyMode.NONE, ProxyMode.SYSTEM, ProxyMode.NONE)) {
                tmdbHttpClient(mode, selector).use { client ->
                    for (path in listOf("metadata", "poster")) {
                        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${origin.address.port}/$path")).build()
                        assertEquals(if (mode == ProxyMode.SYSTEM) "system" else "direct",
                            client.send(request, HttpResponse.BodyHandlers.ofString()).body())
                    }
                    for (host in listOf("api.themoviedb.org", "image.tmdb.org")) {
                        assertEquals(if (mode == ProxyMode.NONE) Proxy.NO_PROXY else selector.select(URI("https://$host")).single(),
                            client.proxy().orElseThrow().select(URI("https://$host")).single())
                    }
                }
            }
        } finally { origin.stop(0); proxy.stop(0) }
    }

    @Test fun playbackUsesTheSelectedProxyForCdnRangesAndTheSizeUnknownFallback() {
        val direct = "direct content"
        val viaProxy = "proxied content"
        val origin = videoServer(direct)
        val proxy = videoServer(viaProxy)
        val selector = object : ProxySelector() {
            override fun select(uri: URI) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.address.port)))
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = error("Synthetic proxy unavailable")
        }
        val url = "http://127.0.0.1:${origin.address.port}"
        try {
            HttpClient.newBuilder().proxy(ProxySelector.of(null)).build().use { player ->
                PlaybackNetwork(ProxyMode.NONE, selector).use { directNetwork ->
                    PlaybackNetwork(ProxyMode.SYSTEM, selector).use { proxyNetwork ->
                        val separatePools = listOf(directNetwork to direct, proxyNetwork to viaProxy, directNetwork to direct)
                        for ((network, expected) in separatePools) {
                            PlaybackStream(network.client, expected.length.toLong(), null) { "$url/range" }.use { stream ->
                                val response = player.send(videoRequest(stream.address, range = "bytes=1-5"), HttpResponse.BodyHandlers.ofString())
                                assertEquals(206, response.statusCode())
                                assertEquals(expected.substring(1, 6), response.body())
                            }
                            PlaybackRelay(network.http, MediaLink("$url/chunked")).use { stream ->
                                val response = player.send(videoRequest(stream.address, range = "bytes=2-"), HttpResponse.BodyHandlers.ofString())
                                assertEquals(206, response.statusCode())
                                assertEquals("bytes 2-${expected.lastIndex}/*", response.headers().firstValue("Content-Range").orElse(null))
                                assertEquals(expected.substring(2), response.body())
                                assertEquals(response.body().length.toLong(), stream.receivedBytes)
                            }
                        }
                    }
                }
            }
        } finally { origin.stop(0); proxy.stop(0) }
    }

    @Test fun savedChoicesAndLegacyAddressesRestoreWithoutRequiringAnAddress() {
        assertEquals(ProxyMode.NONE, ProxyMode.fromSaved(null))
        assertEquals(ProxyMode.NONE, ProxyMode.fromSaved(""))
        assertEquals(ProxyMode.NONE, ProxyMode.fromSaved("none"))
        assertEquals(ProxyMode.SYSTEM, ProxyMode.fromSaved("system"))
        assertEquals(ProxyMode.SYSTEM, ProxyMode.fromSaved("http://127.0.0.1:7890"))
    }

    @Test fun cdnRateLimitBlocksBothProxyModesUntilTheServerDeadline() = runBlocking {
        val requests = AtomicInteger()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange -> exchange.use {
                if (requests.incrementAndGet() == 1) {
                    it.responseHeaders.set("Retry-After", "120")
                    it.sendResponseHeaders(429, -1)
                } else it.sendResponseHeaders(204, -1)
            } }
            start()
        }
        val url = "http://127.0.0.1:${upstream.address.port}/video"
        var now = Instant.parse("2026-12-08T00:00:00Z")
        val cooldown = PlaybackCooldown { now }
        val selector = ProxySelector.of(null)
        try {
            PlaybackNetwork(ProxyMode.NONE, selector, cooldown).use { direct ->
                PlaybackNetwork(ProxyMode.SYSTEM, selector, cooldown).use { system ->
                    assertEquals(8, direct.client.connectionBudget)
                    assertEquals(16, direct.client.accountConnectionBudget)
                    assertEquals(429, direct.http.get(url).status.value)
                    now = now.plusSeconds(119)
                    val response = system.http.get(url)
                    assertEquals(429, response.status.value)
                    assertEquals("1", response.headers["Retry-After"])
                    assertEquals(1, requests.get())
                    PlaybackStream(system.client, 1L, null, cooldown) { url }.use {
                        assertEquals(StreamIssue.RATE_LIMITED, it.issue)
                    }
                    now = now.plusSeconds(1)
                    assertEquals(204, system.http.get(url).status.value)
                    assertEquals(2, requests.get())
                }
            }
        } finally { upstream.stop(0) }
    }

    private fun server(body: String) = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> exchange.use {
            val bytes = body.toByteArray()
            it.sendResponseHeaders(200, bytes.size.toLong())
            it.responseBody.write(bytes)
        } }
        start()
    }

    private fun videoRequest(url: String, range: String) = HttpRequest.newBuilder(URI(url))
        .timeout(Duration.ofSeconds(10)).header("Range", range).build()

    private fun videoServer(body: String) = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> exchange.use { it.writeVideo(body) } }
        start()
    }

    private fun HttpExchange.writeVideo(body: String) {
        val range = requireNotNull(playbackRange(requestHeaders.getFirst("Range"), body.length.toLong()))
        val data = body.substring(range.first.toInt(), range.last.toInt() + 1).toByteArray()
        val chunked = requestURI.path == "/chunked"
        responseHeaders.set("Content-Range", "bytes ${range.first}-${range.last}/${if (chunked) "*" else body.length}")
        sendResponseHeaders(206, if (chunked) 0 else data.size.toLong())
        responseBody.write(data)
    }
}
