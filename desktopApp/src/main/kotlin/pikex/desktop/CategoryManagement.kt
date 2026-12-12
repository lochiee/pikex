package pikex.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import pikex.library.Category
import pikex.library.MediaKind
import pikex.library.Scraper

@Composable
internal fun CategoryManager(app: DesktopState) {
    var edit by remember { mutableStateOf<Category?>(null) }
    var adding by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<Category?>(null) }
    var clear by remember { mutableStateOf(false) }
    var clearCategory by remember { mutableStateOf<Category?>(null) }
    var clearError by remember { mutableStateOf(false) }
    var menuCategoryId by remember { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()
    Section("导航分类") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { app.scan() }, enabled = app.canScan(), shape = controlShape) { Text("扫描全库") }
            ActionOutlinedButton(onClick = { app.rescrape() }, enabled = app.canRescrape(), shape = controlShape) { Text("重新刮削") }
            ActionOutlinedButton(onClick = { clearCategory = null; clear = true }, enabled = app.canClearCache(), shape = controlShape) { Text("清除缓存") }
            if (app.scanning) ActionTextButton(onClick = app::cancelScan, shape = controlShape) { Text("取消") }
        }
        app.scanProgress?.let { info ->
            if (app.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("${info.phase} · ${info.source} · ${info.directories} 个目录 · ${info.videos} 个视频", color = foreground)
        }
        app.scanErrors.forEach { Text(it, color = foreground) }
        if (clearError) Text("清除缓存失败")
        Column {
            app.view.categories.forEachIndexed { index, category ->
                if (index > 0) HorizontalDivider(color = foreground.copy(alpha = .08f))
                ListItem(headlineContent = { Text(category.name) },
                    supportingContent = { Text("${category.mediaType?.label ?: "自动识别"} · ${category.scraper.name}${if (category.hidden) " · 已隐藏" else ""}") }, trailingContent = {
                    Row {
                        Box {
                            ActionTextButton(onClick = { menuCategoryId = category.id }, shape = controlShape) { Text("操作") }
                            DropdownMenu(menuCategoryId == category.id, onDismissRequest = { menuCategoryId = null }) {
                                DropdownMenuItem(text = { Text("扫描分类") }, enabled = app.canScan(category),
                                    onClick = { menuCategoryId = null; app.scan(category) })
                                DropdownMenuItem(text = { Text("重新刮削") }, enabled = app.canRescrape(category),
                                    onClick = { menuCategoryId = null; app.rescrape(category) })
                                DropdownMenuItem(text = { Text("清除缓存") }, enabled = app.canClearCache(category),
                                    onClick = { menuCategoryId = null; clearCategory = category; clear = true })
                                DropdownMenuItem(text = { Text(if (category.hidden) "显示分类" else "隐藏分类") },
                                    onClick = { menuCategoryId = null; app.setCategoryHidden(category.id, !category.hidden) })
                            }
                        }
                        ActionTextButton(onClick = { edit = category }, enabled = !app.scanning,
                            shape = controlShape) { Text("编辑") }
                        IconButton(onClick = { remove = category }, enabled = !app.scanning) {
                            AppIcon("delete", "删除分类", tint = if (app.scanning) iconTint.copy(alpha = .38f) else iconTint)
                        }
                    }
                }, colors = ListItemDefaults.colors(containerColor = panel))
            }
        }
        ActionOutlinedButton(onClick = { adding = true }, shape = controlShape) { Text("添加分类") }
    }
    if (clear) AlertDialog(onDismissRequest = { clear = false },
        title = { Text("清除${clearCategory?.name ?: "全库"}缓存") },
        text = { Text("清除所选范围的刮削结果、手动匹配和本地图片（含自定义海报）。保留文件索引和观看进度。跨分类的同一文件也会重置，清除后需重新刮削。") },
        confirmButton = { Button(onClick = {
            val category = clearCategory
            clear = false
            clearError = false
            scope.launch {
                try { app.clearLibraryCache(category) }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) { clearError = true }
            }
        }, enabled = app.canClearCache(clearCategory), shape = controlShape) { Text("清除") } },
        dismissButton = { ActionTextButton(onClick = { clear = false }) { Text("取消") } })
    if (adding || edit != null) CategoryDialog(edit, { adding = false; edit = null }, canSave = edit == null || !app.scanning) { name, type, scraper ->
        app.saveCategory(edit?.id, name, type, scraper)
        adding = false
        edit = null
    }
    remove?.let { category ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("删除分类「${category.name}」") },
            text = { Text("关联的扫描目录将改用自动分类。") },
            confirmButton = { Button(onClick = { app.removeCategory(category.id); remove = null }, enabled = !app.scanning, shape = controlShape) { Text("删除") } },
            dismissButton = { ActionTextButton(onClick = { remove = null }, shape = controlShape) { Text("取消") } })
    }
}

@Composable
internal fun CategoryDialog(category: Category?, dismiss: () -> Unit, canSave: Boolean = true, save: (String, MediaKind?, Scraper) -> Unit) {
    var name by remember(category) { mutableStateOf(category?.name.orEmpty()) }
    var type by remember(category) { mutableStateOf(category?.mediaType) }
    var scraper by remember(category) { mutableStateOf(category?.scraper ?: Scraper.TMDB) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(if (category == null) "添加分类" else "编辑分类") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(40) }, label = { Text("分类名称") }, singleLine = true, shape = controlShape)
                Text("刮削器")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Scraper.entries.forEach { option ->
                        FilterChip(selected = scraper == option, onClick = { scraper = option }, label = { Text(option.name) })
                    }
                }
                Text("媒体类型")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (listOf(null) + MediaKind.entries).forEach { option ->
                        FilterChip(selected = (if (scraper == Scraper.JAV) MediaKind.MOVIE else type) == option,
                            enabled = scraper == Scraper.TMDB, onClick = { type = option }, label = { Text(option?.label ?: "自动识别") })
                    }
                }
                if (category != null) Text("扫描分类时会应用新类型和刮削器设置。")
            }
        },
        confirmButton = { Button(onClick = { save(name.trim(), if (scraper == Scraper.JAV) MediaKind.MOVIE else type, scraper) },
            enabled = canSave && name.isNotBlank(), shape = controlShape) { Text("保存") } },
        dismissButton = { ActionTextButton(onClick = dismiss, shape = controlShape) { Text("取消") } })
}
