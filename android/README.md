# Air VR180 Player - Android

Android player and controller for Xreal/Nreal Air glasses.

The phone handles media playback and the UI, while the glasses are used as the
external SBS display. The app also talks directly to the glasses over USB for
display-mode control and IMU head tracking.

[Build](#build) · [Local playback](#local-playback) · [Server playback](#server-playback) · [Windows remote](#windows-remote-mode)

<p align="center">
  <img src="../docs/android-playback.png" width="270" alt="Android playback controls with the timeline, A/B loop buttons and view adjustments">
  <img src="../docs/android-projection.png" width="270" alt="Android projection menu with VR180, VR190, VR200 and flat 3D movie options">
</p>

## Features

- VR180 equirectangular, VR190 fisheye, and VR200 fisheye projection
- Flat side-by-side movies with **3D movie (flat)**
- Full-SBS output on the glasses external display
- 3DoF head tracking with recentering
- View scale, scene-center, and horizon adjustment
- Local playback with Media3/ExoPlayer
- Recent files with saved resume position, watched time, and projection mode
- Seeking, mute, and A/B loops
- Playback speed from 0.50x to 1.50x, saved per video
- Saved positions and saved A/B scenes
- Optional server library browsing and HTTP streaming
- Streamed-video quality comparison with manual version toggles and timestamp alignment
- Windows Remote mode for controlling the Windows player from the same Android UI

The glasses currently targeted by the USB driver use vendor/product ID
`3318:0424`.

## Requirements

- Android 11 / API 30 or newer
- Android SDK 36
- Android Gradle Plugin 9.4.1 (configured by the project)
- Android NDK 28.2.13676358
- CMake 3.22.1
- JDK 17 or newer to launch the Gradle wrapper; Gradle provisions its configured JDK 25 toolchain
- A USB-host-capable Android device
- Xreal/Nreal Air glasses connected over USB-C with display output and HID access

Shared server requirements and setup are documented in the root
[README](../README.md).

## Build

From `android/` on Windows:

```powershell
.\gradlew.bat assembleDebug
```

On macOS or Linux:

```bash
./gradlew assembleDebug
```

The debug APK is written under:

```text
app/build/outputs/apk/debug/
```

## Local playback

1. Connect the glasses to the Android device.
2. Open the app and grant the USB permission prompt.
3. Tap `Select` and choose a local video.
4. Tap `Recenter` after putting on the glasses.
5. Choose the projection that matches the video.

| Video | Projection |
| --- | --- |
| 180° equirectangular panorama | **VR180 equirectangular** |
| 190° or 200° fisheye recording | **VR190 fisheye** or **VR200 fisheye** |
| Side-by-side movie filmed for a flat screen | **3D movie (flat)** |

The app requests 3840x1080 full-SBS output at 90 Hz over USB. Availability depends
on the connected display and Android device. Android must also expose the glasses
as an external presentation display for VR output to appear in the glasses.

Local recent entries remember playback position, watched time, duration, and the
selected projection mode. Projection mode is also guessed from common VR190 and
VR200 filename markers when a file is first added.

## Server playback

[Start the shared server](../README.md#start-the-server) on the PC. Enter its
LAN address and API key in the app, then tap **Server**. For example, use
`http://192.168.1.20:50050` if the PC's address is `192.168.1.20`.

Server videos are streamed to Android with byte-range requests. The Android
library UI uses the server's thumbnails, metadata, played history, saved playback
position, projection mode, and A/B loop state.

To open a video in another player, press and hold its library entry and
choose **Copy stream URL**. The URL contains your API key. Keep it private.

## Saved scenes

For a quick save, tap **A** at the start of a clip, then hold **Scenes** at
the end. The app saves the range and lets playback continue. To repeat a clip
immediately, tap **A** and **B** instead. Tap **Clear** to stop repeating.

Tap **Scenes** to save or restore a scene for the current video.

- With a complete A/B range, saving creates a loop scene.
- Without a complete A/B range, saving creates a position bookmark.
- Restoring a loop scene restores both loop points.
- Restoring a position clears the active loop and seeks to the saved position.
- Restoring a scene preserves whether playback was paused or playing.

Scenes for local files are stored on the Android device. Scenes for server videos
are stored by the shared server, so the same server-backed scenes can also be used
while Android is controlling Windows playback.

## Windows Remote mode

[Configure the Windows player](../windows/README.md#android-remote-control)
and connect the glasses to the PC. Enable **Control Windows player** on the
phone. Windows handles playback, head tracking and display output.

Windows remote control uses HTTP on port `57050` by default. Set `Windows remote URL`
in the Android app explicitly, or leave it blank and the app will derive:

```text
http://<server-host>:57050
```

from the configured server URL.

Windows Remote authentication uses the same server API key configured on both
devices. The Android UI can remotely control play/pause, seeking, mute, A/B loops,
projection mode, recentering, view offsets, zoom, server video selection, saved
scenes, and fullscreen-on-glasses requests.

## Head tracking

Android reads every complete IMU report directly from the USB reader thread and
feeds it to the native VQF-based tracker. The driver also loads the glasses'
factory IMU calibration before starting the stream.

Magnetic heading is not used to steer the rendered pose. Detailed tracking notes
and validation are in [docs/head-tracking.md](../docs/head-tracking.md).

## Project layout

```text
app/src/main/java/com/enricoros/nreal/
  MainActivity.java              UI, playback, server library, remote mode
  SavedScenesController.java     Saved-scene UI coordination
  WindowsRemoteClient.java       Windows state/command client

app/src/main/java/com/enricoros/nreal/player/
  Vr180Renderer.java             OpenGL ES projection renderer
  VrVideoSurfaceView.java        GLSurfaceView wrapper
  VrPlayerPresentation.java      External-display presentation
  HeadTracker.java               JNI wrapper for native tracking
  RecentVideo*.java              Local recent/resume persistence
  SavedScene*.java               Local/server saved scenes

app/src/main/java/com/enricoros/nreal/driver/
  NrealManager.java              USB lifecycle and dispatch
  NrealDeviceThread.java         IMU/button HID communication
  FactoryImuCalibration.java     Factory calibration parsing
  ImuDataRaw.java                Decoded IMU sample data

app/src/main/cpp/
  tracking_filter.*              VQF integration and bias handling
  vqf/                           Vendored VQF source
```

## Credits

Forked from https://github.com/enricoros/android-nreal

USB/IMU work also builds on information from:

- https://github.com/edwatt/imu-inspector
- https://github.com/MSmithDev/AirAPI_Windows
- https://github.com/abls/imu-inspector

## License

See [LICENSE](../LICENSE).
