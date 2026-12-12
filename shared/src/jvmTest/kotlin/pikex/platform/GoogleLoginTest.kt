package pikex.platform

import io.github.nihildigit.pikpak.DeviceAuthorizationException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import pikex.library.CatalogFailure

class GoogleLoginTest {
    @Test fun googleDeviceFlowWaitsForConfirmationThenCommitsSession(): Unit = runBlocking {
        var polls = 0
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/auth/device/code" -> respond(DEVICE, headers = HEADERS)
                "/v1/auth/token" -> {
                    val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    assertEquals("urn:ietf:params:oauth:grant-type:device_code", body.getValue("grant_type").jsonPrimitive.content)
                    assertEquals("fixture-device", body.getValue("device_code").jsonPrimitive.content)
                    polls++
                    if (polls == 1) respond("""{"error_code":10000,"error":"authorization_pending"}""", HttpStatusCode.BadRequest, HEADERS)
                    else respond(TOKEN, headers = HEADERS)
                }
                else -> error("Unexpected Google authentication endpoint")
            }
        })
        val path = Files.createTempDirectory("pikex-google-login").resolve("session.dpapi")
        val stored = ProtectedValue(path)
        try {
            PikPak(stored, http).use { drive ->
                var waiting = false
                assertEquals("google-sub", withTimeout(10_000) { drive.loginGoogle { challenge ->
                    waiting = true
                    assertEquals("FIXT-0001", challenge.userCode)
                    assertTrue(challenge.loginUrl.startsWith("https://mypikpak.com/auth"))
                    assertNull(stored.read())
                    assertFalse(challenge.toString().contains("FIXT-0001"))
                } })
                assertTrue(waiting)
                assertEquals(2, polls)
                assertEquals("google-sub", drive.accounts.first())
                assertFalse(stored.read()!!.contains("fixture-device"))
            }
            PikPak(stored, http).use { assertEquals("google-sub", it.restore()) }
            assertEquals(2, polls)
        } finally { http.close() }
    }

    @Test fun rejectedExpiredAndCancelledGoogleLoginPreserveCurrentAccount(): Unit = runBlocking {
        var mode = "access_denied"
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/shield/captcha/init" -> respond("""{"captcha_token":"fixture-captcha","expires_in":300}""", headers = HEADERS)
                "/v1/auth/signin" -> respond(TOKEN.replace("google-sub", "original-sub"), headers = HEADERS)
                "/v1/auth/device/code" -> respond(DEVICE, headers = HEADERS)
                "/v1/auth/token" -> respond("""{"error_code":10000,"error":"$mode"}""", HttpStatusCode.BadRequest, HEADERS)
                else -> error("Unexpected authentication endpoint")
            }
        })
        val path = Files.createTempDirectory("pikex-google-preservation").resolve("session.dpapi")
        try {
            PikPak(ProtectedValue(path), http).use { drive ->
                drive.login("fixture@example.com", "synthetic-password")
                val original = Files.readAllBytes(path)
                for ((response, message) in listOf("access_denied" to "Google 登录授权已取消", "expired_token" to "Google 登录确认已超时，请重试")) {
                    mode = response
                    val failure = assertFailsWith<DeviceAuthorizationException> { withTimeout(5_000) { drive.loginGoogle {} } }
                    assertEquals(message, pikPakGoogleError(failure))
                    assertContentEquals(original, Files.readAllBytes(path))
                    assertEquals("original-sub", drive.accounts.first())
                }
                val waiting = CompletableDeferred<Unit>()
                val job = launch { drive.loginGoogle { waiting.complete(Unit); awaitCancellation() } }
                withTimeout(5_000) { waiting.await() }
                job.cancelAndJoin()
                assertContentEquals(original, Files.readAllBytes(path))
                assertEquals("original-sub", drive.restore())
            }
        } finally { http.close() }
    }

    @Test fun rejectsUntrustedLoginLinks() {
        for (url in listOf("http://mypikpak.com/auth", "https://example.invalid/auth", "https://mypikpak.com.evil.invalid/auth",
            "https://fake@mypikpak.com/auth", "https://mypikpak.com:8443/auth", "not a URI")) {
            assertFailsWith<CatalogFailure> { GoogleLoginChallenge("FIXT-0001", url) }
        }
    }

    private companion object {
        val HEADERS = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        const val DEVICE = """{"device_code":"fixture-device","user_code":"FIXT-0001","expires_in":600,"interval":1,"verification_uri":"https://mypikpak.com/drive/qr-login","verification_uri_complete":"https://mypikpak.com/drive/qr-login?user_code=FIXT-0001"}"""
        const val TOKEN = """{"access_token":"fixture-google-access","refresh_token":"fixture-google-refresh","token_type":"Bearer","expires_in":3600,"sub":"google-sub"}"""
    }
}
