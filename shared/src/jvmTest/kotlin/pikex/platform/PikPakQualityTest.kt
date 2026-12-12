package pikex.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import pikex.library.CatalogFailure
import pikex.library.PlaybackQuality
import kotlin.test.*

class PikPakQualityTest {
    @Test fun availableQualitiesUseDistinctPlayableStreamsAndResolveTheChosenId() = runBlocking {
        val http = fixtureClient()
        try {
            PikPak(ProtectedValue(Files.createTempDirectory("pikex-quality").resolve("session.dpapi")), http).use { drive ->
                drive.login("fixture@example.com", "fixture-password")
                assertNotNull(drive.driveLatencySamples().first())
                assertEquals("https://cdn.invalid/thumbnail", drive.thumbnail("f1"))
                assertEquals(
                    "https://sg-thumbnail-drive.mypikpak.com/v0/screenshot-thumbnails/0123456789ABCDEF0123456789ABCDEF01234567/240/720",
                    drive.thumbnail("f2"),
                )
                val original = drive.resolve("f1")
                assertEquals(listOf("原画", "1080p", "720p"), original.qualities.map { it.label })
                assertEquals("https://cdn.invalid/original", original.url)
                assertEquals("https://cdn.invalid/original-variant", drive.resolve("f2").url)
                val chosen = original.qualities.single { it.label == "720p" }
                assertEquals("m720", chosen.id)
                val transcode = drive.resolve("f1", chosen)
                assertEquals("https://cdn.invalid/720", transcode.url)
                assertEquals(120_000, transcode.durationMillis)
                assertFalse(transcode.toString().contains("cdn.invalid"))
                val error = assertFailsWith<CatalogFailure> { drive.resolve("f1", PlaybackQuality("missing", "480p")) }
                assertEquals("所选画质暂不可用，请选择其他画质", error.reason)
            }
        } finally { http.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun driveProbesStartImmediatelyAndKeepTheirThirtySecondCadence() = runTest {
        val starts = mutableListOf<Long>()
        val samples = mutableListOf<Long?>()
        val job = backgroundScope.launch {
            periodicDriveLatency(testScheduler.timeSource) {
                starts.add(testScheduler.currentTime)
                delay(700)
                123L
            }.collect { samples.add(it) }
        }
        runCurrent()
        assertEquals(listOf(0L), starts)
        advanceTimeBy(29_999)
        assertEquals(listOf(0L), starts)
        assertEquals(listOf<Long?>(123L), samples)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(0L, 30_000L), starts)
        job.cancel()
        advanceTimeBy(30_000)
        assertEquals(listOf(0L, 30_000L), starts)
    }

    private fun fixtureClient() = HttpClient(MockEngine { request ->
        val body = when (request.url.encodedPath) {
            "/v1/shield/captcha/init" -> """{"captcha_token":"fixture-captcha","expires_in":300}"""
            "/v1/auth/signin" -> """{"access_token":"fixture-access","refresh_token":"fixture-refresh","token_type":"Bearer","expires_in":3600,"sub":"fixture-sub"}"""
            "/drive/v1/files" -> {
                assertEquals("1", request.url.parameters["limit"])
                """{"files":[]}"""
            }
            "/drive/v1/files:batchGet" -> """{"files":[
                {"id":"f1","kind":"drive#file","thumbnail_link":"https://cdn.invalid/thumbnail"},
                {"id":"f2","kind":"drive#file","hash":"0123456789ABCDEF0123456789ABCDEF01234567"}]}"""
            "/drive/v1/files/f1" -> """{"id":"f1","kind":"drive#file","phase":"PHASE_TYPE_COMPLETE",
                "links":{"application/octet-stream":{"url":"https://cdn.invalid/original"}},
                "medias":[
                  {"media_id":"origin","is_origin":true,"video":{"height":2160},"link":{"url":"https://cdn.invalid/original"}},
                  {"media_id":"m720","video":{"height":720,"duration":120},"link":{"url":"https://cdn.invalid/720"}},
                  {"media_id":"m1080","video":{"height":1080},"link":{"url":"https://cdn.invalid/1080"}},
                  {"media_id":"duplicate","video":{"height":1080},"link":{"url":"https://cdn.invalid/duplicate"}},
                  {"media_id":"pending","video":{"height":480},"link":{"url":""}},
                  {"media_id":"insecure","video":{"height":360},"link":{"url":"http://cdn.invalid/360"}}
                ]}"""
            "/drive/v1/files/f2" -> """{"id":"f2","kind":"drive#file","phase":"PHASE_TYPE_COMPLETE",
                "medias":[{"media_id":"origin","is_origin":true,"video":{"height":1080},"link":{"url":"https://cdn.invalid/original-variant"}}]}"""
            else -> error("Unexpected fixture endpoint")
        }
        respond(body, headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
    })
}
