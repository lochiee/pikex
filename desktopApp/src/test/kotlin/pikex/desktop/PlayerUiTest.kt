package pikex.desktop

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import org.junit.Rule
import org.openani.mediamp.features.AspectRatioMode
import pikex.library.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PlayerUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun episodeTitleShowsTheSeasonForMultiseasonSeries() {
        val title = "在地下城寻求邂逅是否搞错了什么"
        val info = Metadata(MetaId(MediaKind.TV, 1), title, title, null, "", null,
            seasons = listOf(SeasonMetadata(1), SeasonMetadata(5)))
        fun file(season: Int, name: String): IndexedVideo {
            val filename = "Series.S0${season}E03.mkv"
            val video = Video(filename, filename, "/Series/$filename", parseName(filename, emptyList(), LibraryKind.TV))
            return IndexedVideo(video, emptySet(), 0, MatchState.MATCHED, info, false, Episode(3, name, season = season), Watch())
        }
        val first = file(1, "神明之刃")
        val fifth = file(5, "集名")
        val work = Work("series", listOf(first, fifth))
        assertEquals("$title" + "1 · 3.神明之刃", work.episodePlaybackTitle(first))
        assertEquals("$title" + "5 · 3.集名", work.episodePlaybackTitle(fifth))
        val only = first.copy(metadata = info.copy(seasons = listOf(SeasonMetadata(1))))
        assertEquals("$title · 3.神明之刃", Work("single", listOf(only)).episodePlaybackTitle(only))
    }

    @Test fun downloadRateIsShownDuringLoadingAndHiddenAfterPlaybackResumes() {
        var state by mutableStateOf(PlayerSnapshot(ready = true, playing = true, buffering = true, loadingSpeed = "3.2 MB/s"))
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                PikoPlayerOverlay("测试电影", state, null, false, {}, {})
            }
        }
        ui.onNodeWithText("缓冲中").assertExists()
        ui.onNodeWithText("3.2 MB/s").assertExists()
        ui.runOnIdle { state = state.copy(buffering = false, loadingSpeed = null) }
        ui.onNodeWithText("3.2 MB/s").assertDoesNotExist()
    }

    @Test fun overlayControlsSeekVolumeSpeedTracksAndFullscreen() {
        var snapshot by mutableStateOf(PlayerSnapshot(position = 30_000, duration = 120_000, buffered = 60_000, ready = true,
            audio = listOf(PlayerTrack("1", "中文", true), PlayerTrack("2", "日语", false)),
            subtitles = listOf(PlayerTrack("3", "简体中文", true))))
        var selectedAudio = ""
        var selectedSubtitle: String? = "3"
        var fullscreen = false
        var quality by mutableStateOf(PlaybackQuality.Original)
        val choices = listOf(PlaybackQuality.Original, PlaybackQuality("1080", "1080p"), PlaybackQuality("720", "720p"))
        val actions = object : PlayerActions {
            override fun togglePlay() { snapshot = snapshot.copy(playing = !snapshot.playing) }
            override fun seek(position: Long) { snapshot = snapshot.copy(position = position) }
            override fun setVolume(value: Float) { snapshot = snapshot.copy(volume = value) }
            override fun setSpeed(value: Float) { snapshot = snapshot.copy(speed = value) }
            override fun setAspect(value: AspectRatioMode) { snapshot = snapshot.copy(aspect = value) }
            override fun selectAudio(id: String) { selectedAudio = id }
            override fun selectSubtitle(id: String?) { selectedSubtitle = id }
        }
        ui.setContent { PikexTheme(Color(0xFFFF8B57)) {
            Box(Modifier.fillMaxSize()) { Box(Modifier.width(780.dp)) {
            PikoPlayerOverlay("测试电影", snapshot, actions, fullscreen, { fullscreen = !fullscreen }, {},
                qualities = choices, quality = quality, selectQuality = { quality = it })
            } }
        } }
        ui.onNodeWithContentDescription("播放").performClick()
        assertTrue(snapshot.playing)
        ui.onNodeWithContentDescription("暂停").performClick()
        assertFalse(snapshot.playing)
        ui.onNodeWithContentDescription("前进 10 秒").assertDoesNotExist()
        ui.onNodeWithContentDescription("后退 10 秒").assertDoesNotExist()
        ui.onNodeWithTag("player-overlay").performKeyInput { pressKey(Key.DirectionRight) }
        assertEquals(40_000, snapshot.position)
        ui.onNodeWithTag("player-overlay").performKeyInput { pressKey(Key.DirectionLeft) }
        assertEquals(30_000, snapshot.position)
        ui.onNodeWithTag("player-overlay").performKeyInput { pressKey(Key.Spacebar) }
        assertTrue(snapshot.playing)
        ui.onNodeWithTag("player-overlay").performKeyInput { pressKey(Key.Spacebar); pressKey(Key.DirectionDown) }
        assertFalse(snapshot.playing)
        assertEquals(.95f, snapshot.volume, .001f)
        ui.onNodeWithTag("player-overlay").performKeyInput { pressKey(Key.DirectionUp) }
        assertEquals(1f, snapshot.volume, .001f)
        val slider = ui.onNodeWithContentDescription("播放进度")
        slider.performTouchInput {
            down(androidx.compose.ui.geometry.Offset(width * .25f, center.y))
            moveTo(androidx.compose.ui.geometry.Offset(width * .60f, center.y), delayMillis = 200)
        }
        ui.runOnIdle { snapshot = snapshot.copy(duration = 360_000) }
        slider.performTouchInput { up() }
        ui.waitUntil(3_000) { snapshot.position != 30_000L }
        assertTrue(snapshot.position in 69_000..75_000, "seek position was ${snapshot.position}")
        ui.onNodeWithContentDescription("音量").assertIsDisplayed()
        ui.onNodeWithContentDescription("静音切换").performClick()
        assertEquals(0f, snapshot.volume)
        ui.onNodeWithContentDescription("静音切换").performClick()
        assertEquals(1f, snapshot.volume)
        ui.onNodeWithContentDescription("音量").performMouseInput { moveTo(center); scroll(2f) }
        assertEquals(.9f, snapshot.volume, .001f)
        ui.onNodeWithContentDescription("视频画面").performMouseInput { moveTo(center); scroll(-1f) }
        assertEquals(.95f, snapshot.volume, .001f)
        ui.onNodeWithContentDescription("倍速").performClick()
        ui.onNodeWithText("1.5×").performClick()
        assertEquals(1.5f, snapshot.speed)
        ui.onNodeWithContentDescription("音轨").performClick()
        ui.onNodeWithText("日语").performClick()
        assertEquals("2", selectedAudio)
        ui.onNodeWithContentDescription("字幕").performClick()
        ui.onNodeWithText("关闭字幕").performClick()
        assertNull(selectedSubtitle)
        ui.onNodeWithContentDescription("播放设置").assertDoesNotExist()
        ui.onNodeWithText("硬件解码").assertDoesNotExist()
        ui.onNodeWithContentDescription("画质").performClick()
        ui.onNodeWithText("720p").performClick()
        assertEquals("720", quality.id)
        ui.onNodeWithContentDescription("画面填充").performClick()
        fun style(text: String): androidx.compose.ui.text.TextStyle {
            val results = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single().layoutInput.style
        }
        assertEquals(style("适应画面"), style("裁剪填充"))
        ui.onNodeWithText("裁剪填充").performClick()
        assertEquals(AspectRatioMode.CROP, snapshot.aspect)
        val top = ui.onNodeWithContentDescription("画面填充").fetchSemanticsNode().boundsInRoot
        val bottom = ui.onNodeWithContentDescription("画质").fetchSemanticsNode().boundsInRoot
        assertTrue(top.bottom < bottom.top)
        assertTrue(ui.onNodeWithContentDescription("全屏").fetchSemanticsNode().boundsInRoot.right <=
            ui.onNodeWithTag("player-overlay").fetchSemanticsNode().boundsInRoot.right)
        ui.onNodeWithContentDescription("全屏").performClick()
        assertTrue(fullscreen)
        val preview = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        Files.createDirectories(preview)
        ImageIO.write(ui.onNodeWithTag("player-overlay").captureToImage().toAwtImage(), "png", preview.resolve("player-controls.png").toFile())
        val volumeBounds = ui.onNodeWithContentDescription("音量").fetchSemanticsNode().boundsInRoot
        assertTrue(volumeBounds.width > volumeBounds.height * 2)
    }

    @Test fun returnCollapsesToMiniAndExpandsWithoutRecreatingThePlayer() {
        var minimized by mutableStateOf(false)
        var hasPlayback by mutableStateOf(true)
        var browsing by mutableStateOf("媒体库")
        var snapshot by mutableStateOf(PlayerSnapshot(ready = true, playing = true, position = 30_000, duration = 120_000))
        var starts = 0
        var releases = 0
        val actions = object : PlayerActions {
            override fun togglePlay() { snapshot = snapshot.copy(playing = !snapshot.playing) }
            override fun seek(position: Long) { snapshot = snapshot.copy(position = position) }
            override fun setVolume(value: Float) { snapshot = snapshot.copy(volume = value) }
            override fun setSpeed(value: Float) = Unit
            override fun setAspect(value: AspectRatioMode) = Unit
            override fun selectAudio(id: String) = Unit
            override fun selectSubtitle(id: String?) = Unit
        }
        ui.setContent { PikexTheme(Color(0xFFFF8B57)) {
            PlaybackLayout(hasPlayback, minimized, browser = {
                TextButton(onClick = { browsing = "设置" }) { Text(browsing) }
            }, player = {
                DisposableEffect(Unit) { starts++; onDispose { releases++ } }
                Box(Modifier.fillMaxSize()) {
                    PlayerViewport(minimized, { minimized = false }, videoAspect = 9f / 16f, video = {
                        Box(Modifier.fillMaxSize().testTag("video-viewport"))
                    }, miniControls = {
                        MiniPlayerControls("测试电影", snapshot, actions, { minimized = false }, { hasPlayback = false })
                    })
                    if (!minimized) PikoPlayerOverlay("测试电影", snapshot, actions, false, {}, { minimized = true })
                }
            })
        } }
        ui.onNodeWithText("媒体库").assertDoesNotExist()
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithContentDescription("迷你播放器").assertExists()
        val previewBounds = ui.onNodeWithTag("video-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(previewBounds.height * 9f / 16f, previewBounds.width, 1f)
        ui.onNodeWithContentDescription("展开播放器").assertDoesNotExist()
        assertTrue(snapshot.playing)
        assertEquals(30_000, snapshot.position)
        assertEquals(1, starts)
        assertEquals(0, releases)
        ui.onNodeWithText("媒体库").performClick()
        ui.onNodeWithText("设置").assertExists()
        ui.onNodeWithContentDescription("暂停").performClick()
        assertFalse(snapshot.playing)
        ui.onNodeWithContentDescription("音量").performMouseInput { moveTo(center); scroll(2f) }
        val preview = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        Files.createDirectories(preview)
        ImageIO.write(ui.onRoot().captureToImage().toAwtImage(), "png", preview.resolve("mini-player.png").toFile())
        assertEquals(.9f, snapshot.volume, .001f)
        ui.onNodeWithText("测试电影").performClick()
        ui.onNodeWithTag("player-overlay").assertExists()
        assertFalse(snapshot.playing)
        assertEquals(30_000, snapshot.position)
        assertEquals(1, starts)
        assertEquals(0, releases)
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithContentDescription("关闭播放").performClick()
        ui.onNodeWithContentDescription("迷你播放器").assertDoesNotExist()
        assertEquals(1, releases)
    }

    @Test fun immersiveModeShowsRestoreOnHover() {
        var immersive by mutableStateOf(false)
        var playing by mutableStateOf(false)
        var previous = false
        var next = false
        val actions = object : PlayerActions {
            override fun togglePlay() { playing = !playing }
            override fun seek(position: Long) = Unit
            override fun setVolume(value: Float) = Unit
            override fun setSpeed(value: Float) = Unit
            override fun setAspect(value: AspectRatioMode) = Unit
            override fun selectAudio(id: String) = Unit
            override fun selectSubtitle(id: String?) = Unit
        }
        ui.setContent { PikexTheme(Color(0xFFFF8B57)) {
            PikoPlayerOverlay("测试视频", PlayerSnapshot(ready = true, playing = playing), actions, false, {}, {},
                immersive = immersive, toggleImmersive = { immersive = !immersive },
                hasPrevious = true, hasNext = true, previous = { previous = true }, next = { next = true })
        } }
        ui.onNodeWithContentDescription("窗口化").performClick()
        ui.onNodeWithTag("player-overlay").performMouseInput { moveTo(center) }
        ui.onNodeWithText("测试视频").assertDoesNotExist()
        ui.onNodeWithContentDescription("播放进度").assertDoesNotExist()
        ui.onNodeWithContentDescription("画面填充").assertDoesNotExist()
        ui.onNodeWithContentDescription("播放").performClick()
        assertTrue(playing)
        ui.onNodeWithContentDescription("上一个").performClick()
        ui.onNodeWithContentDescription("下一个").performClick()
        assertTrue(previous && next)
        ui.waitUntil(7_000) {
            ui.mainClock.advanceTimeBy(500)
            ui.onAllNodesWithContentDescription("暂停").fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithContentDescription("暂停").assertDoesNotExist()
        ui.onNodeWithTag("player-overlay").performMouseInput {
            moveTo(androidx.compose.ui.geometry.Offset(-10f, -10f))
        }
        ui.onNodeWithContentDescription("退出窗口化").assertDoesNotExist()
        ui.onNodeWithTag("player-overlay").performMouseInput { moveTo(center) }
        ui.onNodeWithContentDescription("暂停").assertExists()
        ui.onNodeWithTag("player-overlay").performMouseInput {
            moveTo(androidx.compose.ui.geometry.Offset(-10f, -10f))
        }
        ui.onNodeWithContentDescription("暂停").assertDoesNotExist()
        ui.onNodeWithTag("player-overlay").performMouseInput { moveTo(center) }
        ui.onNodeWithContentDescription("退出窗口化").performClick()
        ui.onNodeWithText("测试视频").assertExists()
    }
}
