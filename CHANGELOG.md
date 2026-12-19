# Changelog

Version history of VirtuaMouse, newest first; the update windows of the Windows app and of the Android app read the "### New in X.Y.Z" sections below.

### New in 1.0.22
- **Get the Android app from the PC, no internet needed:** a new **Get the Android app** button next to the pairing code starts a temporary web page on the PC that serves the app package. Scan its QR with the phone camera, allow installing from unknown sources and install. Two ways: *Same Wi-Fi network* (the phone and the PC on the same network, even a network without internet) or *PC's own Wi-Fi* (the PC creates a temporary Wi-Fi network with a random name and password: scan the first QR to join it, the second to open the page). The page has a random address, runs only while the window is open (15 minutes at most) and is never started in the background. The mouse itself still uses Bluetooth only. Windows may ask once to allow VirtuaMouse through the firewall; if the page does not open, turn off mobile data on the phone for a moment.
- **The installer puts the Android package next to the app** (`VirtuaMouse.apk`) and removes it on uninstall. When the installer runs as administrator it also adds a firewall rule for the download page, limited to the local network, and removes it on uninstall.
- **Security fix:** a connection that only named an already paired phone, without proving it with its key, could close that phone's running session. The old session is now replaced only after the new connection has authenticated.

### New in 1.0.21
- **Update check with an Update button:** the Windows app and the Android app read the public release list of VirtuaMouse on GitHub a few seconds after start and every 12 hours. When a newer version is published a red **Update** button appears: it shows what is new, downloads the package and starts the installer (the system installer on the phone). Only the public release list is read; nothing about you, your computer or your phone is sent, and the automatic check can be switched off.
- **One version number for both apps:** the Windows app and the Android app now read the same `version.json` at the top of the project, so a release carries one version for both packages (`VirtuaMouse-Setup-X.Y.Z.exe` and `VirtuaMouse-X.Y.Z.apk`). The Android version code follows the same number, so phone updates install on top of the previous version.
- **Safer releases:** the release script now checks the Android release build (R8 must keep every class the native libraries ask for by name) and stops the Gradle daemon when it ends, also when a step fails.
