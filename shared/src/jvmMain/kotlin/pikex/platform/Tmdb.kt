package pikex.platform

import java.io.IOException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.imageio.ImageIO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import pikex.library.CatalogFailure
import pikex.library.Episode
import pikex.library.SeasonMetadata
import pikex.library.SeasonDetails
import pikex.library.MediaKind
import pikex.library.MediaCredit
import pikex.library.MetaId
import pikex.library.Metadata
import pikex.library.MetadataProvider
import pikex.library.MovieCollection

class Tmdb internal constructor(private val cache: Path, proxyMode: ProxyMode, private val imageBase: URI) : MetadataProvider {
    constructor(cache: Path, proxyMode: ProxyMode = ProxyMode.NONE) : this(cache, proxyMode, URI("https://image.tmdb.org/t/p/"))

    private class Connection(val token: String, val proxy: ProxyMode) {
        val client by lazy { tmdbHttpClient(proxy) }
    }
    @Volatile private var connection = Connection("", proxyMode)
    private val posters = Semaphore(4)
    private val requests = Semaphore(1)
    private var notBefore = 0L
    private val cacheAccess = Any()
    private var cacheGeneration = 0L
    private val customPosters = cache.resolveSibling("manual-posters")
    private val revisions = MutableStateFlow(0)
    val posterRevision = revisions.asStateFlow()
    @Volatile private var backdropSize = "w780"

    fun configureBackdropQuality(highResolution: Boolean) {
        val size = if (highResolution) "w1280" else "w780"
        if (backdropSize != size) {
            backdropSize = size
            revisions.update { it + 1 }
        }
    }

    fun clearImageCache(images: Set<String>? = null) = synchronized(cacheAccess) {
        cacheGeneration++
        if (images == null) {
            for (folder in listOf(cache, customPosters)) if (Files.isDirectory(folder)) Files.list(folder).use { entries ->
                entries.filter { Files.isRegularFile(it) }.forEach { Files.deleteIfExists(it) }
            }
        } else for (image in images) {
            if (image.matches(Regex("local:[a-f0-9]{64}"))) {
                Files.deleteIfExists(customPosters.resolve(image.removePrefix("local:")))
            } else {
                posterDownloads(image, wide = false, portrait = false)
                    .plus(posterDownloads(image, wide = true, portrait = false, wideSize = "w780"))
                    .plus(posterDownloads(image, wide = true, portrait = false, wideSize = "w1280"))
                    .plus(posterDownloads(image, wide = false, portrait = true))
                    .forEach { (path, _) -> Files.deleteIfExists(path) }
            }
        }
    }

    fun configure(token: String, proxy: ProxyMode) {
        connection = Connection(token, proxy)
        revisions.update { it + 1 }
    }

    fun configureProxy(proxy: ProxyMode) = configure(connection.token, proxy)

    override suspend fun search(kind: MediaKind, title: String, year: Int?): List<Metadata> {
        val yearParam = if (kind == MediaKind.MOVIE) "primary_release_year" else "first_air_date_year"
        val suffix = "/search/${kind.path}?query=${URLEncoder.encode(title, Charsets.UTF_8)}" +
            (year?.let { "&$yearParam=$it" } ?: "")
        val config = connection
        val localized = request(config, suffix, "zh-CN")?.array("results").orEmpty()
        val results = localized.mapNotNull { it.metadata(kind) }
        return results.ifEmpty {
            request(config, suffix, "en-US")?.array("results").orEmpty().mapNotNull { it.metadata(kind) }
        }
    }

    override suspend fun details(key: MetaId): Metadata {
        val config = connection
        val credits = if (key.kind == MediaKind.TV) "aggregate_credits" else "credits"
        val path = "/${key.kind.path}/${key.id}?append_to_response=$credits"
        val primary = request(config, path, "zh-CN")?.metadata(key.kind, key)
            ?: throw CatalogFailure("TMDB 条目不存在")
        if (primary.overview.isNotBlank() && primary.poster != null && primary.title.isNotBlank() &&
            primary.genres.isNotEmpty() && primary.castChecked && primary.credits.all { it.portrait != null } &&
            (key.kind != MediaKind.MOVIE || primary.runtimeMinutes != null)) return primary
        val other = request(config, path, "en-US")?.metadata(key.kind, key) ?: primary
        return primary.copy(
            title = primary.title.ifBlank { other.title },
            overview = primary.overview.ifBlank { other.overview },
            poster = primary.poster ?: other.poster,
            backdrop = primary.backdrop ?: other.backdrop,
            collection = primary.collection ?: other.collection,
            genres = primary.genres.ifEmpty { other.genres },
            credits = fillPortraits(primary.credits, other.credits),
            runtimeMinutes = primary.runtimeMinutes ?: other.runtimeMinutes,
            castChecked = primary.castChecked || other.castChecked,
        )
    }

    suspend fun cast(key: MetaId): List<MediaCredit>? {
        val config = connection
        val endpoint = if (key.kind == MediaKind.TV) "aggregate_credits" else "credits"
        val path = "/${key.kind.path}/${key.id}/$endpoint"
        val cast = request(config, path, "zh-CN")?.cast()
        if (!cast.isNullOrEmpty() && cast.all { it.portrait != null }) return cast
        val fallback = request(config, path, "en-US")?.cast()
        if (cast == null && fallback == null) return null
        return fillPortraits(cast.orEmpty(), fallback.orEmpty())
    }

    override suspend fun season(key: MetaId, number: Int): List<Episode>? = seasonDetails(key, number)?.episodes

    override suspend fun seasonDetails(key: MetaId, number: Int): SeasonDetails? {
        val config = connection
        val path = "/tv/${key.id}/season/$number"
        val primary = request(config, path, "zh-CN")
        val episodes = primary?.episodes(number).orEmpty().associateBy(Episode::number)
        val poster = primary?.text("poster_path")?.ifBlank { null }
        val incomplete = episodes.isEmpty() || episodes.values.any { it.title.isBlank() }
        val other = if (incomplete || poster == null) request(config, path, "en-US") else null
        if (primary == null && other == null) return null
        val fallback = other?.episodes(number).orEmpty().associateBy(Episode::number)
        val localized = (episodes.keys + fallback.keys).sorted().map { id ->
            val translated = episodes[id] ?: return@map fallback.getValue(id)
            val original = fallback[id] ?: return@map translated
            translated.copy(title = translated.title.ifBlank { original.title }, still = translated.still ?: original.still,
                runtimeMinutes = translated.runtimeMinutes ?: original.runtimeMinutes)
        }
        return SeasonDetails(localized, poster ?: other?.text("poster_path")?.ifBlank { null } ?: seasonImage(config, path))
    }

    private suspend fun seasonImage(config: Connection, path: String): String? =
        request(config, "$path/images?include_image_language=zh,en,ja,null", "zh-CN")
            ?.array("posters")?.mapNotNull { it.text("file_path").ifBlank { null } }?.firstOrNull()

    suspend fun connectivity(): Pair<Boolean, Boolean> {
        val config = connection
        val api = try { request(config, "/configuration", "zh-CN") != null } catch (_: CatalogFailure) { false }
        catch (_: IOException) { false }
        val images = try {
            val request = HttpRequest.newBuilder(URI("https://image.tmdb.org/t/p/w185/")).timeout(Duration.ofSeconds(8))
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build()
            config.client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode() in 200..499
        } catch (_: IOException) { false }
        return api to images
    }

    suspend fun refreshPoster(key: MetaId, season: Int?): String {
        val config = connection
        val route = "/${key.kind.path}/${key.id}" + if (season == null) "" else "/season/$season"
        suspend fun path(language: String) = request(config, route, language)?.text("poster_path")?.takeIf { it.isNotBlank() }
        val value = path("zh-CN") ?: path("en-US") ?: season?.let { seasonImage(config, route) }
            ?: throw CatalogFailure("TMDB 暂无此海报")
        return refreshImage(value)
    }

    suspend fun refreshImage(value: String): String {
        if (poster(value, wide = false, refresh = true) == null) throw CatalogFailure("海报下载失败")
        revisions.update { it + 1 }
        return value
    }

    fun saveCustomPoster(bytes: ByteArray): String {
        require(bytes.size in 1..12_582_912)
        val name = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        Files.createDirectories(customPosters)
        val temporary = Files.createTempFile(customPosters, ".poster-", ".tmp")
        try {
            Files.write(temporary, bytes)
            Files.move(temporary, customPosters.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { Files.deleteIfExists(temporary) }
        return "local:$name"
    }

    suspend fun poster(value: String?, wide: Boolean, refresh: Boolean = false, portrait: Boolean = false): ByteArray? {
        if (value != null && value.matches(Regex("local:[a-f0-9]{64}"))) return withContext(Dispatchers.IO) {
            val image = customPosters.resolve(value.removePrefix("local:"))
            if (Files.isRegularFile(image)) Files.readAllBytes(image) else null
        }
        val jav = value?.takeIf { it.startsWith("jav-image:") }?.removePrefix("jav-image:")?.let(::javImageUri)
        val crop = jav != null && !wide && !portrait
        val downloads = posterDownloads(value, wide, portrait)
        if (downloads.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            posters.withPermit {
                val generation = synchronized(cacheAccess) { cacheGeneration }
                for ((path, _) in downloads) {
                    if (!refresh) readCachedImage(path)?.let { return@withPermit it }
                }
                val config = connection
                for ((path, uri) in downloads) {
                    val javBus = jav?.host in setOf("www.javbus.com", "javbus.com")
                    val bytes = if ((javBus || jav?.host?.endsWith(".jdbstatic.com") == true) && config.proxy == ProxyMode.SYSTEM &&
                        System.getProperty("os.name").startsWith("Windows")) {
                        windowsJavArtwork(uri, posterLimit)
                    } else {
                        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12))
                            .apply { if (javBus) header("Referer", "https://www.javbus.com/") }.build()
                        val response = try { config.client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).await() }
                        catch (_: IOException) { continue }
                        response.body().use { input ->
                            if (response.statusCode() == 429) return@withPermit null
                            if (response.statusCode() == 200) {
                                try { runInterruptible { input.readNBytes(posterLimit + 1) } }
                                catch (_: IOException) { null }
                            } else null
                        }
                    }
                    if (bytes != null && bytes.size <= posterLimit && validImage(bytes)) {
                        val image = if (crop) cropJavPoster(bytes) ?: continue else bytes
                        cacheImage(path, image, generation)
                        return@withPermit image
                    }
                }
                null
            }
        }
    }

    private fun posterDownloads(value: String?, wide: Boolean, portrait: Boolean, wideSize: String = backdropSize): List<Pair<Path, URI>> {
        val jav = value?.takeIf { it.startsWith("jav-image:") }?.removePrefix("jav-image:")?.let(::javImageUri)
        return if (jav != null) {
            val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jav.toString().encodeToByteArray()))
            listOf(cache.resolve("jav-${if (!wide && !portrait) "poster" else "wide"}-$hash") to jav)
        } else {
            val file = value?.trim()?.takeIf { imagePath.matches(it) } ?: return emptyList()
            val sizes = if (portrait) listOf("w185", "h632") else listOf(if (wide) wideSize else "w342")
            sizes.map { size -> cache.resolve("${size}_${file.drop(1)}") to imageBase.resolve("$size$file") }
        }
    }

    private fun readCachedImage(path: Path): ByteArray? = synchronized(cacheAccess) {
        if (!Files.isRegularFile(path)) return@synchronized null
        val bytes = if (Files.size(path) <= posterLimit) Files.readAllBytes(path) else null
        if (bytes == null || !validImage(bytes)) {
            Files.deleteIfExists(path)
            return@synchronized null
        }
        Files.setLastModifiedTime(path, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()))
        bytes
    }

    private fun cacheImage(path: Path, bytes: ByteArray, generation: Long) = synchronized(cacheAccess) {
        if (generation != cacheGeneration) return@synchronized
        Files.createDirectories(cache)
        val files = Files.list(cache).use { stream -> stream.filter(Files::isRegularFile).toList() }
        var used = files.sumOf { Files.size(it) }
        for (old in files.sortedBy { Files.getLastModifiedTime(it) }) {
            if (used + bytes.size <= cacheLimit) break
            used -= Files.size(old)
            Files.deleteIfExists(old)
        }
        Files.write(path, bytes)
    }

    private suspend fun request(config: Connection, route: String, language: String): JsonObject? = requests.withPermit {
        if (config.token.isBlank()) throw CatalogFailure("请在设置中保存 TMDB API 读取令牌")
        val request = HttpRequest.newBuilder(URI("https://api.themoviedb.org/3$route" +
            (if ('?' in route) "&" else "?") + "language=$language"))
            .header("Authorization", "Bearer ${config.token}")
            .timeout(Duration.ofSeconds(12)).build()
        repeat(2) { attempt ->
            val wait = (notBefore - System.currentTimeMillis()).coerceAtLeast(0)
            if (wait > 60_000) throw CatalogFailure("TMDB 请求频率受限，请稍后重试")
            delay(wait)
            val response = config.client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
            when (response.statusCode()) {
                200 -> return@withPermit Json.parseToJsonElement(response.body()).jsonObject
                401, 403 -> throw CatalogFailure("TMDB 拒绝访问，请检查 API 读取令牌")
                404 -> return@withPermit null
                429 -> {
                    val header = response.headers().firstValue("Retry-After").orElse("")
                    val seconds = header.toLongOrNull()?.coerceIn(1, 86_400)
                    val date = runCatching { ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
                    notBefore = date ?: System.currentTimeMillis() + (seconds ?: 10L) * 1000
                    if (attempt == 1) throw CatalogFailure("TMDB 请求频率受限，请稍后重试")
                }
                else -> throw CatalogFailure("TMDB 请求失败（HTTP ${response.statusCode()}）")
            }
        }
        error("TMDB retry loop ended")
    }

    private companion object {
        const val posterLimit = 4 * 1024 * 1024
        const val cacheLimit = 128L * 1024 * 1024
        val imagePath = Regex("""/[A-Za-z0-9_-]+\.(?:jpe?g|png|webp)""", RegexOption.IGNORE_CASE)
    }
}

internal fun cropJavPoster(bytes: ByteArray): ByteArray? {
    return try { ImageIO.createImageInputStream(ByteArrayInputStream(bytes))?.use { input ->
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
        try {
            reader.input = input
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            val unit = minOf(width / 2, height / 3)
            if (unit < 1 || width > 4096 || height > 4096) return null
            val widthOut = unit * 2
            val heightOut = unit * 3
            val region = java.awt.Rectangle(width - widthOut, (height - heightOut) / 2, widthOut, heightOut)
            val image = reader.read(0, reader.defaultReadParam.apply { sourceRegion = region })
            ByteArrayOutputStream().use { out ->
                if (ImageIO.write(image, "png", out)) out.toByteArray() else null
            }
        } finally { reader.dispose() }
    } } catch (_: IOException) { null }
}

internal fun validImage(bytes: ByteArray): Boolean {
    if (bytes.size < 12) return false
    val end = bytes.indexOfLast { it != 10.toByte() && it != 13.toByte() && it != 32.toByte() }
    return ((bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && end > 2 &&
        bytes[end - 1] == 0xff.toByte() && bytes[end] == 0xd9.toByte()) ||
        bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 26, 10)) ||
        (bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP"))
}

private fun JsonObject.text(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.array(key: String): List<JsonObject> = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

internal fun JsonObject.metadata(kind: MediaKind, expected: MetaId? = null): Metadata? {
    val id = text("id").toIntOrNull() ?: return null
    val key = MetaId(kind, id)
    if (expected != null && key != expected) return null
    val movie = kind == MediaKind.MOVIE
    val original = text(if (movie) "original_title" else "original_name")
    val cast = ((get("aggregate_credits") ?: get("credits")) as? JsonObject)?.cast()
    return Metadata(key, text(if (movie) "title" else "name").ifBlank { original }, original,
        text(if (movie) "release_date" else "first_air_date").take(4).toIntOrNull(), text("overview"),
        text("poster_path").ifBlank { null }, text("backdrop_path").ifBlank { null },
        array("seasons").mapNotNull { season -> season.text("season_number").toIntOrNull()?.let {
            SeasonMetadata(it, season.text("name"), season.text("episode_count").toIntOrNull(), season.text("poster_path").ifBlank { null })
        } },
        collection = (get("belongs_to_collection") as? JsonObject)?.let { collection ->
            collection.text("id").toIntOrNull()?.takeIf { it > 0 }?.let {
                MovieCollection(it, collection.text("name"), collection.text("poster_path").ifBlank { null },
                    collection.text("backdrop_path").ifBlank { null })
            }
        },
        collectionChecked = movie && expected != null,
        genres = array("genres").mapNotNull { it.text("name").takeIf(String::isNotBlank) },
        credits = cast.orEmpty(),
        runtimeMinutes = text("runtime").toIntOrNull()?.takeIf { movie && it > 0 },
        castChecked = cast != null)
}

private fun JsonObject.cast(): List<MediaCredit>? {
    val cast = get("cast") as? JsonArray ?: return null
    return cast.filterIsInstance<JsonObject>()
        .sortedBy { it.text("order").toIntOrNull() ?: Int.MAX_VALUE }
        .mapNotNull {
            val name = it.text("name").ifBlank { it.text("original_name") }.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val role = it.text("character").ifBlank {
                it.array("roles").map { role -> role.text("character") }.filter(String::isNotBlank).distinct().joinToString(" / ")
            }
            MediaCredit(name, role.ifBlank { "演员" }, it.text("profile_path").trim().ifBlank { null },
                it.text("id").toIntOrNull()?.takeIf { id -> id > 0 })
        }.distinctBy { it.personId?.toString() ?: it.name }.take(10)
}

internal fun fillPortraits(primary: List<MediaCredit>, fallback: List<MediaCredit>): List<MediaCredit> =
    primary.ifEmpty { fallback }.map { credit ->
        if (credit.portrait != null) credit else credit.copy(portrait = fallback.firstOrNull {
            if (credit.personId != null) it.personId == credit.personId else it.name == credit.name
        }?.portrait)
    }

private val genericEpisodeTitle = Regex("""(?i)^(?:episode\s*(\d+)|第\s*(\d+)\s*[集话話])$""")

internal fun JsonObject.episodes(season: Int) = array("episodes").mapNotNull {
    val number = it.text("episode_number").toIntOrNull() ?: return@mapNotNull null
    val title = it.text("name").trim()
    val genericNumber = genericEpisodeTitle.matchEntire(title)?.groupValues?.drop(1)
        ?.firstOrNull(String::isNotEmpty)?.toIntOrNull()
    Episode(number, title.takeUnless { genericNumber == number }.orEmpty(),
        season = it.text("season_number").toIntOrNull() ?: season, still = it.text("still_path").ifBlank { null },
        runtimeMinutes = it.text("runtime").toIntOrNull()?.takeIf { minutes -> minutes > 0 })
}
