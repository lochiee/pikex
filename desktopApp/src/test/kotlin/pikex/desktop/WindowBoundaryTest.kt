package pikex.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Robot
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue
import org.junit.Rule
import kotlin.test.*

class WindowBoundaryTest {
    @get:Rule val ui = createComposeRule()

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun immersiveMouseResizePinsOppositeEdges() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val state = androidx.compose.ui.window.WindowState(width = 720.dp, height = 420.dp)
        val controls = WindowControls(state)
        ui.setContent {
            Window(onCloseRequest = {}, state = state, decoration = controls.decoration(), title = "Pikex resize check") {
                SideEffect { controls.nativeWindow = window; controls.syncNativeWindow() }
                DisposableEffect(window) {
                    val appearance = installWindowAppearance(window, allowMaximize = { !controls.immersive },
                        captionHit = { _, _ -> false }, resizeAspect = { controls.resizeAspect })
                    onDispose { appearance.close() }
                }
                PikexTheme(Color(0xFFFF8B57)) {
                    WindowFrame(state.placement, controls.immersive) {
                        PikoPlayerOverlay("test", PlayerSnapshot(), null, false, {}, {}, immersive = controls.immersive, window = window)
                        if (controls.immersive) ImmersiveResizeHandles(window, controls)
                    }
                }
            }
        }
        val frame = ui.runOnIdle {
            controls.updateVideoAspect(16f / 9f)
            controls.toggleImmersive()
            requireNotNull(controls.nativeWindow).apply { toFront() }
        }
        val directions = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1, -1 to -1, 1 to -1, -1 to 1, 1 to 1)
        for ((dx, dy) in directions) {
            ui.runOnIdle { frame.setBounds(160, 140, 640, 360) }
            val initial = ui.runOnIdle { frame.bounds }
            val x = initial.x + initial.width / 2 + dx * (initial.width / 2 - 3)
            val y = initial.y + initial.height / 2 + dy * (initial.height / 2 - 3)
            val component = ui.runOnUiThread {
                javax.swing.SwingUtilities.getDeepestComponentAt(frame, x - initial.x, y - initial.y)
            }
            fun send(id: Int, px: Int, py: Int) = ui.runOnUiThread {
                val origin = component.locationOnScreen
                val flags = if (id == MouseEvent.MOUSE_RELEASED) 0 else MouseEvent.BUTTON1_DOWN_MASK
                val button = if (id == MouseEvent.MOUSE_DRAGGED) MouseEvent.NOBUTTON else MouseEvent.BUTTON1
                component.dispatchEvent(MouseEvent(component, id, System.currentTimeMillis(), flags,
                    px - origin.x, py - origin.y, px, py, 1, false, button))
            }
            send(MouseEvent.MOUSE_PRESSED, x, y)
            try {
                for (step in listOf(1, 3, 5, 2, -2)) {
                    send(MouseEvent.MOUSE_DRAGGED, x + dx * step * 16, y + dy * step * 9)
                    val result = ui.runOnIdle { frame.bounds }
                    val expected = Rectangle(initial.x + minOf(dx, 0) * step * 16, initial.y + minOf(dy, 0) * step * 9,
                        initial.width + step * 16, initial.height + step * 9)
                    assertEquals(expected, result, "Drag ($dx, $dy) step $step")
                }
            } finally {
                send(MouseEvent.MOUSE_RELEASED, x - dx * 32, y - dy * 18)
            }
        }
    }

    @Test fun floatingWindowShowsSubtleBorderAndNativeShadowOnEverySide() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        lateinit var backdrop: ComposeWindow
        lateinit var foreground: ComposeWindow
        val resizeAspect = java.util.concurrent.atomic.AtomicReference<Float?>()
        ui.setContent {
            Window(onCloseRequest = {}, undecorated = true, alwaysOnTop = true, title = "Pikex test backdrop") {
                SideEffect { backdrop = window }
                Box(Modifier.fillMaxSize().background(Color(0xFF808080)))
            }
            Window(onCloseRequest = {}, undecorated = true, alwaysOnTop = true, title = "Pikex boundary verification") {
                SideEffect { foreground = window }
                DisposableEffect(window) {
                    val appearance = installWindowAppearance(window, captionHit = { x, y -> x in 30f..160f && y in 10f..48f },
                        resizeAspect = resizeAspect::get)
                    onDispose { appearance.close() }
                }
                PikexTheme(Color(0xFFFF8B57)) { WindowFrame(WindowPlacement.Floating) { Box(Modifier.fillMaxSize()) } }
            }
        }
        val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration.bounds
        val stage = Rectangle(screen.x + 40, screen.y + 40, minOf(800, screen.width - 80), minOf(580, screen.height - 80))
        ui.runOnUiThread {
            backdrop.bounds = stage
            foreground.bounds = Rectangle(stage.x + 90, stage.y + 90, stage.width - 180, stage.height - 180)
            foreground.toFront()
        }
        val bounds = ui.runOnUiThread { foreground.bounds }
        ui.runOnUiThread {
            val handle = com.sun.jna.Native.getComponentPointer(foreground)
            val user32 = com.sun.jna.NativeLibrary.getInstance("user32")
            val style = user32.getFunction("GetWindowLongW").invokeInt(arrayOf(handle, -16))
            assertTrue(style and 0x00050000 == 0x00050000)
            assertEquals(0x00C00000, style and 0x00C00000)
            assertEquals(0, style and Int.MIN_VALUE)
            val move = com.sun.jna.Native.load("user32", WindowMoveApi::class.java)
            val rect = WindowRect()
            assertTrue(move.GetWindowRect(handle, rect))
            com.sun.jna.Memory(16).use { proposed ->
                val edges = intArrayOf(rect.left - 37, rect.top - 11, rect.right, rect.bottom)
                proposed.write(0, edges, 0, edges.size)
                user32.getFunction("SendMessageW").invokeLong(arrayOf(handle, 0x0214, 4L, proposed))
                assertContentEquals(edges, proposed.getIntArray(0, 4))
                val send = user32.getFunction("SendMessageW")
                val actual = WindowRect()
                val x = rect.left
                val y = rect.top
                val start = Rectangle(x, y, 600, 300)
                for ((edge, expected) in mapOf(
                    1L to Rectangle(x - 64, y, 664, 332),
                    2L to Rectangle(x, y, 664, 332),
                    3L to Rectangle(x, y - 40, 680, 340),
                    6L to Rectangle(x, y, 680, 340),
                    4L to Rectangle(x - 80, y - 40, 680, 340),
                    5L to Rectangle(x, y - 40, 680, 340),
                    7L to Rectangle(x - 80, y, 680, 340),
                    8L to Rectangle(x, y, 680, 340),
                )) {
                    resizeAspect.set(2f)
                    assertTrue(move.SetWindowPos(handle, null, start.x, start.y, start.width, start.height, 0x0014))
                    send.invokeLong(arrayOf(handle, 0x0231, 0L, null))
                    val left = if (edge == 1L || edge == 4L || edge == 7L) x - 64 else x
                    val top = if (edge in 3L..5L) y - 40 else y
                    val right = if (left == x) x + 664 else x + 600
                    val bottom = if (top == y) y + 340 else y + 300
                    proposed.write(0, intArrayOf(left, top, right, bottom), 0, 4)
                    send.invokeLong(arrayOf(handle, 0x0214, edge, proposed))
                    assertContentEquals(
                        intArrayOf(expected.x, expected.y, expected.x + expected.width, expected.y + expected.height),
                        proposed.getIntArray(0, 4), "Sizing edge $edge",
                    )
                    assertTrue(move.SetWindowPos(handle, null, left + 9, top + 7, right - left - 28, bottom - top - 38, 0x0014))
                    assertTrue(move.SetWindowPos(handle, null, left + 3, top + 2, 0, 0, 0x0015))
                    assertTrue(move.GetWindowRect(handle, actual))
                    assertEquals(expected, Rectangle(actual.left, actual.top, actual.right - actual.left,
                        actual.bottom - actual.top), "Committed sizing edge $edge")
                    send.invokeLong(arrayOf(handle, 0x0232, 0L, null))
                }
                val left = rect.left + 71
                val top = rect.top + 33
                assertTrue(move.SetWindowPos(handle, null, left, top, 620, 420, 0x0014))
                assertTrue(move.GetWindowRect(handle, actual))
                assertEquals(left, actual.left)
                assertEquals(top, actual.top)
                assertEquals(840, actual.right - actual.left)
                assertEquals(420, actual.bottom - actual.top)
                resizeAspect.set(null)
                assertTrue(move.SetWindowPos(handle, null, rect.left, rect.top, rect.right - rect.left, rect.bottom - rect.top, 0x0014))
            }
            val centerX = (rect.left + rect.right) / 2
            val centerY = (rect.top + rect.bottom) / 2
            for ((point, expected) in listOf(
                java.awt.Point(rect.left + 1, centerY) to 10,
                java.awt.Point(rect.right - 2, centerY) to 11,
                java.awt.Point(centerX, rect.top + 1) to 12,
                java.awt.Point(centerX, rect.bottom - 2) to 15,
                java.awt.Point(rect.left + 80, rect.top + 24) to 2,
                java.awt.Point(centerX, centerY) to 1,
            )) {
                val packed = ((point.y and 0xffff).toLong() shl 16) or (point.x and 0xffff).toLong()
                assertEquals(expected.toLong(), user32.getFunction("SendMessageW").invokeLong(arrayOf(handle, 0x0084, 0L, packed)))
            }
        }
        val inset = 24
        val area = Rectangle(bounds.x - inset, bounds.y - inset, bounds.width + inset * 2, bounds.height + inset * 2)
        assertTrue(stage.contains(area))
        val robot = Robot()
        var capture: BufferedImage? = null
        var shadows = emptyList<Int>()
        var borderStrips = emptyList<List<Int>>()
        fun red(image: BufferedImage, x: Int, y: Int) = image.getRGB(x, y) shr 16 and 255
        val preview = Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        Files.createDirectories(preview)
        try { ui.waitUntil(5_000) {
            val image = robot.createScreenCapture(area)
            capture = image
            val midX = image.width / 2
            val midY = image.height / 2
            shadows = listOf(
                (1..12).maxOf { 128 - red(image, inset - it, midY) },
                (1..12).maxOf { 128 - red(image, image.width - inset - 1 + it, midY) },
                (1..12).maxOf { 128 - red(image, midX, inset - it) },
                (1..12).maxOf { 128 - red(image, midX, image.height - inset - 1 + it) },
            )
            borderStrips = listOf(
                (0..4).map { red(image, inset + it, midY) },
                (0..4).map { red(image, image.width - inset - 1 - it, midY) },
                (0..4).map { red(image, midX, inset + it) },
                (0..4).map { red(image, midX, image.height - inset - 1 - it) },
            )
            shadows.all { it > 0 } && borderStrips.all { strip -> strip.any { it in 35..70 } }
        } } finally {
            capture?.let { ImageIO.write(it, "png", preview.resolve("window-boundary.png").toFile()) }
            println("Shadow contrast left/right/top/bottom: $shadows; borders=$borderStrips; capture=$area; foreground=${foreground.bounds}")
        }
    }
}
