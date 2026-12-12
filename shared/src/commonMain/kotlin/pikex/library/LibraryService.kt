package pikex.library

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ScanProgress(
    val source: String,
    val phase: String,
    val directories: Int = 0,
    val videos: Int = 0,
    val error: String? = null,
    val totalVideos: Int? = null,
)

class CatalogFailure(val reason: String) : RuntimeException(reason)

class LibraryService(
    private val drive: Drive,
    private val store: LibraryStore,
    private val metadata: MetadataProvider,
    private val jav: MetadataProvider?,
    private val driveError: (Exception) -> String,
) {
    constructor(drive: Drive, store: LibraryStore, metadata: MetadataProvider, driveError: (Exception) -> String) :
        this(drive, store, metadata, null, driveError)

    private val scanLock = Mutex()
    private val matchLock = Mutex()

    suspend fun lineage(id: String): List<Folder> {
        var current = id
        val visited = mutableSetOf<String>()
        val reverse = mutableListOf<Folder>()
        while (current.isNotEmpty()) {
            check(visited.add(current)) { "目录层级重复" }
            val folder = drive.folder(current)
            check(folder.id == current)
            reverse.add(folder)
            current = folder.parentId
        }
        return reverse.asReversed()
    }

    fun scan(account: String, sources: List<Source>, category: Category? = null): Flow<ScanProgress> = flow {
        scanLock.withLock {
            for (source in sources) {
                if (category != null && source.category != null && source.category.id != category.id) continue
                val automaticKind = category?.kind.takeIf { source.category == null }
                if (category != null && source.category == null && automaticKind == null) continue
                val known = if (automaticKind != null) store.videos(account).associateBy { it.video.id } else emptyMap()
                val batch = store.beginScan(account, source)
                var directories = 0
                var videos = 0
                var path = source.path
                try {
                    emit(ScanProgress(path, "正在读取目录"))
                    val ancestors = lineage(source.id)
                    path = ancestors.path()
                    val queue = ArrayDeque(listOf(Directory(source.id, ancestors)))
                    val visited = mutableSetOf(source.id)
                    while (queue.isNotEmpty()) {
                        currentCoroutineContext().ensureActive()
                        val results = coroutineScope {
                            List(minOf(queue.size, 4)) { queue.removeFirst() }.map { directory ->
                                async { scanDirectory(directory, source) }
                            }.awaitAll()
                        }
                        for (result in results) {
                            result.folders.filter { visited.add(it.id) }.forEach(queue::addLast)
                            val selected = if (automaticKind == null) result.videos else result.videos.filter { video ->
                                val existing = known[video.id]?.takeIf { it.video.parsed == video.parsed }?.metadata
                                video.parsed.libraryKind(existing?.key?.kind) == automaticKind
                            }
                            store.stage(batch, selected)
                            directories++
                            videos += selected.size
                        }
                        emit(ScanProgress(path, "正在扫描", directories, videos))
                    }
                    currentCoroutineContext().ensureActive()
                    store.commitScan(account, source, path, batch, automaticKind, known)
                } catch (error: CancellationException) {
                    withContext(NonCancellable) { store.abortScan(batch, true) }
                    throw error
                } catch (error: Exception) {
                    store.abortScan(batch, false)
                    emit(ScanProgress(path, "扫描失败", directories, videos, driveError(error)))
                    continue
                }
                emit(ScanProgress(path, "已入库", directories, videos))
            }
        }
    }

    suspend fun entries(parentId: String): List<CloudEntry> = buildList {
        pages(parentId) { addAll(it) }
    }.distinctBy(CloudEntry::id)

    private data class Directory(val id: String, val ancestors: List<Folder>)
    private data class DirectoryResult(val folders: List<Directory>, val videos: List<Video>)

    private suspend fun scanDirectory(directory: Directory, source: Source): DirectoryResult {
        val folders = mutableListOf<Directory>()
        val files = mutableListOf<CloudEntry>()
        pages(directory.id) { entries ->
            for (entry in entries) {
                if (entry.folder) {
                    folders.add(Directory(entry.id, directory.ancestors + Folder(entry.id, entry.name, directory.id)))
                } else if (isVideo(entry.name)) {
                    files.add(entry)
                }
            }
        }
        val sourceType = source.category?.mediaType
        val forced = source.category?.kind?.takeIf { it == LibraryKind.ANIME }
        val numberedSeries = directory.id != source.id && files.size > 1 &&
            files.mapNotNull { standaloneEpisode(it.name.substringBeforeLast('.')) }.distinct().size == files.size
        val path = directory.ancestors.path().trimEnd('/')
        return DirectoryResult(folders, files.map { entry ->
            Video(entry.id, entry.name, "$path/${entry.name}",
                parseName(entry.name, directory.ancestors, forced, sourceType, numberedSeries,
                    singleVideoFolder = files.size == 1, sourceFolderId = source.id))
        })
    }

    private suspend fun pages(parentId: String, consume: (List<CloudEntry>) -> Unit) {
        val seen = mutableSetOf<String>()
        var token: String? = null
        do {
            currentCoroutineContext().ensureActive()
            val page = drive.list(parentId, token)
            consume(page.entries)
            token = page.next?.takeIf { it.isNotBlank() }
            if (token != null && !seen.add(token)) throw CatalogFailure("PikPak 返回重复分页，目录未完整读取")
        } while (token != null)
    }

    fun scrape(account: String, mergeMovies: Boolean = false, replaceMetadata: Boolean = false,
        categoryId: Long? = null, fileIds: Set<String>? = null, skipMatched: Boolean = false): Flow<ScanProgress> = flow {
        matchLock.withLock {
            val videos = store.videos(account).filter {
                (categoryId == null || categoryId in it.categories) && (fileIds == null || it.video.id in fileIds) &&
                    (!skipMatched || it.metadata == null)
            }
            val categories = store.categories()
            val groups = videos.groupBy {
                val scraper = categories.scraperFor(it.categories)
                if (scraper == Scraper.JAV) {
                    val code = javCode(it.video.name) ?: javCode(it.video.path.substringBeforeLast('/').substringAfterLast('/'))
                    Triple(scraper, code ?: it.video.parsed.localKey, code)
                } else Triple(scraper, it.video.parsed.localKey, null)
            }
            val total = videos.size
            val searches = mutableMapOf<Triple<MediaKind, String, Int?>, List<Metadata>>()
            val details = mutableMapOf<MetaId, Metadata>()
            val seasons = mutableMapOf<Pair<MetaId, Int>, SeasonDetails>()
            suspend fun detailsFor(key: MetaId): Metadata =
                details[key] ?: provider(key.scraper).details(key).also { details[key] = it }

            suspend fun refreshedSeasons(key: MetaId, files: List<Video>): Map<Int, SeasonDetails> {
                if (key.kind != MediaKind.TV) return emptyMap()
                val numbers = (files.mapNotNull { it.parsed.season } + store.cachedSeasons(key)).distinct()
                return numbers.associateWith { number ->
                    val id = key to number
                    seasons[id] ?: (metadata.seasonDetails(key, number) ?: SeasonDetails(emptyList()))
                        .also { seasons[id] = it }
                }
            }
            var done = 0
            val failures = mutableMapOf<Scraper, Int>()
            val failedScrapers = mutableSetOf<Scraper>()
            if (total > 0) emit(ScanProgress("媒体信息", "正在刮削", totalVideos = total))
            for ((group, files) in groups) {
                currentCoroutineContext().ensureActive()
                val (scraper, _, code) = group
                if (scraper in failedScrapers) {
                    done += files.size
                    continue
                }
                val automatic = files.filter {
                    it.metadata?.key?.scraper != scraper || (!it.manual && replaceMetadata)
                }
                val pending = automatic.map { it.video }
                val name = pending.firstOrNull()?.parsed
                var saved = false
                try {
                    if (name != null) {
                        val info = if (scraper == Scraper.JAV) code?.let {
                            val key = MetaId(MediaKind.MOVIE, 0, it)
                            details[key] ?: provider(scraper).search(MediaKind.MOVIE, it).firstOrNull { found -> found.key == key }?.also { found ->
                                details[found.key] = found
                            }
                        } else {
                            val key = name.explicit ?: if (name.title.isBlank()) null else {
                            suspend fun search(kind: MediaKind, year: Int?): List<Metadata> {
                                val query = Triple(kind, name.title, year)
                                return searches[query] ?: metadata.search(kind, name.title, year).also { searches[query] = it }
                            }
                            val candidates = name.candidates.flatMap { kind ->
                                val results = search(kind, name.year)
                                val canDropYear = kind == MediaKind.MOVIE || name.candidates.size == 1
                                if (results.isEmpty() && name.year != null && canDropYear) search(kind, null) else results
                            }
                                chooseMatch(name, candidates)?.key
                            }
                            key?.let { detailsFor(it) }
                        }
                        val updatedSeasons = if (info != null && replaceMetadata) refreshedSeasons(info.key, pending) else emptyMap()
                        store.match(account, pending, if (info == null) MatchState.REVIEW else MatchState.MATCHED, info, updatedSeasons)
                        saved = true
                        if (info != null && !replaceMetadata) loadSeasons(info.key, pending)
                    }
                    val existing = files.filter { it.metadata?.key?.scraper == scraper && (!replaceMetadata || it.manual) }
                    for ((key, matched) in existing.groupBy { it.metadata!!.key }) {
                        if (replaceMetadata) {
                            val refreshed = detailsFor(key)
                            store.replaceMetadata(refreshed, refreshedSeasons(key, matched.map { it.video }))
                            continue
                        }
                        if (mergeMovies && key.kind == MediaKind.MOVIE && matched.any { it.metadata?.collectionChecked == false }) {
                            store.saveMetadata(detailsFor(key))
                        }
                        loadSeasons(key, matched.map { it.video })
                    }
                    failures.remove(scraper)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val unmatched = automatic.filter { it.metadata == null }.map { it.video }
                    if (unmatched.isNotEmpty() && !saved) {
                        store.match(account, unmatched, MatchState.FAILED)
                    }
                    emit(ScanProgress(scraper.name, "刮削请求失败", videos = done, error = metadataError(error), totalVideos = total))
                    val consecutiveFailures = (failures[scraper] ?: 0) + 1
                    failures[scraper] = consecutiveFailures
                    if (error is CatalogFailure || consecutiveFailures >= 3) {
                        failedScrapers += scraper
                    }
                }
                done += files.size
                emit(ScanProgress(scraper.name, "正在刮削", videos = done, totalVideos = total))
            }
        }
    }

    suspend fun bind(account: String, files: List<Video>, key: MetaId, season: Int? = null,
        seasonFiles: Set<String> = emptySet()): String? = matchLock.withLock {
        val details = provider(key.scraper).details(key)
        if (season != null && (key.kind != MediaKind.TV || details.seasons.none { it.number == season })) {
            throw CatalogFailure("TMDB 没有这一季")
        }
        store.bind(account, files, details, season, seasonFiles)
        try {
            if (season == null) loadSeasons(key, files)
            else if (!store.hasSeason(key, season)) {
                store.saveSeason(key, season, metadata.seasonDetails(key, season) ?: SeasonDetails(emptyList()))
            }
            null
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            metadataError(error)
        }
    }

    suspend fun refreshPoster(key: MetaId, season: Int?, download: suspend () -> String) = matchLock.withLock {
        store.updatePoster(key, season, download())
    }

    private fun provider(scraper: Scraper): MetadataProvider = if (scraper == Scraper.JAV)
        jav ?: throw CatalogFailure("JAV 刮削器未配置") else metadata

    private suspend fun loadSeasons(key: MetaId, files: List<Video>) {
        if (key.kind != MediaKind.TV) return
        files.mapNotNull { it.parsed.season }.distinct().filterNot { store.hasSeason(key, it) }.forEach { season ->
            store.saveSeason(key, season, metadata.seasonDetails(key, season) ?: SeasonDetails(emptyList()))
        }
    }
}

fun List<Folder>.path(): String = joinToString("/", prefix = "/") { it.name }

fun metadataError(error: Exception): String =
    (error as? CatalogFailure)?.reason ?: "刮削请求未完成，请检查网络或代理"
