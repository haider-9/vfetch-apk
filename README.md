# VFetch Android (local, no backend)

This is a simple Android wrapper around the `vfetch` Python logic (uses `yt-dlp` locally on-device via Chaquopy). It does **not** use any server backend.

## What it does
- On **first launch**, asks the user to pick a **save folder** (SAF folder picker). The chosen folder URI is persisted and used for downloads.
- Fetches available formats for a pasted URL (using local Python/yt-dlp).
- Downloads the selected format locally on the phone, then copies the finished file into the user-selected folder.

## Build (debug APK)
Requirements: Android SDK + JDK 17 + Gradle.

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_SDK_ROOT=/path/to/android-sdk
./gradlew :app:assembleDebug
```

APK output:
`app/build/outputs/apk/debug/app-debug.apk`

## Notes / limitations
- This build uses `yt-dlp` on-device. Some sites may require updated yt-dlp or have extraction issues (same as desktop).
- **ffmpeg is not bundled** in this minimal wrapper. Formats that require merging separate video+audio streams may fail. The app defaults to "best single file" when ffmpeg is unavailable.
- Downloads are performed to app cache then copied into the selected SAF folder (so the user controls where videos are saved).
