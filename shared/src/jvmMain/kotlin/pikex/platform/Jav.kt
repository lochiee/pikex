package pikex.platform

import java.io.IOException
import java.io.StringReader
import java.net.CookieHandler
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.parser.ParserDelegator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import pikex.library.CatalogFailure
import pikex.library.Episode
import pikex.library.MediaCredit
import pikex.library.MediaKind
import pikex.library.MetaId
import pikex.library.Metadata
import pikex.library.MetadataProvider
import pikex.library.MovieCollection
import pikex.library.javCode

enum class JavSource(val label: String) { JAVDB("JavDB"), JAV_DATABASE("JAVDatabase"), JAVBUS("JavBus") }

class Jav(proxyMode: ProxyMode, source: JavSource = JavSource.JAVDB) : MetadataProvider {
    private class Connection(val mode: ProxyMode, val sessions: Map<JavSource, String> = emptyMap()) {
        val client by lazy { artworkHttpClient(mode) }
        val authenticated by lazy { sessions.mapValues { (site, value) -> artworkHttpClient(mode, JavDbCookies(value, site)) } }
    }
    @Volatile private var connection = Connection(proxyMode)
    @Volatile private var javBusPage: (suspend (String) -> String?)? = null
    @Volatile private var javBusUsesBrowser = false
    private val requests = Mutex()
    private var lastResponseNanos: Long? = null
    private val retryAt = ConcurrentHashMap<JavSource, Instant>()
    @Volatile var source = source

    @Synchronized
    fun configureProxy(mode: ProxyMode) {
        connection = Connection(mode, connection.sessions)
        javBusUsesBrowser = false
    }

    fun configureJavBusBrowser(reader: (suspend (String) -> String?)?) {
        javBusPage = reader
        javBusUsesBrowser = false
        retryAt.remove(JavSource.JAVBUS)
    }

    @Synchronized
    fun configureSession(value: String?, site: JavSource = JavSource.JAVDB) {
        val sessions = connection.sessions.toMutableMap()
        if (value == null) sessions.remove(site) else sessions[site] = validateJavSession(value, site)
        connection = Connection(connection.mode, sessions)
        retryAt.remove(site)
    }

    fun pauseMessage(source: JavSource = this.source): String? {
        val remaining = retryAt[source]?.let { Duration.between(Instant.now(), it).toSeconds() + 1 } ?: 0
        return if (remaining > 0) "${source.label} 已暂停，约 $remaining 秒后可重试" else null
    }

    suspend fun connectivity(): Boolean = search(MediaKind.MOVIE, "SSIS-001").isNotEmpty()

    fun verifyJavBusPage(html: String) {
        parseJavBus("SSIS-001", html)
    }

    suspend fun verifySession(value: String): Boolean = requests.withLock {
        withContext(Dispatchers.IO) {
            val candidate = validateJavDbSession(value)
            val active = Connection(connection.mode, mapOf(JavSource.JAVDB to candidate))
            val uri = URI("https://javdb.com/users/want_watch_videos")
            val response = try {
                if (active.mode == ProxyMode.SYSTEM && System.getProperty("os.name").startsWith("Windows")) {
                    requestThroughWindows(uri, "JavDB", session = candidate)
                } else requestThroughJava(active.authenticated.getValue(JavSource.JAVDB), uri)
            } finally { lastResponseNanos = System.nanoTime() }
            response.status == 200 && response.path.trimEnd('/') == uri.path &&
                !loginPanel.containsMatchIn(response.body.decodeToString())
        }
    }

    override suspend fun search(kind: MediaKind, title: String, year: Int?): List<Metadata> {
        if (kind != MediaKind.MOVIE) return emptyList()
        val code = javCode(title) ?: return emptyList()
        val selected = source
        if (selected == JavSource.JAVBUS) {
            return listOfNotNull(fetch(URI("https://www.javbus.com/$code"), selected) { parseJavBus(code, it) })
        }
        if (selected == JavSource.JAV_DATABASE) {
            val info = fetch(URI("https://www.javdatabase.com/movies/${code.lowercase()}/"), selected) {
                parseJavDatabase(code, it)
            }
            return listOfNotNull(info)
        }
        val query = URI("https", "javdb.com", "/search", "q=$code", null)
        val path = fetch(query, selected, "搜索 $code") { javDbResult(code, it) } ?: return emptyList()
        return listOfNotNull(fetch(URI("https://javdb.com$path"), selected, "读取 $code 详情") { parseJavDb(code, it) })
    }

    override suspend fun details(key: MetaId): Metadata =
        search(MediaKind.MOVIE, requireNotNull(key.javCode)).firstOrNull()
            ?: throw IOException("JAV 条目已不可用")

    override suspend fun season(key: MetaId, number: Int): List<Episode>? = null

    private suspend fun <T> fetch(uri: URI, source: JavSource, action: String = "", parse: (String) -> T?): T? = requests.withLock {
        val site = source.label
        pauseMessage(source)?.let { throw CatalogFailure(it) }
        val interval = if (source == JavSource.JAV_DATABASE) 3_000L else 2_000L
        lastResponseNanos?.let { previous ->
            val elapsed = (System.nanoTime() - previous) / 1_000_000
            delay((interval - elapsed).coerceAtLeast(0))
        }
        withContext(Dispatchers.IO) {
            val active = connection
            val browser = javBusPage.takeIf { source == JavSource.JAVBUS }
            suspend fun browserResult(): T? = try {
                browser?.invoke(uri.path.removePrefix("/"))?.let(parse)
            } finally { lastResponseNanos = System.nanoTime() }
            if (browser != null && javBusUsesBrowser) return@withContext browserResult()
            val login = active.sessions[source]?.takeIf { uri.host.equals(source.sessionHost(), ignoreCase = true) && uri.scheme == "https" }
            suspend fun request(): WebResponse = try {
                if (active.mode == ProxyMode.SYSTEM && System.getProperty("os.name").startsWith("Windows")) {
                    requestThroughWindows(uri, site, session = login)
                } else requestThroughJava(if (login == null) active.client else active.authenticated.getValue(source), uri)
            } finally { lastResponseNanos = System.nanoTime() }
            val response = if (source == JavSource.JAVBUS) request() else try {
                retryJavRequest {
                    val received = request()
                    if (received.status == 429) {
                        val wait = Duration.between(Instant.now(), javRetryDeadline(received.retryAfter)).toMillis()
                        throw JavTemporaryFailure("$site 请求受限（HTTP 429）", wait)
                    }
                    if (received.status == 408 || received.status in 500..599) {
                        throw JavTemporaryFailure("$site 请求失败（HTTP ${received.status}）")
                    }
                    received
                }
            } catch (error: IOException) {
                if (error is JavTemporaryFailure && error.waitMillis > 5_000) {
                    retryAt[source] = Instant.now().plusMillis(error.waitMillis)
                }
                val message = (error as? JavTemporaryFailure)?.message ?: "$site 网络请求失败"
                throw CatalogFailure("$message，已重试 3 次，停止本轮 JAV 刮削")
            }
            if (source == JavSource.JAVBUS && response.path.trimEnd('/').endsWith("/doc/driver-verify")) {
                if (browser != null) {
                    javBusUsesBrowser = true
                    return@withContext browserResult()
                }
                retryAt[source] = Instant.now().plusSeconds(30)
                throw CatalogFailure("JavBus 要求年龄验证，请在设置中完成 JavBus 验证")
            }
            when (response.status) {
                200 -> try {
                    val html = response.body.decodeToString()
                    if (source == JavSource.JAVDB) parseJavDbPage(response.path, html, action, parse) else parse(html)
                }
                catch (error: JavDbLoginRequired) {
                    retryAt[source] = Instant.now().plusSeconds(30)
                    val hint = if (login == null) "可在设置中添加已登录的 JavDB 会话" else "请检查并更新设置中的 JavDB 会话"
                    throw CatalogFailure("${error.message}。已暂停本轮，$hint")
                }
                catch (error: CatalogFailure) {
                    retryAt[source] = Instant.now().plusSeconds(30)
                    throw CatalogFailure("${error.reason}。已暂停本轮，30 秒后可重试")
                }
                404 -> null
                403 -> {
                    retryAt[source] = Instant.now().plusSeconds(30)
                    val challenge = response.challenge == "challenge" ||
                        response.body.decodeToString().contains("<title>Attention Required!", ignoreCase = true)
                    throw CatalogFailure(if (challenge) "$site 要求浏览器验证（HTTP 403），已暂停本轮 JAV 刮削"
                        else "$site 拒绝访问（HTTP 403），请检查代理或切换数据源")
                }
                429 -> {
                    retryAt[source] = javRetryDeadline(response.retryAfter)
                    throw CatalogFailure("$site 请求受限，已暂停本轮 JAV 刮削")
                }
                else -> throw CatalogFailure("$site 请求失败（HTTP ${response.status}）")
            }
        }
    }

    private suspend fun requestThroughJava(client: java.net.http.HttpClient, uri: URI): WebResponse {
        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(13))
            .header("Accept-Language", "zh-TW,zh;q=0.9").build()
        val response = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).await()
        return response.body().use { input ->
            val status = response.statusCode()
            val limit = if (status == 200) maxJavPage + 1 else if (status == 403) 4096 else 0
            val body = runInterruptible { input.readNBytes(limit) }
            if (body.size > maxJavPage) throw IOException("JavDB 页面过大")
            val headers = response.headers()
            WebResponse(status, headers.firstValue("Retry-After").orElse(""),
                headers.firstValue("cf-mitigated").orElse(""), response.uri().path, body)
        }
    }
}

private const val maxJavPage = 2_000_000
internal class JavTemporaryFailure(message: String, val waitMillis: Long = 5_000) : IOException(message)

internal suspend fun <T> retryJavRequest(request: suspend () -> T): T {
    repeat(3) {
        try { return request() }
        catch (error: IOException) { delay(maxOf(5_000, (error as? JavTemporaryFailure)?.waitMillis ?: 0L)) }
    }
    return request()
}

private fun javRetryDeadline(header: String): Instant {
    val now = Instant.now()
    return header.toLongOrNull()?.coerceIn(1, 86_400)?.let(now::plusSeconds)
        ?: runCatching { ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }
            .getOrDefault(now.plusSeconds(30))
}
private data class WebResponse(val status: Int, val retryAfter: String, val challenge: String, val path: String, val body: ByteArray)

private fun JavSource.sessionHost(): String? = when (this) {
    JavSource.JAVDB -> "javdb.com"
    JavSource.JAVBUS -> "www.javbus.com"
    else -> null
}

fun validateJavDbSession(value: String): String = value.trim().also {
    if (!it.matches(Regex("""[\x21\x23-\x2B\x2D-\x3A\x3C-\x5B\x5D-\x7E]{1,4096}""")) ||
        it.startsWith("_jdb_session=") || it.startsWith("PHPSESSID=")) throw CatalogFailure("网站返回的会话无效")
}

fun validateJavSession(value: String, site: JavSource): String {
    if (site != JavSource.JAVBUS) return validateJavDbSession(value)
    val session = value.trim()
    // Older versions stored only the session ID.
    if ('=' !in session) return "PHPSESSID=${validateJavDbSession(session)}"
    val cookies = session.split("; ").associate { pair ->
        val name = pair.substringBefore('=')
        if (name !in setOf("age", "PHPSESSID", "dv") || '=' !in pair) throw CatalogFailure("JavBus 返回的会话无效")
        name to validateJavDbSession(pair.substringAfter('='))
    }
    return cookies.entries.joinToString("; ") { (name, token) -> "$name=$token" }
}

internal class JavDbCookies(private val session: String, private val site: JavSource = JavSource.JAVDB) : CookieHandler() {
    override fun get(uri: URI, requestHeaders: Map<String, List<String>>): Map<String, List<String>> =
        if (site.sessionHost() != null && uri.scheme == "https" && uri.host.equals(site.sessionHost(), ignoreCase = true) &&
            uri.port in listOf(-1, 443)) {
            val header = if (site == JavSource.JAVBUS) validateJavSession(session, site) else "_jdb_session=$session"
            mapOf("Cookie" to listOf(header))
        } else emptyMap()

    override fun put(uri: URI, responseHeaders: Map<String, List<String>>) = Unit
}

private val windowsRequest = Base64.getEncoder().encodeToString($$"""
    [Console]::OutputEncoding = [Text.Encoding]::UTF8
    $ProgressPreference = 'SilentlyContinue'
    try {
        $options = @{}
        if (([uri]$env:PIKEX_JAVDB_URI).Host -in @('www.javbus.com', 'javbus.com')) {
            $options.Headers = @{ Referer = 'https://www.javbus.com/' }
        }
        $session = [Console]::ReadLine()
        if ($session) {
            $web = New-Object Microsoft.PowerShell.Commands.WebRequestSession
            $hostName = ([uri]$env:PIKEX_JAVDB_URI).Host
            if ($hostName -notin @('javdb.com','www.javbus.com')) { exit 1 }
            $pairs = if ($hostName -eq 'www.javbus.com') { $session -split '; ' } else { "_jdb_session=$session" }
            foreach ($pair in $pairs) {
                $parts = $pair -split '=', 2
                $cookie = [Net.Cookie]::new($parts[0], $parts[1], '/')
                $cookie.Secure = $true
                $web.Cookies.Add([uri]("https://$hostName/"), $cookie)
            }
            $options.WebSession = $web
        }
        $r = Invoke-WebRequest -UseBasicParsing -Uri $env:PIKEX_JAVDB_URI -TimeoutSec 13 -MaximumRedirection 3 -ErrorAction Stop @options
        if ($r.RawContentLength -gt [int]$env:PIKEX_WEB_MAX_BYTES) { exit 2 }
        $headers = $r.Headers
        $status = [int]$r.StatusCode
        $path = $r.BaseResponse.ResponseUri.AbsolutePath
        $body = $r.RawContentStream.ToArray()
    } catch {
        $response = $_.Exception.Response
        if ($null -eq $response) { exit 1 }
        $headers = $response.Headers
        $status = [int]$response.StatusCode
        $path = $response.ResponseUri.AbsolutePath
    }
    [Console]::WriteLine($status)
    [Console]::WriteLine([string]$headers['Retry-After'])
    [Console]::WriteLine([string]$headers['cf-mitigated'])
    [Console]::WriteLine([string]$path)
    if ($null -ne $body) {
        [Console]::Out.Flush()
        [Console]::OpenStandardOutput().Write($body, 0, $body.Length)
    }
""".trimIndent().toByteArray(Charsets.UTF_16LE))

private suspend fun requestThroughWindows(uri: URI, site: String, limit: Int = maxJavPage, session: String? = null): WebResponse {
    val windows = System.getenv("SystemRoot") ?: "C:\\Windows"
    val executable = Path.of(windows, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
    val process = ProcessBuilder(executable.toString(), "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
        "-EncodedCommand", windowsRequest).redirectError(ProcessBuilder.Redirect.DISCARD).apply {
        environment()["PIKEX_JAVDB_URI"] = uri.toASCIIString()
        environment()["PIKEX_WEB_MAX_BYTES"] = limit.toString()
    }.start()
    try {
        process.outputStream.use { input -> if (session != null) input.write("$session\n".encodeToByteArray()) }
        val output = CompletableFuture.supplyAsync { process.inputStream.use { it.readNBytes(limit + 1025) } }
        return withTimeoutOrNull(18_000L) {
            val bytes = output.await()
            if (bytes.size > limit + 1024) throw IOException("$site 响应过大")
            val exit = process.onExit().await().exitValue()
            if (exit == 2) throw IOException("$site 响应过大")
            if (exit != 0) throw JavTemporaryFailure("Windows 系统网络无法连接 $site，请检查系统代理")
            var offset = 0
            repeat(4) {
                while (offset < bytes.size && bytes[offset] != 10.toByte()) offset++
                if (offset == bytes.size) throw IOException("Windows 网络响应不完整")
                offset++
            }
            val (status, retryAfter, challenge, path) = bytes.decodeToString(endIndex = offset).split('\n', limit = 5)
            if (bytes.size - offset > limit) throw IOException("$site 响应过大")
            WebResponse(status.trim().toIntOrNull() ?: throw IOException("Windows 网络状态无效"),
                retryAfter.trim(), challenge.trim(), path.trim(), bytes.copyOfRange(offset, bytes.size))
        } ?: throw JavTemporaryFailure("Windows 系统网络连接 $site 超时，请检查系统代理")
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

internal suspend fun windowsJavArtwork(uri: URI, limit: Int): ByteArray? =
    try { requestThroughWindows(uri, "JAV 封面", limit).takeIf { it.status == 200 }?.body }
    catch (_: IOException) { null }
    catch (_: CatalogFailure) { null }

private val htmlOptions = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
private val loginPanel = Regex("""<nav\b[^>]*\bclass=["'][^"']*\bauth-page\b[^"']*["']""", htmlOptions)
internal class JavDbLoginRequired(action: String) : RuntimeException("JavDB 在${action}时要求访客登录")

internal fun <T> parseJavDbPage(path: String, html: String, action: String, parse: (String) -> T?): T? {
    if (path.trimEnd('/').equals("/login", ignoreCase = true)) throw JavDbLoginRequired(action)
    return try {
        parse(html)
    } catch (error: CatalogFailure) {
        if (loginPanel.containsMatchIn(html) &&
            (html.contains("此內容需要登入才能查看或操作") || html.contains("此内容需要登录才能查看或操作"))) {
            throw JavDbLoginRequired(action)
        }
        throw error
    }
}

private val link = Regex("""<a\b[^>]*\bhref=["']([^"']+)["'][^>]*>(.*?)</a>""", htmlOptions)
private val cover = Regex("""<img\b[^>]*\bclass=["'][^"']*\bvideo-cover\b[^"']*["'][^>]*\bsrc=["']([^"']+)["']""", htmlOptions)
private val resultPath = Regex("""/v/[a-zA-Z0-9]+""")
private val resultCode = Regex("""<div\b[^>]*\bclass=["'][^"']*\bvideo-title\b[^"']*["'][^>]*>\s*<strong\b[^>]*>(.*?)</strong>""", htmlOptions)
private val originalTitle = Regex("""<span\b[^>]*\bclass=["']origin-title["'][^>]*>(.*?)</span>""", htmlOptions)

internal fun javDbResult(code: String, html: String): String? {
    for (entry in link.findAll(html)) {
        val path = entry.groupValues[1].removePrefix("https://javdb.com").substringBefore('?')
        val label = resultCode.find(entry.groupValues[2])?.groupValues?.get(1).orEmpty().plain()
        if (resultPath.matches(path) && javCode(label) == code) return path
    }
    if (Regex("""class=["'][^"']*\bmovie-list\b""", htmlOptions).containsMatchIn(html) ||
        listOf("沒有找到", "没有找到", "沒有相關影片", "没有相关影片", "No results").any { html.contains(it, ignoreCase = true) }) return null
    throw CatalogFailure("JavDB 返回了非搜索页面，请检查站点访问状态或切换数据源")
}

internal fun parseJavDb(code: String, html: String): Metadata {
    if (javCode(field(html, "番號").plain().replace(" ", "")) != code) {
        throw CatalogFailure("JavDB 未返回匹配的影片详情")
    }
    val artwork = cover.find(html)?.groupValues?.get(1)?.replace("&amp;", "&")?.let { url ->
        javImageUri(url)?.let { "jav-image:$it" }
    }
    val cast = tags(field(html, "演員")).map { MediaCredit(it, "演员") }
    val director = field(html, "導演").plain()
    return Metadata(
        key = MetaId(MediaKind.MOVIE, 0, code), title = code,
        original = originalTitle.find(html)?.groupValues?.get(1).orEmpty().plain().ifBlank { code },
        year = field(html, "日期").plain().take(4).toIntOrNull(),
        overview = field(html, "簡介").plain(), poster = artwork, backdrop = artwork,
        collection = collection(field(html, "系列")), collectionChecked = true,
        genres = tags(field(html, "類別")), credits = cast + listOfNotNull(director.takeIf(String::isNotBlank)?.let { MediaCredit(it, "导演") }),
        runtimeMinutes = field(html, "時長").plain().takeWhile(Char::isDigit).toIntOrNull(), castChecked = true,
    )
}

internal fun parseJavDatabase(code: String, html: String): Metadata {
    fun info(label: String) = Regex("""<p\b[^>]*>\s*<b>\s*${Regex.escape(label)}:\s*</b>(.*?)</p>""", htmlOptions)
        .find(html)?.groupValues?.get(1).orEmpty()
    if (javCode(info("DVD ID").plain()) != code) throw CatalogFailure("JAVDatabase 未返回匹配的影片详情")
    val image = Regex("""<meta\b[^>]*\bproperty=["']og:image["'][^>]*\bcontent=["']([^"']+)["']""", htmlOptions)
        .find(html)?.groupValues?.get(1)?.let(::javImageUri)?.let { "jav-image:$it" }
    val director = info("Director").plain()
    val series = link.find(info("JAV Series"))?.let { entry ->
        val name = entry.groupValues[2].plain()
        val path = entry.groupValues[1].trimEnd('/')
        if (name.isBlank() || path.isBlank()) null else MovieCollection(0, name, null, null, "javdatabase:$path")
    }
    return Metadata(MetaId(MediaKind.MOVIE, 0, code), code, info("Title").plain().ifBlank { code },
        info("Release Date").plain().take(4).toIntOrNull(), info("Description").plain(), image, image,
        collection = series, collectionChecked = true, genres = tags(info("Genre(s)")),
        credits = tags(info("Idol(s)/Actress(es)")).map { MediaCredit(it, "演员") } +
            listOfNotNull(director.takeIf(String::isNotBlank)?.let { MediaCredit(it, "导演") }),
        runtimeMinutes = info("Runtime").plain().takeWhile(Char::isDigit).toIntOrNull(), castChecked = true)
}

internal fun javImageUri(value: String): URI? = runCatching { URI.create(value) }.getOrNull()?.takeIf {
    it.scheme == "https" && it.userInfo == null && it.port == -1 &&
        (it.host in setOf("pics.dmm.co.jp", "www.javdatabase.com", "javdatabase.com", "img.javdatabase.com",
            "www.javbus.com", "javbus.com") ||
            it.host?.endsWith(".jdbstatic.com") == true)
}

internal fun parseJavBus(code: String, html: String): Metadata {
    val details = Regex("""<div\b[^>]*\bclass=["'][^"']*\binfo\b[^"']*["'][^>]*>(.*?)</div>""", htmlOptions)
        .find(html)?.groupValues?.get(1).orEmpty()
    fun info(label: String) = Regex("""<span\b[^>]*\bclass=["'][^"']*\bheader\b[^"']*["'][^>]*>\s*${Regex.escape(label)}\s*[:：]\s*</span>(.*?)</p>""", htmlOptions)
        .find(details)?.groupValues?.get(1).orEmpty()
    val number = sequenceOf("識別碼", "识别码", "品番", "ID")
        .firstNotNullOfOrNull { label -> javCode(info(label).plain()) }
    if (number != code) throw CatalogFailure("JavBus 未返回匹配的影片详情")
    val origin = URI("https://www.javbus.com/")
    val title = Regex("""<h3\b[^>]*>(.*?)</h3>""", htmlOptions).find(html)?.groupValues?.get(1).orEmpty().plain()
    val image = link.findAll(html).firstOrNull { entry ->
        Regex("""\bclass=["'][^"']*\bbigImage\b""", htmlOptions).containsMatchIn(entry.value.substringBefore('>'))
    }?.groupValues?.get(1)?.let { source ->
        runCatching { origin.resolve(source.replace("&amp;", "&")) }.getOrNull()
            ?.let { javImageUri(it.toString()) }?.let { "jav-image:$it" }
    }
    fun links(section: String) = link.findAll(details).mapNotNull { entry ->
        val uri = runCatching { origin.resolve(entry.groupValues[1]) }.getOrNull() ?: return@mapNotNull null
        val path = uri.path?.removePrefix("/uncensored") ?: return@mapNotNull null
        val name = entry.groupValues[2].plain()
        (path to name).takeIf {
            uri.host in setOf("javbus.com", "www.javbus.com") && path.startsWith("/$section/") && name.isNotBlank()
        }
    }.distinct().toList()
    val series = link.find(info("系列"))?.let { entry ->
        val path = runCatching { origin.resolve(entry.groupValues[1]).path }.getOrNull().orEmpty()
        val name = entry.groupValues[2].plain()
        if (path.isBlank() || name.isBlank()) null else MovieCollection(0, name, null, null, "javbus:$path")
    }
    return Metadata(MetaId(MediaKind.MOVIE, 0, code), code, title.removePrefix(code).trim().ifBlank { code },
        info("發行日期").plain().take(4).toIntOrNull(), info("簡介").plain(), image, image,
        collection = series, collectionChecked = true, genres = links("genre").map { it.second }.distinct(),
        credits = links("star").map { MediaCredit(it.second, "演员") }.distinct() +
            listOfNotNull(info("導演").plain().takeIf(String::isNotBlank)?.let { MediaCredit(it, "导演") }),
        runtimeMinutes = info("長度").plain().takeWhile(Char::isDigit).toIntOrNull(), castChecked = true)
}

private fun field(html: String, label: String): String =
    Regex("""<strong>\s*${Regex.escape(label)}:\s*</strong>\s*(?:&nbsp;\s*)*<span\s+class="value">(.*?)</span>""", htmlOptions)
        .find(html)?.groupValues?.get(1).orEmpty()

private fun tags(html: String): List<String> =
    link.findAll(html).map { it.groupValues[2].plain() }.filter(String::isNotBlank).distinct().toList()

private fun collection(html: String): MovieCollection? {
    val entry = link.find(html) ?: return null
    val title = entry.groupValues[2].plain()
    val id = Regex("""/series/([a-zA-Z0-9]+)""").matchEntire(entry.groupValues[1])?.groupValues?.get(1)
    if (title.isBlank() || id == null) return null
    return MovieCollection(0, title, null, null, "javdb:$id")
}

private fun String.plain(): String {
    if (isBlank()) return ""
    val text = StringBuilder()
    ParserDelegator().parse(StringReader(this), object : HTMLEditorKit.ParserCallback() {
        override fun handleText(data: CharArray, position: Int) { text.append(data).append(' ') }
    }, true)
    return text.toString().trim()
}
