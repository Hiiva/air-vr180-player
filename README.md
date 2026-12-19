# Air VR180 Player

Watch side-by-side (SBS) video on Xreal/Nreal Air glasses from an Android phone
or a Windows PC. Both players read the glasses' motion sensors over USB for
3DoF head tracking and request full-SBS output at 3840 × 1080.

<p align="center">
  <img src="docs/android-playback.png" width="270" alt="Android playback controls with the timeline, A/B loop buttons and view adjustments">
  <img src="docs/android-projection.png" width="270" alt="Android projection menu with VR180, VR190, VR200 and flat 3D movie options">
</p>

For **local playback**, plug the glasses into the phone or PC that plays the
video. Both players can open local files without a server.

| Setup | Glasses connect to | How to start |
| --- | --- | --- |
| [Android](#android) | Phone | Tap **Select** to open a file on the phone. |
| [Windows](#windows) | PC | Drop a video onto the player window. |
| [Android remote](#control-windows-from-android) | PC | Use the phone to browse the library and control Windows playback. |

## Playing a video

Choose the projection that matches the recording. Both players support
**VR180 equirectangular**, **VR190 fisheye** and **VR200 fisheye**. For a
regular stereoscopic movie on Android, choose **3D movie (flat)**.

Face forward and recenter the view. You can then adjust zoom, scene center
and horizon. Both players remember the playback position and projection for
recent local files.

On Android, tap **Scenes** to save or restore a position. Set A and B
to loop a clip. To save a clip while playback continues, set A and hold
**Scenes** at the desired endpoint. Local scenes stay on the phone.
Scenes saved for [library videos](#shared-video-library) are also available
when controlling Windows.

## Android

Use Android 11 or newer with USB host support and USB-C display output.
Android must expose the glasses as an external presentation display. The
USB driver targets Air devices with ID `3318:0424`.

Run the PowerShell examples below from the repository root. For Android,
install JDK 17+, Android SDK 36, NDK `28.2.13676358` and CMake `3.22.1`.
Gradle is configured to provision JDK 25.

```powershell
.\android\gradlew.bat -p android assembleDebug
```

Install `android\app\build\outputs\apk\debug\app-debug.apk` on the phone.
Connect the glasses, grant USB access, tap **Select** and choose a video.
Tap **Recenter** while looking straight ahead.

[Android guide](android/README.md) · [Head tracking notes](docs/head-tracking.md)

## Windows

Use Windows 10 or 11, stable Rust, a C toolchain such as MinGW-w64 and
7-Zip with `7z` on `PATH`. The download script puts `libmpv-2.dll` beside
the release executable.

```powershell
Push-Location .\windows
.\scripts\get-libmpv.ps1 -Destination target\release
cargo build --release
Pop-Location
.\windows\target\release\air-windows-player.exe
```

Connect the glasses before launch. Open a file with **O** or drag it into
the window. Press **G** for fullscreen on the glasses and **R** to recenter.

| Action | Key |
| --- | --- |
| Pause or resume | **Space** |
| Seek 10 seconds | **←** / **→** |
| Previous or next projection | **B** / **N** |
| Set loop start, set end, clear loop | `[` / `]` / `\` |
| Cycle automatic, SBS and mono output | **F10** |

[All Windows controls and launch options](windows/README.md)

## Shared video library

The optional Python server indexes video folders, generates thumbnails and
stores watch history, resume positions, loop points and saved scenes.

- **Android** streams video over HTTP and seeks using byte-range requests.
- **Windows** opens the indexed file path directly with libmpv. Run the server
  on the playback PC so the same paths work in both programs.

### Start the server

Install Python and put `ffmpeg` and `ffprobe` on `PATH`. From the repository
root, create a virtual environment and copy the [example configuration](server/.env.example)
if you don't already have one.

```powershell
py -m venv server\.venv
.\server\.venv\Scripts\python.exe -m pip install -r server\requirements.txt
if (!(Test-Path server\.env)) { Copy-Item server\.env.example server\.env }
```

Edit `server/.env` before starting the server. Replace the example key with
a private value and point `SOURCES` at your video folders.

```dotenv
API_KEY=replace-with-your-own-key
HOST=127.0.0.1
PORT=50050
SOURCES=D:\Videos\VR180;E:\Movies
IGNORE_DIRS=2d;downloads
EXTENSIONS=.mp4,.mkv,.mov
CACHE_DIR=cache
USE_HTTPS=false
```

`IGNORE_DIRS` skips matching folder names at any depth, including source
folders. Matching is case-insensitive. Keep the cache directory if you want
to preserve watch history and saved scenes.

For phone access, set `HOST=0.0.0.0` and use the PC's LAN address on the
phone.

```powershell
.\server\.venv\Scripts\python.exe server\main.py
```

Once startup finishes, [check the server on the PC](http://127.0.0.1:50050/health).
It should return `{"status":"ok"}`. For a large library, append
`--skip-thumbnails-on-startup` to defer thumbnail generation until the first
library request.

### Connect a player

**Android** — Enter the PC's server URL, for example
`http://192.168.1.20:50050`, and the same API key from `server/.env`.

**Windows** — In a second PowerShell window at the repository root, set
the connection details before launching the player.

```powershell
$env:AIR_SERVER_URL = "http://127.0.0.1:50050"
$env:AIR_API_KEY = "replace-with-your-own-key"
.\windows\target\release\air-windows-player.exe
```

Press **S** to refresh the library and **1** through **9** to play one of
the first nine entries. For persistent settings, see the
[server.json example](windows/README.md#server-library).

## Control Windows from Android

1. Connect the glasses to the PC and start the Windows player with the same
   API key as the phone.
2. On Android, enable **Control Windows player**. Leave **Windows remote URL**
   blank to use the server's host on port `57050`, or enter the remote URL
   explicitly, for example `http://192.168.1.20:57050`.
3. Select a library video on the phone. Windows handles decoding, tracking
   and display output. Use the phone to seek, recenter or restore a scene.

If the phone can browse videos but cannot control playback, check that the
Windows player is running and that the firewall allows the phone to reach
TCP port `57050`. The library uses a separate port, `50050` by default.

## Credits and license

Based on [Enrico Ros's android-nreal](https://github.com/enricoros/android-nreal).
See the [Android credits](android/README.md#credits) for USB and IMU references.

[BSD 3-Clause License](LICENSE)
