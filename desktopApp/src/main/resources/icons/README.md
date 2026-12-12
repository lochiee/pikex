# Pikex 界面图标

这里是应用直接加载的 SVG 文件，导航、标题栏、窗口按钮及媒体操作均使用这组资源。品牌 Logo 仍为上一级的 `pikex.png`。

替换同名文件并重新构建即可更换图标，无需修改 Kotlin 绘图代码。建议使用 `viewBox="0 0 24 24"`，主体保留约 3px 边距，线宽为 1.8。导航和内容图标显示为 24dp，标题栏窗口操作图标为 16dp（原尺寸的三分之二），导航展开／收起按钮和账户人像为 24dp、圆形底座为 36dp。应用默认统一着色为亮灰色 `#C0C2C8`，颜色在 `Theme.kt` 的 `iconTint` 中调整。

| 文件 | 用途 |
| --- | --- |
| `home.svg` | 首页／全部资源 |
| `movie.svg`、`tv.svg`、`anime.svg` | 电影、剧集、动漫 |
| `folder.svg`、`settings.svg` | 资源库、设置 |
| `account.svg` | Logo 右侧的 PikPak 账户头像与账户菜单 |
| `eye.svg`、`eye-off.svg` | 密码显示／隐藏 |
| `library.svg` | 自定义分类与空媒体库 |
| `plus.svg`、`more.svg` | 导航栏添加分类、详情页更多操作 |
| `menu.svg`、`search.svg`、`back.svg` | 标题栏操作 |
| `minimize.svg`、`maximize.svg`、`restore.svg`、`close.svg` | 窗口控制 |
| `fullscreen.svg`、`fullscreen-exit.svg` | 全屏控制 |
| `play.svg`、`delete.svg`、`refresh.svg`、`up.svg` | 媒体与目录操作 |
| `pause.svg` | 播放器暂停 |
| `previous.svg`、`next.svg` | 上一集／下一集 |
| `windowed.svg` | 置顶沉浸播放及退出窗口化 |
| `check.svg` | 菜单当前选中项 |
| `volume.svg`、`volume-off.svg`、`speed.svg`、`audio.svg`、`subtitles.svg` | 音量、静音、倍速、音轨和字幕 |
| `aspect-ratio.svg` | 播放器独立的画面填充方式入口 |
| `chevron-*.svg` | 展开与内容行翻页 |

渲染入口是 `desktopApp/src/main/kotlin/pikex/desktop/AppIcon.kt`。如需保留 SVG 自身的多种颜色，可去掉该入口的 `ColorFilter.tint`。
