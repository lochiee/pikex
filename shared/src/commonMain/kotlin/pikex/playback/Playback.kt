package pikex.playback

import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import pikex.library.CatalogFailure
import pikex.library.Drive
import pikex.library.MediaLink
import pikex.library.PlaybackQuality

enum class StreamIssue(val label: String) {
    EXPIRED("播放地址已失效"),
    REACTIVATING("PikPak 正在激活长期未访问的视频"),
    ACCESS("播放地址拒绝访问"),
    QUOTA("PikPak 播放或流量额度受限"),
    RATE_LIMITED("PikPak 暂时限制播放请求，请稍后重试"),
    NETWORK("读取视频失败，请检查网络"),
}

private val activationStatus = "${StreamIssue.REACTIVATING.label}，完成后将自动播放"

class PlayerFailure(val retryableIo: Boolean, val reason: String) : RuntimeException(reason)

interface PlaybackTransport : AutoCloseable {
    val reactivating: StateFlow<Boolean>? get() = null
    val receivedBytes: Long
    val issue: StreamIssue?
    fun seek()
    fun configureCache(seconds: Int, maxBytes: Long) = Unit
    fun update(waiting: Boolean, playing: Boolean, bufferedSeconds: Double?)
}

interface PlayerSession {
    val positionMs: Long
    suspend fun open(link: MediaLink, startMs: Long)
    suspend fun awaitFailure(): PlayerFailure
}

suspend fun playWithRefresh(
    drive: Drive,
    fileId: String,
    resumeMs: Long,
    player: PlayerSession,
    explainDrive: (Exception) -> String,
    diagnose: suspend (MediaLink) -> StreamIssue? = { null },
    quality: PlaybackQuality = PlaybackQuality.Original,
    resolved: (MediaLink) -> Unit = {},
    status: (String) -> Unit,
): Nothing {
    var position = resumeMs
    var refreshed = false
    var useRelay = false
    var reconnects = 0
    var activationAttempts = 0
    val recoveryDelays = longArrayOf(500, 1_500, 4_000)
    while (true) {
        if (activationAttempts == 0) status(if (refreshed) "正在刷新${quality.label}地址" else "正在解析${quality.label}地址")
        val link = try {
            if (useRelay) drive.preparePlaybackRelay(fileId, quality, position)
            else drive.preparePlayback(fileId, quality, position)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw CatalogFailure("取流失败 · ${explainDrive(error)}")
        }
        if (activationAttempts == 0) status("正在连接${quality.label}")
        var opened = false
        var readySince: TimeSource.Monotonic.ValueTimeMark? = null
        var reconnectDelay = 0L
        try {
            coroutineScope {
                val reactivating = link.transport?.reactivating
                val indicator = reactivating?.let { state ->
                    launch {
                        state.collect { active ->
                            status(if (active) activationStatus else if (opened) "" else "正在连接${quality.label}")
                        }
                    }
                }
                try {
                    resolved(link)
                    var retriedAfterActivation = false
                    while (true) {
                        try {
                            player.open(link, position)
                            opened = true
                            activationAttempts = 0
                            readySince = TimeSource.Monotonic.markNow()
                            status("")
                            throw player.awaitFailure()
                        } catch (failure: PlayerFailure) {
                            if (retriedAfterActivation || reactivating?.value != true) throw failure
                            if (opened) position = player.positionMs.coerceAtLeast(0)
                            if (withTimeoutOrNull(300_000) { reactivating.first { !it } } == null) {
                                throw CatalogFailure("PikPak 激活尚未完成，请稍后重试")
                            }
                            retriedAfterActivation = true
                            opened = false
                        }
                    }
                } finally {
                    indicator?.cancel()
                }
            }
        } catch (error: PlayerFailure) {
            status("正在检查播放连接")
            if (readySince?.elapsedNow()?.let { it >= 15.seconds } == true && player.positionMs > position) {
                refreshed = false
                reconnects = 0
            }
            val issue = link.transport?.issue ?: if (error.retryableIo) {
                if (link.transport != null) StreamIssue.NETWORK
                else if (link.expiresAtSeconds?.let { it <= Clock.System.now().epochSeconds } == true) StreamIssue.EXPIRED
                else diagnose(link) ?: StreamIssue.NETWORK.takeIf {
                    link.url.startsWith("https://", ignoreCase = true) || link.url.startsWith("http://", ignoreCase = true)
                }
            } else null
            if (issue == StreamIssue.REACTIVATING) {
                if (activationAttempts >= 30) throw CatalogFailure("PikPak 激活尚未完成，请稍后重试")
                if (opened) position = player.positionMs.coerceAtLeast(0)
                activationAttempts++
            } else if (issue == StreamIssue.EXPIRED && !refreshed) {
                if (opened) position = player.positionMs.coerceAtLeast(0)
                refreshed = true
            } else if (issue == StreamIssue.NETWORK && reconnects < recoveryDelays.size) {
                if (opened) position = player.positionMs.coerceAtLeast(0)
                if (!opened && link.transport != null) useRelay = true
                reconnectDelay = recoveryDelays[reconnects++]
            } else {
                throw CatalogFailure("播放失败 · ${issue?.label ?: error.reason}")
            }
        } finally {
            link.transport?.close()
        }
        if (activationAttempts > 0) {
            status(activationStatus)
            delay(8_000)
        } else if (reconnectDelay > 0) {
            status("正在重连${quality.label}（$reconnects/${recoveryDelays.size}）")
            delay(reconnectDelay)
        }
    }
}
