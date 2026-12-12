package pikex.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.Path
import pikex.library.*

internal const val HOME = "home"
internal const val LIBRARY = "library"
internal const val SETTINGS = "settings"
internal const val ACCOUNT = "account"

fun main() {
    pikex.platform.initializeNetworkProxy()
    val training = System.getProperty("compose.aot.training-run") == "true"
    val trainingHome = if (training) {
        val resources = Path.of(requireNotNull(System.getProperty("compose.application.resources.dir")))
        Files.createTempDirectory(resources.parent, "pikex-aot-training-")
    } else null
    try {
        runDesktop(trainingHome)
    } finally {
        trainingHome?.toFile()?.deleteRecursively()
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun runDesktop(trainingHome: Path?) = application(exitProcessOnExit = trainingHome == null) {
    val windowWidth = 1280.dp
    val windowState = rememberWindowState(width = windowWidth, height = windowWidth / VideoAspectRatio + titleBarHeight)
    val controls = remember(windowState) { WindowControls(windowState) }
    val scope = rememberCoroutineScope()
    val mark = remember {
        val bytes = checkNotNull(DesktopState::class.java.getResourceAsStream("/pikex.png")).use { it.readBytes() }
        org.jetbrains.skia.Image.makeFromEncoded(bytes).use { BitmapPainter(it.toComposeImageBitmap()) }
    }
    var app by remember { mutableStateOf<DesktopState?>(null) }
    var startup by remember { mutableStateOf("正在读取本地媒体库") }
    var page by remember { mutableStateOf(HOME) }
    var selectedCategory by rememberSaveable { mutableStateOf<Long?>(null) }
    var detail by remember { mutableStateOf<String?>(null) }
    var collectionMovie by remember(detail) { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var target by remember { mutableStateOf<PlaybackTarget?>(null) }
    var minimized by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var sidebarExpanded by rememberSaveable { mutableStateOf(false) }
    var addingCategory by remember { mutableStateOf(false) }
    val stop: () -> Unit = { controls.exitImmersive(); controls.exitFullscreen(); target = null; minimized = false }
    val minimizePlayer: () -> Unit = { controls.exitImmersive(); controls.exitFullscreen(); minimized = true }
    val close: () -> Unit = {
        if (!closing) {
            closing = true
            val active = target
            stop()
            scope.launch {
                withTimeoutOrNull(3_000) { active?.done?.await() }
                app?.shutdown()
                exitApplication()
            }
        }
    }
    LaunchedEffect(Unit) {
        try {
            app = withContext(Dispatchers.IO) { DesktopState(trainingHome ?: pikexHome(), scope) }
            app?.start()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (trainingHome != null) throw error
            startup = (error as? CatalogFailure)?.reason ?: "Pikex 无法打开本地媒体库"
        } catch (error: LinkageError) {
            if (trainingHome != null) throw error
            startup = "无法载入 SQLite Windows 原生库"
        }
    }
    Window(
        title = "Pikex", icon = mark, state = windowState, decoration = controls.decoration(), onCloseRequest = close,
        onPreviewKeyEvent = { event ->
            if (event.type != KeyEventType.KeyDown) false else when {
                event.key == Key.F11 -> { controls.toggleFullscreen(); true }
                event.key == Key.Escape && controls.fullscreen -> { controls.exitFullscreen(); true }
                event.key == Key.Escape && controls.immersive -> { controls.exitImmersive(); true }
                event.key == Key.Escape && target != null && !minimized -> { minimizePlayer(); true }
                event.key == Key.Escape && collectionMovie != null -> { collectionMovie = null; true }
                event.key == Key.Escape && detail != null -> { detail = null; true }
                event.key == Key.Escape && query.isNotEmpty() -> { query = ""; true }
                else -> false
            }
        },
    ) {
        if (trainingHome != null && app != null) {
            LaunchedEffect(Unit) {
                withFrameNanos { }
                delay(1_000)
                close()
            }
        }
        SideEffect {
            controls.nativeWindow = window
            controls.syncNativeWindow()
        }
        DisposableEffect(window) {
            val appearance = installWindowAppearance(window, allowMaximize = { !controls.immersive && !controls.fullscreen },
                captionHit = { x, y -> !controls.immersive && controls.caption.hit(x, y) },
                resizeAspect = { controls.resizeAspect }, borderlessFullscreen = { controls.fullscreen },
                mediaCommand = { command ->
                    if (controls.mediaCommand == null || command !in setOf(11, 12, 13, 14, 46, 47)) false
                    else {
                        java.awt.EventQueue.invokeLater { controls.mediaCommand?.invoke(command) }
                        true
                    }
                })
            controls.requestSystemMove = { requestWindowsCaptionMove(window) }
            onDispose {
                controls.requestSystemMove = null
                appearance.close()
            }
        }
        val accent = themeAccent(app?.accent)
        PikexTheme(accent, light = app?.lightTheme == true) {
            val state = app
            val active = target
            val browsing = !controls.immersive && (active == null || minimized)
            val videos = state?.view?.videos
            val mergeMovies = state?.mergeMovies == true
            val chosen = remember(detail, videos, mergeMovies) {
                detail?.let { id -> videos?.works(mergeMovies)?.find { work -> work.files.any { it.video.id == id } } }
            }
            val movies = remember(chosen) { if (chosen?.collection != null) chosen.movies() else emptyList() }
            val movie = movies.firstOrNull { it.key == collectionMovie }
            val displayedWork = movie ?: chosen
            val detailBackdrop = if (browsing && state != null && state.showDetailBackdrop && displayedWork != null) {
                val custom = displayedWork.takeIf { it.collection == null }?.files?.firstNotNullOfOrNull { it.manualPoster }
                val poster = displayedWork.primaryPoster()
                val path = custom ?: displayedWork.collection?.backdrop ?: displayedWork.metadata?.backdrop ?: poster
                rememberArt(state.tmdb, path, wide = true, fallback = poster)
            } else null
            val backdrop = detailBackdrop ?: state?.themeBackground
            WindowFrame(if (controls.fullscreen) WindowPlacement.Fullscreen else windowState.placement,
                controls.immersive, backdrop, if (detailBackdrop != null) Alignment.TopCenter else Alignment.Center,
                backdropOpacity = (state?.backgroundOpacity ?: 10) / 100f) {
                Column(Modifier.fillMaxSize()) {
                    if (!controls.immersive && (active == null || minimized || !controls.fullscreen)) {
                        val latency = if (state?.connected == true && state.showDriveLatency) {
                            state.driveLatencyMillis?.let { "网盘 $it ms" } ?: "网盘延迟 —"
                        } else null
                        TitleBar(mark, controls, close, expanded = sidebarExpanded,
                            toggleSidebar = { sidebarExpanded = !sidebarExpanded }, query = query,
                            search = if (browsing) { { query = it; detail = null; page = HOME } } else null,
                            accountConnected = state?.connected == true,
                            openAccountMenu = { page = it; detail = null; query = "" },
                            showNavigation = browsing,
                            scanProgress = if (state?.scanning == true) state.scanProgress else null,
                            driveLatencyLabel = latency, hasBackgroundImage = backdrop != null)
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        if (state == null) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(startup) }
                        } else {
                            val play: (String, String) -> Unit = { id, title ->
                                val owner = state.account
                                if (owner == null || !state.connected) state.notice = "请打开「PikPak账户」连接后播放"
                                else {
                                    if (target?.owner != owner || target?.file != id) {
                                        target = PlaybackTarget(owner, id, title)
                                    }
                                    minimized = false
                                }
                            }
                            val navigate: (String) -> Unit = { route ->
                                when (route) {
                                    HOME -> { page = HOME; selectedCategory = null }
                                    LIBRARY, SETTINGS, ACCOUNT -> page = route
                                    else -> { page = HOME; selectedCategory = route.toLongOrNull() }
                                }
                                detail = null
                            }
                            val saveable = rememberSaveableStateHolder()
                            LaunchedEffect(state.account) {
                                detail = null; query = ""
                                if (target != null && target?.owner != state.account) stop()
                            }
                            val notices = remember { SnackbarHostState() }
                            LaunchedEffect(state.notice) {
                                if (state.notice.isNotBlank()) {
                                    val notice = state.notice
                                    notices.showSnackbar(notice)
                                    if (state.notice == notice) state.notice = ""
                                }
                            }
                            val visibleCategories = state.view.categories.filterNot { it.hidden }
                            val activeCategory = selectedCategory?.takeIf { id -> visibleCategories.any { it.id == id } }
                            PlaybackLayout(active != null, minimized, browser = {
                                BrowserNavigation(visibleCategories, if (page == HOME) activeCategory?.toString() ?: HOME else page,
                                    sidebarExpanded, add = { addingCategory = true }, hasBackgroundImage = backdrop != null,
                                    open = { route ->
                                        sidebarExpanded = false
                                        navigate(route)
                                    }) {
                                    if (chosen?.collection != null) {
                                        val grid = rememberLazyGridState()
                                        if (movie == null) CollectionPage(state.tmdb, chosen, movies, { detail = null }, grid) { collectionMovie = it.key }
                                        else key(movie.key) { DetailPage(state, movie, { collectionMovie = null }, play) }
                                    } else if (chosen != null) DetailPage(state, chosen, { detail = null }, play)
                                    else if (page == LIBRARY) saveable.SaveableStateProvider("${state.account.orEmpty()}/library") {
                                        LibraryPage(state, play, { navigate(ACCOUNT) })
                                    } else if (page == ACCOUNT) AccountPage(state)
                                    else if (page == SETTINGS) SettingsPage(state)
                                    else saveable.SaveableStateProvider("${state.account.orEmpty()}/media") {
                                        MediaBrowser(state, activeCategory, query, { detail = it.first.video.id }, play, { navigate(LIBRARY) })
                                    }
                                }
                            }, player = {
                                if (active != null) PlayerScreen(state, active, window, controls.fullscreen,
                                        controls::toggleFullscreen, minimizePlayer, controls.immersive, controls::toggleImmersive,
                                        playOther = { id, title -> val compact = minimized; play(id, title); minimized = compact },
                                        minimized = minimized, expand = { minimized = false }, stop = stop,
                                        updateVideoAspect = controls::updateVideoAspect, windowControls = controls)
                            })
                            if (addingCategory) CategoryDialog(null, { addingCategory = false }) { name, type, scraper ->
                                state.saveCategory(null, name, type, scraper)
                                addingCategory = false
                            }
                            SnackbarHost(notices, Modifier.align(Alignment.BottomCenter).padding(bottom = 22.dp))
                        }
                    }
                }
                if (controls.immersive) ImmersiveResizeHandles(window, controls)
            }
        }
    }
}

@Composable
internal fun PlaybackLayout(hasPlayback: Boolean, minimized: Boolean, browser: @Composable () -> Unit, player: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        if (!hasPlayback || minimized) Box(Modifier.weight(1f).fillMaxWidth()) { browser() }
        // Keep one composition slot for the player so returning to the library never restarts playback.
        if (hasPlayback) Box(Modifier.fillMaxWidth().then(if (minimized) Modifier.height(96.dp) else Modifier.weight(1f))) { player() }
    }
}
