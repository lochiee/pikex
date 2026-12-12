<h1 align="center">
  <img src="docs/pikex-heading.png" width="139" height="54" alt="Pikex">
</h1>

<p align="center">A Plex-style media center that streams directly from PikPak</p>

<p align="center">Windows 10/11 x64 · Android and Android TV planned</p>

<p align="center">
  <a href="https://github.com/lochiee/pikex/releases/latest">Download the latest release</a> ·
  <a href="#license-and-credits">License and credits</a> ·
  <a href="README.md">简体中文</a>
</p>

## Features

![Pikex features: direct PikPak streaming, a Plex-style poster wall, TMDB metadata, and a mini player](docs/features.png)

![Pikex home screen](docs/pilex_home.png)

- **Direct PikPak streaming** — Play videos at their original quality with parallel streaming requests and playback caching. No drive mount or media server is required. In the author's network environment, some videos loaded faster than in the official PikPak client. The playback module was ported from [Piko](https://github.com/NihilDigit/piko).
- **Plex-style poster wall** — Browse recently watched and newly added titles from the home screen. Resume playback, group related films into collections, and browse TV shows by season with separate artwork and episode lists.
- **Automatic metadata matching** — Match movies and TV shows on TMDB by folder name and retrieve posters, synopses, cast and crew, season artwork, and episode titles. You can correct matches and replace artwork manually.
- **Player and appearance settings** — Use an always-on-top mini player, switch between light and dark themes, and customize the accent color and window background. Adjust background opacity, poster size, and playback cache duration. Configure proxies separately for metadata requests and playback.

## Usage

The menu names below are translated from the Chinese interface shown in the screenshots.

### Add PikPak folders

Select the profile icon at the top of the window and open **PikPak Account**. Sign in with a password or Google, then open **Library → Drive Management**. Select a folder, click **Add This Folder**, and assign it to Movies, TV, Anime, or a custom category. Pikex accesses your drive in read-only mode.

<p align="center">
  <img src="docs/pikpak-login.png" width="48%" alt="PikPak sign-in">
  <img src="docs/pikpak-drive-management.png" width="48%" alt="PikPak drive management">
</p>

### Browse the poster wall

Choose a category from the sidebar or find a title using the search box. Use the controls at the top right of the category page to change sorting and poster size. Open a collection to select a film, or open a show's details to browse episodes by season.

<p align="center">
  <img src="docs/poster-navigation.png" width="48%" alt="Poster wall and navigation sidebar">
  <img src="docs/media-details.png" width="48%" alt="Media details">
</p>

<p align="center">
  <img src="docs/media-anime-details.png" width="96%" alt="Anime details with seasons">
</p>

### Control playback

Pikex plays common video formats such as MP4, MKV, MOV, AVI, TS, and WebM. The player supports an always-on-top mini window, adjustable playback speed, and audio track selection. You can select embedded subtitles or load an external subtitle file.

<p align="center">
  <img src="docs/player.png" width="48%" alt="Main player">
  <img src="docs/mini-player.png" width="48%" alt="Always-on-top mini player">
</p>

### More settings

Open **Settings → Theme** to switch between light and dark modes or adjust the accent color, window background, and background opacity. Under **Settings → Poster Wall**, you can group films into collections and choose whether to show landscape artwork on detail pages.

<p align="center">
  <img src="docs/light-theme.png" width="48%" alt="Light theme">
  <img src="docs/settings.png" width="48%" alt="Settings page">
</p>

## Installation

1. Download either the Windows x64 `.exe` or `.msi` installer from the **Assets** section of the latest [GitHub release](https://github.com/lochiee/pikex/releases/latest), then run it.
2. Select the profile icon and sign in under **PikPak Account**.
3. To fetch metadata from TMDB, enter your [TMDB API Read Access Token](https://www.themoviedb.org/settings/api) under **Settings → Metadata**.
4. Add your media folders under **Library → Drive Management**, then select **Scan Entire Library**. When the scan finishes, select a title from the home screen to start watching.

## Build from source

On Windows x64, install JDK 27 and set `JAVA_HOME` to its installation directory. Make sure the .NET Framework 4.x C# compiler (`csc.exe`) is available. The included Gradle Wrapper uses Gradle 9.9.1. The first build requires an internet connection to download Gradle and the project dependencies.

Download [WebView2 SDK 1.0.3351.48](https://www.nuget.org/packages/Microsoft.Web.WebView2/1.0.3351.48) from NuGet and extract it into `.tool/webview2/1.0.3351.48/`. The `lib` and `runtimes` directories should be directly inside that folder. Run these commands in PowerShell from the project root.

```powershell
# Build and run the desktop app
.\gradlew.bat :desktopApp:run

# Run the shared module tests
.\gradlew.bat :shared:jvmTest
```

## Contributing

Pikex was developed by the project author with OpenAI Codex (GPT). Bug reports and suggestions are welcome in GitHub Issues. Please include your Windows version, Pikex version, and steps to reproduce. Remove account details, tokens, and playback URLs before posting.

## License and credits

Pikex is distributed under [GNU AGPL v3](LICENSE). Its video rendering, playback backend, and player controls were ported from [Piko](https://github.com/NihilDigit/piko/tree/8e0d9ca9ef0eaf054ee484fb811ccf89a9205793) and are licensed under AGPL-3.0-only. Thanks to the Piko and [PikPak Kotlin SDK](https://github.com/NihilDigit/pikpak-kotlin) contributors. See the [third-party notices](desktopApp/packaging/common/THIRD-PARTY-NOTICES.md) for dependency licenses and attribution.

This product uses the TMDB API but is not endorsed or certified by TMDB.
