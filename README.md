# DLNA TV Cast (fork for LG TVs)

Fork of [nezdelion/dlna-tv-cast](https://github.com/nezdelion/dlna-tv-cast), the original app and
the base of everything here. This version was made for one LG TV (UM7570PSB, webOS 4.10.2), with
most of the code written with the help of an AI assistant (Claude).

**Download:** see [Releases](../../releases). The app needs Android 10 or newer. The files are built
by GitHub from this code; check one with `gh attestation verify <file> -R AlisonQueiroz/dlna-tv-cast`
(releases after 0.1.3-lg11).

## What this fork adds

On any DLNA TV:

- Original photos are sent untouched when the TV can open them. Very large (150/200 MP), HEIC,
  WebP and progressive JPEG photos go as a JPEG copy. The size limits were measured on the LG above.
- Small photos are enlarged to fill the screen.
- Pinch to zoom a photo on the phone; the TV gets that part cut from the original.
- Waits longer for slow TVs and recovers from UPnP error 701.

Only on a **rooted LG TV** with the optional helper [tv-zoom](tv-zoom/README.md):

| | Ordinary DLNA | With the helper |
|---|---|---|
| Photo to photo | 5 to 6 s | about 0.05 s once the next photo is loaded |
| Photo to Full HD video | about 3 to 4 s | about 0.5 s |
| Photo to 4K video | about 3 to 4 s | first frame at once, then the video after a few seconds |
| Zoom | new picture, several seconds | live, videos too |

Times measured on that one TV; yours will differ.

## Warnings

- **The helper was tested on one TV model only.** It uses private LG interfaces and may freeze or
  restart other TVs. The app alone needs no root and changes nothing on the TV.
- **The helper has no password:** any device on the local network can use it. Details in
  [tv-zoom/README.md](tv-zoom/README.md).
- The app has the same package name as the original but another signature, so the two cannot be
  installed together: uninstall the original first.
- No warranty and no promise of support.

---

The rest of this page is the original README.

## About the app

Android app that appears in the system Share sheet for photos, videos and music and plays
them on a DLNA/UPnP TV or renderer. Files are streamed straight from the phone over HTTP
with byte ranges, so playback starts without copying the whole file first.

- Share one or several items from Gallery, Files or any other app, pick **DLNA TV Cast**.
- The last TV is remembered; the next share starts on it right away.
- Remote control: play/pause, stop, seek, previous/next, volume; media notification with
  play/pause, next and stop that keeps working with the screen off.
- No ads, no accounts, no storage permission (items are read through the share grant).

Requirements: Android 10 (API 29) or newer, phone and TV on the same Wi-Fi/Ethernet network.

## Project layout

- `core/` – pure Kotlin/JVM: HTTP range server, SSDP, device description, SOAP,
  DIDL-Lite, cast session state machine. Unit-tested without a device.
- `app/` – Android shell: share entry point, foreground service, notification, Compose UI.
- `openspec/` – proposal, design, specs and tasks of the change that built the app.

## Build

JDK 17+ and the Android SDK (platform 36) are needed; Gradle comes with the wrapper.

```sh
./gradlew :core:test            # unit tests
./gradlew :app:assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
./gradlew build                 # everything, including lint
```

Optional integration test against a real renderer (shows short test videos on it, needs
`ffmpeg` with libx264, always ends with Stop):

```sh
./gradlew :core:test --tests '*RealRendererTest*' \
    -PwithRenderer=http://192.168.50.23:49494/description.xml
```

## Release build

The release keystore is kept outside the repository. Create one once:

```sh
keytool -genkeypair -keystore ~/.android/dlna-tv-cast-release.jks -storetype PKCS12 \
    -alias dlnatvcast -keyalg RSA -keysize 3072 -validity 10000
```

and add to `~/.gradle/gradle.properties` (never commit these values):

```properties
DLNATVCAST_RELEASE_STORE_FILE=/home/<you>/.android/dlna-tv-cast-release.jks
DLNATVCAST_RELEASE_STORE_PASSWORD=...
DLNATVCAST_RELEASE_KEY_ALIAS=dlnatvcast
DLNATVCAST_RELEASE_KEY_PASSWORD=...
```

The passwords can instead come from the environment, e.g. from a keyring, so they are not stored in a file:
`ORG_GRADLE_PROJECT_DLNATVCAST_RELEASE_STORE_PASSWORD` and `ORG_GRADLE_PROJECT_DLNATVCAST_RELEASE_KEY_PASSWORD`.
Without a store password the release APK is built unsigned.

Then:

```sh
./gradlew :app:assembleRelease
~/Android/Sdk/build-tools/36.1.0/apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```

Without these properties the release APK is built unsigned.

## Continuous integration

- `.github/workflows/ci.yml` runs on every push to `main` and on pull requests: core tests, debug build and lint. The debug APK and reports are attached to the run as artifacts.
- `.github/workflows/release.yml` runs on tags `v*`: tests and builds the app and the TV helper, signs the APK, records where the files came from and publishes the release. Started by hand, it does the same without publishing. The signing key is only visible to the `sign` job, through the `release` environment, which needs four secrets: `RELEASE_KEYSTORE_BASE64` (`base64 -w0 your.jks`), `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`. With another key, also change `CERTIFICATE` in the file.
- New release: change `versionCode` and `versionName` in `app/build.gradle.kts`, commit, then `git tag v<versionName> && git push fork main v<versionName>` (`fork` is this repository).

## Install

Enable USB debugging on the phone, connect it and run:

```sh
adb install -r app/build/outputs/apk/release/app-release.apk
```

(or the debug APK). Remove with `adb uninstall io.github.nezdelion.dlnatvcast`.

## Troubleshooting

- **No TV found**: check both devices are on the same network; some routers block multicast
  or isolate Wi-Fi clients. Use **Add manually** with the renderer's description URL, e.g.
  `http://192.168.50.23:49494/description.xml`.
- **"Wi-Fi connection required"**: the app only streams over Wi-Fi or Ethernet.
- **UPnP error shown**: the TV rejected the item (often an unsupported format).

## Emulator testing (debug builds only)

The emulator is behind NAT, so the renderer cannot reach it directly. Debug builds have an
"advertised host override" on the home screen: set host `127.0.0.1:8099`, port `8099`, run
`adb forward tcp:8099 tcp:8099`, and add the renderer manually as
`http://10.0.2.2:<port>/description.xml`. The override does not exist in release builds.

## License

MIT, see [LICENSE](LICENSE).
