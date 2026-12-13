# Velo

A minimal, fast Android YouTube video downloader built with Kotlin and Jetpack Compose.

## Features

- **Fast Extraction:** Uses NewPipeExtractor (`v0.27.1`) with 0ms URL `clen` size resolution and parallel `HEAD` fallback.
- **Video + Audio MP4 Options:** Strictly `360p`, `480p`, and `720p` with combined file sizes—offering **Standard (H.264 + AAC)** and **Compact (AV1 + AAC)** on Android 10+ when available.
- **Parallel Streaming & Live Progress:** Downloads video and audio streams concurrently over OkHttp with real-time `%`, `MB`, and `MB/s` updates in-app and in the foreground notification.
- **Native Remuxing:** Merges MP4 + AAC streams on-device using Android's built-in `MediaExtractor` and `MediaMuxer` (no FFmpeg or Python binaries required).
- **Direct to Downloads & History:** Saves completed `.mp4` files straight to the public `Downloads` folder via `MediaStore` and tracks past downloads in Room (tap any completed item to play).

## Tech Stack

- **Language & UI:** Kotlin, Jetpack Compose (Material 3), Coil
- **Extraction & Networking:** NewPipeExtractor, OkHttp 4
- **Background & Storage:** WorkManager (`CoroutineWorker` + Foreground Service), Room, Android `MediaMuxer`, `MediaStore`

## Building & Releases

Push to `main` or push a `v*` tag to build via `.github/workflows/build.yml`. For signed, in-place updatable release APKs (`Velo-vX.Y.Z.apk`), configure these repository secrets under **Settings → Secrets and variables → Actions**:

- `KEYSTORE_BASE64` — Base64-encoded `.jks` keystore (`upload` alias)
- `STORE_PASSWORD` — Keystore password
- `KEY_PASSWORD` — Key password

Local debug build:

```bash
./gradlew assembleDebug
```
