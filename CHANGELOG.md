# Changelog

Version history of VirtuaMouse, newest first; the update windows of the Windows app and of the Android app read the "### New in X.Y.Z" sections below.

### New in 1.0.21
- **Update check with an Update button:** the Windows app and the Android app read the public release list of VirtuaMouse on GitHub a few seconds after start and every 12 hours. When a newer version is published a red **Update** button appears: it shows what is new, downloads the package and starts the installer (the system installer on the phone). Only the public release list is read; nothing about you, your computer or your phone is sent, and the automatic check can be switched off.
- **One version number for both apps:** the Windows app and the Android app now read the same `version.json` at the top of the project, so a release carries one version for both packages (`VirtuaMouse-Setup-X.Y.Z.exe` and `VirtuaMouse-X.Y.Z.apk`). The Android version code follows the same number, so phone updates install on top of the previous version.
- **Safer releases:** the release script now checks the Android release build (R8 must keep every class the native libraries ask for by name) and stops the Gradle daemon when it ends, also when a step fails.
