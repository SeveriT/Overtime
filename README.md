<p align="center"><img src="composeApp/icons/overtime.png" alt="Overtime icon" width="128"></p>

# Overtime

IPTV player for Windows, built with Kotlin, Compose Multiplatform (Material 3 Expressive) and libVLC.

## Features

### Live TV
- M3U / M3U8 playlists (URL or local file) and Xtream Codes logins
- Channel groups, search and favourite channels
- Favourite groups pinned to the top of the group list
- Live rewind: pause and rewind up to 5 minutes
- Automatic channel and guide refresh, with a choice of how often guides are downloaded again

### Programme guide
- XMLTV guides, including guides named in M3U playlists
- Now / next in the channel list
- Full programme guide grid

### Movies & series (Xtream)
- Browse by category, search and poster grid
- Continue watching, resume and Next up for series
- Next episode button, and Up next with autoplay during the end credits
- Rated poster artwork
- Poster size options (small, medium, large)
- Mini player while browsing
- Local files: your own movies and series from folders, with artwork
- Open video files from Windows or straight from your browser's downloads with "Open with"
- Trakt: your watchlist as a row, plus scrobbling and watched history (sign in with your own Trakt API app in Settings)

### Player
- Smooth 4K playback
- Audio and subtitle track selection
- Default audio and subtitle language
- Subtitle style: font, size, edge, colour and bold
- Picture settings: brightness, contrast and saturation
- Sound settings: audio delay for lip sync, loudness levelling, and bass, voice and treble
- Stream info: resolution, frame rate, codec, bitrate and more, with copy stream URL
- Hold Space to speed up, from 1x to 3x
- Fullscreen and customisable keyboard shortcuts
- Picture-in-picture: a small always-on-top window you can move and resize, with play/pause, channel, mute and fit-to-video controls; minimising the window while something plays switches to it

### Look
- Material 3 Expressive design
- Custom accent, sidebar and title bar colours
- Compact layout for narrow windows
- Scrollbars on long sidebar lists

## Requirements

- Windows 10/11, 64-bit
- [VLC 3.x 64-bit](https://www.videolan.org/vlc/download-windows.html) installed; Overtime finds it on its own
- To build: JDK 17 or newer, and [Inno Setup 6](https://jrsoftware.org/isinfo.php) for the setup .exe

## Build & run

```powershell
.\gradlew :composeApp:run          # run from sources
.\gradlew :composeApp:jvmTest      # unit tests
.\gradlew :composeApp:packageSetup # setup .exe in installer\output
```

### Build and install

```powershell
powershell -ExecutionPolicy Bypass -File .\install.ps1
```

This builds the setup `.exe` and runs it silently. It installs Overtime for the current user to
`%LOCALAPPDATA%\Programs\Overtime`, with desktop and Start menu shortcuts. Run it again after pulling
changes to update; it closes a running copy first. Uninstall from Windows Settings → Apps; your settings are kept.

Setup also lists Overtime under "Open with" for video files. To have downloads and double-clicked videos
always open in Overtime, choose it in Windows Settings → Apps → Default apps. With the portable version,
right-click a video → Open with → Choose another app → Choose an app on your PC, and pick `Overtime.exe`.

## Keyboard shortcuts

Defaults; every shortcut can be changed in Settings → Keyboard shortcuts.

| Key | Action |
| --- | --- |
| Space | Pause / resume; hold to speed up (movies, episodes, and channels while behind live) |
| ← / → | Previous / next channel; skip 10 s while a movie or episode plays |
| Shift + ← / → | Rewind / forward 10 s on live TV |
| End | Back to live |
| Page Up / Page Down | Previous / next channel |
| ↑ / ↓ | Volume |
| M | Mute |
| B | Next audio track |
| V | Next subtitle track (or off) |
| N | Next episode |
| I | Stream info |
| S | Show / hide the sidebar |
| G | Programme guide (← → move through time, Home jumps to now) |
| L | Movies & series |
| F / F11 | Toggle fullscreen |
| P | Picture-in-picture (P or Esc again goes back to the full window) |
| Esc | Close the guide or library, leave fullscreen, back to groups |
| Double-click video | Toggle fullscreen |

## Data

Settings, sources, watch progress and cached playlists and guides live in `%APPDATA%\Overtime`.
The live rewind buffer is kept in `%TEMP%\overtime-timeshift` while a channel plays and deleted afterwards.

## License

GNU General Public License v3.0. See [LICENSE](LICENSE).
