# IslandView

Personal IPTV player for Xtream Codes subscriptions. Runs on Android phones, tablets, Android TV/Firestick and Windows.

## Download
Every push to `main` builds fresh installers. Open **Releases** and grab:
- `IslandView-Android.apk` for phone, tablet, Android TV or Firestick
- `IslandView-Setup-(version).exe` for a normal Windows install, or `IslandView-Portable-(version).exe` to run without installing

## Features
- Sign in with server address, username and password (stored only on the device)
- Videos start in half screen so you can keep browsing; ⛶ Full screen to enlarge, Back to return to half screen
- Themes: Midnight, Ocean, Island, Sunset, Carbon, Light
- Aspect ratio (Fit, Fill, Stretch, 16:9, 4:3), picture quality (Auto never drops below 720p when available) and sound modes (Bass boost, Cinema, Surround, Voice, Music, Night)
- Channel sidebar while watching full screen (Left key or ☰ Channels); half-screen player shrinks while you scroll on wide screens
- Pop out: floating picture over other apps on Android, small always-on-top window on Windows
- Live TV by category, with now-playing info, channel preview (Windows) and Up/Down channel changing
- TV Guide grid (next ~4 hours)
- Catch-up on channels your provider archives (marked CATCH-UP)
- Movies and Series with posters, details, Continue watching and resume
- Series auto-play the next episode
- Favourites for channels, movies and series
- Hide categories you never watch
- Recording of live channels (Windows), saved to Videos\IslandView
- Full remote-control navigation for Android TV

## Project layout
- `www/` the app itself (shared by both builds)
- `electron/` the Windows shell and recorder
- `android/` the Android project, including the native ExoPlayer player (`PlayerActivity.java`)
- `.github/workflows/build.yml` builds the APK and EXEs
