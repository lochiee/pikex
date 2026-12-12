package pikex.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

@Composable
internal fun TitleSearch(query: String, change: (String) -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(percent = 50)
    val glass = Brush.verticalGradient(listOf(panel.copy(alpha = .68f), panel.copy(alpha = .42f)))
    BasicTextField(query, change, singleLine = true, textStyle = MaterialTheme.typography.bodyLarge.copy(color = foreground),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = modifier.height(36.dp).clip(shape).background(glass).border(1.dp, separator, shape)
            .semantics { contentDescription = "搜索媒体库" },
        decorationBox = { field ->
            Row(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppIcon("search", null, Modifier.size(16.dp))
                Box(Modifier.weight(1f)) { field() }
                if (query.isNotEmpty()) IconButton(onClick = { change("") }, modifier = Modifier.size(28.dp)) {
                    AppIcon("close", "清除搜索", Modifier.size(16.dp))
                }
            }
        })
}

@Composable
internal fun AccountMenu(connected: Boolean, open: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val tint = if (connected) MaterialTheme.colorScheme.primary else iconTint
    Box {
        IconButton(onClick = { expanded = !expanded }, modifier = Modifier.size(40.dp)) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(panel), contentAlignment = Alignment.Center) {
                AppIcon("account", "PikPak 账户", Modifier.size(24.dp).semantics {
                    stateDescription = if (connected) "已连接" else "未连接"
                }, tint = tint)
            }
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("PikPak账户") }, leadingIcon = { AppIcon("account", null, tint = tint) },
                onClick = { expanded = false; open(ACCOUNT) })
            DropdownMenuItem(text = { Text("资源库") }, leadingIcon = { AppIcon("folder", null) },
                onClick = { expanded = false; open(LIBRARY) })
            DropdownMenuItem(text = { Text("设置") }, leadingIcon = { AppIcon("settings", null) },
                onClick = { expanded = false; open(SETTINGS) })
        }
    }
}
