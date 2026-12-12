<div align="center">

# 🔥 LibreTherm

### An open-source thermal imaging app for Android phones, now also on Windows / Linux — one app for many thermal modules.

**English** · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md)

*Formerly **MAG160 ThermalCam** / **MagViewer**. Old links still lead here.*

![Android](https://img.shields.io/badge/Android-15%2B-3DDC84?logo=android&logoColor=white)
![Desktop](https://img.shields.io/badge/Desktop-Windows%20%7C%20Linux%20(preview)-0078D6)
![Sensor](https://img.shields.io/badge/sensor-160×120%20%40%2015%20fps-orange)
![GPU](https://img.shields.io/badge/AI%20upscale-ncnn%20%2B%20Vulkan-purple)
![License](https://img.shields.io/badge/license-noncommercial-blue)
[![Ko-fi](https://img.shields.io/badge/Ko--fi-support-FF5E5B?logo=ko-fi&logoColor=white)](https://ko-fi.com/delphicchen)

</div>

<p align="center"><img src="docs/android_screenshot.jpg" width="320" alt="Live thermal view on a Xiaomi 14T Pro"></p>

---

## 🎯 Goal

**LibreTherm** aims to be an **open-source thermal imaging app for phones** that works
with as many USB thermal camera modules as possible: plug a module into the phone you already
own, open one app, measure — with the same palettes, markers, super-resolution, recording and
fusion whichever module it is.

## 📷 Supported modules

| Module | Resolution | Android | PC (preview) |
|---|---|---|---|
| Magnity **MAG160 / MAG-Mx / MAG-Cx** | 160×120 | ✅ Supported (factory SDK) | 🧪 The phone's factory SDK run in an emulator — streams on Linux (15 fps, FFC); you point it to `libcoresdk.so` or the APK; Windows needs WinUSB (Zadig) |
| InfiRay **Tiny2C** (AC020) | 256×192 | ✅ Supported (vendor AC020 SDK) | 🧪 Live view, untested on a unit |
| InfiRay **Tiny1C** / **Tiny1B** (USB) | 256×192 | ✅ Supported (2.9, vendor IRUVC SDK) | 🧪 Live view, untested on a unit |
| Hikvision **TB-4117-3/S** (USB) | 160×120 | ✅ Supported (2.9) — ~23 fps on newer firmware, ~3 fps on older V5.x | 🧪 The phone's own code over libusb, untested on a unit; Windows needs WinUSB (Zadig) |
| Guide Sensmart **MobIR 2S** / **2T** (USB) | 256×192 | 🧪 Experimental — picture works on a 2S; no focus control (vendor ZM11A SDK) | — Not planned |

## 🤝 Help add more modules

Every module speaks its own protocol. With the vendor's **Android SDK** or its **protocol
documentation**, support for a module can be added quickly; without them it has to be
reverse-engineered first, which takes far longer. If you make or sell a thermal module, or
have its SDK, documentation or a unit to test with, please [open an issue](https://github.com/delphicchen/LibreTherm/issues) —
it is the most direct way to get another module supported.

## 😤 How it started

The Magnity **MAG-Mx / MAG-Cx** USB thermal camera (VID `0x833C`) is great hardware — but its
official apps **stopped working on Android 15+**. Plug it into a new phone and you get
nothing. So this app was rebuilt for it from the ground up by reverse-engineering the vendor
SDK, and grew from there to other modules.

## ✨ Android app features

| | |
|---|---|
| 📱 **Works on Android 15+** | Runs where the factory MAG-Cx / MAG-Mx apps no longer do. |
| 🌡️ **Real absolute temperature** | Straight from the factory SDK — fully corrected, no manual calibration. |
| 📷 **Several modules, one app** | Magnity MAG160 / MAG-Mx, InfiRay **Tiny2C**, **Tiny1C** / **Tiny1B**, Guide **MobIR 2S** (256×192) and Hikvision **TB-4117** — plug one in and LibreTherm recognises it. |
| 🎯 **MIN / MAX / CTR / SPOT / ROI markers** | Find the hottest and coldest point instantly, read the centre crosshair, switch SPOT on and tap for a spot or drag a box for its mean, plus a live colour bar and a smoothly tracking auto range. |
| 🤏 **Smooth zoom** | Pinch the thermal picture to zoom in on any spot, up to 8×, and drag to look around (one finger while SPOT is off); a see-through 1× button glides back; the zoom shows while pinching, and wide-search fusion pinches too — display only, readouts and recordings keep the whole frame. |
| ⭕ **Flat field for bigger lenses** | A bigger or add-on lens leaves a colder ring at the edge: calibrate once on something uniform and it is taken off every frame — per camera (and gain), on the phone and the desktop, nothing written to the camera. |
| 🔍 **Detail enhancement (DDE)** | Optional commercial-camera look: local contrast and edges brought out, flat areas quieter — display only, readouts untouched. |
| 🎞️ **Frame interpolation ×2** | Optional: an in-between frame from optical flow on the thermal field doubles the picture rate — display only; readouts, snapshots and recordings use real frames. |
| 🧠 **Multi-frame Thermal SR (v6)** | The built-in super-resolution reads the current frame and the two before it: about 0.2 dB closer to the ground truth than the single-frame v5 on held-out thermal frames and ~2 % sharper at edges on real MAG160 frames. A range guard keeps it from drawing any spot hotter or colder than what the sensor read around it. v5 is saved in `sr_train/models/v5/`. |
| 🎚️ **Adjustable emissivity** | Set ε from 0.10 to 1.00, with one-tap presets for skin, matte paint and wood. |
| 🚀 **4× AI super-resolution** | A thermal-tuned Real-ESRGAN model on the GPU via **ncnn + Vulkan** turns 160×120 into a crisp 640×480. |
| ✨ **Anime4K GPU upscaling** | Sharp, clean display with a real-time CNN shader. |
| 📸 **Snapshots** | One tap saves a PNG. |
| 🎬 **Video recording** | Hardware **HEVC/H.265** encoding with automatic H.264 fallback. |
| 🌡️ **Temperature captures** | Snapshots and recordings can also save a `.mgt` file holding every pixel's °C — reopen it in the app and read any position, in any frame, drawn with the same denoise and upscaling as the live view. |
| 🔀 **Visible-light fusion (beta)** | Overlay the phone camera's edges on the thermal image (MSX-style), blend, or search in the wide visible view (with see-through +/− buttons that zoom in around the thermal image) — with alignment calibrated at several distances, a calibration wizard (simple: enter the lens spacing from a ruler and align far and near, no distances to measure; advanced: a fit over several measured distances), auto distance from centre-weighted lens focus (with a crosshair showing the patch it measures), and calibration export/import. |
| 📍 **Optional geo-tag** | Stamp precise GPS location into snapshots and videos — off until you turn it on. |
| 🌐 **Interface language** | English, 繁體中文 or 简体中文, switched in the drawer (or follow the system). |
| 💾 **Remembers your setup** | Palette, range, rotation, upscaler, emissivity and more survive restarts. |
| 🚫 **No watermark** | Your images are yours. |
| 👍 **Compact portrait UI** | Designed for one-handed use in the field. |

## 🚀 Get started

1. **Download the APK** from [Releases](https://github.com/delphicchen/LibreTherm/releases) (arm64, Android 10+ from 2.8; 2.7 needs Android 13+), or build it yourself:
   ```sh
   cd android2
   JAVA_HOME=/path/to/android-studio/jbr ./gradlew :app:assembleDebug
   ```
2. Connect the camera to your phone with a **USB-C OTG adapter**.
3. Open the app, accept the USB permission — you're streaming.

> **Note:** the vendor SDK (`libcoresdk.so` / the AAR files under `android2/lib/`) is **not**
> included in this repository. Supply it from your own copy of the vendor software.

## 🖥️ Desktop app (Windows / Linux) — preview

**LibreTherm Desktop** brings the app to the PC, with the phone app's own picture code: it plays
the phone's temperature recordings and shows thermal cameras live.

| | |
|---|---|
| 🎞️ **Play `.mgt` recordings** | The temperature files the phone saves next to a snapshot or recording: play, step, scrub at 0.25–4×, with the phone's palettes, display γ, auto or fixed range, temporal denoise and DDE. |
| 🌡️ **Read any point** | Max / min / centre markers, the temperature under the pointer, a click pins a spot; the readouts sit right under the picture — always from the recorded temperatures. |
| 📷 **Live cameras** | InfiRay Tiny1C / Tiny1B / Tiny2C through the system's own camera driver (nothing to install); the MAG160 through its factory SDK run in an emulator (you supply the SDK file — LibreTherm does not ship it); the HIK 4117 with the phone's own protocol code. Recorded to `.mgt`. **Tiny and HIK not yet tested on real units.** |
| 🧠 **Thermal SR on the GPU** | The phone's super-resolution models (v6 lite / v6 medium / v6 / the sharper v7) on Intel / AMD / NVIDIA through Vulkan, or on the CPU; **Auto** times this computer once and takes the sharpest model that keeps up with the camera, on the faster device. Frame interpolation ×2 runs on its own thread and doubles the pictures shown. |
| 📐 **Analysis** | Spot, up to 8 boxes (mean / max / min), a profile line with its curve, the histogram; snapshot (PNG + one-frame `.mgt`, Ctrl+S); CSV of a frame's temperatures or of every frame's readouts. |
| 🎯 **Emissivity** | Set ε and the reflected temperature; converted on the PC (8–14 µm band radiance), nothing written to the camera. |
| 🌐 **Layout** | The common controls in a toolbar; the side panel's four pages (Display / Measure / Quality / Settings) fold away; the picture follows the window (kept in proportion or stretched); English, 繁體中文, 简体中文 or the system's language. |
| 🔄 **Rotate, mirror, AUTO γ** | Turn the picture 90° / 180° / 270° or mirror it, remembered for recordings and per camera; recordings are saved turned as shown (as the phone does). AUTO γ makes γ follow the scene. |

**Download** from [desktop-v0.3.5](https://github.com/delphicchen/LibreTherm/releases/tag/desktop-v0.3.5) — nothing to install, Java included:

- **Windows 10 / 11 (x64)**: `LibreTherm-desktop-0.3.5-windows-x64.exe` — one file, double-click
  it. The first start unpacks it (about 85 MB, a few seconds) to `%LOCALAPPDATA%\LibreTherm`;
  later starts are quick. It is not code-signed yet, so SmartScreen may ask: **More info → Run
  anyway**. A portable `.zip` (a folder with `LibreTherm.exe`) is there too.
- **Linux (x64)**: `LibreTherm-desktop-0.3.5-linux-amd64.deb` (Debian 12+ / Ubuntu 22.04+: `sudo apt install ./LibreTherm-desktop-0.3.5-linux-amd64.deb`, then LibreTherm is in the Graphics menu), or untar `LibreTherm-desktop-0.3.5-linux-x64.tar.gz` and run `LibreTherm/bin/LibreTherm`.

**Next**: tests on real units (Tiny, HIK, Windows), visible-light fusion; Guide MobIR is not
planned on the PC. Details and building:
[`android2/desktop/`](android2/desktop/README.md).

## 🧰 Also in this repository

- **🐧 Python MAG160 viewer for Linux** (`viewer.py`, the first prototype) — live 160×120 @ 15 fps in pure Python, bit-exact
  factory NUC, flat-field / bad-pixel / denoise pipeline, Planck-based °C readout.
  Quick start:
  ```bash
  pip install pyusb numpy pillow PySide6 matplotlib
  sudo cp 99-magnity-thermal.rules /etc/udev/rules.d/ && sudo udevadm control --reload-rules
  python3 viewer.py
  ```
- **🧠 Train your own thermal SR model** — a Colab pipeline in [`sr_train/`](sr_train/README.md).
- **🔬 Reverse-engineering notes** — the full USB protocol in [`PROTOCOL.md`](PROTOCOL.md) and
  the SDK / calibration write-up in
  [`android2/REVERSE_ENGINEERING.md`](android2/REVERSE_ENGINEERING.md).
- **`android/`** — an earlier Android port that runs the fully open, SDK-free pipeline.

## 🗒️ Changelog

Full notes and the APK for each version are in
[Releases](https://github.com/delphicchen/LibreTherm/releases).

### Desktop 0.3.5 — 2026-12-13 (preview)
- **Flat field calibrates on any lens**: as on Android 2.17.7 — refused only when the view changed
  during the capture or spans more than 25 °C, with the numbers in the message; 0.3.4 refused
  most cameras as "not uniform".

### Desktop 0.3.4 — 2026-12-13 (preview)
- **Less ghosting**: the temporal denoise fix of Android 2.17.6 — low-contrast detail no longer
  smears while panning (what stays of the previous frame in a pan: 12–22 % → 3–7 %).
- **Flat field (lens ring)**: as on Android 2.17.6 — with a camera shown, Calibrate on something
  uniform and the ring of a bigger or add-on lens is taken off every frame and the recording.
  Kept per camera; nothing is written to the camera.

### Desktop 0.3.3 — 2026-12-12 (preview)
- **Hikvision TB-4117**: the stream fixes of Android 2.17.5 — the first-connect stream search
  takes seconds instead of about a minute, keeps what it finds even when cut short, and no longer
  swaps a faster stream for a slower one.

### Desktop 0.3.2 — 2026-12-12 (preview)
- **Faster**: Thermal SR's range guard and colouring run on four threads (GPU path: 8 → 2.5 ms a
  frame at 160×120); frame interpolation takes about 40 % less (7.2 → 4.1 ms at 160×120,
  18 → 10 ms at 256×192); the picture is handed to the window in one copy. The pictures are the
  same as before.

### Desktop 0.3.1 — 2026-12-12 (preview)
- **Hikvision TB-4117**: the stream fixes of Android 2.17.1 and 2.17.2 — a single USB read failure
  no longer pauses the reader, a stream that stops for over 1 s is filled in by temperature
  snapshots, and the report counts the stream's gaps.

### Desktop 0.3.0 — 2026-12-11 (preview)
- **Simpler layout**: the common controls in a toolbar, the readouts (max / min / centre / spot /
  pointer / boxes) right under the picture, a side panel in four pages (Display / Measure /
  Quality / Settings) that folds away, a status bar with the camera's rate and the pictures
  shown. The picture follows the window, in proportion or stretched; the window size is kept.
- **Languages**: English, 繁體中文, 简体中文 or the system's, switched under Settings.
- **Smoother**: Thermal SR **Auto** times this computer once and takes the sharpest model that
  keeps up with the camera (v7 / v6 / v6 medium / v6 lite) on the faster device; frame
  interpolation ×2 runs on its own thread and now doubles the pictures shown (MAG160 on an
  i5-8250U laptop with its integrated GPU: 15 fps from the camera, 32 pictures a second).
- **Rotate / mirror** and **AUTO γ**, as on the phone; the `.mgt` code is now shared with the phone app.
- **Hikvision TB-4117**: the stream fix of Android 2.17.

### Desktop 0.2.0 — 2026-12-11 (preview)
- **MAG160 on the PC**: the phone's factory SDK (arm64) runs in an emulator (Dynarmic) in a helper
  process; point LibreTherm to `libcoresdk.so` or the phone APK once. Read-only use of the SDK —
  nothing is written to the camera. Linux tested on a unit (15 fps, FFC); Windows needs the
  WinUSB driver (Zadig).
- **Hikvision TB-4117**: the phone app's own protocol code over libusb (untested on a unit).
- **Thermal SR** v6 / v7 on the GPU (Vulkan: Intel, AMD, NVIDIA) or the CPU; **frame interpolation ×2**.
- **Analysis**: boxes, profile line, histogram, snapshot (Ctrl+S), CSV export.
- **Emissivity** and reflected temperature, converted on the PC.
- The .deb's udev rule now covers the MAG160 and the HIK 4117.

### Desktop 0.1.0 — 2026-12-11 (preview)
- First **LibreTherm Desktop** for Windows and Linux: plays `.mgt` recordings and shows / records
  Tiny1C / Tiny1B / Tiny2C live — see [Desktop app](#️-desktop-app-windows--linux--preview).

### 2.17.8 — 2026-12-13
- **Fusion without a calibration starts at the right size.** Until the zoom has been set (by the
  calibration wizard or the align sliders), the overlay now takes it from the optics — the phone
  camera's field of view as Camera2 reports it and the thermal camera's focal length — instead
  of a fixed 1.6×, which was about 25 % off for a MAG160 or 4117 (≈ 2.2×) and a Tiny1C (≈ 1.3×)
  on a typical main camera. AI 對齊 (wide search) moves the overlay but does not scale it, so
  this is what lets it line up without a calibration. A calibration, or sliders already moved,
  keep their own zoom; Reset in the align panel goes back to the optics' value.

### 2.17.7 — 2026-12-13
- **Flat field calibrates on any lens.** 2.17.6 refused most calibrations with "the view was not
  uniform": it wanted the pattern to be round, and a stock lens's leftover pattern (fixed-pattern
  noise, a tilt from the camera's warm side) never is. Now it is refused only when the view
  changed during the few seconds (something moved — the message says by how much) or spans more
  than 25 °C (a lamp, a hand); anything else is saved, with the largest correction shown, and
  "no ring to speak of" when it is under 0.3 °C. Pointing it at something that is not uniform is
  up to you: Clear undoes it.
- **Zoom readout.** While two fingers pinch, the zoom (e.g. 2.3×) shows at the top of the
  picture, and for a second after.
- **Pinch in wide-search fusion.** Wide search zooms with two fingers as well as with +/−; the
  picture follows the fingers between frames.

### 2.17.6 — 2026-12-13
- **Less ghosting.** Testers saw trails in the plain thermal view, and switching Temporal denoise
  off cured them: low-contrast detail that moves a little each frame was partly taken for noise
  and smeared, worst while panning. The filter now counts smaller changes as motion and no
  longer lets a pan inflate its noise estimate. On a real MAG160 indoor frame, what stays of the
  previous frame during a pan drops from 12–22 % to 3–7 %, for slightly less noise reduction on
  still scenes. Also in the recording player.
- **Smooth zoom.** Pinch the thermal picture to zoom in on any spot, up to 8×, and drag to look
  around (one finger while SPOT is off); a see-through 1× button glides back. It follows your
  fingers at the screen's refresh rate, whatever the camera's frame rate. Display only:
  readouts, the colour range, snapshots and recordings keep the whole frame. Works in the fusion
  overlay modes too; wide search keeps its +/−.
- **Tiny1C / Tiny1B: the module's temporal filter (TNR).** A tester's Tiny1C still left trails
  in low gain with the app's filter off, which points at the module's own filter. The menu now
  sets it: Default, Off, 1–3. It is not saved in the module, so a replug without the app brings
  its default back; the diagnostics show the level the module started with and after each gain
  switch.
- **Flat field for a bigger lens.** A bigger or add-on lens can leave a ring: the edge reads
  colder than the centre (about 3 °C on a tester's Tiny1C). Fill the view with something uniform
  (a sheet of paper, the lens cap), tap Calibrate in the menu and hold still for a few seconds:
  the ring is taken off every frame, readings and recordings included, relative to the centre.
  Kept per camera and gain, it can be switched off or cleared, and nothing is written to the
  camera (the module's own lid calibration lives in its flash, so it is left alone). Exact at the
  temperature it was made at, approximate further away; a view that is not uniform (a step, a
  tilt, a warm object) is refused.
- **Tiny1C / Tiny1B: auto FFC interval.** The menu sets how often the module recalibrates on its
  shutter: Default, every 30 s / 60 s / 2 min / 5 min, or Off (only when you tap FFC). It sets
  the module's own schedule, so the app never shutters on top of it; not saved in the module.
- **Back no longer leaves the app by accident.** Back (or the edge swipe) closes the menu or the
  palette grid first, as testers expected; on the picture it asks for a second back within 2 s
  before leaving.

### 2.17.5 — 2026-12-12
- **Hikvision TB-4117: smoother, found faster.** The stream search on first connect tries the
  module's temperature streams first (coding 2 and 4, H.264 format first — 25 temperature
  frames/s on a tester's unit) and stops at the first one that runs at full speed: a few seconds
  instead of about a minute of ~2 fps snapshots. It waits for the camera to send again after
  each switch (it can go quiet for seconds), so a working stream is no longer missed and a
  slower one picked. The best stream is kept the moment it is found, so unplugging or closing
  the app mid-search no longer starts it all over on the next connect, and a new search never
  replaces a faster stream with a slower one.

### 2.17.4 — 2026-12-12
- **Faster**: Thermal SR's range guard and colouring take about half the time; frame
  interpolation's motion estimate runs on four threads (about 40 % less time); DDE no longer
  allocates 18 large arrays a frame (fewer garbage collections). The pictures are the same as before.

### 2.17.3 — 2026-12-12
- **Thermal SR on the NPU for the InfiRay Tiny cameras** — the 256×192 Tiny1C / Tiny1B / Tiny2C
  now get Thermal SR on the phone's NPU too (MediaTek Dimensity, Snapdragon 8 Gen 2 and later;
  Android 12+), as the MAG160 already did. It runs v6, the model the GPU runs: v7 does about
  2.5× the work, and at 2.56× the MAG160's pixels it would not keep up with the Tiny's 25 fps.
  On a tester's phone the GPU managed about 10 fps at this size. The Debug overlay shows
  `SR NPU v6` (Tiny) or `SR NPU v7` (MAG160). Untested on hardware so far.
- The APK is about 36 MB larger (the Tiny models for each NPU).

### 2.17.2 — 2026-12-12
- **Thermal SR shows where it runs**: under the fps readout, `SR NPU`, `SR GPU` or `SR CPU` says
  which processor upscaled the frame; it is hidden while SR is off.
- **Hikvision TB-4117: fewer freezes in the 25 fps stream** — on some phones the USB read fails
  about ten times a second. After each failure the app paused 20 ms, which lost data: the stream
  ran at about 21 instead of 25 fps and froze for seconds at a time. A single failure is now read
  past at once; when the stream still stops for over 1 s, temperature snapshots fill in until it
  is back. The diagnostic report counts the stream's gaps (issue #4).

### 2.17.1 — 2026-12-11
- **Hikvision TB-4117: "Run stream test" no longer drops a working stream** — after its stream
  mode changes, the camera can send nothing for a while (about 40 s on a realme GT5). A test that
  found nothing usable because of that fell back to temperature snapshots at about 3 fps; it now
  goes back to the stream that ran before the test (issue #4).

### 2.17 — 2026-12-11
- **Now called LibreTherm** (formerly MagViewer / MAG160 ThermalCam), with a new icon. Same app id
  and signing key: installs over 2.16.1, settings and calibration stay.
- **Hikvision TB-4117: the 25 fps temperature stream comes back by itself** — for a few seconds
  after it is plugged in, 2.0 firmware answers no commands. The app read nothing then, forgot the
  temperature stream its test had found and ran the one-minute test again, or stayed on
  temperature snapshots at about 2 fps. It now waits up to 10 s for the camera to answer, keeps
  the stream's original setting with it, and gives the stream 6 s to start (issue #4).
- **Shared with LibreTherm Desktop**: the `.mgt` reader and writer, the auto-range glide, AUTO γ
  and rotation are now one code base for phone and PC, so recordings stay interchangeable.
- **MAG160**: *Save fusion debug data* also saves the camera's raw frame in the factory `.ddt`
  format, for checking the desktop app's MAG160 bridge.

### 2.16.1 — 2026-12-11
- **AI align: no more wrong distances close up** — the alignment net's answers now have to be confident before they move the overlay (a lock from 0.4, held down to 0.2; 2.16 took anything above 0.05). Close up, weak false matches used to drive the distance to the 0.4 m limit; now, when nothing matches, the overlay stays at the lens-focus distance (no `AI` after the reading). The correction across the parallax line now grows with nearness instead of stopping at a fixed limit, and fades away while nothing matches. Close-range accuracy still depends on the calibration: calibrate at 0.5 m and 2 m as well as far away.
- **AI align on the NPU** — the alignment net's convolutions run on the NPU (MediaTek, and Snapdragon 8 Gen 2 and later — untested on hardware), the matching after them on the CPU; the first use checks it against the CPU net and falls back by itself if it is off or slower. The two CPU cores it used are free again.
- **Debug overlay**: where the align net runs and its time (`align NPU … ms`), the app's NPU share, the battery temperature and Android's thermal headroom — to see whether a long session heats the phone up. The AI speed test reports the align net on the NPU too.

### 2.16 — 2026-12-10
- **Thermal SR on the phone's NPU** — on Android 12+ phones with a MediaTek Dimensity or Snapdragon 8 Gen 2 / 8 Gen 3 / 8 Elite / 8 Elite Gen 5 NPU, the built-in full Thermal SR runs on the NPU, which is otherwise mostly idle. On a Dimensity 9300 the network takes about 10 ms a frame instead of 33–42 ms on the GPU. The NPU runs **v7**, a larger model (about 2.5× the work of v6, +0.3–0.4 dB on the test set) that only an NPU can afford; phones without one keep v6 on the GPU / CPU. The first use checks the NPU's picture and speed against the GPU (about a second, once per orientation) and falls back by itself if either is off; the Debug overlay shows `SR NPU v7` when it is in use. Snapdragon support is untested on hardware so far.
- **Wide view: AI colouring (test)** — a network that takes the thermal frame and the visible frame of the same moment and draws the thermal image lined up with the camera view at 4×, in place of Thermal SR. A *Thermal delay* slider pairs the frames; *AI on the GPU (Vulkan)* picks the faster of GPU and CPU (see the AI speed test).
- **Wide view: AI align + SR** — an alignment network measures how far the thermal overlay is off the visible picture and corrects it while Thermal SR keeps running; it also reads the distance from the picture (shown as e.g. `≈0.62 m AI`), so a wrong lens-focus reading no longer misplaces the overlay. It runs on its own thread, so the picture does not wait for it.
- **AI speed test** in the drawer times the AI models on this phone (GPU, CPU, NPU); fusion debug bursts can now be shared as one zip or deleted from the drawer.
- The APK is larger (about 230 MB) because it carries the NPU runtimes and the Snapdragon models; native libraries are now unpacked at install.

### 2.15.8 — 2026-12-07
- **MobIR 2S: no picture after 2.15.7 fixed** — 2.15.7 sent the 2S range 0, but the 2S has a single range, range 1; range 0 is an empty slot (its settings read blank), so the module streamed one flat value (16380) and the picture never came back, in Guide's own app either, because the module remembers the range. 2.15.8 sends range 1 again (only when the module reports another one), so plugging a 2S in brings its picture back. The 2T is still sent no range.
- **MobIR 2S: no focus commands and no gain chip for now** — the AF button, auto AF and volume-key focus are off for the 2S / 2T. Focus worked, but the 2S they were used on measures one temperature everywhere since a later plug-in (Guide's own app too); until the cause is known, MagViewer sends the module only its range and FFC. The 2.15.6 frozen-picture watchdog is off for it as well.
- The Debug overlay shows the module's own data for the MobIR (sensor temperatures, AD offset, range, firmware); the readout rate field has an **OK** button for keyboards without Done.

### 2.15.7 — 2026-12-05
- **MobIR 2S flat picture fixed** — high gain (−20…150 °C) sent the wrong range number and put the module in its 100…600 °C range, where a room-temperature scene reads as one flat value; that is why the picture went flat while Guide's own app still worked. High gain now sends range 0, low gain range 1 (the 2S never switched to 100…600 °C before — the SDK refused the number sent). Plugging the camera in sets the right range again. The 2T is no longer sent a range at all.
- **Slower readout refresh** — the MIN / MAX / CTR / ROI numbers now refresh at 2, 1 (default) or 0.5 Hz; live and 4 Hz were too fast to read. The MAX / MIN markers now move at the same pace.
- **Labels upright however you hold the phone** — the temperature labels on the picture turn with the phone (the app itself stays portrait), so they read upright in landscape or upside down too.
- **Screen stays on while a camera is connected.**

### 2.15.6 — 2026-12-05
- **MobIR 2S frozen-picture watchdog** — after a while of use a 2S kept sending the same flat frame (unplugging did not bring it back; the cause is still open). Now the viewer notices (every frame identical, or one value everywhere): it runs an FFC after 4 s, and if the picture is still frozen it reconnects the camera after 10 s. Commands to the module (AF, focus, FFC, range) now go out one at a time, and the Debug overlay shows the module's raw Y16 range and how many frames in a row were identical.

### 2.15.5 — 2026-12-05
- **MobIR 2S manual focus that you can stop on** — a volume key press now moves the lens one step (the 2S ignored the finer step 2.15.4 used for a press), and holding a key steps every 0.3 s instead of racing past the focus. The notice no longer shows a lens position (the module does not report one).

### 2.15.4 — 2026-12-05
- **SPOT only when you ask for it** — tap the SPOT readout to switch it on, then tap the picture for a spot or drag for an area; touching the picture otherwise does nothing. Tap SPOT again to switch it off.
- **Playback looks like the live view** — `.mgt` captures are drawn with the same temporal denoise and upscaling (Thermal SR with the frames before, Anime4K, bicubic or native) as the live view; the numbers are still the recorded ones.
- **Manual focus with the volume keys (MobIR 2S / 2T)** — up focuses farther, down nearer; a press is a fine step, holding moves in big steps, and the lens position is shown. Elsewhere the volume keys work as usual.

### 2.15.3 — 2026-12-05
- **MobIR 2S ranges as in Guide's own app** — high gain −20…150 °C, low gain 100…600 °C (it showed −20…400 °C), or auto. The MobIR 2T has a single range, so its gain chip is gone.

### 2.15.2 — 2026-12-05
- **Autofocus for the Guide MobIR 2S / 2T** — the 2S has a motorised lens, which MagViewer never drove, so its picture stayed blurry. Now it focuses after connecting and whenever the camera holds still on a new scene (menu: Autofocus), and the **AF** button next to FFC focuses at once.
- **Pause, snapshot and record are icons**, making room for AF.
- MobIR 2S: low gain uses the range the SDK lists for the 2S, and visible fusion uses the 2S's 25° lens (it had the 2T's 56°).

### 2.15.1 — 2026-12-05
- **Two frame rates while frame interpolation is on** — beside the readouts, `IR` is the thermal camera's frame rate and `MEMC` the rate on screen, in-between frames included.
- Simplified Chinese: frame interpolation is now called 补帧 (was 插帧).

### 2.15 — 2026-12-05
- **Gain switch for the InfiRay Tiny1C / Tiny1B / Tiny2C** — a chip above the picture picks high gain (finer, up to ~150 °C), low gain (up to ~550 °C) or auto, which switches like InfiRay's own app: low gain when 10 % of the picture stays above 130 °C for 5 s, back to high when 95 % stays below 110 °C. Remembered per camera; the manual range slider follows the gain's span.
- **Guide Sensmart MobIR 2S / 2T (experimental)** — supported through the vendor's SDK, but not yet tried on a real camera. Reports welcome.
- **Upscaling button at the bottom right** — Thermal SR (now the default), Anime4K, bicubic or the sensor's own resolution, each with its output size; the Thermal SR model sizes are in the same menu. The frame rate moved next to ε, beside the readouts.
- **Readout refresh rate** (menu) — typed in Hz, 0.1 – 10 (default 1), then **OK** (closes the keyboard), for the MIN / MAX / CTR / ROI numbers and the MAX / MIN markers, so they stay readable.
- **Lighter on the phone** — recording no longer holds up the live picture; nothing is processed in the background unless recording; frame interpolation reuses its buffers and threads; the multi-frame Thermal SR history resets after a shutter (FFC) or a scene change, so it no longer blends in the old picture. A duplicate model and unused libraries are gone from the APK.
- Simplified Chinese: FFC is now 打档刷新.

### 2.14 — 2026-12-04
- **New app id** — the app now installs as `io.github.delphicchen.openthermal`; the old `com.magnity.viewer` used the module vendor's domain. Android treats it as a different app: it installs next to MagViewer 2.13.3 and earlier instead of over it, with fresh settings. Before switching, export the fusion calibration in the old app (menu → calibration → Export…) and import it in the new one; imported Thermal SR models need importing again (their folder is now `Android/data/io.github.delphicchen.openthermal/files/model/`). Then uninstall the old app.

### 2.13.3 — 2026-12-04
- **Zoom in wide search** — see-through +/− buttons over the picture zoom in around the thermal image, up to where it fills the screen (the phone camera sees a much wider field than the thermal lens). The zoom crops the composition instead of enlarging the picture, so the thermal image is drawn with more pixels; tap readouts, markers and snapshots follow the zoomed view.

### 2.13.2 — 2026-12-04
- **Range guard for Thermal SR** — every upscaled pixel is now kept within the temperatures the
  sensor read in its 3×3 neighbourhood (±1 % of the colour bar). The network can still sharpen
  an edge, but it can no longer draw a spot hotter or colder than anything around it: ~95 % fewer
  invented hot spots on held-out thermal frames, at no cost in accuracy or sharpness (<1 ms per frame).
- **Sharper multi-frame Thermal SR** — with fake heat handled by the guard, all three sizes switch to
  the sharper v6b checkpoint (v5's heavier blur and noise on every training burst) that 2.13.1 had
  to pass over: edges ~2 % and fine detail 5–7 % above v5 on real MAG160 frames, still ~0.2 dB
  closer to the ground truth than v5.

### 2.13.1 — 2026-12-04
- **Sharper multi-frame Thermal SR** — 2.13's v6 was ~6 % softer than v5 at edges on real
  MAG160 frames, with some blotchy mottling. All three sizes are retrained on bursts that also
  include v5's heavier blur and noise chain. Edges and fine detail are now within ~1–2 % of v5,
  with fewer invented hot spots than v5 and still 0.3–0.6 dB closer to the ground truth.

### 2.13 — 2026-12-03
- **Multi-frame Thermal SR (v6)** — the built-in super-resolution (all three sizes) now reads the
  current frame and the two before it: consecutive frames add detail a single frame lacks and
  average out noise. On held-out thermal frames it is about 1–1.4 dB closer to the ground truth
  than v5, with fewer invented hot spots, for 0.3–1.2 % more work. A v5 package loaded with
  **Load SR model (.zip)…** still works; the v5 models are kept in `sr_train/models/v5/`.
- **Thermal SR on its own thread** — the super-resolution runs alongside the rest of the frame
  processing instead of after it, so the frame rate is set by the slower of the two, not their
  sum. Debug shows dropped frames.
- **Frame interpolation ×2** (menu, off by default) — an in-between frame from optical flow on
  the thermal field doubles the picture rate. Display only: readouts, snapshots and recordings
  use real frames; the picture shows about half a frame later.

### 2.12.1 — 2026-11-27
- **New palette: black hot** — gray reversed, hot is black (after gray in the list). The
  palette grid is now full 3×3; tap the palette button again to close it.

### 2.12 — 2026-11-27
- **AUTO contrast (γ)** — an AUTO button at the end of the colour bar: γ follows the scene so its
  median temperature gets the palette's middle colour (γ ½…2, glides smoothly). Dragging the
  handle or double-tapping goes back to manual.
- **Palette picker with previews** — the palette button shows the live picture in all eight
  palettes as a 3×3 grid over the image; tap one to pick it (✕ closes). Without a temperature
  picture the list shows a colour strip beside each name.

### 2.11.4 — 2026-11-21
- **HIK 4117 (newer firmware): MIN no longer stuck at 0.0 °C in the top-left corner** — pixels
  the module sends as exactly 0 are filled from their neighbours.
- **Recording no longer drags the live frame rate down** — the video is composed and encoded on
  its own thread; frames that arrive while it is busy are left out of the video only.

### 2.11.3 — 2026-11-15
- **The bottom line shows the displayed resolution too** — e.g. `120×160 → 480×640`, so it is
  clear that upscaling is running; it used to show the sensor size alone.

### 2.11.2 — 2026-11-14
- **Fusion button on the main screen** — next to the palette, highlighted while fusion is on; its
  settings stay in the menu.
- **Colour bar labels no longer clipped**; the action buttons are a little lower to make room.
- **New app icon.**

### 2.11.1 — 2026-11-14
- **Fixed a crash in the calibration wizard** — opening the keyboard for the lens spacing squeezed
  the image so narrow that drawing the colour bar's contrast knob threw.

### 2.11 — 2026-11-14
- **Simpler fusion calibration** — the calibration wizard no longer needs measured distances:
  enter the spacing between the phone's lens and the thermal lens (one ruler measurement), align
  once far away and once or twice up close, and the app works the near distances out from the
  parallax. The measured four-distance run is still there under **Advanced**, and existing
  calibrations are untouched.

### 2.10 — 2026-11-14
- **Sharper built-in Thermal SR, fewer invented hot spots** — all three sizes (full / medium /
  lite) get new v5 weights: same network and speed, trained re-parameterised and distilled from a
  40× larger teacher (`sr_train/PLAN_V5.md`). On held-out thermal frames: +0.1–0.2 dB PSNR and
  5–18 % fewer invented peaks than 2.9's models.

### 2.9 — 2026-11-14
- **InfiRay Tiny1C and Tiny1B** (256×192, USB) through InfiRay's IRUVC Android SDK 1.4.2:
  temperatures, FFC and emissivity.
- **Hikvision TB-4117-3/S: full support.** On newer firmware MagViewer finds the module's
  temperature stream by itself on first connect (a few seconds) and shows it live at up to 25 fps,
  then starts in it straight away; FFC and emissivity are sent to the module. Older firmware
  (V5.x) speaks an older protocol, now decoded for reading: temperatures at ~3 fps (FFC and
  emissivity not yet). Before the first temperature frame the
  module's own video is shown.
- **ROI: drag a box** on the image for its mean temperature (tap = SPOT, now with its value on
  the picture); in the live view, captures and `.mgt` playback.
- **Contrast (γ) handle on the colour bar** — drag it, double-tap for 1.00 (the slider in ☰ is
  gone). Mirror is remembered per camera.
- **Auto range keeps hot spots**: the hot end follows the 99.9th percentile plus 4 % headroom;
  a warm object filling the frame is no longer a flat white patch.
- The image keeps its size: one status line under the buttons (details moved to Debug), and the
  readout row never wraps.

### 2.8 — 2026-10-27
- **Runs on Android 10 and later** (2.7 needed Android 13). HarmonyOS 2–4 may work (not
  tested); HarmonyOS NEXT / 5 does not install APKs. Before Android 13 the app follows the
  system language.
- **Thermal SR model size: Full / Medium / Lite** in the menu — Medium and Lite are built in
  and do a little over half / about a quarter of the network work per frame: a cooler phone
  and longer battery for a slightly softer picture. When Thermal SR cannot keep up, the app
  steps down one size at a time, then to Anime4K. **Load SR model (.zip)** files a model under
  its size by itself.
- **Minimum span (auto range)**, 1.0 °C by default, adjustable 0.2–3 °C in the menu with an
  explanation: a nearly uniform scene no longer stretches sensor noise into blotches and false
  texture. Recorded `.mgt` captures play back with the same range.
- **Hikvision TB-4117-3/S (USB) — diagnostic support**: a temperature image from the module's
  radiometric snapshot (a few frames per second) and a **Run stream test** report to send back.
- MAG160 USB permission on Android 10–12 fixed; geo-tag on Android 10 no longer crashes when
  location is toggled. The Debug overlay shows the app's CPU load and, where the phone exposes
  it, the GPU load.

### 2.7 — 2026-10-23
- **InfiRay Tiny2C support** (AC020 UVC, 256×192) next to the MAG160 in the same app, through
  the vendor's AC020 Android SDK 1.1.5: temperature, FFC and emissivity. For a UVC camera
  Android needs the **Camera** permission before USB access — allow both. Not done yet: the
  vendor's 30 s warm-up compensation and high/low gain switching (fixed high gain, −15…150 °C).
- **Thermal SR at any frame size** — the built-in model also runs on the Tiny2C. When it cannot
  keep up with the camera (under ~⅔ of its frame rate), MagViewer switches to Anime4K once and
  says why; pick Thermal SR again to keep it.
- **Detail enhancement (DDE)** in the drawer — local contrast and edges brought out, flat areas
  quieter. Display only; while it is on, colours no longer scale linearly with °C.
- **CTR** — a centre crosshair with its temperature (mean of the centre pixels), as a readout and
  in snapshots and videos. Tap CTR under the image to hide it.
- **Steadier auto range** — the colour range glides (~0.4 s) instead of jumping every frame, so
  the picture no longer pulses when something warm enters or leaves.
- **MAG-Mx calibration download retries** — when the first-connection download breaks off
  (error −2: the USB transfer failed, typical of thin 4-pin cables or weak OTG power), MagViewer
  relinks and tries twice more, and the error says how far it got. Once a download succeeds it
  is cached for good.
- Debug overlay shows what drew each frame (path, size, change per frame, Tiny2C SDK counters);
  the Simplified Chinese UI uses Chinese palette and upscaler names.

### 2.6 — 2026-10-12
- **Calibration wizard** — a guided fusion calibration: one far point, then 1 m, 0.5 m and
  0.3 m. Enter the measured distance first and X/Y start where the fitted line predicts, so
  only a nudge is left; ZOOM is worked out from the phone's lens data. The summary marks any
  point more than 3 px off the line for a redo, and the old calibration is replaced only when
  you finish.
- **Steadier close-range fusion** — with three or more calibrated distances the overlay follows
  the best-fit line in 1/Z instead of passing through every saved point, so one badly aligned
  point no longer bends the whole curve. Existing calibrations get this too.
- A lens focus reading that contradicts the other points (some lenses misread very close or
  plain targets) is left out of the autofocus distance map.
- Focus diagnostics in the drawer: AF state, the AF regions the camera actually uses (drawn on
  the image) and the active physical lens; a debug button saves 10-frame fusion bursts.

### 2.5.2 — 2026-10-10
- **First connection fixed** — on a phone that had never linked that camera, connecting
  failed with `startProcessImage failed`: the app started streaming while the camera's
  calibration file (~1.8 MB) was still downloading. It now waits for the download and
  shows its progress in the status line.

### 2.5.1 — 2026-09-29
- **Crash fixes** — no more crash when unplugging the camera mid-stream (the SDK and the app
  could release the same USB link twice), on launch with the camera already attached, or
  from a quick unplug/replug starting a new connection before the old one was closed.
- Picture no longer smears for ~2 s after a shutter (FFC) or a fast pan.

### 2.5 — 2026-09-27
- **Interface language** — English, 繁體中文 or 简体中文, picked in the drawer or under
  Android's per-app language settings; *System* follows the phone. Switching is instant and
  keeps the camera connected. Measurement and product terms (MIN / MAX / CTR / SPOT, FFC, ε,
  Thermal SR, Anime4K, MSX…) stay in English in every language.

### 2.4 — 2026-09-26
- **New built-in Thermal SR model (v4)** — trained on a °C sensor view with L1 + spectrum +
  gradient loss and no GAN (2.3 shipped a GAN-trained model). On 38 real MAG160 frames it
  invents fewer hot spots than the previous v3 training run (5.0 vs 5.9 per frame), and the
  worst one is far weaker (52 vs 129 levels).
- **Load SR model (.zip)…** in the drawer imports a trained model package without
  rebuilding the app; *Use built-in* goes back. The status line says which one is running.
- Runs both 1-channel and 3-channel SR models; faster native glue, frame timing moved to a
  Debug overlay.
- Faster visible-light fusion: table-driven, parallel, one frame copy.

### 2.3 — 2026-09-24
- **Temperature captures** — snapshots and recordings can also write a `.mgt` file holding
  every pixel's °C; *Open temperature capture…* replays it: scrub the frames, tap any
  position to read it ([format](android2/docs/THERMAL_CAPTURE.md)).
- **Fusion crosshair** over the visible camera's AF window — the patch the Auto object
  distance is measured on.
- Leaving the calibrated distances now **offers an Align button** instead of opening the
  alignment panel by itself, and the range test allows ±0.5 m instead of a fixed step in 1/Z.
- Alignment is **interpolated between the saved distances**; centre-weighted AF, focus-driven
  auto distance, calibration export/import, and a thermal-aware gate for the edge overlay.

### 2.2 — 2026-09-18
- **Visible-light fusion (beta)** — MSX edges, Blend and Wide search, with the alignment
  calibrated at several distances and object distance from auto focus / manual / ∞.
- Bilateral denoise 4.7× faster; spatial denoise switches off while Thermal SR is on.

### 2.1 — 2026-09-17
- **4× AI super-resolution** — a thermal-tuned Real-ESRGAN model bundled in the APK, run on
  the GPU with ncnn + Vulkan.
- Adjustable emissivity, optional geo-tag, and settings that survive restarts.

### 2.0 — 2026-09-16
- First release: live 15 fps absolute temperature, MIN / MAX / SPOT, colour bar with auto or
  manual range, snapshots and HEVC recording, Anime4K GPU upscaling, 8 palettes, rotation /
  mirror, temporal + spatial denoise and on-demand FFC.

## 📜 Licence

**Free for noncommercial use** — personal, research, educational and hobby use. Commercial use
needs a separate written licence; see [`LICENSE`](LICENSE). Third-party components keep their
own terms ([`android2/THIRD_PARTY_NOTICES.md`](android2/THIRD_PARTY_NOTICES.md)). The Magnity /
Elo SDK is proprietary and is neither licensed nor redistributed here.

Temperature readings are informational only; this is not a calibrated instrument.

## ⭐ Brought your camera back to life?

**Give the repository a star** — it's how I decide whether to keep polishing it.
Issues and pull requests are welcome.

If it saved you a camera, you can also [buy me a coffee on Ko-fi ☕](https://ko-fi.com/delphicchen).

---

## 🔗 友鏈

**友鏈:** [https://linux.do](https://linux.do)

非常感谢 LINUX DO 社区提供的交流平台 / Many thanks to the LINUX DO community for the great discussion platform.
