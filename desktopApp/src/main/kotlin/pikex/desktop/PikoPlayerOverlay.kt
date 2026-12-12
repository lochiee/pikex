// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Piko 8e0d9ca9: PlayerControlsOverlay, PlayerControlsUiState and PlayerSeekBar.
// Pikex changes: media-library controls, SVG icons and immersive window mode, 2026-12-07.
package pikex.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.openani.mediamp.features.AspectRatioMode
import pikex.library.PlaybackQuality
import kotlin.math.abs

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PikoPlayerOverlay(
    title: String, state: PlayerSnapshot, actions: PlayerActions?,
    fullscreen: Boolean, toggleFullscreen: () -> Unit, back: () -> Unit,
    message: String = "", error: Boolean = false, retry: () -> Unit = {},
    qualities: List<PlaybackQuality> = listOf(PlaybackQuality.Original), quality: PlaybackQuality = PlaybackQuality.Original,
    selectQuality: (PlaybackQuality) -> Unit = {}, addSubtitle: () -> Unit = {},
    immersive: Boolean = false, toggleImmersive: () -> Unit = {}, window: java.awt.Window? = null,
    hasPrevious: Boolean = false, hasNext: Boolean = false, previous: () -> Unit = {}, next: () -> Unit = {},
    stop: (() -> Unit)? = null,
) {
    var visible by remember { mutableStateOf(true) }
    var hovered by remember { mutableStateOf(false) }
    var activity by remember { mutableLongStateOf(0) }
    var menuOpen by remember { mutableStateOf(false) }
    var drag by remember(actions) { mutableStateOf<Float?>(null) }
    var dragDuration by remember(actions) { mutableLongStateOf(0L) }
    var pending by remember(actions) { mutableStateOf<Long?>(null) }
    var previousVolume by remember { mutableFloatStateOf(1f) }
    var localVolume by remember(state.volume) { mutableFloatStateOf(state.volume) }
    var lastPointer by remember { mutableStateOf(Offset.Unspecified) }
    val focus = remember { FocusRequester() }
    val current by rememberUpdatedState(state)
    fun wake() { visible = true; activity++ }
    fun seek(position: Long) { pending = position.coerceIn(0, state.duration.takeIf { it > 0 } ?: Long.MAX_VALUE); actions?.seek(requireNotNull(pending)); wake() }
    fun volume(value: Float) { localVolume = value.coerceIn(0f, 1f); actions?.setVolume(localVolume); wake() }
    fun mute() { if (localVolume > 0) { previousVolume = localVolume; volume(0f) } else volume(previousVolume) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(activity, state.playing, menuOpen, drag, message, immersive) {
        if ((state.playing || immersive) && !menuOpen && drag == null && message.isBlank()) { delay(4_500); visible = false }
        else visible = true
    }
    LaunchedEffect(pending) {
        val target = pending ?: return@LaunchedEffect
        withTimeoutOrNull(2_500) { snapshotFlow { current.position }.first { abs(it - target) < 1_000 } }
        pending = null
    }
    val timelineDuration = if (drag != null) dragDuration else state.duration
    val displayed = drag?.let { (it * timelineDuration.toDouble()).toLong() } ?: pending ?: state.position
    Box(Modifier.fillMaxSize().testTag("player-overlay").focusRequester(focus)
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown || event.isAltPressed || event.isCtrlPressed || event.isMetaPressed) false
            else when (event.key) {
                Key.Spacebar, Key.K -> { actions?.togglePlay(); wake(); true }
                Key.DirectionLeft, Key.J -> { seek(displayed - 10_000); true }
                Key.DirectionRight, Key.L -> { seek(displayed + 10_000); true }
                Key.DirectionUp -> { volume(localVolume + .05f); true }
                Key.DirectionDown -> { volume(localVolume - .05f); true }
                Key.M -> { mute(); true }
                Key.F -> { toggleFullscreen(); wake(); true }
                else -> false
            }
        }.focusable()
        .playerVolumeScroll(state.ready && actions != null) { volume(localVolume + it) }
        .onPointerEvent(PointerEventType.Enter) { hovered = true; wake() }
        .onPointerEvent(PointerEventType.Exit) { hovered = false }
        .onPointerEvent(PointerEventType.Move) { event ->
            // Hiding controls can synthesize a move at the same position; only real movement wakes them.
            event.changes.firstOrNull()?.position?.let { if (it != lastPointer) { lastPointer = it; wake() } }
        }) {
        Box(Modifier.fillMaxSize().semantics { contentDescription = "视频画面" }
            .pointerInput(actions, toggleFullscreen) {
                detectTapGestures(
                    onTap = { focus.requestFocus(); actions?.togglePlay(); wake() },
                    onDoubleTap = { focus.requestFocus(); toggleFullscreen(); wake() },
                )
            }.pointerInput(immersive, window) {
                if (!immersive || window == null) return@pointerInput
                var move: (() -> Unit)? = null
                detectDragGestures(onDragStart = {
                    move = if (requestWindowsCaptionMove(window)) null
                    else if (System.getProperty("os.name").startsWith("Windows")) PhysicalWindowDrag(window).let { it::move }
                    else {
                        val origin = window.location
                        val pointer = java.awt.MouseInfo.getPointerInfo().location
                        val action: () -> Unit = { val currentPointer = java.awt.MouseInfo.getPointerInfo().location; window.setLocation(origin.x + currentPointer.x - pointer.x, origin.y + currentPointer.y - pointer.y) }
                        action
                    }
                }, onDrag = { change, _ -> change.consume(); move?.invoke(); wake() }, onDragEnd = { move = null }, onDragCancel = { move = null })
            })
        AnimatedVisibility(if (immersive) hovered && visible else visible || !state.playing,
            enter = fadeIn(), exit = if (immersive && !hovered) ExitTransition.None else fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                val light = isLightTheme
                val lightControls = background.copy(alpha = .94f)
                if (immersive) {
                    val controlsBackground = if (light) Modifier.background(lightControls, containerShape).padding(horizontal = 8.dp) else Modifier
                    if (message.isBlank()) Row(Modifier.align(Alignment.Center).then(controlsBackground), horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
                        PlayerIcon("previous", "上一个", previous, hasPrevious)
                        FilledIconButton(onClick = { actions?.togglePlay(); wake() }, enabled = state.ready,
                            modifier = Modifier.size(64.dp), shape = controlShape,
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = foreground.copy(alpha = .14f))) {
                            AppIcon(if (state.playing) "pause" else "play", if (state.playing) "暂停" else "播放", Modifier.size(32.dp))
                        }
                        PlayerIcon("next", "下一个", next, hasNext)
                    }
                } else {
                    val top = if (light) Modifier.background(lightControls)
                        else Modifier.background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .85f), Color.Transparent)))
                    val bottom = if (light) Modifier.background(lightControls)
                        else Modifier.background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .92f))))
                    Row(Modifier.fillMaxWidth().align(Alignment.TopCenter)
                        .then(top)
                        .padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        PlayerIcon("back", "返回", back)
                        Text(title, Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        PlayerMenu("音轨", "audio", state.audio.map { track -> PlayerChoice(track.title, track.selected) { actions?.selectAudio(track.id); wake() } }, { menuOpen = it; wake() }, state.audio.isNotEmpty())
                        PlayerMenu("字幕", "subtitles", listOf(PlayerChoice("关闭字幕", state.subtitles.none { it.selected }) { actions?.selectSubtitle(null); wake() }) +
                            state.subtitles.map { track -> PlayerChoice(track.title, track.selected) { actions?.selectSubtitle(track.id); wake() } } +
                            PlayerChoice("载入字幕文件") { addSubtitle() }, { menuOpen = it; wake() }, state.ready)
                        PlayerMenu("画面填充", "aspect-ratio", listOf(
                            PlayerChoice("适应画面", state.aspect == AspectRatioMode.FIT) { actions?.setAspect(AspectRatioMode.FIT); wake() },
                            PlayerChoice("裁剪填充", state.aspect == AspectRatioMode.CROP) { actions?.setAspect(AspectRatioMode.CROP); wake() },
                            PlayerChoice("拉伸画面", state.aspect == AspectRatioMode.STRETCH) { actions?.setAspect(AspectRatioMode.STRETCH); wake() },
                        ), { menuOpen = it; wake() })
                        PlayerIcon("windowed", "窗口化", toggleImmersive)
                        if (stop != null) PlayerIcon("close", "关闭视频", stop)
                    }
                    Column(Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                        .then(bottom)
                        .padding(horizontal = 24.dp, vertical = 14.dp)) {
                        Box(Modifier.fillMaxWidth().height(40.dp)) {
                            val bufferedTint = iconTint.copy(alpha = .4f)
                            val trackTint = foreground.copy(alpha = .12f)
                            Canvas(Modifier.matchParentSize().padding(horizontal = 10.dp)) {
                                val start = Offset(0f, size.height / 2)
                                drawLine(trackTint, start, Offset(size.width, start.y), 4.dp.toPx(), StrokeCap.Round)
                                if (state.duration > 0 && state.buffered > 0) drawLine(bufferedTint, start,
                                    Offset(size.width * (state.buffered.toFloat() / state.duration).coerceIn(0f, 1f), start.y), 4.dp.toPx(), StrokeCap.Round)
                            }
                            RoundSlider(value = if (timelineDuration > 0) (displayed.toDouble() / timelineDuration).toFloat().coerceIn(0f, 1f) else 0f,
                                change = {
                                    if (drag == null) dragDuration = state.duration
                                    drag = it
                                    wake()
                                },
                                finish = { drag?.let { seek((it * dragDuration.toDouble()).toLong()) }; drag = null },
                                enabled = (state.ready || drag != null) && timelineDuration > 0, inactive = Color.Transparent,
                                modifier = Modifier.fillMaxSize().semantics { contentDescription = "播放进度" })
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            PlayerIcon("previous", "上一个", previous, hasPrevious)
                            PlayerIcon(if (state.playing) "pause" else "play", if (state.playing) "暂停" else "播放", { actions?.togglePlay(); wake() }, state.ready)
                            PlayerIcon("next", "下一个", next, hasNext)
                            Text("${timeLabel(displayed)} / ${timeLabel(state.duration)}", Modifier.padding(horizontal = 10.dp), style = MaterialTheme.typography.bodySmall)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PlayerIcon(if (localVolume == 0f) "volume-off" else "volume", "静音切换", { mute() }, state.ready)
                                RoundSlider(localVolume, { volume(it) }, Modifier.width(92.dp).height(36.dp).semantics { contentDescription = "音量" }, enabled = state.ready, color = foreground, smallThumb = true)
                            }
                            Spacer(Modifier.weight(1f))
                            PlayerMenu("倍速", "speed", listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f, 3f).map { speed -> PlayerChoice("${speed}×", state.speed == speed) { actions?.setSpeed(speed); wake() } }, { menuOpen = it; wake() }, state.ready)
                            PlayerMenu("画质", "movie", qualities.map { choice -> PlayerChoice(choice.label, choice.id == quality.id) { selectQuality(choice); wake() } }, { menuOpen = it; wake() }, qualities.size > 1, text = quality.label)
                            PlayerIcon(if (fullscreen) "fullscreen-exit" else "fullscreen", if (fullscreen) "退出全屏" else "全屏", { toggleFullscreen(); wake() })
                        }
                    }
                }
            }
        }
        val loadingMessage = message.ifBlank { if (state.buffering) "缓冲中" else "" }
        val statusBackground = if (isLightTheme) Modifier.background(panel.copy(alpha = .94f), containerShape) else Modifier
        if (loadingMessage.isNotBlank()) Column(Modifier.align(Alignment.Center).widthIn(max = 480.dp).then(statusBackground).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!error) CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
            Text(loadingMessage)
            if (!error) state.loadingSpeed?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = foreground) }
            if (error) Button(onClick = retry, shape = controlShape) { Text("重试") }
        }
        if (immersive && hovered) {
            FilledIconButton(onClick = toggleImmersive, modifier = Modifier.align(Alignment.TopEnd).padding(10.dp).size(40.dp),
                shape = controlShape, colors = IconButtonDefaults.filledIconButtonColors(containerColor = if (isLightTheme) panel.copy(alpha = .94f) else Color.Black.copy(alpha = .42f))) {
                AppIcon("restore", "退出窗口化", tint = foreground.copy(alpha = .62f))
            }
        }
    }
}

@Composable
private fun PlayerIcon(icon: String, label: String, click: () -> Unit, enabled: Boolean = true, modifier: Modifier = Modifier) {
    IconButton(onClick = click, enabled = enabled, modifier = modifier) { AppIcon(icon, label, tint = if (enabled) iconTint else iconTint.copy(alpha = .35f)) }
}

private data class PlayerChoice(val label: String, val selected: Boolean = false, val action: () -> Unit)

@Composable
private fun PlayerMenu(label: String, icon: String, items: List<PlayerChoice>, opened: (Boolean) -> Unit, enabled: Boolean = true, text: String? = null) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        if (text == null) PlayerIcon(icon, label, { expanded = true; opened(true) }, enabled)
        else ActionTextButton(onClick = { expanded = true; opened(true) }, enabled = enabled, shape = controlShape, modifier = Modifier.semantics { contentDescription = label }) { Text(text, color = iconTint) }
        DropdownMenu(expanded, { expanded = false; opened(false) }) {
            items.forEach { choice -> DropdownMenuItem(
                text = { Text(choice.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Normal) },
                trailingIcon = { Box(Modifier.size(20.dp)) { if (choice.selected) AppIcon("check", null, Modifier.size(20.dp)) } },
                modifier = Modifier.semantics { selected = choice.selected },
                onClick = { choice.action(); expanded = false; opened(false) }) }
        }
    }
}
