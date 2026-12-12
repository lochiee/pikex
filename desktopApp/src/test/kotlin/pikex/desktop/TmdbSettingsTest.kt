package pikex.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlinx.coroutines.*
import org.junit.Rule
import kotlin.test.*
import pikex.library.CatalogFailure
import pikex.platform.ProtectedValue
import pikex.platform.ProxyMode
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import pikex.library.LibraryStore

@OptIn(ExperimentalTestApi::class)
class TmdbSettingsTest {
    @get:Rule val ui = createComposeRule()

    @Test fun connectionButtonStaysBesideTheHeadingWithoutPopupNotices() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val app = DesktopState(Files.createTempDirectory("pikex-tmdb-connection-ui"), scope)
        val response = CompletableDeferred<Pair<Boolean, Boolean>>()
        var fail = false
        ui.setContent {
            DisposableEffect(app) { onDispose { app.close(); scope.cancel() } }
            PikexTheme(Color(0xFFFF8B57)) {
                SettingsPage(app) {
                    if (fail) throw CatalogFailure("连接失败，请检查网络")
                    response.await()
                }
            }
        }
        ui.waitUntil { !ui.onNodeWithContentDescription("测试 TMDB 连接").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled) }
        ui.onNodeWithContentDescription("测试 TMDB 连接").performClick()
        ui.onNodeWithText("正在测试").assertIsNotEnabled()
        ui.onNodeWithText("API 读取令牌").assertIsNotEnabled()
        response.complete(true to false)
        val result = ui.onNodeWithText("TMDB API 可用 · 海报域名 不可达")
        ui.waitUntil { result.isDisplayed() }
        val headingBounds = ui.onNodeWithText("TMDB").fetchSemanticsNode().boundsInRoot
        val buttonBounds = ui.onNodeWithContentDescription("测试 TMDB 连接").fetchSemanticsNode().boundsInRoot
        val resultBounds = result.fetchSemanticsNode().boundsInRoot
        assertTrue(buttonBounds.left > headingBounds.right)
        assertTrue(kotlin.math.abs(headingBounds.center.y - buttonBounds.center.y) < 2f)
        assertTrue(resultBounds.top > buttonBounds.bottom)
        assertEquals("", app.notice)
        val preview = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        Files.createDirectories(preview)
        ImageIO.write(ui.onRoot().captureToImage().toAwtImage(), "png", preview.resolve("settings-connection.png").toFile())
        ui.onNodeWithText("API 读取令牌").performTextInput("fixture-token")
        ui.waitUntil { runBlocking { app.readTmdbToken() } == "fixture-token" }
        result.assertDoesNotExist()
        fail = true
        ui.onNodeWithContentDescription("测试 TMDB 连接").performClick()
        ui.waitUntil { ui.onNodeWithText("连接失败，请检查网络").isDisplayed() }
        assertEquals("", app.notice)
    }

    @Test fun settingsMaskStoredTokenAndAutosaveEditsWithoutAButton() {
        val home = Files.createTempDirectory("pikex-tmdb-ui")
        val protected = ProtectedValue(home.resolve("tmdb.dpapi"))
        protected.write("fixture-original-token")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val app = DesktopState(home, scope)
        var showing by mutableStateOf(true)
        ui.setContent {
            DisposableEffect(app) { onDispose { app.close(); scope.cancel() } }
            PikexTheme(Color(0xFFFF8B57)) { if (showing) SettingsPage(app) }
        }
        val token = ui.onNodeWithText("API 读取令牌")
        ui.waitUntil { token.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isNotEmpty() }
        token.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        assertEquals("•".repeat("fixture-original-token".length), token.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        ui.onNodeWithText("API 读取令牌（已保存）").assertDoesNotExist()
        ui.onNodeWithText("保存").assertDoesNotExist()
        ui.onNodeWithText("清除令牌").assertDoesNotExist()
        ui.onNodeWithContentDescription("测试 TMDB 连接").assertIsDisplayed()
        token.performTextReplacement("fixture-updated-token")
        ui.waitUntil { protected.read() == "fixture-updated-token" }
        ui.onNodeWithText("HTTP 代理").assertDoesNotExist()
        ui.onNodeWithText("http://127.0.0.1:端口").assertDoesNotExist()
        ui.onNodeWithContentDescription("刮削器 跟随系统").assertIsSelected()
        ui.onNodeWithContentDescription("视频播放 跟随系统").assertIsSelected()
        assertEquals("", app.notice)
        assertFalse(Files.readAllBytes(home.resolve("tmdb.dpapi")).toString(Charsets.UTF_8).contains("fixture-updated-token"))
        ui.runOnIdle { showing = false }
        ui.runOnIdle { showing = true }
        ui.waitUntil { token.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isNotEmpty() }
        assertEquals("•".repeat("fixture-updated-token".length), token.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        ui.onNodeWithContentDescription("刮削器 跟随系统").assertIsSelected()
        val preview = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        Files.createDirectories(preview)
        ImageIO.write(ui.onRoot().captureToImage().toAwtImage(), "png", preview.resolve("settings-autosave.png").toFile())
        val direct = ui.onNodeWithContentDescription("刮削器 不使用代理")
        direct.performScrollTo().performClick()
        ui.waitUntil { app.proxyMode == ProxyMode.NONE }
        direct.assertIsSelected()
        ui.onNodeWithContentDescription("视频播放 跟随系统").assertIsSelected()
        token.performScrollTo().performTextClearance()
        ui.waitUntil { runBlocking { app.readTmdbToken() }.isEmpty() }
    }
}

class TmdbPreferenceTest {
    @Test fun queuedEditsPersistInOrderAndInvalidValuesKeepThePreviousSettings() = runBlocking {
        val home = Files.createTempDirectory("pikex-tmdb-preference")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val app = DesktopState(home, scope)
        try {
            app.saveTmdb("fixture-first-token", ProxyMode.NONE)
            app.saveTmdb("fixture-latest-token", ProxyMode.SYSTEM)
            app.shutdown()
        } finally { scope.cancel() }
        val nextScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val next = DesktopState(home, nextScope)
        try {
            assertEquals("fixture-latest-token", next.readTmdbToken())
            assertEquals(ProxyMode.SYSTEM, next.proxyMode)
            assertFalse(next.saveTmdb("invalid token", ProxyMode.NONE).await())
            assertEquals("TMDB 令牌不能包含空白字符", next.notice)
            assertEquals("fixture-latest-token", next.readTmdbToken())
            assertEquals(ProxyMode.SYSTEM, next.proxyMode)
        } finally { next.shutdown(); nextScope.cancel() }
    }

    @Test fun legacyAddressMigratesToSystemAndDirectSelectionSurvivesRestart() = runBlocking {
        val home = Files.createTempDirectory("pikex-proxy-migration")
        LibraryStore(BundledSQLiteDriver().open(home.resolve("library.sqlite").toString())).use {
            it.setting("tmdb_proxy", "http://127.0.0.1:7890")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val app = DesktopState(home, scope)
        try {
            assertEquals(ProxyMode.SYSTEM, app.proxyMode)
            LibraryStore(BundledSQLiteDriver().open(home.resolve("library.sqlite").toString())).use {
                assertEquals("system", it.setting("tmdb_proxy"))
            }
            assertTrue(app.saveProxy(ProxyMode.NONE).await())
            assertEquals(ProxyMode.SYSTEM, app.playbackProxyMode)
            assertTrue(app.savePlaybackProxy(ProxyMode.NONE).await())
            assertTrue(app.saveProxy(ProxyMode.SYSTEM).await())
            app.changeOverwriteScrape(true).join()
        } finally { app.shutdown(); scope.cancel() }
        val nextScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val next = DesktopState(home, nextScope)
        try {
            assertEquals(ProxyMode.SYSTEM, next.proxyMode)
            assertEquals(ProxyMode.NONE, next.playbackProxyMode)
            assertTrue(next.overwriteScrape)
            LibraryStore(BundledSQLiteDriver().open(home.resolve("library.sqlite").toString())).use {
                assertEquals("system", it.setting("tmdb_proxy"))
                assertEquals("none", it.setting("playback_proxy"))
            }
            assertEquals("", next.readTmdbToken())
        } finally { next.shutdown(); nextScope.cancel() }
    }
}
