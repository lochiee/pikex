package pikex.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import pikex.library.*
import pikex.platform.Tmdb

@Composable
internal fun HomeContent(
    tmdb: Tmdb, works: List<Work>, details: (Work) -> Unit, play: (String, String) -> Unit, library: () -> Unit,
    shelves: List<Pair<Category, List<Work>>> = emptyList(), category: Category? = null, query: String = "",
    posterSize: Float = 168f, savePosterSize: (Float) -> Unit = {}, app: DesktopState? = null,
    sortedByNewest: Boolean = false,
) {
    var size by rememberSaveable(posterSize) { mutableFloatStateOf(posterSize) }
    var sort by rememberSaveable { mutableStateOf("入库时间") }
    var ascending by rememberSaveable { mutableStateOf(false) }
    var sorting by remember { mutableStateOf(false) }
    var confirmClearWatching by remember { mutableStateOf(false) }
    val filtered = category != null || query.isNotBlank()
    val visible = remember(works, shelves, category, query, sort, ascending, sortedByNewest) {
        val found = (if (category == null) works else shelves.find { it.first.id == category.id }?.second.orEmpty()).matching(query)
        when (sort) {
            "片名" -> if (ascending) found.sortedBy { it.title.lowercase() } else found.sortedByDescending { it.title.lowercase() }
            "年份" -> {
                val years = if (ascending) naturalOrder<Int>() else reverseOrder<Int>()
                found.sortedWith(compareBy<Work, Int?>(nullsLast(years), Work::year).thenBy(Work::title))
            }
            else -> when {
                ascending -> found.sortedBy(Work::added)
                sortedByNewest -> found
                else -> found.sortedByDescending(Work::added)
            }
        }
    }
    val watching = remember(visible, filtered) {
        if (filtered) emptyList() else visible.filter { (it.resume?.watch?.updated ?: -1L) >= 0 }.sortedByDescending { it.resume!!.watch.updated }
    }
    val feed = rememberLazyListState()
    val watchingRow = rememberLazyListState()
    var previousCategory by rememberSaveable { mutableStateOf(category?.id) }
    var previousQuery by rememberSaveable { mutableStateOf(query) }
    LaunchedEffect(category?.id, query) {
        if (previousCategory != category?.id || previousQuery != query) feed.scrollToItem(0)
        previousCategory = category?.id
        previousQuery = query
    }
    Column(Modifier.fillMaxSize()) {
        val posterWidth = size.dp
        val wideWidth = (posterWidth * 1.6f).coerceIn(192.dp, 384.dp)
        Column(Modifier.fillMaxWidth().padding(top = 6.dp, end = 36.dp, bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth().height(40.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(if (query.isNotBlank()) "搜索结果 · ${category?.name ?: "全部资源"}" else category?.name ?: "首页",
                        Modifier.weight(1f, fill = false), style = MaterialTheme.typography.headlineSmall, maxLines = 1,
                        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold,
                        overflow = TextOverflow.Ellipsis)
                    if (app != null) LibraryActionIcons(app, category)
                }
                if (filtered) {
                    val direction = if (ascending) "切换为降序" else "切换为升序"
                    Hint(direction) {
                        IconButton(onClick = { ascending = !ascending }, modifier = Modifier.size(28.dp)) {
                            AppIcon("chevron-down", direction, Modifier.size(13.dp).rotate(if (ascending) 180f else 0f))
                        }
                    }
                    Box {
                        Box(Modifier.width(72.dp).height(36.dp).clip(controlShape)
                            .clickable(role = Role.Button, onClick = { sorting = true })
                            .padding(start = 4.dp, end = 6.dp), contentAlignment = Alignment.CenterStart) {
                            Text(sort, color = foreground, style = MaterialTheme.typography.labelLarge,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        DropdownMenu(sorting, { sorting = false }) {
                            listOf("入库时间", "片名", "年份").forEach { value ->
                                DropdownMenuItem(text = { Text(value) }, onClick = {
                                    sort = value
                                    sorting = false
                                })
                            }
                        }
                    }
                }
                if (works.isNotEmpty()) {
                    if (filtered) VerticalDivider(Modifier.padding(horizontal = 10.dp).height(18.dp), color = separator)
                    PosterSizeControl(size, { size = it }, { savePosterSize(size) })
                }
            }
            if (filtered) Text("${visible.size} 项内容", Modifier.padding(bottom = 8.dp),
                color = iconTint, style = MaterialTheme.typography.bodySmall)
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(Modifier.fillMaxSize().clipToBounds().semantics { contentDescription = "媒体浏览区" }, state = feed,
                contentPadding = PaddingValues(end = 36.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(32.dp)) {
                if (visible.isEmpty()) item {
                    if (filtered) Text("没有找到符合条件的内容")
                    else Column(Modifier.fillMaxWidth().padding(vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        AppIcon("library", null)
                        Text("你的私人影院，从这里开始", style = MaterialTheme.typography.headlineSmall)
                        Text("选择 PikPak 中的影视目录，建立自己的媒体库。")
                        Button(onClick = library, shape = controlShape) { Text("打开资源库") }
                    }
                }
                if (watching.isNotEmpty()) item {
                    Section("最近观看", subtitle = "${watching.size} 项内容", rowState = watchingRow, action = {
                        if (app != null) Hint("清空最近观看") {
                            IconButton(onClick = { confirmClearWatching = true }) { AppIcon("delete", "清空最近观看") }
                        }
                    }) {
                        LazyRow(state = watchingRow, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            items(watching, key = Work::key) { work ->
                                val entry = requireNotNull(work.resume)
                                val watch = entry.watch
                                Column(Modifier.width(wideWidth), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MediaCover(tmdb, work, true, Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                                        if (work.collection != null) details(work) else play(entry.video.id, work.title)
                                    }
                                    if (watch.duration > 0) LinearProgressIndicator(
                                        progress = { (watch.position.toFloat() / watch.duration).coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth().height(3.dp), trackColor = separator)
                                    Text(work.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                                    Text(if (watch.duration > watch.position) "剩余 ${timeLabel(watch.duration - watch.position)}" else "已看 ${timeLabel(watch.position)}",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                if (!filtered) {
                    if (visible.isNotEmpty()) item(key = "recent") {
                        PosterShelf(tmdb, "最近入库", "你的媒体库", visible.take(30), posterWidth, details)
                    }
                    shelves.filter { it.second.isNotEmpty() }.forEach { (source, titles) ->
                        item(key = "category/${source.id}") {
                            PosterShelf(tmdb, source.name, "${titles.size} 项内容", titles, posterWidth, details)
                        }
                    }
                } else if (visible.isNotEmpty()) {
                    val columns = ((maxWidth - 48.dp) / (posterWidth + 24.dp)).toInt().coerceAtLeast(1)
                    items((visible.size + columns - 1) / columns, key = { visible[it * columns].key }) { index ->
                        val start = index * columns
                        val row = visible.subList(start, minOf(start + columns, visible.size))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            row.forEach { work -> PosterCard(tmdb, work, Modifier.weight(1f)) { details(work) } }
                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
    if (confirmClearWatching && app != null) AlertDialog(
        onDismissRequest = { confirmClearWatching = false }, title = { Text("清空最近观看？") },
        text = { Text("首页的最近观看列表将清空，仍可从详情页继续播放。") },
        confirmButton = { Button(onClick = { confirmClearWatching = false; app.clearRecentWatching() }) { Text("清空") } },
        dismissButton = { ActionTextButton(onClick = { confirmClearWatching = false }) { Text("取消") } },
    )
}

@Composable
private fun LibraryActionIcons(app: DesktopState, category: Category?) {
    val scan = category?.let { "扫描分类 · ${it.name}" } ?: "扫描全库"
    val scrape = "重新刮削 · ${category?.name ?: "全库"}"
    val canScan = app.canScan(category)
    val canRescrape = app.canRescrape(category)
    Row {
        Hint(scan) {
            IconButton(onClick = { app.scan(category) }, enabled = canScan, modifier = Modifier.size(32.dp)) {
                AppIcon("refresh", scan, Modifier.size(17.dp), tint = iconTint.copy(alpha = if (canScan) 1f else .38f))
            }
        }
        Hint(scrape) {
            IconButton(onClick = { app.rescrape(category) }, enabled = canRescrape, modifier = Modifier.size(32.dp)) {
                AppIcon("scrape", scrape, Modifier.size(19.dp), tint = iconTint.copy(alpha = if (canRescrape) 1f else .38f))
            }
        }
    }
}

@Composable
private fun PosterSizeControl(value: Float, change: (Float) -> Unit, finish: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppIcon("poster-size", null, Modifier.size(18.dp))
        RoundSlider(value, change, range = 120f..240f, finish = finish, color = iconTint, inactive = separator, smallThumb = true,
            modifier = Modifier.width(112.dp).height(36.dp).semantics { contentDescription = "海报大小" })
    }
}

@Composable
private fun PosterShelf(tmdb: Tmdb, title: String, subtitle: String, works: List<Work>, width: androidx.compose.ui.unit.Dp, details: (Work) -> Unit) {
    if (works.isEmpty()) return
    val state = rememberLazyListState()
    Section(title, subtitle, state) {
        LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            items(works, key = Work::key) { work -> PosterCard(tmdb, work, Modifier.width(width)) { details(work) } }
        }
    }
}
