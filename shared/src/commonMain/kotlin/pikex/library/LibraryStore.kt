package pikex.library

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import kotlinx.serialization.json.Json
import kotlin.time.Clock

class LibraryStore(private val db: SQLiteConnection) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }

    init {
        execute("PRAGMA foreign_keys = ON")
        execute("PRAGMA busy_timeout = 5000")
        execute("PRAGMA journal_mode = WAL")
        val version = query("PRAGMA user_version") { it.getLong(0) }.single()
        check(version in 0..8) { "此版本无法读取当前媒体库" }
        if (version == 0L) transaction {
            (schema + metadataSchema).forEach { execute(it) }
            execute("INSERT INTO categories(name, kind, media_type) VALUES ('电影', 'MOVIE', 'MOVIE'), ('电视', 'TV', 'TV'), ('动漫', 'ANIME', NULL)")
            execute("PRAGMA user_version = 7")
        } else if (version < 5) migrateMetadata(version)
        else if (version < 7) transaction {
            if (version == 5L) {
                execute("ALTER TABLE works ADD COLUMN cast_checked INTEGER NOT NULL DEFAULT 0")
                execute("ALTER TABLE work_credits ADD COLUMN person_id INTEGER")
            }
            execute("ALTER TABLE categories ADD COLUMN scraper TEXT NOT NULL DEFAULT 'TMDB'")
            execute("ALTER TABLE works ADD COLUMN collection_external_id TEXT")
            execute("PRAGMA user_version = 7")
        }
        transaction {
            if (version < 8) {
                execute("UPDATE categories SET name = '电视' WHERE kind = 'TV' AND name = '剧集' AND NOT EXISTS (SELECT 1 FROM categories WHERE name = '电视')")
                execute("PRAGMA user_version = 8")
            }
            execute("UPDATE scans SET state = 'CANCELLED' WHERE state = 'RUNNING'")
            execute("DELETE FROM staged")
        }
    }

    private fun migrateMetadata(version: Long) = transaction {
        if (version < 2) {
            execute("ALTER TABLE categories ADD COLUMN media_type TEXT")
            execute("UPDATE categories SET media_type = kind WHERE kind IN ('MOVIE', 'TV')")
        }
        execute("ALTER TABLE works RENAME TO legacy_works")
        execute("ALTER TABLE seasons RENAME TO legacy_seasons")
        metadataSchema.forEach { execute(it) }
        query("SELECT data FROM legacy_works") { json.decodeFromString<Metadata>(it.getText(0)) }.forEach(::writeMetadata)
        query("SELECT media, season, data FROM legacy_seasons") {
            val data = it.getText(2)
            val details = if (data.startsWith("[")) SeasonDetails(json.decodeFromString<List<Episode>>(data), titlesLoaded = false)
                else json.decodeFromString<SeasonDetails>(data)
            Triple(it.getText(0), it.getLong(1).toInt(), details)
        }.forEach { (media, season, details) -> writeSeason(media, season, details) }
        if (version == 4L) {
            execute("""INSERT OR IGNORE INTO video_files(account, file, size_bytes, codec, duration_seconds)
                       SELECT account, file, json_extract(video_info, '$.sizeBytes'),
                           json_extract(video_info, '$.codec'), json_extract(video_info, '$.durationSeconds')
                       FROM memberships
                       WHERE json_extract(video_info, '$.sizeBytes') > 0 AND json_extract(video_info, '$.codec') <> ''
                       ORDER BY available DESC, batch DESC""")
            execute("ALTER TABLE memberships DROP COLUMN video_info")
            execute("ALTER TABLE staged DROP COLUMN video_info")
        }
        execute("DROP TABLE legacy_works")
        execute("DROP TABLE legacy_seasons")
        execute("ALTER TABLE categories ADD COLUMN scraper TEXT NOT NULL DEFAULT 'TMDB'")
        execute("PRAGMA user_version = 7")
    }

    fun categories(): List<Category> = query("""SELECT id, name, kind, media_type, scraper,
        EXISTS (SELECT 1 FROM settings WHERE key = 'category-hidden/' || categories.id)
        FROM categories ORDER BY id""") {
        Category(it.getLong(0), it.getText(1), it.textOrNull(2)?.let(LibraryKind::valueOf), it.textOrNull(3)?.let(MediaKind::valueOf),
            Scraper.valueOf(it.getText(4)), it.getLong(5) != 0L)
    }

    fun saveCategory(id: Long?, name: String, mediaType: MediaKind? = null, scraper: Scraper = Scraper.TMDB) {
        require(name.isNotBlank() && name.length <= 40)
        if (id == null) execute("INSERT INTO categories(name, media_type, scraper) VALUES (?, ?, ?)", name, mediaType?.name, scraper.name)
        else execute("UPDATE categories SET name = ?, media_type = ?, scraper = ? WHERE id = ?", name, mediaType?.name, scraper.name, id)
    }

    fun removeCategory(id: Long) = transaction {
        execute("DELETE FROM categories WHERE id = ?", id)
        setCategoryHidden(id, false)
    }

    fun setCategoryHidden(id: Long, hidden: Boolean) = setting("category-hidden/$id", "true".takeIf { hidden })

    fun preferences(): Map<String, String> = query("SELECT key, value FROM settings WHERE instr(key, '/') = 0") {
        it.getText(0) to it.getText(1)
    }.toMap()

    fun setting(key: String): String? = query("SELECT value FROM settings WHERE key = ?", key) { it.getText(0) }.singleOrNull()
    fun setting(key: String, value: String?) {
        if (value == null) execute("DELETE FROM settings WHERE key = ?", key)
        else execute("INSERT OR REPLACE INTO settings VALUES (?, ?)", key, value)
    }

    fun sources(account: String): List<Source> = query(
        """SELECT s.id, s.path, c.id, c.name, c.kind, c.media_type, c.scraper
           FROM sources s LEFT JOIN categories c ON c.id = s.category
           WHERE s.account = ? ORDER BY s.path""", account,
    ) {
        Source(it.getText(0), it.getText(1), if (it.isNull(2)) null
        else Category(it.getLong(2), it.getText(3), it.textOrNull(4)?.let(LibraryKind::valueOf), it.textOrNull(5)?.let(MediaKind::valueOf),
            Scraper.valueOf(it.getText(6))))
    }

    fun saveSource(account: String, source: Source) = execute(
        """INSERT INTO sources VALUES (?, ?, ?, ?)
           ON CONFLICT(account, id) DO UPDATE SET category = excluded.category""",
        account, source.id, source.path, source.category?.id,
    )

    fun removeSource(account: String, id: String) = execute("DELETE FROM sources WHERE account = ? AND id = ?", account, id)

    fun beginScan(account: String, source: Source): Long = transaction {
        execute("INSERT INTO scans(account, source, state, started) VALUES (?, ?, 'RUNNING', ?)", account, source.id, now())
        query("SELECT last_insert_rowid()") { it.getLong(0) }.single()
    }

    fun stage(batch: Long, files: List<Video>) {
        if (files.isEmpty()) return
        transaction {
            db.prepare("INSERT OR REPLACE INTO staged(batch, id, name, path, parsed) VALUES (?, ?, ?, ?, ?)").use { statement ->
                files.forEach { file ->
                    statement.run(batch, file.id, file.name, file.path, json.encodeToString(file.parsed))
                    statement.reset()
                }
            }
        }
    }

    fun commitScan(account: String, source: Source, path: String, batch: Long,
        automaticKind: LibraryKind? = null, known: Map<String, IndexedVideo> = emptyMap()) = transaction {
        execute("UPDATE sources SET path = ? WHERE account = ? AND id = ?", path, account, source.id)
        execute(
            """INSERT OR IGNORE INTO files(account, id, added)
               SELECT ?, id, ? FROM staged WHERE batch = ?""", account, now(), batch,
        )
        if (automaticKind == null) {
            execute("UPDATE memberships SET available = 0 WHERE account = ? AND source = ?", account, source.id)
        } else {
            val prior = query("SELECT file, parsed FROM memberships WHERE account = ? AND source = ? AND available = 1",
                account, source.id) { it.getText(0) to json.decodeFromString<MediaName>(it.getText(1)) }
            for ((id, parsed) in prior) {
                if (parsed.libraryKind(known[id]?.metadata?.key?.kind) == automaticKind) {
                    execute("UPDATE memberships SET available = 0 WHERE account = ? AND source = ? AND file = ?",
                        account, source.id, id)
                }
            }
        }
        execute(
            """INSERT OR REPLACE INTO memberships(account, source, file, name, path, parsed, available, batch)
               SELECT ?, ?, id, name, path, parsed, 1, batch FROM staged WHERE batch = ?""", account, source.id, batch,
        )
        finishScan(batch, "SUCCESS")
    }

    fun abortScan(batch: Long, cancelled: Boolean) = transaction {
        finishScan(batch, if (cancelled) "CANCELLED" else "FAILED")
    }

    private fun finishScan(batch: Long, state: String) {
        execute("UPDATE scans SET state = ?, finished = ? WHERE id = ?", state, now(), batch)
        execute("DELETE FROM staged WHERE batch = ?", batch)
    }

    private data class Membership(val video: Video, val category: Long?, val matchKey: String)

    fun videos(account: String): List<IndexedVideo> {
        val categories = categories()
        val defaults = categories.mapNotNull { c -> c.kind?.let { it to c.id } }.toMap()
        val memberships = query(
            """SELECT m.file, m.name, m.path, m.parsed, s.category,
                      coalesce(f.manual, b.media)
               FROM memberships m JOIN sources s ON s.account = m.account AND s.id = m.source
               JOIN files f ON f.account = m.account AND f.id = m.file
               LEFT JOIN bindings b ON b.account = m.account AND b.local_key = json_extract(m.parsed, '$.localKey')
               WHERE m.account = ? AND m.available = 1
               ORDER BY s.category IS NULL, length(s.path) DESC, m.batch DESC, m.source""", account,
        ) { row ->
            val video = Video(row.getText(0), row.getText(1), row.getText(2), json.decodeFromString(row.getText(3)))
            Membership(video, if (row.isNull(4)) null else row.getLong(4),
                row.textOrNull(5).orEmpty())
        }.groupBy { it.video.id }
        val metadata = readMetadata()
        val episodes = query("SELECT media, season, number, title, overview, reported_season, still, runtime_minutes FROM episodes") {
            (it.getText(0) to it.getLong(1).toInt()) to Episode(it.getLong(2).toInt(), it.getText(3), it.getText(4),
                it.intOrNull(5), it.textOrNull(6), it.intOrNull(7))
        }.groupBy({ it.first }, { it.second }).mapValues { (_, rows) -> rows.associateBy(Episode::number) }
        val seasons = query("SELECT media, season, poster FROM seasons") {
            val key = it.getText(0) to it.getLong(1).toInt()
            key to (it.textOrNull(2) to episodes[key].orEmpty())
        }.toMap()
        return query(
            """SELECT f.id, f.added, f.state, f.media, f.signature, w.position, w.duration, w.updated, p.value, sp.value, override.value
               FROM files f LEFT JOIN watches w ON w.account = f.account AND w.file = f.id
               LEFT JOIN settings p ON p.key = 'work-poster/' || f.account || '/' || f.id
               LEFT JOIN settings sp ON sp.key = 'season-poster/' || f.account || '/' || f.id
               LEFT JOIN settings override ON override.key = 'season-match/' || f.account || '/' || f.id
               WHERE f.account = ? AND EXISTS (
                   SELECT 1 FROM memberships m WHERE m.account = f.account AND m.file = f.id AND m.available = 1
               )""", account,
        ) { row ->
            val locations = memberships.getValue(row.getText(0))
            val first = locations.first()
            val current = first.video.parsed.signature() == row.textOrNull(4)
            val automatic = row.textOrNull(3)?.takeIf { current }
            val previous = locations.firstNotNullOfOrNull { metadata[it.matchKey] } ?: metadata[automatic]
            val configured = categories.scraperFor(locations.mapNotNull {
                it.category ?: defaults[it.video.parsed.libraryKind(previous?.key?.kind)]
            }.toSet())
            val manual = locations.firstNotNullOfOrNull { member ->
                member.matchKey.takeIf { metadata[it]?.key?.scraper == configured }
            }
            val media = manual ?: automatic
            val info = metadata[media]
            val parsed = first.video.parsed
            val override = row.textOrNull(10)
            val overrideInfo = metadata[override?.substringBeforeLast('/')]
            val seasonOverride = override?.substringAfterLast('/')?.toIntOrNull()?.takeIf { overrideInfo != null }
            val lookup = if (seasonOverride == null) parsed else parsed.copy(season = seasonOverride,
                episode = parsed.episode ?: seasonEpisodeSuffix(first.video.name.substringBeforeLast('.')))
            val season = seasons[(if (seasonOverride == null) media else overrideInfo?.key?.storageKey()) to lookup.season]
            val episode = season?.second?.get(lookup.episode)
                ?: cumulativeEpisode(overrideInfo ?: info, lookup)?.let { season?.second?.get(it) }
            val state = when {
                info?.key?.kind == MediaKind.TV && (parsed.uncertainEpisode || season != null && parsed.episode != null && episode == null) -> MatchState.REVIEW
                info != null -> MatchState.MATCHED
                current -> MatchState.valueOf(row.getText(2))
                else -> MatchState.PENDING
            }
            val categoryIds = locations.mapNotNull { location ->
                val kind = location.video.parsed.libraryKind(info?.key?.kind)
                location.category ?: defaults[kind]
            }.toSet()
            IndexedVideo(first.video, categoryIds, row.getLong(1), state, info,
                manual != null, episode, if (row.isNull(5)) Watch() else Watch(row.getLong(5), row.getLong(6), row.getLong(7)),
                season?.second?.size?.takeIf { it > 0 },
                season?.first ?: overrideInfo?.seasons?.firstOrNull { it.number == seasonOverride }?.poster,
                row.textOrNull(8), row.textOrNull(9),
                seasonOverride, overrideInfo?.key)
        }
    }

    private fun cumulativeEpisode(info: Metadata?, parsed: MediaName): Int? {
        val season = parsed.season?.takeIf { it > 1 } ?: return null
        val number = parsed.episode ?: return null
        val counts = info?.seasons?.associate { it.number to it.episodeCount } ?: return null
        val count = counts[season] ?: return null
        if (number <= count) return null
        val previous = (1 until season).sumOf { counts[it] ?: return null }
        return (number - previous).takeIf { it in 1..count }
    }

    fun match(account: String, files: List<Video>, state: MatchState, metadata: Metadata? = null,
        seasons: Map<Int, SeasonDetails> = emptyMap()) = transaction {
        metadata?.let { saveMetadataAndSeasons(it, seasons) }
        files.forEach { file ->
            execute("UPDATE files SET state = ?, media = ?, signature = ? WHERE account = ? AND id = ?",
                state.name, metadata?.key?.storageKey(), file.parsed.signature(), account, file.id)
        }
    }

    fun clearScrapeCache(account: String?, files: List<Video>?): Set<String> = transaction {
        fun images() = query(
            """SELECT poster FROM works UNION SELECT backdrop FROM works
               UNION SELECT collection_poster FROM works UNION SELECT collection_backdrop FROM works
               UNION SELECT portrait FROM work_credits UNION SELECT poster FROM work_seasons
               UNION SELECT poster FROM seasons UNION SELECT still FROM episodes
               UNION SELECT value FROM settings WHERE key LIKE 'work-poster/%' OR key LIKE 'season-poster/%'"""
        ) { it.textOrNull(0) }.filterNotNull().toSet()
        val previous = if (files == null) emptySet() else images()
        if (files == null) {
            execute("UPDATE files SET state = 'PENDING', media = NULL, manual = NULL, signature = NULL")
            execute("DELETE FROM bindings")
            execute("DELETE FROM settings WHERE key LIKE 'work-poster/%' OR key LIKE 'season-poster/%' OR key LIKE 'season-match/%'")
            for (table in listOf("video_files", "episodes", "seasons", "works")) execute("DELETE FROM $table")
        } else {
            requireNotNull(account)
            for (file in files) {
                execute("UPDATE files SET state = 'PENDING', media = NULL, manual = NULL, signature = NULL WHERE account = ? AND id = ?", account, file.id)
                execute("DELETE FROM bindings WHERE account = ? AND local_key = ?", account, file.parsed.localKey)
                execute("DELETE FROM settings WHERE key IN (?, ?)", "work-poster/$account/${file.id}", "season-poster/$account/${file.id}")
                setting("season-match/$account/${file.id}", null)
                execute("DELETE FROM video_files WHERE account = ? AND file = ?", account, file.id)
            }
            execute("""DELETE FROM works WHERE id NOT IN (SELECT media FROM files WHERE media IS NOT NULL
                       UNION SELECT manual FROM files WHERE manual IS NOT NULL UNION SELECT media FROM bindings
                       UNION SELECT substr(value, 1, instr(value, '/') - 1) FROM settings WHERE key LIKE 'season-match/%')""")
            execute("DELETE FROM seasons WHERE media NOT IN (SELECT id FROM works)")
            execute("DELETE FROM episodes WHERE media NOT IN (SELECT id FROM works)")
        }
        if (files == null) emptySet() else previous - images()
    }

    fun bind(account: String, files: List<Video>, metadata: Metadata, season: Int? = null,
        seasonFiles: Set<String> = emptySet()) = transaction {
        val key = metadata.key.storageKey()
        if (season != null) {
            if (query("SELECT 1 FROM works WHERE id = ?", key) { true }.isEmpty()) writeMetadata(metadata)
            for (file in files.filter { it.id in seasonFiles }) {
                setting("season-match/$account/${file.id}", "$key/$season")
            }
            return@transaction
        }
        writeMetadata(metadata)
        for (file in files) {
            execute("INSERT OR REPLACE INTO bindings VALUES (?, ?, ?)", account, file.parsed.localKey, key)
            execute("UPDATE files SET manual = ? WHERE account = ? AND id = ?", key, account, file.id)
        }
    }

    private fun readMetadata(): Map<String, Metadata> {
        val genres = query("SELECT media, name FROM work_genres ORDER BY media, ordinal") { it.getText(0) to it.getText(1) }
            .groupBy({ it.first }, { it.second })
        val credits = query("SELECT media, name, role, portrait, person_id FROM work_credits ORDER BY media, ordinal") {
            it.getText(0) to MediaCredit(it.getText(1), it.getText(2), it.textOrNull(3), it.intOrNull(4))
        }.groupBy({ it.first }, { it.second })
        val seasons = query("SELECT media, season, title, episode_count, poster FROM work_seasons ORDER BY media, ordinal") {
            it.getText(0) to SeasonMetadata(it.getLong(1).toInt(), it.getText(2), it.intOrNull(3), it.textOrNull(4))
        }.groupBy({ it.first }, { it.second })
        return query("""SELECT id, kind, tmdb_id, title, original, year, overview, poster, backdrop,
                               collection_id, collection_title, collection_poster, collection_backdrop, collection_checked, runtime_minutes, cast_checked, collection_external_id
                        FROM works""") { row ->
            val id = row.getText(0)
            val collection = row.intOrNull(9)?.let { MovieCollection(it, row.getText(10), row.textOrNull(11), row.textOrNull(12), row.textOrNull(16)) }
            val code = id.takeIf { it.startsWith("jav:") }?.removePrefix("jav:")
            id to Metadata(MetaId(MediaKind.valueOf(row.getText(1)), row.getLong(2).toInt(), code), row.getText(3), row.getText(4),
                row.intOrNull(5), row.getText(6), row.textOrNull(7), row.textOrNull(8), seasons[id].orEmpty(),
                collection, row.getLong(13) != 0L, genres[id].orEmpty(), credits[id].orEmpty(), row.intOrNull(14), row.getLong(15) != 0L)
        }.toMap()
    }

    internal fun saveMetadata(metadata: Metadata) = transaction { writeMetadata(metadata) }

    private fun writeMetadata(info: Metadata) {
        val id = info.key.storageKey()
        val collection = info.collection
        execute("""INSERT OR REPLACE INTO works(id, kind, tmdb_id, title, original, year, overview, poster, backdrop,
                    collection_id, collection_title, collection_poster, collection_backdrop, collection_checked, runtime_minutes, cast_checked, collection_external_id)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            id, info.key.kind.name, info.key.id, info.title, info.original, info.year, info.overview, info.poster, info.backdrop,
            collection?.id, collection?.title, collection?.poster, collection?.backdrop, if (info.collectionChecked) 1 else 0,
            info.runtimeMinutes, if (info.castChecked) 1 else 0, collection?.javId)
        db.prepare("INSERT INTO work_genres VALUES (?, ?, ?)").use { statement ->
            info.genres.forEachIndexed { ordinal, genre ->
                statement.run(id, ordinal, genre)
                statement.reset()
            }
        }
        writeCast(id, info.credits)
        db.prepare("INSERT INTO work_seasons VALUES (?, ?, ?, ?, ?, ?)").use { statement ->
            info.seasons.forEachIndexed { ordinal, season ->
                statement.run(id, ordinal, season.number, season.title, season.episodeCount, season.poster)
                statement.reset()
            }
        }
    }

    fun saveCast(key: MetaId, cast: List<MediaCredit>) = transaction {
        val id = key.storageKey()
        if (query("SELECT 1 FROM works WHERE id = ? AND cast_checked = 0", id) { true }.isNotEmpty()) {
            execute("DELETE FROM work_credits WHERE media = ?", id)
            writeCast(id, cast)
            execute("UPDATE works SET cast_checked = 1 WHERE id = ?", id)
        }
    }

    private fun writeCast(media: String, cast: List<MediaCredit>) {
        db.prepare("INSERT INTO work_credits(media, ordinal, name, role, portrait, person_id) VALUES (?, ?, ?, ?, ?, ?)").use { statement ->
            cast.forEachIndexed { ordinal, credit ->
                statement.run(media, ordinal, credit.name, credit.role, credit.portrait, credit.personId)
                statement.reset()
            }
        }
    }

    internal fun replaceMetadata(metadata: Metadata, seasons: Map<Int, SeasonDetails>) =
        transaction { saveMetadataAndSeasons(metadata, seasons) }

    private fun saveMetadataAndSeasons(metadata: Metadata, seasons: Map<Int, SeasonDetails>) {
        writeMetadata(metadata)
        seasons.forEach { (number, details) -> writeSeason(metadata.key.storageKey(), number, details) }
    }

    internal fun cachedSeasons(key: MetaId): List<Int> =
        query("SELECT season FROM seasons WHERE media = ?", key.storageKey()) { it.getLong(0).toInt() }

    fun saveSeason(key: MetaId, season: Int, details: SeasonDetails) =
        transaction { writeSeason(key.storageKey(), season, details) }

    private fun writeSeason(media: String, season: Int, details: SeasonDetails) {
        execute("INSERT OR REPLACE INTO seasons VALUES (?, ?, ?, ?)", media, season, details.poster,
            if (details.titlesLoaded) 1 else 0)
        db.prepare("INSERT OR REPLACE INTO episodes VALUES (?, ?, ?, ?, ?, ?, ?, ?)").use { statement ->
            details.episodes.forEach { episode ->
                statement.run(media, season, episode.number, episode.title, episode.overview, episode.season,
                    episode.still, episode.runtimeMinutes)
                statement.reset()
            }
        }
    }

    fun hasSeason(key: MetaId, season: Int): Boolean = query(
        "SELECT 1 FROM seasons WHERE media = ? AND season = ? AND titles_loaded = 1", key.storageKey(), season,
    ) { true }.isNotEmpty()

    fun setManualPoster(account: String, files: List<Video>, season: Boolean, path: String?) = transaction {
        val scope = if (season) "season-poster" else "work-poster"
        files.forEach { setting("$scope/$account/${it.id}", path) }
    }

    internal fun updatePoster(key: MetaId, season: Int?, poster: String) = transaction {
        val media = key.storageKey()
        if (season == null) {
            if (query("SELECT 1 FROM works WHERE id = ?", media) { true }.isEmpty()) throw CatalogFailure("请先匹配 TMDB 条目")
            execute("UPDATE works SET poster = ? WHERE id = ?", poster, media)
        } else {
            execute("""INSERT INTO seasons VALUES (?, ?, ?, 0)
                       ON CONFLICT(media, season) DO UPDATE SET poster = excluded.poster""", media, season, poster)
        }
    }

    fun videoInfo(account: String, file: String): VideoFileInfo? = query(
        "SELECT size_bytes, codec, duration_seconds FROM video_files WHERE account = ? AND file = ?", account, file,
    ) { VideoFileInfo(it.longOrNull(0), it.textOrNull(1), it.longOrNull(2)) }.singleOrNull()

    fun saveVideoInfo(account: String, file: String, info: VideoFileInfo) =
        execute("""INSERT OR IGNORE INTO video_files(account, file, size_bytes, codec, duration_seconds)
                   SELECT account, id, ?, ?, ? FROM files WHERE account = ? AND id = ?""",
            info.sizeBytes, info.codec, info.durationSeconds, account, file)

    // Keep the timestamp for choosing which episode to resume after clearing the home shelf.
    fun clearRecentWatching(account: String) = execute("UPDATE watches SET updated = -updated WHERE account = ? AND updated > 0", account)

    fun watch(account: String, id: String): Watch = query(
        "SELECT position, duration, updated FROM watches WHERE account = ? AND file = ?", account, id,
    ) { Watch(it.getLong(0), it.getLong(1), it.getLong(2)) }.singleOrNull() ?: Watch()

    fun saveWatch(account: String, id: String, position: Long, duration: Long) = execute(
        """INSERT INTO watches VALUES (?, ?, ?, ?, ?)
           ON CONFLICT(account, file) DO UPDATE SET position = excluded.position,
           duration = max(watches.duration, excluded.duration), updated = excluded.updated""",
        account, id, position, duration, now(),
    )

    override fun close() = db.close()

    private fun execute(sql: String, vararg args: Any?) = db.prepare(sql).use { it.run(*args) }

    private fun <T> query(sql: String, vararg args: Any?, read: (SQLiteStatement) -> T): List<T> =
        db.prepare(sql).use { statement ->
            statement.bind(args)
            buildList { while (statement.step()) add(read(statement)) }
        }

    private fun <T> transaction(block: () -> T): T {
        execute("BEGIN IMMEDIATE")
        try {
            val result = block()
            execute("COMMIT")
            return result
        } catch (error: Throwable) {
            runCatching { execute("ROLLBACK") }
            throw error
        }
    }
}

private fun MediaName.signature() = "$localKey|$title|$year|$season|$episode|$kind|$explicit" +
    (mediaTypeOverride?.let { "|$it" } ?: "") + (alternateTitle?.let { "|$it" } ?: "")
private fun SQLiteStatement.textOrNull(index: Int) = if (isNull(index)) null else getText(index)
private fun SQLiteStatement.longOrNull(index: Int) = if (isNull(index)) null else getLong(index)
private fun SQLiteStatement.intOrNull(index: Int) = longOrNull(index)?.toInt()
private fun SQLiteStatement.run(vararg args: Any?) {
    bind(args)
    step()
}

private fun SQLiteStatement.bind(args: Array<out Any?>) {
    args.forEachIndexed { index, value ->
        when (value) {
            null -> bindNull(index + 1)
            is Number -> bindLong(index + 1, value.toLong())
            is String -> bindText(index + 1, value)
            else -> error("Unsupported SQLite value type")
        }
    }
}

internal fun now(): Long = Clock.System.now().toEpochMilliseconds()

private val schema = listOf(
    "CREATE TABLE categories(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE, kind TEXT UNIQUE, media_type TEXT, scraper TEXT NOT NULL DEFAULT 'TMDB')",
    "CREATE TABLE settings(key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    """CREATE TABLE sources(account TEXT, id TEXT, path TEXT NOT NULL,
       category INTEGER REFERENCES categories(id) ON DELETE SET NULL, PRIMARY KEY(account, id))""",
    """CREATE TABLE files(account TEXT, id TEXT, added INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'PENDING',
       media TEXT, manual TEXT, signature TEXT, PRIMARY KEY(account, id))""",
    """CREATE TABLE memberships(account TEXT, source TEXT, file TEXT, name TEXT NOT NULL, path TEXT NOT NULL,
       parsed TEXT NOT NULL, available INTEGER NOT NULL, batch INTEGER NOT NULL, PRIMARY KEY(account, source, file),
       FOREIGN KEY(account, source) REFERENCES sources(account, id) ON DELETE CASCADE,
       FOREIGN KEY(account, file) REFERENCES files(account, id))""",
    "CREATE INDEX memberships_file ON memberships(account, file, available)",
    """CREATE TABLE scans(id INTEGER PRIMARY KEY AUTOINCREMENT, account TEXT, source TEXT, state TEXT,
       started INTEGER NOT NULL, finished INTEGER)""",
    """CREATE TABLE staged(batch INTEGER REFERENCES scans(id), id TEXT, name TEXT NOT NULL, path TEXT NOT NULL,
       parsed TEXT NOT NULL, PRIMARY KEY(batch, id))""",
    "CREATE TABLE bindings(account TEXT, local_key TEXT, media TEXT NOT NULL, PRIMARY KEY(account, local_key))",
    """CREATE TABLE watches(account TEXT, file TEXT, position INTEGER NOT NULL, duration INTEGER NOT NULL,
       updated INTEGER NOT NULL, PRIMARY KEY(account, file))""",
)

private val metadataSchema = listOf(
    """CREATE TABLE works(id TEXT PRIMARY KEY, kind TEXT NOT NULL, tmdb_id INTEGER NOT NULL,
       title TEXT NOT NULL, original TEXT NOT NULL, year INTEGER, overview TEXT NOT NULL, poster TEXT, backdrop TEXT,
       collection_id INTEGER, collection_title TEXT, collection_poster TEXT, collection_backdrop TEXT,
       collection_checked INTEGER NOT NULL, runtime_minutes INTEGER, cast_checked INTEGER NOT NULL DEFAULT 0,
       collection_external_id TEXT)""",
    """CREATE TABLE work_genres(media TEXT REFERENCES works(id) ON DELETE CASCADE, ordinal INTEGER, name TEXT NOT NULL,
       PRIMARY KEY(media, ordinal))""",
    """CREATE TABLE work_credits(media TEXT REFERENCES works(id) ON DELETE CASCADE, ordinal INTEGER, name TEXT NOT NULL,
       role TEXT NOT NULL, portrait TEXT, person_id INTEGER, PRIMARY KEY(media, ordinal))""",
    """CREATE TABLE work_seasons(media TEXT REFERENCES works(id) ON DELETE CASCADE, ordinal INTEGER, season INTEGER NOT NULL,
       title TEXT NOT NULL, episode_count INTEGER, poster TEXT, PRIMARY KEY(media, ordinal))""",
    """CREATE TABLE seasons(media TEXT, season INTEGER, poster TEXT, titles_loaded INTEGER NOT NULL,
       PRIMARY KEY(media, season))""",
    """CREATE TABLE episodes(media TEXT, season INTEGER, number INTEGER, title TEXT NOT NULL, overview TEXT NOT NULL,
       reported_season INTEGER, still TEXT, runtime_minutes INTEGER, PRIMARY KEY(media, season, number),
       FOREIGN KEY(media, season) REFERENCES seasons(media, season) ON DELETE CASCADE)""",
    """CREATE TABLE video_files(account TEXT, file TEXT, size_bytes INTEGER, codec TEXT, duration_seconds INTEGER,
       PRIMARY KEY(account, file), FOREIGN KEY(account, file) REFERENCES files(account, id) ON DELETE CASCADE)""",
)

