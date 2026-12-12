package pikex.desktop

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assume.assumeTrue
import pikex.library.*
import kotlin.test.*

class EpisodeArtworkTest {
    @Test fun clearingLibraryCacheRemovesEveryLocalImageDirectoryContents() = runBlocking {
        val home = Files.createTempDirectory("pikex-cache-cleanup")
        val scope = CoroutineScope(SupervisorJob())
        val app = DesktopState(home, scope)
        try {
            for (folder in listOf("posters", "episode-artwork", "manual-posters")) {
                Files.write(Files.createDirectory(home.resolve(folder)).resolve("fixture.jpg"), ByteArray(9))
            }
            val before = app.localStorageUsage()
            assertTrue(before.library > 0)
            assertEquals(9L, before.posters)
            assertEquals(9L, before.episodes)
            app.clearLibraryCache()
            val after = app.localStorageUsage()
            assertTrue(after.library > 0)
            assertEquals(0L, after.posters + after.episodes + after.customPosters)
        } finally {
            app.shutdown()
            scope.cancel()
        }
    }

    @Test fun extractsRealVideoFrameAndCachesItPerAccount() = runBlocking {
        val sample = System.getenv("PIKEX_SMOKE_SAMPLE")?.let(Path::of)
        assumeTrue("Set PIKEX_SMOKE_SAMPLE to a synthetic test video", sample != null && Files.isRegularFile(sample))
        val directory = Files.createTempDirectory("pikex-episode-cover")
        var resolutions = 0
        val drive = object : Drive {
            override suspend fun folder(id: String) = Folder()
            override suspend fun list(parentId: String, pageToken: String?) = CloudPage(emptyList())
            override suspend fun resolve(fileId: String): MediaLink {
                resolutions++
                return MediaLink(sample!!.toUri().toString(), durationMillis = 12_000)
            }
        }
        val artwork = EpisodeArtwork(directory, drive)
        val first = assertNotNull(artwork.get("account-one", "episode"), "Native video capture must return a frame")
        val image = assertNotNull(ImageIO.read(ByteArrayInputStream(first)))
        assertTrue(image.width in 1..384 && image.height in 1..216)
        assertTrue((0 until image.width step 8).any { x -> (0 until image.height step 8).any { y -> image.getRGB(x, y) and 0xffffff > 0x101010 } })
        assertContentEquals(first, artwork.get("account-one", "episode"))
        assertEquals(1, resolutions)
        assertNotNull(artwork.get("account-two", "episode"))
        assertEquals(2, resolutions)
        assertEquals(2, Files.list(directory).use { it.count() })
    }

    @Test fun metadataArtworkAvoidsResolvingVideoAndFailuresCanBeCancelled() = runBlocking {
        val directory = Files.createTempDirectory("pikex-metadata-cover")
        val drive = object : Drive {
            override suspend fun folder(id: String) = Folder()
            override suspend fun list(parentId: String, pageToken: String?) = CloudPage(emptyList())
            override suspend fun resolve(fileId: String): MediaLink = error("Metadata artwork must avoid video traffic")
        }
        val bitmap = java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val bytes = java.io.ByteArrayOutputStream().use { ImageIO.write(bitmap, "png", it); it.toByteArray() }
        val artwork = EpisodeArtwork(directory, drive)
        assertNotNull(artwork.get("account", "episode") { bytes })
        assertNotNull(artwork.get("account", "episode", allowCloud = false) { error("Cached artwork must work offline") })
        artwork.clearCache()
        assertNull(artwork.get("account", "episode", allowCloud = false))
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            artwork.get("account", "other") { throw kotlinx.coroutines.CancellationException() }
        }
        assertNotNull(artwork.get("account", "other") { bytes })
        Unit
    }
}
