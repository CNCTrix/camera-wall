# Camera Wall

A small Android TV app for Amazon Fire TV sticks. It shows a full-screen grid of live camera
feeds from an EseeCloud NVR: 1, 2, 4 or 6 cells, with the camera name under each feed.

- Kotlin and AndroidX only. Media3 (ExoPlayer) 1.11.2 plays the streams.
- No Google Play services, no Firebase, no Google login, no ads, no analytics, no background
  services.
- Minimum Android: 6.0 (API 23). Compile / target: API 36 (AGP 8.13.2, Gradle 8.13, Kotlin 2.2.20,
  JDK 17).
- One launcher activity with `MAIN` + `LEANBACK_LAUNCHER` (and `LAUNCHER`), so the app shows in the
  Fire TV Apps row and Alexa can open it by name.
- Settings are stored in private app storage (`SharedPreferences`, `MODE_PRIVATE`,
  `allowBackup=false`). No NVR address is built into the app.

## Repository layout

```
settings.gradle.kts          one Gradle project, module :camera-wall
build.gradle.kts             plugin versions
camera-wall/                 app module (code, layouts, icons, banner)
dist/camera-wall-debug.apk   ready-to-install debug APK
```

## Build the debug APK

You need JDK 17 and an Android SDK with platform 36 and build-tools 35.0.0.
Set `JAVA_HOME` and `ANDROID_HOME` (or create `local.properties` with `sdk.dir=...`).

```
./gradlew assembleDebug
```

Output: `camera-wall/build/outputs/apk/debug/camera-wall-debug.apk`.
A copy is in `dist/camera-wall-debug.apk`. The debug APK is signed with the Android debug key. It
is for sideloading, not for stores.

## Install on Fire TV

Use one of these methods. They only install the app. They do not change the Fire TV home screen,
the launcher or any system setting.

### Method 1: Downloader app (no computer needed)

1. On the Fire TV, open **Settings → My Fire TV → Developer Options**.
2. Turn **Apps from Unknown Sources** ON (on newer Fire OS versions this is under
   **Settings → My Fire TV → Developer Options → Install unknown apps → Downloader**).
3. Open the Amazon Appstore, search for **Downloader** (by AFTVnews), and install it.
4. Open **Downloader**. If it asks for storage permission, allow it.
5. Select the address bar and enter this URL with the on-screen keyboard:

   ```
   https://github.com/CNCTrix/camera-wall/raw/main/dist/camera-wall-debug.apk
   ```

6. Select **Go**. When the download finishes, select **Install**. If Fire TV asks again, allow the
   install from Downloader.
7. Select **Open**. Camera Wall is now in the Fire TV **Apps** row.

### Method 2: ADB from a computer

Do this on a computer that is on the same network as the Fire TV stick.

1. On the Fire TV, open **Settings → My Fire TV → About**.
2. Highlight the device name (for example **Fire TV Stick**) and press OK 7 times. A message says
   that Developer Options are enabled.
3. Go back to **Settings → My Fire TV → Developer Options** and turn **ADB debugging** ON.
4. Find the Fire TV IP address: **Settings → My Fire TV → About → Network** (or
   **Settings → Network → About**). It looks like `192.168.1.50`.
5. Install the Android platform tools (`adb`) on the computer, then run:

   ```
   adb connect <fire-tv-ip>:5555
   adb devices
   adb install -r camera-wall-debug.apk
   ```

`adb devices` must list `<fire-tv-ip>:5555` with state `device` before you install. If the Fire TV
shows an "Allow ADB debugging?" dialog, choose **Always allow** and press OK.

Useful follow-up commands (optional):

```
adb disconnect <fire-tv-ip>:5555                # close the ADB connection when you are done
adb logcat -s AndroidRuntime:E                  # show app crash messages only
adb shell run-as com.firetv.camerawall cat shared_prefs/camera_wall_settings.xml
```

The last command prints the stored camera URLs and passwords on your computer screen. Do not
share that output.

## First start and Settings

1. Open **Camera Wall**. With no feeds it shows a message and a **Settings** button in the
   top-right corner.
2. Press OK on **Settings**, or hold OK, to open the settings screen.
3. Set the grid size (1, 2, 4 or 6 cameras), the stream type (HLS or RTSP) and the camera list.
4. Press **Test connection** to check each URL. The result shows OK or the error for each camera.
5. Press **Save**. The grid starts playing.

The camera list is a simple list, one camera per line:

```
Front gate | http://nvr-host:port/live/ch0.m3u8
Driveway | http://nvr-host:port/live/ch1.m3u8
Back yard | rtsp://user:pass@nvr-host:554/Streaming/Channels/301
```

- Lines that start with `#` are ignored.
- A line without `|` uses the whole line as the URL and names the camera `Camera N`.
- JSON is also accepted: `[{"name":"Front gate","url":"http://..."}]`.
- Only `http://`, `https://`, `rtsp://` and `rtsps://` URLs are accepted.
- No NVR address is built into the app. Get the exact EseeCloud stream URLs from your NVR (HLS
  `.m3u8` links, or the NVR RTSP URL format with channel and substream).

## Playback behavior

- HLS is the default. RTSP is selected in Settings, and any URL that starts with `rtsp://` or
  `rtsps://` always uses RTSP.
- RTSP is forced over RTP/TCP (better for Wi-Fi and NAT). Media3 RTSP plays H.264/AAC streams.
  H.265 RTSP streams usually fail on Fire TV; use the NVR H.264 substream or HLS for those.
- Each feed is muted. There is no audio output and no on-screen player control bar.
- The camera name is shown under each feed. Empty cells show "Empty slot".
- If a feed drops or ends, that feed reconnects automatically (2 s after the stream ends, 5 s after
  an error).
- Without a network, the grid shows "No network – retrying" on each feed and a banner on top. It
  retries every 5 s and reconnects all feeds as soon as the network is back.
- The screen stays on while the grid is open. Playback pauses when the app goes to the background.
- On the grid, Back does not close the app on the first press: it shows "Press Back again to exit".
  A second Back within 2 s closes the app. A held Back counts as one press. Leaving the app resets
  the 2-second window.

### Stream type in Settings

| Setting | URL scheme | Player used |
| --- | --- | --- |
| HLS | http:// or https:// | Media3 HLS |
| RTSP | rtsp:// or rtsps:// | Media3 RTSP (RTP over TCP) |
| RTSP | http:// or https:// | Media3 RTSP (setting wins) |
| HLS | rtsp:// or rtsps:// | Media3 RTSP (scheme wins) |

## Voice control (Alexa)

Fire TV voice control can only open an app by name. The app label is **Camera Wall**, so Fire TV
can match:

- "Alexa, open Camera Wall"

No custom voice commands or Alexa skills are built into the app. If Alexa does not find the app on
your Fire OS version, open it from the Apps row.

## Test checklist

Run this on the Fire TV after the install. The app is a debug build.

1. **Apps row**: Camera Wall appears in the Fire TV Apps row with its icon and banner. The app
   starts from the Apps row and shows its full-screen screen.
2. **D-pad focus**: focus is on the Settings button (orange highlight). OK opens Settings. In
   Settings, the D-pad moves between grid size buttons, stream type buttons, the camera text box,
   Save and Test connection. Every focused item is easy to see.
3. **Settings storage**: save a camera list, close the app (Back twice), open it again. The list is
   still there. `adb logcat` shows no camera passwords.
4. **Test connection**: a good URL reports OK. A wrong host or port reports an error (for example
   connection refused or timeout).
5. **Feed**: with a valid HLS URL, the feed plays and the camera name shows under it. Try grid sizes
   1, 2, 4 and 6. Optional: switch to RTSP and test an `rtsp://` URL; record if the NVR test passes.
6. **Network loss**: disconnect the Fire TV network (or turn off the Wi-Fi router for 15 s). The app
   shows the no-network message and does not crash. Reconnect the network. Feeds reconnect within
   about 5 s.
7. **Stream drop**: block or restart one camera stream on the NVR. Only that feed shows
   "Reconnecting in 5 s" and it resumes on its own.
8. **Back button**: one Back on the grid shows "Press Back again to exit" and does not close the
   app. Back in Settings only closes Settings.
9. **Held Back key**: hold Back on the grid for 3 s and release. The grid shows "Press Back again
   to exit" once and the app stays open. A held Back counts as one press. Open Settings and press
   Back to return. One Back on the grid shows the message again and does not close the app.
10. **Screen stays on**: leave the app open for 10 minutes without input. The Fire TV screensaver
    does not start.
11. **Alexa**: say "Alexa, open Camera Wall". The app starts, or comes to the front if it is
    already open.

## Known limits

- Camera Wall does not discover cameras. Enter the stream URLs from the NVR.
- Media3 RTSP does not support every NVR codec. Keep the RTSP option for cameras that stream H.264.
- 6 feeds decode at the same time. On older Fire TV sticks, use the NVR substream (lower
  resolution) for the grid.
- Text entry uses the Fire TV on-screen keyboard. The settings screen also works with a mouse or a
  USB keyboard.
- The debug APK is signed with the Android debug key. It is for sideloading, not for stores.
