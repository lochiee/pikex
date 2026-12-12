package pikex.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import pikex.library.*
import pikex.platform.Tmdb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.dialogs.FileKitDialogParent
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.openFilePicker
import java.awt.KeyboardFocusManager
import java.nio.file.Path
import java.util.Locale

@Composable
internal fun CollectionPage(tmdb: Tmdb, collection: Work, movies: List<Work>, back: () -> Unit,
    state: LazyGridState = rememberLazyGridState(), open: (Work) -> Unit) {
    LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(32.dp),
        state = state, horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionTextButton(onClick = back, shape = controlShape) {
                    AppIcon("back", null)
                    Text("返回", Modifier.padding(start = 6.dp))
                }
                Heading(collection.title)
            }
        }
        items(movies, key = Work::key) { movie -> PosterCard(tmdb, movie) { open(movie) } }
    }
}

@Composable
internal fun DetailPage(app: DesktopState, work: Work, back: () -> Unit, play: (String, String) -> Unit) {
    var matching by remember(work.key) { mutableStateOf(false) }
    var matchSeason by remember(work.key) { mutableStateOf<Int?>(null) }
    var posterSeason by remember(work.key) { mutableStateOf<Int?>(null) }
    var posterFiles by remember(work.key) { mutableStateOf<List<IndexedVideo>?>(null) }
    val owner = app.account
    val fileInfo: (suspend (String) -> VideoFileInfo?)? = remember(app, owner, app.connected) {
        if (owner == null) null else { file -> app.detailVideoInfo(owner, file) }
    }
    val metadata = work.metadata
    LaunchedEffect(metadata?.key, metadata?.castChecked) {
        if (metadata != null && !metadata.castChecked) {
            try { app.refreshCast(metadata.key) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { }
        }
    }
    DetailContent(app.tmdb, work, back, play, { season -> matchSeason = season; matching = true }, app.account != null && !app.scanning,
        cover = { entry -> if (owner != null && entry.metadata != null) app.episodeArtwork.get(owner, entry.video.id, allowCloud = app.connected) {
            app.tmdb.poster(entry.episode?.still, true)
        } else app.tmdb.poster(entry.episode?.still, true) },
        editPoster = { season, files -> posterSeason = season; posterFiles = files },
        fileInfo = fileInfo, rescrape = { app.rescrapeWork(work) })
    if (matching) MatchDialog(app, work, matchSeason) { matching = false }
    posterFiles?.let { files -> PosterDialog(app, work, posterSeason, files) { posterFiles = null } }
}

@Composable
internal fun PosterDialog(app: DesktopState, work: Work, season: Int?, seasonFiles: List<IndexedVideo>,
    pickImage: suspend () -> Path? = { pickLocalImage("选择海报图片") }, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var editSeason by remember { mutableStateOf(season != null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val target = season.takeIf { editSeason }
    val files = if (target == null) work.files else seasonFiles
    val hasCustom = files.any { if (target == null) it.manualPoster != null else it.manualSeasonPoster != null }
    fun change(closeAfter: Boolean = true, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try { action(); if (closeAfter) close() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { message = (error as? CatalogFailure)?.reason ?: "海报操作失败，请检查图片或网络" }
            finally { busy = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("管理海报") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (season != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!editSeason, { editSeason = false; message = "" }, { Text("作品") }, enabled = !busy)
                FilterChip(editSeason, { editSeason = true; message = "" }, { Text(seasonLabel(season, seasonFiles)) }, enabled = !busy)
            }
            val binding = if (target != null) seasonFiles.firstOrNull { it.manualSeason != null } else null
            val key = binding?.manualSeasonWork ?: work.metadata?.key
            val remoteSeason = binding?.manualSeason ?: target
            ActionOutlinedButton(onClick = { if (key != null) change { app.refreshPoster(key, remoteSeason) } },
                enabled = !busy && key != null && (remoteSeason == null || remoteSeason >= 0)) {
                Text("刷新在线海报")
            }
            ActionOutlinedButton(onClick = {
                change(closeAfter = false) {
                    val image = pickImage() ?: return@change
                    app.setManualPoster(files.map { it.video }, target != null, image)
                    close()
                }
            }, enabled = !busy) { Text("选择本地图片") }
            if (hasCustom) ActionTextButton(onClick = { change { app.setManualPoster(files.map { it.video }, target != null, null) } },
                enabled = !busy) { Text("恢复自动海报") }
            if (key == null) Text("匹配条目后可刷新在线海报。", style = MaterialTheme.typography.bodySmall)
            if (message.isNotBlank()) Text(message)
        }
    }, confirmButton = { ActionTextButton(onClick = close, enabled = !busy) { Text("关闭") } })
}

internal suspend fun pickLocalImage(title: String): Path? {
    val parent = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow?.let(FileKitDialogParent::awt)
    return FileKit.openFilePicker(
        type = FileKitType.File("jpg", "jpeg", "png", "webp"),
        dialogSettings = FileKitDialogSettings(title = title, parent = parent),
    )?.file?.toPath()
}

@Composable
internal fun DetailContent(tmdb: Tmdb, work: Work, back: () -> Unit, play: (String, String) -> Unit,
    match: (Int?) -> Unit, canMatch: Boolean = true, cover: suspend (IndexedVideo) -> ByteArray? = { null },
    editPoster: ((Int?, List<IndexedVideo>) -> Unit)? = null, fileInfo: (suspend (String) -> VideoFileInfo?)? = null,
    rescrape: (() -> Unit)? = null) {
    val television = work.mediaType == MediaKind.TV
    val seasons = remember(work) { work.filesBySeason() }
    var selectedSeason by rememberSaveable(work.key) { mutableStateOf<Int?>(null) }
    var more by remember { mutableStateOf(false) }
    val feed = rememberLazyListState()
    val seasonRow = rememberLazyListState()
    LaunchedEffect(work.key, selectedSeason) { feed.scrollToItem(0) }
    LaunchedEffect(seasons.keys) { selectedSeason?.let { if (it !in seasons) selectedSeason = null } }
    val seasonFiles = selectedSeason?.let(seasons::get)
    val coverSeason = if (television) selectedSeason?.takeIf { it in seasons } ?: seasons.keys.singleOrNull() else null
    val playable = seasonFiles?.let { Work(work.key, it).playable } ?: work.playable
    val movieInfo = if (television) null else rememberFileInfo(playable.video.id, fileInfo)
    val credits = work.metadata?.takeIf { it.castChecked }?.credits.orEmpty().take(10)
    val infoFiles = if (television) {
        val currentSeason = seasonFiles ?: seasons.values.singleOrNull()
        listOfNotNull(currentSeason?.minWithOrNull(compareBy(
            { it.video.parsed.episode ?: Int.MAX_VALUE }, { it.video.path },
        )))
    } else work.files
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().semantics { contentDescription = "内容详情" }, state = feed,
            contentPadding = PaddingValues(32.dp), verticalArrangement = Arrangement.spacedBy(28.dp)) {
            item {
                ActionTextButton(onClick = { if (selectedSeason != null) selectedSeason = null else back() }, shape = controlShape) {
                    AppIcon("back", null)
                    Text(if (selectedSeason != null) "所有季" else "返回", Modifier.padding(start = 6.dp))
                }
                BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                    val posterWidth = (maxWidth * .25f).coerceIn(140.dp, 220.dp)
                    Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                        val poster = Modifier.width(posterWidth).aspectRatio(2f / 3f)
                        if (selectedSeason != null && coverSeason != null) {
                            SeasonCover(tmdb, work, coverSeason, seasons.getValue(coverSeason), poster)
                        } else {
                            MediaCover(tmdb, work, false, poster)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Row(verticalAlignment = Alignment.Top) {
                                Text(work.title, Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                                Box {
                                    IconButton(onClick = { more = true }) { AppIcon("more", "更多操作") }
                                    DropdownMenu(more, { more = false }) {
                                        DropdownMenuItem(text = { Text("修改匹配") }, enabled = canMatch,
                                            onClick = { more = false; match(selectedSeason) })
                                        if (rescrape != null) DropdownMenuItem(text = { Text("重新刮削此条目") }, enabled = canMatch,
                                            onClick = { more = false; rescrape() })
                                        if (editPoster != null) DropdownMenuItem(text = { Text("管理海报") }, enabled = canMatch,
                                            onClick = { more = false; editPoster(coverSeason, coverSeason?.let(seasons::get).orEmpty()) })
                                    }
                                }
                            }
                            val runtime = if (work.mediaType == MediaKind.MOVIE) {
                                runtimeLabel(work.metadata?.runtimeMinutes, movieInfo?.durationSeconds)
                            } else null
                            Text(listOfNotNull(work.description(), runtime).joinToString(" · "))
                            work.metadata?.genres?.takeIf { it.isNotEmpty() }
                                ?.let { Text(it.joinToString(" / "), style = MaterialTheme.typography.bodyMedium) }
                            work.metadata?.original?.takeIf { it.isNotBlank() && it != work.title }
                                ?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            if (!television) Text(playable.state.label + if (playable.manual) " · 手动匹配" else "", style = MaterialTheme.typography.bodySmall)
                            Button(onClick = { play(playable.video.id, if (television) work.title else playable.metadata?.title ?: work.title) }, shape = controlShape) {
                                AppIcon("play", null, tint = LocalContentColor.current)
                                Text(if (playable.watch.resumeAt >= 5_000) "继续观看 · ${timeLabel(playable.watch.resumeAt)}" else "播放",
                                    Modifier.padding(start = 8.dp))
                            }
                            if (television && playable.video.parsed.episode != null) Text(
                                "接下来播放 · ${seasonLabel(coverSeason ?: playable.video.parsed.season, listOf(playable))} · 第 ${playable.episode?.number ?: playable.video.parsed.episode} 集",
                                style = MaterialTheme.typography.bodySmall)
                            work.metadata?.overview?.takeIf(String::isNotBlank)
                                ?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                        }
                    }
                }
            }
            if (television) {
                if (seasons.size > 1 && selectedSeason == null) item {
                    Section("所有季", "${seasons.size} 季", seasonRow) {
                        LazyRow(state = seasonRow, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            items(seasons.keys.toList(), key = { it }) { season ->
                                Surface(onClick = { selectedSeason = season }, color = Color.Transparent, shape = controlShape) {
                                    Column(Modifier.width(148.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        val files = seasons.getValue(season)
                                        SeasonCover(tmdb, work, season, files, Modifier.fillMaxWidth().aspectRatio(2f / 3f))
                                        Text(seasonLabel(season, files), style = MaterialTheme.typography.titleMedium)
                                        Text(episodeCountLabel(files), style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                } else if (seasons.isNotEmpty()) item(key = "episodes/${selectedSeason ?: seasons.keys.first()}") {
                    val season = selectedSeason?.takeIf { it in seasons } ?: seasons.keys.first()
                    EpisodeShelf(season, seasons.getValue(season), work, play, cover)
                }
            } else if (work.files.size > 1) {
                items(work.files, key = { it.video.id }) { entry ->
                    val title = entry.metadata?.title ?: entry.video.parsed.title
                    ListItem(headlineContent = { Text(entry.video.name) },
                        trailingContent = {
                            ActionTextButton(onClick = { play(entry.video.id, title) }) { Text("播放") }
                        }, colors = ListItemDefaults.colors(containerColor = panel))
                }
            }
            if (credits.isNotEmpty()) item(key = "credits") { CreditsShelf(tmdb, credits) }
            if (fileInfo != null && infoFiles.isNotEmpty()) {
                item(key = "file-info-heading") { SectionTitle("文件信息") }
                items(infoFiles, key = { "file-info/${it.video.id}" }) { entry ->
                    val info = if (!television && entry.video.id == playable.video.id) movieInfo
                        else rememberFileInfo(entry.video.id, fileInfo)
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(entry.video.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(info?.label() ?: "—", style = MaterialTheme.typography.bodySmall, color = iconTint)
                    }
                }
            }
        }
    }
}

@Composable
private fun CreditsShelf(tmdb: Tmdb, credits: List<MediaCredit>) {
    val row = rememberLazyListState()
    Section("演员", rowState = row) {
        LazyRow(state = row, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            items(credits) { credit ->
                Column(Modifier.width(104.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.fillMaxWidth().aspectRatio(4f / 5f).clip(containerShape).background(panel),
                        contentAlignment = Alignment.Center) {
                        AppIcon("account", null, Modifier.size(32.dp))
                        Art(tmdb, credit.portrait, wide = false, modifier = Modifier.matchParentSize(), portrait = true)
                    }
                    Text(credit.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(credit.role, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = iconTint)
                }
            }
        }
    }
}

internal fun seasonLabel(season: Int?, files: List<IndexedVideo> = emptyList()): String {
    val number = files.firstNotNullOfOrNull(IndexedVideo::manualSeason) ?: season
    return when {
        number == 0 -> "特别篇"
        number == null -> "第 1 季"
        number < 0 -> files.firstNotNullOfOrNull { it.customSeasonFolder() } ?: "未识别季"
        else -> "第 $number 季"
    }
}

@Composable
private fun SeasonCover(tmdb: Tmdb, work: Work, season: Int, files: List<IndexedVideo>, modifier: Modifier) {
    val poster = work.seasonPoster(season, files) ?: work.metadata?.poster
    val still = if (poster == null) files.firstNotNullOfOrNull { it.episode?.still } else null
    Box(modifier.clip(controlShape).background(panel), contentAlignment = Alignment.Center) {
        AppIcon("movie", null, tint = iconTint, modifier = Modifier.size(24.dp))
        Art(tmdb, poster ?: still, still != null, Modifier.matchParentSize())
    }
}

internal fun episodeCountLabel(files: List<IndexedVideo>): String {
    val numbers = files.map(IndexedVideo::displayEpisodeNumber)
    return "${numbers.filterNotNull().distinct().size + numbers.count { it == null }}集"
}

@Composable
private fun EpisodeShelf(season: Int, files: List<IndexedVideo>, work: Work, play: (String, String) -> Unit,
    cover: suspend (IndexedVideo) -> ByteArray?) {
    val row = rememberLazyListState()
    Section(seasonLabel(season, files), episodeCountLabel(files), row) {
        LazyRow(state = row, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            items(files, key = { it.video.id }) { entry ->
                val number = entry.displayEpisodeNumber()
                val episode = entry.episode?.takeIf { number != null && (it.season == null || it.season == (entry.manualSeason ?: season)) }
                val ordinal = number ?: files.indexOf(entry) + 1
                val label = episode?.title?.takeIf(String::isNotBlank)?.let { "$ordinal. $it" } ?: "第 $ordinal 集"
                Surface(onClick = { play(entry.video.id, "${work.title} · $label") }, color = Color.Transparent, shape = controlShape) {
                    Column(Modifier.width(240.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        EpisodeCover(entry, Modifier.fillMaxWidth().aspectRatio(16f / 9f), cover)
                        if (entry.watch.duration > 0) LinearProgressIndicator(
                            progress = { (entry.watch.position.toFloat() / entry.watch.duration).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(3.dp), trackColor = separator)
                        Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                        runtimeLabel(episode?.runtimeMinutes, entry.watch.duration / 1000)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = iconTint)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberFileInfo(file: String, lookup: (suspend (String) -> VideoFileInfo?)?): VideoFileInfo? {
    val result by produceState<VideoFileInfo?>(null, file, lookup) {
        value = null
        try {
            value = lookup?.invoke(file)
        } catch (error: CancellationException) { throw error } catch (_: Exception) { }
    }
    return result
}

private fun runtimeLabel(minutes: Int?, seconds: Long?): String? =
    minutes?.takeIf { it > 0 }?.let { "$it 分钟" }
        ?: seconds?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.let { timeLabel(it * 1000) }

private fun VideoFileInfo.label(): String? = listOfNotNull(sizeBytes?.takeIf { it > 0 }?.let { bytes ->
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB")
    var size = bytes.toDouble()
    var unit = 0
    while (size >= 1024 && unit < units.lastIndex) {
        size /= 1024
        unit++
    }
    if (unit == 0) "$bytes B" else String.format(Locale.ROOT, "%.1f %s", size, units[unit])
}, codec?.uppercase(Locale.ROOT)).joinToString(" · ").ifBlank { null }

@Composable
private fun EpisodeCover(entry: IndexedVideo, modifier: Modifier, cover: suspend (IndexedVideo) -> ByteArray?) {
    var image by remember(entry.video.id) { mutableStateOf<ImageBitmap?>(null) }
    val current by rememberUpdatedState(cover)
    LaunchedEffect(entry.video.id, entry.episode?.still) {
        try {
            image = current(entry)?.let { bytes -> withContext(Dispatchers.IO) {
                org.jetbrains.skia.Image.makeFromEncoded(bytes).use { it.toComposeImageBitmap() }
            } }
        } catch (error: CancellationException) { throw error } catch (_: Exception) { }
    }
    Box(modifier.clip(controlShape).background(panel).semantics { contentDescription = "分集封面" }, contentAlignment = Alignment.Center) {
        val bitmap = image
        if (bitmap != null) Image(bitmap, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        else AppIcon("play", null, Modifier.size(32.dp))
    }
}
