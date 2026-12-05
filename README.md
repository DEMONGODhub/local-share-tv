# LocalShare TV

An Android TV / **Fire TV** app. Only the TV installs an app. Your phone just scans a QR code with its normal camera,
picks videos, photos, music or a whole folder on a web page, and the TV plays them straight from the phone.
Nothing is uploaded, downloaded or saved on the TV.

## How it works
1. The TV shows a **QR code** (a small server runs inside the TV app: `pair/RelayServer.java`).
2. Scan it with the phone camera and open the link. A page opens in the phone browser (`assets/send.html`).
3. Tap **Choose videos, photos or music** or **Choose a whole folder**. Several phones and several folders can be shared at once.
4. They appear on the TV as folders. Pick a video: the TV asks the phone page for the bytes it needs (range requests, 1 MiB chunks with read-ahead), so seeking works. Resume, playlists and a photo slideshow are built in.
5. Keep the phone page open while watching (it keeps the screen awake). Tap **Stop sharing** or close it to disconnect.

Optional: if the phone has the LocalShare app, **Send to TV** (scan the same QR) or **Connect by address** also work, and give access to whole shared folders.

## What's new in 2.68.0 (version matches the phone app)
- Same web pages as the phone app v2.68.0: **Chess against the computer** (Easy / Medium / Hard; offline), a tabbed **Help** (press ?), viewer keys and view modes (video rotate / fit, picture zoom / rotate / flip / slideshow, Word text size), the Help layout fix, and viewer keys that no longer swallow browser shortcuts. Server code is unchanged.
- **Share tab:** shows the Wi-Fi band and link speed ("Wi-Fi: 5 GHz · 433 Mbps link") and a note when the TV is on slow 2.4 GHz Wi-Fi. Nothing is shown on ethernet.
- **Address:** the TV now prefers its Wi-Fi / ethernet address over any VPN or mobile-data address when it builds the QR code.
- TV-only: the phone's focus-outline and Shared-header changes are not needed here; the TV keeps its own focus ring and Share tab.
- Kotlin changes are not compiled by me. Please build in Android Studio.

## What's new in 2.66.0 (version now matches the phone app)
- Same server and web pages as the phone app v2.66.0: Orb Arena, Chess, HexGL, Retro Racer and Platformer 3D as online room games, touch pads, fullscreen and per-device (TV) layout.
- **Games library** in the Game tab: choose which games guests can open and whether each race game is online multiplayer or single-player.
- The built-in browser opens the guest page in its TV layout (`?tv=1`).
- Bundled games keep their licences, see `app/src/main/assets/web/games/CREDITS.md`.
- Kotlin changes here are not compiled by me; build once and check the Game tab.

## What's new in 1.1
- Same onyx and yellow look as the phone app.
- **Watch phone screen**: when the LocalShare app on the phone is sharing its screen, a button appears in the folder list. OK zooms in steps, the arrows move around.
- **PDF viewer**: Left/Right turn pages, OK zooms, arrows move when zoomed.
- **Videos**: subtitles next to a video (same name, `.srt` or `.vtt`) load automatically; Play all; resume where you stopped; picture fit/fill/zoom and a sleep timer under Options (Menu or Info button, or the Options button on the video bar); speed, audio language and subtitles in the player's gear.
- **Folders**: sort by name, size or type; item count.

## Remote control
OK = open / pause, Back = up one level or close, Left/Right = skip 10 s in videos or change photo or PDF page, OK on a photo = slideshow, Menu or Info = video options.

## APK from GitHub
Every push builds a debug APK: open the **Actions** tab, the latest **Build APK** run, and download **LocalShareTV-debug-apk**.

## Build and run
Android Studio -> open this folder -> sync -> run on an Android TV / Fire TV device or the Android TV emulator.
Fire OS: enable ADB debugging, `adb connect <tv-ip>`, then run. minSdk 21 (works on every Fire TV with Fire OS 5+).

## Test the relay on a desktop
```
javac --release 8 -d out app/src/main/java/com/localshare/tv/pair/RelayServer.java tools/test/RelayMain.java
java -cp out RelayMain <folder>   # prints the pairing URL; open it in a browser and pick files
```

## Security notes
- Every request needs the random token in the QR code; the media endpoint only answers on the TV itself (loopback), so other devices on the network cannot pull your files.
- Traffic is plain HTTP on your own Wi-Fi, like the phone app. Use a password you don't reuse.

## Build the APK
1. Install [Android Studio](https://developer.android.com/studio) (it includes the Android SDK and the JDK it needs).
2. **File -> Open** and choose this folder. Wait for the Gradle sync to finish (first time it downloads dependencies).
3. Test: start the Android TV emulator or connect a Fire TV / Android TV with ADB debugging on (`adb connect <tv-ip>`) and press **Run**.
4. Debug APK: **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**, then click *locate*. The file is `app/build/outputs/apk/debug/app-debug.apk`.
5. Release APK for sharing: **Build -> Generate Signed App Bundle / APK -> APK**, create a keystore once (keep it and its passwords safe), choose **release**. The file is in `app/release/`.
6. Install on a TV: `adb connect <tv-ip>` then `adb install app-debug.apk`, or sideload with an app such as Downloader.

Command line instead: `./gradlew assembleDebug` (needs `ANDROID_HOME` pointing at the Android SDK; use `gradlew.bat` on Windows).

## Rights
Copyright (c) 2026 DEMON_GOD (@demongod). All rights reserved. The source code, the design, the logo and the name of this project belong to DEMON_GOD, and nothing here may be copied, redistributed or sold without written permission (see `LICENSE`).
Third-party libraries keep their own owners and licenses, listed in `NOTICE.md`; those rights belong to their authors.

## 1.3.0

- **Games & chat on the TV**: from a connected phone, open the same page guests see (chat, Arcade, Orb Arena) inside the app.
- **Easy remote and gamepad control**: D-pad moves between buttons, OK clicks; in Orb Arena the D-pad steers and OK shoots; a gamepad works too (stick/D-pad move, A shoot, B boost). Back closes the game first.
- **Host from this TV**: share folders and games with phones on the same Wi-Fi (QR + optional password; game-only mode needs no folder access).
- **Colour picker** on the home screen.

Not compiled or run on a real TV yet.

## 1.3.1

- Hosting shows a name (localshare-tv.local) next to the IP. Some Android browsers cannot open .local names, so the IP stays.
- Tip: if hosting stops when the TV sleeps, set Settings > Apps > LocalShare TV > Battery to Unrestricted (wording differs per TV).

## 1.4.0

- Phones can send files to the TV host from the page's Send button; the TV shows Accept / Decline. Files go to the first shared folder.
- Shared text board (links and notes between devices).

## 1.4.1

- Build fixes: PDF screen missing a dp import, ambiguous extractor factory in the phone-screen player.

## 2.0.0

The TV app now looks and works like the phone app. A menu on the left has the phone's sections:

- **Share**: a QR code (and name.local address) that opens this TV's shared folders on any phone that scans it. Add or remove folders with the remote. With no folder yet it still hosts games and chat.
- **Devices**: allow or deny joins, per-device permissions, disconnect, block and unblock.
- **Game**: play or watch Orb Arena and open the Arcade, with the remote or a gamepad.
- **Activity**: who joined and what they did.
- **Settings**: name, password, ask-before-join, uploads, delete, game-only, device limit, colour, start-when-opened.
- **Watch**: the previous home screen (phones to stream from).

Sharing starts automatically when the app opens (turn it off in Settings). Not yet compiled or run on a real TV.
