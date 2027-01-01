# VFetch Android

VFetch runs yt-dlp on the device through Chaquopy. Use the Playlist tab to
browse the first 20 items, then tap **Show more** to append the next 20.
Tap **Download all** and choose **All as MP3** or **Best video with audio**
to save the entire playlist, including pages you haven't opened. Up to three
items download at once. Files are numbered in playlist order. If an item
fails, the other downloads continue and the app reports how many were saved.

To save individual items, use the controls below each title.
Tap **Download MP3** or open **Video** to choose a quality. The Video tab
accepts a single link. Choose a save folder from the header or on the first
download. Keep the app open until saving finishes.

The UI lives in `app/src/main/assets/home.html`. The Python bridge resolves
formats on demand and downloads the selected streams. Android MediaExtractor
and MediaCodec read media locally. Separate tracks are muxed into MKV without
re-encoding the video. MP3 output uses the bundled MPEG-1 Layer III encoder.
Available tracks depend on the site and the device's codec support.

## Build

Use Android SDK 34, JDK 17, Gradle 8.7 and Python 3.11. Set
`ANDROID_SDK_ROOT` and optionally `VFETCH_PYTHON` for the build interpreter.

```sh
gradle :app:assembleDebug
gradle :app:assembleRelease
```

APK outputs are under `app/build/outputs/apk/`. Release signing uses local
`keystore/keystore.properties` when present. Keep the signing key and passwords
out of Git. Android 7.0 or newer is required.

Run the Python tests with yt-dlp installed.

```sh
PYTHONPATH=app/src/main/python python3 -m unittest discover -s tests
```

The MPEG tables adapted from Symphonia 0.5.5 are distributed under MPL 2.0.
The APK includes their source and license in its assets.
