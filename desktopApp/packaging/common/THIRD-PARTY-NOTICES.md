# Pikex 第三方组件

| 组件 | 版本或位置 | 许可与源码 |
| --- | --- | --- |
| Piko 播放器移植 | 8e0d9ca9ef0eaf054ee484fb811ccf89a9205793 | [NihilDigit/piko 源码](https://github.com/NihilDigit/piko/tree/8e0d9ca9ef0eaf054ee484fb811ccf89a9205793)，AGPL-3.0；随包附 PIKO-AGPL-3.0.txt 和 Pikex-source.zip。移植视频表面、硬解/播放后端及控制交互，2026-12-07 适配 Pikex 的 Skiko 0.150.2、取流和续播。 |
| PikPak Kotlin SDK | 3.2.0 | [MIT，源码](https://github.com/NihilDigit/pikpak-kotlin/tree/v3.2.0) |
| Kotlin、kotlinx.coroutines、kotlinx.serialization、Ktor | 应用的 Gradle 依赖 | [Kotlin Apache-2.0](https://github.com/JetBrains/kotlin/blob/master/license/LICENSE.txt) · [Ktor Apache-2.0](https://github.com/ktorio/ktor/blob/main/LICENSE) |
| Compose Multiplatform、Material、Skiko | Compose 1.12.2 及运行时依赖 | [Compose Apache-2.0](https://github.com/JetBrains/compose-multiplatform/blob/master/LICENSE.txt) · [Skiko Apache-2.0](https://github.com/JetBrains/skiko/blob/master/LICENSE) |
| ColorPicker Compose | 1.3.0 | [Apache-2.0，源码](https://github.com/skydoves/colorpicker-compose/tree/1.3.0) |
| FileKit Dialogs | 0.17.1 | [MIT，源码](https://github.com/vinceglb/FileKit/tree/0.17.1)，随包附 FileKit-MIT.txt。 |
| AndroidX SQLite Bundled、SQLite | AndroidX 2.7.1 | [AndroidX Apache-2.0](https://developer.android.com/jetpack/androidx/releases/sqlite) · [SQLite 公有领域](https://www.sqlite.org/copyright.html) |
| MediaMP、libmpv、FFmpeg | MediaMP 0.5.3 Windows x64 运行时包 | [MediaMP Apache-2.0 与 Windows libmpv / FFmpeg LGPL-2.1-or-later、构建源码](https://github.com/open-ani/mediamp#license) · [运行时发布 POM](https://central.sonatype.com/artifact/org.openani.mediamp/mediamp-mpv-runtime-windows-x64/0.5.3) |
| JNA、OkHttp、Okio | 应用的 Gradle 运行时依赖 | [JNA Apache-2.0 或 LGPL-2.1-or-later](https://github.com/java-native-access/jna/blob/master/LICENSE) · [OkHttp Apache-2.0](https://github.com/square/okhttp/blob/master/LICENSE.txt) · [Okio Apache-2.0](https://github.com/square/okio/blob/master/LICENSE.txt) |
| Java 运行时 | 安装包内的 runtime 目录 | 运行时的 `legal` 目录包含其许可和第三方声明。 |
| Microsoft WebView2 SDK | 1.0.3351.48 | [Microsoft.Web.WebView2](https://www.nuget.org/packages/Microsoft.Web.WebView2/1.0.3351.48)，随登录组件附许可和声明。浏览器由 Windows 共享的 Evergreen Runtime 提供。 |

MediaMP Windows 运行时 JAR 位于应用的 `app` 目录。外部原生库与 Kotlin 应用分别装载。依赖的完整版本可以用 `.\gradlew.bat :desktopApp:dependencies --configuration runtimeClasspath` 查看。

This product uses the TMDB API but is not endorsed or certified by TMDB. [TMDB API 署名要求](https://developer.themoviedb.org/docs/faq)
