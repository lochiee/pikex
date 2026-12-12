package pikex.platform

import io.github.nihildigit.pikpak.PikPakException
import io.github.nihildigit.pikpak.Session
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import java.io.IOException
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*

class PikPakLoginTest {
    @Test fun passwordLoginPersistsEncryptedSessionAndRestoresWithoutPassword(): Unit = runBlocking {
        var signs = 0
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/shield/captcha/init" -> respond(CAPTCHA, headers = JSON_HEADERS)
                "/v1/auth/signin" -> {
                    signs++
                    val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    assertEquals("fixture@example.com", body.getValue("username").jsonPrimitive.content)
                    assertEquals(" synthetic password ", body.getValue("password").jsonPrimitive.content)
                    respond(TOKEN, headers = JSON_HEADERS)
                }
                else -> error("Unexpected authentication request")
            }
        })
        val path = Files.createTempDirectory("pikex-password-login").resolve("session.dpapi")
        val stored = ProtectedValue(path)
        try {
            PikPak(stored, http).use { drive ->
                assertEquals("fixture-sub", drive.login(" fixture@example.com ", " synthetic password "))
                assertEquals("fixture-sub", drive.accounts.first())
                assertEquals("fixture-sub", drive.cachedAccount())
                assertFalse(stored.read()!!.contains("synthetic password"))
                assertFalse(Files.readAllBytes(path).decodeToString().contains("fixture-refresh"))
            }
            PikPak(stored, http).use { restored ->
                assertEquals("fixture-sub", restored.restore())
                assertEquals(1, signs)
                restored.logout()
                assertNull(stored.read())
                assertNull(restored.accounts.first())
            }
        } finally { http.close() }
    }

    @Test fun failedAndCancelledLoginKeepPreviousAccount(): Unit = runBlocking {
        var mode = "success"
        val waiting = CompletableDeferred<Unit>()
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/shield/captcha/init" -> respond(CAPTCHA, headers = JSON_HEADERS)
                "/v1/auth/signin" -> when (mode) {
                    "success" -> respond(TOKEN, headers = JSON_HEADERS)
                    "switch" -> respond(TOKEN.replace("fixture-sub", "other-sub"), headers = JSON_HEADERS)
                    "cancel" -> { waiting.complete(Unit); awaitCancellation() }
                    else -> respond("""{"error_code":4002,"error":"invalid_account_or_password"}""", HttpStatusCode.BadRequest, JSON_HEADERS)
                }
                else -> error("Unexpected authentication request")
            }
        })
        val path = Files.createTempDirectory("pikex-login-preservation").resolve("session.dpapi")
        try {
            PikPak(ProtectedValue(path), http).use { drive ->
                drive.login("fixture@example.com", "synthetic-password")
                val previous = Files.readAllBytes(path)
                mode = "failure"
                val failure = assertFailsWith<PikPakException> { drive.login("other@example.com", "incorrect-fixture") }
                assertEquals("账号或密码不正确，请核对后重试", pikPakLoginError(failure))
                assertEquals("fixture-sub", drive.accounts.first())
                assertContentEquals(previous, Files.readAllBytes(path))
                mode = "cancel"
                val job = launch { drive.login("other@example.com", "synthetic-password") }
                withTimeout(5_000) { waiting.await() }
                job.cancelAndJoin()
                assertEquals("fixture-sub", drive.restore())
                assertContentEquals(previous, Files.readAllBytes(path))
                mode = "switch"
                assertEquals("other-sub", drive.login("other@example.com", "synthetic-password"))
                assertEquals("other-sub", drive.accounts.first())
                assertEquals("other-sub", drive.cachedAccount())
                assertEquals("other-sub", drive.restore())
            }
        } finally { http.close() }
    }

    @Test fun refreshedSessionRemainsUsableAndTransientFailureDoesNotRemoveIt(): Unit = runBlocking {
        var offline = false
        var refreshes = 0
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/shield/captcha/init" -> respond(CAPTCHA, headers = JSON_HEADERS)
                "/v1/auth/signin" -> respond(TOKEN, headers = JSON_HEADERS)
                "/v1/auth/token" -> {
                    refreshes++
                    if (offline) throw IOException("synthetic-offline")
                    respond(TOKEN, headers = JSON_HEADERS)
                }
                else -> error("Unexpected authentication request")
            }
        })
        val path = Files.createTempDirectory("pikex-login-refresh").resolve("session.dpapi")
        val secret = ProtectedValue(path)
        fun expire() {
            val session = Json.decodeFromString<Session>(secret.read()!!)
            secret.write(Json.encodeToString(session.copy(expiresAt = 0)))
        }
        try {
            PikPak(secret, http).use { it.login("fixture@example.com", "synthetic-password") }
            expire()
            PikPak(secret, http).use { assertEquals("fixture-sub", it.restore()) }
            assertTrue(refreshes > 0)
            expire()
            val before = Files.readAllBytes(path)
            offline = true
            PikPak(secret, http).use { assertFailsWith<IOException> { it.restore() } }
            assertContentEquals(before, Files.readAllBytes(path))
        } finally { http.close() }
    }

    @Test fun sessionWriteFailureDoesNotActivateNewAccount(): Unit = runBlocking {
        val http = HttpClient(MockEngine { request ->
            respond(if (request.url.encodedPath.endsWith("/signin")) TOKEN else CAPTCHA, headers = JSON_HEADERS)
        })
        val path = Files.createTempDirectory("pikex-login-save-failure").resolve("missing/session.dpapi")
        try {
            PikPak(ProtectedValue(path), http).use { drive ->
                assertFailsWith<IOException> { drive.login("fixture@example.com", "synthetic-password") }
                assertNull(drive.accounts.first())
                assertNull(drive.cachedAccount())
            }
        } finally { http.close() }
    }

    @Test fun loginErrorsDoNotExposeServerDetails() {
        assertEquals("需要安全验证，请在 PikPak 官方客户端完成验证后重试",
            pikPakLoginError(PikPakException(9, "captcha_required", "synthetic-sensitive-detail")))
        assertEquals("登录尝试过于频繁，请稍后重试", pikPakLoginError(PikPakException(0, "limit", "", httpStatus = 429)))
        assertEquals("PikPak 服务暂时不可用，请稍后重试", pikPakLoginError(PikPakException(0, "failure", "", httpStatus = 503)))
        assertFalse(pikPakLoginError(PikPakException(123, "synthetic-sensitive-detail", "synthetic-sensitive-detail")).contains("synthetic-sensitive"))
    }

    private companion object {
        val JSON_HEADERS = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        const val CAPTCHA = """{"captcha_token":"fixture-captcha","expires_in":300}"""
        const val TOKEN = """{"access_token":"fixture-access","refresh_token":"fixture-refresh","token_type":"Bearer","expires_in":3600,"sub":"fixture-sub"}"""
    }
}
