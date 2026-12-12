package pikex.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

@Immutable
private data class Palette(
    val background: Color, val chrome: Color, val panel: Color, val foreground: Color,
    val iconTint: Color, val separator: Color, val windowBorder: Color,
)

private val darkPalette = Palette(
    Color(0xFF1C1C1E), Color(0xFF222224), Color(0xFF28282B), Color.White,
    Color(0xFFC0C2C8), Color.White.copy(alpha = .055f), Color(0xFF28282B),
)
private val lightPalette = Palette(
    Color(0xFFF3F4F6), Color(0xFFE7EAF0), Color.White, Color(0xFF20242C),
    Color(0xFF495361), Color(0xFF222D3D).copy(alpha = .15f), Color(0xFFCED4DE),
)
private val LocalPalette = staticCompositionLocalOf { darkPalette }

internal val isLightTheme: Boolean @Composable @ReadOnlyComposable get() = LocalPalette.current === lightPalette
internal val background: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.background
internal val chrome: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.chrome
internal val panel: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.panel
internal val foreground: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.foreground
internal val iconTint: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.iconTint
internal val separator: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.separator
internal val windowBorder: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.windowBorder
internal fun themeAccent(value: String?) = Color(0xFF000000 or (value?.toLongOrNull(16) ?: 0xFF8B57))
internal fun accentContentColor(accent: Color) =
    if (accent.luminance() > themeAccent(null).luminance()) lightPalette.foreground else Color.White
internal val controlShape = RoundedCornerShape(4.dp)

@Composable
internal fun ActionTextButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    shape: Shape = ButtonDefaults.shape, content: @Composable RowScope.() -> Unit,
) {
    TextButton(onClick, modifier, enabled, shape,
        colors = ButtonDefaults.textButtonColors(contentColor = foreground), content = content)
}

@Composable
internal fun ActionOutlinedButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    shape: Shape = ButtonDefaults.shape, content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(onClick, modifier, enabled, shape,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = foreground), content = content)
}
internal val containerShape = RoundedCornerShape(6.dp)
internal val pikexShapes = Shapes(
    extraSmall = controlShape, small = controlShape, medium = controlShape,
    large = containerShape, extraLarge = containerShape,
)

@Composable
internal fun PikexTheme(accent: Color, light: Boolean = false, content: @Composable () -> Unit) {
    PikexColors(accent, light) {
        Surface(Modifier.fillMaxSize(), color = background, contentColor = foreground, content = content)
    }
}

@Composable
internal fun PikexColors(accent: Color, light: Boolean, content: @Composable () -> Unit) {
    val palette = if (light) lightPalette else darkPalette
    val onAccent = accentContentColor(accent)
    val scheme = if (light) {
        lightColorScheme(
            primary = accent, onPrimary = onAccent,
            primaryContainer = lerp(palette.panel, accent, .12f), onPrimaryContainer = palette.foreground,
            secondaryContainer = palette.chrome, onSecondaryContainer = palette.foreground,
            background = palette.background, surface = palette.panel,
            onBackground = palette.foreground, onSurface = palette.foreground, onSurfaceVariant = palette.iconTint,
            surfaceVariant = palette.chrome, surfaceContainer = Color(0xFFEDF0F4),
            surfaceContainerHigh = Color(0xFFF0F2F6), surfaceContainerHighest = palette.chrome,
            surfaceContainerLow = Color(0xFFF6F7FA), surfaceContainerLowest = palette.panel,
            surfaceBright = palette.panel, surfaceDim = palette.chrome,
            outline = Color(0xFF697482), outlineVariant = palette.windowBorder,
        )
    } else {
        darkColorScheme(
            primary = accent, onPrimary = onAccent, onPrimaryContainer = palette.foreground,
            onSecondary = palette.foreground, onSecondaryContainer = palette.foreground,
            onTertiary = palette.foreground, onTertiaryContainer = palette.foreground,
            background = palette.background, surface = palette.panel,
            onBackground = palette.foreground, onSurface = palette.foreground, onSurfaceVariant = palette.foreground,
            onError = palette.foreground, onErrorContainer = palette.foreground,
            inverseSurface = Color(0xFF292C36), inverseOnSurface = palette.foreground, inversePrimary = palette.foreground,
            outline = Color(0xFF696D7F),
        )
    }
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.foreground) {
        MaterialTheme(colorScheme = scheme, shapes = pikexShapes, content = content)
    }
}
