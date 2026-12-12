package pikex.desktop

import com.sun.jna.Native
import com.sun.jna.CallbackReference
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Color
import java.awt.Frame
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsDevice
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Window
import java.awt.geom.Area
import java.awt.geom.RoundRectangle2D
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.window.WindowPlacement
import javax.swing.JComponent
import javax.swing.JWindow
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

private interface FrameApi : WindowMoveApi {
    fun GetWindowLongW(window: Pointer, index: Int): Int
    fun SetWindowLongW(window: Pointer, index: Int, value: Int): Int
    fun GetWindowLongPtrW(window: Pointer, index: Int): Pointer?
    fun SetWindowLongPtrW(window: Pointer, index: Int, value: Pointer): Pointer?
    fun CallWindowProcW(previous: Pointer, window: Pointer, message: Int, wParam: Pointer?, lParam: Pointer?): Pointer?
    fun IsZoomed(window: Pointer): Boolean
    fun MonitorFromRect(rect: Pointer, flags: Int): Pointer?
    fun GetMonitorInfoW(monitor: Pointer, info: MonitorInfo): Boolean
    fun ClientToScreen(window: Pointer, point: CursorPoint): Boolean
    fun DefWindowProcW(window: Pointer, message: Int, wParam: Pointer?, lParam: Pointer?): Pointer?
    fun PostMessageW(window: Pointer, message: Int, wParam: Pointer?, lParam: Pointer?): Boolean
    fun ReleaseCapture(): Boolean
    fun GetAsyncKeyState(key: Int): Short
}

private fun interface FrameProcedure : StdCallLibrary.StdCallCallback {
    fun invoke(window: Pointer, message: Int, wParam: Pointer?, lParam: Pointer?): Pointer?
}

internal interface Dwm : StdCallLibrary {
    fun DwmSetWindowAttribute(window: Pointer, attribute: Int, value: IntByReference, size: Int): Int
    fun DwmGetWindowAttribute(window: Pointer, attribute: Int, value: IntByReference, size: Int): Int
    fun DwmExtendFrameIntoClientArea(window: Pointer, margins: Margins): Int
}

internal interface WindowMoveApi : StdCallLibrary {
    fun GetCursorPos(point: CursorPoint): Boolean
    fun GetWindowRect(window: Pointer, rect: WindowRect): Boolean
    fun GetDpiForWindow(window: Pointer): Int
    fun SetWindowPos(window: Pointer, after: Pointer?, x: Int, y: Int, width: Int, height: Int, flags: Int): Boolean
    fun SetThreadDpiAwarenessContext(context: Pointer): Pointer?
}

@Structure.FieldOrder("x", "y")
internal class CursorPoint : Structure() {
    @JvmField var x = 0
    @JvmField var y = 0
}

@Structure.FieldOrder("left", "top", "right", "bottom")
internal class WindowRect : Structure() {
    @JvmField var left = 0
    @JvmField var top = 0
    @JvmField var right = 0
    @JvmField var bottom = 0
}

@Structure.FieldOrder("cbSize", "monitor", "work", "flags")
internal class MonitorInfo : Structure() {
    @JvmField var cbSize = 0
    @JvmField var monitor = WindowRect()
    @JvmField var work = WindowRect()
    @JvmField var flags = 0

    init { cbSize = size() }
}

@Structure.FieldOrder("hwnd", "insertAfter", "x", "y", "cx", "cy", "flags")
internal class PendingWindowPosition(pointer: Pointer) : Structure(pointer) {
    @JvmField var hwnd: Pointer? = null
    @JvmField var insertAfter: Pointer? = null
    @JvmField var x = 0
    @JvmField var y = 0
    @JvmField var cx = 0
    @JvmField var cy = 0
    @JvmField var flags = 0
    init { read() }
}

internal fun dragPosition(cursor: java.awt.Point, offset: java.awt.Point, startDpi: Int, currentDpi: Int): java.awt.Point {
    val ratio = currentDpi.toDouble() / startDpi
    return java.awt.Point(cursor.x - kotlin.math.round(offset.x * ratio).toInt(), cursor.y - kotlin.math.round(offset.y * ratio).toInt())
}

internal class PhysicalWindowDrag(window: Window) {
    private val api = Native.load("user32", WindowMoveApi::class.java)
    private val handle = Native.getComponentPointer(window)
    private val offset = java.awt.Point()
    private var startDpi = 96

    init {
        inPhysicalCoordinates {
            val cursor = CursorPoint()
            val bounds = WindowRect()
            check(api.GetCursorPos(cursor) && api.GetWindowRect(handle, bounds))
            offset.setLocation(cursor.x - bounds.left, cursor.y - bounds.top)
            startDpi = api.GetDpiForWindow(handle).coerceAtLeast(96)
        }
    }

    fun move() = inPhysicalCoordinates {
        val cursor = CursorPoint()
        if (api.GetCursorPos(cursor)) {
            val point = dragPosition(java.awt.Point(cursor.x, cursor.y), offset, startDpi, api.GetDpiForWindow(handle).coerceAtLeast(96))
            api.SetWindowPos(handle, null, point.x, point.y, 0, 0, 0x0015) // Keep size, z-order and activation.
        }
    }

    private fun inPhysicalCoordinates(block: () -> Unit) {
        val previous = api.SetThreadDpiAwarenessContext(Pointer.createConstant(-4))
        try { block() } finally { if (previous != null) api.SetThreadDpiAwarenessContext(previous) }
    }
}

@Structure.FieldOrder("left", "right", "top", "bottom")
internal class Margins : Structure() {
    @JvmField var left = 1
    @JvmField var right = 1
    @JvmField var top = 1
    @JvmField var bottom = 1
}

private class FloatingWindowShadow(private val owner: Window, private val api: FrameApi,
    private val fullscreen: () -> Boolean) : AutoCloseable {
    private val spread = 20
    private var shadow: JWindow? = null
    fun sync(reorder: Boolean = false) {
        val window = owner as? ComposeWindow ?: return
        val active = window.isShowing && !fullscreen() && window.placement == WindowPlacement.Floating &&
            window.extendedState and Frame.ICONIFIED == 0
        if (!active) {
            shadow?.isVisible = false
            return
        }
        if (!owner.graphicsConfiguration.device.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT)) return
        val peer = shadow ?: JWindow().apply {
            focusableWindowState = false
            setAutoRequestFocus(false)
            background = Color(0, 0, 0, 0)
            contentPane = object : JComponent() {
                override fun paintComponent(graphics: Graphics) {
                    val g = graphics.create() as Graphics2D
                    try {
                        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        val ring = Area(Rectangle(0, 0, width, height))
                        ring.subtract(Area(RoundRectangle2D.Float(spread.toFloat(), spread.toFloat(),
                            (width - 2 * spread).toFloat(), (height - 2 * spread).toFloat(), 10f, 10f)))
                        g.clip(ring)
                        for (inset in 0 until spread) {
                            g.color = Color(0, 0, 0, 1 + inset / 10)
                            val arc = 10 + (spread - inset) * 2
                            g.fillRoundRect(inset, inset, width - 2 * inset, height - 2 * inset, arc, arc)
                        }
                    } finally { g.dispose() }
                }
            }
            shadow = this
        }
        val bounds = Rectangle(window.bounds).apply { grow(spread, spread) }
        if (peer.bounds != bounds) peer.bounds = bounds
        val topmostChanged = peer.isAlwaysOnTop != window.isAlwaysOnTop
        if (topmostChanged) peer.isAlwaysOnTop = window.isAlwaysOnTop
        if (!peer.isDisplayable) peer.addNotify()
        val handle = Native.getComponentPointer(peer)
        val style = api.GetWindowLongW(handle, -20)
        // Click through to the desktop or underlying windows and stay out of the task switcher.
        val passive = 0x080000A0 // WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW | WS_EX_TRANSPARENT
        if (style and passive != passive) api.SetWindowLongW(handle, -20, style or passive)
        val showing = !peer.isVisible
        if (showing) peer.isVisible = true
        if (showing || reorder || topmostChanged) {
            api.SetWindowPos(handle, Native.getComponentPointer(window), 0, 0, 0, 0, 0x0213)
        }
    }

    override fun close() { shadow?.dispose() }
}

private const val REQUEST_CAPTION_MOVE = 0x8001

internal fun requestWindowsCaptionMove(window: Window): Boolean {
    if (!System.getProperty("os.name").startsWith("Windows") || !window.isDisplayable) return false
    val api = Native.load("user32", FrameApi::class.java)
    return api.PostMessageW(Native.getComponentPointer(window), REQUEST_CAPTION_MOVE, null, null)
}

internal fun proportionalDragBounds(proposed: Rectangle, anchor: Rectangle, edge: Int, aspect: Float, minimumHeight: Int = 1): Rectangle {
    val fromLeft = edge == 1 || edge == 4 || edge == 7
    val fromTop = edge in 3..5
    val x = if (fromLeft) anchor.x + anchor.width else anchor.x
    val y = if (fromTop) anchor.y + anchor.height else anchor.y
    val draggedWidth = (if (fromLeft) x - proposed.x else proposed.x + proposed.width - x).coerceAtLeast(1)
    val draggedHeight = (if (fromTop) y - proposed.y else proposed.y + proposed.height - y).coerceAtLeast(1)
    val vertical = edge == 3 || edge == 6 || edge >= 4 &&
        abs(draggedHeight - anchor.height) * aspect > abs(draggedWidth - anchor.width)
    val height = if (vertical) draggedHeight.coerceAtLeast(minimumHeight)
        else (draggedWidth / aspect).roundToInt().coerceAtLeast(minimumHeight)
    val minimumWidth = (minimumHeight * aspect).roundToInt().coerceAtLeast(1)
    val width = if (vertical) (height * aspect).roundToInt().coerceAtLeast(1) else draggedWidth.coerceAtLeast(minimumWidth)
    return Rectangle(if (fromLeft) x - width else x, if (fromTop) y - height else y, width, height)
}

internal fun installWindowAppearance(window: Window, allowMaximize: () -> Boolean = { true },
    captionHit: ((Float, Float) -> Boolean)? = null,
    resizeAspect: () -> Float? = { null },
    borderlessFullscreen: () -> Boolean = { false },
    mediaCommand: (Int) -> Boolean = { false },
): AutoCloseable {
    if (!System.getProperty("os.name").startsWith("Windows")) return AutoCloseable {}
    window.background = Color(18, 18, 18)
    val dwm = Native.load("dwmapi", Dwm::class.java)
    val api = Native.load("user32", FrameApi::class.java)
    val previousProcedure = AtomicReference<Pointer?>()
    var originalStyle: Int? = null
    val fullscreen = AtomicBoolean(false)
    val windowStyle = if (captionHit == null) 0x00040000 else 0x00CF0000
    var chromePlacement: WindowPlacement? = null
    var resizeAnchor: Rectangle? = null
    var resizeTarget: Rectangle? = null
    var dragStart: CursorPoint? = null
    var dragEdge = 0
    var minimumTrackHeight = 1
    val procedure = FrameProcedure { handle, message, wParam, lParam ->
        if (message == 0x0231 || message == 0x0232) { // WM_ENTERSIZEMOVE / WM_EXITSIZEMOVE
            resizeAnchor = null
            resizeTarget = null
        }
        val aspect = resizeAspect()
        when {
            message == 0x0319 && mediaCommand((Pointer.nativeValue(lParam).toInt() ushr 16) and 0x0FFF) ->
                Pointer.createConstant(1) // WM_APPCOMMAND
            message == 0x0014 -> Pointer.createConstant(1) // Compose paints the entire client area.
            message == REQUEST_CAPTION_MOVE -> {
                val cursor = CursorPoint()
                if (captionHit != null && !fullscreen.get() && !borderlessFullscreen() && api.GetAsyncKeyState(1) < 0 &&
                    api.GetCursorPos(cursor)) {
                    api.ReleaseCapture()
                    val packed = ((cursor.y and 0xffff).toLong() shl 16) or (cursor.x and 0xffff).toLong()
                    api.DefWindowProcW(handle, 0x00A1, Pointer.createConstant(2), Pointer.createConstant(packed))
                } else null
            }
            message == 0x00A1 && Pointer.nativeValue(wParam) == 2L && captionHit != null ->
                api.DefWindowProcW(handle, message, wParam, lParam) // WM_NCLBUTTONDOWN on HTCAPTION
            message == 0x00A1 && aspect != null && Pointer.nativeValue(wParam) in 10L..17L -> {
                // HTLEFT..HTBOTTOMRIGHT map in order to WMSZ_LEFT..WMSZ_BOTTOMRIGHT.
                dragEdge = Pointer.nativeValue(wParam).toInt() - 9
                dragStart = CursorPoint().takeIf { api.GetCursorPos(it) }
                try {
                    api.DefWindowProcW(handle, 0x0112, Pointer.createConstant((0xF000 or dragEdge).toLong()), lParam)
                } finally {
                    dragStart = null
                    dragEdge = 0
                    resizeAnchor = null
                    resizeTarget = null
                }
            }
            message == 0x0112 && (Pointer.nativeValue(wParam).toInt() and 0xFFF0) == 0xF010 && captionHit != null ->
                api.DefWindowProcW(handle, message, wParam, lParam) // SC_MOVE
            message == 0x0112 && (Pointer.nativeValue(wParam).toInt() and 0xFFF0) == 0xF000 && aspect != null ->
                api.DefWindowProcW(handle, message, wParam, lParam) // SC_SIZE
            message == 0x0024 && aspect != null && lParam != null -> { // WM_GETMINMAXINFO
                val result = api.CallWindowProcW(requireNotNull(previousProcedure.get()), handle, message, wParam, lParam)
                minimumTrackHeight = maxOf(1, lParam.getInt(28), ceil(lParam.getInt(24) / aspect).toInt())
                lParam.setInt(24, (minimumTrackHeight * aspect).roundToInt().coerceAtLeast(1))
                lParam.setInt(28, minimumTrackHeight)
                result
            }
            message == 0x0214 && aspect != null && aspect.isFinite() && aspect > 0 && lParam != null -> {
                val edge = if (dragEdge != 0) dragEdge else Pointer.nativeValue(wParam).toInt()
                if (resizeAnchor == null) {
                    val current = WindowRect()
                    if (api.GetWindowRect(handle, current)) {
                        resizeAnchor = Rectangle(current.left, current.top, current.right - current.left, current.bottom - current.top)
                    }
                }
                val proposed = lParam.getIntArray(0, 4)
                val bounds = Rectangle(proposed[0], proposed[1], proposed[2] - proposed[0], proposed[3] - proposed[1])
                val anchor = resizeAnchor ?: bounds
                val start = dragStart
                val cursor = CursorPoint()
                // Windows feeds the adjusted size back into the next proposal. Use total pointer travel instead.
                if (start != null && api.GetCursorPos(cursor)) {
                    bounds.setBounds(anchor)
                    val dx = cursor.x - start.x
                    val dy = cursor.y - start.y
                    if (edge == 1 || edge == 4 || edge == 7) bounds.x += dx else bounds.width += dx
                    if (edge in 3..5) bounds.y += dy else bounds.height += dy
                }
                val resized = proportionalDragBounds(bounds, anchor, edge, aspect, minimumTrackHeight)
                resizeTarget = resized
                val adjusted = intArrayOf(resized.x, resized.y, resized.x + resized.width, resized.y + resized.height)
                lParam.write(0, adjusted, 0, adjusted.size)
                Pointer.createConstant(1)
            }
            message == 0x0046 && aspect != null && aspect.isFinite() && aspect > 0 && lParam != null -> {
                val result = api.CallWindowProcW(requireNotNull(previousProcedure.get()), handle, message, wParam, lParam)
                val pending = PendingWindowPosition(lParam)
                if (resizeTarget != null && pending.flags and 3 != 3 ||
                    pending.flags and 1 == 0 && pending.cx > 0 && pending.cy > 0) {
                    val target = resizeTarget
                    val offAspect = abs(pending.cy - pending.cx / aspect) > 1f && abs(pending.cx - pending.cy * aspect) > 1f
                    if (target != null) {
                        // Apply the same rectangle accepted in WM_SIZING, including its fixed corner.
                        pending.x = target.x
                        pending.y = target.y
                        pending.cx = target.width
                        pending.cy = target.height
                        pending.flags = pending.flags and 3.inv()
                        pending.write()
                    } else if (offAspect) {
                        val current = WindowRect()
                        if (api.GetWindowRect(handle, current)) {
                            // A programmatic move must not contribute its offset to the resize delta.
                            val previousSize = Rectangle(0, 0, current.right - current.left, current.bottom - current.top)
                            val proposedSize = Rectangle(0, 0, pending.cx, pending.cy)
                            val corrected = proportionalDragBounds(proposedSize, previousSize, 8, aspect)
                            pending.cx = corrected.width
                            pending.cy = corrected.height
                            pending.write()
                        }
                    }
                }
                result
            }
            message == 0x0083 -> { // WM_NCCALCSIZE
                if (captionHit != null && !fullscreen.get() && !borderlessFullscreen() && api.IsZoomed(handle) && lParam != null) {
                    // The native resize frame can extend outside the work area when maximized.
                    val monitor = api.MonitorFromRect(lParam, 2)
                    val info = MonitorInfo()
                    if (monitor != null && api.GetMonitorInfoW(monitor, info)) {
                        lParam.setInt(0, maxOf(lParam.getInt(0), info.work.left))
                        lParam.setInt(4, maxOf(lParam.getInt(4), info.work.top))
                        lParam.setInt(8, minOf(lParam.getInt(8), info.work.right))
                        lParam.setInt(12, minOf(lParam.getInt(12), info.work.bottom))
                    }
                }
                null
            }
            message == 0x0112 && !allowMaximize() && (Pointer.nativeValue(wParam).toInt() and 0xFFF0) == 0xF030 -> null // SC_MAXIMIZE
            message == 0x0084 && !fullscreen.get() && !borderlessFullscreen() -> { // WM_NCHITTEST
                val packed = Pointer.nativeValue(lParam)
                val x = packed.toInt().toShort().toInt()
                val y = (packed.toInt() shr 16).toShort().toInt()
                val bounds = WindowRect()
                val edgeDp = if (aspect != null) 10 else 6
                val edge = edgeDp * api.GetDpiForWindow(handle).coerceAtLeast(96) / 96
                val hasBounds = api.GetWindowRect(handle, bounds)
                val hit = if (hasBounds && !api.IsZoomed(handle)) {
                    val left = x < bounds.left + edge
                    val right = x >= bounds.right - edge
                    val top = y < bounds.top + edge
                    val bottom = y >= bounds.bottom - edge
                    when {
                        top && left -> 13; top && right -> 14; bottom && left -> 16; bottom && right -> 17
                        left -> 10; right -> 11; top -> 12; bottom -> 15
                        else -> 0
                    }
                } else 0
                val origin = CursorPoint()
                if (hit != 0) Pointer.createConstant(hit.toLong())
                else if (captionHit != null && api.ClientToScreen(handle, origin) &&
                    captionHit((x - origin.x).toFloat(), (y - origin.y).toFloat())) {
                    Pointer.createConstant(2) // HTCAPTION: start the system move loop and allow Snap.
                } else api.CallWindowProcW(requireNotNull(previousProcedure.get()), handle, message, wParam, lParam)
            }
            else -> api.CallWindowProcW(requireNotNull(previousProcedure.get()), handle, message, wParam, lParam)
        }
    }
    fun apply() {
        if (!window.isDisplayable) return
        val placement = if (borderlessFullscreen()) WindowPlacement.Fullscreen
            else (window as? ComposeWindow)?.placement ?: WindowPlacement.Floating
        fullscreen.set(placement == WindowPlacement.Fullscreen)
        val handle = Native.getComponentPointer(window)
        if (previousProcedure.get() == null) {
            originalStyle = api.GetWindowLongW(handle, -16)
            // Publish the previous procedure before Windows can dispatch to the new callback.
            previousProcedure.set(api.GetWindowLongPtrW(handle, -4))
            if (previousProcedure.get() != null && api.SetWindowLongPtrW(handle, -4, CallbackReference.getFunctionPointer(procedure)) == null) {
                previousProcedure.set(null)
            }
        }
        var styleChanged = false
        if (!fullscreen.get() && previousProcedure.get() != null) {
            val style = api.GetWindowLongW(handle, -16)
            // DWM needs WS_THICKFRAME for a shadow around all four sides; WM_NCCALCSIZE hides its chrome.
            val desired = (if (captionHit == null) style else style and Int.MAX_VALUE) or windowStyle
            if (style != desired) {
                styleChanged = true
                api.SetWindowLongW(handle, -16, desired)
                api.SetWindowPos(handle, null, 0, 0, 0, 0, 0x0037)
            }
        }
        val corners = if (placement == WindowPlacement.Floating) 2 else 1
        dwm.DwmSetWindowAttribute(handle, 33, IntByReference(corners), 4)
        if (!styleChanged && chromePlacement == placement) return
        chromePlacement = placement
        dwm.DwmSetWindowAttribute(handle, 2, IntByReference(2), 4) // Enable native nonclient rendering / shadow.
        dwm.DwmSetWindowAttribute(handle, 34, IntByReference(-2), 4) // Suppress the native border stroke.
        dwm.DwmExtendFrameIntoClientArea(handle, Margins())
    }
    val shadow = FloatingWindowShadow(window, api, borderlessFullscreen)
    val listener = object : WindowAdapter() {
        override fun windowOpened(event: WindowEvent) { apply(); shadow.sync() }
        override fun windowActivated(event: WindowEvent) { apply(); shadow.sync(reorder = true) }
        override fun windowStateChanged(event: WindowEvent) { apply(); shadow.sync() }
    }
    window.addWindowListener(listener)
    window.addWindowStateListener(listener)
    val sizeListener = object : ComponentAdapter() {
        override fun componentMoved(event: ComponentEvent) = shadow.sync()
        override fun componentShown(event: ComponentEvent) = shadow.sync()
        override fun componentHidden(event: ComponentEvent) = shadow.sync()

        override fun componentResized(event: ComponentEvent) {
            apply()
            shadow.sync()
        }
    }
    window.addComponentListener(sizeListener)
    apply()
    shadow.sync()
    return AutoCloseable {
        window.removeWindowListener(listener)
        window.removeWindowStateListener(listener)
        window.removeComponentListener(sizeListener)
        shadow.close()
        if (window.isDisplayable) {
            val handle = Native.getComponentPointer(window)
            previousProcedure.get()?.let { api.SetWindowLongPtrW(handle, -4, it) }
            originalStyle?.let { api.SetWindowLongW(handle, -16, it) }
        }
        // Keep the native callback strongly reachable until its window procedure has been restored.
        java.lang.ref.Reference.reachabilityFence(procedure)
    }
}
