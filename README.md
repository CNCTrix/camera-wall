# Live Grid

A small Android TV app for Amazon Fire TV sticks. It shows a full-screen grid of live camera
feeds from an EseeCloud NVR: 1, 2, 4 or 6 cells, with the camera name under each feed.

- Kotlin and AndroidX only. Media3 (ExoPlayer) 1.11.2 plays the streams.
- No Google Play services, no Firebase, no Google login, no ads, no analytics, no background
  services.
- Minimum Android: 6.0 (API 23). Compile / target: API 36 (AGP 8.13.2, Gradle 8.13, Kotlin 2.2.20,
  JDK 17).
- One launcher activity with `MAIN` + `LEANBACK_LAUNCHER` (and `LAUNCHER`), so the app shows in the
  Fire TV Apps row. Fire TV voice control cannot start a sideloaded app. Open the app from the
  Apps row or Favorites.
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
7. Select **Open**. Live Grid is now in the Fire TV **Apps** row.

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

1. Open **Live Grid**. With no feeds it shows a message and a **Settings** button in the
   top-right corner.
2. Press OK on **Settings**, or hold OK, to open the settings screen.
3. Set the grid size (1, 2, 4 or 6 cameras), the stream type (HLS or RTSP) and the camera list.
4. Press **Test connection** to check each URL. The result shows OK or the error for each camera.
5. Press **Save**. The grid starts playing.

### Find the NVR with the device user and password

Live Grid can find an EseeCloud / XMEye (Xiongmai) NVR on the local network and build the RTSP
links for you. The Fire TV and the NVR must be on the same network.

1. Connect the Fire TV and the NVR hub to the same home network. Use your normal Wi-Fi router for
   both. Do not join the Fire TV to the NVR's own Wi-Fi sign-on: the Fire TV can use only one
   Wi-Fi network at a time, and on the NVR network it usually loses the internet (Alexa, HA
   Panel and streaming stop). If the NVR's Wi-Fi is only for its cameras, connect the NVR hub to
   the router with a LAN cable or its client Wi-Fi.
2. In Settings, go to **EseeCloud / XMEye NVR on this network**.
3. Optional: enter the **NVR address**, for example `192.168.1.145`. With an address the app
   connects straight to the hub and skips the network search. Leave it empty to search the local
   network.
4. Enter the **NVR user** (usually `admin`) and the **NVR password**. This is the device login of
   the NVR, not the EseeCloud cloud account. If you never changed it, the NVR user is `admin`.
5. Set **Cameras to add** to the number of channels you want, starting at channel 1. The default
   is 4. For a 16-channel hub with 4 cameras, keep it at 4.
6. Press **Find NVR and cameras**. The app logs in to the NVR and reads the camera names. You do
   not need to type links in the **Cameras** box; the app fills it.
7. The camera list fills with one RTSP line per camera, for example:

   ```
   Front gate | rtsp://192.168.1.60:554/user=admin&password=Ab3dEf7h&channel=1&stream=0.sdp?real_stream
   ```

8. Press **Save**. The grid starts playing. The new list replaces the old camera list.

Notes:

- The search uses the local XMeye control protocol (UDP 34569 for search, TCP 34567 for login).
  It does not use the EseeCloud cloud service.
- With an NVR address, the app first checks which common ports are open on the hub (34567, 34568,
  554, 8554, 10554, 80, 8000, 8080, 8899, 5000, 10000). It tries the login on the open control
  ports and puts the first open RTSP port in the links (554 when none is found).
- If the login fails, the message also lists the open TCP ports on the hub. That shows if a port
  is blocked or if the hub uses a different service. Copy that message when you ask for help.
- Some EseeCloud Wi-Fi NVR kits have no RTSP and no XMeye control port. They use a different
  local protocol called kp2p on TCP port 10000. When port 10000 is open, the app logs in to the
  hub with the NVR user and password, reads the video with the kp2p protocol and plays it on the
  Fire TV. It adds links like this:

  ```
  Camera 1 | kp2p://192.168.1.145/ch0?stream=1
  Camera 2 | kp2p://192.168.1.145/ch1?stream=1
  ```

  `ch0` is channel 1 on the hub (channels start at 0). `stream=1` is the sub stream; change it to
  `stream=0` for the main stream. Video is H.264 or H.265. Sound from the camera plays in single
  camera view (AAC or G.711 A-law/u-law, usually 8 kHz mono). The NVR user and password are also
  stored in the private settings file; the kp2p links do not contain the password.
- The generated link puts the 8-character Sofia password hash in `password=`. Some firmware
  versions want the plain NVR password in the link instead. If a feed does not play, edit that
  camera line in **Cameras** and put the plain password after `password=`.
- The generated links use the main stream (`stream=0`). For 6 feeds on an older Fire TV stick,
  change `stream=0` to `stream=1` for the sub stream.
- The NVR user and password are stored in the private settings file of the app. The generated
  links contain the password hash, so treat the camera list as private.
- Some newer NVR firmware needs an encrypted login (code 124). For those, enter the camera URLs by
  hand as shown below.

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
- No NVR address is built into the app. Use **Find NVR and cameras** to fill the list, or enter
  the EseeCloud stream URLs from your NVR by hand (HLS `.m3u8` links, or the NVR RTSP URL format
  with channel and substream).

## Playback behavior

- HLS is the default. RTSP is selected in Settings, and any URL that starts with `rtsp://` or
  `rtsps://` always uses RTSP.
- RTSP is forced over RTP/TCP (better for Wi-Fi and NAT). Media3 RTSP plays H.264/AAC streams.
  H.265 RTSP streams usually fail on Fire TV; use the NVR H.264 substream or HLS for those.
- The grid is muted. There is no on-screen player control bar.
- **Remote controls on the grid**: the Settings button is hidden. Press OK (center button) to show
  the overlay: the Settings button appears at the top right and a hint shows at the bottom. Press
  OK again to open Settings, or use the D-pad arrows to highlight a camera and press OK to show it
  full screen. Press Back to close the overlay. The overlay hides by itself after 5 s without a
  key press.
- **Single camera view**: OK cycles digital zoom 1x, 2x, 3x, 1x. Arrows move the view while
  zoomed. Back returns to the grid with all cameras. The other cells are hidden and their streams
  stop; they restart when you go back. Zoom on kp2p streams is untested on all Fire TV models.
- **Sound**: single camera view turns sound on for HLS and RTSP feeds and for kp2p camera audio
  (AAC/ADTS or G.711 A-law/u-law). The grid stays muted. Sound on kp2p cameras is untested on
  some hub models; if the codec is different, the camera stays silent and other flows continue.
- **Two-way talk (camera speaker and microphone)**: not supported. Fire TV does not give normal
  apps access to a microphone (the remote microphone is for Alexa only), so the app cannot send
  your voice to the camera. Use the EseeCloud app on a phone for talkback.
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

Fire TV voice control cannot open a sideloaded app. This app is not in the Amazon Appstore, so when
you say "Alexa, open Live Grid", Fire TV ignores the installed app and looks for an app with the
same name in the Amazon Appstore. It then opens that Appstore page. The app label is **Live Grid**.
No app name makes voice control start a sideloaded app, and no Fire TV setting changes this. No
custom voice commands or Alexa skills are built into the app.

Open the app with the remote instead:

1. Press **Home**.
2. Go to the **Apps** row (or the **Your Apps** tile) and pick **Live Grid**.
3. To make it faster: highlight **Live Grid** in the Apps row, press the **Menu** button (three
   lines) and choose **Move to Favorites** (or **Move to Front**). On some Fire OS versions, hold
   **OK** and choose **Add to Favorites**. Live Grid then shows in the **Favorites** row on the home
   screen.

Do not use the blue Alexa button to start this app. On Fire TV, the Alexa button can start only
apps from the Amazon Appstore. It can still open Amazon's Blink cameras, so do not say "open
camera" to it for this app.

## Test checklist

Run this on the Fire TV after the install. The app is a debug build.

1. **Apps row**: Live Grid appears in the Fire TV Apps row with its icon and banner. The app
   starts from the Apps row and shows its full-screen screen.
2. **D-pad controls**: the Settings button is hidden on the grid. OK shows the overlay with the
   Settings button highlighted at the top right. OK again opens Settings. In
   Settings, the D-pad moves between grid size buttons, stream type buttons, the NVR address box,
   the NVR user box, the NVR password box, the Cameras to add box, **Find NVR and cameras**, the
   camera text box, Save and Test connection. Every focused item is easy to see.
3. **NVR search**: with the Fire TV and the NVR on the same network, enter the NVR user and
   password and press **Find NVR and cameras**. Try it once with the NVR address empty (network
   search) and once with the NVR address filled (for example `192.168.1.145`). The camera list
   fills with one RTSP line per camera and the message says how many cameras were added. With
   Cameras to add = 4 on a 16-channel hub, only channels 1 to 4 are added. Press Save and check
   that the feeds play. A wrong NVR password shows "Wrong NVR user or password
   (code 203)" and no crash. With no NVR on the network, the app shows the not-found message and
   does not crash.
4. **Settings storage**: save a camera list, close the app (Back twice), open it again. The list is
   still there. `adb logcat` shows no camera passwords.
5. **Test connection**: a good URL reports OK. A wrong host or port reports an error (for example
   connection refused or timeout).
6. **Feed**: with a valid HLS URL, the feed plays and the camera name shows under it. Try grid sizes
   1, 2, 4 and 6. Optional: switch to RTSP and test an `rtsp://` URL; record if the NVR test passes.
7. **Network loss**: disconnect the Fire TV network (or turn off the Wi-Fi router for 15 s). The app
   shows the no-network message and does not crash. Reconnect the network. Feeds reconnect within
   about 5 s.
8. **Stream drop**: block or restart one camera stream on the NVR. Only that feed shows
   "Reconnecting in 5 s" and it resumes on its own.
9. **Back button**: with the overlay hidden, one Back on the grid shows "Press Back again to exit"
   and does not close the app. Back in Settings only closes Settings and returns to the clean grid.
   Back while the overlay is shown only closes the overlay. In single camera view, Back returns to
   the grid with all cameras.
10. **Held Back key**: hold Back on the grid for 3 s and release. The grid shows "Press Back again
    to exit" once and the app stays open. A held Back counts as one press. Open Settings and press
    Back to return. One Back on the grid shows the message again and does not close the app.
11. **Screen stays on**: leave the app open for 10 minutes without input. The Fire TV screensaver
    does not start.
12. **Starting the app (not voice)**: press Home, open the Apps row and pick **Live Grid**. The app
    starts. Add it to Favorites from the Apps row menu, then start it from the Favorites row.
    Voice control is not a test item: Fire TV cannot start a sideloaded app by voice. If you say
    "Alexa, open Live Grid", Fire TV opens an Appstore app with that name instead. This is
    expected and is not an app fault.

## Known limits

- The NVR search uses the XMeye local protocol. Some newer NVR firmware needs an encrypted login
  and cannot be found this way; for those, enter the stream URLs from the NVR by hand.
- Wi-Fi NVR kits that use kp2p on port 10000 work with kp2p camera links. The hub limits the
  number of streams: if a feed shows "Reconnecting in 5 s" all the time, use the sub stream
  (`stream=1`) and close the EseeCloud app and the hub screen preview.
- kp2p video is H.264 or H.265. Camera sound plays in single camera view when the hub sends AAC
  or G.711 audio. Two-way talk to the camera speaker is not supported (Fire TV gives apps no
  microphone). Fire TV sticks that cannot decode H.265 show "Reconnecting in 5 s" for those
  channels.
- The EseeCloud cloud account is not used. The NVR checks its own device user and password.
- Media3 RTSP does not support every NVR codec. Keep the RTSP option for cameras that stream H.264.
- 6 feeds decode at the same time. On older Fire TV sticks, use the NVR substream (lower
  resolution) for the grid.
- Text entry uses the Fire TV on-screen keyboard. The settings screen also works with a mouse or a
  USB keyboard.
- The debug APK is signed with the Android debug key. It is for sideloading, not for stores.
