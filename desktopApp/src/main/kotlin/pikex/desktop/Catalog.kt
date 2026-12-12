package pikex.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pikex.library.*
import pikex.platform.Tmdb

internal fun LibraryView.posterCatalog(mergeMovies: Boolean): Pair<List<Work>, List<Pair<Category, List<Work>>>> {
    val hidden = categories.filter { it.hidden }.map { it.id }.toSet()
    val categoriesToShow = categories.filterNot { it.hidden }
    val byId = categoriesToShow.associate { it.id to mutableListOf<IndexedVideo>() }
    val visible = ArrayList<IndexedVideo>(videos.size)
    for (video in videos) {
        for (id in video.categories) byId[id]?.add(video)
        if (video.categories.isEmpty() || video.categories.any { it !in hidden }) visible.add(video)
    }
    val works = visible.works(mergeMovies).sortedByDescending(Work::added)
    val shelves = categoriesToShow.map { category ->
        category to byId.getValue(category.id).works(mergeMovies).sortedByDescending(Work::added)
    }
    return works to shelves
}

@Composable
internal fun MediaBrowser(app: DesktopState, categoryId: Long?, query: String, details: (Work) -> Unit, play: (String, String) -> Unit, library: () -> Unit) {
    val snapshot = app.view
    val mergeMovies = app.mergeMovies
    val catalog = key(app.account) {
        val result by produceState<Pair<List<Work>, List<Pair<Category, List<Work>>>>?>(null, snapshot.videos, snapshot.categories, mergeMovies) {
            value = withContext(Dispatchers.Default) { snapshot.posterCatalog(mergeMovies) }
        }
        result
    }
    if (catalog == null && snapshot.videos.isNotEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("正在整理海报墙") }
        return
    }
    HomeContent(app.tmdb, catalog?.first.orEmpty(), details, play, library, catalog?.second.orEmpty(),
        snapshot.categories.find { it.id == categoryId }, query,
        app.posterSize, app::setPosterSize, app = app, sortedByNewest = true)
}
internal fun List<Work>.matching(query: String): List<Work> {
    val text = query.trim()
    if (text.isEmpty()) return this
    return filter { work -> work.title.contains(text, true) || work.metadata?.original?.contains(text, true) == true ||
        work.files.any { it.video.parsed.original.contains(text, true) } }
}

@Composable
internal fun MatchDialog(app: DesktopState, work: Work, initialSeason: Int? = null, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val scraper = app.view.categories.scraperFor(work.files.flatMap { it.categories }.toSet())
    val isJav = scraper == Scraper.JAV
    var search by remember { mutableStateOf(
        if (isJav) work.metadata?.key?.javCode ?: javCode(work.first.video.name) ?: work.title else work.title
    ) }
    var id by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(work.metadata?.key?.kind ?: work.first.video.parsed.candidates.first()) }
    var items by remember { mutableStateOf<List<Metadata>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var show by remember { mutableStateOf<Metadata?>(null) }
    val localGroups = remember(work) { work.filesBySeason() }
    var localSeason by remember { mutableStateOf(initialSeason?.takeIf { it in localGroups } ?: localGroups.keys.singleOrNull()) }
    var menuOpen by remember { mutableStateOf(false) }
    fun submit(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { message = ""; action() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { message = metadataError(error) }
            finally { busy = false }
        }
    }
    fun bind(key: MetaId, season: Int? = null) = submit {
        val localIds = localSeason?.let(localGroups::get).orEmpty().map { it.video.id }.toSet()
        app.bind(work.files.map { it.video }, key, season, localIds)
        dismiss()
    }
    fun select(key: MetaId) {
        if (!isJav && key.kind == MediaKind.TV) submit { show = app.tmdb.details(key) }
        else bind(key)
    }
    val manual = if (isJav) javCode(search)?.let { MetaId(MediaKind.MOVIE, 0, it) }
        else id.toIntOrNull()?.takeIf { it > 0 }?.let { MetaId(kind, it) }
    AlertDialog(
        onDismissRequest = dismiss, title = { Text("修改 ${scraper.name} 匹配") }, dismissButton = { ActionTextButton(onClick = dismiss, shape = controlShape) { Text("关闭") } },
        confirmButton = { Button(enabled = !busy && (show != null || manual != null), onClick = {
            val selected = show
            if (selected != null) bind(selected.key) else manual?.let(::select)
        }, shape = controlShape) { Text(if (show != null) "匹配整部剧集" else if (isJav) "匹配" else "使用指定 ID") } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val selected = show
                if (selected != null) {
                    Text(selected.title)
                    if (localGroups.size > 1) Box {
                        ActionTextButton(onClick = { menuOpen = true }, enabled = !busy) {
                            val number = localSeason
                            Text(if (number == null) "选择本地季" else "本地 · " + seasonLabel(number, localGroups.getValue(number)))
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            localGroups.forEach { (number, files) ->
                                DropdownMenuItem(text = { Text(seasonLabel(number, files)) },
                                    onClick = { localSeason = number; menuOpen = false })
                            }
                        }
                    }
                    LazyColumn(Modifier.heightIn(max = 210.dp)) {
                        items(selected.seasons, key = { it.number }) { season ->
                            ActionTextButton(onClick = { bind(selected.key, season.number) }, enabled = !busy && localSeason != null) {
                                Text("匹配到 " + season.title.ifBlank { seasonLabel(season.number) })
                            }
                        }
                    }
                    ActionTextButton(onClick = { show = null }, enabled = !busy) { Text("返回搜索") }
                } else {
                if (!isJav) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MediaKind.entries.forEach { entry ->
                        FilterChip(kind == entry, onClick = { kind = entry; items = emptyList() },
                            label = { Text(if (entry == MediaKind.MOVIE) "电影" else "剧集") }, enabled = !busy)
                    }
                }
                OutlinedTextField(search, { search = it; message = "" }, label = { Text(if (isJav) "番号" else "片名") }, singleLine = true, enabled = !busy)
                if (!isJav) ActionOutlinedButton(onClick = { submit {
                    items = app.tmdb.search(kind, search.trim())
                    if (items.isEmpty()) message = "没有找到候选条目"
                } }, enabled = !busy && search.isNotBlank(), shape = controlShape) { Text("搜索 ${scraper.name}") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotBlank()) Text(message, color = foreground)
                if (items.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 190.dp)) {
                    items(items, key = { it.key.displayId }) { item ->
                        ActionTextButton(onClick = { select(item.key) }, enabled = !busy, shape = controlShape) {
                            Text(listOfNotNull(item.title, item.year?.toString(), "#${item.key.displayId}").joinToString(" · "))
                        }
                    }
                }
                if (!isJav) OutlinedTextField(id, { id = it.filter(Char::isDigit).take(10) },
                    label = { Text("TMDB ID") }, singleLine = true, enabled = !busy)
                }
                if (selected != null && busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (selected != null && message.isNotBlank()) Text(message, color = foreground)
            }
        },
    )
}

@Composable
internal fun Heading(title: String) = Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)

@Composable
internal fun SectionTitle(title: String) = Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)

@Composable
internal fun Section(title: String, subtitle: String? = null, rowState: LazyListState? = null,
    action: @Composable (() -> Unit)? = null, nested: Boolean = false, content: @Composable () -> Unit,
) {
    val modifier = when {
        rowState != null -> Modifier
        nested -> Modifier.fillMaxWidth()
        else -> Modifier.fillMaxWidth().background(panel, containerShape).padding(20.dp)
    }
    Column(modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (nested) Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Normal)
                else SectionTitle(title)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall)
            }
            action?.invoke()
        }
        content()
        if (rowState != null && (rowState.canScrollForward || rowState.canScrollBackward)) {
            HorizontalScrollbar(rememberScrollbarAdapter(rowState),
                modifier = Modifier.fillMaxWidth().height(8.dp).semantics { contentDescription = "滚动$title" },
                style = ScrollbarStyle(24.dp, 3.dp, RoundedCornerShape(2.dp), 120,
                    iconTint.copy(alpha = .24f), iconTint.copy(alpha = .5f)))
        }
    }
}

@Composable
internal fun PosterCard(tmdb: Tmdb, work: Work, modifier: Modifier = Modifier, open: () -> Unit) {
    Column(modifier) {
        MediaCover(tmdb, work, false, Modifier.fillMaxWidth().aspectRatio(2f / 3f), open)
        Text(work.title, Modifier.padding(top = 7.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyLarge)
        Text(work.description(), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, maxLines = 1)
    }
}

@Composable
internal fun MediaCover(tmdb: Tmdb, work: Work, wide: Boolean, modifier: Modifier, open: (() -> Unit)? = null) {
    val shape = controlShape
    var focused by remember { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val highlighted = focused || hovered
    val action = if (open == null) Modifier else Modifier.onFocusChanged { focused = it.isFocused }
        .border(if (highlighted) 2.dp else 0.dp, if (highlighted) MaterialTheme.colorScheme.primary else Color.Transparent, shape)
        .clickable(interactionSource = interactions, indication = null, onClickLabel = "打开 ${work.title}", onClick = open)
    Box(modifier.clip(shape).background(panel)
        .then(action), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(7.dp)) {
            AppIcon(if (wide) "play" else "movie", null, tint = iconTint, modifier = Modifier.size(24.dp))
            Text(work.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(work.kind.label, style = MaterialTheme.typography.labelSmall, color = foreground)
        }
        val custom = if (work.collection == null) work.files.firstNotNullOfOrNull(IndexedVideo::manualPoster) else null
        val poster = if (wide) custom ?: work.collection?.backdrop ?: work.metadata?.backdrop ?: work.primaryPoster() else work.primaryPoster()
        Art(tmdb, poster, wide, Modifier.matchParentSize())
    }
}

@Composable
internal fun Art(tmdb: Tmdb, path: String?, wide: Boolean, modifier: Modifier, portrait: Boolean = false,
    alignment: Alignment = Alignment.Center) {
    rememberArt(tmdb, path, wide, portrait)?.let {
        Image(it, null, modifier, alignment = alignment, contentScale = ContentScale.Crop)
    }
}

@Composable
internal fun rememberArt(tmdb: Tmdb, path: String?, wide: Boolean, portrait: Boolean = false, fallback: String? = null): ImageBitmap? {
    val revision by tmdb.posterRevision.collectAsState()
    var image by remember(tmdb, path, wide, portrait, fallback) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(tmdb, path, wide, portrait, fallback, revision) {
        if (path == null) return@LaunchedEffect
        try {
            image = withContext(Dispatchers.IO) {
                val bytes = tmdb.poster(path, wide, portrait = portrait)
                    ?: fallback?.takeIf { it != path }?.let { tmdb.poster(it, wide, portrait = portrait) }
                bytes?.let {
                    org.jetbrains.skia.Image.makeFromEncoded(it).use { it.toComposeImageBitmap() }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
        }
    }
    return image
}

internal fun Work.description() = listOfNotNull(kind.label, year?.toString()).joinToString(" · ")

internal fun Work.filesBySeason(): Map<Int, List<IndexedVideo>> {
    val fallback = files.mapNotNull { it.video.parsed.season }.distinct().singleOrNull()
        ?: metadata?.seasons?.filter { it.number > 0 }?.singleOrNull()?.number ?: 1
    val groupedFolders = files.groupBy { it.customSeasonFolder() }
    val matchedFolders = groupedFolders.mapValues { (_, entries) ->
        entries.mapNotNull { entry ->
            entry.episode?.takeIf { entry.manualSeason == null }?.let { it.season ?: entry.video.parsed.season }
        }
            .distinct().singleOrNull()
    }
    val folders = groupedFolders.keys.filterNotNull().filter { matchedFolders[it] == null }.sorted()
    return files.groupBy {
        val folder = it.customSeasonFolder()
        if (folder != null) matchedFolders[folder] ?: -(folders.indexOf(folder) + 1)
        else it.video.parsed.season ?: fallback
    }.entries.sortedBy { (local, entries) ->
        val season = entries.firstNotNullOfOrNull(IndexedVideo::manualSeason) ?: local
        when {
            season == 0 -> Int.MAX_VALUE
            season < 0 -> Int.MAX_VALUE - 1
            else -> season
        }
    }.associate { (local, entries) ->
        local to entries.sortedBy { it.displayEpisodeNumber() ?: Int.MAX_VALUE }
    }
}

internal fun IndexedVideo.displayEpisodeNumber(): Int? =
    episode?.number?.takeIf { manualSeason != null || video.parsed.episode != null } ?: video.parsed.episode

internal fun IndexedVideo.customSeasonFolder(): String? {
    val folders = video.path.substringBeforeLast('/').split('/')
    val root = folders.lastIndexOf(video.parsed.original)
    return folders.getOrNull(root + 1)?.takeIf { root >= 0 && pikex.library.folderSeason(it) == null }
}

internal fun Work.seasonPoster(season: Int, entries: List<IndexedVideo>): String? =
    entries.firstNotNullOfOrNull(IndexedVideo::manualSeasonPoster)
        ?: entries.firstNotNullOfOrNull(IndexedVideo::seasonPoster)
        ?: metadata?.seasons?.find { it.number == season }?.poster.takeIf { entries.none { it.manualSeason != null } }

internal fun Work.primaryPoster(): String? {
    collection?.poster?.let { return it }
    if (collection == null) files.firstNotNullOfOrNull(IndexedVideo::manualPoster)?.let { return it }
    if (mediaType == MediaKind.TV) {
        val seasons = filesBySeason()
        val season = seasons.keys.singleOrNull() ?: 1
        seasonPoster(season, seasons[season].orEmpty())?.let { return it }
        val firstAvailable = seasons.keys.firstOrNull { it > 0 } ?: seasons.keys.first()
        if (firstAvailable != season) seasonPoster(firstAvailable, seasons.getValue(firstAvailable))?.let { return it }
    }
    return metadata?.poster
}
