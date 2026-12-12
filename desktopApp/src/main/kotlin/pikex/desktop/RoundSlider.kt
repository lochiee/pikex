package pikex.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.Slider as ClassicSlider
import androidx.compose.material.SliderDefaults as ClassicSliderDefaults
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RoundSlider(
    value: Float, change: (Float) -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, range: ClosedFloatingPointRange<Float> = 0f..1f,
    finish: () -> Unit = {}, color: Color = MaterialTheme.colorScheme.primary,
    inactive: Color = color.copy(alpha = .22f),
    smallThumb: Boolean = false, steps: Int = 0,
) {
    if (smallThumb) {
        val active = if (enabled) color else color.copy(alpha = .2f)
        Slider(value, change, modifier, enabled = enabled, valueRange = range, steps = steps, onValueChangeFinished = finish,
            thumb = {
                Box(Modifier.size(width = 10.dp, height = 36.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(10.dp).background(if (enabled) color else color.copy(alpha = .35f), CircleShape))
                }
            },
            track = { state ->
                Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                    val fraction = ((state.value - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f)
                    val start = Offset(if (layoutDirection == LayoutDirection.Ltr) 0f else size.width, size.height / 2)
                    val end = Offset(size.width - start.x, start.y)
                    drawLine(if (enabled) inactive else inactive.copy(alpha = .12f), start, end, size.height, StrokeCap.Round)
                    drawLine(active, start, Offset(start.x + (end.x - start.x) * fraction, start.y), size.height, StrokeCap.Round)
                }
            })
        return
    }
    ClassicSlider(value, change, modifier, enabled = enabled, valueRange = range, steps = steps, onValueChangeFinished = finish,
        colors = ClassicSliderDefaults.colors(thumbColor = color, activeTrackColor = color, inactiveTrackColor = inactive,
            disabledThumbColor = color.copy(alpha = .35f), disabledActiveTrackColor = color.copy(alpha = .2f),
            disabledInactiveTrackColor = inactive.copy(alpha = .12f)))
}

