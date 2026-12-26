# Velo

A lean, single-paste universal Android media downloader and player built with Kotlin and Jetpack Compose (Material 3).

## Features

- **5-Tier Automatic Extraction Pipeline:**
  1. **Direct / Adaptive HLS (`.m3u8`):** 6× parallel segment downloads via OkHttp (`UniversalDownloader` / `HlsDownloader`).
  2. **Fast `NewPipeExtractor`:** Pure-Kotlin extraction for YouTube (original-only audio), SoundCloud, Bandcamp, and MediaCCC.
  3. **Embedded `yt-dlp`:** Python 3.14.8 (`curl_cffi` TLS impersonation + QuickJS) via `ytdlnis_packages` + `youtubedl-android:library` (no FFmpeg, no aria2c), with automatic 12-hour background updates (`ExtractorUpdater`).
  4. **Automatic Background `HeadlessWebSniffer`:** Offscreen WebView fallback when `yt-dlp` reports unsupported URLs, no formats, or Python DNS/network errors.
- **Smallest File Per Resolution:** Deduplicates formats across codecs (`AV1` / `VP9` / `HEVC` / `H.264`) to show only the single smallest file for each resolution, plus original-only audio.
- **Native Remuxing:** Uses AndroidX Media3 `Mp4Muxer` with Android `MediaMuxer` fallback.
- **Background Downloads & History:** `WorkManager` foreground service with live notifications, cancel handling, Room download history, and `MediaStore` saves to `Downloads`.
- **Watch Tab:** Built-in ExoPlayer (Media3) player for direct streams and IPTV `.m3u` / `.m3u8` playlists.

> DRM-protected platforms (Netflix, Prime Video, Disney+, Spotify, etc.) are intentionally excluded.

## Building & Releases

Push to `main` or push a `v*` tag to build via `.github/workflows/build.yml` (`arm64-v8a`, no FFmpeg cross-compile required). Configure these repository secrets under **Settings → Secrets and variables → Actions** for signed release APKs:

- `KEYSTORE_BASE64` — Base64-encoded `.jks` keystore (`upload` alias)
- `STORE_PASSWORD` — Keystore password
- `KEY_PASSWORD` — Key password

Local builds:

```bash
./gradlew assembleDebug
./gradlew test
```
