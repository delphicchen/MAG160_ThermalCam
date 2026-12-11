# LibreTherm Desktop (Windows / Linux)

The desktop viewer ([PLAN_DESKTOP.md](../../PLAN_DESKTOP.md)): it plays the phone app's
temperature recordings (`.mgt`, saved next to a snapshot or recording in Download/LibreTherm)
with the phone's own pipeline code — palettes, display γ, auto range, temporal denoise, DDE —
reads temperatures anywhere in the picture, and shows and records the UVC thermal cameras
(InfiRay Tiny1C / Tiny1B / Tiny2C) through the system's own camera driver.

## Use

- **Open…** or **Ctrl+O** opens a `.mgt`; a file named on the command line opens at start.
- **Space** plays / pauses (the recording's own timing, 0.25–4×), **← / →** step a frame,
  **Home / End** jump to the ends.
- The picture shows max (red), min (blue) and the centre; the pointer reads the temperature
  under it; a click pins a spot, a click on it again removes it.
- Readouts always come from the recorded temperatures; denoise, DDE and smoothing change only
  the picture. Settings are kept between runs.
- **Find cameras** lists the cameras; a click on one shows it live. **Record** writes every
  frame to a `.mgt` (the phone's format; Videos/LibreTherm unless **Folder…** picks another),
  **Stop** closes it. Nothing to install: V4L2 on Linux, Media Foundation on Windows.
  A camera that is not a thermal one is listed too, its brightness shown as °C — a test of the
  path only.
- `LibreTherm --snapshot in.mgt out.png [frame]` renders one frame without a window and prints
  its readouts; `--live-snapshot <camera # | file.mgt> out.png [frames] [rec.mgt]` does the
  same from a camera (listing them) or a recording replayed as one; `--camera <# | file.mgt>`
  starts the window on one.

## Run the builds

- **Windows**: `LibreTherm-desktop-<ver>-windows-x64.exe` is the whole app in one file: the first
  start unpacks it to `%LOCALAPPDATA%\LibreTherm\app\<ver>-<hash>\` (about 85 MB, a few
  seconds, with a small progress window), later starts run from there, and a new version removes
  the old folder. Or unzip `LibreTherm-desktop-<ver>-windows-x64.zip` and run
  `LibreTherm\LibreTherm.exe` in place. Both bring their own Java runtime; nothing to install.
  Not code-signed yet: SmartScreen may ask (More info → Run anyway).
- **Linux**: untar `LibreTherm-desktop-<ver>-linux-x64.tar.gz`, run `LibreTherm/bin/LibreTherm`.

## Build (on Linux, for both)

Its own Gradle build (not part of the phone app's): it compiles the phone's platform-free
pipeline files in place (`build.gradle.kts`, `include(...)`), so a fix there reaches both.
`src/main/kotlin/android/graphics/Rect.kt` stands in for the one Android class they name.

Needs a JDK 21 to run Gradle (Android Studio's JBR will do) and two full JDK 21 of the same
version with `jmods` — Linux for jpackage / jlink, Windows for the Windows runtime's modules
(e.g. Eclipse Temurin):

```
cd android2/desktop
JAVA_HOME=/opt/android-studio/jbr ./gradlew run --args="path/to/file.mgt"       # try it
JAVA_HOME=/opt/android-studio/jbr ./gradlew linuxTarGz windowsExe windowsDist \
    -PjdkLinux=/path/to/jdk-21-linux -PjdkWindows=/path/to/jdk-21-windows       # → build/dist/
```

The camera library (`native/`: `uvcraw_v4l2.cpp`, `uvcraw_mf.cpp`, `uvcraw_jni.cpp`) is built
by `native/build.sh` — Linux with the host's g++, Windows with MinGW-w64 in Docker — and both
ride in the jar (`/native/<os>-x64/`), unpacked at run time to a per-user cache folder.

`LibreTherm.exe` is a small C launcher (`packaging/windows/launcher/`, MinGW-w64 in Docker, no
console window): it starts `runtime\bin\javaw.exe` on `lib\*` and passes its arguments on. Next to
`runtime\` and `lib\` it runs them in place (the zip); `windowsExe` appends the app folder to it as
a zip with a 48-byte trailer (offset, size, `<ver>-<hash>`, `MVPACK01`), which it unpacks once.

The Windows runtime is made by the Linux `jlink` from the Windows JDK's `jmods` (their
versions must match); the jars are the same, with Skiko's Windows natives. Checked under Wine
(snapshot and window); a real Windows PC is the test that counts.

`tools/make_test_mgt.py out.mgt [seconds]` (numpy) writes a synthetic recording to try it with.

## Third-party

Compose Multiplatform, Skiko, Kotlin and kotlinx.coroutines (Apache 2.0); miniz (MIT) in the
Windows launcher, its licence in `legal/miniz-LICENSE.txt`; the bundled Java
runtime (Eclipse Temurin, GPLv2 with the Classpath Exception) carries its notices in
`runtime/legal` (Windows) / `lib/runtime/legal` (Linux).
