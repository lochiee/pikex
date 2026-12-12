package pikex.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.awtEventOrNull
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowScope
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.WindowDecoration
import java.awt.Cursor
import java.awt.Frame
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.Toolkit
import kotlin.math.roundToInt
import java.awt.MouseInfo
import java.awt.Point
import pikex.library.Category
import pikex.library.LibraryKind
import pikex.library.ScanProgress

internal val titleBarHeight = 50.dp

internal class WindowCaption {
    @Volatile var brand = Rect.Zero
    @Volatile var blank = Rect.Zero
    @Volatile var search = Rect.Zero

    fun hit(x: Float, y: Float): Boolean {
        val point = androidx.compose.ui.geometry.Offset(x, y)
        return point !in search && (point in brand || point in blank)
    }
}

internal class WindowControls(val state: WindowState) {
    val caption = WindowCaption()
    private var beforeFullscreen = WindowPlacement.Floating
    private var beforeFullscreenBounds: Rectangle? = null
    var fullscreen by mutableStateOf(false)
        private set
    var nativeWindow: ComposeWindow? = null
    var requestSystemMove: (() -> Boolean)? = null
    @Volatile var mediaCommand: ((Int) -> Unit)? = null
    @Volatile var resizeAspect: Float? = null
        private set
    var immersive by mutableStateOf(false)
        private set
    private var beforeImmersiveSize = state.size
    private var beforeImmersivePosition = state.position
    private var beforeImmersivePlacement = state.placement
    private var beforeImmersiveBounds: Rectangle? = null
    private var immersiveSize: DpSize? = null
    private var fittedImmersiveSize: DpSize? = null
    private var immersivePosition: WindowPosition? = null
    private var videoAspect: Float? = null

    fun updateVideoAspect(aspect: Float?) {
        if (aspect == null && immersive) return
        if (videoAspect == aspect) return
        videoAspect = aspect
        if (immersive) {
            rememberImmersiveResize()
            fitImmersiveWindow(immersiveSize)
        }
    }

    fun syncNativeWindow() {
        val window = nativeWindow ?: return
        val aspect = resizeAspect
        val minimum = if (aspect == null) Dimension(520, 360) else
            Dimension(minOf(320f, 180f * aspect).toInt().coerceAtLeast(1),
                minOf(180f, 320f / aspect).toInt().coerceAtLeast(1))
        if (window.minimumSize != minimum) window.minimumSize = minimum
        if (window.isAlwaysOnTop != immersive) window.isAlwaysOnTop = immersive
    }

    private fun fitImmersiveWindow(preferredSize: DpSize?, position: WindowPosition? = null) {
        val aspect = videoAspect ?: VideoAspectRatio
        resizeAspect = aspect
        syncNativeWindow()
        val height = preferredSize?.let { minOf(it.height.value, it.width.value / aspect) }
            ?: minOf(360f, 640f / aspect)
        val size = DpSize((height * aspect).dp, height.dp)
        val window = nativeWindow
        val absolute = position as? WindowPosition.Absolute
        if (window != null) {
            window.setBounds(absolute?.x?.value?.roundToInt() ?: window.x, absolute?.y?.value?.roundToInt() ?: window.y,
                size.width.value.roundToInt(), size.height.value.roundToInt())
        }
        fittedImmersiveSize = size
        state.size = size
        if (position != null) state.position = position
        refreshWindowPresentation(window)
    }

    private fun rememberImmersiveResize() {
        val fitted = fittedImmersiveSize ?: return
        val size = nativeWindow?.let { DpSize(it.width.dp, it.height.dp) } ?: state.size
        if (kotlin.math.abs(size.width.value - fitted.width.value) > 1f ||
            kotlin.math.abs(size.height.value - fitted.height.value) > 1f) immersiveSize = size
    }

    fun toggleImmersive() {
        if (immersive) { exitImmersive(); return }
        exitFullscreen()
        beforeImmersiveSize = state.size
        beforeImmersivePosition = state.position
        beforeImmersivePlacement = state.placement
        beforeImmersiveBounds = nativeWindow?.bounds
        nativeWindow?.let { if (it.placement != WindowPlacement.Floating) it.placement = WindowPlacement.Floating }
        state.placement = WindowPlacement.Floating
        immersive = true
        fitImmersiveWindow(immersiveSize, immersivePosition)
    }

    fun exitImmersive() {
        if (!immersive) return
        rememberImmersiveResize()
        immersivePosition = nativeWindow?.let { WindowPosition(it.x.dp, it.y.dp) } ?: state.position
        exitFullscreen()
        immersive = false
        resizeAspect = null
        nativeWindow?.let { window ->
            // Raising the minimum size while still small posts a resize that can overwrite the restored bounds.
            if (beforeImmersivePlacement == WindowPlacement.Floating) {
                beforeImmersiveBounds?.let { window.bounds = it }
            } else {
                window.setSize(beforeImmersiveSize.width.value.toInt(), beforeImmersiveSize.height.value.toInt())
                window.placement = beforeImmersivePlacement
            }
        }
        syncNativeWindow()
        state.size = beforeImmersiveSize
        state.position = beforeImmersivePosition
        state.placement = beforeImmersivePlacement
        refreshWindowPresentation(nativeWindow)
    }

    fun toggleMaximized() {
        if (immersive || fullscreen) return
        state.placement = if (state.placement == WindowPlacement.Maximized) WindowPlacement.Floating else WindowPlacement.Maximized
    }

    fun toggleFullscreen() {
        if (immersive) return
        if (fullscreen) exitFullscreen()
        else {
            beforeFullscreen = state.placement
            fullscreen = true
            val window = nativeWindow
            if (window == null) {
                state.placement = WindowPlacement.Fullscreen
                return
            }
            val screen = window.graphicsConfiguration.bounds
            beforeFullscreenBounds = window.bounds
            window.placement = WindowPlacement.Floating
            state.placement = WindowPlacement.Floating
            window.bounds = screen
            state.size = DpSize(screen.width.dp, screen.height.dp)
            state.position = WindowPosition(screen.x.dp, screen.y.dp)
            refreshWindowPresentation(window)
        }
    }

    fun exitFullscreen() {
        if (!fullscreen) return
        fullscreen = false
        beforeFullscreenBounds?.let { bounds ->
            nativeWindow?.bounds = bounds
            state.size = DpSize(bounds.width.dp, bounds.height.dp)
            state.position = WindowPosition(bounds.x.dp, bounds.y.dp)
        }
        beforeFullscreenBounds = null
        state.placement = beforeFullscreen
        refreshWindowPresentation(nativeWindow)
    }
}

// Compose's default undecorated resizer changes each dimension independently.
@OptIn(ExperimentalComposeUiApi::class)
internal fun WindowControls.decoration() = if (immersive) WindowDecoration.Undecorated(0.dp)
    else WindowDecoration.Undecorated()

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ImmersiveResizeHandles(window: ComposeWindow, controls: WindowControls) {
    val thickness = 10.dp
    val corner = 16.dp
    Box(Modifier.fillMaxSize()) {
        @Composable
        fun Handle(edge: Int, cursor: Int, modifier: Modifier) {
            Box(modifier.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(cursor)))
                .pointerInput(window, edge) {
                    awaitEachGesture {
                        val down = awaitPointerEvent()
                        if (down.type != PointerEventType.Press || !down.buttons.isPrimaryPressed) return@awaitEachGesture
                        val start = down.awtEventOrNull?.locationOnScreen ?: return@awaitEachGesture
                        val anchor = window.bounds
                        down.changes.forEach { it.consume() }
                        while (true) {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                            if (!event.buttons.isPrimaryPressed) break
                            val point = event.awtEventOrNull?.locationOnScreen ?: continue
                            val aspect = controls.resizeAspect ?: break
                            val proposed = Rectangle(anchor)
                            val dx = point.x - start.x
                            val dy = point.y - start.y
                            if (edge == 1 || edge == 4 || edge == 7) proposed.x += dx else proposed.width += dx
                            if (edge in 3..5) proposed.y += dy else proposed.height += dy
                            val target = proportionalDragBounds(proposed, anchor, edge, aspect, window.minimumSize.height)
                            if (window.bounds != target) window.bounds = target
                        }
                    }
                })
        }
        val side = Modifier.width(thickness).fillMaxHeight()
        val horizontal = Modifier.height(thickness).fillMaxWidth()
        Handle(1, Cursor.W_RESIZE_CURSOR, side.align(Alignment.CenterStart))
        Handle(2, Cursor.E_RESIZE_CURSOR, side.align(Alignment.CenterEnd))
        Handle(3, Cursor.N_RESIZE_CURSOR, horizontal.align(Alignment.TopCenter))
        Handle(6, Cursor.S_RESIZE_CURSOR, horizontal.align(Alignment.BottomCenter))
        Handle(4, Cursor.NW_RESIZE_CURSOR, Modifier.size(corner).align(Alignment.TopStart))
        Handle(5, Cursor.NE_RESIZE_CURSOR, Modifier.size(corner).align(Alignment.TopEnd))
        Handle(7, Cursor.SW_RESIZE_CURSOR, Modifier.size(corner).align(Alignment.BottomStart))
        Handle(8, Cursor.SE_RESIZE_CURSOR, Modifier.size(corner).align(Alignment.BottomEnd))
    }
}

internal fun updateMaximizedBounds(window: java.awt.Window) {
    if (window !is Frame) return
    val screen = window.graphicsConfiguration
    val bounds = screen.bounds
    val insets = Toolkit.getDefaultToolkit().getScreenInsets(screen)
    // Undecorated frames must reserve the monitor's taskbar / dock area themselves.
    window.maximizedBounds = Rectangle(bounds.x + insets.left, bounds.y + insets.top,
        bounds.width - insets.left - insets.right, bounds.height - insets.top - insets.bottom)
}

@Composable
internal fun WindowFrame(placement: WindowPlacement, immersive: Boolean = false, backdrop: ImageBitmap? = null,
    backdropAlignment: Alignment = Alignment.Center,
    backdropOpacity: Float = .10f,
    content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(5.dp)
    val frame = if (placement == WindowPlacement.Floating && !immersive) Modifier.clip(shape).border(1.dp, windowBorder, shape) else Modifier
    Box(Modifier.fillMaxSize().then(frame)) {
        if (backdrop != null && !immersive) Image(backdrop, contentDescription = null,
            modifier = Modifier.matchParentSize(), alignment = backdropAlignment, contentScale = ContentScale.Crop, alpha = backdropOpacity)
        content()
    }
}

private fun logoAccentFilter(accent: Color): ColorFilter {
    // Mask out the neutral backing and keep the warm mark, including its antialiased edges.
    val mask = 255f / (168f - 24f)
    return ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
        0f, 0f, 0f, 0f, accent.red * 255f,
        0f, 0f, 0f, 0f, accent.green * 255f,
        0f, 0f, 0f, 0f, accent.blue * 255f,
        mask, 0f, -mask, 0f, -24f * mask,
    )))
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun WindowScope.TitleBar(
    mark: Painter,
    controls: WindowControls,
    close: () -> Unit,
    expanded: Boolean = false,
    toggleSidebar: () -> Unit = {},
    query: String = "",
    search: ((String) -> Unit)? = null,
    accountConnected: Boolean = false,
    openAccountMenu: (String) -> Unit = {},
    showNavigation: Boolean = true,
    scanProgress: ScanProgress? = null,
    driveLatencyLabel: String? = null,
    hasBackgroundImage: Boolean = false,
) {
    val state = controls.state
    val fullscreen = controls.fullscreen
    val maximized = state.placement == WindowPlacement.Maximized
    val maximize = { updateMaximizedBounds(window); controls.toggleMaximized() }
    val drag = Modifier
        .pointerInput(window, state.placement) {
            var origin: Point? = null
            var pointer: Point? = null
            var nativeDrag: PhysicalWindowDrag? = null
            var systemMove = false
            detectDragGestures(onDragStart = {
                systemMove = !controls.fullscreen && controls.requestSystemMove?.invoke() == true
                if (!systemMove && state.placement == WindowPlacement.Floating) {
                    if (System.getProperty("os.name").startsWith("Windows")) {
                        nativeDrag = PhysicalWindowDrag(window)
                        return@detectDragGestures
                    }
                    origin = window.location
                    pointer = MouseInfo.getPointerInfo()?.location
                }
            }, onDragEnd = { origin = null; pointer = null; nativeDrag = null; systemMove = false },
                onDragCancel = { origin = null; pointer = null; nativeDrag = null; systemMove = false }) { change, _ ->
                if (systemMove) {
                    change.consume()
                    return@detectDragGestures
                }
                if (nativeDrag != null) {
                    nativeDrag?.move()
                    change.consume()
                    return@detectDragGestures
                }
                val start = origin
                val mouseStart = pointer
                val mouse = MouseInfo.getPointerInfo()?.location
                if (start != null && mouseStart != null && mouse != null) {
                    window.setLocation(start.x + mouse.x - mouseStart.x, start.y + mouse.y - mouseStart.y)
                    change.consume()
                }
            }
        }.onPointerEvent(PointerEventType.Press, PointerEventPass.Final) { event ->
            if (!fullscreen && event.changes.none { it.isConsumed } && event.buttons.isPrimaryPressed && event.awtEventOrNull?.clickCount == 2) maximize()
        }
    if (search == null) SideEffect { controls.caption.search = Rect.Zero }
    val barBackground = if (hasBackgroundImage) Color.Transparent else background
    BoxWithConstraints(Modifier.fillMaxWidth().height(titleBarHeight).background(barBackground).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center) {
        val scanLabel = scanProgress?.let { progress ->
            when {
                progress.phase == "正在刮削" && progress.totalVideos != null -> "刮削 ${progress.videos}/${progress.totalVideos}"
                progress.phase == "正在扫描" -> "扫描 ${progress.directories} 目录 · ${progress.videos} 视频"
                else -> progress.phase
            }
        }
        val compact = maxWidth < 720.dp
        val statusWidth = if (scanLabel != null || driveLatencyLabel != null) {
            if (compact) (maxWidth - 460.dp).coerceIn(52.dp, 92.dp) else 136.dp
        } else 0.dp
        Row(Modifier.fillMaxSize().then(drag), verticalAlignment = Alignment.CenterVertically) {
        if (showNavigation) Box(Modifier.padding(start = 4.dp)) { NavigationToggle(expanded, toggleSidebar) }
        Box(Modifier.fillMaxHeight().onGloballyPositioned { controls.caption.brand = it.boundsInWindow() }) {
            Row(Modifier.fillMaxHeight().padding(start = 8.dp, end = if (compact) 8.dp else 24.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Image(mark, contentDescription = null, modifier = Modifier.offset(x = (-2).dp).size(44.dp),
                    colorFilter = logoAccentFilter(MaterialTheme.colorScheme.primary))
                if (!compact) Text("Pikex", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
        }
        if (showNavigation) AccountMenu(accountConnected, openAccountMenu)
        if (compact && search != null) {
            SideEffect { controls.caption.blank = Rect.Zero }
            TitleSearch(query, search, Modifier.weight(1f).onGloballyPositioned { controls.caption.search = it.boundsInWindow() })
        } else Spacer(Modifier.weight(1f).fillMaxHeight().onGloballyPositioned { controls.caption.blank = it.boundsInWindow() })
        if (statusWidth > 0.dp) Column(Modifier.width(statusWidth).padding(end = 8.dp),
            horizontalAlignment = Alignment.End) {
            if (scanLabel != null) Hint(scanLabel) {
                Text(scanLabel, maxLines = 1, overflow = TextOverflow.Ellipsis, color = iconTint, style = MaterialTheme.typography.bodySmall)
            }
            if (driveLatencyLabel != null) Hint("PikPak 网盘请求耗时，每 30 秒更新") {
                Text(driveLatencyLabel, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = iconTint, style = MaterialTheme.typography.bodySmall)
            }
        }
        WindowButton(if (fullscreen) "退出全屏" else "全屏", if (fullscreen) WindowGlyph.EXIT_FULLSCREEN else WindowGlyph.FULLSCREEN,
            action = controls::toggleFullscreen)
        if (!fullscreen) {
            Spacer(Modifier.width(12.dp))
            WindowButton("最小化", WindowGlyph.MINIMIZE) { state.isMinimized = true }
            WindowButton(if (maximized) "还原窗口" else "最大化", if (maximized) WindowGlyph.RESTORE else WindowGlyph.MAXIMIZE,
                action = maximize)
            WindowButton("关闭", WindowGlyph.CLOSE, close = true, action = close)
        }
        }
        if (search != null && !compact) TitleSearch(query, search, Modifier.width((maxWidth - 560.dp - statusWidth * 2).coerceIn(96.dp, 460.dp))
            .onGloballyPositioned { controls.caption.search = it.boundsInWindow() })
    }
}

internal enum class WindowGlyph(val asset: String) { MINIMIZE("minimize"), MAXIMIZE("maximize"), RESTORE("restore"), CLOSE("close"), FULLSCREEN("fullscreen"), EXIT_FULLSCREEN("fullscreen-exit") }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun WindowButton(label: String, glyph: WindowGlyph, close: Boolean = false, action: () -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    var hovered by remember(label) { mutableStateOf(false) }
    val focused by interactions.collectIsFocusedAsState()
    val pressed by interactions.collectIsPressedAsState()
    val inputMode = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode
    Hint(label) {
        Box(contentAlignment = Alignment.Center,
            modifier = Modifier.width(44.dp).height(40.dp).clip(controlShape)
                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                .onPointerEvent(PointerEventType.Exit) { hovered = false }
                .background(when {
                    pressed && close -> Color(0xFF9F2029)
                    hovered && close -> Color(0xFFC42B35)
                    pressed -> foreground.copy(alpha = .16f)
                    hovered || focused && inputMode == androidx.compose.ui.input.InputMode.Keyboard -> foreground.copy(alpha = .07f)
                    else -> Color.Transparent
                }).clickable(interactionSource = interactions, indication = null, role = Role.Button,
                    onClick = { hovered = false; action() })) {
            AppIcon(glyph.asset, label, Modifier.size(16.dp))
        }
    }
}

@Composable
internal fun NavigationToggle(expanded: Boolean, toggle: () -> Unit) {
    val label = if (expanded) "收起导航栏" else "展开导航栏"
    Hint(label) { IconButton(onClick = toggle, modifier = Modifier.size(48.dp)) { AppIcon("menu", label, Modifier.size(24.dp)) } }
}

@Composable
internal fun BrowserNavigation(categories: List<Category>, page: String, expanded: Boolean, add: () -> Unit = {},
    canAdd: Boolean = true, hasBackgroundImage: Boolean = false, open: (String) -> Unit, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().padding(start = 74.dp, top = 7.dp)) { content() }
        Sidebar(categories, page, expanded, add, canAdd, hasBackgroundImage, open)
    }
}

private val navigationRailWidth = 72.dp

@Composable
internal fun Sidebar(categories: List<Category>, page: String, expanded: Boolean, add: () -> Unit = {},
    canAdd: Boolean = true, hasBackgroundImage: Boolean = false, open: (String) -> Unit) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.bodyLarge
    val density = LocalDensity.current
    val labelWidth = remember(categories, measurer, style, density) {
        with(density) {
            (listOf("首页") + categories.map(Category::name)).maxOf {
                measurer.measure(it, style, softWrap = false, maxLines = 1).size.width
            }.toDp()
        }.coerceIn(32.dp, 200.dp)
    }
    val expandedWidth = (labelWidth + 88.dp).coerceAtLeast(240.dp)
    val width by animateDpAsState(if (expanded) expandedWidth else navigationRailWidth, tween(240, easing = FastOutSlowInEasing))
    val color by animateColorAsState(when {
        expanded -> chrome
        hasBackgroundImage -> chrome.copy(alpha = 0f)
        else -> background
    }, tween(240))
    Column(Modifier.width(width).padding(start = 12.dp, top = 5.dp, end = 12.dp, bottom = 12.dp).clip(containerShape).background(color)
        .padding(top = 5.dp, bottom = 12.dp).semantics { contentDescription = "媒体分类导航" }) {
        NavItem("首页", "home", page == HOME, expanded, expandedWidth - 88.dp) { open(HOME) }
        if (categories.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().height(24.dp), contentAlignment = Alignment.Center) {
                HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = foreground.copy(alpha = .08f))
            }
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(categories, key = Category::id) { category ->
                    val icon = when (category.kind) {
                        LibraryKind.MOVIE -> "movie"
                        LibraryKind.TV -> "tv"
                        LibraryKind.ANIME -> "anime"
                        else -> "library"
                    }
                    NavItem(category.name, icon, page == category.id.toString(), expanded, expandedWidth - 88.dp) {
                        open(category.id.toString())
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        NavItem("添加分类", "plus", false, expanded, expandedWidth - 88.dp, enabled = canAdd, action = add)
    }
}

@Composable
private fun NavItem(label: String, icon: String, selected: Boolean, expanded: Boolean, labelWidth: Dp, enabled: Boolean = true, action: () -> Unit) {
    Hint(label) {
        Surface(selected = selected, onClick = action, enabled = enabled,
            modifier = Modifier.fillMaxWidth().height(52.dp).semantics { contentDescription = label },
            shape = controlShape, color = if (selected && expanded) foreground.copy(alpha = .035f) else Color.Transparent,
            contentColor = foreground) {
            Box {
                Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        AppIcon(icon, null, Modifier.requiredSize(if (icon == "home") 28.dp else 24.dp), tint = iconTint)
                    }
                    AnimatedVisibility(expanded, enter = fadeIn(tween(180, delayMillis = 60)), exit = fadeOut(tween(100))) {
                        Text(label, Modifier.requiredWidth(labelWidth), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Hint(label: String, content: @Composable () -> Unit) {
    if (label.isEmpty()) {
        content()
        return
    }
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(mutatorMutex = remember { androidx.compose.foundation.MutatorMutex() }), content = content)
}
