package pikex.desktop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.awt.image.BufferedImage
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import kotlinx.coroutines.*
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.jetbrains.skia.Image
import pikex.library.Drive
import pikex.library.MediaLink
import pikex.platform.ProxyMode
import pikex.platform.artworkHttpClient

internal class EpisodeArtwork(private val directory: Path, private val drive: Drive, proxyMode: ProxyMode = ProxyMode.NONE) {
    private val gate = Semaphore(4)
    private val frameCapture = Semaphore(1)
    private val disk = Any()
    private val failed = ConcurrentHashMap<String, Long>()
    @Volatile private var client = lazy { artworkHttpClient(proxyMode) }
    private val http get() = client.value
    private var generation = 0L

    fun configureProxy(mode: ProxyMode) { client = lazy { artworkHttpClient(mode) } }

    fun clearCache(account: String? = null, files: List<String>? = null) = synchronized(disk) {
        generation++
        if (files != null) {
            for (file in files) {
                val key = cacheKey(requireNotNull(account), file)
                failed.remove(key)
                Files.deleteIfExists(directory.resolve("$key.jpg"))
            }
        } else if (Files.isDirectory(directory)) Files.list(directory).use { entries ->
            failed.clear()
            entries.filter { Files.isRegularFile(it) }.forEach { Files.deleteIfExists(it) }
        }
    }

    private fun cacheKey(account: String, file: String): String =
        MessageDigest.getInstance("SHA-256").digest("v2\u0000$account\u0000$file".toByteArray()).joinToString("") { "%02x".format(it) }

    suspend fun get(account: String, file: String, allowCloud: Boolean = true, fallback: suspend () -> ByteArray? = { null }): ByteArray? {
        val key = cacheKey(account, file)
        return withContext(Dispatchers.IO) {
            Files.createDirectories(directory)
            val path = directory.resolve("$key.jpg")
            val started = synchronized(disk) {
                if (Files.isRegularFile(path) && Files.size(path) in 1..2_097_152) {
                    Files.setLastModifiedTime(path, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()))
                    return@withContext Files.readAllBytes(path)
                }
                generation
            }
            if (System.currentTimeMillis() - (failed[key] ?: 0L) < 60_000) return@withContext null
            try {
                val cloudImage = try {
                    gate.withPermit {
                        if (!allowCloud) return@withPermit null
                        withTimeoutOrNull(4_000) { drive.thumbnail(file)?.let { download(it) } }?.takeIf { bytes ->
                            Image.makeFromEncoded(bytes).use { it.width in 1..4096 && it.height in 1..4096 }
                        }
                    }
                }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) { null }
                val metadataImage = if (cloudImage == null) try { fallback()?.let(::compactImage) }
                    catch (error: CancellationException) { throw error } catch (_: Exception) { null } else null
                val bytes = cloudImage ?: metadataImage ?: if (allowCloud) frameCapture.withPermit { captureVideoFrame(drive.resolve(file)) } else null
                if (bytes == null) {
                    if (allowCloud) synchronized(disk) { if (started == generation) failed[key] = System.currentTimeMillis() }
                    return@withContext null
                }
                synchronized(disk) {
                    if (started != generation) return@withContext bytes
                    val temporary = Files.createTempFile(directory, ".cover-", ".tmp")
                    try {
                        Files.write(temporary, bytes)
                        Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    } finally { Files.deleteIfExists(temporary) }
                    val files = Files.list(directory).use { it.filter { item -> item.fileName.toString().endsWith(".jpg") }.toList() }
                    var size = files.sumOf { Files.size(it) }
                    for (old in files.sortedBy { Files.getLastModifiedTime(it) }) {
                        if (size <= 64L * 1024 * 1024) break
                        size -= Files.size(old)
                        Files.deleteIfExists(old)
                    }
                }
                bytes
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { failed[key] = System.currentTimeMillis(); null }
            catch (_: LinkageError) { failed[key] = System.currentTimeMillis(); null }
        }
    }

    private suspend fun download(url: String): ByteArray? {
        if (!url.startsWith("https://", true)) return null
        val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(12)).build()
        val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).await()
        return response.body().use { input ->
            if (response.statusCode() != 200) null
            else runInterruptible { input.readNBytes(2_097_153) }.takeIf { it.size <= 2_097_152 }
        }
    }
}

internal suspend fun captureVideoFrame(link: MediaLink): ByteArray? = withContext(Dispatchers.IO) {
    MpvMediampPlayer.prepareLibraries()
    val handle = previewMpv.getFunction("mpv_create").invokePointer(emptyArray()) ?: return@withContext null
    try {
        mapOf("config" to "no", "terminal" to "no", "msg-level" to "all=no", "vo" to "null", "ao" to "null", "audio" to "no", "pause" to "yes",
            "hwdec" to "no", "sub-auto" to "no", "sid" to "no", "ytdl" to "no", "osd-level" to "0",
            "network-timeout" to "5", "cache" to "no", "demuxer-max-bytes" to "8388608",
            "stream-lavf-o" to "reconnect=0,reconnect_streamed=0", "screenshot-sw" to "yes",
            "start" to (link.durationMillis?.let { (it / 10_000.0).coerceIn(.1, 60.0).toString() } ?: "10%"),
            "hr-seek" to "no", "vf" to "lavfi=[scale=384:216:force_original_aspect_ratio=decrease]")
            .forEach { (key, value) -> previewMpv.getFunction("mpv_set_option_string").invokeInt(arrayOf(handle, key, value)) }
        if (previewMpv.getFunction("mpv_initialize").invokeInt(arrayOf(handle)) < 0) return@withContext null
        val command = StringArray(arrayOf("loadfile", link.url, "replace"), "UTF-8")
        if (previewMpv.getFunction("mpv_command").invokeInt(arrayOf(handle, command)) < 0) return@withContext null
        withTimeoutOrNull(12_000) {
            var frame: ByteArray? = null
            while (frame == null) { delay(100); frame = rawFrame(handle) }
            frame
        }
    } finally {
        withContext(NonCancellable) { previewMpv.getFunction("mpv_terminate_destroy").invokeVoid(arrayOf(handle)) }
    }
}

// libmpv's public 64-bit mpv_node ABI. MediaMP exposes commands without their result;
// screenshot-raw avoids image encoders omitted from its bundled FFmpeg build.
private val previewMpv by lazy { NativeLibrary.getInstance(if (System.getProperty("os.name").startsWith("Windows")) "libmpv-2" else "mpv") }
private fun rawFrame(pointer: Pointer): ByteArray? {
    if (Native.POINTER_SIZE != 8) return null
    return Memory(16).use { result ->
        result.clear()
        try {
            val args = StringArray(arrayOf("screenshot-raw", "video", "bgra"), "UTF-8")
            if (previewMpv.getFunction("mpv_command_ret").invokeInt(arrayOf(pointer, args, result)) < 0 || result.getInt(8) != 8) return null
            val list = result.getPointer(0)
            val count = list.getInt(0)
            if (count !in 1..20) return null
            val values = list.getPointer(8)
            val keys = list.getPointer(16)
            val fields = (0 until count).associate { index -> keys.getPointer(index * 8L).getString(0, "UTF-8") to values.share(index * 16L) }
            fun number(name: String) = fields[name]?.takeIf { it.getInt(8) == 4 }?.getLong(0)?.toInt() ?: 0
            val width = number("w")
            val height = number("h")
            val stride = number("stride")
            if (width !in 1..384 || height !in 1..216 || stride < width * 4 || stride > 8192) return null
            val bytes = fields["data"]?.takeIf { it.getInt(8) == 9 }?.getPointer(0) ?: return null
            if (bytes.getLong(8) < stride.toLong() * height) return null
            val pixels = bytes.getPointer(0)
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until height) image.setRGB(0, y, width, 1, pixels.getIntArray(y.toLong() * stride, width), 0, width)
            ByteArrayOutputStream().use { output -> ImageIO.write(image, "jpg", output); output.toByteArray() }
        } finally { previewMpv.getFunction("mpv_free_node_contents").invokeVoid(arrayOf(result)) }
    }
}

private fun compactImage(bytes: ByteArray): ByteArray? {
    val image = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
        val readers = ImageIO.getImageReaders(input)
        if (!readers.hasNext()) return null
        val reader = readers.next()
        try {
            reader.input = input
            if (reader.getWidth(0) !in 1..4096 || reader.getHeight(0) !in 1..4096) return null
            reader.read(0)
        } finally { reader.dispose() }
    } ?: return null
    val scale = minOf(384.0 / image.width, 216.0 / image.height, 1.0)
    val compact = BufferedImage((image.width * scale).toInt().coerceAtLeast(1), (image.height * scale).toInt().coerceAtLeast(1), BufferedImage.TYPE_INT_RGB)
    compact.createGraphics().let { graphics -> try { graphics.drawImage(image, 0, 0, compact.width, compact.height, null) } finally { graphics.dispose() } }
    return ByteArrayOutputStream().use { output -> ImageIO.write(compact, "jpg", output); output.toByteArray() }
}
