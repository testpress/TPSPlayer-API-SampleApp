# TPStreamsAPIPlayer

Android app that plays video assets from [TPStreams](https://tpstreams.com) via the REST API using ExoPlayer (Media3) — no TPStreams SDK needed.

## How it works

1. Enter org code, asset ID, and access token (or pick a demo).
2. App fetches asset info from the TPStreams REST API — gets stream URLs, DRM config, subtitles.
3. A dialog asks you to pick video quality before playback starts.
4. Video plays with ExoPlayer — HLS or DASH, with DRM support and subtitles.

## API Call Flow

1. App sends `GET /api/v1/{org_code}/assets/{asset_id}/?access_token={token}` to TPStreams.
2. API returns a JSON object with asset metadata (title, type, video/livestream details).
3. **For `type: "video"`** — parses the `video` object:
   - Checks `h265_url` first (HEVC), falls back to `hls_url` (HLS), then `dash_url` / `mp4_url`.
   - If `content_protection` is `"widevine"`, configures a `DrmConfiguration` with the Widevine license URL.
   - If `content_protection` is `"aes"`, appends `?tp_token={access_token}` to the stream URL.
   - Reads `subtitle_tracks` array for VTT subtitle URLs.
4. **For `type: "livestream"`** — checks live stream status:
   - `"LIVE"` — uses `hls_url` or `dash_url` (with optional DRM).
   - `"NOT STARTED"` / `"COMPLETED"` — shows a message (falls back to video if COMPLETED and a video object exists).
5. The selected stream URL and config are passed to ExoPlayer for playback.

## Features

- **Quality picker before playback** — choose resolution upfront (or pick Auto).
- **Quality switch during playback** — tap the quality button (top-right) to change at any time.
- **Network speed overlay** — real-time bandwidth shown top-left (e.g. `2.5 Mbps`).
- **Buffering indicator** — spinner shows during initial load and re-buffering.
- **Keep screen on** — display stays awake during video playback.
- **Subtitles** — VTT subtitle tracks from the API are passed to ExoPlayer.
- **DRM & AES support** — Widevine DRM with license URL, AES-encrypted streams with token param.

## Input Screen

- **Custom tab** — manually enter org code, asset ID, and access token.
- **Try demo tab** — pick from pre-configured demos loaded from `res/raw/demo_assets.json`.

## Tech

| Area | Library |
|---|---|
| UI (input) | Jetpack Compose + Material3 |
| Player | Media3 ExoPlayer (`media3-exoplayer`, `media3-ui`) |
| Formats | HLS (`media3-exoplayer-hls`), DASH (`media3-exoplayer-dash`) |
| Network | `HttpURLConnection` + `org.json` |
| Build | Gradle 9.5 + AGP 9.2.1 + Kotlin 2.1.20 |

## Build

```bash
./gradlew assembleDebug
```

APK at `TPStreamsAPIPlayer/build/outputs/apk/debug/app-debug.apk`. Requires Android SDK 24+ and JDK 17+.

## Demo Credentials

Pre-loaded in the Try demo tab (org `cg86ff`):

| Asset ID | Token |
|---|---|
| `7yM7B4DHHzm` | `f51adde9-e9f0-4efe-9d03-17ffea49482f` |
| `77u5mAQQQNu` | `7f0383e7-cb19-433b-b699-8efe7c512ef3` |
| `BTMjBp6fzNG` | `d0eafbf7-7142-4b46-a763-5145f69af2d5` |

## Structure

```
TPStreamsAPIPlayer/
├── src/main/
│   ├── java/com/example/tpstreamsapiapp/
│   │   ├── MainActivity.kt       — Input screen (Compose)
│   │   ├── PlayerActivity.kt     — Player screen (API + ExoPlayer)
│   │   └── ui/theme/             — Compose theme
│   ├── res/
│   │   ├── layout/activity_player.xml
│   │   ├── raw/demo_assets.json
│   │   └── drawable/
│   └── AndroidManifest.xml
├── build.gradle.kts
└── gradle/libs.versions.toml
```
