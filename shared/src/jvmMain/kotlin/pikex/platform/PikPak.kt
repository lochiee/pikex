package pikex.platform

import com.sun.jna.platform.win32.Crypt32Util
import io.github.nihildigit.pikpak.InteractiveLoginRequiredException
import io.github.nihildigit.pikpak.DeviceAuthorizationException
import io.github.nihildigit.pikpak.DeviceAuthorizationFailureReason
import io.github.nihildigit.pikpak.FileDetail
import io.github.nihildigit.pikpak.MediaVariant
import io.github.nihildigit.pikpak.FILE_USAGE_FETCH
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.PikPakFileHandle
import io.github.nihildigit.pikpak.VariantLink
import io.github.nihildigit.pikpak.PikPakException
import io.github.nihildigit.pikpak.Session
import io.github.nihildigit.pikpak.SessionStore
import io.github.nihildigit.pikpak.getFile
import io.github.nihildigit.pikpak.FileFilter
import io.github.nihildigit.pikpak.batchGetFiles
import io.github.nihildigit.pikpak.listFilesPaged
import io.github.nihildigit.pikpak.remoteSize
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import io.github.nihildigit.pikpak.VariantPreference
import io.github.nihildigit.pikpak.resolveVariant
import io.ktor.client.HttpClient
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.time.TimeSource
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds
import pikex.library.CatalogFailure
import pikex.library.CloudEntry
import pikex.library.CloudPage
import pikex.library.Drive
import pikex.library.Folder
import pikex.library.MediaLink
import pikex.library.PlaybackQuality
import pikex.library.VideoFileInfo
import pikex.library.normalizeLoginAccount

class ProtectedValue(private val path: Path) {
    fun read(): String? {
        val encrypted = try {
            Files.readAllBytes(path)
        } catch (_: NoSuchFileException) {
            return null
        }
        val clear = Crypt32Util.cryptUnprotectData(encrypted)
        return try { clear.decodeToString() } finally { clear.fill(0) }
    }

    fun write(value: String?) {
        if (value == null) {
            Files.deleteIfExists(path)
            return
        }
        val clear = value.encodeToByteArray()
        val encrypted = try { Crypt32Util.cryptProtectData(clear) } finally { clear.fill(0) }
        val temporary = Files.createTempFile(path.parent, ".credential-", ".tmp")
        try {
            Files.write(temporary, encrypted)
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

class GoogleLoginChallenge(val userCode: String, val loginUrl: String) {
    init {
        val uri = try { URI(loginUrl) } catch (_: Exception) { throw CatalogFailure("Google 登录地址无效，请重试") }
        if (userCode.isBlank() || uri.scheme != "https" || uri.host != "mypikpak.com" || uri.userInfo != null || uri.port !in setOf(-1, 443)) {
            throw CatalogFailure("Google 登录地址无效，请重试")
        }
    }
    override fun toString() = "GoogleLoginChallenge([redacted])"
}

class PikPak(
    private val session: ProtectedValue,
    private val httpClient: HttpClient? = null,
    proxyMode: ProxyMode = ProxyMode.NONE,
) : Drive, AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }
    private val persistenceLock = Any()
    private val playbackCooldown = PlaybackCooldown()
    private val playbackBlocks = PlaybackBlockStore()
    private var playbackCacheSeconds = 60
    private var playbackByteRate: Long? = null
    val videoCacheBytes: Long get() = playbackBlocks.size
    val videoCacheLimit: Long get() = playbackBlocks.limit

    fun clearVideoCache() = playbackBlocks.clear()

    @Synchronized
    fun configurePlaybackCache(minutes: Int) {
        playbackCacheSeconds = minutes.coerceIn(1, 10) * 60
        playbackBlocks.resize(playbackCacheByteLimit(playbackCacheSeconds, playbackByteRate))
    }

    @Synchronized
    private fun updatePlaybackByteRate(rate: Long?) {
        playbackByteRate = rate
        playbackBlocks.resize(playbackCacheByteLimit(playbackCacheSeconds, rate))
    }
    private val videoInfoRequests = Semaphore(2)
    private val directPlayback = lazy { PlaybackNetwork(ProxyMode.NONE, cooldown = playbackCooldown) }
    private val systemPlayback = lazy { PlaybackNetwork(ProxyMode.SYSTEM, cooldown = playbackCooldown) }
    @Volatile private var playbackProxyMode = proxyMode
    private val playbackCdn = lazy { playbackHttpClient({ playbackProxyMode }, playbackCooldown) }
    private var currentStore = LoginSessionStore(staging = false)
    private val clientState = lazy { MutableStateFlow(createClient(currentStore)) }
    private val clients get() = clientState.value
    private val client get() = clients.value
    private val thumbnailUrls = LinkedHashMap<String, String>()
    private var thumbnailClient: PikPakClient? = null

    fun clearThumbnailLookup() = synchronized(thumbnailUrls) { thumbnailUrls.clear() }

    @OptIn(ExperimentalCoroutinesApi::class)
    val accounts = flow { emitAll(clients.flatMapLatest { it.sessionFlow }.map { it?.sub }) }
    fun cachedAccount(): String? = session.read()?.let { json.decodeFromString<Session>(it).sub }
    suspend fun restore(): String = client.login().sub
    suspend fun logout() {
        client.logout()
        playbackBlocks.clear()
    }

    fun driveLatencySamples() = periodicDriveLatency {
        val active = client
        val owner = active.sessionFlow.value?.sub ?: return@periodicDriveLatency null
        val started = TimeSource.Monotonic.markNow()
        // The explicit default filter keeps the SDK from warming CDN connections for this probe.
        active.listFilesPaged(pageSize = 1, extraFilters = mapOf(FileFilter.trashed(false)))
        started.elapsedNow().inWholeMilliseconds.takeIf { active === client && active.sessionFlow.value?.sub == owner }
    }

    fun configurePlaybackProxy(mode: ProxyMode) { playbackProxyMode = mode }

    suspend fun login(account: String, password: String): String {
        val username = normalizeLoginAccount(account)
        if (password.isEmpty()) throw CatalogFailure("请输入密码")
        var secret: String? = password
        try {
            return loginWithClient(username, { secret ?: throw CatalogFailure("PikPak 登录已过期，请重新输入密码") }) { it.login() }
        } finally { secret = null }
    }

    suspend fun loginGoogle(waiting: suspend (GoogleLoginChallenge) -> Unit): String = loginWithClient { candidate ->
        val authorization = candidate.startDeviceAuthorization(platformName = "Pikex")
        waiting(GoogleLoginChallenge(authorization.userCode, authorization.googleAuthUrl))
        candidate.awaitDeviceAuthorization(authorization)
    }

    private suspend fun loginWithClient(username: String = "", password: (suspend () -> String)? = null,
        authenticate: suspend (PikPakClient) -> Session): String {
        val store = LoginSessionStore(staging = true)
        val candidate = createClient(store, username, password)
        var adopted = false
        try {
            val authenticated = authenticate(candidate)
            if (authenticated.sub.isBlank()) throw CatalogFailure("PikPak 未返回有效账户，请重新登录")
            currentCoroutineContext().ensureActive()
            store.commit()
            val previous = client
            playbackBlocks.clear()
            clients.value = candidate
            adopted = true
            previous.close()
            return authenticated.sub
        } finally {
            if (!adopted) candidate.close()
        }
    }

    private fun createClient(store: SessionStore, username: String = "", password: (suspend () -> String)? = null) =
        PikPakClient("pikex", passwordSupplier = password, sessionStore = store, loginUsername = username,
            httpClient = httpClient, cdnHttpClient = playbackCdn.value).apply { keepDriveReadOnly() }

    // A failed login or a late write from an old client must not replace the active account's session.
    private inner class LoginSessionStore(private var staging: Boolean) : SessionStore {
        private var pending: Session? = null
        override suspend fun load(account: String): Session? = synchronized(persistenceLock) {
            if (staging) pending else if (this === currentStore) session.read()?.let { json.decodeFromString<Session>(it) } else null
        }
        override suspend fun save(account: String, session: Session) = synchronized(persistenceLock) {
            if (staging) pending = session
            else if (this === currentStore) this@PikPak.session.write(json.encodeToString(session))
        }
        override suspend fun clear(account: String) = synchronized(persistenceLock) {
            if (staging) pending = null else if (this === currentStore) session.write(null)
        }
        fun commit() = synchronized(persistenceLock) {
            val verified = pending ?: throw CatalogFailure("PikPak 登录会话不完整，请重试")
            session.write(json.encodeToString(verified))
            staging = false
            currentStore = this
            pending = null
        }
    }

    override suspend fun folder(id: String): Folder {
        if (id.isEmpty()) return Folder()
        val detail = client.getFile(id)
        if (detail.trashed || detail.kind != "drive#folder") throw CatalogFailure("PikPak 目录已移除或不可访问")
        return Folder(detail.id, detail.name, detail.parentId)
    }

    override suspend fun list(parentId: String, pageToken: String?): CloudPage {
        val active = client
        val page = active.listFilesPaged(parentId = parentId, pageSize = 200, pageToken = pageToken.orEmpty())
        if (page.versionOutdated) throw CatalogFailure("PikPak 目录在分页时发生变化，请重扫")
        synchronized(thumbnailUrls) {
            if (active === client) {
                if (thumbnailClient !== active) thumbnailUrls.clear()
                thumbnailClient = active
                page.files.filter { it.isFile }.forEach { file ->
                    val url = file.thumbnailLink.takeIf { it.startsWith("https://", true) }
                        ?: file.hash.takeIf(String::isNotBlank)?.let(::videoThumbnailUrlOf)
                    if (url != null) thumbnailUrls[file.id] = url
                }
                while (thumbnailUrls.size > 4_096) thumbnailUrls.remove(thumbnailUrls.keys.first())
            }
        }
        return CloudPage(page.files.map { CloudEntry(it.id, it.name, it.isFolder) }, page.nextPageToken)
    }

    suspend fun videoInfo(fileId: String): VideoFileInfo? = videoInfoRequests.withPermit {
        val file = client.getFile(fileId)
        if (file.trashed) null else originalVideoInfo(file.sizeBytes, file.medias)
    }

    override suspend fun resolve(fileId: String): MediaLink = resolve(fileId, PlaybackQuality.Original)

    override suspend fun thumbnail(fileId: String): String? {
        val active = client
        synchronized(thumbnailUrls) {
            if (thumbnailClient === active) thumbnailUrls[fileId]?.let { return it }
        }
        return active.batchGetFiles(listOf(fileId))
        .firstOrNull { it.id == fileId && !it.trashed }
        ?.let { file ->
            file.thumbnailLink.takeIf { it.startsWith("https://", true) }
                ?: file.hash.takeIf { it.isNotBlank() }?.let { videoThumbnailUrlOf(it) }
        }
    }

    override suspend fun resolve(fileId: String, quality: PlaybackQuality): MediaLink =
        selectPlayback(client, fileId, quality).link

    override suspend fun preparePlayback(fileId: String, quality: PlaybackQuality, startMs: Long): MediaLink =
        preparePlayback(fileId, quality, startMs, relayOnly = false)

    override suspend fun preparePlaybackRelay(fileId: String, quality: PlaybackQuality, startMs: Long): MediaLink =
        preparePlayback(fileId, quality, startMs, relayOnly = true)

    private suspend fun preparePlayback(fileId: String, quality: PlaybackQuality, startMs: Long, relayOnly: Boolean): MediaLink {
        val remaining = playbackCooldown.remainingSeconds()
        if (remaining > 0) throw CatalogFailure("PikPak 暂时限制播放请求，请在 $remaining 秒后重试")
        val accountClient = client
        val network = (if (playbackProxyMode == ProxyMode.SYSTEM) systemPlayback else directPlayback).value
        val playbackClient = network.client
        val selected = selectPlayback(accountClient, fileId, quality)
        fun relay(): MediaLink {
            val transport = PlaybackRelay(network.http, selected.link)
            updatePlaybackByteRate(selected.link.bytesPerSecond)
            return selected.link.copy(url = transport.address, expiresAtSeconds = null, transport = transport)
        }
        val original = quality.id == PlaybackQuality.Original.id
        if (relayOnly || selected.detail.hash.isBlank() || (original && selected.detail.sizeBytes <= 0)) return relay()
        val size = if (original) selected.detail.sizeBytes else {
            val remembered = accountClient.knownStreamSize(selected.detail.hash, quality.id)
            remembered ?: try {
                playbackClient.remoteSize(selected.link.url).also {
                    accountClient.rememberStreamSize(selected.detail.hash, quality.id, it)
                }
            } catch (error: PikPakException) {
                if (error.errorMessage.startsWith("remoteSize:")) return relay()
                throw error
            }
        }
        val rate = selected.bitrate?.div(8)?.takeIf { it > 0 }
            ?: selected.link.durationMillis?.div(1000)?.takeIf { it > 0 }?.let { (size / it).takeIf { rate -> rate > 0 } }
        val owner = accountClient.currentSession?.sub?.takeIf { it.isNotBlank() } ?: return relay()
        val detail = selected.detail
        val handle = PikPakFileHandle(client = accountClient, gcid = detail.hash, size = detail.sizeBytes,
            name = detail.name, initialFileId = fileId, parentId = detail.parentId, mediaId = quality.id.takeUnless { original },
            connectionBudget = accountClient.connectionBudget, streamSize = size,
            initialLink = VariantLink(url = selected.link.url,
                expiresAt = selected.link.expiresAtSeconds?.let { Instant.fromEpochSeconds(it) }))
        val cacheKey = "$owner/$fileId/${detail.revision}/${detail.hash}/${quality.id}/$size"
        updatePlaybackByteRate(rate)
        val stream = PlaybackStream(accountClient, handle, size, rate, playbackCooldown, playbackBlocks, cacheKey)
        stream.prewarm(startMs, selected.link.durationMillis, original)
        return selected.link.copy(url = stream.address, expiresAtSeconds = null, transport = stream, bytesPerSecond = rate)
    }

    private data class SelectedPlayback(val detail: FileDetail, val link: MediaLink, val bitrate: Long?)

    private suspend fun selectPlayback(accountClient: PikPakClient, fileId: String, quality: PlaybackQuality): SelectedPlayback {
        val detail = accountClient.getFile(fileId)
        if (detail.trashed) throw CatalogFailure("PikPak 文件已移除")
        val variants = detail.medias.filter { !it.isOrigin && it.mediaId.isNotBlank() && it.video != null && it.link.url.startsWith("https://", true) }
        val qualities = listOf(PlaybackQuality.Original) + variants.sortedByDescending { it.video?.height ?: 0 }.map {
            PlaybackQuality(it.mediaId, it.video?.height?.takeIf { height -> height > 0 }?.let { height -> "${height}p" }
                ?: it.resolutionName.ifBlank { it.mediaName })
        }.filter { it.label.isNotBlank() }.distinctBy { it.label }
        fun FileDetail.originalHttpsLink() =
            runCatching { resolveVariant(VariantPreference.Original) }.getOrNull()?.takeIf { it.isOrigin }
                ?.link?.takeIf { it.url.startsWith("https://", ignoreCase = true) }
                ?: originalLink.takeIf { it.url.startsWith("https://", ignoreCase = true) }
                ?: medias.firstOrNull { it.isOrigin && it.link.url.startsWith("https://", ignoreCase = true) }?.link
        val link = if (quality.id == PlaybackQuality.Original.id) {
            detail.originalHttpsLink()
                ?: accountClient.getFile(fileId, usage = FILE_USAGE_FETCH).originalHttpsLink()
        } else variants.firstOrNull { it.mediaId == quality.id }?.link
            ?: throw CatalogFailure("所选画质暂不可用，请选择其他画质")
        val url = link?.url?.takeIf { it.startsWith("https://", ignoreCase = true) }
            ?: throw CatalogFailure("PikPak 未提供可用的播放地址，请检查文件状态和播放额度")
        val video = detail.medias.firstOrNull {
            if (quality.id == PlaybackQuality.Original.id) it.isOrigin else it.mediaId == quality.id
        }?.video
        val duration = video?.duration?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000)
        return SelectedPlayback(detail, MediaLink(url, link.expiresAt?.epochSeconds, qualities, duration,
            bytesPerSecond = video?.bitRate?.div(8)?.takeIf { it > 0 }), video?.bitRate)
    }

    override fun close() {
        try {
            if (clientState.isInitialized()) client.close()
        } finally {
            try {
                if (directPlayback.isInitialized()) directPlayback.value.close()
            } finally {
                try { if (systemPlayback.isInitialized()) systemPlayback.value.close() }
                finally { playbackBlocks.clear(); if (playbackCdn.isInitialized()) playbackCdn.value.close() }
            }
        }
    }
}

private fun originalVideoInfo(size: Long, medias: List<MediaVariant>): VideoFileInfo {
    val original = medias.firstOrNull { it.isOrigin && it.video != null }?.video
    return VideoFileInfo(size.takeIf { it > 0 }, original?.videoCodec?.trim()?.takeIf(String::isNotEmpty),
        original?.duration?.takeIf { it > 0 })
}

internal fun periodicDriveLatency(clock: TimeSource = TimeSource.Monotonic, probe: suspend () -> Long?) = flow {
    while (true) {
        val next = clock.markNow() + 30.seconds
        val sample = try {
            withTimeoutOrNull(8.seconds) { probe() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        emit(sample)
        delay(-next.elapsedNow())
    }
}

fun pikPakError(error: Exception): String = when (error) {
    is CatalogFailure -> error.reason
    is InteractiveLoginRequiredException -> "PikPak 登录已过期，请重新登录"
    is PikPakException -> when {
        error.isRefreshTokenInvalid || error.httpStatus == 401 -> "PikPak 登录已过期，请重新登录"
        error.httpStatus == 429 -> "PikPak 请求过于频繁，请稍后重试"
        error.httpStatus == 402 || error.errorMessage.contains("quota", ignoreCase = true) ||
            error.errorMessage.contains("vip", ignoreCase = true) -> "PikPak 播放或流量额度受限"
        error.httpStatus == 403 -> "PikPak 拒绝访问，请检查授权或目录权限"
        error.httpStatus == 404 -> "PikPak 文件或目录不存在"
        else -> "PikPak 请求失败（错误代码 ${error.errorCode}）"
    }
    is IOException -> "PikPak 网络连接失败，请检查网络后重试"
    else -> "操作未完成，请检查 Windows 凭据和本地媒体库权限"
}

fun pikPakLoginError(error: Exception): String = when (error) {
    is CatalogFailure -> error.reason
    is PikPakException -> when {
        error.isCaptchaRequired || error.errorMessage.contains("captcha", ignoreCase = true) ->
            "需要安全验证，请在 PikPak 官方客户端完成验证后重试"
        error.httpStatus == 429 -> "登录尝试过于频繁，请稍后重试"
        (error.httpStatus ?: 0) >= 500 -> "PikPak 服务暂时不可用，请稍后重试"
        error.errorCode == 4002 || error.httpStatus == 401 || error.errorMessage.lowercase() in setOf(
            "invalid_account_or_password", "invalid_credentials", "invalid_password", "password_error", "account_not_found", "user_not_found",
        ) -> "账号或密码不正确，请核对后重试"
        else -> "PikPak 登录失败（错误代码 ${error.errorCode}），请稍后重试"
    }
    is IOException -> "网络连接失败，请检查网络后重试"
    else -> "登录未完成，请检查本机凭据存储是否可用后重试"
}

fun pikPakGoogleError(error: Exception): String = when (error) {
    is DeviceAuthorizationException -> when (error.reason) {
        DeviceAuthorizationFailureReason.EXPIRED_TOKEN -> "Google 登录确认已超时，请重试"
        DeviceAuthorizationFailureReason.ACCESS_DENIED -> "Google 登录授权已取消"
        else -> "Google 登录未完成，请重试"
    }
    else -> pikPakLoginError(error)
}
