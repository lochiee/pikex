package pikex.library

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.SQLiteConnection
import java.io.IOException
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import pikex.playback.PlayerFailure
import pikex.playback.PlayerSession
import pikex.playback.PlaybackTransport
import pikex.playback.StreamIssue
import pikex.playback.playWithRefresh

class LibraryTest {
    @Test fun manualSeasonAppliesToOnlyTheSelectedLocalFiles() {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val source = Source("series", "/Series")
            val files = (1..2).map { number ->
                val name = if (number == 1) "Series.S01E01.mkv" else "Series - 02.mkv"
                val parsed = parseName(name, emptyList(), LibraryKind.TV).copy(season = 1)
                Video("$number", name, "/Series/$name", parsed)
            }
            store.saveSource("account", source)
            repeat(2) { round ->
                val batch = store.beginScan("account", source)
                store.stage(batch, files)
                store.commitScan("account", source, source.path, batch)
                if (round == 0) {
                    store.bind("account", files, record(MediaKind.TV, 1, "Series", null))
                    store.saveSeason(MetaId(MediaKind.TV, 1), 1, SeasonDetails(listOf(Episode(1, "第一季"))))
                    store.bind("account", files, record(MediaKind.TV, 2, "Other series", null), 3, setOf("2"))
                    store.saveSeason(MetaId(MediaKind.TV, 2), 3, SeasonDetails(listOf(Episode(2, "第三季"))))
                }
                val indexed = store.videos("account").associateBy { it.video.id }
                assertEquals(1, indexed.getValue("1").video.parsed.season)
                assertEquals(1, indexed.getValue("2").video.parsed.season)
                assertEquals("第一季", indexed.getValue("1").episode?.title)
                assertEquals("第三季", indexed.getValue("2").episode?.title)
                assertEquals(3, indexed.getValue("2").manualSeason)
                assertTrue(indexed.values.all { it.metadata?.key == MetaId(MediaKind.TV, 1) })
                assertTrue(indexed.values.all { it.manual })
            }
        }
    }
    @Test fun televisionSubfoldersUseTheSelectedShowRoot() {
        val root = Folder("show", "示例节目")
        val files = listOf("第一部 职场篇", "第二部 旅行篇").mapIndexed { index, name ->
            parseName("E01.mkv", listOf(root, Folder("part-$index", name)), null, MediaKind.TV,
                sourceFolderId = root.id)
        }
        assertEquals(listOf("示例节目", "示例节目"), files.map { it.title })
        assertEquals(listOf("folder:show", "folder:show"), files.map { it.localKey })
    }
    @Test
    fun clearingScrapeCacheResetsOnlySelectedFilesUntilTheWholeLibraryIsCleared() {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val source = Source("movies", "/Movies")
            val files = (1..2).map { id ->
                val name = "Sample $id.mkv"
                Video("$id", name, "/Movies/$name", parseName(name, emptyList(), null, MediaKind.MOVIE))
            }
            store.saveSource("account", source)
            val batch = store.beginScan("account", source)
            store.stage(batch, files)
            store.commitScan("account", source, source.path, batch)
            val first = record(MediaKind.MOVIE, 1, "First", null).copy(poster = "/first.jpg")
            val second = record(MediaKind.MOVIE, 2, "Second", null).copy(poster = "/second.jpg")
            store.bind("account", listOf(files.first()), first)
            store.match("account", listOf(files.last()), MatchState.MATCHED, second)
            store.saveWatch("account", "1", 12_000, 90_000)

            assertEquals(setOf("/first.jpg"), store.clearScrapeCache("account", listOf(files.first())))
            val remaining = store.videos("account").associateBy { it.video.id }
            assertEquals(MatchState.PENDING, remaining["1"]?.state)
            assertNull(remaining["1"]?.metadata)
            assertEquals(12_000L, remaining["1"]?.watch?.position)
            assertEquals(second.key, remaining["2"]?.metadata?.key)
            store.clearScrapeCache(null, null)
            assertTrue(store.videos("account").all { it.metadata == null && it.state == MatchState.PENDING })
        }
    }

    @Test
    fun javCategoryUsesItsOwnProviderAndStoresItsSeries() = runTest {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            store.saveCategory(null, "番号库", MediaKind.MOVIE, Scraper.JAV)
            val category = store.categories().single { it.scraper == Scraper.JAV }
            val source = Source("jav", "/番号库", category)
            store.saveSource("account", source)
            assertEquals(Scraper.JAV, store.sources("account").single().category?.scraper)
            val names = listOf("SSIS-001.mkv", "SSIS-002.mkv")
            val videos = names.map { name ->
                Video(name, name, "/番号库/$name", parseName(name, listOf(Folder("jav", "番号库")), null, MediaKind.MOVIE))
            }
            val batch = store.beginScan("account", source)
            store.stage(batch, videos)
            store.commitScan("account", source, source.path, batch)
            val tmdb = object : MetadataProvider by FixtureMetadata() {
                override suspend fun search(kind: MediaKind, title: String, year: Int?): List<Metadata> =
                    error("JAV 番号不应发送给 TMDB")
            }
            val jav = object : MetadataProvider by FixtureMetadata() {
                override suspend fun search(kind: MediaKind, title: String, year: Int?): List<Metadata> =
                    listOf(Metadata(MetaId(kind, 0, title), title, title, 2021, "", null,
                        collection = MovieCollection(0, "测试系列", null, null, "example-series"), collectionChecked = true))
            }
            LibraryService(FixtureDrive(), store, tmdb, jav) { "失败" }.scrape("account").toList()
            val works = store.videos("account").works(mergeMovies = true)
            assertEquals("测试系列", works.single().collection?.title)
            assertEquals(setOf("SSIS-001", "SSIS-002"), works.single().movies().map { it.title }.toSet())
        }
    }

    @Test
    fun tvScrapeSearchesTheWorkFolderAndUsesTheFirstRankedResult() = runTest {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val source = Source("shows", "/收藏/我的电视剧")
            val folders = listOf(Folder("root", "收藏"), Folder("shows", "我的电视剧"),
                Folder("show", "示例剧集 (2024)"), Folder("quality", "2160p"))
            val fileName = "网盘原始文件.S02E01.mkv"
            val parsed = parseName(fileName, folders, null, MediaKind.TV)
            assertEquals("示例剧集", parsed.title)
            assertEquals("示例剧集", parseName("正片.mkv", folders, null, MediaKind.TV).title)
            val video = Video("ep", fileName, "${source.path}/示例剧集 (2024)/2160p/$fileName", parsed)
            store.saveSource("account", source)
            val batch = store.beginScan("account", source)
            store.stage(batch, listOf(video))
            store.commitScan("account", source, source.path, batch)

            val first = record(MediaKind.TV, 80, "示例剧集：别名", 2023).copy(seasons = listOf(SeasonMetadata(1)))
            val second = record(MediaKind.TV, 81, "示例剧集", 2024).copy(seasons = listOf(SeasonMetadata(2)))
            val searches = mutableListOf<Triple<MediaKind, String, Int?>>()
            val provider = object : MetadataProvider by FixtureMetadata() {
                override suspend fun search(kind: MediaKind, title: String, year: Int?): List<Metadata> {
                    searches.add(Triple(kind, title, year))
                    return if (year == null) listOf(first, second) else emptyList()
                }
                override suspend fun details(key: MetaId): Metadata = listOf(first, second).single { it.key == key }
            }
            LibraryService(FixtureDrive(), store, provider) { "失败" }
                .scrape("account", replaceMetadata = true).toList()
            assertEquals(listOf(Triple(MediaKind.TV, "示例剧集", 2024), Triple(MediaKind.TV, "示例剧集", null)), searches)
            assertEquals(first.key, store.videos("account").single().metadata?.key)
        }
    }

    @Test
    fun categoryScanAndRescrapeLeaveOtherCategoriesAlone() = runTest {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val drive = FixtureDrive()
            val service = LibraryService(drive, store, FixtureMetadata()) { "失败" }
            val source = Source("media", "/Media")
            val anime = store.categories().single { it.kind == LibraryKind.ANIME }
            store.saveSource("account", source)
            service.scan("account", listOf(source), anime).toList()
            assertEquals(setOf("frieren", "unknown"), store.videos("account").map { it.video.id }.toSet())
            service.scan("account", listOf(source)).toList()
            drive.removeMovie = true
            service.scan("account", listOf(source), anime).toList()
            service.scrape("account", replaceMetadata = true, categoryId = anime.id).toList()
            val videos = store.videos("account").associateBy { it.video.id }
            assertEquals(MatchState.PENDING, videos.getValue("dune").state)
            assertEquals(MatchState.PENDING, videos.getValue("breaking").state)
            assertEquals(MatchState.MATCHED, videos.getValue("frieren").state)
        }
    }

    @Test
    fun namedSecondSeasonUsesSeasonDetailsAndMapsCumulativeEpisodeNumbers() = runTest {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val source = Source("anime", "/动漫")
            val parsed = parseName("[Group] 葬送的芙莉莲 [29][1080p].mkv",
                listOf(Folder("anime", "动漫"), Folder("season", "葬送的芙莉莲第二季")), null)
            assertEquals("葬送的芙莉莲", parsed.title)
            assertEquals(2 to 29, parsed.season to parsed.episode)
            val video = Video("ep", "29.mkv", "/动漫/葬送的芙莉莲第二季/29.mkv", parsed)
            store.saveSource("account", source)
            val batch = store.beginScan("account", source)
            store.stage(batch, listOf(video))
            store.commitScan("account", source, source.path, batch)
            val tmdb = FixtureMetadata()
            val provider = object : MetadataProvider by tmdb {
                override suspend fun details(key: MetaId) = tmdb.details(key).copy(
                    seasons = listOf(SeasonMetadata(1, episodeCount = 28), SeasonMetadata(2, episodeCount = 10)))
                override suspend fun seasonDetails(key: MetaId, number: Int): SeasonDetails {
                    assertEquals(2, number)
                    return SeasonDetails(listOf(Episode(1, "第二季首集", season = 2)), "/season-two.jpg")
                }
            }
            LibraryService(FixtureDrive(), store, provider) { "失败" }
                .scrape("account", replaceMetadata = true).toList()
            val entry = store.videos("account").single()
            assertEquals(MatchState.MATCHED, entry.state)
            assertEquals("第二季首集", entry.episode?.title)
            assertEquals("/season-two.jpg", entry.seasonPoster)
        }
    }

    @Test
    fun rescrapeReplacesTmdbRecordsWithoutReadingTheDriveOrDroppingUserData() = runTest {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val fixture = FixtureDrive()
            var driveAvailable = true
            val drive = object : Drive by fixture {
                override suspend fun folder(id: String): Folder {
                    check(driveAvailable)
                    return fixture.folder(id)
                }
                override suspend fun list(parentId: String, pageToken: String?): CloudPage {
                    check(driveAvailable)
                    return fixture.list(parentId, pageToken)
                }
            }
            val tmdb = FixtureMetadata()
            var revision = 1
            var searches = 0
            val provider = object : MetadataProvider by tmdb {
                override suspend fun search(kind: MediaKind, title: String, year: Int?): List<Metadata> {
                    searches++
                    if (revision == 0) throw IOException("fixture offline")
                    if (revision == 2 && title == "Dune") return emptyList()
                    return tmdb.search(kind, title, year)
                }
                override suspend fun details(key: MetaId): Metadata = tmdb.details(key).let {
                    if (revision == 0) throw IOException("fixture offline")
                    if (revision == 1) it.copy(overview = "旧简介", poster = "/old.jpg")
                    else it.copy(title = "新标题")
                }
                override suspend fun seasonDetails(key: MetaId, number: Int): SeasonDetails =
                    if (revision == 1) tmdb.seasonDetails(key, number)
                    else SeasonDetails(listOf(Episode(3, "新集名", season = number)))
            }
            val service = LibraryService(drive, store, provider) { "失败" }
            val source = Source("media", "/Media")
            store.saveSource("account", source)
            service.scan("account", listOf(source)).toList()
            assertEquals(0, searches)
            assertTrue(store.videos("account").all { it.state == MatchState.PENDING })
            driveAvailable = false
            service.scrape("account").toList()
            val show = store.videos("account").single { it.video.id == "breaking" }
            val showKey = assertNotNull(show.metadata).key
            service.bind("account", listOf(show.video), showKey)
            store.setManualPoster("account", listOf(show.video), season = true, path = "local:custom")
            store.saveWatch("account", show.video.id, 30_000, 120_000)
            store.saveWatch("account", "dune", 20_000, 100_000)

            revision = 0
            assertTrue(service.scrape("account", replaceMetadata = true).toList().any { it.error != null })
            assertEquals("/old.jpg", store.videos("account").single { it.video.id == "dune" }.metadata?.poster)

            revision = 2
            assertFalse(service.scrape("account", replaceMetadata = true).toList().any { it.error != null })
            val refreshed = store.videos("account").associateBy { it.video.id }
            val updated = refreshed.getValue("breaking")
            assertEquals(showKey, updated.metadata?.key)
            assertEquals("新标题", updated.metadata?.title)
            assertEquals("", updated.metadata?.overview)
            assertNull(updated.metadata?.poster)
            assertNull(updated.seasonPoster)
            assertEquals("新集名", updated.episode?.title)
            assertNull(updated.episode?.still)
            assertTrue(updated.manual)
            assertEquals("local:custom", updated.manualSeasonPoster)
            assertEquals(30_000L, updated.watch.position)
            assertEquals(MatchState.REVIEW, refreshed.getValue("dune").state)
            assertNull(refreshed.getValue("dune").metadata)
            assertEquals(20_000L, refreshed.getValue("dune").watch.position)
        }
    }

    @Test
    fun detectsTypesFromDirectoryEvidenceAndMergesOnlyRelatedMoviesOnRequest() {
        val folders = listOf(Folder("root", "收藏"), Folder("dune", "Dune (2021)", "root"))
        val movie = parseName("source.1920x1080.mkv", folders, null)
        assertEquals("Dune", movie.title)
        assertEquals(2021, movie.year)
        assertNull(movie.episode)
        assertEquals(listOf(MediaKind.MOVIE), parseName("S01E02.mkv", folders, null, MediaKind.MOVIE).candidates)
        val show = parseName("Breaking.Bad.S01E03.mkv", listOf(Folder("show", "Breaking Bad"), Folder("s2", "第二季")), null)
        assertEquals(listOf(MediaKind.TV), show.candidates)
        assertEquals(2 to 3, show.season to show.episode)
        val numbered = parseName("02.mkv", listOf(Folder("series", "示例剧集")), null, numberedSeries = true)
        assertEquals(1 to 2, numbered.season to numbered.episode)
        assertEquals("Alien", parseName("Alien.mkv", folders, null, singleVideoFolder = false).title)

        val collection = MovieCollection(5, "沙丘系列", "/collection.jpg", null)
        fun item(id: Int, year: Int, group: MovieCollection?) = IndexedVideo(
            Video(id.toString(), "source.mkv", "/films/$id/source.mkv", movie.copy(localKey = "folder:$id")),
            emptySet(), 0, MatchState.MATCHED, record(MediaKind.MOVIE, id, "沙丘 $id", year).copy(collection = group),
            false, null, Watch(),
        )
        val files = listOf(item(2, 2024, collection), item(1, 2021, collection), item(3, 2021, null))
        assertEquals(3, files.works().size)
        val merged = files.works(mergeMovies = true)
        assertEquals(2, merged.size)
        val franchise = merged.single { it.collection != null }
        assertEquals("沙丘系列", franchise.title)
        assertEquals(listOf("1", "2"), franchise.files.map { it.video.id })
    }

    @Test
    fun categoryTypeMigratesAndAppliesToAssociatedSourceAfterRescan() = runTest {
        val db = Files.createTempFile("pikex-types", ".sqlite")
        val driver = BundledSQLiteDriver()
        try {
            LibraryStore(driver.open(db.toString())).use { store -> store.saveCategory(null, "自定义") }
            driver.open(db.toString()).use { connection ->
                makeLegacyMetadataTables(connection)
                connection.prepare("ALTER TABLE categories DROP COLUMN media_type").use { it.step() }
                connection.prepare("PRAGMA user_version = 1").use { it.step() }
            }
            LibraryStore(driver.open(db.toString())).use { store ->
                assertEquals(MediaKind.MOVIE, store.categories().first { it.name == "电影" }.mediaType)
                val custom = store.categories().first { it.name == "自定义" }
                assertNull(custom.mediaType)
                store.saveSource("account", Source("dune-dir", "/Media/Movie/Dune (2021)", custom))
                store.saveCategory(custom.id, custom.name, MediaKind.TV)
                val sources = store.sources("account")
                assertEquals(MediaKind.TV, sources.single().category?.mediaType)
                val service = LibraryService(FixtureDrive(), store, FixtureMetadata()) { "失败" }
                service.scan("account", sources).toList()
                val video = store.videos("account").single().video
                assertEquals(listOf(MediaKind.TV), video.parsed.candidates)
                assertNull(store.videoInfo("account", video.id))
            }
        } finally { Files.deleteIfExists(db) }
    }

    @Test
    fun v5CastBackfillPreservesTheWorkAndUpdatesLegacyCreditsOnlyOnce() = runTest {
        val db = Files.createTempFile("pikex-cast-backfill", ".sqlite")
        val driver = BundledSQLiteDriver()
        val owner = "account"
        val source = Source("tv", "/Media/TV")
        val fixture = FixtureDrive()
        val provider = FixtureMetadata()
        val old = provider.details(MetaId(MediaKind.TV, 20)).copy(credits = listOf(MediaCredit("旧职员", "Director")))
        try {
            LibraryStore(driver.open(db.toString())).use { store ->
                store.saveSource(owner, source)
                LibraryService(fixture, store, provider) { "失败" }.scan(owner, listOf(source)).toList()
                store.bind(owner, listOf(store.videos(owner).single().video), old)
                store.saveSeason(old.key, 2, provider.seasonDetails(old.key, 2))
            }
            driver.open(db.toString()).use { connection ->
                connection.prepare("ALTER TABLE works DROP COLUMN cast_checked").use { it.step() }
                connection.prepare("ALTER TABLE work_credits DROP COLUMN person_id").use { it.step() }
                connection.prepare("ALTER TABLE categories DROP COLUMN scraper").use { it.step() }
                connection.prepare("ALTER TABLE works DROP COLUMN collection_external_id").use { it.step() }
                connection.prepare("PRAGMA user_version = 5").use { it.step() }
            }
            LibraryStore(driver.open(db.toString())).use { store ->
                assertFalse(store.videos(owner).single().metadata!!.castChecked)
                val cast = listOf(MediaCredit("主演", "角色", "/profile.jpg", 287))
                store.saveCast(old.key, cast)
                store.saveCast(old.key, emptyList())
                val video = store.videos(owner).single()
                assertEquals(old.copy(credits = cast, castChecked = true), video.metadata)
                assertEquals("/season-20-2.jpg", video.seasonPoster)
                assertTrue(video.manual)
            }
        } finally { Files.deleteIfExists(db) }
    }

    @Test
    fun v4MetadataAndFileInfoMigrateToSqlAndSurviveRescan() = runTest {
        val db = Files.createTempFile("pikex-sql-metadata", ".sqlite")
        val driver = BundledSQLiteDriver()
        val source = Source("tv", "/Media/TV")
        val fixture = FixtureDrive()
        val provider = FixtureMetadata()
        val owner = "account"
        val key = MetaId(MediaKind.TV, 20)
        val old = provider.details(key).copy(genres = listOf("犯罪"), credits = listOf(MediaCredit("演员", "角色")),
            seasons = listOf(SeasonMetadata(2, "第二季", 3, "/season.jpg")))
        val episode = Episode(3, "第三集", season = 2, runtimeMinutes = 45)
        try {
            LibraryStore(driver.open(db.toString())).use { store ->
                store.saveSource(owner, source)
                LibraryService(fixture, store, provider) { "失败" }.scan(owner, listOf(source)).toList()
                val video = store.videos(owner).single().video
                store.bind(owner, listOf(video), old)
                store.saveWatch(owner, video.id, 60_000, 1_500_000)
                store.setManualPoster(owner, listOf(video), season = false, path = "local:custom")
            }
            driver.open(db.toString()).use { connection ->
                makeLegacyMetadataTables(connection)
                connection.prepare("ALTER TABLE memberships ADD COLUMN video_info TEXT").use { it.step() }
                connection.prepare("ALTER TABLE staged ADD COLUMN video_info TEXT").use { it.step() }
                connection.prepare("INSERT INTO works VALUES ('tv:20', ?)").use {
                    it.bindText(1, Json.encodeToString(old))
                    it.step()
                }
                connection.prepare("INSERT INTO seasons VALUES ('tv:20', 2, ?)").use {
                    it.bindText(1, Json.encodeToString(SeasonDetails(listOf(episode), "/season-detail.jpg")))
                    it.step()
                }
                connection.prepare("""UPDATE memberships SET video_info = '{"sizeBytes":2048,"codec":"hevc"}'""").use { it.step() }
                connection.prepare("PRAGMA user_version = 4").use { it.step() }
            }
            LibraryStore(driver.open(db.toString())).use { store ->
                val restored = store.videos(owner).single()
                val id = restored.video.id
                assertEquals(old, restored.metadata)
                assertEquals(episode, restored.episode)
                assertEquals("/season-detail.jpg", restored.seasonPoster)
                assertEquals(60_000L, restored.watch.position)
                assertEquals("local:custom", restored.manualPoster)
                assertTrue(restored.manual)
                assertEquals(VideoFileInfo(2_048, "hevc"), store.videoInfo(owner, id))
                LibraryService(fixture, store, provider) { "失败" }.scan(owner, listOf(source)).toList()
                store.saveVideoInfo(owner, id, VideoFileInfo(4_096, "h264"))
                assertEquals(VideoFileInfo(2_048, "hevc"), store.videoInfo(owner, id))
                store.replaceMetadata(old.copy(genres = emptyList(), credits = listOf(MediaCredit("新人", "角色", "/portrait.jpg"))),
                    mapOf(2 to SeasonDetails(emptyList())))
                val refreshed = store.videos(owner).single()
                assertEquals(emptyList(), refreshed.metadata?.genres)
                assertEquals(listOf(MediaCredit("新人", "角色", "/portrait.jpg")), refreshed.metadata?.credits)
                assertNull(refreshed.episode)
            }
        } finally { Files.deleteIfExists(db) }
    }

    @Test
    fun anUntypedMovieFolderGetsTheMatchedTypeAndPoster() = runTest {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val fixture = FixtureDrive().apply { movieName = "Another Film (1984).2160p.BluRay.mkv" }
            val drive = object : Drive by fixture {
                override suspend fun folder(id: String) = if (id == "movie") Folder(id, "收藏", "media") else fixture.folder(id)
            }
            val tmdb = FixtureMetadata()
            val queries = mutableListOf<Triple<MediaKind, String, Int?>>()
            val provider = object : MetadataProvider by tmdb {
                override suspend fun search(kind: MediaKind, title: String, year: Int?): List<Metadata> {
                    queries.add(Triple(kind, title, year))
                    return tmdb.search(kind, title, year)
                }
                override suspend fun details(key: MetaId) = tmdb.details(key).copy(poster = "/dune.jpg")
            }
            val source = Source("movie", "/Media/收藏")
            store.saveSource("account", source)
            val service = LibraryService(drive, store, provider) { "失败" }
            service.scan("account", listOf(source)).toList()
            assertEquals(LibraryKind.OTHER, store.videos("account").single().video.parsed.kind)
            service.scrape("account").toList()
            val film = store.videos("account").single()
            assertEquals(MetaId(MediaKind.MOVIE, 11), film.metadata?.key)
            assertEquals("/dune.jpg", film.metadata?.poster)
            assertEquals(
                listOf<Triple<MediaKind, String, Int?>>(Triple(MediaKind.MOVIE, "Dune", 2021), Triple(MediaKind.TV, "Dune", 2021)),
                queries.toList(),
            )
            assertEquals(setOf(store.categories().single { it.kind == LibraryKind.MOVIE }.id), film.categories)
        }
    }

    @Test
    fun refreshingSeasonCoverDoesNotChangeEpisodesOrManualCover() = runTest {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val service = LibraryService(FixtureDrive(), store, FixtureMetadata()) { "失败" }
            val source = Source("tv", "/Media/TV")
            store.saveSource("account", source)
            service.scan("account", listOf(source)).toList()
            service.scrape("account").toList()
            val before = store.videos("account").single()
            store.setManualPoster("account", listOf(before.video), season = true, path = "local:fixture")
            service.refreshPoster(MetaId(MediaKind.TV, 20), 2) { "/new-season-two.jpg" }
            val after = store.videos("account").single()
            assertEquals(before.episode, after.episode)
            assertEquals("/new-season-two.jpg", after.seasonPoster)
            assertEquals("local:fixture", after.manualSeasonPoster)
            store.setManualPoster("account", listOf(before.video), season = true, path = null)
            assertNull(store.videos("account").single().manualSeasonPoster)
        }
    }

    @Test
    fun recursivePaginationAndMatching() = runTest {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val drive = FixtureDrive()
            val tmdb = FixtureMetadata()
            val service = LibraryService(drive, store, tmdb) { "读取失败" }
            val sources = listOf(Source("media", "/Media"), Source("anime", "/Media/anime"))
            sources.forEach { store.saveSource("first", it) }
            repeat(2) {
                assertEquals(2, service.scan("first", sources).toList().count { it.phase == "已入库" })
                val progress = service.scrape("first").toList()
                assertEquals(0, progress.first().videos)
                assertEquals(4, progress.first().totalVideos)
                assertEquals(4, progress.last().videos)
                assertEquals(4, progress.last().totalVideos)
            }
            val files = store.videos("first").associateBy { it.video.id }
            assertEquals(4, files.size)
            assertEquals(4, files.values.toList().works().size)
            assertEquals(2021, files.getValue("dune").metadata?.year)
            assertEquals(2, files.getValue("breaking").video.parsed.season)
            assertEquals("第 3 集", files.getValue("breaking").episode?.title)
            assertEquals(2, files.getValue("breaking").episode?.season)
            assertEquals("/fixture-still.jpg", files.getValue("breaking").episode?.still)
            assertEquals("/season-20-2.jpg", files.getValue("breaking").seasonPoster)
            assertEquals("/season-21-1.jpg", files.getValue("frieren").seasonPoster)
            assertEquals(1, files.getValue("breaking").seasonEpisodeCount)
            assertEquals(LibraryKind.ANIME, files.getValue("frieren").video.parsed.kind)
            assertEquals(1, files.getValue("frieren").episode?.number)
            assertEquals(MatchState.REVIEW, files.getValue("unknown").state)
            assertEquals("/Media/anime/待整理/未知作品/[Group] 01.mkv", files.getValue("unknown").video.path)
            assertEquals("https://example.invalid/unknown", drive.resolve("unknown").url)
            assertTrue(store.videos("second").isEmpty())
        }
    }

    @Test
    fun rescanDoesNotRemoveUnseenFilesUntilSuccessAndKeepsWatchAndManualMatch() = runTest {
        val db = Files.createTempFile("pikex-index", ".sqlite")
        try {
            val driver = BundledSQLiteDriver()
            val drive = FixtureDrive()
            val source = Source("media", "/Media")
            LibraryStore(driver.open(db.toString())).use { store ->
                val service = LibraryService(drive, store, FixtureMetadata()) { "读取失败" }
                store.saveSource("a", source)
                store.saveSource("a", Source("movie", "/Media/Movie"))
                service.scan("a", store.sources("a")).toList()
                val dune = store.videos("a").single { it.video.id == "dune" }.video
                store.saveWatch("a", dune.id, 37_000, 90_000)
                service.bind("a", listOf(dune), MetaId(MediaKind.MOVIE, 10))
                drive.movieName = "Dune - renamed.mkv"
                drive.fail = true
                assertTrue(service.scan("a", listOf(source)).toList().any { it.error != null })
                assertEquals("Dune (2021).mkv", store.videos("a").single { it.video.id == "dune" }.video.name)
                assertEquals(4, store.videos("a").size)

                drive.fail = false
                drive.pause = true
                val job = launch { service.scan("a", listOf(source)).toList() }
                testScheduler.runCurrent()
                job.cancelAndJoin()
                assertEquals(4, store.videos("a").size)
                drive.pause = false
                service.scan("a", store.sources("a")).toList()
                assertEquals("Dune - renamed.mkv", store.videos("a").single { it.video.id == "dune" }.video.name)

                drive.removeMovie = true
                service.scan("a", listOf(source)).toList()
                assertTrue(store.videos("a").any { it.video.id == "dune" })
                service.scan("a", listOf(Source("movie", "/Media/Movie"))).toList()
                assertTrue(store.videos("a").none { it.video.id == "dune" })
            }
            LibraryStore(driver.open(db.toString())).use { store ->
                val service = LibraryService(drive, store, FixtureMetadata()) { "读取失败" }
                drive.removeMovie = false
                service.scan("a", listOf(source)).toList()
                val restored = store.videos("a").single { it.video.id == "dune" }
                assertTrue(restored.manual)
                assertEquals(10, restored.metadata?.key?.id)
                assertEquals(37_000, restored.watch.resumeAt)
            }
        } finally {
            Files.deleteIfExists(db)
        }
    }

    @Test
    fun repeatedPageAndTmdbFailureKeepTheIndexedFilesAccessible() = runTest {
        LibraryStore(BundledSQLiteDriver().open(":memory:")).use { store ->
            val drive = FixtureDrive()
            val tmdb = FixtureMetadata()
            val service = LibraryService(drive, store, tmdb) { (it as? CatalogFailure)?.reason ?: "读取失败" }
            val source = Source("media", "/Media")
            store.saveSource("a", source)
            service.scan("a", listOf(source)).toList()
            tmdb.fail = true
            assertTrue(service.scrape("a").toList().any { it.error != null })
            assertTrue(store.videos("a").any { it.state == MatchState.FAILED })
            drive.repeatPage = true
            assertTrue(service.scan("a", listOf(source)).toList().any { it.error?.contains("重复分页") == true })
            assertEquals(4, store.videos("a").size)
            tmdb.fail = false
            service.scrape("a").toList()
            assertEquals(MatchState.MATCHED, store.videos("a").single { it.video.id == "frieren" }.state)
        }
    }

    @Test
    fun movieMatchingUsesTmdbOrderAndPrefersTheFolderYear() {
        val folder = Folder("movie", "Movie")
        val parsed = parseName("Dune.mkv", listOf(folder), null)
        val versions = listOf(record(MediaKind.MOVIE, 10, "Dune", 1984), record(MediaKind.MOVIE, 11, "Dune", 2021))
        assertEquals(10, chooseMatch(parsed, versions)?.key?.id)
        assertEquals(12, chooseMatch(parsed, listOf(record(MediaKind.MOVIE, 12, "Dune: Part Two", 2024)) + versions)?.key?.id)
        assertEquals(11, chooseMatch(parseName("Dune (2021).mkv", listOf(folder), null), versions)?.key?.id)
        assertEquals(MetaId(MediaKind.MOVIE, 11), parseName("Dune [tmdb-11].mkv", listOf(folder), null).explicit)
    }

    @Test
    fun expiredPlaybackRefreshesOnceFromLastPosition() = runTest {
        val drive = FixtureDrive()
        val starts = mutableListOf<Long>()
        val player = object : PlayerSession {
            override val positionMs = 24_000L
            override suspend fun open(link: MediaLink, startMs: Long) { starts.add(startMs) }
            override suspend fun awaitFailure() = PlayerFailure(true, "I/O")
        }
        val error = assertFailsWith<CatalogFailure> {
            playWithRefresh(drive, "dune", 12_000, player, { "取流" }, { StreamIssue.EXPIRED }) {}
        }
        assertTrue(error.reason.contains(StreamIssue.EXPIRED.label))
        assertEquals(listOf(12_000L, 24_000L), starts)
        assertEquals(2, drive.resolves)
    }

    @Test
    fun expiringTranscodeRetainsSelectedQualityAndPlaybackPosition() = runTest {
        val choice = PlaybackQuality("m720", "720p")
        val requested = mutableListOf<PlaybackQuality>()
        val starts = mutableListOf<Long>()
        val drive = object : Drive {
            override suspend fun folder(id: String) = Folder()
            override suspend fun list(parentId: String, pageToken: String?) = CloudPage(emptyList())
            override suspend fun resolve(fileId: String): MediaLink = error("Must resolve the selected quality")
            override suspend fun resolve(fileId: String, quality: PlaybackQuality): MediaLink {
                requested += quality
                return MediaLink("https://cdn.invalid/720", qualities = listOf(PlaybackQuality.Original, choice))
            }
        }
        val player = object : PlayerSession {
            override val positionMs = 42_000L
            override suspend fun open(link: MediaLink, startMs: Long) { starts += startMs }
            override suspend fun awaitFailure() = PlayerFailure(true, "I/O")
        }
        assertFailsWith<CatalogFailure> {
            playWithRefresh(drive, "file", 12_000, player, { "取流" }, { StreamIssue.EXPIRED }, quality = choice) {}
        }
        assertEquals(listOf(choice, choice), requested)
        assertEquals(listOf(12_000L, 42_000L), starts)
    }

    @Test
    fun playbackChangesTransportBeforeFirstFrameAndRecoversAtTheLastPosition() = runTest {
        val openedAt = mutableListOf<Long>()
        val relayAt = mutableListOf<Long>()
        var released = 0
        fun transport() = object : PlaybackTransport {
            override val issue = StreamIssue.NETWORK
            override val receivedBytes = 0L
            override fun seek() = Unit
            override fun update(waiting: Boolean, playing: Boolean, bufferedSeconds: Double?) = Unit
            override fun close() { released++ }
        }
        val drive = object : Drive by FixtureDrive() {
            override suspend fun preparePlayback(fileId: String, quality: PlaybackQuality, startMs: Long) =
                MediaLink("http://127.0.0.1/parallel", transport = transport())
            override suspend fun preparePlaybackRelay(fileId: String, quality: PlaybackQuality, startMs: Long): MediaLink {
                relayAt += startMs
                return MediaLink("http://127.0.0.1/relay", transport = transport())
            }
        }
        val player = object : PlayerSession {
            override val positionMs = 3_600_000L
            override suspend fun open(link: MediaLink, startMs: Long) {
                openedAt += startMs
                if (openedAt.size == 1) throw PlayerFailure(true, "起播读取失败")
            }
            override suspend fun awaitFailure() = PlayerFailure(true, "断流")
        }
        assertFailsWith<CatalogFailure> { playWithRefresh(drive, "file", 120_000L, player, { "取流" }) {} }
        assertEquals(listOf(120_000L, 120_000L, 3_600_000L, 3_600_000L), openedAt)
        assertEquals(listOf(120_000L, 3_600_000L, 3_600_000L), relayAt)
        assertEquals(4, released)
    }
}

private fun makeLegacyMetadataTables(connection: SQLiteConnection) {
    connection.prepare("ALTER TABLE categories DROP COLUMN scraper").use { it.step() }
    for (table in listOf("work_genres", "work_credits", "work_seasons", "episodes", "video_files", "works", "seasons")) {
        connection.prepare("DROP TABLE $table").use { it.step() }
    }
    connection.prepare("CREATE TABLE works(id TEXT PRIMARY KEY, data TEXT NOT NULL)").use { it.step() }
    connection.prepare("CREATE TABLE seasons(media TEXT, season INTEGER, data TEXT NOT NULL, PRIMARY KEY(media, season))").use { it.step() }
}

private class FixtureDrive : Drive {
    private val folders = listOf(
        Folder("media", "Media"), Folder("movie", "Movie", "media"), Folder("tv", "TV", "media"),
        Folder("anime", "anime", "media"), Folder("dune-dir", "Dune (2021)", "movie"),
        Folder("bad-dir", "Breaking Bad", "tv"), Folder("bad-season", "Season 02", "bad-dir"),
        Folder("bad-extra", "2160p", "bad-season"), Folder("frieren-dir", "葬送的芙莉莲", "anime"),
        Folder("frieren-season", "Season 01", "frieren-dir"), Folder("sort", "待整理", "anime"),
        Folder("unknown-dir", "未知作品", "sort"),
    ).associateBy(Folder::id)
    var fail = false
    var pause = false
    var repeatPage = false
    var removeMovie = false
    var movieName = "Dune (2021).mkv"
    var resolves = 0

    override suspend fun folder(id: String) = folders.getValue(id)

    override suspend fun list(parentId: String, pageToken: String?): CloudPage {
        val children = folders.values.filter { it.parentId == parentId }.map { CloudEntry(it.id, it.name, true) }
        if (parentId == "media") return if (pageToken == null) CloudPage(children.take(1), "next")
        else CloudPage(children.drop(1), if (repeatPage) "next" else null)
        if (parentId == "bad-extra" && fail) throw IOException("fixture offline")
        if (parentId == "bad-extra" && pause) awaitCancellation()
        val file = when (parentId) {
            "dune-dir" -> if (removeMovie) null else CloudEntry("dune", movieName, false)
            "bad-extra" -> CloudEntry("breaking", "Breaking.Bad.S02E03.mkv", false)
            "frieren-season" -> CloudEntry("frieren", "葬送的芙莉莲 - S01E01.mkv", false)
            "unknown-dir" -> CloudEntry("unknown", "[Group] 01.mkv", false)
            else -> null
        }
        return CloudPage(children + listOfNotNull(file))
    }

    override suspend fun resolve(fileId: String): MediaLink {
        resolves++
        return MediaLink("https://example.invalid/$fileId")
    }
}

private fun record(kind: MediaKind, id: Int, title: String, year: Int?) =
    Metadata(MetaId(kind, id), title, title, year, "", null)

private class FixtureMetadata : MetadataProvider {
    private val data = listOf(
        record(MediaKind.MOVIE, 10, "Dune", 1984), record(MediaKind.MOVIE, 11, "Dune", 2021),
        record(MediaKind.TV, 20, "Breaking Bad", 2008), record(MediaKind.TV, 21, "葬送的芙莉莲", 2023),
    )
    var fail = false

    override suspend fun search(kind: MediaKind, title: String, year: Int?): List<Metadata> {
        if (fail) throw IOException("fixture timeout")
        return data.filter { it.key.kind == kind && it.title == title }
    }

    override suspend fun details(key: MetaId): Metadata = data.single { it.key == key }
    override suspend fun seasonDetails(key: MetaId, number: Int): SeasonDetails =
        SeasonDetails(season(key, number), "/season-${key.id}-$number.jpg")
    override suspend fun season(key: MetaId, number: Int): List<Episode> =
        if (key.id == 20 && number == 2) listOf(Episode(3, "第 3 集", "", season = 2, still = "/fixture-still.jpg")) else listOf(Episode(1, "第 1 集", "", season = number))
}
