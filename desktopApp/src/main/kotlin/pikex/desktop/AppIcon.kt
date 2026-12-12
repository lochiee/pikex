package pikex.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.loadSvgPainter
import androidx.compose.ui.unit.dp

@Composable
internal fun AppIcon(name: String, contentDescription: String?, modifier: Modifier = Modifier, tint: Color = iconTint) {
    val density = LocalDensity.current
    val painter = remember(name, density) {
        checkNotNull(DesktopState::class.java.getResourceAsStream("/icons/$name.svg")) { "Missing icon: $name" }
            .use { loadSvgPainter(it, density) }
    }
    Image(painter, contentDescription, modifier.size(24.dp), colorFilter = ColorFilter.tint(tint))
}
