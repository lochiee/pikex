package pikex.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlinx.coroutines.*
import org.junit.Rule
import kotlin.test.*
import pikex.library.*
import pikex.platform.Tmdb

@OptIn(ExperimentalTestApi::class)
class LibraryPresentationTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun cancellingThePosterPickerKeepsTheEditorOpenAndReenablesSelection() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val app = DesktopState(Files.createTempDirectory("pikex-poster-picker"), scope)
        val work = Work("movie:501", listOf(entry("film", "Dune.mkv", LibraryKind.MOVIE, MediaKind.MOVIE)))
        val result = CompletableDeferred<Path?>()
        var closed = false
        ui.setContent {
            DisposableEffect(app) { onDispose { app.close(); scope.cancel() } }
            PikexTheme(Color(0xFFFF8B57)) {
                PosterDialog(app, work, null, emptyList(), pickImage = { result.await() }) { closed = true }
            }
        }
        val picker = ui.onNodeWithText("选择本地图片")
        picker.performClick().assertIsNotEnabled()
        result.complete(null)
        ui.waitUntil(5_000) { !picker.fetchSemanticsNode().config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) }
        picker.assertIsEnabled()
        assertFalse(closed)
    }

    @Test
    fun sidebarAddsCategoryWithoutLeavingTheSelectedResource() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val app = DesktopState(Files.createTempDirectory("pikex-category-ui"), scope)
        var adding by mutableStateOf(false)
        var selected by mutableStateOf(HOME)
        ui.setContent {
            DisposableEffect(app) { onDispose { app.close(); scope.cancel() } }
            PikexTheme(Color(0xFFFF8B57)) {
                Box(Modifier.fillMaxSize()) {
                    Sidebar(app.view.categories, selected, false, add = { adding = true }) { selected = it }
                    if (adding) CategoryDialog(null, { adding = false }) { name, type, scraper ->
                        app.saveCategory(null, name, type, scraper)
                        adding = false
                    }
                }
            }
        }
        ui.onNodeWithContentDescription("添加分类").performClick()
        ui.onNodeWithText("分类名称").performTextInput("纪录片")
        ui.onNodeWithText("保存").performClick()
        ui.waitUntil(5_000) { app.view.categories.any { it.name == "纪录片" } }
        assertEquals(HOME, selected)
        ui.onNodeWithContentDescription("首页").assertIsSelected()
        ui.onNodeWithContentDescription("纪录片").performClick().assertIsSelected()
        assertEquals(app.view.categories.single { it.name == "纪录片" }.id.toString(), selected)
    }

    @Test
    fun movieHasOnePlaybackEntryAndKeepsMatchingInMoreMenu() {
        val first = entry("movie-a", "Dune.2021.mkv", LibraryKind.MOVIE, MediaKind.MOVIE)
        val second = entry("movie-b", "Dune.2021.2160p.mkv", LibraryKind.MOVIE, MediaKind.MOVIE)
        val movie = Work("movie:501", listOf(
            first.copy(metadata = first.metadata!!.copy(genres = listOf("科幻"), runtimeMinutes = 118,
                credits = listOf(MediaCredit("测试演员", "角色甲")), castChecked = true)),
            second.copy(watch = Watch(60_000, 600_000, 9)),
        ))
        val tmdb = Tmdb(Files.createTempDirectory("pikex-movie-detail"))
        var played = ""
        var matching = false
        ui.setContent { PikexTheme(Color(0xFFFF8B57)) {
            DetailContent(tmdb, movie, {}, { file, _ -> played = file }, { matching = true },
                fileInfo = { id -> if (id == "movie-b") VideoFileInfo(2_048, "hevc") else null })
        } }
        ui.onNodeWithText("可用文件").assertDoesNotExist()
        ui.onNodeWithText("所有季").assertDoesNotExist()
        ui.onNodeWithText("修改匹配").assertDoesNotExist()
        ui.onNodeWithText("继续观看 · 01:00").performClick()
        assertEquals("movie-b", played)
        ui.onNodeWithText("118 分钟", substring = true).assertIsDisplayed()
        ui.onNodeWithText("科幻").assertIsDisplayed()
        val detail = ui.onNodeWithContentDescription("内容详情")
        detail.performScrollToIndex(4)
        ui.onNode(hasText("演员") and hasClickAction()).assertDoesNotExist()
        ui.onNodeWithText("测试演员").assertIsDisplayed()
        ui.onNodeWithText("文件信息").assertIsDisplayed()
        ui.onNodeWithText("2.0 KiB · HEVC").assertIsDisplayed()
        detail.performScrollToIndex(0)
        snapshot("detail-movie.png")
        ui.onNodeWithContentDescription("更多操作").performClick()
        ui.onNodeWithText("修改匹配").performClick()
        assertTrue(matching)
    }

    @Test
    fun collectionOpensOnePosterPerFilmBeforePlayback() {
        val collection = MovieCollection(14, "沙丘系列", null, null)
        val first = entry("part-1", "Dune.mkv", LibraryKind.MOVIE, MediaKind.MOVIE).let {
            it.copy(metadata = it.metadata!!.copy(collection = collection))
        }
        val second = entry("part-2", "Dune.Part.Two.mkv", LibraryKind.MOVIE, MediaKind.MOVIE).let {
            it.copy(metadata = it.metadata!!.copy(key = MetaId(MediaKind.MOVIE, 502), title = "沙丘 第二部", collection = collection))
        }
        val work = listOf(first, second).works(mergeMovies = true).single()
        val tmdb = Tmdb(Files.createTempDirectory("pikex-collection-detail"))
        var selected by mutableStateOf<Work?>(null)
        var played = ""
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                val movie = selected
                if (movie == null) CollectionPage(tmdb, work, work.movies(), {}) { selected = it }
                else DetailContent(tmdb, movie, { selected = null }, { file, _ -> played = file }, {})
            }
        }
        ui.onNodeWithText("沙丘系列").assertIsDisplayed()
        ui.onNodeWithText("播放").assertDoesNotExist()
        ui.onNode(hasText("沙丘 第二部") and hasClickAction()).performClick()
        assertEquals("", played)
        ui.onNodeWithText("播放").performClick()
        assertEquals("part-2", played)
        ui.onNodeWithText("返回").performClick()
        ui.onNode(hasText("沙丘") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun seasonsOpenHorizontalEpisodesAndUncertainFilesStayPlayable() {
        val secondSeason = entry("s2e1", "Show.S02E01.mkv")
        val files = listOf(
            entry("s1e1", "Show.S01E01.mkv"), entry("s1e2", "Show.S01E02.mkv"),
            secondSeason.copy(episode = secondSeason.episode!!.copy(runtimeMinutes = 46)),
            entry("s2e2", "Show.S02E02.mkv").copy(watch = Watch(60_000, 600_000, 10)),
            entry("unknown", "unconfirmed.mkv").let { it.copy(video = it.video.copy(parsed = it.video.parsed.copy(season = null, episode = null))) },
        )
        val work = Work("tv:501", files)
        val tmdb = Tmdb(Files.createTempDirectory("pikex-series-detail"))
        var played = ""
        var returned = false
        val inspected = mutableListOf<String>()
        ui.setContent { PikexTheme(Color(0xFFFF8B57)) {
            DetailContent(tmdb, work, { returned = true }, { file, _ -> played = file }, {}, fileInfo = { file ->
                inspected.add(file)
                VideoFileInfo(2_048, "hevc")
            })
        } }
        ui.onNodeWithText("文件信息").assertDoesNotExist()
        assertTrue(inspected.isEmpty())
        ui.onNodeWithText("继续观看 · 01:00").performClick()
        assertEquals("s2e2", played)
        ui.onNodeWithContentDescription("内容详情").performScrollToNode(hasText("第 2 季"))
        snapshot("detail-seasons.png")
        ui.onNode(hasText("第 2 季") and hasClickAction()).performClick()
        ui.onNodeWithContentDescription("内容详情").performScrollToNode(hasText("1. s2e1 标题"))
        ui.onNodeWithText("46 分钟").assertIsDisplayed()
        ui.onNodeWithText("1. s1e1 标题").assertDoesNotExist()
        assertTrue(ui.onAllNodesWithContentDescription("分集封面", useUnmergedTree = true).fetchSemanticsNodes().size >= 2)
        ui.onNode(hasText("1. s2e1 标题") and hasClickAction()).performClick()
        assertEquals("s2e1", played)
        snapshot("detail-episodes.png")
        ui.onNodeWithContentDescription("内容详情").performScrollToIndex(3)
        ui.onNodeWithText("文件信息").assertIsDisplayed()
        ui.onNodeWithText("Show.S02E01.mkv").assertIsDisplayed()
        ui.onNodeWithText("Show.S02E02.mkv").assertDoesNotExist()
        assertEquals(listOf("s2e1"), inspected)
        ui.onNodeWithContentDescription("内容详情").performScrollToNode(hasText("所有季"))
        ui.onNode(hasText("所有季") and hasClickAction()).performClick()
        ui.onNodeWithContentDescription("内容详情").performScrollToNode(hasText("第 1 季"))
        ui.onNode(hasText("第 1 季") and hasClickAction()).performClick()
        ui.onNodeWithContentDescription("内容详情").performScrollToNode(hasText("第 3 集"))
        ui.onNode(hasText("第 3 集") and hasClickAction()).performClick()
        assertEquals("unknown", played)
        ui.onNodeWithText("待确认集数").assertDoesNotExist()
        ui.onNodeWithContentDescription("内容详情").performScrollToNode(hasText("所有季"))
        ui.onNode(hasText("所有季") and hasClickAction()).performClick()
        assertFalse(returned)
        ui.onNodeWithText("返回").performClick()
        assertTrue(returned)
    }

    @Test
    fun primaryPosterUsesTheFirstAvailableRegularSeasonAndRespectsManualArtwork() {
        val first = entry("s1", "Show.S01E01.mkv").copy(seasonPoster = "/one.jpg")
        val second = entry("s2", "Show.S02E01.mkv").copy(seasonPoster = "/two.jpg")
        val special = entry("s0", "Show.S00E01.mkv").copy(seasonPoster = "/special.jpg")
        assertEquals("/two.jpg", Work("tv:501", listOf(second)).primaryPoster())
        assertEquals("/one.jpg", Work("tv:501", listOf(special, second, first)).primaryPoster())
        assertEquals("local:custom", Work("tv:501", listOf(first.copy(manualPoster = "local:custom"), second)).primaryPoster())
    }

    @Test
    fun singleSeasonShowsEpisodesDirectly() {
        val work = Work("tv:501", listOf(entry("s1e1", "Show.S01E01.mkv"), entry("s1e2", "Show.S01E02.mkv")))
        val tmdb = Tmdb(Files.createTempDirectory("pikex-single-season"))
        ui.setContent { PikexTheme(Color(0xFFFF8B57)) { DetailContent(tmdb, work, {}, { _, _ -> }, {}) } }
        ui.onNodeWithText("所有季").assertDoesNotExist()
        ui.onNodeWithContentDescription("内容详情").performScrollToNode(hasText("1. s1e1 标题"))
        ui.onNode(hasText("1. s1e1 标题") and hasClickAction()).assertIsDisplayed()
    }

    @Test fun posterCatalogPreservesOverlappingHiddenAndUncategorizedMemberships() {
        val categories = listOf(Category(3, "A", null), Category(2, "hidden", null, hidden = true), Category(1, "B", null))
        val files = listOf(
            entry("1", "Series.S01E01.mkv").copy(categories = setOf(1, 2, 3), watch = Watch(6000, 50000, -8)),
            entry("2", "Series.S01E02.mkv").copy(categories = setOf(2), added = 20),
            entry("3", "Series.S01E03.mkv").copy(categories = emptySet(), added = 10, watch = Watch(6000, 50000, 6)),
        )
        val (wall, shelves) = LibraryView(videos = files, categories = categories).posterCatalog(false)
        assertEquals(listOf(files[0], files[2]), wall.single().files)
        assertEquals(10L, wall.single().added)
        assertEquals(files[0], wall.single().resume)
        assertEquals(listOf(3L, 1L), shelves.map { it.first.id })
        shelves.forEach { assertEquals(listOf(files[0]), it.second.single().files) }
    }

    @Test fun seasonTotalsCountEpisodesRatherThanDuplicateFiles() {
        val files = (1..10).map { entry("e$it", "Show.S01E${it.toString().padStart(2, '0')}.mkv") }
        assertEquals("10集", episodeCountLabel(files + files.first().copy(video = files.first().video.copy(id = "duplicate"))))
        assertEquals("10集", episodeCountLabel(files.map { it.copy(seasonEpisodeCount = 13) }))
    }

    @Test fun episodeTitleCannotComeFromAnotherSeason() {
        val file = entry("s2e1", "Show.S02E01.mkv").copy(episode = Episode(1, "错误的第一季标题", "", season = 1))
        val work = Work("tv:501", listOf(file))
        val tmdb = Tmdb(Files.createTempDirectory("pikex-episode-season"))
        ui.setContent { PikexTheme(Color(0xFFFF8B57)) { DetailContent(tmdb, work, {}, { _, _ -> }, {}) } }
        ui.onNodeWithContentDescription("内容详情").performScrollToNode(hasText("第 1 集"))
        ui.onNode(hasText("第 1 集") and hasClickAction()).assertIsDisplayed()
        ui.onNodeWithText("错误的第一季标题").assertDoesNotExist()
        ui.onNodeWithText("第 2 季").assertExists()
    }

    @Test fun manualSeasonUsesRemoteNumberForItsLabelAndOrder() {
        val third = entry("custom", "Show.S01E01.mkv").let {
            it.copy(video = it.video.copy(path = "/Show/测试季/Show - 01.mkv",
                parsed = it.video.parsed.copy(original = "Show")),
                manualSeason = 3, episode = Episode(1, "第三季首集", season = 3))
        }
        val work = Work("tv:501", listOf(third, entry("s0", "Show.S00E01.mkv"), entry("s4", "Show.S04E01.mkv"),
            entry("s2", "Show.S02E01.mkv"), entry("s1", "Show.S01E01.mkv")))
        assertEquals(listOf("第 1 季", "第 2 季", "第 3 季", "第 4 季", "特别篇"),
            work.filesBySeason().map { (season, files) -> seasonLabel(season, files) })
    }

    private fun snapshot(name: String) {
        val directory = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        Files.createDirectories(directory)
        ImageIO.write(ui.onNodeWithContentDescription("内容详情").captureToImage().toAwtImage(), "png", directory.resolve(name).toFile())
    }

    private fun entry(id: String, name: String, kind: LibraryKind = LibraryKind.TV, media: MediaKind = MediaKind.TV): IndexedVideo {
        val parsed = parseName(name, emptyList(), kind)
        return IndexedVideo(Video(id, name, "/fixtures/$name", parsed), setOf(1), 1, MatchState.MATCHED,
            Metadata(MetaId(media, 501), if (media == MediaKind.MOVIE) "沙丘" else "测试剧集", "", 2021,
                "一段用于检查详情页布局的内容简介。", null), false,
            if (media == MediaKind.TV) Episode(parsed.episode ?: 0, "$id 标题", "分集简介") else null, Watch())
    }
}

class PosterPreferenceTest {
    @Test
    fun posterSizeAndTitleBarLatencyPreferencesSurviveRestart() = runBlocking {
        val home = Files.createTempDirectory("pikex-poster-preference")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val first = DesktopState(home, scope)
        try {
            assertTrue(first.showDriveLatency)
            first.setShowDriveLatency(false).join()
            first.setPosterSize(220f).join()
            first.setPosterSize(Float.NaN).join()
            assertEquals(220f, first.posterSize)
        } finally { first.shutdown(); scope.cancel() }
        val nextScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val next = DesktopState(home, nextScope)
        try {
            assertFalse(next.showDriveLatency)
            assertEquals(220f, next.posterSize)
            next.setPosterSize(999f).join()
            assertEquals(240f, next.posterSize)
        } finally { next.shutdown(); nextScope.cancel() }
    }
}
