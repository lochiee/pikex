package pikex.platform

import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import io.ktor.client.engine.okhttp.OkHttpConfig
import java.net.Proxy
import java.net.SocketAddress
import java.net.URI
import java.io.IOException
import java.net.ProxySelector
import java.net.http.HttpClient
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

enum class ProxyMode(val key: String, val label: String) {
    NONE("none", "不使用代理"), SYSTEM("system", "跟随系统");

    companion object {
        fun fromSaved(value: String?): ProxyMode = if (value.isNullOrBlank() || value == NONE.key) NONE else SYSTEM
    }
}

private val directProxy = ProxySelector.of(null)
private val systemProxy by lazy { ProxySelector.getDefault() ?: directProxy }

fun initializeNetworkProxy() {
    // Keep the OS selector for clients that opt in.
    systemProxy
    ProxySelector.setDefault(directProxy)
}

private fun ProxyMode.selector(system: ProxySelector) = if (this == ProxyMode.NONE) directProxy else system

internal fun tmdbHttpClient(mode: ProxyMode, system: ProxySelector = systemProxy): HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
        .proxy(mode.selector(system)).build()

fun artworkHttpClient(mode: ProxyMode, cookies: java.net.CookieHandler? = null): HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .proxy(mode.selector(systemProxy)).followRedirects(HttpClient.Redirect.NORMAL)
        .apply { if (cookies != null) cookieHandler(cookies) }.build()

internal class PlaybackNetwork(
    mode: ProxyMode,
    system: ProxySelector = systemProxy,
    cooldown: PlaybackCooldown = PlaybackCooldown(),
) : AutoCloseable {
    private val connectionBudget = PikPakClient.DEFAULT_CONNECTION_BUDGET
    private val accountConnectionBudget = PikPakClient.DEFAULT_ACCOUNT_CONNECTION_BUDGET

    // Set the selector before Ktor creates its OkHttp clients, retaining SDK tuning and response cleanup.
    val http = playbackHttpClient({ mode }, cooldown, system)
    val client = PikPakClient("pikex", sessionStore = InMemorySessionStore(), cdnHttpClient = http,
        connectionBudget = connectionBudget, accountConnectionBudget = accountConnectionBudget)

    override fun close() {
        try { client.close() } finally { http.close() }
    }
}

internal fun playbackHttpClient(mode: () -> ProxyMode, cooldown: PlaybackCooldown, system: ProxySelector = systemProxy) =
    PikPakClient.tunedCdnClient(PikPakClient.DEFAULT_ACCOUNT_CONNECTION_BUDGET).apply {
        (engineConfig as OkHttpConfig).config {
            proxySelector(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> = mode().selector(system).select(uri)
                override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) =
                    mode().selector(system).connectFailed(uri, address, failure)
            })
            addInterceptor(cooldown)
        }
    }

internal class PlaybackCooldown(private val now: () -> Instant = Instant::now) : Interceptor {
    private val until = AtomicReference(Instant.MIN)

    fun remainingSeconds(): Long {
        val remaining = Duration.between(now(), until.get())
        if (remaining.isNegative) return 0
        return remaining.seconds + if (remaining.nano > 0) 1 else 0
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val remaining = remainingSeconds()
        if (remaining > 0) {
            return Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(429).message("Playback temporarily rate limited")
                .header("Retry-After", remaining.toString()).body("".toResponseBody()).build()
        }
        val response = chain.proceed(chain.request())
        if (response.code == 429) {
            val received = now()
            val retryAfter = response.header("Retry-After")?.trim()
            val deadline = rateLimitDeadline(retryAfter, received)
            until.accumulateAndGet(deadline, ::maxOf)
        }
        return response
    }

    private fun rateLimitDeadline(value: String?, received: Instant): Instant {
        val seconds = value?.toLongOrNull()?.takeIf { it >= 0 }
        if (seconds != null) return received.plusSeconds(minOf(seconds, Instant.MAX.epochSecond - received.epochSecond))
        val date = value?.let { runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull() }
        return if (date != null) maxOf(received, date) else received.plusSeconds(60)
    }
}
