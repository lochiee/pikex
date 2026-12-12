package pikex.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.loadSvgPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import pikex.library.*
import pikex.platform.pikPakError
import pikex.platform.JavSource

private val settingsSectionSpacing = 18.dp

@Composable
internal fun LibraryPage(app: DesktopState, play: (String, String) -> Unit, account: () -> Unit) {
    var ids by rememberSaveable { mutableStateOf(listOf("")) }
    var names by rememberSaveable { mutableStateOf(listOf("网盘")) }
    var entries by remember { mutableStateOf<List<CloudEntry>>(emptyList()) }
    var loadError by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var add by remember { mutableStateOf<Source?>(null) }
    var remove by remember { mutableStateOf<Source?>(null) }
    val owner = app.account
    val canChange = !app.authBusy && !app.scanning && owner != null
    val folderId = ids.last()
    val path = names.drop(1).joinToString("/", prefix = "/")
    val hasEntries = app.connected && entries.isNotEmpty()
    LaunchedEffect(owner, app.connected, folderId, reload) {
        entries = emptyList()
        loadError = ""
        if (!app.connected) return@LaunchedEffect
        loading = true
        try {
            entries = app.library.entries(folderId).filter { it.folder || isVideo(it.name) }
                .sortedWith(compareByDescending<CloudEntry> { it.folder }.thenBy { it.name.lowercase() })
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            loadError = pikPakError(error)
        } finally {
            loading = false
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 10.dp, end = 32.dp, bottom = 32.dp)) {
        item { Box(Modifier.padding(bottom = settingsSectionSpacing)) { Heading("资源库") } }
        item { Box(Modifier.padding(bottom = settingsSectionSpacing)) { CategoryManager(app) } }
        item {
            val shape = if (hasEntries) containerShape.copy(bottomStart = CornerSize(0.dp), bottomEnd = CornerSize(0.dp))
                else containerShape
            Column(Modifier.fillMaxWidth().background(panel, shape)
                .padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = if (hasEntries) 8.dp else 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionTitle("网盘管理")
                Text("已添加来源", style = MaterialTheme.typography.titleMedium)
                if (app.view.sources.isEmpty()) Text("浏览到所需目录后，点击「添加此目录」。", color = foreground)
                Column {
                    app.view.sources.forEachIndexed { index, source ->
                        if (index > 0) HorizontalDivider(color = separator)
                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            AppIcon("folder", null, Modifier.size(20.dp))
                            Column(Modifier.weight(1f)) {
                                Text(source.path, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(source.category?.name ?: "自动分类", style = MaterialTheme.typography.bodySmall, color = iconTint)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ActionTextButton(onClick = { add = source }, enabled = canChange, shape = controlShape) { Text("分类") }
                                IconButton(onClick = { remove = source }, enabled = canChange, modifier = Modifier.size(32.dp)) {
                                    AppIcon("delete", "移除扫描来源", Modifier.size(18.dp),
                                        tint = if (canChange) iconTint else iconTint.copy(alpha = .38f))
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(color = separator)
                Text("网盘文件夹", style = MaterialTheme.typography.titleMedium)
                if (app.connected) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { ids = ids.dropLast(1); names = names.dropLast(1) }, enabled = ids.size > 1) {
                            AppIcon("up", "上一级目录")
                        }
                        Text(path, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        ActionOutlinedButton(onClick = { add = Source(folderId, path) },
                            enabled = canChange && !loading && loadError.isBlank(), shape = controlShape) { Text("添加此目录") }
                        IconButton(onClick = { reload++ }, enabled = !loading) { AppIcon("refresh", "刷新目录") }
                    }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (loadError.isNotBlank()) Text(loadError, color = foreground)
                    else if (!loading && entries.isEmpty()) Text("此目录没有子目录或视频", color = foreground)
                } else if (owner != null) {
                    Text("当前离线。已入库的内容可在首页和分类中查看。", color = foreground)
                } else {
                    Text("连接 PikPak 后可浏览网盘和添加扫描目录。", color = foreground)
                    Button(onClick = account, shape = controlShape) { Text("打开PikPak账户") }
                }
            }
        }
        if (hasEntries) {
            itemsIndexed(entries, key = { _, entry -> "entry/${entry.id}" }) { index, entry ->
                Column(Modifier.fillMaxWidth().background(panel).padding(horizontal = 20.dp)) {
                    if (index > 0) HorizontalDivider(color = separator)
                    Row(Modifier.fillMaxWidth().clickable {
                        if (entry.folder) { ids = ids + entry.id; names = names + entry.name }
                        else play(entry.id, entry.name)
                    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AppIcon(if (entry.folder) "folder" else "play", null)
                        Text(entry.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (entry.folder) AppIcon("chevron-right", null)
                    }
                }
            }
            item {
                val shape = containerShape.copy(topStart = CornerSize(0.dp), topEnd = CornerSize(0.dp))
                Spacer(Modifier.fillMaxWidth().height(20.dp).background(panel, shape))
            }
        }
    }
    add?.let { source ->
        SourceDialog(source, app.view.categories, { add = null }, canSave = canChange) {
            app.saveSource(it)
            add = null
        }
    }
    remove?.let { source ->
        AlertDialog(
            onDismissRequest = { remove = null }, title = { Text("移除扫描来源") },
            text = { Text(source.path) },
            confirmButton = { Button(onClick = { app.removeSource(source); remove = null }, enabled = canChange, shape = controlShape) { Text("移除") } },
            dismissButton = { ActionTextButton(onClick = { remove = null }, shape = controlShape) { Text("取消") } },
        )
    }
}

@Composable
private fun SourceDialog(source: Source, categories: List<Category>, dismiss: () -> Unit, canSave: Boolean, save: (Source) -> Unit) {
    var category by remember(source) { mutableStateOf(source.category) }
    AlertDialog(
        onDismissRequest = dismiss, title = { Text("选择扫描分类") },
        text = {
            Column {
                Text(source.path, color = foreground)
                LazyColumn(Modifier.heightIn(max = 250.dp)) {
                    items(listOf(null) + categories, key = { it?.id ?: 0L }) { item ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = category == item, onClick = { category = item })
                            ActionTextButton(onClick = { category = item }, shape = controlShape) { Text(item?.name ?: "自动分类") }
                        }
                    }
                }
            }
        },
        confirmButton = { Button(onClick = { save(source.copy(category = category)) }, enabled = canSave, shape = controlShape) { Text("保存") } },
        dismissButton = { ActionTextButton(onClick = dismiss, shape = controlShape) { Text("取消") } },
    )
}

@Composable
internal fun SettingsPage(app: DesktopState, checkConnection: suspend () -> Pair<Boolean, Boolean> = app.tmdb::connectivity) {
    val switchColors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary)
    var token by remember(app) { mutableStateOf("") }
    var proxy by remember(app) { mutableStateOf(app.proxyMode) }
    var loaded by remember(app) { mutableStateOf(false) }
    var saving by remember(app) { mutableStateOf<Deferred<Boolean>?>(null) }
    var testing by remember { mutableStateOf(false) }
    var connectionResult by remember { mutableStateOf<String?>(null) }
    var testingJav by remember { mutableStateOf(false) }
    var javConnectionResult by remember { mutableStateOf<String?>(null) }
    var savingSource by remember(app) { mutableStateOf<Deferred<Boolean>?>(null) }
    var signingIn by remember(app) { mutableStateOf(false) }
    var clearingSession by remember(app) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(app) {
        try {
            token = app.readTmdbToken()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            app.notice = "TMDB 令牌无法读取，请重新输入"
        } finally { loaded = true }
    }
    LaunchedEffect(saving) {
        if (saving?.await() == false) proxy = app.proxyMode
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 10.dp, end = 32.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(settingsSectionSpacing)) {
        Heading("设置")
        Section("播放器") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("自动播放下一集")
                    Text("本集播放结束后，自动播放列表中的下一集。", color = iconTint, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = app.autoPlayNext, onCheckedChange = app::changeAutoPlayNext, colors = switchColors)
            }
            HorizontalDivider(color = separator)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("硬件解码")
                    Text("使用显卡解码视频，降低 CPU 占用和功耗，播放高清、4K 或高码率视频时建议开启。若出现黑屏、花屏或显卡驱动兼容问题，可关闭并使用软件解码；软件解码会增加 CPU 占用。",
                        color = iconTint, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = app.hardwareDecoding, onCheckedChange = app::changeHardwareDecoding, colors = switchColors)
            }
        }
        Section("刮削器") {
            Section("TMDB", nested = true, action = {
                ActionOutlinedButton(onClick = {
                    testing = true
                    connectionResult = null
                    scope.launch {
                        try {
                            if (saving?.await() == false) {
                                connectionResult = "请检查令牌和代理配置"
                                return@launch
                            }
                            val (api, images) = checkConnection()
                            connectionResult = "TMDB API ${if (api) "可用" else "不可用"} · 海报域名 ${if (images) "可达" else "不可达"}"
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            connectionResult = metadataError(error)
                        } finally {
                            testing = false
                        }
                    }
                }, modifier = Modifier.semantics { contentDescription = "测试 TMDB 连接" },
                    enabled = loaded && !testing, shape = controlShape) { Text(if (testing) "正在测试" else "测试连接") }
            }) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val tokenWidth = minOf(450.dp, maxWidth / 2)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(token, {
                            token = it
                            connectionResult = null
                            saving = app.saveTmdb(it.trim())
                        }, Modifier.width(tokenWidth),
                            shape = controlShape,
                            label = { Text("API 读取令牌") }, singleLine = true, enabled = loaded && !testing,
                            visualTransformation = PasswordVisualTransformation())
                        connectionResult?.let { result ->
                            Text(result, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            HorizontalDivider(color = separator)
            Section("JAV源", nested = true, action = {
                ActionOutlinedButton(onClick = {
                    if (saving?.isActive != true && savingSource?.isActive != true) {
                        app.jav.pauseMessage()?.let { paused ->
                            javConnectionResult = paused
                            return@ActionOutlinedButton
                        }
                    }
                    testingJav = true
                    javConnectionResult = null
                    scope.launch {
                        try {
                            javConnectionResult = when {
                                saving?.await() == false || savingSource?.await() == false -> "连接失败"
                                app.jav.connectivity() -> "连接成功"
                                else -> "连接失败"
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            javConnectionResult = metadataError(error)
                        } finally { testingJav = false }
                    }
                }, modifier = Modifier.semantics { contentDescription = "测试 JAV 刮削器连接" },
                    enabled = !testingJav && !clearingSession && !signingIn && !app.scanning, shape = controlShape) {
                    Text(if (testingJav) "正在测试" else "测试连接")
                }
            }) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pikex.platform.JavSource.entries.forEach { source ->
                        FilterChip(selected = app.javSource == source, onClick = {
                            javConnectionResult = null
                            savingSource = app.saveJavSource(source)
                        }, label = { Text(source.label) }, enabled = !testingJav && !app.scanning && !signingIn &&
                            savingSource?.isActive != true, shape = controlShape)
                    }
                }
                val site = app.javSource
                Text(when (site) {
                    JavSource.JAVDB -> "推荐。支持中英文元数据，收录较全。登录账号后刮削更稳定。"
                    JavSource.JAV_DATABASE -> "无需登录。仅支持英文元数据。"
                    JavSource.JAVBUS -> "支持番号、分类、系列和封面。使用前需完成网站的年龄验证。"
                }, color = iconTint, style = MaterialTheme.typography.bodySmall)
                val hasSession = site in app.configuredJavSessions
                if (site == JavSource.JAVDB || site == JavSource.JAVBUS) {
                    val canEditSession = !testingJav && !clearingSession && !signingIn && !app.scanning
                    val action = if (site == JavSource.JAVBUS) "验证" else "登录"
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        ActionOutlinedButton(onClick = {
                            signingIn = true
                            javConnectionResult = null
                            scope.launch {
                                try {
                                    if (app.signInJavSource(site)) {
                                        javConnectionResult = "${site.label} 会话已保存"
                                    }
                                } catch (error: CancellationException) { throw error }
                                catch (error: CatalogFailure) { javConnectionResult = error.reason }
                                catch (_: Exception) { javConnectionResult = "${site.label} ${action}失败" }
                                finally { signingIn = false }
                            }
                        }, enabled = canEditSession && saving?.isActive != true, shape = controlShape) {
                            Text(if (signingIn) "正在$action" else "${if (hasSession) "重新" else ""}$action ${site.label}")
                        }
                        if (hasSession) ActionTextButton(onClick = {
                            clearingSession = true
                            javConnectionResult = null
                            scope.launch {
                                try { app.saveJavSession(null, site) }
                                catch (error: CancellationException) { throw error }
                                catch (_: Exception) { javConnectionResult = "清除 ${site.label} 会话失败" }
                                finally { clearingSession = false }
                            }
                        }, enabled = canEditSession) { Text(if (site == JavSource.JAVBUS) "清除验证会话" else "退出登录") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    javConnectionResult?.let {
                        Text(it, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            HorizontalDivider(color = separator)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("横版海报下载清晰度（TMDB）", Modifier.weight(1f))
                FilterChip(selected = !app.highResolutionBackdrops, onClick = { app.setHighResolutionBackdrops(false) },
                    label = { Text("标准 · 780 px") })
                FilterChip(selected = app.highResolutionBackdrops, onClick = { app.setHighResolutionBackdrops(true) },
                    label = { Text("高清 · 1280 px") })
            }
            HorizontalDivider(color = separator)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("重新刮削方式", Modifier.weight(1f))
                    FilterChip(selected = !app.overwriteScrape, onClick = { app.changeOverwriteScrape(false) },
                        label = { Text("增量") }, shape = controlShape)
                    FilterChip(selected = app.overwriteScrape, onClick = { app.changeOverwriteScrape(true) },
                        label = { Text("覆盖") }, shape = controlShape)
                }
                Text("增量只处理缺少元数据的条目。覆盖会重新获取已有元数据，并保留手动匹配。",
                    color = iconTint, style = MaterialTheme.typography.bodySmall)
            }
        }
        Section("海报墙") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("合并电影系列")
                    Text("按 TMDB 系列集中显示电影，打开合集后可选择单部电影。",
                        color = iconTint, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = app.mergeMovies, onCheckedChange = { app.setMergeMovies(it) }, colors = switchColors)
            }
            HorizontalDivider(color = separator)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("显示横版海报", Modifier.weight(1f))
                Switch(checked = app.showDetailBackdrop, onCheckedChange = { app.setShowDetailBackdrop(it) },
                    colors = switchColors)
            }
        }
        Section("主题") {
            var backgroundBusy by remember { mutableStateOf(false) }
            var backgroundError by remember { mutableStateOf("") }
            fun changeBackground(pickImage: Boolean) {
                backgroundBusy = true
                backgroundError = ""
                scope.launch {
                    try {
                        val image = if (pickImage) pickLocalImage("选择背景图") ?: return@launch else null
                        app.setThemeBackground(image)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: CatalogFailure) {
                        backgroundError = error.reason
                    } catch (_: Exception) {
                        backgroundError = "无法保存背景图"
                    } finally {
                        backgroundBusy = false
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("主题模式", Modifier.weight(1f))
                FilterChip(selected = !app.lightTheme, onClick = { app.setLightTheme(false) }, label = { Text("深色") })
                FilterChip(selected = app.lightTheme, onClick = { app.setLightTheme(true) }, label = { Text("浅色") })
            }
            HorizontalDivider(color = separator)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("强调色", Modifier.weight(1f))
                AccentColorPicker(themeAccent(app.accent)) { color ->
                    app.setAccent((color.toArgb() and 0xFFFFFF).toString(16).padStart(6, '0').uppercase())
                }
            }
            HorizontalDivider(color = separator)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("窗口背景", Modifier.weight(1f))
                FilterChip(selected = app.themeBackground == null, enabled = !backgroundBusy,
                    onClick = { changeBackground(false) }, label = { Text("纯色") })
                FilterChip(selected = app.themeBackground != null, enabled = !backgroundBusy,
                    onClick = { changeBackground(true) }, label = { Text("选择图片") })
                Text("不透明度", Modifier.padding(start = 8.dp))
                Box(Modifier.width(48.dp), contentAlignment = Alignment.CenterEnd) {
                    Text("${app.backgroundOpacity}%", maxLines = 1)
                }
                RoundSlider(value = app.backgroundOpacity.toFloat(), change = { app.previewBackgroundOpacity(it.roundToInt()) },
                    range = 1f..100f, steps = 98, smallThumb = true, finish = { app.saveBackgroundOpacity() },
                    modifier = Modifier.width(160.dp)
                        .semantics { contentDescription = "背景图不透明度" })
            }
            if (backgroundError.isNotEmpty()) Text(backgroundError, color = MaterialTheme.colorScheme.error)
            HorizontalDivider(color = separator)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("显示网盘延迟")
                    Text("连接 PikPak 后立即测量，随后每 30 秒更新。", color = iconTint, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = app.showDriveLatency, onCheckedChange = { app.setShowDriveLatency(it) }, colors = switchColors)
            }
        }
        Section("网络代理") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("刮削器", Modifier.weight(1f))
                pikex.platform.ProxyMode.entries.forEach { mode ->
                    FilterChip(selected = proxy == mode, onClick = {
                        proxy = mode
                        connectionResult = null
                        javConnectionResult = null
                        saving = app.saveProxy(mode)
                    }, label = { Text(mode.label) }, modifier = Modifier.semantics { contentDescription = "刮削器 ${mode.label}" },
                        enabled = !testing && !testingJav, shape = controlShape)
                }
            }
            HorizontalDivider(color = separator)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("视频播放", Modifier.weight(1f))
                pikex.platform.ProxyMode.entries.forEach { mode ->
                    FilterChip(selected = app.playbackProxyMode == mode, onClick = { app.savePlaybackProxy(mode) },
                        label = { Text(mode.label) }, modifier = Modifier.semantics { contentDescription = "视频播放 ${mode.label}" },
                        shape = controlShape)
                }
            }
        }
        StorageSettings(app)
        Section("关于") {
            Text("Pikex · PikPak 直连媒体播放器")
            Text("从选定的网盘目录建立本地媒体库，获取海报和影视资料，支持应用内播放与续播。")
            Text("媒体索引和观看记录保存在本机；网盘按只读方式访问。")
            TmdbCredit()
            Text("This product uses the TMDB API but is not endorsed or certified by TMDB.", color = foreground)
        }
    }
}

@Composable
private fun StorageSettings(app: DesktopState) {
    var usage by remember(app) { mutableStateOf<LocalStorageUsage?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var minutes by remember(app.playbackCacheMinutes) { mutableIntStateOf(app.playbackCacheMinutes) }
    var videoBytes by remember(app) { mutableLongStateOf(app.drive.videoCacheBytes) }
    var videoLimit by remember(app) { mutableLongStateOf(app.drive.videoCacheLimit) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(app) {
        try { usage = app.localStorageUsage() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "暂时无法统计本地数据" }
    }
    LaunchedEffect(app) {
        while (true) {
            videoBytes = app.drive.videoCacheBytes
            videoLimit = app.drive.videoCacheLimit
            delay(500)
        }
    }
    Section("本地数据用量") {
        Section("元数据缓存", nested = true, action = {
            ActionOutlinedButton(onClick = { confirming = true }, enabled = !clearing && app.canClearCache(),
                shape = controlShape) { Text("清除元数据缓存") }
        }) {
            usage?.let {
                Text("海报、人像与分集封面 · ${storageSize(it.posters + it.episodes)}")
                Text("影视库数据库 · ${storageSize(it.library)}    自定义海报 · ${storageSize(it.customPosters)}",
                    color = iconTint, style = MaterialTheme.typography.bodySmall)
            }
            if (error.isNotBlank()) Text(error)
        }
        HorizontalDivider(color = separator)
        Section("视频缓存", nested = true, action = {
            ActionOutlinedButton(onClick = { app.drive.clearVideoCache(); videoBytes = app.drive.videoCacheBytes },
                enabled = videoBytes > 0, shape = controlShape) { Text("清除视频缓存") }
        }) {
            Text("可复用内存缓存 · ${storageSize(videoBytes)} / ${storageSize(videoLimit)}")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("缓存时长上限", Modifier.weight(1f))
                Box(Modifier.width(64.dp), contentAlignment = Alignment.CenterEnd) {
                    Text("$minutes 分钟", maxLines = 1)
                }
                RoundSlider(value = minutes.toFloat(), change = { minutes = it.roundToInt() },
                    range = 1f..10f, steps = 8, smallThumb = true, finish = { app.savePlaybackCacheMinutes(minutes) },
                    modifier = Modifier.width(360.dp).semantics { contentDescription = "视频缓存时长上限" })
            }
            Text("以视频码率 10 Mbps 为例，$minutes 分钟约占 ${75 * minutes} MB。实际容量随码率和内存预算调整。",
                color = iconTint, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false }, title = { Text("清除元数据缓存") },
        text = { Text("清除全库的刮削结果、手动匹配和本地图片（含自定义海报）。保留网盘文件索引和观看进度，清除后需重新刮削。") },
        confirmButton = { Button(onClick = {
            confirming = false
            clearing = true
            error = ""
            scope.launch {
                try { app.clearLibraryCache() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error = "清除缓存失败" }
                finally { clearing = false }
                try { usage = app.localStorageUsage() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error = "暂时无法统计本地数据" }
            }
        }, enabled = app.canClearCache()) { Text("清除") } },
        dismissButton = { ActionTextButton(onClick = { confirming = false }) { Text("取消") } },
    )
}

private fun storageSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> String.format(java.util.Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
}

@Composable
private fun TmdbCredit() {
    val density = LocalDensity.current
    val logo = remember(density) {
        checkNotNull(DesktopState::class.java.getResourceAsStream("/tmdb.svg")).use { loadSvgPainter(it, density) }
    }
    Image(logo, "The Movie Database (TMDB)", Modifier.width(116.dp).aspectRatio(273.42f / 35.52f), contentScale = ContentScale.FillBounds)
}
