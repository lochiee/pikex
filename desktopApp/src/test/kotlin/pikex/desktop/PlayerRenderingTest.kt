package pikex.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import java.awt.Rectangle
import java.awt.Robot
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import java.nio.file.Files
import java.nio.file.Path
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.jetbrains.skiko.GraphicsApi
import pikex.library.MediaLink
import kotlin.test.*

class PlayerRenderingTest {
    @get:Rule val ui = createComposeRule()

    @Test fun hardwarePlaybackRendersFramesAndSurvivesResize() = renderSample(true)
    @Test fun softwarePlaybackRendersFramesAndChangesTracks() = renderSample(false)
    @Test fun qualityReloadCanOpenPausedAtTheResumePosition() = renderSample(false, paused = true)
    @Test fun portraitPlaybackKeepsItsShapeWhenSwitchingWindows() = renderSample(false, sampleProperty = "pikex.smoke.portrait")

    @Test fun keepsTheVisibleVideoEdgesDuringWindowSwitches() {
        val sample = System.getProperty("pikex.smoke.frameEdges")
        assumeTrue(System.getProperty("os.name").startsWith("Windows") && sample != null)
        val state = WindowState(width = 960.dp, height = 630.dp)
        val controls = WindowControls(state)
        var engine: PikoPlaybackBackend? = null
        var showing by mutableStateOf(true)
        var failure: Throwable? = null
        var ready = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        ui.setContent {
            if (showing) Window(onCloseRequest = {}, state = state, undecorated = true, title = "Pikex video edge check") {
                SideEffect { controls.nativeWindow = window; controls.syncNativeWindow() }
                DisposableEffect(window) {
                    val appearance = installWindowAppearance(window, allowMaximize = { !controls.immersive },
                        captionHit = { _, _ -> false }, resizeAspect = { controls.resizeAspect })
                    onDispose { appearance.close() }
                }
                PikexTheme(Color(0xFFFF8B57)) {
                    WindowFrame(state.placement, controls.immersive) {
                        Column(Modifier.fillMaxSize()) {
                            if (!controls.immersive) Spacer(Modifier.height(titleBarHeight))
                            val session = remember { PikoPlaybackBackend(newPlayer(window, true), playWhenReady = false) }
                            SideEffect { engine = session }
                            LaunchedEffect(session.snapshot.videoAspect) { controls.updateVideoAspect(session.snapshot.videoAspect) }
                            PikexMpvVideoSurface(session.player, Modifier.fillMaxSize(), videoAspect = session.snapshot.videoAspect)
                        }
                    }
                }
            }
        }
        val robot = Robot()
        fun verifyVisiblePicture(label: String) {
            var captured: BufferedImage? = null
            try {
                ui.waitUntil(5_000) {
                    val (area, header) = ui.runOnUiThread {
                        val window = requireNotNull(controls.nativeWindow)
                        // Keep the capture surface visible while the desktop is in use.
                        if (!window.isAlwaysOnTop) window.isAlwaysOnTop = true
                        Rectangle(window.locationOnScreen, window.size) to if (controls.immersive) 0 else 60
                    }
                    val image = robot.createScreenCapture(area)
                    captured = image
                    hasAllFrameEdges(image, header)
                }
            } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
                val preview = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
                Files.createDirectories(preview)
                captured?.let { ImageIO.write(it, "png", preview.resolve("video-edges-$label.png").toFile()) }
                throw AssertionError("Missing video edges in $label", error)
            }
        }
        try {
            ui.runOnIdle {
                val window = requireNotNull(controls.nativeWindow)
                window.toFront()
                println("Video edge test renderer: ${window.renderApi}")
                scope.launch {
                    try {
                        requireNotNull(engine).open(MediaLink(Path.of(requireNotNull(sample)).toUri().toString()), 1_000)
                        ready = true
                    } catch (error: Throwable) { failure = error }
                }
            }
            ui.waitUntil(35_000) { ready || failure != null }
            assertNull(failure)
            val originalBounds = ui.runOnIdle { controls.nativeWindow?.bounds }
            val session = ui.runOnIdle { engine }
            verifyVisiblePicture("main")
            repeat(3) { cycle ->
                ui.runOnIdle { controls.toggleImmersive() }
                verifyVisiblePicture("mini-${cycle + 1}")
                ui.runOnIdle {
                    controls.exitImmersive()
                    controls.nativeWindow?.toFront()
                }
                verifyVisiblePicture("restored-${cycle + 1}")
                ui.runOnIdle {
                    assertEquals(originalBounds, controls.nativeWindow?.bounds)
                    assertSame(session, engine)
                }
            }
        } finally {
            ui.runOnIdle { showing = false }
            runBlocking { withContext(Dispatchers.Main) { engine?.release() } }
            scope.cancel()
        }
    }

    private fun hasAllFrameEdges(image: BufferedImage, header: Int): Boolean {
        val scale = minOf(image.width / 640.0, (image.height - header) / 360.0)
        val left = (image.width - 640 * scale) / 2
        val top = header + (image.height - header - 360 * scale) / 2
        return listOf(16 to 180, 624 to 180, 320 to 16, 320 to 344).all { (x, y) ->
            val rgb = image.getRGB((left + x * scale).toInt(), (top + y * scale).toInt())
            val red = rgb shr 16 and 255
            val green = rgb shr 8 and 255
            val blue = rgb and 255
            red > 155 && green > 155 && blue < 100
        }
    }

    private fun renderSample(hardware: Boolean, paused: Boolean = false, sampleProperty: String = "pikex.smoke.sample") {
        val sample = System.getProperty(sampleProperty)
        assumeTrue(System.getProperty("os.name").startsWith("Windows") && sample != null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val server = if (hardware) PlaybackSampleServer(Path.of(requireNotNull(sample))) else null
        val state = WindowState(width = 800.dp, height = 520.dp)
        val controls = WindowControls(state)
        val probe = VideoSurfaceProbe()
        var backend: PikoPlaybackBackend? = null
        var opened = false
        var problem: Throwable? = null
        var showing by mutableStateOf(true)
        var minimized by mutableStateOf(false)
        var sessions = 0
        val start = if (paused) 7_000L else 1_000L
        ui.setContent {
            if (showing) Window(onCloseRequest = {}, state = state, undecorated = true, title = "Pikex playback verification") {
                SideEffect { controls.nativeWindow = window; controls.syncNativeWindow() }
                DisposableEffect(window) {
                    val appearance = installWindowAppearance(window, allowMaximize = { !controls.immersive },
                        captionHit = { _, _ -> false }, resizeAspect = { controls.resizeAspect })
                    onDispose { appearance.close() }
                }
                PikexTheme(Color(0xFFFF8B57)) {
                    WindowFrame(state.placement, controls.immersive) {
                        Column(Modifier.fillMaxSize()) {
                            if (!controls.immersive && state.placement != androidx.compose.ui.window.WindowPlacement.Fullscreen) {
                                Spacer(Modifier.height(titleBarHeight))
                            }
                            PlaybackLayout(true, minimized, browser = {}, player = {
                                val engine = remember {
                                    sessions++
                                    PikoPlaybackBackend(newPlayer(window, hardware), playWhenReady = !paused)
                                }
                                SideEffect { backend = engine }
                                val videoAspect = engine.snapshot.videoAspect
                                LaunchedEffect(videoAspect) { controls.updateVideoAspect(videoAspect) }
                                PlayerViewport(minimized, { minimized = false }, videoAspect = videoAspect ?: VideoAspectRatio, video = {
                                    PikexMpvVideoSurface(engine.player, Modifier.fillMaxSize(), probe, videoAspect)
                                }, miniControls = {})
                            })
                        }
                    }
                }
            }
        }
        try {
            ui.runOnIdle {
                val window = requireNotNull(controls.nativeWindow)
                val startupRenderer = window.renderApi
                if (System.getProperty("skiko.renderApi") == "SOFTWARE_FAST") {
                    assertTrue(startupRenderer == GraphicsApi.SOFTWARE_FAST || startupRenderer == GraphicsApi.SOFTWARE_COMPAT)
                }
                println("UI renderer during playback: $startupRenderer")
                scope.launch {
                    try {
                        if (paused) { requireNotNull(backend).setVolume(.35f); requireNotNull(backend).setSpeed(1.5f) }
                        requireNotNull(backend).open(MediaLink(server?.url ?: Path.of(requireNotNull(sample)).toUri().toString()), start)
                        opened = true
                    }
                    catch (error: Throwable) { problem = error }
                }
            }
            ui.waitUntil(35_000) { opened || problem != null }
            assertNull(problem, "Playback failed: ${problem?.javaClass?.simpleName}, HTTP ranges=${server?.ranges?.get()}")
            if (paused) {
                val pausedEngine = requireNotNull(backend)
                assertFalse(pausedEngine.player.state.value.playWhenReady)
                assertTrue(pausedEngine.player.currentPositionMillis.value in (start - 100)..(start + 200))
                assertEquals(1.5, pausedEngine.property("speed")?.toDouble())
                assertEquals(35.0, pausedEngine.property("volume")?.toDouble())
                ui.runOnIdle { pausedEngine.player.play() }
            }
            ui.waitUntil(12_000) { probe.distinctStates >= 2 && probe.nonBlackObserved }
            val engine = requireNotNull(backend)
            ui.runOnIdle { engine.capture() }
            val expectedAspect = requireNotNull(engine.property("dwidth")).toFloat() /
                requireNotNull(engine.property("dheight")).toFloat()
            assertEquals(expectedAspect, requireNotNull(engine.snapshot.videoAspect), .01f)
            val beforeMiniFrames = probe.drawnFrames
            val beforeMiniPosition = engine.player.currentPositionMillis.value
            ui.runOnIdle { minimized = true }
            ui.waitUntil(8_000) { probe.drawnFrames > beforeMiniFrames + 2 && engine.player.currentPositionMillis.value > beforeMiniPosition }
            assertSame(engine, backend)
            assertEquals(1, sessions)
            assertTrue(engine.player.state.value.playWhenReady)
            ui.runOnIdle { minimized = false }
            val beforeExpandFrames = probe.drawnFrames
            ui.waitUntil(8_000) { probe.drawnFrames > beforeExpandFrames + 2 }
            assertSame(engine, backend)
            assertEquals(1, sessions)
            assertEquals("libmpv", engine.property("current-vo"))
            assertEquals(if (hardware) "auto,auto-copy" else "no", engine.property("hwdec"))
            if (!hardware) assertEquals("no", engine.property("hwdec-current"))
            println("Verified decoder=${engine.property("hwdec-current")}, surface=${probe.activeMode}, nonBlack=${probe.nonBlackObserved}")
            val framesBeforeResize = probe.drawnFrames
            ui.runOnIdle { state.size = DpSize(720.dp, 460.dp) }
            ui.waitUntil(8_000) {
                val window = requireNotNull(controls.nativeWindow)
                window.width == 720 && window.height == 460 && probe.drawnFrames > framesBeforeResize + 2
            }
            val boundsBeforeImmersive = ui.runOnIdle { requireNotNull(controls.nativeWindow).bounds }
            val positionBeforeImmersive = state.position
            val nativeBufferBeforeImmersive = probe.latestFrameSize
            assertNotEquals(IntSize.Zero, nativeBufferBeforeImmersive)
            ui.runOnIdle { controls.toggleImmersive() }
            assertTrue(requireNotNull(controls.nativeWindow).isAlwaysOnTop)
            val nativeHandle = com.sun.jna.Native.getWindowPointer(requireNotNull(controls.nativeWindow))
            val user32 = com.sun.jna.NativeLibrary.getInstance("user32")
            assertTrue(user32.getFunction("GetWindowLongW").invokeInt(arrayOf(nativeHandle, -20)) and 8 != 0, "Immersive player must be natively topmost")
            val framesBeforeImmersive = probe.distinctStates
            ui.waitUntil(8_000) { probe.distinctStates > framesBeforeImmersive + 2 && probe.latestNonBlack }
            assertEquals(nativeBufferBeforeImmersive, probe.latestFrameSize)
            assertEquals(expectedAspect, state.size.width.value / state.size.height.value, .01f)
            val actualMiniBounds = ui.runOnIdle { requireNotNull(controls.nativeWindow).bounds }
            assertEquals(expectedAspect, actualMiniBounds.width.toFloat() / actualMiniBounds.height, .01f)
            val miniSize = DpSize((270f * expectedAspect).dp, 270.dp)
            val miniPosition = androidx.compose.ui.window.WindowPosition.Absolute(36.dp, 72.dp)
            ui.runOnIdle { state.size = miniSize; state.position = miniPosition }
            ui.waitForIdle()
            val framesBeforeRestore = probe.distinctStates
            ui.runOnIdle { controls.exitImmersive() }
            ui.waitUntil(8_000) { probe.distinctStates > framesBeforeRestore + 2 && probe.latestNonBlack }
            assertEquals(nativeBufferBeforeImmersive, probe.latestFrameSize)
            assertFalse(requireNotNull(controls.nativeWindow).isAlwaysOnTop)
            assertEquals(0, user32.getFunction("GetWindowLongW").invokeInt(arrayOf(nativeHandle, -20)) and 8)
            assertEquals(DpSize(720.dp, 460.dp), state.size)
            assertEquals(positionBeforeImmersive, state.position)
            assertEquals(boundsBeforeImmersive, ui.runOnIdle { requireNotNull(controls.nativeWindow).bounds })
            ui.runOnIdle { engine.player.pause() }
            val pausedFrameSize = probe.latestFrameSize
            val framesBeforePausedSwitch = probe.drawnFrames
            ui.runOnIdle {
                controls.toggleImmersive()
                assertEquals(miniPosition, state.position)
                assertEquals(miniSize.width.value, state.size.width.value, 1f)
                assertEquals(miniSize.height.value, state.size.height.value, 1f)
            }
            ui.waitUntil(8_000) { probe.drawnFrames > framesBeforePausedSwitch }
            assertEquals(pausedFrameSize, probe.latestFrameSize)
            ui.runOnIdle { controls.exitImmersive(); engine.player.play() }
            ui.runOnIdle { controls.toggleFullscreen() }
            val framesBeforeFullscreen = probe.drawnFrames
            ui.waitUntil(8_000) { probe.drawnFrames > framesBeforeFullscreen + 2 }
            ui.runOnIdle { controls.exitFullscreen(); engine.player.pause(); engine.setSpeed(1.5f) }
            assertEquals(1.5, engine.property("speed")?.toDouble())
            ui.runOnIdle { engine.setSpeed(1f); engine.seek(3_000) }
            ui.waitUntil(8_000) { engine.player.currentPositionMillis.value in 2_900..3_200 }
            ui.runOnIdle { engine.capture() }
            assertEquals(2, engine.snapshot.audio.size)
            assertEquals(1, engine.snapshot.subtitles.size)
            ui.runOnIdle { engine.selectAudio(engine.snapshot.audio.last().id); engine.selectSubtitle(engine.snapshot.subtitles.single().id) }
            ui.waitUntil { engine.property("aid") == engine.snapshot.audio.last().id }
            ui.runOnIdle { engine.selectSubtitle(null); engine.setVolume(.35f) }
            assertEquals("no", engine.property("sid"))
            assertEquals(35.0, engine.property("volume")?.toDouble())
            val subtitle = Files.createTempFile("pikex-external-subtitle", ".srt")
            Files.writeString(subtitle, "1\n00:00:00,000 --> 00:00:11,000\nExternal subtitle fixture\n")
            ui.runOnIdle { engine.addSubtitle(subtitle.toString()) }
            ui.waitUntil { engine.capture(); engine.snapshot.subtitles.size == 2 }
            if (server != null) assertTrue(server.ranges.get() > 0, "mpv must use HTTP Range")
            if (!hardware && !paused) {
                var ended = false
                ui.runOnIdle {
                    engine.capture()
                    assertTrue(engine.durationMs > 1_500)
                    engine.seek(engine.durationMs - 1_500)
                    engine.player.play()
                    scope.launch { engine.awaitNaturalEnd(); ended = true }
                }
                ui.waitUntil(8_000) {
                    engine.capture()
                    ended
                }
                assertEquals(engine.durationMs, engine.positionMs)
            }
            ui.runOnIdle { showing = false }
            runBlocking { withContext(Dispatchers.Main) { engine.release() } }
            assertTrue(Files.isRegularFile(Path.of(requireNotNull(sample))))
        } finally {
            ui.runOnIdle { showing = false }
            runBlocking { withContext(Dispatchers.Main) { backend?.release() } }
            scope.cancel()
            server?.close()
        }
    }
}

private class PlaybackSampleServer(sample: Path) : AutoCloseable {
    private val bytes = Files.readAllBytes(sample)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val executor = Executors.newCachedThreadPool { runnable -> Thread(runnable, "fixture-http").apply { isDaemon = true } }
    val ranges = AtomicInteger()
    val url: String get() = "http://127.0.0.1:${server.address.port}/sample.mkv"
    init {
        server.executor = executor
        server.createContext("/sample.mkv") { exchange ->
            exchange.use {
                val range = it.requestHeaders.getFirst("Range")?.let { value -> Regex("""bytes=(\d+)-(\d*)""").matchEntire(value) }
                if (range != null) ranges.incrementAndGet()
                val start = range?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val end = (range?.groupValues?.get(2)?.toIntOrNull() ?: bytes.lastIndex).coerceAtMost(bytes.lastIndex)
                it.responseHeaders.set("Accept-Ranges", "bytes")
                it.responseHeaders.set("Content-Type", "video/x-matroska")
                if (start > end) {
                    it.responseHeaders.set("Content-Range", "bytes */${bytes.size}")
                    it.sendResponseHeaders(416, -1)
                } else {
                    if (range != null) it.responseHeaders.set("Content-Range", "bytes $start-$end/${bytes.size}")
                    it.sendResponseHeaders(if (range == null) 200 else 206, (end - start + 1).toLong())
                    it.responseBody.write(bytes, start, end - start + 1)
                }
            }
        }
        server.start()
    }
    override fun close() { server.stop(0); executor.shutdownNow() }
}
