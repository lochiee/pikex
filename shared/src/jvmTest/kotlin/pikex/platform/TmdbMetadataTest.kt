package pikex.platform

import com.sun.net.httpserver.HttpServer
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import pikex.library.MediaCredit
import pikex.library.MediaKind
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TmdbMetadataTest {
    @Test
    fun detailsAndEpisodesReadGenresCreditsAndDuration() {
        val details = Json.parseToJsonElement("""
            {"id": 17, "title": "片名", "runtime": 118, "genres": [{"name": "科幻"}],
             "credits": {"cast": [{"name": "演员甲", "character": "角色", "profile_path": "/portrait.jpg"}],
                         "crew": [{"name": "导演乙", "job": "Director"}]}}
        """.trimIndent()).jsonObject
        val movie = assertNotNull(details.metadata(MediaKind.MOVIE))
        assertEquals(listOf("科幻"), movie.genres)
        assertEquals(listOf(MediaCredit("演员甲", "角色", "/portrait.jpg")), movie.credits)
        assertEquals(118, movie.runtimeMinutes)
        assertNull(details.metadata(MediaKind.TV)?.runtimeMinutes)
        val show = Json.parseToJsonElement("""
            {"id":17,"name":"剧名","aggregate_credits":{"cast":[
              {"name":"演员甲","profile_path":"/portrait.jpg","roles":[{"character":"一号"},{"character":"二号"}]}]}}
        """.trimIndent()).jsonObject
        assertEquals(listOf(MediaCredit("演员甲", "一号 / 二号", "/portrait.jpg")), show.metadata(MediaKind.TV)?.credits)

        val season = Json.parseToJsonElement("""{"episodes":[{"episode_number":1,"runtime":46,"name":"正片","overview":"简介"}]}""").jsonObject
        val episode = season.episodes(2).single()
        assertEquals(46, episode.runtimeMinutes)
        assertEquals("", episode.overview)
    }

    @Test
    fun castUsesBillingOrderAndFillsPortraitsByPersonId() {
        val cast = (0..12).reversed().joinToString(",") { order ->
            """{"id":${order + 100},"name":"演员$order","order":$order,"character":"角色$order"}"""
        }
        val details = Json.parseToJsonElement("""{"id":17,"title":"电影","credits":{"cast":[$cast],"crew":[{"name":"导演"}]}}""").jsonObject
        val credits = assertNotNull(details.metadata(MediaKind.MOVIE)).credits
        assertEquals((0..9).map { "演员$it" }, credits.map(MediaCredit::name))
        val localized = fillPortraits(credits, listOf(MediaCredit("Actor", "Character", "/photo.jpg", 100)))
        assertEquals(credits.first().copy(portrait = "/photo.jpg"), localized.first())
    }

    @Test
    fun corruptPortraitIsReplacedUsingTheAlternateImageSize() = runBlocking {
        val image = ByteArrayOutputStream().use { out ->
            ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", out)
            out.toByteArray()
        }
        val requests = ConcurrentLinkedQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 4).apply {
            createContext("/") { exchange ->
                exchange.use {
                    val path = it.requestURI.path
                    requests.add(path)
                    val bytes = if (path.startsWith("/w185/")) "<html>proxy error</html>".encodeToByteArray() else image
                    it.sendResponseHeaders(200, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
            start()
        }
        val cache = Files.createTempDirectory("pikex-portrait")
        try {
            val corrupt = cache.resolve("w185_portrait.png")
            Files.writeString(corrupt, "<html>cached error</html>")
            val tmdb = Tmdb(cache, ProxyMode.NONE, URI("http://127.0.0.1:${server.address.port}/"))
            assertContentEquals(image, tmdb.poster("/portrait.png", wide = false, portrait = true))
            assertContentEquals(image, tmdb.poster("/portrait.png", wide = false, portrait = true))
            assertEquals(listOf("/w185/portrait.png", "/h632/portrait.png"), requests.toList())
            assertEquals(false, Files.exists(corrupt))
        } finally {
            server.stop(0)
        }
    }
}
