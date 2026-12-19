# VirtuaMouse

Turn an Android phone into a Bluetooth mouse for a Windows 11 PC. The phone pairs with a QR code shown on the PC and then
sends mouse moves, clicks, scrolls and keys over the encrypted Bluetooth link. Everything works offline: no account, no
cloud, no Wi-Fi needed.

## Download

Grab the latest packages from the **[Releases](https://github.com/Oneshotblu/VirtuaMouse/releases)** page.

| Package | What it is |
|---|---|
| `VirtuaMouse-Setup-<version>.exe` | The Windows app and its installer (per user, no administrator rights). When VirtuaMouse is already installed it updates it in place and keeps the authorized phones. |
| `VirtuaMouse-<version>.apk` | The Android app, Android 8.0 or newer. |

## How it works

1. Install and start VirtuaMouse on the PC. It shows a QR code with its Bluetooth address and a single-use code.
2. On the phone, scan the code with the VirtuaMouse Android app.
3. Both screens show the same 6-digit code; confirm it on the PC. The phone reconnects by itself from then on.

The QR code contains no password, expires after 5 minutes and is replaced after every pairing. All keys are generated
locally (Windows DPAPI and the Android Keystore), every frame is encrypted with AES-256-GCM after a P-256 ECDH handshake,
and a second phone gets "busy" while one is connected.

## Features

### Windows app
- QR pairing, the list of authorized phones, revoke, live link status, input events per second and an activity log.
- Hides to the tray after connecting (optional). The tray icon shows the link status and opens the window; a pairing request
  brings it back by itself, and starting the program again shows the running copy.
- Quick launch panel: the buttons shown on the phone (programs, folders, key combinations) are chosen on the PC; the phone
  only keeps what the PC sent and never sees a file path.
- **Get the Android app** button: the PC serves `VirtuaMouse.apk` (installed next to the app) on a temporary local web page behind a QR code, over the same Wi-Fi network or over a Wi-Fi network the PC creates itself, so the phone can install the app with no internet.
- Settings are stored in `%APPDATA%\VirtuaMouse\`.

### Android app
- **Touchpad:** move, tap, two-finger scroll, right click, drag, and a wheel for the middle-button feel.
- **Motion mouse:** the phone in the hand moves the pointer with the gyroscope (sensitivity, dead zone, smoothing).
- **Hand gestures:** the front camera and MediaPipe's hand landmarker recognise the hand on the phone, on the phone only.
- **SpaceView head tracking:** the phone stands by the monitor and tells a PC running SpaceView where the head is (over the
  Bluetooth link, or a USB cable with the port forwarded by `adb reverse`).
- Quick launch panel, settings, and a foreground service that keeps the link alive in the background.

## Updates

The Windows app and the Android app both check the public release list of this repository on GitHub: a few seconds after
start and every 12 hours, or when you press *Check now*. When a newer version exists a red **Update** button appears;
it shows the release notes, downloads the package and starts the installer (the system installer for the APK). Only the
public list of releases is read: no telemetry, no account, nothing about you, your computer or your phone is sent.
*Check for updates* in the settings switches the automatic check off.

## Privacy

VirtuaMouse works offline. The only connection it makes is the update check; the pairing and the mouse input use only
the local Bluetooth radio. Authorized phones, settings and keys stay on the PC (`%APPDATA%\VirtuaMouse\`, the key
protected with Windows DPAPI) and on the phone (Android Keystore).

## Build from source

Requirements:

- Windows 11 64-bit (the app is 64-bit only)
- Rust stable with the MSVC toolchain and Visual Studio Build Tools ("Desktop development with C++")
- For the APK: Android Studio (JDK 17 in `JAVA_HOME`) and the Android SDK

```
cargo build --release        # target\release\virtuamouse.exe
cargo test --workspace
```

The Android app is built from `android\`:

```
cd android
.\gradlew.bat assembleRelease        # app\build\outputs\apk\release\
.\gradlew.bat testDebugUnitTest
```

One version for both apps lives in `version.json` at the top of the project; the Android build reads it too, and its
version code is that `build` number.

### Publishing a release

1. Add a `### New in X.Y.Z` section to `CHANGELOG.md` for the next version (`build` in `version.json` + 1).
2. Run the publishing script from the project folder:

```
powershell -ExecutionPolicy Bypass -File .\scripts\publish-release.ps1 -DryRun   # prints version, tag, notes
powershell -ExecutionPolicy Bypass -File .\scripts\publish-release.ps1
```

It runs `scripts\release.ps1` (bumps `version.json` and `Cargo.toml`, builds the app, the installer and the signed APK,
checks the signature and the R8 output, fills `dist\`), commits and pushes, creates the GitHub release with the next tag
name of the convention (Alba, Burger, … Zephyr) and uploads both packages. The GitHub token comes from Git Credential
Manager and is never printed or saved.

## Project layout

| Folder | Purpose |
|---|---|
| `src\` | Windows app: UI, tray, quick launch, update check, Bluetooth service |
| `core\` | protocol, session encryption, storage (shared, unit tested) |
| `platform\` | Win32: Bluetooth RFCOMM, `SendInput`, DPAPI, single instance |
| `installer\` | the Setup `.exe` |
| `android\` | the Android app (Kotlin) |
| `docs\PROTOCOL.md` | the complete protocol reference |
| `scripts\` | `release.ps1` (build) and `publish-release.ps1` (release) |
