package pikex.library

import kotlinx.serialization.Serializable
import pikex.playback.PlaybackTransport

enum class LibraryKind(val label: String) { MOVIE("电影"), TV("电视"), ANIME("动漫"), OTHER("未分类") }

@Serializable
enum class MediaKind(val path: String, val label: String) { MOVIE("movie", "电影"), TV("tv", "剧集") }

enum class MatchState(val label: String) {
    PENDING("待刮削"), MATCHED("已匹配"), REVIEW("待确认"), FAILED("请求失败")
}

enum class Scraper { TMDB, JAV }

data class Category(val id: Long, val name: String, val kind: LibraryKind?, val mediaType: MediaKind? = null,
    val scraper: Scraper = Scraper.TMDB, val hidden: Boolean = false)

fun Collection<Category>.scraperFor(ids: Set<Long>): Scraper =
    if (any { it.id in ids && it.scraper == Scraper.JAV }) Scraper.JAV else Scraper.TMDB
data class Folder(val id: String = "", val name: String = "", val parentId: String = "")
data class CloudEntry(val id: String, val name: String, val folder: Boolean)
data class CloudPage(val entries: List<CloudEntry>, val next: String? = null)
data class Source(val id: String, val path: String, val category: Category? = null)

data class VideoFileInfo(val sizeBytes: Long? = null, val codec: String? = null, val durationSeconds: Long? = null)

interface Drive {
    suspend fun folder(id: String): Folder
    suspend fun list(parentId: String, pageToken: String?): CloudPage
    suspend fun resolve(fileId: String): MediaLink
    suspend fun thumbnail(fileId: String): String? = null
    suspend fun resolve(fileId: String, quality: PlaybackQuality): MediaLink {
        if (quality != PlaybackQuality.Original) throw CatalogFailure("此文件没有所选画质")
        return resolve(fileId)
    }
    suspend fun preparePlayback(fileId: String, quality: PlaybackQuality, startMs: Long): MediaLink = resolve(fileId, quality)
    suspend fun preparePlaybackRelay(fileId: String, quality: PlaybackQuality, startMs: Long): MediaLink =
        preparePlayback(fileId, quality, startMs)
}

data class PlaybackQuality(val id: String, val label: String) {
    companion object { val Original = PlaybackQuality("original", "原画") }
}

data class MediaLink(val url: String, val expiresAtSeconds: Long? = null,
    val qualities: List<PlaybackQuality> = listOf(PlaybackQuality.Original), val durationMillis: Long? = null,
    val transport: PlaybackTransport? = null, val bytesPerSecond: Long? = null) {
    override fun toString(): String = "MediaLink(expiresAtSeconds=$expiresAtSeconds)"
}

@Serializable
data class MediaName(
    val title: String,
    val original: String,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val localKey: String,
    val kind: LibraryKind,
    val candidates: List<MediaKind>,
    val explicit: MetaId?,
    val uncertainEpisode: Boolean,
    val alternateTitle: String? = null,
    val mediaTypeOverride: MediaKind? = null,
)

data class Video(val id: String, val name: String, val path: String, val parsed: MediaName)

internal fun MediaName.libraryKind(matched: MediaKind?): LibraryKind =
    if (kind == LibraryKind.ANIME) kind else when (matched) {
        MediaKind.MOVIE -> LibraryKind.MOVIE
        MediaKind.TV -> LibraryKind.TV
        null -> kind
    }

@Serializable
data class MetaId(val kind: MediaKind, val id: Int, val javCode: String? = null) {
    val scraper: Scraper get() = if (javCode == null) Scraper.TMDB else Scraper.JAV
    val displayId: String get() = javCode ?: id.toString()
    internal fun storageKey(): String = javCode?.let { "jav:$it" } ?: "${kind.path}:$id"
}

private val javCodePattern = Regex("""(?i)(?<![a-z0-9])(FC2[ _.-]*PPV[ _.-]*[0-9]{3,10}|[a-z]{2,10}[ _.-]*[0-9]{3,8})(?![a-z0-9])""")

fun javCode(text: String): String? {
    val match = javCodePattern.find(text)?.value?.uppercase() ?: return null
    val number = match.takeLastWhile(Char::isDigit)
    val prefix = match.dropLast(number.length).filter(Char::isLetterOrDigit)
    if (prefix in setOf("HEVC", "XVID", "HDR", "H264", "H265", "AV1")) return null
    return if (prefix == "FC2PPV") "FC2-PPV-$number" else "$prefix-${number.trimStart('0').padStart(3, '0')}"
}

@Serializable
data class Metadata(
    val key: MetaId,
    val title: String,
    val original: String,
    val year: Int?,
    val overview: String,
    val poster: String?,
    val backdrop: String? = null,
    val seasons: List<SeasonMetadata> = emptyList(),
    val collection: MovieCollection? = null,
    val collectionChecked: Boolean = false,
    val genres: List<String> = emptyList(),
    val credits: List<MediaCredit> = emptyList(),
    val runtimeMinutes: Int? = null,
    val castChecked: Boolean = false,
)

@Serializable
data class MediaCredit(val name: String, val role: String, val portrait: String? = null, val personId: Int? = null)

@Serializable
data class MovieCollection(val id: Int, val title: String, val poster: String?, val backdrop: String?, val javId: String? = null) {
    val groupId: String get() = javId?.let { "jav:$it" } ?: id.toString()
}

@Serializable
data class SeasonMetadata(val number: Int, val title: String = "", val episodeCount: Int? = null, val poster: String? = null)

@Serializable
data class Episode(val number: Int, val title: String, val overview: String = "", val season: Int? = null,
    val still: String? = null, val runtimeMinutes: Int? = null)

@Serializable
data class SeasonDetails(val episodes: List<Episode>, val poster: String? = null, val titlesLoaded: Boolean = true)

interface MetadataProvider {
    suspend fun search(kind: MediaKind, title: String, year: Int? = null): List<Metadata>
    suspend fun details(key: MetaId): Metadata
    suspend fun season(key: MetaId, number: Int): List<Episode>?
    suspend fun seasonDetails(key: MetaId, number: Int): SeasonDetails? = season(key, number)?.let { SeasonDetails(it) }
}

data class Watch(val position: Long = 0, val duration: Long = 0, val updated: Long = 0) {
    val completed: Boolean get() = duration > 0 && position >= (duration * 0.95).toLong()
    val resumeAt: Long get() = if (completed) 0 else position
}

data class IndexedVideo(
    val video: Video,
    val categories: Set<Long>,
    val added: Long,
    val state: MatchState,
    val metadata: Metadata?,
    val manual: Boolean,
    val episode: Episode?,
    val watch: Watch,
    val seasonEpisodeCount: Int? = null,
    val seasonPoster: String? = null,
    val manualPoster: String? = null,
    val manualSeasonPoster: String? = null,
    val manualSeason: Int? = null,
    val manualSeasonWork: MetaId? = null,
)

data class Work(val key: String, val files: List<IndexedVideo>) {
    val first: IndexedVideo get() = files.first()
    val metadata: Metadata? get() = first.metadata
    val collection: MovieCollection? get() = metadata?.collection?.takeIf {
        key.startsWith("collection:") && files.any { file -> file.metadata?.key != metadata?.key }
    }
    val title: String get() = collection?.title?.takeIf { it.isNotBlank() } ?: metadata?.title ?: first.video.parsed.title
    val year: Int? get() = metadata?.year ?: first.video.parsed.year
    val kind: LibraryKind get() = if (first.video.parsed.kind == LibraryKind.ANIME) LibraryKind.ANIME else when (mediaType) {
        MediaKind.MOVIE -> LibraryKind.MOVIE
        MediaKind.TV -> LibraryKind.TV
        null -> first.video.parsed.kind
    }
    val mediaType: MediaKind? get() = metadata?.key?.kind ?: first.video.parsed.explicit?.kind ?: first.video.parsed.candidates.singleOrNull()
    val added: Long = files.maxOfOrNull { it.added } ?: 0L
    val resume: IndexedVideo? = files.asSequence().filter { it.watch.resumeAt >= 5_000 }
        .maxByOrNull { kotlin.math.abs(it.watch.updated) }
    val playable: IndexedVideo get() = resume ?: files.first()

    fun movies(): List<Work> = files.groupBy { requireNotNull(it.metadata).key.storageKey() }.map { (id, entries) ->
        Work(id, entries)
    }
}

private val episodeOrder = compareBy<IndexedVideo>(
    { it.video.parsed.season ?: Int.MAX_VALUE },
    { it.video.parsed.episode ?: Int.MAX_VALUE },
    { it.video.path },
)
private val collectionOrder = compareBy<IndexedVideo> { it.metadata?.year ?: Int.MAX_VALUE }.then(episodeOrder)

fun List<IndexedVideo>.works(mergeMovies: Boolean = false): List<Work> = groupBy { file ->
    val key = file.metadata?.key
    val local = file.video.parsed.localKey
    when {
        key?.kind == MediaKind.TV -> key.storageKey()
        key?.kind != MediaKind.MOVIE -> local
        key.javCode != null && !mergeMovies -> key.storageKey()
        !mergeMovies -> "${key.storageKey()}:$local"
        else -> file.metadata.collection?.groupId?.let { "collection:$it" } ?: key.storageKey()
    }
}.map { (key, files) ->
    val order = if (key.startsWith("collection:")) collectionOrder else episodeOrder
    Work(key, if (files.size == 1) files else files.sortedWith(order))
}
