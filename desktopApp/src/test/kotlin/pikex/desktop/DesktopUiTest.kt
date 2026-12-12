package pikex.desktop

import androidx.compose.ui.platform.testTag

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.WindowScope
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import java.awt.Toolkit
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import org.junit.Rule
import pikex.library.*
import pikex.platform.Tmdb

@OptIn(ExperimentalTestApi::class)
class DesktopUiTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun darkTextRemainsWhiteAcrossContentAndControls() {
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                Column {
                    Text("普通文字")
                    Button(onClick = {}) { Text("按钮文字") }
                    ActionTextButton(onClick = {}) { Text("文字按钮") }
                    TitleSearch("搜索输入", {})
                    OutlinedTextField("输入内容", {}, label = { Text("输入标签") })
                }
            }
        }
        for (label in listOf("普通文字", "按钮文字", "文字按钮", "输入内容", "输入标签", "搜索输入")) {
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(label).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(Color.White, layouts.single().layoutInput.style.color, label)
        }
    }

    @Test
    fun collapsedSidebarKeepsResourceCategoriesAccessible() {
        val categories = listOf(Category(1, "电影", LibraryKind.MOVIE), Category(2, "自选分类", null))
        ui.setContent {
            var expanded by remember { mutableStateOf(true) }
            var page by remember { mutableStateOf(HOME) }
            PikexTheme(Color(0xFFFF8B57)) {
                Column {
                    NavigationToggle(expanded) { expanded = !expanded }
                    Box(Modifier.weight(1f)) { Sidebar(categories, page, expanded) { page = it } }
                }
            }
        }
        ui.onNodeWithText("电影").assertIsDisplayed()
        ui.onNodeWithContentDescription("收起导航栏").performClick()
        ui.onNodeWithText("电影").assertDoesNotExist()
        for (label in listOf("电影", "自选分类", "首页")) {
            ui.onNodeWithContentDescription(label).performClick().assertIsSelected()
        }
        ui.onNodeWithContentDescription("展开导航栏").performClick()
        ui.onNodeWithText("自选分类").assertIsDisplayed()
        ui.onNodeWithContentDescription("资源库").assertDoesNotExist()
        ui.onNodeWithContentDescription("设置").assertDoesNotExist()
        ui.onNodeWithText("PikPak 已连接").assertDoesNotExist()
        ui.onNodeWithText("PikPak 未连接").assertDoesNotExist()
    }

    @Test
    fun sidebarFitsItsCategoriesAndKeepsIconsStillDuringExpansion() {
        var expanded by mutableStateOf(false)
        var categories by mutableStateOf(listOf(Category(1, "电影", LibraryKind.MOVIE), Category(2, "剧集", LibraryKind.TV)))
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) { Box(Modifier.fillMaxSize()) { Sidebar(categories, HOME, expanded) {} } }
        }
        val navigation = ui.onNodeWithContentDescription("媒体分类导航")
        navigation.assertHeightIsEqualTo(248.dp)
        fun iconOrigin(label: String): Pair<Int, Int> {
            val pixels = ui.onNodeWithContentDescription(label).captureToImage().toPixelMap()
            val density = ui.density.density
            val points = (0 until pixels.height).flatMap { y ->
                (0 until minOf(pixels.width, (48 * density).toInt())).filter { x -> pixels[x, y].red > .5f }.map { x -> x to y }
            }
            assertTrue(points.isNotEmpty())
            return points.minOf { it.first } to points.minOf { it.second }
        }
        val origins = listOf("首页", "电影", "剧集").associateWith(::iconOrigin)
        val positions = origins.keys.associateWith { ui.onNodeWithContentDescription(it).fetchSemanticsNode().boundsInRoot.topLeft }
        ui.mainClock.autoAdvance = false
        ui.runOnIdle { expanded = true }
        ui.mainClock.advanceTimeBy(120)
        val partialWidth = navigation.fetchSemanticsNode().boundsInRoot.width
        origins.forEach { (label, origin) ->
            assertEquals(origin, iconOrigin(label))
            assertEquals(positions[label], ui.onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot.topLeft)
        }
        ui.mainClock.advanceTimeBy(300)
        assertTrue(navigation.fetchSemanticsNode().boundsInRoot.width > partialWidth)
        origins.forEach { (label, origin) -> assertEquals(origin, iconOrigin(label)) }
        ui.mainClock.autoAdvance = true
        navigation.assertWidthIsEqualTo(216.dp)
        val compactWidth = navigation.fetchSemanticsNode().boundsInRoot.width
        ui.runOnIdle { categories = listOf(Category(1, "我的电影收藏与剧集合集", LibraryKind.MOVIE)) }
        assertTrue(navigation.fetchSemanticsNode().boundsInRoot.width > compactWidth)
        val text = ui.onNodeWithText("我的电影收藏与剧集合集").fetchSemanticsNode().boundsInRoot
        val card = navigation.fetchSemanticsNode().boundsInRoot
        assertTrue(text.right <= card.right && card.right - text.right <= 14 * ui.density.density)
        ui.runOnIdle { categories = listOf(Category(1, "超长自定义分类名称".repeat(6), LibraryKind.MOVIE)) }
        assertTrue(navigation.fetchSemanticsNode().boundsInRoot.width <= 264 * ui.density.density + 1f)
        ui.runOnIdle { categories = emptyList() }
        navigation.assertHeightIsEqualTo(112.dp)
        ui.runOnIdle { categories = (1L..40L).map { Category(it, "分类 $it", LibraryKind.MOVIE) } }
        ui.onNode(hasScrollAction() and hasAnyAncestor(hasContentDescription("媒体分类导航")))
            .performScrollToNode(hasContentDescription("分类 40"))
        ui.onNodeWithContentDescription("分类 40").assertIsDisplayed()
    }

    @Test
    fun customWindowControlsMinimizeMaximizeRestoreAndClose() {
        val state = WindowState()
        val controls = WindowControls(state)
        var closed = false
        lateinit var nativeWindow: androidx.compose.ui.awt.ComposeWindow
        ui.setContent {
            Window(onCloseRequest = { closed = true }, state = state, undecorated = true) {
                androidx.compose.runtime.SideEffect { nativeWindow = window; controls.nativeWindow = window }
                androidx.compose.runtime.DisposableEffect(window) {
                    val appearance = installWindowAppearance(window)
                    onDispose { appearance.close() }
                }
                PikexTheme(Color(0xFFFF8B57)) {
                    Column {
                        TitleBar(ColorPainter(Color.White), controls, { closed = true })
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        // Invoke native-window controls through semantics; synthetic pointer injection runs outside Swing's EDT.
        fun click(label: String) {
            ui.onNodeWithContentDescription(label).performSemanticsAction(SemanticsActions.OnClick) { action ->
                assertTrue(action())
            }
        }
        ui.runOnUiThread {
            val dwm = com.sun.jna.Native.load("dwmapi", Dwm::class.java)
            val handle = com.sun.jna.Native.getComponentPointer(nativeWindow)
            assertEquals(0, dwm.DwmSetWindowAttribute(handle, 34, com.sun.jna.ptr.IntByReference(-2), 4))
            for ((attribute, expected) in listOf(33 to 3, 1 to 1)) {
                val value = com.sun.jna.ptr.IntByReference()
                assertEquals(0, dwm.DwmGetWindowAttribute(handle, attribute, value, 4), "DWM attribute $attribute")
                assertEquals(expected, value.value)
            }
        }
        click("最大化")
        ui.runOnIdle { assertEquals(WindowPlacement.Maximized, state.placement) }
        ui.waitUntil(5_000) {
            ui.runOnUiThread {
                val screen = nativeWindow.graphicsConfiguration
                val bounds = screen.bounds
                val insets = Toolkit.getDefaultToolkit().getScreenInsets(screen)
                val workArea = java.awt.Rectangle(bounds.x + insets.left, bounds.y + insets.top,
                    bounds.width - insets.left - insets.right, bounds.height - insets.top - insets.bottom)
                nativeWindow.width >= workArea.width - 2 && nativeWindow.height >= workArea.height - 2 && workArea.contains(nativeWindow.bounds)
            }
        }
        click("全屏")
        ui.waitUntil(5_000) { ui.runOnUiThread { nativeWindow.placement == WindowPlacement.Fullscreen && state.placement == WindowPlacement.Fullscreen } }
        click("退出全屏")
        ui.waitUntil(5_000) { ui.runOnUiThread { nativeWindow.placement == WindowPlacement.Maximized && state.placement == WindowPlacement.Maximized } }
        click("还原窗口")
        ui.runOnIdle { assertEquals(WindowPlacement.Floating, state.placement) }
        click("全屏")
        ui.waitUntil(5_000) { ui.runOnUiThread { nativeWindow.placement == WindowPlacement.Fullscreen } }
        click("退出全屏")
        ui.waitUntil(5_000) { ui.runOnUiThread { nativeWindow.placement == WindowPlacement.Floating && state.placement == WindowPlacement.Floating } }
        click("最小化")
        ui.runOnIdle { assertTrue(state.isMinimized); state.isMinimized = false }
        click("关闭")
        ui.runOnIdle { assertTrue(closed) }
    }

    @Test
    fun titleBarRespondsToPhysicalDragging() {
        org.junit.Assume.assumeTrue("Set PIKEX_UI_DRAG_SMOKE=true on an idle desktop to run physical mouse input",
            System.getenv("PIKEX_UI_DRAG_SMOKE") == "true")
        val state = WindowState()
        val controls = WindowControls(state)
        lateinit var nativeWindow: androidx.compose.ui.awt.ComposeWindow
        ui.setContent {
            Window(onCloseRequest = {}, state = state, undecorated = true) {
                androidx.compose.runtime.SideEffect { nativeWindow = window; controls.nativeWindow = window }
                PikexTheme(Color(0xFFFF8B57)) {
                    Column { TitleBar(ColorPainter(Color.White), controls, {}); Spacer(Modifier.weight(1f)) }
                }
            }
        }
        val handle = com.sun.jna.Native.getComponentPointer(nativeWindow)
        val foreground = com.sun.jna.NativeLibrary.getInstance("user32").getFunction("GetForegroundWindow").invokePointer(emptyArray())
        org.junit.Assume.assumeTrue("Physical dragging needs the test window in the foreground", foreground == handle)
        val robot = java.awt.Robot().apply { autoDelay = 35 }
        val oldPointer = java.awt.MouseInfo.getPointerInfo().location
        ui.runOnUiThread { state.position = androidx.compose.ui.window.WindowPosition.Absolute(100.dp, 100.dp); nativeWindow.toFront() }
        ui.waitUntil(5_000) { ui.runOnUiThread { nativeWindow.x == 100 && nativeWindow.y == 100 } }
        val start = ui.runOnUiThread { nativeWindow.location }
        val logoBounds = ui.onNodeWithText("Pikex").fetchSemanticsNode().boundsInRoot
        val grab = ui.runOnUiThread {
            val scale = nativeWindow.graphicsConfiguration.defaultTransform
            java.awt.Point((logoBounds.center.x / scale.scaleX).toInt(), (logoBounds.center.y / scale.scaleY).toInt())
        }
        robot.waitForIdle()
        ui.waitForIdle()
        try {
            robot.mouseMove(start.x + 400, start.y + 200)
            robot.mousePress(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
            robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
            ui.waitForIdle()
            ui.waitUntil(5_000) { ui.runOnUiThread { nativeWindow.isFocused } }
            robot.mouseMove(start.x + grab.x, start.y + grab.y)
            robot.mousePress(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
            ui.waitForIdle()
            for (step in 1..8) {
                robot.mouseMove(start.x + grab.x + step * 12, start.y + grab.y + step * 7)
                ui.waitForIdle()
            }
            robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
            try {
                ui.waitUntil(5_000) { ui.runOnUiThread { nativeWindow.x > start.x + 40 && nativeWindow.y > start.y + 20 } }
            } catch (error: Throwable) {
                throw AssertionError("Drag start=$start grab=$grab bounds=$logoBounds final=${nativeWindow.location} state=${state.placement} focused=${nativeWindow.isFocused}", error)
            }
        } finally {
            robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
            robot.mouseMove(oldPointer.x, oldPointer.y)
        }
    }

    @Test
    fun windowGlyphsAreCenteredInTheirButtons() {
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                Row {
                    WindowButton("最小化", WindowGlyph.MINIMIZE) {}
                    WindowButton("最大化", WindowGlyph.MAXIMIZE) {}
                    WindowButton("关闭", WindowGlyph.CLOSE) {}
                }
            }
        }
        val centers = listOf("最小化", "最大化", "关闭").map { label ->
            val button = ui.onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot
            val icon = ui.onNodeWithContentDescription(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertEquals(button.center, icon.center)
            ui.onNodeWithContentDescription(label, useUnmergedTree = true).assertWidthIsEqualTo(16.dp).assertHeightIsEqualTo(16.dp)
            val pixels = ui.onNodeWithContentDescription(label).captureToImage().toPixelMap()
            val brightest = (0 until pixels.height).maxOf { y -> (0 until pixels.width).maxOf { x -> pixels[x, y].red } }
            assertTrue(brightest > .3f && brightest <= Color(0xFFC0C2C8).red + .01f)
            button.center.y
        }
        assertEquals(1, centers.distinct().size)
    }

    @Test
    fun accountAvatarProvidesLibraryAndSettings() {
        var route = ""
        var connected by mutableStateOf(false)
        var accent by mutableStateOf(Color(0xFFFF8B57))
        ui.setContent { PikexTheme(accent) { Column { AccountMenu(connected) { route = it } } } }
        ui.onNodeWithContentDescription("PikPak 账户", useUnmergedTree = true).assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
        fun assertIconTint(expected: Color) {
            val pixels = ui.onNodeWithContentDescription("PikPak 账户").captureToImage().toPixelMap()
            assertTrue((0 until pixels.height).any { y -> (0 until pixels.width).any { x ->
                val actual = pixels[x, y]
                kotlin.math.abs(actual.red - expected.red) < .02f &&
                    kotlin.math.abs(actual.green - expected.green) < .02f && kotlin.math.abs(actual.blue - expected.blue) < .02f
            } })
        }
        assertIconTint(Color(0xFFC0C2C8))
        ui.runOnIdle { connected = true }
        assertIconTint(accent)
        ui.runOnIdle { accent = Color(0xFF59B5EB) }
        assertIconTint(accent)
        ui.runOnIdle { connected = false }
        assertIconTint(Color(0xFFC0C2C8))
        ui.onNodeWithContentDescription("PikPak 账户").performClick()
        ui.onNodeWithText("PikPak 账户").assertDoesNotExist()
        ui.onNodeWithText("尚未连接").assertDoesNotExist()
        ui.onNodeWithText("账户管理").assertDoesNotExist()
        ui.onNodeWithText("PikPak账户").performClick()
        assertEquals(ACCOUNT, route)
        ui.onNodeWithContentDescription("PikPak 账户").performClick()
        ui.onNodeWithText("资源库").performClick()
        assertEquals(LIBRARY, route)
        ui.onNodeWithContentDescription("PikPak 账户").performClick()
        ui.onNodeWithText("设置").performClick()
        assertEquals(SETTINGS, route)
    }

    @Test
    fun colorPaletteAppliesOrCancelsSelection() {
        val original = Color(0xFFFF8B57)
        var value by mutableStateOf(original)
        ui.setContent { PikexTheme(original) { Column { AccentColorPicker(value) { value = it } } } }
        ui.onNodeWithContentDescription("当前强调色").assertDoesNotExist()
        ui.onNodeWithText("十六进制颜色").assertDoesNotExist()
        ui.onNodeWithText("选择颜色").performClick()
        ui.onNodeWithContentDescription("颜色画板").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(width * .75f, height * .5f))
        }
        ui.onNodeWithContentDescription("颜色亮度").performTouchInput { swipe(centerRight, center, 200) }
        assertEquals(original, value)
        ui.onNodeWithText("取消").performClick()
        assertEquals(original, value)
        ui.onNodeWithText("选择颜色").performClick()
        ui.onNodeWithContentDescription("蓝色").performClick()
        val preview = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        Files.createDirectories(preview)
        val dialog = ui.onNode(isRoot() and hasAnyDescendant(hasText("选择强调色")), useUnmergedTree = true)
        ImageIO.write(dialog.captureToImage().toAwtImage(), "png", preview.resolve("accent-picker.png").toFile())
        ui.onNodeWithText("应用").performClick()
        assertEquals(Color(0xFF59B5EB), value)
        ui.onNodeWithText("选择颜色").performClick()
        ui.onNodeWithContentDescription("颜色画板").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(width * .7f, height * .4f))
        }
        ui.onNodeWithText("应用").performClick()
        assertTrue(value != Color(0xFF59B5EB))
        ui.onNodeWithText("恢复默认").performClick()
        assertEquals(original, value)
    }

    @Test
    fun accountSettingsAndLibraryHaveSeparateContent() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
        val app = DesktopState(Files.createTempDirectory("pikex-management-ui"), scope)
        val pagePreview = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        Files.createDirectories(pagePreview)
        fun capturePage(name: String, heading: String) {
            ImageIO.write(ui.onNode(isRoot() and hasAnyDescendant(hasText(heading)), useUnmergedTree = true)
                .captureToImage().toAwtImage(), "png", pagePreview.resolve(name).toFile())
        }
        var route by mutableStateOf(SETTINGS)
        ui.setContent {
            androidx.compose.runtime.DisposableEffect(app) {
                onDispose { app.close(); scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            }
            PikexTheme(Color(0xFFFF8B57)) {
                Column {
                    AccountMenu(false) { route = it }
                    Box(Modifier.weight(1f)) {
                        BrowserNavigation(emptyList(), route, false, open = { route = it }) {
                            when (route) {
                                ACCOUNT -> AccountPage(app)
                                LIBRARY -> LibraryPage(app, { _, _ -> }) { route = ACCOUNT }
                                else -> SettingsPage(app)
                            }
                        }
                    }
                }
            }
        }
        ui.onNodeWithText("TMDB").assertIsDisplayed()
        val pageStart = ui.onNodeWithText("设置").fetchSemanticsNode().boundsInRoot.left
        capturePage("settings-page.png", "设置")
        ui.onNodeWithText("在浏览器中授权").assertDoesNotExist()
        ui.onNodeWithText("使用 Google 登录").assertDoesNotExist()
        ui.onNodeWithText("导航分类").assertDoesNotExist()
        ui.onNodeWithText("重命名").assertDoesNotExist()
        ui.onNodeWithText("强调色").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("关于").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("PikPak 账户").performClick()
        ui.onNodeWithText("PikPak账户").performClick()
        assertEquals(pageStart, ui.onNodeWithText("PikPak账户").fetchSemanticsNode().boundsInRoot.left)
        ui.onNodeWithText("邮箱或用户名").assertIsDisplayed()
        ui.onNodeWithText("密码").assertIsDisplayed()
        ui.onNodeWithText("密码仅保留在本地").assertIsDisplayed()
        ui.onNodeWithText("使用 Google 继续").assertIsDisplayed()
        ui.onNodeWithText("PikPak 已连接").assertDoesNotExist()
        ui.onNodeWithText("尚未连接").assertDoesNotExist()
        ui.onNodeWithText("登录后自动恢复会话，密码不会保存在本机。").assertDoesNotExist()
        ui.onNodeWithText("仅使用 Google 登录的账号，请先在 PikPak 官方客户端设置密码。").assertDoesNotExist()
        ui.onNodeWithText("在浏览器中授权").assertDoesNotExist()
        capturePage("account-login.png", "登录 PikPak")
        ui.onNodeWithText("TMDB").assertDoesNotExist()
        ui.onNodeWithText("强调色").assertDoesNotExist()
        ui.onNodeWithText("关于").assertDoesNotExist()
        ui.onNodeWithContentDescription("PikPak 账户").performClick()
        ui.onNodeWithText("资源库").performClick()
        assertEquals(pageStart, ui.onNodeWithText("资源库").fetchSemanticsNode().boundsInRoot.left)
        ui.onNodeWithText("导航分类").assertIsDisplayed()
        fun titleSize(label: String): androidx.compose.ui.unit.TextUnit {
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(label).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single().layoutInput.style.fontSize
        }
        val moduleTitleSize = titleSize("导航分类")
        val moduleTitleStart = ui.onNodeWithText("导航分类").fetchSemanticsNode().boundsInRoot.left
        capturePage("library-management.png", "资源库")
        ui.onAllNodesWithText("电影").assertCountEquals(1)
        ui.onAllNodesWithText("编辑").assertCountEquals(app.view.categories.size)
        ui.onAllNodesWithText("操作").assertCountEquals(app.view.categories.size)
        ui.onAllNodesWithText("操作")[0].performClick()
        ui.onNodeWithText("扫描分类").assertExists()
        ui.onNodeWithText("隐藏分类").performClick()
        ui.onNodeWithText("已隐藏", substring = true).assertExists()
        ui.onNodeWithText("改名").assertDoesNotExist()
        ui.onNodeWithText("扫描全库").assertExists()
        ui.onNodeWithText("仅扫描视频").assertDoesNotExist()
        ui.onNodeWithText("重新刮削").assertExists()
        ui.onNodeWithText("合并电影系列").assertDoesNotExist()
        ui.onNode(hasScrollAction()).performScrollToNode(hasText("已添加来源"))
        assertEquals(moduleTitleSize, titleSize("网盘管理"))
        assertEquals(moduleTitleStart, ui.onNodeWithText("网盘管理").fetchSemanticsNode().boundsInRoot.left)
        assertTrue(titleSize("已添加来源").value < moduleTitleSize.value)
        ui.onNode(hasScrollAction()).performScrollToNode(hasText("网盘文件夹"))
        ui.onNodeWithText("网盘文件夹").assertIsDisplayed()
        ui.onNodeWithText("TMDB").assertDoesNotExist()
        ui.onNodeWithText("在浏览器中授权").assertDoesNotExist()
        ui.onNode(hasScrollAction()).performScrollToNode(hasText("打开PikPak账户"))
        ui.onNodeWithText("打开PikPak账户").performClick()
        ui.onNodeWithText("邮箱或用户名").assertIsDisplayed()
        ui.onNodeWithContentDescription("PikPak 账户").performClick()
        ui.onNodeWithText("设置").performClick()
        ui.onNodeWithText("TMDB").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("海报墙").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("合并电影系列").assertExists()
        ui.onNodeWithContentDescription("视频缓存时长上限").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(4f)) }
        ui.waitUntil { app.playbackCacheMinutes == 4 }
        ui.onNodeWithText("以视频码率 10 Mbps 为例，4 分钟约占 300 MB。", substring = true).assertExists()
        ui.onNodeWithText("在浏览器中授权").assertDoesNotExist()
    }

    @Test
    fun libraryActionsSitBesideThePageTitleAndFollowItsCategory() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
        val app = DesktopState(Files.createTempDirectory("pikex-nav-actions"), scope)
        val category = Category(1, "测试分类", LibraryKind.TV)
        ui.setContent {
            androidx.compose.runtime.DisposableEffect(app) {
                onDispose { app.close(); scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            }
            var page by remember { mutableStateOf(HOME) }
            PikexTheme(Color(0xFFFF8B57)) {
                Row {
                    Sidebar(listOf(category), page, false) { page = it }
                    Box(Modifier.weight(1f).testTag("browser")) {
                        HomeContent(app.tmdb, emptyList(), {}, { _, _ -> }, {},
                            category = category.takeUnless { page == HOME }, app = app)
                    }
                }
            }
        }
        // 固定标题与滚动列表同级，侧栏提示也可能显示同名文字。
        val browser = hasAnyAncestor(androidx.compose.ui.test.hasTestTag("browser"))
        fun checkHeader(title: String, scan: String, scrape: String): androidx.compose.ui.geometry.Offset {
            val heading = ui.onNode(hasText(title) and browser)
            val layouts = mutableListOf<TextLayoutResult>()
            heading.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(Color(0xFFFF8B57), layouts.single().layoutInput.style.color)
            val titleBounds = heading.fetchSemanticsNode().boundsInRoot
            val scanBounds = ui.onNode(hasContentDescription(scan) and browser)
                .assertIsDisplayed().assertIsNotEnabled().fetchSemanticsNode().boundsInRoot
            val scrapeBounds = ui.onNode(hasContentDescription(scrape) and browser)
                .assertIsDisplayed().assertIsNotEnabled().fetchSemanticsNode().boundsInRoot
            assertTrue(scanBounds.left >= titleBounds.right)
            assertTrue(scrapeBounds.left >= scanBounds.right)
            assertEquals(titleBounds.center.y, scanBounds.center.y, ui.density.density)
            return titleBounds.topLeft
        }
        val origin = checkHeader("首页", "扫描全库", "重新刮削 · 全库")
        ui.onNodeWithContentDescription("扫描分类 · 测试分类").assertDoesNotExist()
        ui.onNodeWithContentDescription("测试分类").performClick()
        assertEquals(origin, checkHeader("测试分类", "扫描分类 · 测试分类", "重新刮削 · 测试分类"))
        ui.onNodeWithContentDescription("扫描全库").assertDoesNotExist()
    }

    @Test
    fun sortArrowReversesTheSelectedRule() {
        val category = Category(1, "电影", LibraryKind.MOVIE)
        val works = listOf("Alpha" to 2024, "Zulu" to 2000).mapIndexed { index, (title, year) ->
            val name = "$title.mkv"
            IndexedVideo(Video("$index", name, "/电影/$name", parseName(name, emptyList(), LibraryKind.MOVIE)),
                setOf(category.id), index.toLong(), MatchState.MATCHED,
                Metadata(MetaId(MediaKind.MOVIE, index + 1), title, title, year, "", null), false, null, Watch())
        }.works()
        val tmdb = Tmdb(Files.createTempDirectory("pikex-sort-ui"))
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                HomeContent(tmdb, works, {}, { _, _ -> }, {}, listOf(category to works), category)
            }
        }
        fun assertFirst(title: String, second: String) {
            val firstBounds = ui.onNode(hasText(title) and hasClickAction()).fetchSemanticsNode().boundsInRoot
            val secondBounds = ui.onNode(hasText(second) and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertTrue(firstBounds.left < secondBounds.left)
        }
        val direction = ui.onNodeWithContentDescription("切换为升序")
        val rule = ui.onNodeWithText("入库时间")
        val slider = ui.onNodeWithContentDescription("海报大小")
        val ruleBounds = rule.fetchSemanticsNode().boundsInRoot
        val arrowBounds = direction.fetchSemanticsNode().boundsInRoot
        assertTrue(arrowBounds.right <= ruleBounds.left)
        assertTrue(ruleBounds.right < slider.fetchSemanticsNode().boundsInRoot.left)
        assertFirst("Zulu", "Alpha")
        direction.performClick()
        assertFirst("Alpha", "Zulu")
        rule.performClick()
        ui.onNodeWithText("片名").performClick()
        assertFirst("Alpha", "Zulu")
        val descending = ui.onNodeWithContentDescription("切换为降序")
        assertEquals(arrowBounds, descending.fetchSemanticsNode().boundsInRoot)
        descending.performClick()
        assertFirst("Zulu", "Alpha")
        ui.onNodeWithText("片名").performClick()
        ui.onNodeWithText("年份").performClick()
        assertFirst("Alpha", "Zulu")
        assertEquals(arrowBounds, direction.fetchSemanticsNode().boundsInRoot)
        ui.onNodeWithContentDescription("切换为升序").performClick()
        assertFirst("Zulu", "Alpha")
        ui.onNodeWithText("年份").performClick()
        rule.performClick()
        assertFirst("Alpha", "Zulu")
        assertEquals(arrowBounds, descending.fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun homeHidesEmptyContentCategories() {
        val cache = Files.createTempDirectory("pikex-empty-ui")
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                HomeContent(Tmdb(cache), emptyList(), {}, { _, _ -> }, {},
                    listOf(Category(1, "电影", LibraryKind.MOVIE) to emptyList(), Category(2, "动漫", LibraryKind.ANIME) to emptyList()))
            }
        }
        ui.onNodeWithText("电影").assertDoesNotExist()
        ui.onNodeWithText("动漫").assertDoesNotExist()
        ui.onNodeWithText("最近观看").assertDoesNotExist()
        ui.onNodeWithText("最近入库").assertDoesNotExist()
        ui.onNodeWithText("打开资源库").assertIsDisplayed()
    }

    @Test
    fun mouseClickDoesNotLeaveWindowButtonHighlighted() {
        var clicked = false
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                Column { WindowButton("按钮反馈", WindowGlyph.MAXIMIZE) { clicked = true } }
            }
        }
        val button = ui.onNodeWithContentDescription("按钮反馈")
        button.performMouseInput {
            moveTo(androidx.compose.ui.geometry.Offset(-20f, -20f))
            moveTo(center)
        }
        val hover = button.captureToImage().toPixelMap()[8, 20]
        val idleBackground = Color(0xFF1C1C1E)
        assertTrue(hover != idleBackground)
        button.performClick()
        assertTrue(clicked)
        assertEquals(idleBackground, button.captureToImage().toPixelMap()[8, 20])
    }

    @Test
    fun homeRowsOpenTheSelectedResumeFileAndDetails() {
        var runtimeProgress by mutableStateOf<ScanProgress?>(null)
        var runtimeLatency by mutableStateOf<String?>(null)
        val titles = listOf("沙丘", "星际穿越", "漫长的季节", "降临", "流浪地球", "千与千寻", "火星救援", "月球")
        val works = titles.mapIndexed { index, title ->
            val name = "$title (2021).mkv"
            IndexedVideo(Video("fixture-$index", name, "/Media/Movie/$title/$name", parseName(name, emptyList(), LibraryKind.MOVIE)),
                setOf(if (index < 3) 1L else if (index < 6) 2L else 3L), (100 - index).toLong(), MatchState.MATCHED,
                Metadata(MetaId(MediaKind.MOVIE, 100 + index), title, if (index == 0) "Dune" else title, 2021, "", null),
                false, null, if (index < 3) Watch(60_000, 6_000_000, index.toLong()) else Watch())
        }.works()
        val cache = Files.createTempDirectory("pikex-ui-posters")
        var played = ""
        var opened = ""
        var expanded by mutableStateOf(false)
        var selection by mutableStateOf<Category?>(null)
        var searchQuery by mutableStateOf("")
        val categories = listOf(Category(1, "电影", LibraryKind.MOVIE), Category(2, "剧集", LibraryKind.TV), Category(3, "动漫", LibraryKind.ANIME))
        val shelves = categories.map { source -> source to works.filter { work -> work.files.any { source.id in it.categories } } }
        val host = ui.runOnUiThread { androidx.compose.ui.awt.ComposeWindow() }
        val hostScope = object : WindowScope { override val window: java.awt.Window = host }
        val controls = WindowControls(WindowState())
        val mark = checkNotNull(DesktopState::class.java.getResourceAsStream("/pikex.png")).use { stream ->
            org.jetbrains.skia.Image.makeFromEncoded(stream.readBytes()).use { BitmapPainter(it.toComposeImageBitmap()) }
        }
        ui.setContent {
            androidx.compose.runtime.DisposableEffect(host) {
                onDispose { javax.swing.SwingUtilities.invokeLater { host.dispose() } }
            }
            PikexTheme(Color(0xFFFF8B57)) {
                WindowFrame(WindowPlacement.Floating) {
                    Column {
                        with(hostScope) {
                            TitleBar(mark, controls, {}, expanded, { expanded = !expanded },
                                query = searchQuery, search = { searchQuery = it },
                                scanProgress = runtimeProgress, driveLatencyLabel = runtimeLatency)
                        }
                        Box(Modifier.weight(1f)) {
                            BrowserNavigation(categories, selection?.id?.toString() ?: HOME, expanded,
                                open = { route -> selection = categories.find { it.id.toString() == route } }) {
                                HomeContent(Tmdb(cache), works, { opened = it.key }, { file, _ -> played = file }, {}, shelves, selection, searchQuery)
                            }
                        }
                    }
                }
            }
        }
        ui.onAllNodes(hasText("沙丘") and hasClickAction())[0].performClick()
        assertEquals("fixture-0", played)
        ui.onAllNodes(hasText("沙丘") and hasClickAction())[1].performClick()
        assertEquals(works.single { it.first.video.id == "fixture-0" }.key, opened)
        assertEquals(listOf("沙丘"), works.matching(" dUnE ").map(Work::title))
        val preview = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        Files.createDirectories(preview)
        val screen = ui.onNode(isRoot() and hasAnyDescendant(hasContentDescription("搜索媒体库")), useUnmergedTree = true)
        assertEquals(screen.fetchSemanticsNode().boundsInRoot.center.x, ui.onNodeWithContentDescription("搜索媒体库").fetchSemanticsNode().boundsInRoot.center.x)
        ui.onNodeWithText("网盘 123 ms").assertDoesNotExist()
        ui.runOnIdle { runtimeProgress = ScanProgress("媒体库", "正在准备扫描") }
        ui.onNodeWithText("正在准备扫描").assertIsDisplayed()
        ui.runOnIdle { runtimeProgress = ScanProgress("/Media", "正在扫描", directories = 2, videos = 3) }
        ui.onNodeWithText("扫描 2 目录 · 3 视频").assertIsDisplayed()
        ui.runOnIdle {
            runtimeProgress = ScanProgress("TMDB", "正在刮削", videos = 2, totalVideos = 8)
            runtimeLatency = "网盘 123 ms"
        }
        ui.onNodeWithText("刮削 2/8").assertIsDisplayed()
        val status = ui.onNodeWithText("网盘 123 ms").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val searchBounds = ui.onNodeWithContentDescription("搜索媒体库").fetchSemanticsNode().boundsInRoot
        assertTrue(status.left >= searchBounds.right)
        ui.runOnIdle { runtimeProgress = null; runtimeLatency = null }
        ui.onNodeWithText("搜索媒体库").assertDoesNotExist()
        ui.onNodeWithContentDescription("返回上一页").assertDoesNotExist()
        val navigationToggle = ui.onNodeWithContentDescription("展开导航栏", useUnmergedTree = true)
        navigationToggle.assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
        val home = ui.onNodeWithContentDescription("首页").fetchSemanticsNode().boundsInRoot
        assertEquals(home.left + 24 * ui.density.density, navigationToggle.fetchSemanticsNode().boundsInRoot.center.x)
        val logoLeft = ui.onNodeWithText("Pikex").fetchSemanticsNode().boundsInRoot.left - 54 * ui.density.density
        assertEquals(logoLeft + 7 * ui.density.density, ui.onNodeWithText("首页").fetchSemanticsNode().boundsInRoot.left,
            ui.density.density)
        ImageIO.write(screen.captureToImage().toAwtImage(), "png", preview.resolve("home-rail.png").toFile())
        ui.onNodeWithContentDescription("展开导航栏").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        ImageIO.write(screen.captureToImage().toAwtImage(), "png", preview.resolve("home-expanded.png").toFile())
        ui.onNodeWithContentDescription("收起导航栏").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        val before = ui.onAllNodes(hasText("沙丘") and hasClickAction())[1].fetchSemanticsNode().boundsInRoot.width
        ui.onNodeWithContentDescription("海报大小").performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(240f)) }
        assertTrue(ui.onAllNodes(hasText("沙丘") and hasClickAction())[1].fetchSemanticsNode().boundsInRoot.width > before)
        ui.onNodeWithContentDescription("下一组最近入库").assertDoesNotExist()
        ui.onNodeWithContentDescription("媒体浏览区").performScrollToNode(hasContentDescription("滚动最近入库"))
        ui.onNodeWithContentDescription("滚动最近入库").performMouseInput {
            moveTo(androidx.compose.ui.geometry.Offset(3f, height / 2f)); press()
            moveTo(androidx.compose.ui.geometry.Offset(width - 3f, height / 2f), delayMillis = 300); release()
        }
        ui.onNode(hasText("月球") and hasClickAction()).assertIsDisplayed()
        val feedId = ui.onNodeWithContentDescription("媒体浏览区").fetchSemanticsNode().id
        ui.onNodeWithContentDescription("电影").performClick()
        ui.onNodeWithText("3 项内容").assertIsDisplayed()
        ui.onNodeWithText("最近观看").assertDoesNotExist()
        ui.onNodeWithText("最近入库").assertDoesNotExist()
        ui.onNodeWithContentDescription("剧集").performClick()
        ui.onNodeWithText("3 项内容").assertIsDisplayed()
        ui.onNode(hasText("沙丘") and hasClickAction()).assertDoesNotExist()
        assertEquals(feedId, ui.onNodeWithContentDescription("媒体浏览区").fetchSemanticsNode().id)
        ui.onNodeWithContentDescription("首页").performClick()
        ui.onNodeWithContentDescription("媒体浏览区").performScrollToNode(hasText("动漫"))
        ui.onNodeWithText("动漫").assertIsDisplayed()
        assertEquals(feedId, ui.onNodeWithContentDescription("媒体浏览区").fetchSemanticsNode().id)
    }
}

class PlaybackVolumePreferenceTest {
    @Test fun latestVolumeSurvivesRestart() = kotlinx.coroutines.runBlocking {
        val home = java.nio.file.Files.createTempDirectory("pikex-playback-volume")
        val app = DesktopState(home, this)
        assertEquals(1f, app.playbackVolume)
        app.savePlaybackVolume(.75f)
        app.savePlaybackVolume(0f)
        app.savePlaybackVolume(Float.NaN)
        app.shutdown()
        DesktopState(home, this).use { assertEquals(0f, it.playbackVolume) }
    }
}

class WindowControlsTest {
    @Test fun immersiveKeepsTheResizedBoundsWhenTheVideoAspectChanges() {
        val state = WindowState(size = androidx.compose.ui.unit.DpSize(1100.dp, 720.dp))
        val controls = WindowControls(state)
        val resized = androidx.compose.ui.unit.DpSize(430.dp, 310.dp)
        controls.toggleImmersive()
        state.size = resized
        controls.exitImmersive()
        controls.updateVideoAspect(9f / 16f)
        controls.toggleImmersive()
        assertEquals(androidx.compose.ui.unit.DpSize(174.375.dp, 310.dp), state.size)
    }

    @Test fun proportionalResizeKeepsTheFixedCornerAndOnlyMovesTheNeededEdges() {
        val anchor = java.awt.Rectangle(100, 100, 400, 200)
        val topLeft = proportionalDragBounds(java.awt.Rectangle(65, 60, 445, 245), anchor, 4, 2f)
        assertEquals(java.awt.Rectangle(20, 60, 480, 240), topLeft)
        val left = proportionalDragBounds(java.awt.Rectangle(65, 100, 445, 200), anchor, 1, 2f)
        assertEquals(java.awt.Rectangle(65, 100, 435, 218), left)
        val bottomRight = proportionalDragBounds(java.awt.Rectangle(100, 100, 502, 240), anchor, 8, 2f)
        assertEquals(java.awt.Rectangle(100, 100, 502, 251), bottomRight)
        for (edge in 1..8) {
            val resized = proportionalDragBounds(java.awt.Rectangle(240, 170, 120, 60), anchor, edge, 2f, minimumHeight = 180)
            assertTrue(resized.height >= 180, "edge $edge minimum height")
            assertTrue(kotlin.math.abs(resized.width - resized.height * 2) <= 1, "edge $edge aspect ratio")
            assertEquals(if (edge in listOf(1, 4, 7)) anchor.x + anchor.width else anchor.x,
                if (edge in listOf(1, 4, 7)) resized.x + resized.width else resized.x, "edge $edge horizontal anchor")
            assertEquals(if (edge in 3..5) anchor.y + anchor.height else anchor.y,
                if (edge in 3..5) resized.y + resized.height else resized.y, "edge $edge vertical anchor")
        }
    }

    @Test fun captionExcludesTheSearchFieldAndClientArea() {
        val caption = WindowCaption().apply {
            brand = androidx.compose.ui.geometry.Rect(60f, 0f, 180f, 60f)
            blank = androidx.compose.ui.geometry.Rect(200f, 0f, 840f, 60f)
            search = androidx.compose.ui.geometry.Rect(330f, 12f, 670f, 48f)
        }
        assertTrue(caption.hit(100f, 30f))
        assertTrue(caption.hit(260f, 30f))
        assertFalse(caption.hit(500f, 30f))
        assertFalse(caption.hit(40f, 30f))
        assertFalse(caption.hit(100f, 90f))
    }

    @Test fun immersiveFitsTheVideoWhenItsAspectBecomesAvailable() {
        val originalSize = androidx.compose.ui.unit.DpSize(1100.dp, 720.dp)
        val state = WindowState(size = originalSize)
        val controls = WindowControls(state)
        controls.toggleImmersive()
        controls.updateVideoAspect(9f / 16f)
        assertEquals(androidx.compose.ui.unit.DpSize(202.5.dp, 360.dp), state.size)
        controls.updateVideoAspect(null)
        controls.toggleFullscreen()
        controls.toggleMaximized()
        assertEquals(WindowPlacement.Floating, state.placement)
        assertEquals(androidx.compose.ui.unit.DpSize(202.5.dp, 360.dp), state.size)
        controls.updateVideoAspect(2f)
        assertEquals(androidx.compose.ui.unit.DpSize(640.dp, 320.dp), state.size)
        controls.exitImmersive()
        assertEquals(originalSize, state.size)
    }

    @Test fun immersiveRestoresWindowSizePositionAndPlacement() {
        for (placement in listOf(WindowPlacement.Floating, WindowPlacement.Maximized)) {
            val size = androidx.compose.ui.unit.DpSize(1100.dp, 720.dp)
            val position = androidx.compose.ui.window.WindowPosition(80.dp, 60.dp)
            val state = WindowState(placement = placement, size = size, position = position)
            val controls = WindowControls(state)
            controls.toggleImmersive()
            assertTrue(controls.immersive)
            assertEquals(WindowPlacement.Floating, state.placement)
            assertEquals(androidx.compose.ui.unit.DpSize(640.dp, 360.dp), state.size)
            controls.toggleImmersive()
            assertFalse(controls.immersive)
            assertEquals(placement, state.placement)
            assertEquals(size, state.size)
            assertEquals(position, state.position)
        }
    }
    @Test
    fun dragKeepsItsLogicalAnchorAcrossDpiAndNegativeMonitorOrigins() {
        assertEquals(java.awt.Point(-995, 362), dragPosition(java.awt.Point(-800, 400), java.awt.Point(130, 25), 96, 144))
        assertEquals(java.awt.Point(244, 210), dragPosition(java.awt.Point(400, 240), java.awt.Point(130, 25), 120, 144))
        assertEquals(java.awt.Point(-130, -30), dragPosition(java.awt.Point(0, 0), java.awt.Point(195, 45), 144, 96))
    }

    @Test
    fun svgAssetsHaveOneConsistentCanvas() {
        val names = listOf("home", "movie", "tv", "anime", "library", "folder", "settings", "account", "menu", "search", "back", "close",
            "minimize", "maximize", "restore", "fullscreen", "fullscreen-exit", "play", "delete", "up", "refresh", "plus", "more", "eye", "eye-off", "chevron-left", "chevron-right", "chevron-down",
            "previous", "next", "windowed", "check")
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
        for (name in names) {
            val asset = checkNotNull(javaClass.getResourceAsStream("/icons/$name.svg"))
            val root = asset.use { parser.parse(it).documentElement }
            assertEquals("0 0 24 24", root.getAttribute("viewBox"), name)
            assertEquals("24", root.getAttribute("width"), name)
            assertEquals("24", root.getAttribute("height"), name)
        }
    }

    @Test
    fun fullscreenRestoresFloatingAndMaximizedPlacements() {
        for (placement in listOf(WindowPlacement.Floating, WindowPlacement.Maximized)) {
            val state = WindowState(placement = placement)
            val controls = WindowControls(state)
            controls.toggleFullscreen()
            assertEquals(WindowPlacement.Fullscreen, state.placement)
            controls.toggleMaximized()
            assertEquals(WindowPlacement.Fullscreen, state.placement)
            controls.toggleFullscreen()
            assertEquals(placement, state.placement)
            controls.exitFullscreen()
            assertEquals(placement, state.placement)
            assertFalse(state.isMinimized)
        }
    }
}
