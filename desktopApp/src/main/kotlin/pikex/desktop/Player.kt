package pikex.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.sun.jna.Native
import com.sun.jna.win32.StdCallLibrary
import java.awt.FileDialog
import java.awt.Frame
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import pikex.library.CatalogFailure
import pikex.library.IndexedVideo
import pikex.library.Work
import pikex.library.PlaybackQuality
import pikex.library.works
import pikex.platform.pikPakError
import pikex.playback.playWithRefresh
import org.openani.mediamp.features.AspectRatioMode

internal class PlaybackTarget(val owner: String, val file: String, val title: String) {
    val done = CompletableDeferred<Unit>()
}

@Composable
internal fun PlayerScreen(
    app: DesktopState, target: PlaybackTarget, window: Any,
    fullscreen: Boolean, toggleFullscreen: () -> Unit, back: () -> Unit,
    immersive: Boolean = false, toggleImmersive: () -> Unit = {}, playOther: (String, String) -> Unit = { _, _ -> },
    minimized: Boolean = false, expand: () -> Unit = {}, stop: () -> Unit = back,
    updateVideoAspect: (Float?) -> Unit = {},
    windowControls: WindowControls? = null,
) {
    var backend by remember(target) { mutableStateOf<PikoPlaybackBackend?>(null) }
    var message by remember(target) { mutableStateOf("正在启动播放器") }
    var failed by remember(target) { mutableStateOf(false) }
    var attempt by remember(target) { mutableIntStateOf(0) }
    var quality by remember(target) { mutableStateOf(PlaybackQuality.Original) }
    var qualities by remember(target) { mutableStateOf(listOf(PlaybackQuality.Original)) }
    LaunchedEffect(target) {
        var start = -1L
        var previous: PlayerSnapshot? = null
        try {
            snapshotFlow { Triple(quality, attempt, app.playbackProxyMode) }.collectLatest { (requestedQuality, _, _) ->
                var active: PikoPlaybackBackend? = null
                try {
                    failed = false
                    message = "正在启动播放器"
                    if (!app.connected) throw CatalogFailure("请先恢复 PikPak 会话")
                    if (start < 0) start = app.watch(target.owner, target.file).resumeAt
                    val player = newPlayer(window, app.hardwareDecoding)
                    val session = try { PikoPlaybackBackend(player, previous?.playing ?: true, app::savePlaybackVolume) }
                    catch (error: Throwable) { withContext(NonCancellable + Dispatchers.IO) { player.close() }; throw error }
                    active = session
                    session.setVolume(app.playbackVolume)
                    session.setCacheMinutes(app.playbackCacheMinutes)
                    previous?.let { session.setSpeed(it.speed); session.setAspect(it.aspect) }
                    backend = session
                    coroutineScope {
                        launch {
                            var saved = -1L
                            var ticks = 0
                            while (isActive) {
                                session.capture()
                                if (++ticks % 25 == 0 && session.changed && saved != session.positionMs) {
                                    app.saveWatch(target.owner, target.file, session.positionMs, session.durationMs)
                                    saved = session.positionMs
                                }
                                delay(100)
                            }
                        }
                        playWithRefresh(app.drive, target.file, start.coerceAtLeast(0), session, ::pikPakError,
                            quality = requestedQuality, resolved = { qualities = it.qualities }) { message = it }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    message = (error as? CatalogFailure)?.reason ?: "播放器或本地观看记录发生错误"
                    failed = true
                } catch (_: LinkageError) {
                    message = "无法载入播放器原生库"
                    failed = true
                } finally {
                    withContext(NonCancellable) {
                        val session = active
                        if (session != null) {
                            try {
                                session.capture()
                                if (session.snapshot.ready) previous = session.snapshot
                                if (session.changed) {
                                    start = session.positionMs
                                    app.saveWatch(target.owner, target.file, session.positionMs, session.durationMs)
                                    app.refresh()
                                }
                            } catch (_: Exception) {
                                app.notice = "观看进度保存失败"
                            } finally {
                                backend = null
                                try { session.release() } catch (_: Exception) { app.notice = "播放器未能正常释放" }
                            }
                        }
                    }
                }
            }
        } finally { target.done.complete(Unit) }
    }
    val active = backend
    val videoAspect by remember(active) { derivedStateOf { active?.snapshot?.videoAspect } }
    val fillSmallWindow = minimized && (!isWindowsVideoSurface || videoAspect == null)
    DisposableEffect(active, fillSmallWindow) {
        val original = active?.snapshot?.aspect
        if (fillSmallWindow) active?.setAspect(AspectRatioMode.CROP)
        onDispose { if (fillSmallWindow && original != null) active.setAspect(original) }
    }
    LaunchedEffect(target, videoAspect) { updateVideoAspect(videoAspect) }
    val work = remember(app.view.videos, target.file) { app.view.videos.works().firstOrNull { it.files.any { item -> item.video.id == target.file } } }
    val playlist = remember(work) { work?.takeIf { it.mediaType == pikex.library.MediaKind.TV }?.filesBySeason()?.values?.flatten().orEmpty() }
    val index = remember(playlist, target.file) { playlist.indexOfFirst { it.video.id == target.file } }
    val previous = if (index >= 0) playlist.getOrNull(index - 1) else null
    val next = if (index >= 0) playlist.getOrNull(index + 1) else null
    val onMediaCommand by rememberUpdatedState<(Int) -> Unit>({ command ->
        when (command) {
            11 -> next?.let { playOther(it.video.id, work?.title ?: target.title) }
            12 -> previous?.let { playOther(it.video.id, work?.title ?: target.title) }
            13 -> stop()
            14 -> active?.togglePlay()
            46 -> active?.takeUnless { it.snapshot.playing }?.togglePlay()
            47 -> active?.takeIf { it.snapshot.playing }?.togglePlay()
            else -> Unit
        }
    })
    DisposableEffect(windowControls) {
        windowControls?.mediaCommand = { onMediaCommand(it) }
        onDispose { windowControls?.mediaCommand = null }
    }
    val mediaWindow = window as? java.awt.Window
    var mediaSession by remember(mediaWindow) { mutableStateOf<WindowsMediaSession?>(null) }
    DisposableEffect(mediaWindow, active != null) {
        val session = if (mediaWindow != null && active != null) {
            WindowsMediaSession.open(mediaWindow) { onMediaCommand(it) }
        } else null
        mediaSession = session
        onDispose { session?.close(); mediaSession = null }
    }
    val playing by remember(active) { derivedStateOf { active?.snapshot?.playing == true } }
    LaunchedEffect(mediaSession, playing, previous != null, next != null) {
        mediaSession?.update(playing, previous != null, next != null)
    }
    val title = remember(work, index, target.title) {
        work?.let { entry -> playlist.getOrNull(index)?.let(entry::episodePlaybackTitle) } ?: target.title
    }
    LaunchedEffect(active, next?.video?.id, app.autoPlayNext) {
        if (active != null && next != null && app.autoPlayNext) {
            active.awaitNaturalEnd()
            playOther(next.video.id, work?.title ?: target.title)
        }
    }
    LaunchedEffect(active, app.playbackCacheMinutes) { active?.setCacheMinutes(app.playbackCacheMinutes) }
    LaunchedEffect(active, app.hardwareDecoding) { active?.setHardwareDecoding(app.hardwareDecoding) }
    DisposableEffect(active?.snapshot?.playing) {
        val keepAwake = active?.snapshot?.playing == true && System.getProperty("os.name").startsWith("Windows")
        if (keepAwake) playbackPower.SetThreadExecutionState(0x80000003.toInt())
        onDispose { if (keepAwake) playbackPower.SetThreadExecutionState(0x80000000.toInt()) }
    }
    val playbackBackground = if (isLightTheme) background else Color.Black
    Box(Modifier.fillMaxSize().background(playbackBackground)) {
        PlayerViewport(minimized, expand, videoAspect = videoAspect ?: VideoAspectRatio, video = {
            if (active != null) {
                val video = Modifier.fillMaxSize()
                PikexMpvVideoSurface(active.player, if (minimized) {
                    video.playerVolumeScroll(active.snapshot.ready) { active.setVolume(active.snapshot.volume + it) }
                } else video, videoAspect = videoAspect,
                    aspectMode = if (minimized) AspectRatioMode.CROP else active.snapshot.aspect)
            }
        }, miniControls = {
            MiniPlayerControls(title, active?.snapshot ?: PlayerSnapshot(), active, expand, stop,
                hasPrevious = previous != null, hasNext = next != null,
                previous = { previous?.let { playOther(it.video.id, work?.title ?: target.title) } },
                next = { next?.let { playOther(it.video.id, work?.title ?: target.title) } }, message = message, error = failed, retry = { attempt++ })
        })
        if (!minimized) PikoPlayerOverlay(title, active?.snapshot ?: PlayerSnapshot(), active,
            fullscreen, toggleFullscreen, back, message, failed, { attempt++ },
            qualities = qualities, quality = quality, selectQuality = { quality = it },
            immersive = immersive, toggleImmersive = toggleImmersive, window = window as? java.awt.Window, stop = stop,
            hasPrevious = previous != null, hasNext = next != null,
            previous = { previous?.let { playOther(it.video.id, work?.title ?: target.title) } },
            next = { next?.let { playOther(it.video.id, work?.title ?: target.title) } },
            addSubtitle = {
                FileDialog(window as? Frame, "选择字幕文件", FileDialog.LOAD).apply {
                    file = "*.srt;*.ass;*.ssa;*.vtt;*.sub"
                    isVisible = true
                    val selected = files.firstOrNull()
                    dispose()
                    if (selected != null) active?.addSubtitle(selected.toPath().toAbsolutePath().toString())
                }
            })
    }
}

internal fun Work.episodePlaybackTitle(entry: IndexedVideo): String {
    val season = entry.manualSeason ?: entry.episode?.season ?: entry.video.parsed.season ?: 1
    val multiSeason = season > 1 || metadata?.seasons?.any { it.number > 1 } == true ||
        files.any { (it.episode?.season ?: it.video.parsed.season ?: 1) > 1 }
    val series = when {
        season == 0 -> "$title 特别篇"
        multiSeason -> "$title$season"
        else -> title
    }
    val number = entry.episode?.number ?: entry.video.parsed.episode
    val name = entry.episode?.title?.takeIf { it.isNotBlank() }
    return when {
        name != null && number != null -> "$series · $number.$name"
        name != null -> "$series · $name"
        number != null -> "$series · 第 $number 集"
        else -> series
    }
}

private interface PlaybackPower : StdCallLibrary { fun SetThreadExecutionState(flags: Int): Int }
private val playbackPower: PlaybackPower by lazy { Native.load("kernel32", PlaybackPower::class.java) }

internal fun timeLabel(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val hour = seconds / 3600
    val minute = (seconds / 60 % 60).toString().padStart(2, '0')
    val second = (seconds % 60).toString().padStart(2, '0')
    return if (hour > 0) "$hour:$minute:$second" else "$minute:$second"
}
