package pikex.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.github.skydoves.colorpicker.compose.BrightnessSlider
import com.github.skydoves.colorpicker.compose.HsvColorPicker
import com.github.skydoves.colorpicker.compose.rememberColorPickerController

@Composable
internal fun AccentColorPicker(value: Color, save: (Color) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { editing = true }, colors = ButtonDefaults.buttonColors(containerColor = value), shape = controlShape) { Text("选择颜色") }
        ActionTextButton(onClick = { save(Color(0xFFFF8B57)) }, shape = controlShape) { Text("恢复默认") }
    }
    if (editing) {
        val controller = rememberColorPickerController()
        var selected by remember { mutableStateOf(value) }
        AlertDialog(onDismissRequest = { editing = false }, title = { Text("选择强调色") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HsvColorPicker(Modifier.fillMaxWidth().height(220.dp).semantics { contentDescription = "颜色画板" },
                        controller = controller, initialColor = value,
                        onColorChanged = { if (it.fromUser) selected = it.color })
                    Text("亮度")
                    BrightnessSlider(Modifier.fillMaxWidth().height(32.dp).semantics { contentDescription = "颜色亮度" },
                        controller = controller, initialColor = value, borderSize = 0.dp, borderRadius = 4.dp,
                        onColorChanged = { if (it.fromUser) selected = it.color })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        listOf("橙色" to Color(0xFFFF8B57), "蓝色" to Color(0xFF59B5EB), "绿色" to Color(0xFF65C995),
                            "紫色" to Color(0xFFAB8CE4), "红色" to Color(0xFFE77582), "青色" to Color(0xFF58C7CB)).forEach { (name, color) ->
                            IconButton(onClick = { controller.selectByColor(color, fromUser = true) },
                                modifier = Modifier.size(40.dp).semantics { contentDescription = name }) {
                                Box(Modifier.size(26.dp).background(color, CircleShape)
                                    .border(if (selected == color) 2.dp else 0.dp, foreground, CircleShape))
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("预览")
                        Box(Modifier.width(72.dp).height(28.dp).background(selected, controlShape)
                            .semantics { contentDescription = "强调色预览" })
                    }
                }
            },
            confirmButton = { Button(onClick = { save(selected); editing = false }, shape = controlShape) { Text("应用") } },
            dismissButton = { ActionTextButton(onClick = { editing = false }, shape = controlShape) { Text("取消") } })
    }
}
