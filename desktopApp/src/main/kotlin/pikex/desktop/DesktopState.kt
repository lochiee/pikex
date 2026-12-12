package pikex.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.awt.Desktop
import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.collectLatest
import pikex.library.*
import pikex.platform.*

internal data class LibraryView(
    val sources: List<Source> = emptyList(),
    val videos: List<IndexedVideo> = emptyList(),
    val categories: List<Category> = emptyList(),
)

internal data class LocalStorageUsage(val library: Long, val posters: Long, val episodes: Long, val customPosters: Long)

internal class DesktopState(val home: Path, private val scope: CoroutineScope) : AutoCloseable {
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val lockChannel = FileChannel.open(home.resolve("pikex.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
    private val lock = try {
        lockChannel.tryLock() ?: throw CatalogFailure("Pikex 已在运行")
    } catch (error: Exception) {
        lockChannel.close()
        throw error
    }
    private val store = try {
        LibraryStore(BundledSQLiteDriver().open(home.resolve("library.sqlite").toString()))
    } catch (error: Throwable) {
        lock.release()
        lockChannel.close()
        throw error
    }
    private val tmdbToken = ProtectedValue(home.resolve("tmdb.dpapi"))
    private val javSessions = mapOf(JavSource.JAVDB to ProtectedValue(home.resolve("javdb.dpapi")),
        JavSource.JAVBUS to ProtectedValue(home.resolve("javbus.dpapi")))
    private val javBusProfile = home.resolve("javbus-webview")
    private val initialSettings = store.preferences()
    private val javBusBrowserVerified = initialSettings["javbus_browser_verified"] == "true"
    var configuredJavSessions by mutableStateOf(if (javBusBrowserVerified) setOf(JavSource.JAVBUS) else emptySet())
        private set
    var proxyMode by mutableStateOf(initialSettings["tmdb_proxy"].let { saved ->
        (saved?.let(ProxyMode::fromSaved) ?: ProxyMode.SYSTEM).also { if (saved != it.key) store.setting("tmdb_proxy", it.key) }
    })
        private set
    var playbackCacheMinutes by mutableStateOf(initialSettings["playback_cache_minutes"]?.toIntOrNull()?.coerceIn(1, 10) ?: 1)
        private set
    var playbackProxyMode by mutableStateOf(initialSettings["playback_proxy"]?.let(ProxyMode::fromSaved)
        ?: proxyMode.also { store.setting("playback_proxy", it.key) })
        private set
    var overwriteScrape by mutableStateOf(initialSettings["overwrite_scrape"] == "true")
        private set
    var mergeMovies by mutableStateOf(initialSettings["merge_movies"] == "true")
        private set
    var showDetailBackdrop by mutableStateOf(initialSettings["show_detail_backdrop"] != "false")
        private set
    var highResolutionBackdrops by mutableStateOf(initialSettings["tmdb_high_resolution_backdrops"] == "true")
        private set
    val tmdb = Tmdb(home.resolve("posters"), proxyMode).apply { configureBackdropQuality(highResolutionBackdrops) }
    var javSource by mutableStateOf(JavSource.entries.firstOrNull { it.name == initialSettings["jav_source"] } ?: JavSource.JAVDB)
        private set
    val jav = Jav(proxyMode, javSource).apply {
        if (javBusBrowserVerified) configureJavBusBrowser(::readVerifiedJavBusPage)
    }
    val drive = PikPak(ProtectedValue(home.resolve("pikpak.dpapi")), proxyMode = playbackProxyMode).apply {
        configurePlaybackCache(playbackCacheMinutes)
    }
    val episodeArtwork = EpisodeArtwork(home.resolve("episode-artwork"), drive, playbackProxyMode)
    val library = LibraryService(drive, store, tmdb, jav, ::pikPakError)

    var view by mutableStateOf(LibraryView(categories = store.categories()))
        private set
    var account by mutableStateOf<String?>(null)
        private set
    var connected by mutableStateOf(false)
        private set
    var authStatus by mutableStateOf("尚未连接")
        private set
    var authBusy by mutableStateOf(false)
        private set
    var authError by mutableStateOf<String?>(null)
        private set
    var googleLogin by mutableStateOf<GoogleLoginChallenge?>(null)
        private set
    var notice by mutableStateOf("")
    var scanProgress by mutableStateOf<ScanProgress?>(null)
        private set
    var scanErrors by mutableStateOf<List<String>>(emptyList())
        private set
    var scanning by mutableStateOf(false)
        private set
    var showDriveLatency by mutableStateOf(initialSettings["show_drive_latency"] != "false")
        private set
    var driveLatencyMillis by mutableStateOf<Long?>(null)
        private set
    var accent by mutableStateOf(initialSettings["accent"] ?: "FF8B57")
        private set
    var lightTheme by mutableStateOf(initialSettings["theme_mode"] == "light")
        private set
    private val themeImagePath = home.resolve("theme-background")
    var backgroundOpacity by mutableStateOf(initialSettings["background_opacity"]?.toIntOrNull()?.coerceIn(1, 100) ?: 10)
        private set
    var themeBackground by mutableStateOf(
        if (initialSettings["theme_background"] == "image") runCatching {
            decodeThemeBackground(readLocalImage(themeImagePath))
        }.getOrNull() else null
    )
        private set
    var autoPlayNext by mutableStateOf(initialSettings["autoplay_next"] != "false")
        private set
    var hardwareDecoding by mutableStateOf(initialSettings["hardware_decoding"] != "false")
        private set
    var playbackVolume = initialSettings["playback_volume"]?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        private set
    var posterSize by mutableStateOf(initialSettings["poster_size"]?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(120f, 240f) ?: 168f)
        private set
    private var networkSettings: Deferred<Boolean>? = null
    private var authJob: Job? = null
    private var scanJob: Job? = null
    private var driveLatencyJob: Job? = null
    private var driveAccountJob: Job? = null
    private var volumeWrite: Job? = null

    fun start() {
        driveLatencyJob = scope.launch {
            snapshotFlow { account.takeIf { connected && !authBusy && showDriveLatency } }.collectLatest { owner ->
                driveLatencyMillis = null
                if (owner != null) drive.driveLatencySamples().flowOn(io).collect { driveLatencyMillis = it }
            }
        }
        driveAccountJob = scope.launch {
            drive.accounts.flowOn(Dispatchers.IO).collect { authenticated ->
                connected = authenticated != null
                if (authenticated != null && authenticated != account) {
                    account = authenticated
                    refresh()
                }
                if (!authBusy) {
                    if (connected) { authStatus = "PikPak 已连接"; authError = null }
                    else if (account != null) { authStatus = "PikPak 登录已过期，请重新登录"; authError = authStatus }
                }
            }
        }
        authenticate("正在恢复会话", reuseSnapshot = true) {
            account = withContext(io) { drive.cachedAccount() }
            if (account == null) null else {
                refresh()
                withContext(Dispatchers.IO) { drive.restore() }
            }
        }
        scope.launch {
            for ((site, secret) in javSessions) {
                try {
                    val saved = withContext(io) { secret.read() }
                    jav.configureSession(saved, site)
                    if (saved != null) configuredJavSessions += site
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) { notice = "${site.label} 会话无法读取，请重新验证" }
            }
        }
        networkSettings = scope.async {
            try {
                withContext(io) {
                    val token = tmdbToken.read().orEmpty()
                    tmdb.configure(token, proxyMode)
                }
                true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                notice = "TMDB 令牌无法读取，请重新保存"
                false
            }
        }
    }

    private suspend fun readVerifiedJavBusPage(code: String): String? = readJavBusPage(proxyMode, javBusProfile, code)

    suspend fun saveJavSession(value: String?, site: JavSource, browserVerified: Boolean = false) {
        val validated = value?.let { validateJavSession(it, site) }
        withContext(io) {
            if (site == JavSource.JAVBUS) {
                if (!browserVerified) removeJavBrowserProfile(javBusProfile)
                store.setting("javbus_browser_verified", if (browserVerified) "true" else null)
            }
            javSessions.getValue(site).write(validated)
        }
        jav.configureSession(validated, site)
        if (site == JavSource.JAVBUS) jav.configureJavBusBrowser(if (browserVerified) ::readVerifiedJavBusPage else null)
        if (validated == null && !browserVerified) configuredJavSessions -= site else configuredJavSessions += site
    }

    suspend fun signInJavSource(site: JavSource): Boolean {
        val isJavBus = site == JavSource.JAVBUS
        val login = openJavDbLogin(proxyMode, site, javBusProfile.takeIf { isJavBus }) ?: return false
        if (isJavBus) jav.verifyJavBusPage(login.page.orEmpty())
        else if (!jav.verifySession(requireNotNull(login.session))) {
            throw CatalogFailure("${site.label} 网页会话未能通过刮削连接验证，请检查连接后重试")
        }
        saveJavSession(login.session, site, browserVerified = isJavBus)
        return true
    }

    fun login(username: String, password: String) {
        var secret: String? = password
        authenticate("正在登录", ::pikPakLoginError) {
            try {
                withContext(io) { drive.login(username, requireNotNull(secret)) }
            } finally { secret = null }
        }
    }

    fun restore() = authenticate("正在恢复会话") { withContext(io) { drive.restore() } }
    fun cancelLogin() { authJob?.cancel() }

    fun loginGoogle() = authenticate("正在启动 Google 登录", ::pikPakGoogleError) {
        withContext(io) {
            drive.loginGoogle { challenge ->
                withContext(Dispatchers.Main) { googleLogin = challenge; authStatus = "等待 Google 登录确认" }
                openGoogleLogin(challenge)
            }
        }
    }

    fun reopenGoogleLogin() {
        val challenge = googleLogin ?: return
        scope.launch { withContext(io) { openGoogleLogin(challenge) } }
    }

    private suspend fun openGoogleLogin(challenge: GoogleLoginChallenge) {
        try {
            Desktop.getDesktop().browse(URI(challenge.loginUrl))
            withContext(Dispatchers.Main) { if (googleLogin === challenge) authError = null }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            withContext(Dispatchers.Main) {
                if (googleLogin === challenge) authError = "未能打开默认浏览器，请复制登录链接或重新打开"
            }
        }
    }

    private fun authenticate(status: String, message: (Exception) -> String = ::pikPakError,
        reuseSnapshot: Boolean = false, block: suspend () -> String?) {
        if (authBusy || scanning) return
        authBusy = true
        authStatus = status
        authError = null
        authJob = scope.launch {
            try {
                val next = block()
                val needsRefresh = !reuseSnapshot || next != account
                account = next
                connected = next != null
                authStatus = if (next == null) "尚未连接" else "PikPak 已连接"
                if (needsRefresh) refresh()
            } catch (error: CancellationException) {
                authStatus = if (connected) "PikPak 已连接" else "登录已取消"
                authError = null
                throw error
            } catch (error: Exception) {
                authStatus = message(error)
                authError = authStatus
            } finally {
                googleLogin = null
                authBusy = false
            }
        }
    }

    fun logout() {
        if (authBusy || scanning) return
        authenticate("正在退出登录") {
            withContext(io) { drive.logout() }
            null
        }
    }

    private fun scanSources(category: Category?): List<Source> = view.sources.filter {
        category == null || it.category?.id == category.id || it.category == null && category.kind != null
    }

    fun canScan(category: Category? = null): Boolean =
        account != null && connected && !scanning && !authBusy && scanSources(category).isNotEmpty()

    fun canRescrape(category: Category? = null): Boolean =
        account != null && !scanning && !authBusy && view.videos.any { category == null || category.id in it.categories }

    fun canClearCache(category: Category? = null): Boolean =
        !scanning && !authBusy && (category == null || canRescrape(category))

    fun scan(category: Category? = null) {
        if (canScan(category)) runLibraryTask(scanSources(category), category = category)
    }

    fun rescrape(category: Category? = null) {
        if (canRescrape(category)) runLibraryTask(emptyList(), category = category,
            incremental = !overwriteScrape, overwrite = overwriteScrape)
    }

    fun changeOverwriteScrape(enabled: Boolean) = scope.launch {
        try {
            withContext(io) { store.setting("overwrite_scrape", enabled.toString()) }
            overwriteScrape = enabled
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) { notice = "无法保存刮削方式" }
    }

    fun rescrapeWork(work: Work) = runLibraryTask(emptyList(), fileIds = work.files.map { it.video.id }.toSet())

    private fun runLibraryTask(sources: List<Source>, category: Category? = null, fileIds: Set<String>? = null,
        incremental: Boolean = false, overwrite: Boolean = fileIds != null) {
        val owner = account ?: return
        if (scanning || authBusy || (sources.isNotEmpty() && !connected)) return
        scanning = true
        scanErrors = emptyList()
        scanProgress = ScanProgress("媒体库", if (sources.isEmpty()) "正在准备刮削" else "正在准备扫描")
        scanJob = scope.launch {
            var successful = sources.isEmpty()
            var refreshCollections = false
            val artworkUpdates = Channel<Unit>(Channel.CONFLATED)
            val artworkRefresh = launch {
                for (request in artworkUpdates) refresh()
            }
            suspend fun update(progress: ScanProgress) {
                scanProgress = progress
                progress.error?.let { message ->
                    val description = "${progress.source} · $message"
                    if (description !in scanErrors) scanErrors = scanErrors + description
                }
                if (progress.phase == "已入库") {
                    successful = true
                    refresh()
                }
                if (progress.phase == "正在刮削" && progress.videos > 0) artworkUpdates.trySend(Unit)
            }
            try {
                if (sources.isNotEmpty()) library.scan(owner, sources, category).flowOn(io).collect { update(it) }
                if (successful) {
                    scanProgress = ScanProgress("媒体库", "正在准备刮削")
                    val mergeDuringScan = mergeMovies
                    library.scrape(owner, mergeDuringScan, replaceMetadata = overwrite, categoryId = category?.id,
                        fileIds = fileIds, skipMatched = incremental).flowOn(io).collect { update(it) }
                    refreshCollections = !mergeDuringScan && mergeMovies
                    scanProgress = ScanProgress("媒体库", "处理完成")
                }
            } catch (error: CancellationException) {
                scanProgress = ScanProgress("媒体库", "已取消")
                throw error
            } catch (error: Exception) {
                scanErrors = scanErrors + pikPakError(error)
                scanProgress = ScanProgress("媒体库", "处理失败")
            } finally {
                try {
                    withContext(NonCancellable) {
                        artworkUpdates.close()
                        artworkRefresh.cancelAndJoin()
                        refresh()
                    }
                } finally { scanning = false }
            }
            if (refreshCollections && mergeMovies) runLibraryTask(emptyList())
        }
    }

    fun cancelScan() { scanJob?.cancel() }

    fun setShowDriveLatency(enabled: Boolean) = scope.launch {
        try {
            withContext(io) { store.setting("show_drive_latency", enabled.toString()) }
            driveLatencyMillis = null
            showDriveLatency = enabled
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            notice = "无法保存网盘延迟显示设置"
        }
    }

    fun saveSource(source: Source) = change {
        store.saveSource(requireNotNull(account), source)
    }

    fun removeSource(source: Source) = change {
        store.removeSource(requireNotNull(account), source.id)
    }

    fun saveCategory(id: Long?, name: String, type: MediaKind? = null, scraper: Scraper = Scraper.TMDB) =
        change { store.saveCategory(id, name.trim(), type, scraper) }
    fun removeCategory(id: Long) = change { store.removeCategory(id) }
    fun setCategoryHidden(id: Long, hidden: Boolean) = change { store.setCategoryHidden(id, hidden) }
    fun clearRecentWatching() {
        val owner = account ?: return
        change { store.clearRecentWatching(owner) }
    }

    fun setShowDetailBackdrop(enabled: Boolean) = scope.launch {
        try {
            withContext(io) { store.setting("show_detail_backdrop", enabled.toString()) }
            showDetailBackdrop = enabled
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            notice = "无法保存横版海报显示设置"
        }
    }

    fun setMergeMovies(enabled: Boolean) = scope.launch {
        try {
            withContext(io) { store.setting("merge_movies", enabled.toString()) }
            mergeMovies = enabled
            if (enabled) runLibraryTask(emptyList())
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            notice = "无法保存电影合并设置"
        }
    }

    suspend fun bind(files: List<Video>, key: MetaId, season: Int? = null, seasonFiles: Set<String> = emptySet()) {
        val owner = requireNotNull(account)
        val warning = withContext(io) { library.bind(owner, files, key, season, seasonFiles) }
        refresh()
        notice = warning ?: "已保存手动匹配"
    }

    suspend fun refreshPoster(key: MetaId, season: Int?) {
        withContext(io) {
            library.refreshPoster(key, season) {
                if (key.scraper == Scraper.TMDB) tmdb.refreshPoster(key, season)
                else tmdb.refreshImage(jav.details(key).poster ?: throw CatalogFailure("JAV 暂无此海报"))
            }
        }
        refresh()
    }

    suspend fun refreshCast(key: MetaId) {
        val cast = if (key.scraper == Scraper.JAV) jav.details(key).credits else tmdb.cast(key) ?: return
        withContext(io) { store.saveCast(key, cast) }
        refresh()
    }

    suspend fun setManualPoster(files: List<Video>, season: Boolean, image: Path?) {
        val owner = requireNotNull(account)
        withContext(io) {
            val path = image?.let {
                val bytes = readLocalImage(it)
                val valid = runCatching {
                    org.jetbrains.skia.Image.makeFromEncoded(bytes).use { picture -> picture.width in 1..8192 && picture.height in 1..8192 }
                }.getOrDefault(false)
                if (!valid) throw CatalogFailure("无法读取这张图片，请选择有效的 JPG、PNG 或 WebP 文件")
                tmdb.saveCustomPoster(bytes)
            }
            store.setManualPoster(owner, files, season, path)
        }
        refresh()
    }

    suspend fun watch(owner: String, id: String) = withContext(io) { store.watch(owner, id) }

    fun savePlaybackCacheMinutes(minutes: Int) = scope.launch {
        val value = minutes.coerceIn(1, 10)
        try {
            withContext(io) { store.setting("playback_cache_minutes", value.toString()) }
            drive.configurePlaybackCache(value)
            playbackCacheMinutes = value
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { notice = "无法保存视频缓存上限" }
    }

    suspend fun localStorageUsage(): LocalStorageUsage = withContext(io) {
        fun size(path: Path) = runCatching { Files.size(path) }.getOrDefault(0L)
        fun folder(name: String): Long {
            val path = home.resolve(name)
            if (!Files.isDirectory(path)) return 0
            return Files.list(path).use { paths -> paths.filter { Files.isRegularFile(it) }.mapToLong { size(it) }.sum() }
        }
        LocalStorageUsage(listOf("library.sqlite", "library.sqlite-wal", "library.sqlite-shm").sumOf { size(home.resolve(it)) },
            folder("posters"), folder("episode-artwork"), folder("manual-posters"))
    }

    suspend fun clearLibraryCache(category: Category? = null) {
        if (!canClearCache(category)) return
        val owner = account
        val files = category?.let { selected -> view.videos.filter { selected.id in it.categories }.map { it.video } }
        if (files != null && (owner == null || files.isEmpty())) return
        scanning = true
        try {
            withContext(NonCancellable) {
                try {
                    withContext(io) {
                        val removed = store.clearScrapeCache(owner, files)
                        tmdb.clearImageCache(if (files == null) null else removed)
                        episodeArtwork.clearCache(owner, files?.map { it.id })
                        drive.clearThumbnailLookup()
                    }
                } finally { refresh() }
            }
        } finally { scanning = false }
    }

    suspend fun detailVideoInfo(owner: String, id: String): VideoFileInfo? {
        if (owner != account) return null
        val cached = withContext(io) { store.videoInfo(owner, id) }
        if (cached != null) return cached
        if (!connected || owner != account) return null
        val info = drive.videoInfo(id) ?: return null
        if (owner != account) return null
        return withContext(io) {
            store.saveVideoInfo(owner, id, info)
            store.videoInfo(owner, id) ?: info
        }
    }

    suspend fun saveWatch(owner: String, id: String, position: Long, duration: Long) =
        withContext(io) { store.saveWatch(owner, id, position, duration) }

    suspend fun refresh() {
        val owner = account
        val snapshot = withContext(io) {
            if (owner == null) LibraryView(categories = store.categories())
            else LibraryView(store.sources(owner), store.videos(owner), store.categories())
        }
        if (owner == account) view = snapshot
    }

    suspend fun readTmdbToken(): String = withContext(io) { tmdbToken.read().orEmpty() }

    fun saveTmdb(token: String, mode: ProxyMode? = null) = saveNetworkSettings(token, mode)

    fun saveProxy(mode: ProxyMode) = saveNetworkSettings(null, mode)

    fun savePlaybackProxy(mode: ProxyMode) = saveNetworkSettings(null, null, mode)

    fun saveJavSource(source: JavSource) = scope.async {
        try {
            withContext(io) { store.setting("jav_source", source.name) }
            jav.source = source
            javSource = source
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            notice = "无法保存 JAV 数据源"
            false
        }
    }

    private fun saveNetworkSettings(token: String?, mode: ProxyMode?, playbackMode: ProxyMode? = null): Deferred<Boolean> {
        val previous = networkSettings
        return scope.async {
            previous?.join()
            try {
                val selected = mode ?: proxyMode
                withContext(io) {
                    if (token != null) {
                        if (token.any { it.isWhitespace() }) throw CatalogFailure("TMDB 令牌不能包含空白字符")
                        tmdbToken.write(token.ifBlank { null })
                    }
                    if (mode != null) store.setting("tmdb_proxy", mode.key)
                    if (token != null) tmdb.configure(token, selected) else if (mode != null) tmdb.configureProxy(selected)
                    if (mode != null) jav.configureProxy(selected)
                    if (playbackMode != null) {
                        store.setting("playback_proxy", playbackMode.key)
                        episodeArtwork.configureProxy(playbackMode)
                        drive.configurePlaybackProxy(playbackMode)
                    }
                }
                proxyMode = selected
                if (playbackMode != null) playbackProxyMode = playbackMode
                true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                notice = (error as? CatalogFailure)?.reason ?: "网络设置无法保存，请检查本地存储权限"
                false
            }
        }.also { networkSettings = it }
    }

    fun setAccent(value: String) = scope.launch {
        try {
            withContext(io) { store.setting("accent", value) }
            accent = value
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            notice = "无法保存强调色"
        }
    }

    fun setLightTheme(light: Boolean) = scope.launch {
        try {
            withContext(io) { store.setting("theme_mode", if (light) "light" else "dark") }
            lightTheme = light
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            notice = "无法保存主题模式"
        }
    }

    fun setHighResolutionBackdrops(enabled: Boolean) = scope.launch {
        if (highResolutionBackdrops == enabled) return@launch
        try {
            withContext(io) { store.setting("tmdb_high_resolution_backdrops", enabled.toString()) }
            highResolutionBackdrops = enabled
            tmdb.configureBackdropQuality(enabled)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            notice = "无法保存横版海报下载清晰度"
        }
    }

    fun previewBackgroundOpacity(percent: Int) {
        backgroundOpacity = percent.coerceIn(1, 100)
    }

    fun saveBackgroundOpacity() = scope.launch {
        val percent = backgroundOpacity
        try {
            withContext(io) { store.setting("background_opacity", percent.toString()) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            notice = "无法保存背景图不透明度"
        }
    }

    suspend fun setThemeBackground(image: Path?) {
        val bitmap = withContext(io) {
            val decoded = image?.let {
                val bytes = readLocalImage(it)
                val result = decodeThemeBackground(bytes)
                val temp = Files.createTempFile(home, "theme-background-", ".tmp")
                try {
                    Files.write(temp, bytes)
                    Files.move(temp, themeImagePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally { Files.deleteIfExists(temp) }
                result
            }
            store.setting("theme_background", if (decoded == null) null else "image")
            decoded
        }
        themeBackground = bitmap
    }

    private fun readLocalImage(path: Path): ByteArray =
        Files.newInputStream(path).use { it.readNBytes(12_582_913) }.also {
            if (it.size !in 1..12_582_912) throw CatalogFailure("请选择不超过 12 MB 的图片")
        }

    private fun decodeThemeBackground(bytes: ByteArray) = try {
        org.jetbrains.skia.Image.makeFromEncoded(bytes).use {
            check(it.width in 1..8192 && it.height in 1..8192)
            it.toComposeImageBitmap()
        }
    } catch (_: Exception) {
        throw CatalogFailure("无法读取背景图，请选择有效的 JPG、PNG 或 WebP 文件")
    }

    fun setPosterSize(value: Float) = scope.launch {
        if (!value.isFinite()) return@launch
        val size = value.coerceIn(120f, 240f)
        try {
            withContext(io) { store.setting("poster_size", size.toString()) }
            posterSize = size
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            notice = "无法保存海报尺寸"
        }
    }

    fun changeAutoPlayNext(enabled: Boolean) {
        autoPlayNext = enabled
        change { store.setting("autoplay_next", enabled.toString()) }
    }

    fun changeHardwareDecoding(enabled: Boolean) {
        hardwareDecoding = enabled
        scope.launch {
            try { withContext(io) { store.setting("hardware_decoding", enabled.toString()) } }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                notice = "无法保存解码设置"
            }
        }
    }

    fun savePlaybackVolume(value: Float) {
        if (!value.isFinite()) return
        val volume = value.coerceIn(0f, 1f)
        if (volume == playbackVolume) return
        playbackVolume = volume
        volumeWrite?.cancel()
        volumeWrite = scope.launch {
            try { withContext(io) { store.setting("playback_volume", volume.toString()) } }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                notice = "无法保存播放音量"
            }
        }
    }

    private fun change(task: () -> Unit) = scope.launch {
        try {
            withContext(io) { task() }
            refresh()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            notice = (error as? CatalogFailure)?.reason ?: "保存失败，请检查名称是否重复和本地存储权限"
        }
    }

    suspend fun shutdown() {
        driveLatencyJob?.cancelAndJoin()
        driveAccountJob?.cancelAndJoin()
        authJob?.cancelAndJoin()
        scanJob?.cancelAndJoin()
        networkSettings?.join()
        volumeWrite?.join()
        withContext(io) { close() }
    }

    override fun close() {
        driveLatencyJob?.cancel()
        driveAccountJob?.cancel()
        drive.close()
        store.close()
        lock.release()
        lockChannel.close()
    }
}

internal fun pikexHome(): Path {
    val local = System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home")
    return Files.createDirectories(Path.of(local).resolve("Pikex"))
}
