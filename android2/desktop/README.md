# LibreTherm Desktop (Windows / Linux)

The desktop viewer ([PLAN_DESKTOP.md](../../PLAN_DESKTOP.md)): it plays the phone app's
temperature recordings (`.mgt`, saved next to a snapshot or recording in Download/LibreTherm)
with the phone's own pipeline code — palettes, display γ, auto range, temporal denoise, DDE —
reads temperatures anywhere in the picture, and shows and records the UVC thermal cameras
(InfiRay Tiny1C / Tiny1B / Tiny2C) through the system's own camera driver and the MAG160
through its factory SDK run in an ARM64 emulator (`native/magbridge/`,
[PLAN_MAG160_WRAPPER.md](../../PLAN_MAG160_WRAPPER.md)). Thermal SR (×4) runs on the GPU
(Vulkan: Intel, AMD, NVIDIA) or the CPU.

## Use

- **Open…** or **Ctrl+O** opens a `.mgt`; a file named on the command line opens at start.
- **Space** plays / pauses (the recording's own timing, 0.25–4×), **← / →** step a frame,
  **Home / End** jump to the ends.
- The picture shows max (red), min (blue) and the centre; the pointer reads the temperature
  under it. **Tools**: *Spot* — a click pins a spot, a click on it again removes it; *Box* — a
  drag draws a box (up to 8, mean / max / min each; a click on one removes it); *Profile line*
  — a drag draws the line A → B. **Charts** shows the frame's histogram and the profile under
  the picture.
- **Snapshot** (or **Ctrl+S**) saves the picture with its marks as PNG and the frame's
  temperatures as a one-frame `.mgt` (Pictures/LibreTherm unless **Snapshot folder…** picks
  another). **Export frame CSV** writes the frame's °C per pixel; **Export every frame's
  readouts** writes, per frame of a recording, max, min, centre, the spot and each box.
- **Emissivity**: off, the file's or the camera's own; on, a value (0.10–1.00) and the
  reflected (surroundings) temperature. It is converted on this computer (8–14 µm band
  radiance) — nothing is written to a camera — and applies to the picture, every readout,
  snapshots and CSVs. Recordings keep the camera's own readings and ε.
- **Orientation**: ↺ / ↻ turn the picture 90°, **Mirror** flips it left–right (the phone's
  order: turn, then mirror). Remembered for recordings and for each camera; the readouts, marks,
  snapshots and CSVs use the turned picture, and a recording is saved turned as shown, as the
  phone's are — so it is locked while recording. Marks are cleared when it changes.
- **AUTO γ** (under Display γ): γ follows the scene so its median temperature gets the
  palette's middle colour (the phone's colour-bar AUTO: γ = ln m / ln ½, m held to 0.25…0.71,
  gliding over ~1 s); dragging the γ slider turns it off.
- Readouts always come from the recorded temperatures; denoise, DDE and smoothing change only
  the picture. Settings are kept between runs.
- **Find cameras** lists the cameras; a click on one shows it live. **Record** writes every
  frame to a `.mgt` (the phone's format; Videos/LibreTherm unless **Folder…** picks another),
  **Stop** closes it. Nothing to install: V4L2 on Linux, Media Foundation on Windows.
  A camera that is not a thermal one is listed too, its brightness shown as °C — a test of the
  path only.
- **Flat field** (processing panel, with a camera shown): a bigger or add-on lens's ring — the
  edge colder than the centre — learnt from a few seconds of something uniform and taken off
  every frame before the display and the recording (`FlatField.kt`, shared with the phone).
  Kept per camera in `%APPDATA%\LibreTherm\flat` or `~/.config/LibreTherm/flat`; nothing is
  written to the camera.
- **MAG160**: the first time, LibreTherm asks for the Magnity SDK — `libcoresdk.so` (arm64) or
  the phone app's APK, which it is taken from; it is not shipped. Linux: the .deb's udev rule
  gives the logged-in user the camera. Windows: the camera needs the WinUSB driver (Zadig:
  pick the MAG160, WinUSB, Replace Driver) — the factory MAG-Mx software then no longer sees
  it until its driver is put back. **FFC** runs a shutter calibration.
- **HIK 4117**: the phone app's own `Hik4117Source.kt` on Android USB stand-ins over libusb
  (`src/main/kotlin/android/hardware/usb/`, `native/usb/`). As on the phone, the stream test
  that looks for a live temperature stream runs by itself the first time (about a minute,
  ~1 frame/s meanwhile). Linux: the kernel's UVC driver is set aside while it runs; the .deb's
  udev rule gives the user the camera. Windows: it needs the WinUSB driver (Zadig), like the
  MAG160 — the vendor's software then no longer sees it until its driver is put back.
- **Layout**: a toolbar (open, camera menu, FFC, spot / box / line, palette, AI SR,
  interpolation, snapshot, record, the side panel's switch); the readouts in a bar right under
  the picture; the side panel's pages **Display / Measure / Quality / Settings** (it folds
  away); a status bar with the camera's rate, the pictures shown per second and the SR at work.
  The picture follows the window, in proportion or stretched (**Display**). The language is
  the system's or picked under **Settings** (English, 繁體中文, 简体中文), switched at once.
- **Thermal SR**: the phone's models (ncnn, `native/sr/`) — **v6 lite** (32), **v6 medium**
  (48), **v6** (the APK's full model) and **v7**, the phone's NPU model converted to ncnn
  (`models/sr/`, sr_train/PLAN_V7.md): sharper, about twice v6's work. **Auto** (model and
  device) times this computer once and remembers it: each model on a discrete GPU, or — with
  only an integrated one — on it and the CPU, keeping the faster; the CPU's thread count is
  timed too (a 4-core / 8-thread i5-8250U: 2 threads beat 7). The model is the sharpest that
  runs within 75 % of the source's frame time (that laptop with a 15 fps MAG160: v6 lite on its
  UHD 620, 42 ms). Without SR, or if it fails, the picture is smoothed ×4 instead and the panel
  says why.
- **Frame interpolation ×2**: the phone's (`app/src/main/cpp/frame_interp.cpp`, in the SR
  library) on its own thread, so the next frame's SR runs meanwhile: an in-between picture of
  the last two frames rendered (frames SR had to skip don't matter), the real one half the time
  between them later — display only; readouts stay the real frame's. Rendering and
  interpolation run off the UI thread, which on XWayland can wait up to a second in the GPU
  driver while the window is not on screen.
- `LibreTherm --snapshot in.mgt out.png [frame]` renders one frame without a window and prints
  its readouts; `--live-snapshot <camera # | mag160 | file.mgt> out.png [frames] [rec.mgt | -] [SDK]`
  does the same from a camera (listing them) or a recording replayed as one; `--camera <# |
  mag160 | file.mgt>` starts the window on one. `LIBRETHERM_SR=off | cpu | <GPU #>`,
  `LIBRETHERM_SR_MODEL=auto | v7 | v6 | v6m | v6l`, `LIBRETHERM_SR_THREADS=<n>` and
  `LIBRETHERM_EMIS=<ε>` override those settings for a run; `--sr-bench [runs]` times every
  model on the CPU and each GPU; `--pipeline-bench in.mgt [frames]` times each step of a frame
  (denoise, auto range, DDE, palette, interpolation, SR fill / net / palette) at the recording's
  size and at 256 × 192; `LIBRETHERM_PROFILE=1` prints the render / interpolation
  times each second; `LIBRETHERM_LANG=en | zh-TW | zh-CN` and `LIBRETHERM_TAB=<0…3>` are for
  screenshots.
  `--export-test in.mgt dir` runs a box, a line, a snapshot, both CSVs and one interpolated
  frame without a window; `--usb-test` lists the USB devices with the descriptors libusb
  gives (checked byte for byte against the kernel's copy in /sys).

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
`src/main/kotlin/android/` stands in for the Android classes they name (Rect; Context,
SharedPreferences, Log, Bitmap and the USB host classes for `Hik4117Source.kt`).

Needs a JDK 21 to run Gradle (Android Studio's JBR will do) and two full JDK 21 of the same
version with `jmods` — Linux for jpackage / jlink, Windows for the Windows runtime's modules
(e.g. Eclipse Temurin):

```
cd android2/desktop
JAVA_HOME=/opt/android-studio/jbr ./gradlew run --args="path/to/file.mgt"       # try it
JAVA_HOME=/opt/android-studio/jbr ./gradlew linuxTarGz windowsExe windowsDist \
    -PjdkLinux=/path/to/jdk-21-linux -PjdkWindows=/path/to/jdk-21-windows       # → build/dist/
```

The native parts are built by `native/build.sh` and all ride in the jar (`/native/<os>-x64/`),
unpacked at run time to a per-user cache folder:

| | Linux | Windows (MinGW-w64, Docker) |
|---|---|---|
| camera library (`uvcraw_*.cpp`) | host g++ | `uvcraw.dll` |
| Thermal SR (`native/sr/`, ncnn from source) | `libltsr.so`, Docker (Ubuntu 22.04) | `ltsr.dll` |
| MAG160 helper (`native/magbridge/`, Dynarmic) | `magbridge`, Docker (Ubuntu 22.04) | `magbridge.exe`, libusb static |
| USB for the JVM (`native/usb/`, HIK 4117) | `libltusb.so` (system libusb), Docker | `ltusb.dll`, libusb static |

Docker is needed. The sources they need are fetched on first use into `*/third_party/`
(git-ignored): `sr/fetch_ncnn.sh`, `magbridge/fetch_dynarmic.sh`,
`magbridge/fetch_win_deps.sh` (libusb's Windows build, zlib); `MAGBRIDGE_NCNN`,
`MAGBRIDGE_DYNARMIC` and `MAGBRIDGE_WINDEPS` point at copies elsewhere. The Linux parts are
built on Ubuntu 22.04 so that they run on glibc 2.35 and later. The first build of ncnn takes
some minutes per OS.

`LibreTherm.exe` is a small C launcher (`packaging/windows/launcher/`, MinGW-w64 in Docker, no
console window): it starts `runtime\bin\javaw.exe` on `lib\*` and passes its arguments on. Next to
`runtime\` and `lib\` it runs them in place (the zip); `windowsExe` appends the app folder to it as
a zip with a 48-byte trailer (offset, size, `<ver>-<hash>`, `MVPACK01`), which it unpacks once.

The Windows runtime is made by the Linux `jlink` from the Windows JDK's `jmods` (their
versions must match); the jars are the same, with Skiko's Windows natives. Checked under Wine
(snapshot and window); a real Windows PC is the test that counts.

`tools/make_test_mgt.py out.mgt [seconds]` (numpy) writes a synthetic recording to try it with.

## Third-party

Compose Multiplatform, Skiko, Kotlin and kotlinx.coroutines (Apache 2.0); ncnn, Dynarmic and
its parts, libusb, zlib and miniz — listed in [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md),
their licences in `packaging/legal/`, shipped as `legal/` (Windows) / `lib/app/resources/legal`
(Linux); the bundled Java
runtime (Eclipse Temurin, GPLv2 with the Classpath Exception) carries its notices in
`runtime/legal` (Windows) / `lib/runtime/legal` (Linux).
