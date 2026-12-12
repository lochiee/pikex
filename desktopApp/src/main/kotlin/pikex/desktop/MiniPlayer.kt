package pikex.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal const val VideoAspectRatio = 16f / 9f

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.playerVolumeScroll(enabled: Boolean, change: (Float) -> Unit): Modifier =
    onPointerEvent(PointerEventType.Scroll) { event ->
        val delta = event.changes.filterNot { it.isConsumed }.sumOf { it.scrollDelta.y.toDouble() }.toFloat()
        if (enabled && delta != 0f) {
            change(-delta * .05f)
            event.changes.forEach { it.consume() }
        }
    }

@Composable
internal fun PlayerViewport(
    minimized: Boolean, expand: () -> Unit, videoAspect: Float = VideoAspectRatio,
    video: @Composable () -> Unit, miniControls: @Composable () -> Unit,
) {
    Row(Modifier.fillMaxSize()) {
        val videoSize = if (minimized) Modifier.aspectRatio(videoAspect, matchHeightConstraintsFirst = true)
            .clickable(onClickLabel = "展开播放器", onClick = expand) else Modifier.weight(1f).fillMaxHeight()
        Box(videoSize) {
            video()
        }
        if (minimized) Box(Modifier.weight(1f).fillMaxHeight().background(panel)) { miniControls() }
    }
}

@Composable
internal fun MiniPlayerControls(
    title: String, state: PlayerSnapshot, actions: PlayerActions?, expand: () -> Unit, stop: () -> Unit,
    hasPrevious: Boolean = false, hasNext: Boolean = false, previous: () -> Unit = {}, next: () -> Unit = {},
    message: String = "", error: Boolean = false, retry: () -> Unit = {},
) {
    var volume by remember(state.volume) { mutableFloatStateOf(state.volume) }
    var beforeMute by remember { mutableFloatStateOf(1f) }
    fun changeVolume(value: Float) { volume = value.coerceIn(0f, 1f); actions?.setVolume(volume) }
    Row(Modifier.fillMaxSize().playerVolumeScroll(state.ready && actions != null) { changeVolume(volume + it) }
        .padding(horizontal = 12.dp).semantics { contentDescription = "迷你播放器" }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(onClickLabel = "展开播放器", onClick = expand).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            val status = message.ifBlank { if (state.buffering) "缓冲中" else "" }
            Text(if (status.isEmpty()) "${timeLabel(state.position)} / ${timeLabel(state.duration)}"
                else if (!error && state.loadingSpeed != null) "$status  ${state.loadingSpeed}" else status,
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = iconTint)
        }
        if (error) ActionTextButton(onClick = retry, shape = controlShape) { Text("重试") }
        IconButton(onClick = previous, enabled = hasPrevious) { AppIcon("previous", "上一个") }
        IconButton(onClick = { actions?.togglePlay() }, enabled = state.ready) { AppIcon(if (state.playing) "pause" else "play", if (state.playing) "暂停" else "播放") }
        IconButton(onClick = next, enabled = hasNext) { AppIcon("next", "下一个") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                if (volume > 0) { beforeMute = volume; changeVolume(0f) } else changeVolume(beforeMute)
            }, enabled = state.ready) { AppIcon(if (volume == 0f) "volume-off" else "volume", "静音切换") }
            RoundSlider(volume, ::changeVolume, Modifier.width(80.dp).height(36.dp).semantics { contentDescription = "音量" },
                enabled = state.ready, color = foreground, smallThumb = true)
        }
        IconButton(onClick = stop) { AppIcon("close", "关闭播放") }
    }
}
