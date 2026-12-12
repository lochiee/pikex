<h1 align="center">
  <img src="docs/pikex-heading.png" width="139" height="54" alt="Pikex">
</h1>

<p align="center">Plex 风格的 PikPak 直连媒体系统</p>

<p align="center">
  Windows 10/11 x64 · Android、Android TV（规划中）
</p>

<p align="center">
  <a href="../../releases/latest">下载最新版本</a> ·
  <a href="#许可与致谢">许可与致谢</a> ·
  <a href="README.en.md">English</a>
</p>

## 特性

![Pikex 特性概览：PikPak 直连、Plex 风格海报墙、TMDB 自动刮削、置顶小窗与个性化设置](docs/features.png)

![Pikex 主界面](docs/pilex_home.png)

- **PikPak 直连**　支持原画直连播放、并发取流和播放缓存，无需挂载网盘或部署媒体服务器。在作者的网络环境下，部分视频的加载速度优于 PikPak 官方客户端。播放模块移植自 [Piko](https://github.com/NihilDigit/piko)，感谢原项目作者的贡献。
- **Plex 风格的海报墙**　首页集中展示最近观看和最近入库的影片，支持断点续播。系列电影可按合集归类，剧集按季展示独立封面和分集列表。
- **强大的刮削器**　根据文件夹名称自动匹配 TMDB 影视条目，获取海报、简介、演职人员、季封面及分集标题。支持手动修正匹配和自定义封面。
- **更多实用设计**　支持置顶小窗播放、深浅色主题、自定义强调色和窗口背景。背景不透明度、海报尺寸及播放缓存时长均可调节。刮削器和播放器可独立配置网络代理。

## 使用

### 添加网盘目录
点击顶部头像，打开「PikPak账户」，使用密码或 Google 账号登录。进入「资源库 → 网盘管理」，选择文件夹并点击「添加此目录」，再选择电影、电视、动漫或自定义分类。Pikex 只读访问网盘。

  <p align="center">
    <img src="docs/pikpak-login.png" width="48%" alt="PikPak 登录页">
    <img src="docs/pikpak-drive-management.png" width="48%" alt="网盘管理页">
  </p>

### 海报墙浏览
在左侧导航栏选择电影、电视、动漫或自定义分类，通过顶部搜索框查找影片。分类页右上角可调整排序和海报尺寸。打开电影合集可选择单部影片，进入剧集详情可按季选集。

<p align="center">
  <img src="docs/poster-navigation.png" width="48%" alt="海报墙导航栏">
  <img src="docs/media-details.png" width="48%" alt="媒体详情页">
</p>

<p align="center">
  <img src="docs/media-anime-details.png" width="96%" alt="分季动漫详情页">
</p>

### 播放器控制
支持播放 MP4、MKV、MOV、AVI、TS、WebM 等常见视频格式。播放器支持置顶小窗、倍速播放、音轨切换，可选择内嵌字幕或加载外挂字幕。

<p align="center">
  <img src="docs/player.png" width="48%" alt="播放主页面">
  <img src="docs/mini-player.png" width="48%" alt="小窗口播放模式">
</p>

### 更多设置
在「设置 → 主题」中切换深浅色模式，调整强调色、窗口背景及背景不透明度。在「设置 → 海报墙」中可设置电影合集显示，并切换详情页的横版海报背景。

<p align="center">
  <img src="docs/light-theme.png" width="48%" alt="浅色主题">
  <img src="docs/settings.png" width="48%" alt="设置页面">
</p>

## 安装

1. 打开 [GitHub Releases](../../releases/latest)，在 **Assets** 中下载 Windows x64 的 `.exe` 或 `.msi` 安装包，任选一个运行。
2. 点击顶部头像，进入 **PikPak账户** 登录。
3. 如需使用 TMDB 刮削影视资料，请在 **设置 → 刮削器** 中填写 [TMDB API 读取令牌](https://www.themoviedb.org/settings/api)。
4. 在 **资源库 → 网盘管理** 中选择媒体目录并添加来源，点击 **扫描全库**。扫描完成后，回到首页选择作品播放。

## 构建

项目的 Gradle Wrapper 固定使用 Gradle 9.9.1。在 Windows x64 上安装 JDK 27，将 `JAVA_HOME` 指向 JDK 安装目录，并确认系统提供 .NET Framework 4.x 的 `csc.exe`。首次构建需要联网下载 Gradle 和项目依赖。

从 NuGet 下载 [WebView2 SDK 1.0.3351.48](https://www.nuget.org/packages/Microsoft.Web.WebView2/1.0.3351.48)，将包解压至 `.tool/webview2/1.0.3351.48/`，确保该目录直接包含 `lib` 和 `runtimes`。在项目根目录打开 PowerShell，执行以下命令。

```powershell
# 编译并启动
.\gradlew.bat :desktopApp:run

# 运行共享模块测试
.\gradlew.bat :shared:jvmTest
```

## 贡献

Pikex 由项目作者与 OpenAI Codex（GPT）协作开发。欢迎通过 Issues 反馈问题或提出建议。报告问题时请附上系统版本、Pikex 版本和复现步骤，并隐去账号、令牌及播放链接。

## 许可与致谢

感谢 [Piko](https://github.com/NihilDigit/piko) 和 [PikPak Kotlin SDK](https://github.com/NihilDigit/pikpak-kotlin)。Pikex 的视频渲染、播放后端和控制交互移植自 [Piko](https://github.com/NihilDigit/piko/tree/8e0d9ca9ef0eaf054ee484fb811ccf89a9205793)，这些代码遵循 [AGPL-3.0-only](desktopApp/packaging/common/PIKO-AGPL-3.0.txt)。其他组件的来源和许可见[第三方声明](desktopApp/packaging/common/THIRD-PARTY-NOTICES.md)。

This product uses the TMDB API but is not endorsed or certified by TMDB.
