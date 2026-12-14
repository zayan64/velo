# Velo

A minimal, fast Android YouTube video downloader built with Kotlin and Jetpack Compose, packaged under **10 MB**.

## Features

- **Fast Extraction:** Uses `NewPipeExtractor` (`v0.27.1`) with zero-probe `clen` / bitrate size resolution.
- **Video + Audio MP4 Options:** Strictly `360p`, `480p`, and `720p` with combined file sizes — offering **Standard (H.264 + AAC)** and **Compact (AV1 + AAC)** on Android 10+ when available.
- **Adaptive Parallel Downloading:** Splits streams over 2 MB into `1.5 MB` HTTP/1.1 `Range` chunks (`2` workers under 25 MB, `6` workers at 25 MB+) with 4x exponential-backoff retries and real-time `%`, `MB`, `MB/s`, and ETA updates in-app and in the foreground notification.
- **Minimal Native FFmpeg Muxing (`-c copy`):** Remuxes H.264 and AV1 + AAC streams in C using a stripped, `arm64-v8a`-only FFmpeg 7.1 binary (`mov` demuxer + `mp4` muxer only) with live `1% → 99%` progress, instant Cancel, and `Media3 Mp4Muxer` fallback.
- **Direct to Downloads & History:** Copies finished `.mp4` files to public `Downloads` via `MediaStore` with live save progress and tracks past downloads in Room (tap any completed item to play or share).

## Tech Stack

- **Language & UI:** Kotlin, Jetpack Compose (Material 3), Coil
- **Extraction & Networking:** NewPipeExtractor, OkHttp 4 (HTTP/2 API + HTTP/1.1 chunked media)
- **Muxing, Background & Storage:** Minimal FFmpeg 7.1 (`arm64-v8a`), AndroidX Media3 `Mp4Muxer`, WorkManager (`CoroutineWorker` + Foreground Service), Room, `MediaStore`

## Building & Releases

Push to `main` or push a `v*` tag to build via `.github/workflows/build.yml` (the workflow cross-compiles and caches the minimal `arm64-v8a` `libffmpeg.so` automatically using the Android NDK). For signed, in-place updatable release APKs (`Velo-vX.Y.Z.apk`), configure these repository secrets under **Settings → Secrets and variables → Actions**:

- `KEYSTORE_BASE64` — Base64-encoded `.jks` keystore (`upload` alias)
- `STORE_PASSWORD` — Keystore password
- `KEY_PASSWORD` — Key password

Local debug build:

```bash
./gradlew assembleDebug
```
