package pikex.platform

import java.net.URI
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import pikex.library.CatalogFailure
import pikex.library.javCode

class JavMetadataTest {
    @Test fun javBusCanConfirmAnAccessibleBrowserPageWithoutACookie() {
        val jav = Jav(ProxyMode.NONE, JavSource.JAVBUS)
        val movie = """<div class="info"><p><span class="header">識別碼:</span><span>SSIS-001</span></p></div>"""
        jav.verifyJavBusPage(movie)
        assertFailsWith<CatalogFailure> {
            jav.verifyJavBusPage("<html><title>Age Verification</title></html>")
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun transientJavRequestsWaitAndStopAfterThreeRetries() = runTest {
        val attempts = mutableListOf<Long>()
        assertFailsWith<JavTemporaryFailure> {
            retryJavRequest {
                attempts += currentTime
                throw JavTemporaryFailure("test", if (attempts.size == 1) 7_000 else 5_000)
            }
        }
        assertEquals(listOf(0L, 7_000L, 12_000L, 17_000L), attempts)
        var requests = 0
        assertEquals("ok", retryJavRequest {
            if (++requests == 1) throw JavTemporaryFailure("test")
            "ok"
        })
        assertEquals(2, requests)
    }

    @Test fun javBusUsesExactCodeAndReadsMovieFields() {
        val html = """
            <h3>SSIS-001 Example title</h3>
            <a class="bigImage" href="/pics/cover/fixture.jpg"><img src="/pics/cover/fixture.jpg"></a>
            <a href="/genre/sub">Navbar label</a>
            <div class="col-md-3 info">
              <p><span class="header">識別碼:</span><span>SSIS-001</span></p>
              <p><span class="header">發行日期:</span>2021-02-19</p>
              <p><span class="header">長度:</span>150分鐘</p>
              <p><span class="header">導演:</span><a href="/director/d">Director</a></p>
              <p><span class="header">系列:</span><a href="/series/s">Series</a></p>
              <p><a href="/genre/g">Genre</a><a href="/star/s">Cast</a></p>
            </div>
        """.trimIndent()
        val metadata = parseJavBus("SSIS-001", html)
        assertEquals("Example title", metadata.original)
        assertEquals("jav-image:https://www.javbus.com/pics/cover/fixture.jpg", metadata.poster)
        assertEquals(2021, metadata.year)
        assertEquals(150, metadata.runtimeMinutes)
        assertEquals("Series", metadata.collection?.title)
        assertEquals(listOf("Genre"), metadata.genres)
        assertEquals(listOf("Cast", "Director"), metadata.credits.map { it.name })
        assertEquals(metadata.key, parseJavBus("SSIS-001", html.replace("識別碼", "品番")).key)
        assertFailsWith<CatalogFailure> { parseJavBus("SSIS-999", html) }
    }

    @Test fun signedInSessionIsSentOnlyToTheJavDbHttpsOrigin() {
        val value = validateJavDbSession(" test%2Bvalue%3D ")
        val handler = JavDbCookies(value)
        assertEquals(listOf("_jdb_session=test%2Bvalue%3D"),
            handler.get(URI("https://javdb.com/search"), emptyMap())["Cookie"])
        for (url in listOf("http://javdb.com/login", "https://c0.jdbstatic.com/covers",
            "https://javdb.com.example.org/", "https://javdb.com:444/")) {
            assertTrue(handler.get(URI(url), emptyMap()).isEmpty())
        }
        for (input in listOf("_jdb_session=value", "value; other=1", "value\r\nother")) {
            assertFailsWith<CatalogFailure> { validateJavDbSession(input) }
        }
    }

    @Test fun javBusVerificationCookieDoesNotReachTheOtherSources() {
        val session = validateJavSession("PHPSESSID=fixture; age=website-issued-fixture", JavSource.JAVBUS)
        val handler = JavDbCookies(session, JavSource.JAVBUS)
        assertEquals(listOf(session), handler.get(URI("https://www.javbus.com/SSIS-001"), emptyMap())["Cookie"])
        assertEquals("PHPSESSID=legacy", validateJavSession("legacy", JavSource.JAVBUS))
        assertFailsWith<CatalogFailure> { validateJavSession("another=fixture", JavSource.JAVBUS) }
        for (url in listOf("http://www.javbus.com/", "https://javdb.com/", "https://www.javbus.com.example.org/")) {
            assertTrue(handler.get(URI(url), emptyMap()).isEmpty())
        }
    }

    @Test fun detectsJavDbLoginFromRedirectOrPageMarkup() {
        val login = """<nav class="panel form-panel auth-page">"""
        val redirect = assertFailsWith<JavDbLoginRequired> {
            parseJavDbPage("/login", "", "搜索 SSIS-001") { error("Login redirect reached the search parser") }
        }
        assertTrue(redirect.message.orEmpty().contains("搜索 SSIS-001"))
        val blocked = login + "此內容需要登入才能查看或操作</nav>"
        val embedded = assertFailsWith<JavDbLoginRequired> {
            parseJavDbPage("/search", blocked, "搜索 SSIS-001") { javDbResult("SSIS-001", it) }
        }
        assertEquals(redirect.message, embedded.message)
        assertFailsWith<CatalogFailure> {
            parseJavDbPage("/search", login, "搜索 SSIS-001") { javDbResult("SSIS-001", it) }
        }
        val empty = login + """<div class="movie-list"></div>"""
        assertNull(parseJavDbPage("/search", empty, "搜索 SSIS-001") { javDbResult("SSIS-001", it) })
    }
    @Test fun acceptsJavDbCardsWithAdditionalMarkup() {
        val html = """<nav class="panel form-panel auth-page"></nav>
            <a href="https://javdb.com/v/ZY5eq?from=search">
            <div data-id="1" class='is-size video-title'><strong class="code">SSIS-001</strong></div></a>"""
        assertEquals("/v/ZY5eq", parseJavDbPage("/search", html, "搜索 SSIS-001") { javDbResult("SSIS-001", it) })
    }

    @Test fun readsMetadataFromJavDatabase() {
        val html = """
            <p><b>DVD ID:</b> SSIS-001</p><p><b>Title:</b> Original title</p>
            <p><b>Genre(s):</b><a href="/genres/drama/">Drama</a></p>
            <p><b>Director:</b> Ichigohara</p>
        """.trimIndent()
        val metadata = parseJavDatabase("SSIS-001", html)
        assertEquals("Original title", metadata.original)
        assertEquals(listOf("Drama"), metadata.genres)
        assertEquals("Ichigohara", metadata.credits.single().name)
    }

    @Test fun selectsTheExactNumberAndUsesJavDbOriginalFields() {
        val fixture = System.getenv("PIKEX_JAV_FIXTURES")?.let(Path::of)
        val search = fixture?.resolve("system-search.html")?.let(Files::readString) ?: """
            <div class="movie-list">
            <a href="/v/Wrong"><div class="video-title"><strong>SSIS-010</strong></div></a>
            <a href="/v/ZY5eq"><div class="video-title"><strong>SSIS-001</strong></div></a>
            </div>
        """.trimIndent()
        val html = fixture?.resolve("detail.html")?.let(Files::readString) ?: """
            <strong class="current-title">另一部影片</strong><span class="origin-title">元の題名</span>
            <img class="video-cover" src="https://c0.jdbstatic.com/covers/zy/ZY5eq.jpg">
            <strong>番號:</strong> &nbsp;<span class="value"><a href="/code">SSIS</a>-001</span>
            <strong>日期:</strong> <span class="value">2021-02-19</span>
            <strong>時長:</strong> <span class="value">150 分鍾</span>
            <strong>系列:</strong> <span class="value"><a href="/series/ZvDJ">系列原名</a></span>
            <strong>類別:</strong> <span class="value"><a href="/tags">戲劇</a></span>
            <strong>演員:</strong> <span class="value"><a href="/a">乙白さやか</a><a href="/b">葵つかさ</a><a href="/c">平田司</a></span>
            <strong>導演:</strong> <span class="value"><a href="/d">苺原</a></span>
        """.trimIndent()
        val code = assertNotNull(javCode("[Group] ssis00001_1080p.mkv"))
        assertEquals("/v/ZY5eq", javDbResult(code, search))
        assertNull(javDbResult("SSIS-999", search))
        val metadata = parseJavDb(code, html)
        assertEquals("SSIS-001", metadata.title)
        assertEquals("SSIS-001", metadata.key.javCode)
        assertEquals(2021, metadata.year)
        assertEquals("", metadata.overview)
        assertTrue(metadata.genres.contains("戲劇"))
        assertEquals(150, metadata.runtimeMinutes)
        assertEquals(4, metadata.credits.size)
        assertEquals("jav-image:https://c0.jdbstatic.com/covers/zy/ZY5eq.jpg", metadata.poster)
        assertEquals("javdb:ZvDJ", metadata.collection?.javId)
    }

    @Test fun posterUsesOnlyTheRightSideAndKeepsTheTwoByThreeRatio() {
        val image = BufferedImage(800, 538, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = Color.BLUE
            fillRect(0, 0, 400, 538)
            color = Color.RED
            fillRect(400, 0, 400, 538)
            dispose()
        }
        val source = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }
        val poster = ImageIO.read(assertNotNull(cropJavPoster(source.toByteArray())).inputStream())
        assertEquals(358, poster.width)
        assertEquals(537, poster.height)
        assertEquals(Color.RED.rgb, poster.getRGB(0, 0))
    }

    @Test fun acceptsJpegWithATrailingLineFeed() {
        val image = BufferedImage(300, 200, BufferedImage.TYPE_INT_RGB)
        val jpeg = ByteArrayOutputStream().also { ImageIO.write(image, "jpeg", it) }.toByteArray()
        assertTrue(validImage(jpeg + 10.toByte()))
    }

}
