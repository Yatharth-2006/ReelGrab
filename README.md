# ReelGrab

![Downloads](https://img.shields.io/github/downloads/Yatharth-2006/ReelGrab/total?label=downloads)

Most Instagram downloaders are pretty annoying to use. Ads everywhere, random trackers, extra permissions, and a pile of libraries just to fetch a file over HTTP. I wanted something small that opens fast, saves the file, and gets out of the way.

This is ReelGrab 3.5 (`versionCode 16`). It's written in plain Kotlin with no Gradle and no third-party runtime dependencies; the whole APK is about 693 KB.

## Download

If you just want to use it on Android 10 or newer:

https://github.com/Yatharth-2006/ReelGrab/releases/latest

The only permission it asks for is `INTERNET`.

When moving from 3.4 to 3.5: the old signing key was lost, so 3.5 starts with a new key. Back up `Download/ReelGrab`, uninstall 3.4, then install 3.5. (Future updates signed with this new key will install right over 3.5.)

## What it does

Copy a reel, post, or TV link from Instagram (or share it straight into ReelGrab from the Android share sheet), and it pulls up a preview with the cover image, username, caption, and the formats available. You can save the video in the quality you want, pull out just the audio as an M4A without re-encoding, grab the cover JPG, or save every slide of a carousel at once. There's a quick save toggle too, in case you'd rather skip the picker and always grab the best quality.

There are also a few local video tools built in (`src/MediaTools.kt`). You can compress a clip right on the phone using hardware `MediaCodec` and an OpenGL ES 2.0 / EGL14 pipeline (it checks whether your device supports H.265/HEVC), split or trim without re-encoding, or strip the audio track from any video you already have on disk. Everything saves to `Download/ReelGrab/`.

The built-in player handles video and audio directly, with playback speed (`0.75x`, `1x`, `1.5x`, `2x`), looping, and a share button. The UI is a plain light theme (`src/DesignSystem.kt`) with some simple spring animations so it doesn't feel clunky.

There's link history, filter chips, disk-cached thumbnails, and swipe-to-delete if you want to clean things up later.

## How extraction works

Instagram doesn't make logged-out fetching easy, and their web responses change pretty often. Instead of jumping straight into a WebView, ReelGrab tries the fast path first (`src/Core.kt`):

1. It fetches the public page over gzipped HTTP and scans the embedded JSON scripts for `xig_polaris_media` or `xdt_shortcode_media`.
2. If that comes up empty, it tries `/embed/captioned/` and parses either `gql_data` or the raw HTML.
3. Only if both fail does it open a cancellable, hidden `WebView` that runs `assets/extract.js`. It blocks images, CSS, fonts, and MP4 requests so it doesn't waste bandwidth, runs the GraphQL query from the browser session, and falls back to reading the `<video>` element if all else fails.

It matches both `instagram.com` and `instagr.am` links (`/reel/`, `/reels/`, `/p/`, and `/tv/`).

## Building it

There is no Gradle project here. `build.sh` runs the whole pipeline straight from the shell: `kotlinc 2.1.0` against Android API 34, strips `META-INF/versions/*` from `kotlin-stdlib.jar`, converts everything with Google's `D8` (`--release --min-api 29`), packages with `aapt`, aligns with `zipalign`, and signs with v1, v2, and v3 schemes via `apksigner`.

Using `D8` actually matters here. Earlier builds used `dalvik-exchange`, which left `LambdaMetafactory` calls inside `kotlin-stdlib` intact; Android's runtime doesn't have that class, so the app crashed right on launch. `D8` desugars them properly.

You'll need a JDK (`java` and `keytool`), `kotlinc 2.1.0`, Android API 34's `android.jar`, `r8.jar` (for `D8`), `aapt`, `zipalign`, and `apksigner`. By default `build.sh` looks in `../toolchain`, or you can override `TOOLCHAIN`, `ANDROID_JAR`, `R8_JAR`, and `KOTLIN_HOME`:

```sh
chmod +x build.sh
./build.sh
```

The signed APK lands at `build/ReelGrab.apk`.

## Files

```text
AndroidManifest.xml          app metadata, share intent, activities
build.sh                     shell build (kotlinc + D8 + aapt + apksigner)
assets/extract.js            WebView fallback script
releases/ReelGrab-v3.4.apk   prebuilt APK
res/                         adaptive icon and light theme colors/styles
src/Core.kt                  HTTP extraction, post parsing, prefs, M4A remux
src/DesignSystem.kt          colors, cards, sheets, spring transitions
src/MainActivity.kt          main screen, downloads, history, tool dialogs
src/MediaTools.kt            on-device compressor, splitter, local audio extract
src/Screens.kt               Extractor (WebView) and PlayerActivity
```

## A few notes

Instagram breaks logged-out scraping every so often. If links suddenly stop resolving, `src/Core.kt` and `assets/extract.js` are the two places to look.

If you're installing over an older build signed with a different key, uninstall the old one first. (Android won't let you upgrade across signing keys.)

Built by [Yatharth-2006](https://github.com/Yatharth-2006).

## Privacy
The usage counter is optional and asks first (`Allow` / `No thanks`), with an on/off switch on the main screen. If you allow it, opening ReelGrab sends a random ID, app version, Android version, and an open count so I can count installs, active users, and app opens. No time tracking, no login, no links, no usernames, and no clipboard text. Usage totals stay private. The host's request logs record IP addresses.

## License
MIT. See [`LICENSE`](LICENSE).
