// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from NihilDigit/piko 8e0d9ca9, MediampPlaybackBackend.kt and MpvTracks.kt.
// Pikex adaptation: original-stream sessions, local progress storage and bounded shutdown, 2026-12-07.
package pikex.desktop

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.PlaybackErrorCode
import org.openani.mediamp.PlaybackException
import org.openani.mediamp.features.AspectRatioMode
import org.openani.mediamp.features.AudioLevelController
import org.openani.mediamp.features.PlaybackSpeed
import org.openani.mediamp.features.VideoAspectRatio
import org.openani.mediamp.mpv.*
import org.openani.mediamp.source.UriMediaData
import pikex.library.MediaLink
import pikex.playback.LoadingSpeed
import pikex.playback.PlayerFailure
import pikex.playback.PlayerSession
import pikex.playback.PlaybackTransport
import pikex.platform.playbackCacheByteLimit
import pikex.playback.formatTransferRate

internal data class PlayerTrack(val id: String, val title: String, val selected: Boolean)
internal data class PlayerSnapshot(
    val position: Long = 0, val duration: Long = 0, val buffered: Long = 0,
    val ready: Boolean = false, val playing: Boolean = false, val buffering: Boolean = false,
    val volume: Float = 1f, val speed: Float = 1f, val aspect: AspectRatioMode = AspectRatioMode.FIT,
    val decoder: String = "", val videoCodec: String = "",
    val audio: List<PlayerTrack> = emptyList(), val subtitles: List<PlayerTrack> = emptyList(),
    val loadingSpeed: String? = null,
    val videoAspect: Float? = null,
)

internal interface PlayerActions {
    fun togglePlay()
    fun seek(position: Long)
    fun setVolume(value: Float)
    fun setSpeed(value: Float)
    fun setAspect(value: AspectRatioMode)
    fun selectAudio(id: String)
    fun selectSubtitle(id: String?)
}

internal fun newPlayer(context: Any, hardwareDecoding: Boolean = true): MpvMediampPlayer {
    MPVHandle.setLogHandler { } // Native logs can contain signed cloud URLs.
    return MpvMediampPlayer(context, kotlin.coroutines.EmptyCoroutineContext) { handle ->
        mapOf(
            "config" to "no", "ytdl" to "no", "sub-auto" to "no", "audio-file-auto" to "no",
            "hwdec" to if (hardwareDecoding) "auto,auto-copy" else "no", "hwdec-codecs" to "all",
            "network-timeout" to "15", "cache" to "yes",
            "demuxer-max-back-bytes" to "33554432",
            "osd-level" to "0", "slang" to "zh-CN,zh,chi,zho,en", "sub-codepage" to "auto",
            "sub-scale-with-window" to "no", "sub-use-margins" to "no",
        ).forEach { (key, value) -> handle.option(key, value) }
    }
}

internal class PikoPlaybackBackend(
    val player: MpvMediampPlayer, private val playWhenReady: Boolean = true,
    private val saveVolume: (Float) -> Unit = {},
) : PlayerSession, PlayerActions {
    internal val handle = JvmMpvMediampPlayer::class.java.getMethod("getHandle\$mediamp_mpv").invoke(player) as MPVHandle
    private val restarts = MutableStateFlow(0L)
    private val starts = MutableStateFlow(0L)
    @Volatile private var reachedEof: Boolean? = null
    @Volatile private var closing = false
    private var opened = false
    private var networkSource = false
    private var transport: PlaybackTransport? = null
    private var loadingSpeed = LoadingSpeed()
    private var seekGeneration: Long? = null
    private var seekDeadline = 0L
    private var pendingSeek: Long? = null
    private var detailsAt = 0L
    private var sourceDurationMillis = 0L
    private var sourceBytesPerSecond: Long? = null
    private var cacheMinutes = 1
    private var lastPosition = 0L
    override val positionMs: Long get() = lastPosition
    var durationMs = 0L
        private set
    var changed = false
        private set
    var snapshot by mutableStateOf(PlayerSnapshot())
        private set

    init {
        val field = MPVHandle::class.java.getDeclaredField("eventListener").apply { isAccessible = true }
        val delegate = field.get(handle) as EventListener
        handle.setEventListener(object : EventListener by delegate {
            override fun onStartFile(playlistEntryId: Long) {
                if (closing) return
                runCatching { delegate.onStartFile(playlistEntryId) }
                reachedEof = null
                starts.value += 1
            }
            override fun onEndFile(reason: Int, mpvError: Int, playlistEntryId: Long) {
                if (closing) return
                runCatching { delegate.onEndFile(reason, mpvError, playlistEntryId) }
                reachedEof = reason == 0 && mpvError >= 0 // MPV_END_FILE_REASON_EOF
            }
            override fun onEvent(event: Int) {
                if (closing) return
                runCatching { delegate.onEvent(event) }
                if (event == MPVEvent.PLAYBACK_RESTART) restarts.value += 1
            }
        })
    }

    override suspend fun open(link: MediaLink, startMs: Long) {
        opened = false
        seekGeneration = null
        pendingSeek = null
        detailsAt = 0L
        durationMs = 0L
        transport = link.transport
        sourceBytesPerSecond = link.bytesPerSecond
        setCacheMinutes(cacheMinutes)
        loadingSpeed = LoadingSpeed()
        networkSource = link.url.startsWith("https://") || link.url.startsWith("http://")
        lastPosition = startMs.coerceAtLeast(0)
        sourceDurationMillis = link.durationMillis?.coerceAtLeast(0) ?: 0
        val generation = restarts.value
        val startGeneration = starts.value
        val reconnect = if (link.url.startsWith("http://127.0.0.1:"))
            "reconnect=0,reconnect_streamed=0,reconnect_on_network_error=0"
        else "reconnect=1,reconnect_streamed=1,reconnect_delay_max=2"
        // FFmpeg owns HTTP here, independently of Java's proxy selector.
        handle.setPropertyString("stream-lavf-o", "$reconnect,http_proxy=")
        try {
            withTimeout(28_000) {
                // Pass resume position with loadfile: a second seek after opening races the first frames.
                player.setMediaData(UriMediaData(link.url), playWhenReady = playWhenReady, startPositionMillis = lastPosition)
                combine(starts, restarts, player.state) { started, restarted, state ->
                    if (started > startGeneration) state.mediaStatus as? MediaStatus.Error
                        ?: MediaStatus.Ready.takeIf { restarted > generation } else null
                }.first { it != null }?.let { status ->
                    if (status is MediaStatus.Error) throw status.error.toPlayerFailure()
                }
            }
            if (lastPosition >= 5_000) {
                val requested = lastPosition
                val arrived = withTimeoutOrNull(3_000) {
                    player.currentPositionMillis.first { kotlin.math.abs(it - requested) <= 3_000 }
                }
                if (arrived == null) throw PlayerFailure(networkSource, "视频未能跳到保存的播放位置")
            }
            opened = true
            capture(forceDetails = true)
        } catch (error: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            player.stopPlayback()
            throw PlayerFailure(true, "连接视频超时")
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error is PlaybackException) throw error.toPlayerFailure()
            throw error
        }
    }

    fun setCacheMinutes(minutes: Int) {
        cacheMinutes = minutes.coerceIn(1, 10)
        val seconds = cacheMinutes * 60
        val bytes = playbackCacheByteLimit(seconds, sourceBytesPerSecond)
        handle.setPropertyString("cache-secs", seconds.toString())
        handle.setPropertyString("demuxer-max-bytes", bytes.toString())
        transport?.configureCache(seconds, bytes)
    }

    fun capture(forceDetails: Boolean = false) {
        if (closing) return
        val state = player.state.value
        val ready = opened && (state.mediaStatus == MediaStatus.Ready || state.mediaStatus == MediaStatus.Ended)
        if (ready) {
            val duration = player.mediaProperties.value?.durationMillis?.takeIf { it > 0 } ?: sourceDurationMillis
            val position = if (state.mediaStatus == MediaStatus.Ended) {
                if (duration > 0 && lastPosition in (duration - 1_000).coerceAtLeast(0)..duration) duration else lastPosition
            } else {
                val sample = player.currentPositionMillis.value.coerceAtLeast(0)
                val target = pendingSeek
                if (target != null && kotlin.math.abs(sample - target) <= 1_500) {
                    pendingSeek = null
                    sample
                } else if (target != null && System.nanoTime() < seekDeadline) lastPosition
                // A failed reopen or a demuxer reset can briefly report the beginning.
                else sample.takeIf { it >= lastPosition || it > 0 && it >= lastPosition - 1_500 } ?: lastPosition
            }
            if (position != lastPosition || duration > 0 && duration != durationMs && position > 0) changed = true
            lastPosition = position
            if (duration > 0) durationMs = duration
        }
        val cache = property("demuxer-cache-duration")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
        val now = System.nanoTime()
        val refreshDetails = forceDetails || detailsAt == 0L || now - detailsAt >= 1_000_000_000L
        val speed = if (refreshDetails) property("speed")?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 1f
            else snapshot.speed
        val seeking = seekGeneration?.let { it == restarts.value && System.nanoTime() < seekDeadline } == true ||
            property("seeking") == "yes"
        if (!seeking) seekGeneration = null
        val playing = state.playWhenReady && state.mediaStatus != MediaStatus.Ended
        val buffering = state.isBuffering || seeking
        val loading = !opened || buffering
        val activeTransport = transport
        activeTransport?.update(loading, playing, if (seeking) null else cache?.div(speed))
        val rate = if (activeTransport != null) loadingSpeed.sample(activeTransport.receivedBytes.takeIf { loading })
            else if (loading && networkSource) property("cache-speed")?.toLongOrNull()?.takeIf { it >= 0 }?.let(::formatTransferRate)
            else null
        val details = if (refreshDetails) {
            detailsAt = now
            val tracks = if (opened) readTracks() else emptyList<PlayerTrack>() to emptyList()
            val aspect = if (opened) {
                property("video-out-params/aspect")?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
                    ?: property("dheight")?.toFloatOrNull()?.takeIf { it > 0f }?.let { height ->
                        property("dwidth")?.toFloatOrNull()?.takeIf { it > 0f }?.div(height)
                    }
            } else null
            val rotation = if (aspect != null) property("video-out-params/rotate")?.toIntOrNull() ?: 0 else 0
            val displayAspect = aspect?.let { if (rotation % 180 != 0) 1f / it else it } ?: snapshot.videoAspect
            snapshot.copy(
                volume = (property("volume")?.toFloatOrNull()?.div(100) ?: 1f).coerceIn(0f, 1f),
                speed = speed, aspect = player.features[VideoAspectRatio.Key]?.mode?.value ?: AspectRatioMode.FIT,
                decoder = property("hwdec-current").orEmpty(), videoCodec = property("video-codec").orEmpty(),
                audio = tracks.first, subtitles = tracks.second,
                videoAspect = displayAspect,
            )
        } else snapshot
        val buffered = lastPosition + ((cache ?: 0.0) * 1000).toLong()
        snapshot = details.copy(position = lastPosition, duration = durationMs,
            buffered = if (durationMs > 0) buffered.coerceAtMost(durationMs) else buffered,
            ready = ready, playing = playing, buffering = buffering, loadingSpeed = rate)
    }

    private fun readTracks(): Pair<List<PlayerTrack>, List<PlayerTrack>> {
        val audio = mutableListOf<PlayerTrack>()
        val subtitles = mutableListOf<PlayerTrack>()
        val count = property("track-list/count")?.toIntOrNull()?.coerceIn(0, 256) ?: 0
        for (i in 0 until count) {
            val prefix = "track-list/$i"
            val id = property("$prefix/id") ?: continue
            val kind = property("$prefix/type") ?: continue
            if (kind != "audio" && kind != "sub") continue
            val title = listOfNotNull(property("$prefix/title")?.takeIf { it.isNotBlank() },
                property("$prefix/lang")?.takeIf { it.isNotBlank() }).joinToString(" / ")
                .ifBlank { if (kind == "audio") "音轨 $id" else "字幕 $id" }
            val track = PlayerTrack(id, title, property("$prefix/selected") == "yes")
            when (kind) { "audio" -> audio += track; "sub" -> subtitles += track }
        }
        return audio to subtitles
    }

    internal fun property(name: String): String? = if (closing) null else runCatching { handle.getPropertyString(name) }.getOrNull()
    suspend fun awaitNaturalEnd() {
        while (true) {
            val status = player.state.value.mediaStatus
            val eof = reachedEof
            val completed = eof == true || eof == null &&
                (property("eof-reached") == "yes" || status == MediaStatus.Ended && durationMs > 0)
            if (completed && opened && transport?.issue == null && lastPosition > 0 &&
                (durationMs <= 0 || durationMs - lastPosition <= 2_000)) break
            delay(100)
        }
        if (durationMs > 0) {
            lastPosition = durationMs
            changed = true
        }
    }

    override suspend fun awaitFailure(): PlayerFailure {
        val status = player.state.first {
            it.mediaStatus is MediaStatus.Error || (it.mediaStatus == MediaStatus.Ended &&
                (transport?.issue != null || networkSource && lastPosition > 0 && durationMs - lastPosition > 8_000))
        }.mediaStatus
        return (status as? MediaStatus.Error)?.error?.toPlayerFailure() ?: PlayerFailure(true, "原画读取中断")
    }

    override fun togglePlay() {
        if (player.state.value.mediaStatus == MediaStatus.Ended) { seek(0); player.play() }
        else if (player.state.value.playWhenReady) player.pause() else player.play()
    }
    override fun seek(position: Long) {
        if (!opened || closing) return
        val end = durationMs.takeIf { it > 0 }?.let { it - minOf(250, it / 20) } ?: Long.MAX_VALUE
        val target = position.coerceIn(0, end)
        if (target != lastPosition) {
            seekGeneration = restarts.value
            seekDeadline = System.nanoTime() + 4_000_000_000L
            pendingSeek = target
            lastPosition = target
            changed = true
            transport?.seek()
        }
        handle.command("seek", "${target / 1000.0}", "absolute+exact")
    }
    override fun setVolume(value: Float) {
        if (!value.isFinite()) return
        val volume = value.coerceIn(0f, 1f)
        player.features[AudioLevelController.Key]?.let { it.setVolume(volume); if (volume > 0) it.setMute(false) }
        saveVolume(volume)
        capture(forceDetails = true)
    }
    override fun setSpeed(value: Float) {
        if (!value.isFinite()) return
        val speed = value.coerceIn(.25f, 4f)
        player.features[PlaybackSpeed.Key]?.set(speed)
        // MediaMP skips rate changes while paused; mirror Piko's direct libmpv update.
        handle.setPropertyDouble("speed", speed.toDouble())
        capture(forceDetails = true)
    }
    override fun setAspect(value: AspectRatioMode) { player.features[VideoAspectRatio.Key]?.setMode(value); capture(forceDetails = true) }
    override fun selectAudio(id: String) { handle.setPropertyString("aid", id); capture(forceDetails = true) }
    override fun selectSubtitle(id: String?) { handle.setPropertyString("sid", id ?: "no"); capture(forceDetails = true) }
    fun setHardwareDecoding(enabled: Boolean) { handle.setPropertyString("hwdec", if (enabled) "auto,auto-copy" else "no") }
    fun addSubtitle(path: String) { handle.command("sub-add", path, "select"); capture(forceDetails = true) }

    suspend fun release() {
        if (closing) return
        try {
            player.stopPlayback()
            handle.command("stop")
            withTimeoutOrNull(2_500) { while (property("idle-active") != "yes") delay(15) }
        } finally {
            closing = true
            try {
                detachListener()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { player.close() }
            }
        }
    }

    private fun detachListener() {
        // Callbacks may still arrive while native threads drain after the UI has gone away.
        handle.setEventListener(object : EventListener {
            override fun onPropertyChange(name: String) = Unit
            override fun onPropertyChange(name: String, value: Boolean) = Unit
            override fun onPropertyChange(name: String, value: Long) = Unit
            override fun onPropertyChange(name: String, value: Double) = Unit
            override fun onPropertyChange(name: String, value: String) = Unit
            override fun onStartFile(playlistEntryId: Long) = Unit
            override fun onEndFile(reason: Int, mpvError: Int, playlistEntryId: Long) = Unit
            override fun onEvent(event: Int) = Unit
        })
    }
}

private fun PlaybackException.toPlayerFailure() = PlayerFailure(
    code == PlaybackErrorCode.IO || code == PlaybackErrorCode.ACCESS_DENIED,
    when (code) {
        PlaybackErrorCode.IO -> "原画读取中断"
        PlaybackErrorCode.ACCESS_DENIED -> "原画访问被拒绝"
        PlaybackErrorCode.UNSUPPORTED_FORMAT -> "播放器无法识别此视频格式"
        PlaybackErrorCode.DECODING -> "视频解码失败，可尝试关闭硬件解码"
        PlaybackErrorCode.INTERNAL -> "播放器初始化或渲染失败"
    },
)
